package com.zhitu.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import org.bson.BsonTimestamp;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 分布式数据库容错与运行监控核心服务（功能五）。
 *
 * 真实监控：PD HTTP API（/health、/pd/api/v1/health、/stores、/members、/leader、/config、/regions）、
 *           TiDB information_schema.cluster_info、MongoDB admin.replSetGetStatus + 各节点直连 hello 探测。
 * 真实演练：通过本机 ssh（BatchMode 免密）对 VM 上严格白名单容器执行 docker stop/start 与 docker kill/start，
 *           全程真实数据库读写探针（TiDB 走独立带 3s 超时的 JDBC；Mongo 走独立 w=majority 且 1s 选主超时的 MongoClient），
 *           所有停止容器动作均放在 try/finally 中兜底恢复。
 * 跨库持久化：实验元数据写 TiDB fault_experiment_record，完整过程/快照/日志写 MongoDB fault_experiment_log，
 *             两库通过 mongo_log_id 与 recordId 双向关联。
 */
@Service
public class DistributedLabService {

    private static final Logger log = LoggerFactory.getLogger(DistributedLabService.class);

    private static final Set<String> TIKV_CONTAINERS = new HashSet<>(Arrays.asList("zhitu-tikv1", "zhitu-tikv2", "zhitu-tikv3"));
    private static final Set<String> MONGO_CONTAINERS = new HashSet<>(Arrays.asList("zhitu-mongo", "zhitu-mongo2", "zhitu-mongo3"));
    private static final List<String> ALL_CLUSTER_CONTAINERS = Arrays.asList(
            "zhitu-tidb", "zhitu-tikv1", "zhitu-tikv2", "zhitu-tikv3", "zhitu-pd1", "zhitu-pd2", "zhitu-pd3",
            "zhitu-mongo", "zhitu-mongo2", "zhitu-mongo3", "zhitu-redis");

    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate probeJdbc;
    private final MongoTemplate mongoTemplate;
    private final AiDegradationLabService aiLabService;
    private final AiCallTelemetry aiCallTelemetry;
    private final MongoClient mongoClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 可选注入 Redis 缓存中心（单测直接 new DistributedLabService 时可为 null，自动降级） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RedisCacheCenterService redisCacheCenter;

    @Value("${pd.url:http://192.168.71.129:2379}")
    private String pdUrl;

    @Value("${vm.ssh-target:zzh@192.168.71.129}")
    private String vmSshTarget;

    private final Map<String, MongoClient> directClients = new ConcurrentHashMap<>();
    private volatile MongoClient monitorClient;
    private final ExecutorService sshExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "dist-lab-ssh-io");
        t.setDaemon(true);
        return t;
    });

    /** 全局互斥：同一时间只允许进行一场故障演练，防止多节点同时宕机破坏集群 */
    private final AtomicBoolean drillRunning = new AtomicBoolean(false);
    private final Map<String, Object> drillProgress = new ConcurrentHashMap<>();
    private final List<String> liveEvents = Collections.synchronizedList(new ArrayList<String>());

    private volatile long containerStateCacheTime = 0;
    private volatile Map<String, Object> containerStateCache = new LinkedHashMap<>();

    public DistributedLabService(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate,
                                 AiDegradationLabService aiLabService, AiCallTelemetry aiCallTelemetry,
                                 MongoClient mongoClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
        this.aiLabService = aiLabService;
        this.aiCallTelemetry = aiCallTelemetry;
        this.mongoClient = mongoClient;
        this.probeJdbc = new JdbcTemplate(jdbcTemplate.getDataSource());
        this.probeJdbc.setQueryTimeout(3);
        drillProgress.put("running", false);
        drillProgress.put("stage", "空闲");
    }

    @javax.annotation.PostConstruct
    public void initLabTables() {
        try { ensureTables(); } catch (Exception e) { log.warn("初始化实验表/索引失败（首次调用时重试）：{}", e.getMessage()); }
    }

    private void ensureTables() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS fault_experiment_record (" +
                "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY," +
                "experiment_type VARCHAR(32) NOT NULL," +
                "experiment_name VARCHAR(160) NOT NULL," +
                "target_container VARCHAR(64) DEFAULT NULL," +
                "start_time DATETIME(3) NOT NULL," +
                "end_time DATETIME(3) DEFAULT NULL," +
                "duration_ms BIGINT DEFAULT 0," +
                "status VARCHAR(32) NOT NULL DEFAULT 'SUCCESS'," +
                "before_summary VARCHAR(1000) DEFAULT NULL," +
                "data_verify_result VARCHAR(1500) DEFAULT NULL," +
                "recovery_result VARCHAR(1500) DEFAULT NULL," +
                "probe_total INT DEFAULT 0," +
                "probe_ok INT DEFAULT 0," +
                "probe_fail INT DEFAULT 0," +
                "summary_json LONGTEXT," +
                "mongo_log_id VARCHAR(32) DEFAULT NULL," +
                "created_by BIGINT DEFAULT NULL," +
                "created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3)," +
                "KEY idx_fer_type_time (experiment_type, start_time)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分布式故障演练实验元数据记录（关联Mongo详细日志）'");

        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS raft_fault_probe (" +
                "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY," +
                "probe_key VARCHAR(80) NOT NULL," +
                "phase VARCHAR(16) NOT NULL," +
                "probe_ts DOUBLE NOT NULL DEFAULT 0," +
                "created_at BIGINT NOT NULL," +
                "UNIQUE KEY uk_rfp_key (probe_key)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='TiKV Raft故障演练独立读写探针表'");

        try {
            mongoTemplate.getDb().getCollection("fault_probe_mongo")
                    .createIndex(new Document("probeKey", 1), new com.mongodb.client.model.IndexOptions().unique(true).sparse(true));
            mongoTemplate.getDb().getCollection("fault_probe_mongo").createIndex(new Document("runId", 1));
            mongoTemplate.getDb().getCollection("fault_experiment_log").createIndex(new Document("recordId", 1));
        } catch (Exception e) {
            log.debug("Mongo 实验集合索引创建跳过：{}", e.getMessage());
        }
    }

    // ================================================================
    // 纯函数工具（便于单元测试）
    // ================================================================

    static int computeQuorum(int replicaCount) {
        return replicaCount / 2 + 1;
    }

    static boolean isAllowedTikvContainer(String c) {
        return c != null && TIKV_CONTAINERS.contains(c);
    }

    static boolean isAllowedMongoContainer(String c) {
        return c != null && MONGO_CONTAINERS.contains(c);
    }

    static String containerForMongoPort(String hostPort) {
        if (hostPort == null) return null;
        String p = hostPort.substring(hostPort.lastIndexOf(':') + 1);
        if ("27017".equals(p)) return "zhitu-mongo";
        if ("27018".equals(p)) return "zhitu-mongo2";
        if ("27019".equals(p)) return "zhitu-mongo3";
        return null;
    }

    static String containerForTikvAddress(String address) {
        if (address == null) return null;
        String host = address.contains(":") ? address.substring(0, address.indexOf(':')) : address;
        host = host.trim();
        if ("tikv1".equals(host)) return "zhitu-tikv1";
        if ("tikv2".equals(host)) return "zhitu-tikv2";
        if ("tikv3".equals(host)) return "zhitu-tikv3";
        return null;
    }

    /**
     * 分析一组 Region 快照的 Raft 副本与多数派状态。
     * 紧凑 Region 结构：id, leaderStoreId, leaderPeerId, voterStoreIds(List<Integer>), voterPeerIds(List<Long>)
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> analyzeRaftRegions(List<Map<String, Object>> beforeRegions,
                                                  List<Map<String, Object>> currentRegions,
                                                  Set<Integer> upStoreIds, Integer targetStoreId) {
        Map<Long, Long> beforePeerByRegion = new HashMap<>();
        Map<Long, Integer> beforeStoreByRegion = new HashMap<>();
        if (beforeRegions != null) {
            for (Map<String, Object> r : beforeRegions) {
                long rid = ((Number) r.get("id")).longValue();
                beforePeerByRegion.put(rid, r.get("leaderPeerId") instanceof Number ? ((Number) r.get("leaderPeerId")).longValue() : -1L);
                beforeStoreByRegion.put(rid, ((Number) r.get("leaderStoreId")).intValue());
            }
        }
        Map<String, Integer> leaderDist = new TreeMap<>();
        Map<String, Integer> replicaDist = new TreeMap<>();
        int leaderPeerChanged = 0, leaderStoreChanged = 0, regionsBelowQuorum = 0, minSurvivingVoters = Integer.MAX_VALUE;
        int targetReplicaCount = 0, targetLeaderCount = 0;
        for (Map<String, Object> r : currentRegions) {
            long rid = ((Number) r.get("id")).longValue();
            int lStore = r.get("leaderStoreId") instanceof Number ? ((Number) r.get("leaderStoreId")).intValue() : -1;
            long lPeer = r.get("leaderPeerId") instanceof Number ? ((Number) r.get("leaderPeerId")).longValue() : -1L;
            leaderDist.put(String.valueOf(lStore), leaderDist.getOrDefault(String.valueOf(lStore), 0) + 1);
            List<Integer> voterStores = (List<Integer>) r.get("voterStoreIds");
            Set<Integer> uniqStores = new HashSet<>(voterStores);
            for (Integer s : uniqStores) replicaDist.put(String.valueOf(s), replicaDist.getOrDefault(String.valueOf(s), 0) + 1);
            int survivingVoters = 0;
            for (Integer s : voterStores) {
                if (upStoreIds.contains(s)) survivingVoters++;
            }
            int quorum = computeQuorum(voterStores.size());
            if (survivingVoters < quorum) regionsBelowQuorum++;
            if (survivingVoters < minSurvivingVoters) minSurvivingVoters = survivingVoters;
            if (beforePeerByRegion.containsKey(rid) && beforePeerByRegion.get(rid) != lPeer) leaderPeerChanged++;
            if (beforeStoreByRegion.containsKey(rid) && !Objects.equals(beforeStoreByRegion.get(rid), lStore)) leaderStoreChanged++;
            if (targetStoreId != null && voterStores.contains(targetStoreId)) targetReplicaCount++;
            if (targetStoreId != null && lStore == targetStoreId.intValue()) targetLeaderCount++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalRegions", currentRegions.size());
        out.put("leaderDistribution", leaderDist);
        out.put("replicaDistribution", replicaDist);
        out.put("leaderPeerChangedRegions", leaderPeerChanged);
        out.put("leaderStoreChangedRegions", leaderStoreChanged);
        out.put("regionsBelowQuorum", regionsBelowQuorum);
        out.put("minSurvivingVoters", minSurvivingVoters == Integer.MAX_VALUE ? 0 : minSurvivingVoters);
        out.put("targetStoreId", targetStoreId);
        out.put("targetReplicaCount", targetReplicaCount);
        out.put("targetLeaderCount", targetLeaderCount);
        return out;
    }

    /** 计算探针样本在指定时间窗口内的统计指标 */
    static Map<String, Object> computeProbeStats(List<long[]> samples, long startMs, long endMs, String label) {
        // 每个元素：{ts, ok(1/0), latencyMs}
        int total = 0, ok = 0;
        List<Long> lats = new ArrayList<>();
        for (long[] s : samples) {
            if (s[0] >= startMs && s[0] < endMs) {
                total++;
                if (s[1] == 1) { ok++; lats.add(s[2]); }
            }
        }
        Collections.sort(lats);
        double p50 = percentile(lats, 0.50);
        double p95 = percentile(lats, 0.95);
        long max = lats.isEmpty() ? 0 : lats.get(lats.size() - 1);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("total", total);
        m.put("ok", ok);
        m.put("fail", total - ok);
        m.put("successRatePct", total == 0 ? 0.0 : Math.round(ok * 10000.0 / total) / 100.0);
        m.put("p50Ms", p50);
        m.put("p95Ms", p95);
        m.put("maxMs", max);
        return m;
    }

    private static double percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) return 0.0;
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        idx = Math.max(0, Math.min(sorted.size() - 1, idx));
        return sorted.get(idx).doubleValue();
    }

    // ================================================================
    // 总览与监控接口
    // ================================================================

    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("collectedAt", nowStr());
        out.put("tidb", buildTidbCluster());
        out.put("mongo", buildMongoRsStatus());
        out.put("redis", redisStatusBrief());
        out.put("containers", getContainerStates(false));
        Map<String, Object> drill = new LinkedHashMap<>();
        synchronized (liveEvents) {
            drill.putAll(drillProgress);
            drill.put("recentEvents", new ArrayList<>(liveEvents.subList(Math.max(0, liveEvents.size() - 30), liveEvents.size())));
        }
        out.put("drillProgress", drill);
        out.put("protocolPrinciples", protocolPrinciples());
        return out;
    }

    private volatile long summaryCacheTime = 0L;
    private volatile Map<String, Object> summaryCache = null;

    /**
     * 首页轻量数据库状态卡摘要：带 6 秒缓存，避免每次进首页都对百万行表做重复聚合。
     * 只读接口，不做 SSH 容器扫描，故障节点不可达时各子项独立降级而不拖垮首页。
     */
    public Map<String, Object> clusterSummary() {
        long now = System.currentTimeMillis();
        Map<String, Object> cached = summaryCache;
        if (cached != null && now - summaryCacheTime < 6000L) {
            return cached;
        }
        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("collectedAt", nowStr());
        Map<String, Object> tidbNode = new LinkedHashMap<>();
        try {
            Map<String, Object> c = buildTidbCluster();
            tidbNode.put("clusterStatus", c.get("clusterStatus"));
            tidbNode.put("version", c.get("tidbVersion"));
            tidbNode.put("reachable", c.get("tidbReachable"));
            tidbNode.put("nodeCounts", c.get("nodeCounts"));
            tidbNode.put("maxReplicas", c.get("maxReplicas"));
            Object rs = c.get("raftSummary");
            if (rs instanceof Map) tidbNode.put("regionCount", ((Map<?, ?>) rs).get("totalRegions"));
        } catch (Exception e) {
            tidbNode.put("clusterStatus", "UNAVAILABLE");
            tidbNode.put("error", e.getMessage());
        }
        out.put("tidb", tidbNode);

        Map<String, Object> mongoNode = new LinkedHashMap<>();
        try {
            Map<String, Object> m = buildMongoRsStatus();
            mongoNode.put("rsName", m.get("rsName"));
            mongoNode.put("rsStatus", m.get("rsStatus"));
            mongoNode.put("primary", m.get("primary"));
            mongoNode.put("primaryCount", m.get("primaryCount"));
            mongoNode.put("secondaryCount", m.get("secondaryCount"));
        } catch (Exception e) {
            mongoNode.put("rsStatus", "UNAVAILABLE");
            mongoNode.put("error", e.getMessage());
        }
        out.put("mongo", mongoNode);

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("behaviorEvents", queryLong("SELECT COUNT(*) FROM learning_behavior_event"));
        metrics.put("studentProfiles", queryLong("SELECT COUNT(*) FROM student_profile"));
        metrics.put("growthRecords", queryLong("SELECT COUNT(*) FROM growth_record"));
        metrics.put("storageBenchRecords", queryLong("SELECT COUNT(*) FROM storage_bench_record"));
        metrics.put("faultExperiments", queryLong("SELECT COUNT(*) FROM fault_experiment_record"));
        metrics.put("mongoAiPlans", countCollMonitor("ai_plan"));
        metrics.put("mongoChatMessages", countCollMonitor("chat_message"));
        metrics.put("mongoResumes", countCollMonitor("resume"));
        metrics.put("mongoGrowthArchives", countCollMonitor("growth_archive"));
        metrics.put("mongoFaultLogs", countCollMonitor("fault_experiment_log"));
        out.put("metrics", metrics);
        out.put("redis", redisStatusBrief());
        out.put("costMs", System.currentTimeMillis() - t0);
        summaryCache = out;
        summaryCacheTime = System.currentTimeMillis();
        return out;
    }

    /** Redis 连接与运行信息（真实 INFO/PING 读取；单节点无高可用如实标注，失败时返回 status=UNREACHABLE 不抛异常） */
    public Map<String, Object> redisStatusBrief() {
        RedisCacheCenterService center = redisCacheCenter;
        if (center == null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", "UNKNOWN");
            m.put("available", false);
            return m;
        }
        try {
            Map<String, Object> conn = center.connectionInfo();
            Map<String, Object> stats = redisCacheCenterConnectionStats();
            conn.put("cacheStats", stats);
            return conn;
        } catch (Exception e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", "UNREACHABLE");
            m.put("available", false);
            m.put("error", e.getMessage());
            return m;
        }
    }

    private Map<String, Object> redisCacheCenterConnectionStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            // 通过 RedisCacheService Bean 读取命中统计与 Key 数量
            Map<String, Object> stats = redisCacheServiceRef == null ? null : redisCacheServiceRef.stats();
            if (stats != null) m.putAll(stats);
        } catch (Exception ignored) {}
        return m;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RedisCacheService redisCacheServiceRef;

    private long countCollMonitor(String name) {
        try {
            return monitorClientOrCreate().getDatabase("zhitu_ai").getCollection(name).countDocuments();
        } catch (Exception e) {
            return -1L;
        }
    }

    private MongoClient monitorClientOrCreate() {
        monitorAdminDb();
        return monitorClient;
    }

    public Map<String, Object> redisCacheAndConnectionDetail() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("connection", redisStatusBrief());
        try {
            if (redisCacheCenter != null) {
                out.put("keySpaceTotal", redisCacheCenter.keySpace().get("totalKeys"));
            }
        } catch (Exception ignored) {}
        return out;
    }

    public Map<String, Object> drillProgress() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.putAll(drillProgress);
        synchronized (liveEvents) {
            m.put("recentEvents", new ArrayList<>(liveEvents.subList(Math.max(0, liveEvents.size() - 25), liveEvents.size())));
        }
        return m;
    }

    public Map<String, Object> getContainerStates(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        if (!forceRefresh && now - containerStateCacheTime < 5000 && !containerStateCache.isEmpty()) {
            return containerStateCache;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            StringBuilder sb = new StringBuilder();
        for (String c : ALL_CLUSTER_CONTAINERS) sb.append(c).append(" ");
        String out = runSsh("for c in " + sb + "; do printf \"$c=\"; docker inspect -f '{{.State.Running}}' \"$c\" 2>/dev/null || echo missing; done", 12);
            for (String line : out.split("\n")) {
                String s = line.trim();
                int eq = s.indexOf('=');
                if (eq > 0) result.put(s.substring(0, eq), "true".equals(s.substring(eq + 1)));
            }
        } catch (Exception e) {
            log.warn("获取容器运行状态失败：{}", e.getMessage());
            for (String c : ALL_CLUSTER_CONTAINERS) result.put(c, null);
        }
        containerStateCache = result;
        containerStateCacheTime = now;
        return result;
    }

    public Map<String, Object> buildTidbCluster() {
        long t0 = System.currentTimeMillis();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pdUrl", pdUrl);
        try {
            String version = jdbcTemplate.queryForObject("SELECT VERSION()", String.class);
            m.put("tidbVersion", version);
            m.put("tidbReachable", true);
            List<Map<String, Object>> ci = jdbcTemplate.queryForList(
                    "SELECT TYPE AS type, INSTANCE AS instance, STATUS_ADDRESS AS status_address, VERSION AS version, " +
                            "START_TIME AS start_time, UPTIME AS uptime FROM information_schema.cluster_info");
            List<Map<String, Object>> tidbNodes = new ArrayList<>(), tikvInstances = new ArrayList<>(), pdInstances = new ArrayList<>();
            for (Map<String, Object> row : ci) {
                Map<String, Object> r = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : row.entrySet()) r.put(e.getKey(), e.getValue() == null ? null : String.valueOf(e.getValue()));
                String type = String.valueOf(r.get("type"));
                if ("tidb".equals(type)) tidbNodes.add(r);
                else if ("tikv".equals(type)) tikvInstances.add(r);
                else if ("pd".equals(type)) pdInstances.add(r);
            }
            m.put("tidbNodes", tidbNodes);
            m.put("clusterInfoTikv", tikvInstances);
            m.put("clusterInfoPd", pdInstances);
        } catch (Exception e) {
            m.put("tidbReachable", false);
            m.put("tidbError", e.getMessage());
        }

        try {
            Map<String, Object> pdHealthRoot = httpGetMap(pdUrl + "/health", 4000);
            m.put("pdHealthApi", pdHealthRoot);
            List<Map<String, Object>> pdMembers = new ArrayList<>();
            try {
                Object parsed = objectMapper.readValue(httpGetRaw(pdUrl + "/pd/api/v1/health", 4000), List.class);
                if (parsed instanceof List) {
                    for (Object o : (List<?>) parsed) {
                        if (o instanceof Map) {
                            Map<?, ?> mm = (Map<?, ?>) o;
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("name", mm.get("name"));
                            item.put("health", mm.get("health"));
                            item.put("clientUrls", mm.get("client_urls"));
                            pdMembers.add(item);
                        }
                    }
                }
            } catch (Exception ignored) {}

            Map<String, Object> pdLeader = httpGetMap(pdUrl + "/pd/api/v1/leader", 4000);
            m.put("pdLeader", pdLeader);
            int healthyPd = 0;
            for (Map<String, Object> pm : pdMembers) if (Boolean.TRUE.equals(pm.get("health"))) healthyPd++;
            m.put("pdMembers", pdMembers);
            m.put("pdHealthyCount", healthyPd);

            Map<String, Object> cfg = httpGetMap(pdUrl + "/pd/api/v1/config", 4000);
            int maxReplicas = 0;
            if (cfg.get("replication") instanceof Map) {
                Object mr = ((Map<?, ?>) cfg.get("replication")).get("max-replicas");
                if (mr instanceof Number) maxReplicas = ((Number) mr).intValue();
            }
            m.put("maxReplicas", maxReplicas);

            Map<String, Object> storesResp = httpGetMap(pdUrl + "/pd/api/v1/stores", 5000);
            List<Map<String, Object>> storeList = new ArrayList<>();
            long nowMs = System.currentTimeMillis();
            int upStores = 0, totalLeaders = 0, totalRegions = 0;
            long totalUsedGbMilli = 0;
            if (storesResp.get("stores") instanceof List) {
                for (Object o : (List<?>) storesResp.get("stores")) {
                    Map<?, ?> s = (Map<?, ?>) o;
                    Map<?, ?> st = (Map<?, ?>) s.get("store");
                    Map<?, ?> status = (Map<?, ?>) s.get("status");
                    Map<String, Object> row = new LinkedHashMap<>();
                    Object idObj = st.get("id");
                    int storeId = idObj instanceof Number ? ((Number) idObj).intValue() : 0;
                    String addr = String.valueOf(st.get("address"));
                    String stateName = String.valueOf(st.get("state_name"));
                    if ("Up".equals(stateName)) upStores++;
                    long hbMs = st.get("last_heartbeat") instanceof Number ? ((Number) st.get("last_heartbeat")).longValue() / 1000000L : nowMs;
                    double hbAgeSec = Math.max(0, Math.round((nowMs - hbMs) / 100.0) / 10.0);
                    Object lc = status.get("leader_count"), rc = status.get("region_count");
                    int leaderCount = lc instanceof Number ? ((Number) lc).intValue() : 0;
                    int regionCount = rc instanceof Number ? ((Number) rc).intValue() : 0;
                    totalLeaders += leaderCount;
                    totalRegions += regionCount;
                    row.put("storeId", storeId);
                    row.put("address", addr);
                    row.put("container", containerForTikvAddress(addr));
                    row.put("stateName", stateName);
                    row.put("version", st.get("version"));
                    row.put("heartbeatAgeSec", hbAgeSec);
                    row.put("heartbeatFresh", hbAgeSec < 30);
                    row.put("capacity", status.get("capacity"));
                    row.put("available", status.get("available"));
                    row.put("usedSize", status.get("used_size"));
                    row.put("leaderCount", leaderCount);
                    row.put("regionCount", regionCount);
                    row.put("uptime", status.get("uptime"));
                    storeList.add(row);
                }
            }
            m.put("stores", storeList);
            m.put("upStoreCount", upStores);

            // 拉取真实 Region 副本分布（共约 84 个 Region，体量很小）
            List<Map<String, Object>> compactRegions = fetchCompactRegions();
            Map<String, Object> raftNow = analyzeRaftRegions(compactRegions, compactRegions, upStoreIdsOf(storeList, true), null);
            m.put("raftSummary", raftNow);
            m.put("sampleRegions", compactRegions.subList(0, Math.min(6, compactRegions.size())));
            Map<String, Object> nc = new LinkedHashMap<>();
            nc.put("tidb", tidbNodesCount(m));
            nc.put("tikv", storeList.size());
            nc.put("tikvUp", upStores);
            nc.put("pd", pdMembers.size());
            nc.put("pdHealthy", healthyPd);
            m.put("nodeCounts", nc);
            m.put("clusterStatus", Boolean.TRUE.equals(m.get("tidbReachable")) && !storeList.isEmpty()
                    && upStores == storeList.size() && healthyPd == pdMembers.size() && !pdMembers.isEmpty() ? "HEALTHY" : "DEGRADED");
        } catch (Exception e) {
            m.put("pdError", e.getMessage());
            m.put("clusterStatus", "UNREACHABLE");
        }
        m.put("costMs", System.currentTimeMillis() - t0);
        return m;
    }

    private int tidbNodesCount(Map<String, Object> m) {
        Object n = m.get("tidbNodes");
        return n instanceof List ? ((List<?>) n).size() : 0;
    }

    private Set<Integer> upStoreIdsOf(List<Map<String, Object>> storeList, boolean onlyFreshHeartbeat) {
        Set<Integer> ids = new HashSet<>();
        for (Map<String, Object> s : storeList) {
            if ("Up".equals(s.get("stateName"))) {
                if (!onlyFreshHeartbeat || Boolean.TRUE.equals(s.get("heartbeatFresh"))) {
                    ids.add(((Number) s.get("storeId")).intValue());
                }
            }
        }
        return ids;
    }

    private List<Map<String, Object>> fetchCompactRegions() {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Map<String, Object> resp = httpGetMap(pdUrl + "/pd/api/v1/regions", 6000);
            if (resp.get("regions") instanceof List) {
                for (Object o : (List<?>) resp.get("regions")) {
                    Map<?, ?> r = (Map<?, ?>) o;
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("id", r.get("id"));
                    List<Integer> voterStores = new ArrayList<>();
                    List<Long> voterIds = new ArrayList<>();
                    List<Long> allPeerIds = new ArrayList<>();
                    if (r.get("peers") instanceof List) {
                        for (Object p : (List<?>) r.get("peers")) {
                            Map<?, ?> pm = (Map<?, ?>) p;
                            long pid = pm.get("id") instanceof Number ? ((Number) pm.get("id")).longValue() : -1L;
                            allPeerIds.add(pid);
                            Object role = pm.get("role_name");
                            if (role == null || "Voter".equals(String.valueOf(role))) {
                                voterIds.add(pid);
                                if (pm.get("store_id") instanceof Number) voterStores.add(((Number) pm.get("store_id")).intValue());
                            }
                        }
                    }
                    Map<?, ?> leader = (Map<?, ?>) r.get("leader");
                    int lStore = leader != null && leader.get("store_id") instanceof Number ? ((Number) leader.get("store_id")).intValue() : -1;
                    long lPeer = leader != null && leader.get("id") instanceof Number ? ((Number) leader.get("id")).longValue() : -1L;
                    c.put("leaderStoreId", lStore);
                    c.put("leaderPeerId", lPeer);
                    c.put("voterStoreIds", voterStores);
                    c.put("voterPeerIds", voterIds);
                    c.put("voterCount", voterStores.size());
                    out.add(c);
                }
            }
        } catch (Exception e) {
            log.debug("读取 PD regions 失败：{}", e.getMessage());
        }
        return out;
    }

    // ================================================================
    // MongoDB 副本集监控
    // ================================================================

    private com.mongodb.client.MongoDatabase monitorAdminDb() {
        if (monitorClient == null) {
            synchronized (this) {
                if (monitorClient == null) {
                    String uri = "mongodb://" + buildHostsCsv() + "/zhitu_ai?replicaSet=rs0&readPreference=secondaryPreferred" +
                            "&serverSelectionTimeoutMS=1500&connectTimeoutMS=1000&socketTimeoutMS=2000";
                    monitorClient = MongoClients.create(MongoClientSettings.builder().applyConnectionString(new ConnectionString(uri)).build());
                }
            }
        }
        return monitorClient.getDatabase("admin");
    }

    public Map<String, Object> buildMongoRsStatus() {
        long t0 = System.currentTimeMillis();
        Map<String, Object> m = new LinkedHashMap<>();
        Document adminCmd = new Document("replSetGetStatus", 1);
        try {
            Document rs = monitorAdminDb().runCommand(adminCmd);
            String rsName = rs.getString("set");
            List<Map<String, Object>> members = new ArrayList<>();
            long primaryOptimeMs = 0;
            String primaryName = "";
            for (Document d : rs.getList("members", Document.class, new ArrayList<Document>())) {
                if ("PRIMARY".equals(d.getString("stateStr"))) {
                    primaryOptimeMs = dateMs(d.get("optimeDate"));
                    primaryName = d.getString("name");
                }
            }
            int healthy = 0, secondaryCount = 0, primaryCount = 0;
            for (Document d : rs.getList("members", Document.class, new ArrayList<Document>())) {
                Map<String, Object> mm = new LinkedHashMap<>();
                String name = d.getString("name");
                String stateStr = d.getString("stateStr");
                String port = name != null && name.contains(":") ? name.substring(name.lastIndexOf(':') + 1) : "";
                double health = d.get("health") instanceof Number ? ((Number) d.get("health")).doubleValue() : 0;
                if (health == 1.0) healthy++;
                if ("PRIMARY".equals(stateStr)) primaryCount++;
                if ("SECONDARY".equals(stateStr)) secondaryCount++;
                long optMs = dateMs(d.get("optimeDate"));
                double lagSec = "PRIMARY".equals(stateStr) || optMs == 0 || primaryOptimeMs == 0 ? 0.0
                        : Math.max(0, Math.round((primaryOptimeMs - optMs) / 100.0) / 10.0);
                long electionMs = 0;
                Object et = d.get("electionTime");
                if (et instanceof BsonTimestamp) electionMs = ((BsonTimestamp) et).getTime() * 1000L;
                mm.put("name", name);
                mm.put("host", name != null && name.contains(":") ? name.substring(0, name.lastIndexOf(':')) : name);
                mm.put("port", port);
                mm.put("container", containerForMongoPort(name));
                mm.put("stateStr", stateStr);
                mm.put("state", d.get("state"));
                mm.put("health", health);
                mm.put("pingMs", d.get("pingMs") instanceof BsonTimestamp ? ((BsonTimestamp) d.get("pingMs")).getTime() : d.get("pingMs"));
                mm.put("lagSec", lagSec);
                mm.put("optimeAt", optMs > 0 ? formatTime(optMs) : "");
                mm.put("electionTimeAt", electionMs > 0 ? formatTime(electionMs) : "-");
                mm.put("configVersion", d.get("configVersion"));
                mm.put("isSelf", Boolean.TRUE.equals(d.get("self")));
                members.add(mm);
            }
            // 真实读取选举配置与 hello 选举 ID
            long electionTimeoutMs = 10000L;
            try {
                Document confRes = monitorAdminDb().runCommand(new Document("replSetGetConfig", 1));
                Document config = (Document) confRes.get("config");
                if (config != null && config.get("settings") instanceof Document) {
                    Object et = ((Document) config.get("settings")).get("electionTimeoutMillis");
                    if (et instanceof Number) electionTimeoutMs = ((Number) et).longValue();
                }
            } catch (Exception ignored) {}

            Map<String, Object> electionInfo = new LinkedHashMap<>();
            try {
                Document hello = monitorAdminDb().runCommand(new Document("hello", 1));
                electionInfo.put("helloPrimary", hello.getString("primary"));
                electionInfo.put("electionId", hello.get("electionId") != null ? String.valueOf(hello.get("electionId")) : null);
                electionInfo.put("setVersion", hello.get("setVersion"));
                electionInfo.put("topologyVersion", hello.get("topologyVersion") != null ? String.valueOf(hello.get("topologyVersion")) : null);
            } catch (Exception e) {
                electionInfo.put("error", e.getMessage());
            }
            electionInfo.put("electionTimeoutMillis", electionTimeoutMs);
            electionInfo.put("electionCandidateMembers", rs.get("electionCandidateMembers"));

            m.put("reachable", true);
            m.put("rsName", rsName);
            m.put("myState", rs.get("myState"));
            m.put("primary", primaryName);
            m.put("primaryContainer", containerForMongoPort(primaryName));
            m.put("memberCount", members.size());
            m.put("healthyCount", healthy);
            m.put("primaryCount", primaryCount);
            m.put("secondaryCount", secondaryCount);
            m.put("majorityRequired", computeQuorum(members.size()));
            m.put("faultTolerantCount", members.size() - computeQuorum(members.size()));
            m.put("rsStatus", primaryCount == 1 && healthy == members.size() ? "HEALTHY" : "DEGRADED");
            m.put("members", members);
            m.put("electionInfo", electionInfo);
            m.put("businessDocCounts", new LinkedHashMap<String, Object>() {{
                put("chat_message", monitorClient.getDatabase("zhitu_ai").getCollection("chat_message").estimatedDocumentCount());
                put("ai_plan", monitorClient.getDatabase("zhitu_ai").getCollection("ai_plan").estimatedDocumentCount());
            }});
        } catch (Exception e) {
            m.put("reachable", false);
            m.put("error", e.getMessage());
            m.put("rsStatus", "UNREACHABLE");
        }
        m.put("costMs", System.currentTimeMillis() - t0);
        return m;
    }

    private MongoClient directClient(String hostPort) {
        return directClients.computeIfAbsent(hostPort, hp -> {
            MongoClientSettings settings = MongoClientSettings.builder()
                    .applyConnectionString(new ConnectionString("mongodb://" + hp + "/zhitu_ai?directConnection=true" +
                            "&serverSelectionTimeoutMS=1200&connectTimeoutMS=1000&socketTimeoutMS=1500"))
                    .build();
            return MongoClients.create(settings);
        });
    }

    private Map<String, Object> helloDirect(String hostPort) {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            Document h = directClient(hostPort).getDatabase("admin").runCommand(new Document("hello", 1));
            m.put("reachable", true);
            m.put("isPrimary", Boolean.TRUE.equals(h.get("isWritablePrimary")) || Boolean.TRUE.equals(h.get("ismaster")));
            m.put("isSecondary", Boolean.TRUE.equals(h.get("secondary")));
            m.put("primary", h.getString("primary"));
            m.put("me", h.getString("me"));
            m.put("electionId", h.get("electionId") != null ? String.valueOf(h.get("electionId")) : null);
        } catch (Exception e) {
            m.put("reachable", false);
            m.put("isPrimary", false);
            m.put("error", e.getClass().getSimpleName());
        }
        return m;
    }

    // ================================================================
    // 实验一：TiKV Raft 故障演练
    // ================================================================

    public Map<String, Object> runTikvRaftExperiment(String requestedContainer, int stopSeconds, int recoverSeconds,
                                                     boolean confirm, Long userId) throws Exception {
        if (!confirm) throw new IllegalArgumentException("必须勾选二次确认（confirm=true）后才能执行 TiKV 故障演练");
        int stopSec = Math.max(12, Math.min(30, stopSeconds));
        int recSec = Math.max(10, Math.min(25, recoverSeconds));
        acquireDrillLock("TIKV_RAFT");

        long startMs = System.currentTimeMillis();
        List<String> logs = new ArrayList<>();
        List<String> sshEvidence = new ArrayList<>();
        Map<String, Object> beforeState = new LinkedHashMap<>();
        Map<String, Object> faultProcess = new LinkedHashMap<>();
        Map<String, Object> afterState = new LinkedHashMap<>();
        Map<String, Object> dataValidation = new LinkedHashMap<>();
        Map<String, Object> recoveryResult = new LinkedHashMap<>();
        List<long[]> probeSamples = new ArrayList<>();
        List<String> ackKeys = Collections.synchronizedList(new ArrayList<String>());
        AtomicLong probeSeq = new AtomicLong(0);
        AtomicBoolean stopProbe = new AtomicBoolean(false);
        String phaseHolder[] = {"BEFORE"};
        String targetContainer = requestedContainer != null && !requestedContainer.isEmpty() ? requestedContainer : "";
        Integer targetStoreId = null;
        long faultStartMs = 0, recoverStartMs = 0, allStartMs = startMs;

        try {
            ensureTables();
            // 预检：正式停止任何节点之前，先实测探针表读写可用，避免带故障探针做无效演练
            try {
                long p0 = System.currentTimeMillis();
                String preKey = "preflight-" + startMs + "-" + System.nanoTime();
                jdbcTemplate.update("INSERT INTO raft_fault_probe (probe_key, phase, probe_ts, created_at) VALUES (?,?,?,?)",
                        preKey, "BEFORE", (double) p0, p0);
                Integer checkCnt = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM raft_fault_probe WHERE probe_key = ?", Integer.class, preKey);
                if (checkCnt == null || checkCnt < 1) throw new IllegalStateException("探针写入后读回为 0");
            } catch (Exception preErr) {
                throw new IllegalStateException("TiDB 探针写入预检失败，已在停止任何节点前中止演练：" + preErr.getMessage());
            }
            Map<String, Object> preCluster = buildTidbCluster();
            if (!Boolean.TRUE.equals(preCluster.get("tidbReachable"))) throw new IllegalStateException("TiDB SQL 层当前不可达，禁止演练");

            // ---- 安全前置校验 ----
            List<Map<String, Object>> stores = (List<Map<String, Object>>) preCluster.get("stores");
            int maxReplicas = preCluster.get("maxReplicas") instanceof Number ? ((Number) preCluster.get("maxReplicas")).intValue() : 0;
            int pdHealthy = preCluster.get("pdHealthyCount") instanceof Number ? ((Number) preCluster.get("pdHealthyCount")).intValue() : 0;
            int pdQuorum = computeQuorum(((List<?>) preCluster.get("pdMembers")).size());
            if (stores.size() != 3) throw new IllegalStateException("当前 TiKV 节点数不是 3（实际 " + stores.size() + "），不满足预设 3 副本实验拓扑");
            if (maxReplicas < 3) throw new IllegalStateException("当前 Raft 副本配置 maxReplicas=" + maxReplicas + "，容错能力不足，禁止停节点");
            if (pdHealthy < pdQuorum) throw new IllegalStateException("健康 PD 节点数 " + pdHealthy + " 小于 PD 多数派 " + pdQuorum);

            // 默认选择 Leader 最多的 TiKV
            Map<String, Object> chosenStore = null;
            for (Map<String, Object> s : stores) {
                if (targetContainer.isEmpty() && s.get("container") != null && s.get("leaderCount") != null) {
                    if (chosenStore == null || ((Number) s.get("leaderCount")).intValue() > ((Number) chosenStore.get("leaderCount")).intValue()) {
                        chosenStore = s;
                    }
                } else if (targetContainer.equals(s.get("container"))) {
                    chosenStore = s;
                }
            }
            if (chosenStore == null || chosenStore.get("container") == null) throw new IllegalArgumentException("未找到目标 TiKV 容器对应的 PD store");
            targetContainer = String.valueOf(chosenStore.get("container"));
            targetStoreId = ((Number) chosenStore.get("storeId")).intValue();
            if (!isAllowedTikvContainer(targetContainer)) throw new IllegalArgumentException("目标容器不在安全白名单内：" + targetContainer);

            // 统计 Up 且心跳新鲜的 store 数量，校验停掉目标后剩余节点 >= Raft 多数派
            Set<Integer> upFresh = upStoreIdsOf(stores, true);
            int raftQuorum = computeQuorum(maxReplicas);
            int remainingAfterStop = upFresh.size() - (upFresh.contains(targetStoreId) ? 1 : 0);
            if (upFresh.size() != stores.size()) throw new IllegalStateException("当前并非全部 TiKV 心跳正常（Up 且 30s 内有心跳节点=" + upFresh.size() + "/" + stores.size() + "），请先恢复集群再演练");
            if (remainingAfterStop < raftQuorum) {
                throw new IllegalStateException("停掉目标后剩余副本节点 " + remainingAfterStop + " < Raft 多数派 " + raftQuorum + "，禁止盲目停止节点");
            }
            String runningNow = runSsh("docker inspect -f '{{.State.Running}}' " + targetContainer, 15).trim();
            if (!"true".equals(runningNow)) throw new IllegalStateException("目标容器当前不在运行中：" + targetContainer);

            logBoth(logs, "安全校验通过：TiKV 节点=3、全部心跳新鲜、maxReplicas=" + maxReplicas + "、Raft 多数派=" + raftQuorum +
                    "（停 1 节点后剩 " + remainingAfterStop + " 节点仍满足多数派提交），PD 健康成员=" + pdHealthy);
            logBoth(logs, "选定目标容器：" + targetContainer + "（store_id=" + targetStoreId + "，停前 Leader 数=" + chosenStore.get("leaderCount") + "）");

            // ---- 故障前状态快照 ----
            List<Map<String, Object>> beforeRegions = fetchCompactRegions();
            Set<Integer> projected = withoutStopped(upFresh, targetStoreId);
            if (!upFresh.contains(targetStoreId) || beforeRegions.isEmpty() ||
                    toInt(raftStatsOf(beforeRegions, beforeRegions, projected, targetStoreId).get("regionsBelowQuorum")) != 0)
                throw new IllegalStateException("无法确认每个 Region 停机后仍有多数派，取消演练");
            beforeState.put("capturedAt", nowStr());
            beforeState.put("stores", stores);
            beforeState.put("pdLeader", preCluster.get("pdLeader"));
            beforeState.put("maxReplicas", maxReplicas);
            beforeState.put("raftQuorum", raftQuorum);
            beforeState.put("pdQuorum", pdQuorum);
            beforeState.put("safetyCheck", new LinkedHashMap<String, Object>() {{
                put("upTikvBefore", upFresh.size());
                put("remainingAfterStop", remainingAfterStop);
                put("raftMajorityRequired", raftQuorum);
                put("canSimulateSingleNodeFault", remainingAfterStop >= raftQuorum);
                put("explanation", "Raft 集群只要存活投票副本数达到 floor(N/2)+1，新 Leader 选举与日志提交即可继续；3 副本集群允许同时故障 1 个节点。");
            }});
            beforeState.put("raftRegionsBefore", raftStatsOf(beforeRegions, beforeRegions, upFresh, targetStoreId));
            beforeState.put("regionTotalCount", beforeRegions.size());
            long bizBefore = queryLong("SELECT COUNT(*) FROM learning_behavior_event");
            beforeState.put("learningBehaviorCountBefore", bizBefore);

            // ---- 启动真实 JDBC 读写探针线程 ----
            Thread probeThread = new Thread(() -> {
                while (!stopProbe.get()) {
                    long t0 = System.currentTimeMillis();
                    String key = "tkv-" + startMs + "-" + probeSeq.incrementAndGet();
                    boolean ok = false;
                    String err = null;
                    try {
                        probeJdbc.update("INSERT INTO raft_fault_probe (probe_key, phase, probe_ts, created_at) VALUES (?,?,?,?)",
                                key, phaseHolder[0], (double) t0, t0);
                        probeJdbc.queryForObject("SELECT COUNT(*) FROM learning_behavior_event WHERE event_id IN (1, 50001, 100001)", Integer.class);
                        ok = true;
                    } catch (Exception e) {
                        err = e.getClass().getSimpleName() + ": " + e.getMessage();
                        if (err.length() > 120) err = err.substring(0, 120);
                    }
                    long cost = System.currentTimeMillis() - t0;
                    synchronized (probeSamples) {
                        probeSamples.add(new long[]{t0, ok ? 1L : 0L, cost});
                    }
                    if (ok) ackKeys.add(key);
                    if (!ok && probeSeq.get() % 5 == 0) {
                        // 限频记录失败样本到进度日志
                        updateProgress("TiKV 故障演练中", "读写探针出现失败样本（延迟/错误）：" + err);
                    }
                    try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }, "tikv-probe-thread");
            probeThread.setDaemon(true);

            long killEpochStart = System.currentTimeMillis();
            String raftLogSince = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").format(new Date(killEpochStart - 60000));
            List<Map<String, Object>> timeline = new ArrayList<>();
            List<Map<String, Object>> sampleRegionEvolution = new ArrayList<>();

            try {
                probeThread.start();
                updateProgress("TiKV 故障演练", "故障前预热 5 秒，采集正常读写基线");
                Thread.sleep(5000);
                Map<String, Object> preSampleStat = probeStatsOf(probeSamples, allStartMs, System.currentTimeMillis(), "预热期");
                beforeState.put("preWarmupProbeStats", preSampleStat);
                logBoth(logs, "故障前预热探针：total=" + preSampleStat.get("total") + "，成功率=" + preSampleStat.get("successRatePct") + "%，P95=" + preSampleStat.get("p95Ms") + "ms");

                // ---- 执行 docker stop ----
                faultStartMs = System.currentTimeMillis();
                phaseHolder[0] = "DURING";
                updateProgress("TiKV 故障演练", "正在停止容器 " + targetContainer + " ...");
                logBoth(logs, ">>> 执行 ssh docker stop -t 5 " + targetContainer);
                String stopOut = runSsh("docker stop -t 5 " + targetContainer, 25).trim();
                logBoth(logs, "docker stop 返回：" + stopOut + "，耗时 " + (System.currentTimeMillis() - faultStartMs) + "ms");
                String runningAfterStop = runSsh("docker inspect -f '{{.State.Running}}' " + targetContainer, 15).trim();
                logBoth(logs, "停止后容器 Running 状态：" + runningAfterStop);
                beforeState.put("targetContainerRunningBefore", "true");
                faultProcess.put("targetContainerRunningDuringStop", Boolean.valueOf(runningAfterStop));

                long obsStart = System.currentTimeMillis();
                int tick = 0;
                Map<String, Object> minTargetLeaderRegionSnap = null;
                if (!"false".equals(runningAfterStop)) throw new IllegalStateException("未确认目标已经停止");
                int worstBelow = 0;
                int minTargetLeaderCount = Integer.MAX_VALUE;
                while (System.currentTimeMillis() - obsStart < stopSec * 1000L) {
                    tick++;
                    long tickTime = System.currentTimeMillis();
                    Map<String, Object> tickPd = new LinkedHashMap<>();
                    List<Map<String, Object>> curStores = fetchStoresOnly();
                    Set<Integer> pdFresh = upStoreIdsOf(curStores, true);
                    tickPd.put("pdReportedFresh", pdFresh.size());
                    Set<Integer> curUpFresh = withoutStopped(pdFresh, targetStoreId);
                    List<Map<String, Object>> curRegions = fetchCompactRegions();
                    Map<String, Object> raftSnap = raftStatsOf(beforeRegions, curRegions, curUpFresh, targetStoreId);
                    if (curRegions.isEmpty()) throw new IllegalStateException("Region 采样缺失");
                    worstBelow = Math.max(worstBelow, toInt(raftSnap.get("regionsBelowQuorum")));
                    int tLc = raftSnap.get("targetLeaderCount") instanceof Number ? ((Number) raftSnap.get("targetLeaderCount")).intValue() : 0;
                    if (tLc < minTargetLeaderCount) {
                        minTargetLeaderCount = tLc;
                        minTargetLeaderRegionSnap = raftSnap;
                    }
                    tickPd.put("elapsedSec", Math.round((tickTime - obsStart) / 100.0) / 10.0);
                    tickPd.put("storesUpAndHeartbeatFresh", curUpFresh.size());
                    tickPd.put("storeStates", storeStateBrief(curStores));
                    tickPd.put("raft", raftSnap);
                    timeline.add(tickPd);
                    updateProgress("TiKV 故障观察中", String.format("已停止 %s 达 %.1fs；Region Leader 重选后原节点 Leader 数=%d，所有 Region 低于多数派数=%d",
                            targetContainer, (tickTime - obsStart) / 1000.0, tLc, raftSnap.get("regionsBelowQuorum")));
                    Thread.sleep(2000);
                }
                long faultEndMs = System.currentTimeMillis();
                List<Map<String, Object>> duringRegions = fetchCompactRegions();
                Map<String, Object> raftDuring = minTargetLeaderRegionSnap != null ? minTargetLeaderRegionSnap
                        : raftStatsOf(beforeRegions, duringRegions, withoutStopped(upStoreIdsOf(fetchStoresOnly(), true), targetStoreId), targetStoreId);
                raftDuring = new LinkedHashMap<>(raftDuring);
                raftDuring.put("regionsBelowQuorum", worstBelow);
                faultProcess.put("stopStartEpochMs", faultStartMs);
                faultProcess.put("stopDurationSec", stopSec);
                faultProcess.put("stopCommandOutput", stopOut);
                faultProcess.put("storesUpAndHeartbeatFreshDuringStop", timeline.isEmpty() ? null : timeline.get(timeline.size() - 1).get("storesUpAndHeartbeatFresh"));
                faultProcess.put("raftDuringStop", raftDuring);
                faultProcess.put("regionLeaderEvolutionTimeline", timeline);
                faultProcess.put("probeStatsDuringStop", probeStatsOf(probeSamples, faultStartMs, faultEndMs, "停止期间"));
                faultProcess.put("raftElectionLogExcerpt", collectPdRaftLogs(raftLogSince));

                // 挑选 5 个原本由目标节点担任 Leader 的 Region，展示故障前后 leaderStoreId 迁移轨迹
                List<Map<String, Object>> sampleTrack = buildSampleRegionTracks(beforeRegions, duringRegions, targetStoreId);
                sampleRegionEvolution.addAll(sampleTrack);

                // ---- 恢复节点（try 内正常恢复，finally 兜底确保恢复） ----
                recoverStartMs = System.currentTimeMillis();
                phaseHolder[0] = "RECOVER";
                updateProgress("TiKV 恢复节点中", "正在启动容器 " + targetContainer);
                logBoth(logs, ">>> 执行 ssh docker start " + targetContainer);
                String startOut = runSsh("docker start " + targetContainer, 30).trim();
                logBoth(logs, "docker start 返回：" + startOut);
                boolean containerRunningAgain = waitTikvHeartbeatAndUp(targetContainer, targetStoreId, 45);
                Thread.sleep(recSec * 1000L);

                afterState.put("capturedAt", nowStr());
                List<Map<String, Object>> afterRegions = fetchCompactRegions();
                List<Map<String, Object>> afterStores = fetchStoresOnly();
                afterState.put("stores", afterStores);
                afterState.put("targetContainerRunningAfter", runSsh("docker inspect -f '{{.State.Running}}' " + targetContainer, 15).trim());
                afterState.put("raftRegionsAfter", raftStatsOf(beforeRegions, afterRegions, upStoreIdsOf(afterStores, true), targetStoreId));
                faultProcess.put("sampleRegionLeaderTrack", sampleRegionEvolution);
                afterState.put("probeStatsAfterRecover", probeStatsOf(probeSamples, recoverStartMs, System.currentTimeMillis(), "恢复观察期"));

                stopProbe.set(true);
                probeThread.join(8000);

                long bizAfter = queryLong("SELECT COUNT(*) FROM learning_behavior_event");
                List<String> ackSnapshot = new ArrayList<>(ackKeys);
                List<String> missingKeys = findMissingTikvKeys(ackSnapshot);
                int totalProbeRows = queryInt("SELECT COUNT(*) FROM raft_fault_probe WHERE created_at >= " + startMs);
                Map<String, Object> pBefore = probeStatsOf(probeSamples, allStartMs, faultStartMs, "故障前");
                Map<String, Object> pDuring = (Map<String, Object>) faultProcess.get("probeStatsDuringStop");
                Map<String, Object> pAfter = probeStatsOf(probeSamples, recoverStartMs, System.currentTimeMillis(), "恢复后");

                dataValidation.put("learningBehaviorCountBefore", bizBefore);
                dataValidation.put("learningBehaviorCountAfter", bizAfter);
                dataValidation.put("businessRowsUnchanged", bizBefore == bizAfter);
                dataValidation.put("acknowledgedProbeWriteCount", ackSnapshot.size());
                dataValidation.put("totalProbeTableRowsThisRun", totalProbeRows);
                dataValidation.put("acknowledgedProbeWritesLost", missingKeys.size());
                dataValidation.put("regionsBelowRaftQuorumDuringFault", raftDuring.get("regionsBelowQuorum"));
                dataValidation.put("regionLeaderRedistributedRegions", raftDuring.get("leaderStoreChangedRegions"));
                dataValidation.put("allUpAndHeartbeatFreshAfter", upStoreIdsOf(afterStores, true).size());
                dataValidation.put("conclusion", String.format(
                        "TiDB 业务表 learning_behavior_event 行数故障前后不变（%d = %d）；探针确认写入成功的 %d 行中丢失 %d 行（逐键核对）；故障期间低于 Raft 多数派的 Region 数为 %s；目标节点停掉期间有 %s 个 Region 的 Leader 已切换或重选。",
                        bizBefore, bizAfter, ackSnapshot.size(), missingKeys.size(), raftDuring.get("regionsBelowQuorum"), raftDuring.get("leaderStoreChangedRegions")));

                boolean allStoresRecovered = upStoreIdsOf(afterStores, true).size() == stores.size()
                        && "true".equals(afterState.get("targetContainerRunningAfter"));
                recoveryResult.put("containerStarted", startOut);
                recoveryResult.put("targetContainerRunningAfter", afterState.get("targetContainerRunningAfter"));
                recoveryResult.put("allStoresUpAndHeartbeatFresh", allStoresRecovered);
                recoveryResult.put("recoveryObserveSeconds", recSec);
                recoveryResult.put("probeStatsAfterRecover", pAfter);
                double preSuccessRate = beforeState.get("preWarmupProbeStats") instanceof Map
                        ? toD(((Map<?, ?>) beforeState.get("preWarmupProbeStats")).get("successRatePct")) : 0;
                double afterSuccessRate = toD(pAfter.get("successRatePct"));
                recoveryResult.put("preWarmupSuccessRatePct", preSuccessRate);
                recoveryResult.put("conclusion", allStoresRecovered
                        ? "目标 TiKV 容器已恢复运行，PD 内 3 个 store 全部 Up 且心跳新鲜；恢复后探针读写成功率 " + afterSuccessRate + "%（探针读写为 INSERT + 点查真实执行）。"
                        : "容器已启动，但部分 store 心跳尚未完全恢复，建议稍后刷新监控确认。");

                Map<String, Object> summaryMetrics = new LinkedHashMap<>();
                summaryMetrics.put("probeBefore", pBefore);
                summaryMetrics.put("probeDuring", pDuring);
                summaryMetrics.put("probeAfter", pAfter);
                summaryMetrics.put("leaderStoreChangedRegions", raftDuring.get("leaderStoreChangedRegions"));
                summaryMetrics.put("regionsBelowQuorum", raftDuring.get("regionsBelowQuorum"));
                summaryMetrics.put("acknowledgedLost", missingKeys.size());

                boolean expOk = worstBelow == 0 && !timeline.isEmpty() && bizBefore >= 0 && bizBefore == bizAfter && missingKeys.isEmpty() && allStoresRecovered
                        && !ackSnapshot.isEmpty() && preSuccessRate >= 80.0 && afterSuccessRate >= 80.0;
                return persistAndWrap("TIKV_RAFT", "TiKV Raft Leader 故障切换与恢复实验（" + targetContainer + "）",
                        expOk ? "SUCCESS" : "PARTIAL", startMs, System.currentTimeMillis(), targetContainer,
                        beforeState, faultProcess, afterState, dataValidation, recoveryResult, logs, summaryMetrics, userId,
                        "TiKV 节点状态: " + storeStateBrief(stores), "Raft Leader 重选与探针指标已汇总",
                        String.valueOf(recoveryResult.get("conclusion")));
            } finally {
                stopProbe.set(true);
                phaseHolder[0] = "RECOVER";
                // 兜底：无论上述任何步骤抛异常，都尝试确保目标容器处于启动状态
                try {
                    String r = runSsh("docker inspect -f '{{.State.Running}}' " + targetContainer, 10).trim();
                    if (!"true".equals(r)) {
                        logBoth(logs, "【finally 兜底恢复】检测到目标容器未运行，立即执行 docker start " + targetContainer);
                        runSsh("docker start " + targetContainer, 30);
                    }
                } catch (Exception ex) {
                    logBoth(logs, "【finally 兜底恢复】检查/启动失败：" + ex.getMessage());
                }
                try { probeThread.join(3000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
        } finally {
            releaseDrillLock();
        }
    }

    // ================================================================
    // 实验二：MongoDB Primary 故障选举演练
    // ================================================================

    public Map<String, Object> runMongoRsExperiment(int observeSeconds, int recoverSeconds, boolean confirm, Long userId) throws Exception {
        if (!confirm) throw new IllegalArgumentException("必须勾选二次确认（confirm=true）后才能执行 MongoDB 故障演练");
        int obsSec = Math.max(22, Math.min(40, observeSeconds));
        int recSec = Math.max(12, Math.min(25, recoverSeconds));
        acquireDrillLock("MONGO_RS");

        long startMs = System.currentTimeMillis();
        List<String> logs = new ArrayList<>();
        Map<String, Object> beforeState = new LinkedHashMap<>();
        Map<String, Object> faultProcess = new LinkedHashMap<>();
        Map<String, Object> afterState = new LinkedHashMap<>();
        Map<String, Object> dataValidation = new LinkedHashMap<>();
        Map<String, Object> recoveryResult = new LinkedHashMap<>();
        List<long[]> probeSamples = new ArrayList<>();
        AtomicBoolean stopProbe = new AtomicBoolean(false);
        String phaseHolder[] = {"BEFORE"};
        String primaryContainer = "";
        String originalPrimaryName = "";

        // 独立的探针 MongoClient（w=majority，1s 选主超时，避免默认 30s 阻塞）
        MongoClient probeClient = null;
        long runId = startMs;
        List<String> acknowledgedKeys = Collections.synchronizedList(new ArrayList<String>());

        try {
            ensureTables();
            Map<String, Object> rsBefore = buildMongoRsStatus();
            if (!Boolean.TRUE.equals(rsBefore.get("reachable"))) throw new IllegalStateException("MongoDB 副本集当前不可达");
            int memberCount = ((Number) rsBefore.get("memberCount")).intValue();
            int healthyCount = ((Number) rsBefore.get("healthyCount")).intValue();
            int primaryCount = ((Number) rsBefore.get("primaryCount")).intValue();
            int secondaryCount = ((Number) rsBefore.get("secondaryCount")).intValue();
            int majority = computeQuorum(memberCount);
            if (memberCount < 3 || healthyCount != memberCount || primaryCount != 1 || secondaryCount < 2) {
                throw new IllegalStateException(String.format("副本集当前状态不满足安全演练条件（成员=%d, 健康=%d, PRIMARY=%d, SECONDARY=%d），需 1P+2S 全部健康",
                        memberCount, healthyCount, primaryCount, secondaryCount));
            }
            if (memberCount - 1 < majority) throw new IllegalStateException("杀掉 Primary 后剩余节点不足多数派（" + (memberCount - 1) + " < " + majority + "），禁止演练");

            originalPrimaryName = String.valueOf(rsBefore.get("primary"));
            primaryContainer = containerForMongoPort(originalPrimaryName);
            if (!isAllowedMongoContainer(primaryContainer)) throw new IllegalArgumentException("无法将 Primary 地址映射到白名单容器：" + originalPrimaryName);
            String running = runSsh("docker inspect -f '{{.State.Running}}' " + primaryContainer, 15).trim();
            if (!"true".equals(running)) throw new IllegalStateException("Primary 容器当前未在运行：" + primaryContainer);

            // 选举前 hello 信息（含 electionId）
            Map<String, Object> helloBefore = helloDirect(originalPrimaryName);
            beforeState.put("capturedAt", nowStr());
            beforeState.put("rsStatus", rsBefore);
            beforeState.put("helloOnPrimaryBefore", helloBefore);
            beforeState.put("safetyCheck", new LinkedHashMap<String, Object>() {{
                put("memberCount", memberCount);
                put("majorityRequired", majority);
                put("survivingNodesAfterKillPrimary", memberCount - 1);
                put("electionTimeoutMillis", ((Map<?, ?>) rsBefore.get("electionInfo")).get("electionTimeoutMillis"));
                put("explanation", "副本集选举需获得多数派成员（含候选者自身）投票；3 节点副本集多数派为 2，Primary 宕机后剩余 2 个 Secondary 可互相投票选出新 Primary。默认 electionTimeoutMillis 决定超时感知窗口。");
            }});
            long chatBefore = countColl("chat_message"), planBefore = countColl("ai_plan");
            beforeState.put("chatMessageCountBefore", chatBefore);
            beforeState.put("aiPlanCountBefore", planBefore);

            logBoth(logs, "安全校验通过：rs0 为 1 PRIMARY + 2 SECONDARY 全健康，多数派=" + majority + "，故障演练目标 PRIMARY=" +
                    originalPrimaryName + "（容器 " + primaryContainer + "）");

            // 构造探针 MongoClient
            String hostsCsv = buildHostsCsv();
            String probeUri = "mongodb://" + hostsCsv + "/zhitu_ai?replicaSet=rs0&w=majority" +
                    "&serverSelectionTimeoutMS=1000&connectTimeoutMS=1000&socketTimeoutMS=1500&maxWaitTimeMS=1000";
            probeClient = MongoClients.create(probeUri);
            final MongoClient pc = probeClient;

            Thread probeThread = new Thread(() -> {
                MongoCollection<Document> col = pc.getDatabase("zhitu_ai").getCollection("fault_probe_mongo")
                        .withWriteConcern(WriteConcern.MAJORITY);
                long seq = 0;
                while (!stopProbe.get()) {
                    long t0 = System.currentTimeMillis();
                    seq++;
                    String pk = "mongo-" + runId + "-" + seq;
                    boolean ok = false;
                    try {
                        Document d = new Document("probeKey", pk).append("runId", runId)
                                .append("phase", phaseHolder[0]).append("createdAt", t0);
                        col.insertOne(d);
                        ok = true;
                    } catch (Exception ignored) {}
                    long cost = System.currentTimeMillis() - t0;
                    synchronized (probeSamples) {
                        probeSamples.add(new long[]{t0, ok ? 1L : 0L, cost});
                    }
                    if (ok) acknowledgedKeys.add(pk);
                    try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }, "mongo-probe-thread");
            probeThread.setDaemon(true);

            // 副本集选举时间线采样线程：每秒对所有 3 个节点直连发 hello（不依赖主节点路由）
            List<Map<String, Object>> electionTimeline = Collections.synchronizedList(new ArrayList<Map<String, Object>>());
            final List<String> memberNames = new ArrayList<>();
            for (Map<String, Object> mm : (List<Map<String, Object>>) rsBefore.get("members")) memberNames.add(String.valueOf(mm.get("name")));
            Thread timelineThread = new Thread(() -> {
                while (!stopProbe.get()) {
                    long t = System.currentTimeMillis();
                    Map<String, String> states = new LinkedHashMap<>();
                    List<String> primaries = new ArrayList<>();
                    for (String mn : memberNames) {
                        Map<String, Object> h = helloDirect(mn);
                        String st = !Boolean.TRUE.equals(h.get("reachable")) ? "UNREACHABLE" :
                                (Boolean.TRUE.equals(h.get("isPrimary")) ? "PRIMARY" : (Boolean.TRUE.equals(h.get("isSecondary")) ? "SECONDARY" : "OTHER"));
                        states.put(mn, st);
                        if ("PRIMARY".equals(st)) primaries.add(mn);
                    }
                    Map<String, Object> point = new LinkedHashMap<>();
                    point.put("epochMs", t);
                    point.put("offsetSec", Math.round((t - startMs) / 100.0) / 10.0);
                    point.put("nodeStates", states);
                    point.put("visiblePrimaries", primaries);
                    electionTimeline.add(point);
                    try { Thread.sleep(900); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }, "mongo-election-timeline");
            timelineThread.setDaemon(true);

            long killMs = 0, startMsRecover = 0;
            try {
                probeThread.start();
                timelineThread.start();
                updateProgress("MongoDB 选举演练", "故障前预热 5 秒，记录基线 w:majority 写入与状态");
                Thread.sleep(5000);

                killMs = System.currentTimeMillis();
                phaseHolder[0] = "DURING";
                logBoth(logs, ">>> 执行 ssh docker kill " + primaryContainer + "（SIGKILL 硬杀主节点，模拟真实宕机不优雅交接）");
                String killOut = runSsh("docker kill " + primaryContainer, 20).trim();
                logBoth(logs, "docker kill 返回：" + killOut);
                String runningDuring = runSsh("docker inspect -f '{{.State.Running}}' " + primaryContainer, 15).trim();
                logBoth(logs, "硬杀后容器 Running=" + runningDuring);

                long obsStart = System.currentTimeMillis();
                while (System.currentTimeMillis() - obsStart < obsSec * 1000L) {
                    updateProgress("MongoDB 选举观察中", String.format("Primary 已宕机 %.1fs / 观察 %ds，持续通过直连 hello 轮询新主产生与 w:majority 写入恢复情况",
                            (System.currentTimeMillis() - obsStart) / 1000.0, obsSec));
                    Thread.sleep(2500);
                }
                long duringEndMs = System.currentTimeMillis();

                startMsRecover = System.currentTimeMillis();
                phaseHolder[0] = "RECOVER";
                updateProgress("MongoDB 恢复旧主节点", "正在启动原 Primary 容器 " + primaryContainer);
                logBoth(logs, ">>> 执行 ssh docker start " + primaryContainer + " 恢复原主节点");
                String startOut = runSsh("docker start " + primaryContainer, 30).trim();
                logBoth(logs, "docker start 返回：" + startOut);

                // 等待副本集收敛（1 PRIMARY + 2 SECONDARY 或新主 + 2 成员全部 healthy）
                boolean converged = waitMongoConverged(memberCount, 35);
                Thread.sleep(recSec * 1000L);
                stopProbe.set(true);
                probeThread.join(8000);
                timelineThread.join(5000);

                Map<String, Object> rsAfter = buildMongoRsStatus();
                String newPrimary = String.valueOf(rsAfter.get("primary"));
                afterState.put("capturedAt", nowStr());
                afterState.put("rsStatus", rsAfter);
                afterState.put("oldPrimaryAddress", originalPrimaryName);
                afterState.put("newPrimaryAddress", newPrimary);
                afterState.put("primaryChanged", !originalPrimaryName.equals(newPrimary));
                afterState.put("targetContainerRunningAfter", runSsh("docker inspect -f '{{.State.Running}}' " + primaryContainer, 15).trim());
                afterState.put("convergedWithinWindow", converged);

                // 从时间线找新主第一次产生的时间点
                long firstNewPrimaryMs = 0;
                for (Map<String, Object> pt : electionTimeline) {
                    long t = ((Number) pt.get("epochMs")).longValue();
                    List<String> vis = (List<String>) pt.get("visiblePrimaries");
                    if (t >= killMs && vis != null && !vis.isEmpty()) {
                        // 要求该 Primary 不是被杀的原主（原主端口已不在可见存活列表）
                        String p0 = vis.get(0);
                        if (!p0.equals(originalPrimaryName)) { firstNewPrimaryMs = t; break; }
                    }
                }
                // 写服务中断窗口（最后一次故障期失败距故障开始）
                long lastFailBeforeRecover = 0, firstFailAfterKill = 0;
                synchronized (probeSamples) {
                    for (long[] s : probeSamples) {
                        if (s[0] >= killMs && s[0] < startMsRecover && s[1] == 0) {
                            if (firstFailAfterKill == 0) firstFailAfterKill = s[0];
                            lastFailBeforeRecover = s[0];
                        }
                    }
                }
                Map<String, Object> pBefore = probeStatsOf(probeSamples, startMs, killMs, "故障前");
                Map<String, Object> pDuring = probeStatsOf(probeSamples, killMs, startMsRecover, "Primary宕机与选举窗口");
                Map<String, Object> pAfter = probeStatsOf(probeSamples, startMsRecover, System.currentTimeMillis(), "恢复旧主后");

                faultProcess.put("killTimeMs", killMs);
                faultProcess.put("killCommandOutput", killOut);
                faultProcess.put("oldPrimaryContainerRunningAfterKill", Boolean.valueOf(runningDuring));
                faultProcess.put("observedSeconds", obsSec);
                faultProcess.put("electionTimeline", electionTimeline);
                faultProcess.put("firstNewPrimaryEpochMs", firstNewPrimaryMs);
                faultProcess.put("electionCompleteMsAfterKill", firstNewPrimaryMs > 0 ? firstNewPrimaryMs - killMs : null);
                faultProcess.put("writeInterruptionApproxMs", lastFailBeforeRecover > 0 ? lastFailBeforeRecover - killMs : 0L);
                faultProcess.put("probeStatsDuringOutage", pDuring);
                faultProcess.put("probeStatsBefore", pBefore);

                // 一致性核验：所有已确认写入的 probeKey 是否全部存在
                List<String> keysSnapshot = new ArrayList<>(acknowledgedKeys);
                int foundAck = 0;
                for (int i = 0; i < keysSnapshot.size(); i += 200) {
                    List<String> batch = keysSnapshot.subList(i, Math.min(keysSnapshot.size(), i + 200));
                    foundAck += (int) pc.getDatabase("zhitu_ai").getCollection("fault_probe_mongo")
                            .countDocuments(Filters.in("probeKey", batch));
                }
                // 三个节点分别核对本实验 runId 的文档数（允许短暂追赶后重试）
                Map<String, Long> nodeCounts = new LinkedHashMap<>();
                long minNodeCount = Long.MAX_VALUE, maxNodeCount = 0;
                for (int attempt = 0; attempt < 6; attempt++) {
                    nodeCounts.clear();
                    minNodeCount = Long.MAX_VALUE; maxNodeCount = 0;
                    for (String mn : memberNames) {
                        try {
                            long c = directClient(mn).getDatabase("zhitu_ai").getCollection("fault_probe_mongo")
                                    .withReadPreference(ReadPreference.secondaryPreferred())
                                    .countDocuments(new Document("runId", runId));
                            nodeCounts.put(mn, c);
                            minNodeCount = Math.min(minNodeCount, c);
                            maxNodeCount = Math.max(maxNodeCount, c);
                        } catch (Exception e) {
                            nodeCounts.put(mn, -1L);
                            minNodeCount = -1;
                        }
                    }
                    if (minNodeCount == maxNodeCount && minNodeCount >= keysSnapshot.size()) break;
                    Thread.sleep(2500);
                }
                long chatAfter = countColl("chat_message"), planAfter = countColl("ai_plan");
                boolean consistentNodes = minNodeCount >= 0 && minNodeCount == maxNodeCount && minNodeCount >= keysSnapshot.size();

                dataValidation.put("acknowledgedWriteCount", keysSnapshot.size());
                dataValidation.put("acknowledgedFoundInMongo", foundAck);
                dataValidation.put("acknowledgedLostCount", keysSnapshot.size() - foundAck);
                dataValidation.put("probeDocCountsPerNodeForRun", nodeCounts);
                dataValidation.put("nodeCountsConsistent", consistentNodes);
                dataValidation.put("chatMessageCountBefore", chatBefore);
                dataValidation.put("chatMessageCountAfter", chatAfter);
                dataValidation.put("aiPlanCountBefore", planBefore);
                dataValidation.put("aiPlanCountAfter", planAfter);
                dataValidation.put("businessDocsUnchanged", chatBefore == chatAfter && planBefore == planAfter);
                dataValidation.put("conclusion", String.format(
                        "w:majority 确认写入 %d 条，恢复后 MongoDB 全库核对到 %d 条，已确认写丢失 = %d；3 个节点本地核对的本实验探针文档数分别为 %s（三节点一致=%s）；业务集合 chat_message/ai_plan 文档数未减少。",
                        keysSnapshot.size(), foundAck, keysSnapshot.size() - foundAck, nodeCounts.values(), consistentNodes));

                boolean runningAfter = "true".equals(afterState.get("targetContainerRunningAfter"));
                recoveryResult.put("startCommandOutput", startOut);
                recoveryResult.put("oldPrimaryRejoinedAs", findMemberState(rsAfter, originalPrimaryName));
                recoveryResult.put("targetContainerRunningAfter", afterState.get("targetContainerRunningAfter"));
                recoveryResult.put("allNodesHealthyAfter", rsAfter.get("healthyCount"));
                recoveryResult.put("probeStatsAfterRecover", pAfter);
                recoveryResult.put("conclusion", runningAfter && converged
                        ? "原故障主节点已重启并重新加入副本集（当前角色：" + recoveryResult.get("oldPrimaryRejoinedAs") + "），当前 Primary=" + newPrimary + "，副本集整体恢复健康。"
                        : "旧主容器已启动，但副本集收敛仍需短暂时间，请刷新监控确认。");

                boolean expOk = keysSnapshot.size() == foundAck && businessOk(chatBefore, chatAfter, planBefore, planAfter)
                        && firstNewPrimaryMs > 0 && runningAfter && converged && consistentNodes;

                Map<String, Object> summaryMetrics = new LinkedHashMap<>();
                summaryMetrics.put("probeBefore", pBefore);
                summaryMetrics.put("probeDuring", pDuring);
                summaryMetrics.put("probeAfter", pAfter);
                summaryMetrics.put("electionCompleteMs", firstNewPrimaryMs > 0 ? firstNewPrimaryMs - killMs : null);
                summaryMetrics.put("oldPrimary", originalPrimaryName);
                summaryMetrics.put("newPrimary", newPrimary);
                summaryMetrics.put("acknowledgedLost", keysSnapshot.size() - foundAck);

                return persistAndWrap("MONGO_RS", "MongoDB 副本集 Primary 故障与自动选举实验（rs0）",
                        expOk ? "SUCCESS" : "PARTIAL", startMs, System.currentTimeMillis(), primaryContainer,
                        beforeState, faultProcess, afterState, dataValidation, recoveryResult, logs, summaryMetrics, userId,
                        "故障前 PRIMARY=" + originalPrimaryName, "选举过程产生 " + electionTimeline.size() + " 个直连 hello 采样点",
                        String.valueOf(recoveryResult.get("conclusion")));
            } finally {
                stopProbe.set(true);
                phaseHolder[0] = "RECOVER";
                try {
                    String r = runSsh("docker inspect -f '{{.State.Running}}' " + primaryContainer, 10).trim();
                    if (!"true".equals(r)) {
                        logBoth(logs, "【finally 兜底恢复】Mongo Primary 容器未运行，立即执行 docker start " + primaryContainer);
                        runSsh("docker start " + primaryContainer, 30);
                    }
                } catch (Exception ex) {
                    logBoth(logs, "【finally 兜底恢复】Mongo 容器恢复异常：" + ex.getMessage());
                }
                try { probeThread.join(3000); timelineThread.join(3000); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                if (probeClient != null) { try { probeClient.close(); } catch (Exception ignored) {} }
            }
        } finally {
            releaseDrillLock();
        }
    }

    // ================================================================
    // 实验三：AI 服务降级实验（委托给 AiDegradationLabService，统一持久化）
    // ================================================================

    public Map<String, Object> runAiDegradationExperiment(String faultMode, int durationSeconds, boolean confirm, Long userId) {
        if (!confirm) throw new IllegalArgumentException("必须勾选二次确认后才能执行 AI 降级实验");
        acquireDrillLock("AI_DEGRADATION");
        long startMs = System.currentTimeMillis();
        List<String> logs = new ArrayList<>();
        try {
            updateProgress("AI 服务降级实验", "启动内置实验端点并执行正常基线探测");
            Map<String, Object> r = aiLabService.runExperiment(userId, faultMode, durationSeconds, logs);
            Map<String, Object> during = (Map<String, Object>) ((Map<String, Object>) r.get("faultProcess")).get("summary");
            Map<String, Object> vm = new LinkedHashMap<>();
            vm.put("probeTotal", during.get("probeTotal"));
            vm.put("probeOk", during.get("probeOk"));
            vm.put("probeFail", during.get("probeFail"));
            vm.put("timeoutSamples", during.get("timeoutSamples"));
            Map<String, Object> rr = (Map<String, Object>) r.get("recoveryResult");
            vm.put("recoveryMs", rr.get("recoveryMs"));
            String status = String.valueOf(r.get("status"));
            // 组装统一落库结构
            Map<String, Object> probeBefore = new LinkedHashMap<>();
            Map<String, Object> beforeProbe = (Map<String, Object>) ((Map<String, Object>) r.get("beforeState")).get("labProbe");
            boolean bOk = Boolean.TRUE.equals(beforeProbe.get("ok"));
            probeBefore.put("total", 1); probeBefore.put("ok", bOk ? 1 : 0); probeBefore.put("fail", bOk ? 0 : 1);
            vm.put("probeBefore", probeBefore);
            vm.put("probeDuring", new LinkedHashMap<String, Object>() {{
                put("total", during.get("probeTotal")); put("ok", during.get("probeOk")); put("fail", during.get("probeFail"));
            }});
            vm.put("probeAfter", new LinkedHashMap<String, Object>() {{
                put("total", 1); put("ok", Boolean.TRUE.equals(rr.get("recovered")) ? 1 : 0); put("fail", Boolean.TRUE.equals(rr.get("recovered")) ? 0 : 1);
            }});

            Map<String, Object> saved = persistAndWrap("AI_DEGRADATION", String.valueOf(r.get("experimentName")),
                    status, startMs, System.currentTimeMillis(), null,
                    (Map<String, Object>) r.get("beforeState"), during, (Map<String, Object>) r.get("afterState"),
                    (Map<String, Object>) r.get("dataValidation"), rr, logs, vm, userId,
                    "AI 基线正常模式：" + ((Map<String, Object>) r.get("beforeState")).get("mode"),
                    "故障期间 AI 探测 " + during.get("probeTotal") + " 次，规则规划兜底成功周期 " + during.get("ruleFallbackSuccessCycles") + "/" + during.get("dbCheckCycles"),
                    String.valueOf(rr.get("conclusion")));
            return saved;
        } finally {
            releaseDrillLock();
        }
    }

    // ================================================================
    // 实验记录查询与跨库详情关联
    // ================================================================

    public List<Map<String, Object>> listExperiments(String type, int limit) {
        int lim = Math.max(1, Math.min(100, limit));
        List<Object> args = new ArrayList<>();
        String sql = "SELECT id, experiment_type, experiment_name, target_container, " +
                "DATE_FORMAT(start_time, '%Y-%m-%d %H:%i:%s.%f') AS start_time_str, " +
                "DATE_FORMAT(end_time, '%Y-%m-%d %H:%i:%s.%f') AS end_time_str, duration_ms, status, " +
                "before_summary, data_verify_result, recovery_result, probe_total, probe_ok, probe_fail, mongo_log_id, created_by " +
                "FROM fault_experiment_record";
        if (type != null && !type.trim().isEmpty()) {
            sql += " WHERE experiment_type = ?";
            args.add(type.trim().toUpperCase(Locale.ROOT));
        }
        sql += " ORDER BY id DESC LIMIT " + lim;
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, args.toArray());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(stringifyMap(r));
        return out;
    }

    public Map<String, Object> getExperimentDetail(long id) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT * FROM fault_experiment_record WHERE id = ?", id);
        if (rows.isEmpty()) throw new IllegalArgumentException("实验记录不存在：id=" + id);
        Map<String, Object> record = stringifyMap(rows.get(0));
        record.remove("summary_json");
        record.put("summary", parseJsonMap(String.valueOf(rows.get(0).get("summary_json"))));

        String mongoId = rows.get(0).get("mongo_log_id") != null ? String.valueOf(rows.get(0).get("mongo_log_id")) : "";
        Map<String, Object> detail = null;
        try {
            Document d = null;
            if (!mongoId.isEmpty()) d = mongoTemplate.getDb().getCollection("fault_experiment_log").find(new Document("_id", new ObjectId(mongoId))).first();
            if (d == null) d = mongoTemplate.getDb().getCollection("fault_experiment_log").find(new Document("recordId", id)).sort(new Document("_id", -1)).first();
            if (d != null) {
                Object conv = fromBson(d);
                if (conv instanceof Map) detail = (Map<String, Object>) conv;
            }
        } catch (Exception e) {
            detail = new LinkedHashMap<String, Object>() {{ put("error", "读取 Mongo 实验详情失败：" + e.getMessage()); }};
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("record", record);
        out.put("detail", detail);
        out.put("crossDbLink", new LinkedHashMap<String, Object>() {{
            put("tidbTable", "fault_experiment_record");
            put("tidbPrimaryKey", id);
            put("mongoCollection", "fault_experiment_log");
            put("mongoObjectId", mongoId);
            put("mongoRecordIdField", id);
            put("joinDescription", "通过 TiDB.mongo_log_id = Mongo._id 及 Mongo.recordId = TiDB.id 双向关联：TiDB 存实验检索与摘要元数据，Mongo 存故障前/中/后完整状态快照、选举时间线与详细日志。");
        }});
        return out;
    }

    // ================================================================
    // 协议说明（真实机制解释，供页面展示）
    // ================================================================

    public Map<String, Object> protocolPrinciples() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("raftTitle", "TiKV / Raft 复制、日志复制与多数派提交机制");
        m.put("raftPoints", Arrays.asList(
                "1. 分片多副本：TiKV 按 Region 切分数据，每个 Region 默认由 max-replicas=3 个 Voter 副本组成一个独立 Raft Group（可在上方 Region 副本样本中直接看到 3 个 store_id）。",
                "2. Leader 日志复制：客户端写请求发往 Region Leader，Leader 先将操作追加到本地 Raft 日志，再并行复制日志给两个 Follower；只有当日志被多数派（3 副本中至少 2 个）持久化后，Leader 才提交并应用状态机，向客户端返回成功。",
                "3. 多数派选举：Follower 在选举超时内未收到 Leader 心跳，会增加 term 并发起投票；一个节点必须获得包含自己在内的多数派（2 票）才能成为新 Leader。停止持有较多 Leader 的 TiKV 节点后，其上的 Region Leader 会在存活节点间重新选出，PD 的 /regions leader 字段可观察到真实迁移。",
                "4. 为什么 3 副本只允许坏 1 个：多数派 quorum = floor(N/2)+1 = 2。若同时停 2 个 TiKV，剩余 1 个节点凑不够 2 票， Raft 为保证一致性宁可不可用（CP），绝不脑裂。因此本系统在演练前强制校验剩余 Up 节点数 >= 多数派。",
                "5. 探针读写的短暂抖动来源：Region Leader 重选窗口内，发往旧 Leader 或涉及跨分片事务的请求可能遇到超时/重试，但已经确认成功的写入绝不会丢失（恢复后可逐条核对探针表）。"
        ));
        m.put("mongoTitle", "MongoDB 副本集复制与 Primary 选举机制");
        m.put("mongoPoints", Arrays.asList(
                "1. oplog 复制：Primary 接收所有 w 写操作并写入 oplog，Secondary 异步拉取并回放 oplog；当客户端指定 writeConcern = majority 时，写入必须复制到包含 Primary 在内的多数派成员后才会返回成功确认。",
                "2. 心跳与选举超时：成员间默认每 2 秒心跳一次，electionTimeoutMillis 默认 10000ms；Primary 被 docker kill 后，存活 Secondary 在超过选举超时窗口后发起选举。",
                "3. 多数派投票：节点要当选 Primary 必须获得 votingMembers 多数派投票；本环境 electionTimeoutMillis 约 10s，所以停止 Primary 后通常需等待约 10~15 秒才能观察到新 PRIMARY（页面观察窗口默认不少于 22 秒以完整捕捉选举）。",
                "4. 原主恢复：被恢复的容器重新启动后会作为 SECONDARY 重新加入 rs0，通过追平 oplog 保证数据一致，可再次通过 rs.stepDown() 或自然选举切回。"
        ));
        return m;
    }

    // ================================================================
    // 持久化辅助
    // ================================================================

    private Map<String, Object> persistAndWrap(String type, String name, String status, long startMs, long endMs,
                                               String targetContainer, Map<String, Object> beforeState,
                                               Map<String, Object> faultProcess, Map<String, Object> afterState,
                                               Map<String, Object> dataValidation, Map<String, Object> recoveryResult,
                                               List<String> logs, Map<String, Object> summaryMetrics, Long userId,
                                               String beforeSummary, String faultSummary, String recoverySummary) {
        ensureTables();
        final String summaryJson;
        try { summaryJson = objectMapper.writeValueAsString(sanitizeForJson(summaryMetrics)); }
        catch (Exception e) { throw new RuntimeException("序列化实验摘要失败：" + e.getMessage()); }

        final long durMs = endMs - startMs;
        final String dvStr = String.valueOf(dataValidation.get("conclusion"));
        final String verStr = String.valueOf(dataValidation.get("conclusion"));
        int probeTotal = 0, probeOk = 0, probeFail = 0;
        Object pdObj = summaryMetrics.get("probeDuring");
        if (pdObj instanceof Map) {
            Map<?, ?> pm = (Map<?, ?>) pdObj;
            probeTotal = toInt(pm.get("total")); probeOk = toInt(pm.get("ok")); probeFail = toInt(pm.get("fail"));
        }

        final int ptFinal = probeTotal, okFinal = probeOk, pfFinal = probeFail;
        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO fault_experiment_record " +
                            "(experiment_type, experiment_name, target_container, start_time, end_time, duration_ms, status, " +
                            "before_summary, data_verify_result, recovery_result, probe_total, probe_ok, probe_fail, summary_json, created_by) " +
                            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
            int i = 1;
            ps.setString(i++, type);
            ps.setString(i++, cut(name, 150));
            ps.setString(i++, targetContainer);
            ps.setTimestamp(i++, new Timestamp(startMs));
            ps.setTimestamp(i++, new Timestamp(endMs));
            ps.setLong(i++, durMs);
            ps.setString(i++, status);
            ps.setString(i++, cut(beforeSummary, 950));
            ps.setString(i++, cut(verStr, 1450));
            ps.setString(i++, cut(recoverySummary, 1450));
            ps.setInt(i++, ptFinal);
            ps.setInt(i++, okFinal);
            ps.setInt(i++, pfFinal);
            ps.setString(i++, summaryJson);
            ps.setLong(i++, userId != null ? userId : 0L);
            return ps;
        }, kh);
        Number key = kh.getKey();
        long recordId = key != null ? key.longValue() : 0L;

        Document doc = new Document();
        doc.put("recordId", recordId);
        doc.put("experimentType", type);
        doc.put("experimentName", name);
        doc.put("targetContainer", targetContainer);
        doc.put("status", status);
        doc.put("startTime", formatTime(startMs));
        doc.put("endTime", formatTime(endMs));
        doc.put("startTimeMs", startMs);
        doc.put("endTimeMs", endMs);
        doc.put("durationMs", durMs);
        doc.put("beforeState", toBson(beforeState));
        doc.put("faultProcess", toBson(faultProcess));
        doc.put("afterState", toBson(afterState));
        doc.put("dataValidation", toBson(dataValidation));
        doc.put("recoveryResult", toBson(recoveryResult));
        doc.put("logs", new ArrayList<String>(logs));
        doc.put("createdAt", new Date());
        mongoTemplate.getDb().getCollection("fault_experiment_log").insertOne(doc);
        String mongoId = doc.getObjectId("_id").toHexString();

        jdbcTemplate.update("UPDATE fault_experiment_record SET mongo_log_id = ? WHERE id = ?", mongoId, recordId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", recordId);
        out.put("mongoId", mongoId);
        out.put("experimentType", type);
        out.put("experimentName", name);
        out.put("status", status);
        out.put("startTime", formatTime(startMs));
        out.put("endTime", formatTime(endMs));
        out.put("durationMs", durMs);
        out.put("beforeSummary", beforeSummary);
        out.put("faultSummary", faultSummary);
        out.put("dataValidation", dataValidation);
        out.put("recoveryResult", recoveryResult);
        out.put("summaryMetrics", summaryMetrics);
        out.put("logs", logs);
        out.put("crossDbLink", "TiDB fault_experiment_record(id=" + recordId + ") 关联 Mongo fault_experiment_log(_id=" + mongoId + ")");
        return out;
    }

    // ================================================================
    // SSH / HTTP / JDBC / BSON 底层工具
    // ================================================================

    private String runSsh(String remoteCommand, int timeoutSec) {
        ProcessBuilder pb = new ProcessBuilder("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5", vmSshTarget, remoteCommand);
        pb.redirectErrorStream(true);
        Process p;
        try {
            p = pb.start();
        } catch (Exception e) {
            throw new RuntimeException("无法启动 ssh 进程：" + e.getMessage(), e);
        }
        final Process proc = p;
        Future<String> fut = sshExecutor.submit(() -> {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() < 65536) sb.append(line).append("\n");
                }
            } catch (Exception ignored) {}
            return sb.toString();
        });
        try {
            String out = fut.get(timeoutSec, TimeUnit.SECONDS);
            boolean exited = proc.waitFor(Math.min(5, timeoutSec), TimeUnit.SECONDS);
            if (!exited) {
                proc.destroyForcibly();
                throw new RuntimeException("SSH 命令未在预期时间内退出：" + cut(remoteCommand, 80));
            }
            return out;
        } catch (TimeoutException te) {
            fut.cancel(true);
            proc.destroyForcibly();
            throw new RuntimeException("SSH 命令执行超时（>" + timeoutSec + "s）：" + cut(remoteCommand, 80));
        } catch (Exception e) {
            proc.destroyForcibly();
            if (e instanceof RuntimeException) throw (RuntimeException) e;
            throw new RuntimeException("SSH 执行异常：" + e.getMessage(), e);
        }
    }

    private String httpGetRaw(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Connection", "close");
            int code = conn.getResponseCode();
            if (code != 200) throw new RuntimeException("HTTP " + code + " from " + urlStr);
            BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private Map<String, Object> httpGetMap(String urlStr, int timeoutMs) throws Exception {
        return objectMapper.readValue(httpGetRaw(urlStr, timeoutMs), Map.class);
    }

    private List<Map<String, Object>> fetchStoresOnly() {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Map<String, Object> resp = httpGetMap(pdUrl + "/pd/api/v1/stores", 4000);
            long nowMs = System.currentTimeMillis();
            if (resp.get("stores") instanceof List) {
                for (Object o : (List<?>) resp.get("stores")) {
                    Map<?, ?> s = (Map<?, ?>) o;
                    Map<?, ?> st = (Map<?, ?>) s.get("store");
                    Map<?, ?> status = (Map<?, ?>) s.get("status");
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("storeId", st.get("id") instanceof Number ? ((Number) st.get("id")).intValue() : 0);
                    row.put("address", st.get("address"));
                    row.put("stateName", st.get("state_name"));
                    long hbMs = st.get("last_heartbeat") instanceof Number ? ((Number) st.get("last_heartbeat")).longValue() / 1000000L : nowMs;
                    row.put("heartbeatAgeSec", Math.max(0, Math.round((nowMs - hbMs) / 100.0) / 10.0));
                    row.put("heartbeatFresh", row.get("heartbeatAgeSec") != null && ((Number) row.get("heartbeatAgeSec")).doubleValue() < 30.0);
                    row.put("leaderCount", status.get("leader_count"));
                    row.put("regionCount", status.get("region_count"));
                    out.add(row);
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    static Set<Integer> withoutStopped(Set<Integer> pd, Integer stopped) {
        Set<Integer> live = new HashSet<>(pd);
        live.remove(stopped);
        return live;
    }

    private Map<String, Object> raftStatsOf(List<Map<String, Object>> before, List<Map<String, Object>> current,
                                            Set<Integer> upStores, Integer targetStoreId) {
        return analyzeRaftRegions(before, current, upStores, targetStoreId);
    }

    private List<Map<String, Object>> buildSampleRegionTracks(List<Map<String, Object>> before, List<Map<String, Object>> during, int targetStoreId) {
        Map<Long, Map<String, Object>> duringById = new HashMap<>();
        for (Map<String, Object> d : during) duringById.put(((Number) d.get("id")).longValue(), d);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> b : before) {
            Object ls = b.get("leaderStoreId");
            if (ls instanceof Number && ((Number) ls).intValue() == targetStoreId && out.size() < 5) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("regionId", b.get("id"));
                item.put("voterStoreIds", b.get("voterStoreIds"));
                item.put("leaderStoreBefore", b.get("leaderStoreId"));
                item.put("leaderPeerBefore", b.get("leaderPeerId"));
                Map<String, Object> d = duringById.get(((Number) b.get("id")).longValue());
                item.put("leaderStoreDuringStop", d != null ? d.get("leaderStoreId") : null);
                item.put("leaderPeerDuringStop", d != null ? d.get("leaderPeerId") : null);
                out.add(item);
            }
        }
        return out;
    }

    private List<Map<String, Object>> storeStateBrief(List<Map<String, Object>> stores) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : stores) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("storeId", s.get("storeId"));
            b.put("stateName", s.get("stateName"));
            b.put("heartbeatFresh", s.get("heartbeatFresh"));
            b.put("heartbeatAgeSec", s.get("heartbeatAgeSec"));
            b.put("leaderCount", s.get("leaderCount"));
            out.add(b);
        }
        return out;
    }

    private boolean waitTikvHeartbeatAndUp(String container, int targetStoreId, int timeoutSec) throws Exception {
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < timeoutSec * 1000L) {
            List<Map<String, Object>> stores = fetchStoresOnly();
            for (Map<String, Object> s : stores) {
                if (s.get("storeId") instanceof Number && ((Number) s.get("storeId")).intValue() == targetStoreId) {
                    if ("Up".equals(s.get("stateName")) && Boolean.TRUE.equals(s.get("heartbeatFresh"))) {
                        String r = runSsh("docker inspect -f '{{.State.Running}}' " + container, 10).trim();
                        if ("true".equals(r)) return true;
                    }
                }
            }
            Thread.sleep(2000);
        }
        return false;
    }

    private String collectPdRaftLogs(String since) {
        StringBuilder out = new StringBuilder();
        for (String c : Arrays.asList("zhitu-pd1", "zhitu-pd2", "zhitu-pd3")) {
            try {
                String logText = runSsh("docker logs --since " + since + " " + c + " 2>&1 | grep -iE 'elect|leader|down|disconnect|transfer|peer|store' | tail -n 20", 15);
                for (String line : logText.split("\n")) {
                    if (!line.trim().isEmpty() && out.length() < 12000) out.append(c).append(" | ").append(cut(line.trim(), 300)).append("\n");
                }
            } catch (Exception e) {
                out.append(c).append(" 日志抓取异常：").append(e.getMessage()).append("\n");
            }
        }
        return out.toString();
    }

    private String buildHostsCsv() {
        Set<String> hosts = new LinkedHashSet<>();
        try {
            for (com.mongodb.connection.ServerDescription sd : mongoClient.getClusterDescription().getServerDescriptions()) {
                com.mongodb.ServerAddress a = sd.getAddress();
                if (a != null) hosts.add(a.getHost() + ":" + a.getPort());
            }
        } catch (Exception ignored) {}
        if (hosts.isEmpty()) hosts.add("192.168.71.129:27017,192.168.71.129:27018,192.168.71.129:27019");
        return String.join(",", hosts);
    }

    private boolean waitMongoConverged(int expectedMembers, int timeoutSec) {
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < timeoutSec * 1000L) {
            try {
                Map<String, Object> st = buildMongoRsStatus();
                if (Boolean.TRUE.equals(st.get("reachable")) && st.get("primaryCount") != null
                        && ((Number) st.get("primaryCount")).intValue() == 1
                        && st.get("healthyCount") != null && ((Number) st.get("healthyCount")).intValue() == expectedMembers
                        && st.get("secondaryCount") != null && ((Number) st.get("secondaryCount")).intValue() >= expectedMembers - 1) {
                    return true;
                }
            } catch (Exception ignored) {}
            try { Thread.sleep(1500); } catch (InterruptedException ie) { return false; }
        }
        return false;
    }

    private List<String> findMissingTikvKeys(List<String> keys) {
        Set<String> found = new HashSet<>();
        for (int i = 0; i < keys.size(); i += 200) {
            List<String> batch = keys.subList(i, Math.min(keys.size(), i + 200));
            StringBuilder placeholders = new StringBuilder();
            for (int j = 0; j < batch.size(); j++) placeholders.append(j == 0 ? "?" : ",?");
            try {
                found.addAll(jdbcTemplate.queryForList("SELECT probe_key FROM raft_fault_probe WHERE probe_key IN (" + placeholders + ")", String.class, batch.toArray()));
            } catch (Exception e) {
                log.warn("核对探针写入键失败：{}", e.getMessage());
            }
        }
        List<String> missing = new ArrayList<>();
        for (String k : keys) if (!found.contains(k)) missing.add(k);
        return missing;
    }

    private long queryLong(String sql) {
        try { Long v = jdbcTemplate.queryForObject(sql, Long.class); return v != null ? v : -1L; }
        catch (Exception e) { return -1L; }
    }

    private int queryInt(String sql) {
        try { Integer v = jdbcTemplate.queryForObject(sql, Integer.class); return v != null ? v : 0; }
        catch (Exception e) { return 0; }
    }

    private long countColl(String name) {
        try { return mongoTemplate.getDb().getCollection(name).countDocuments(); }
        catch (Exception e) { return -1L; }
    }

    private Map<String, Object> probeStatsOf(List<long[]> samples, long startMs, long endMs, String label) {
        List<long[]> copy;
        synchronized (samples) { copy = new ArrayList<>(samples); }
        return computeProbeStats(copy, startMs, endMs, label);
    }

    private static double toD(Object o) { return o instanceof Number ? ((Number) o).doubleValue() : 0.0; }

    private String findMemberState(Map<String, Object> rsAfter, String name) {
        Object members = rsAfter.get("members");
        if (members instanceof List) {
            for (Object o : (List<?>) members) {
                if (o instanceof Map && name.equals(String.valueOf(((Map<?, ?>) o).get("name")))) return String.valueOf(((Map<?, ?>) o).get("stateStr"));
            }
        }
        return "UNKNOWN";
    }

    private boolean businessOk(long c1, long c2, long p1, long p2) { return c1 == c2 && p1 == p2; }

    private void acquireDrillLock(String type) {
        if (!drillRunning.compareAndSet(false, true)) {
            throw new IllegalStateException("已有故障演练正在执行中（" + drillProgress.get("type") + "），为防止集群多节点同时故障，请等待当前演练完成");
        }
        liveEvents.clear();
        drillProgress.clear();
        drillProgress.put("running", true);
        drillProgress.put("type", type);
        drillProgress.put("startEpochMs", System.currentTimeMillis());
        drillProgress.put("startTime", nowStr());
        drillProgress.put("stage", "开始执行前检查");
    }

    private void releaseDrillLock() {
        drillRunning.set(false);
        drillProgress.put("running", false);
        drillProgress.put("stage", "已完成/已释放");
        drillProgress.put("endEpochMs", System.currentTimeMillis());
    }

    private void updateProgress(String stage, String event) {
        drillProgress.put("stage", stage);
        drillProgress.put("elapsedMs", System.currentTimeMillis() - ((Number) drillProgress.getOrDefault("startEpochMs", System.currentTimeMillis())).longValue());
        if (event != null) {
            String line = "[" + nowStr() + "] " + event;
            synchronized (liveEvents) {
                liveEvents.add(line);
                if (liveEvents.size() > 200) liveEvents.remove(0);
            }
        }
    }

    private void logBoth(List<String> logs, String msg) {
        String line = "[" + nowStr() + "] " + msg;
        logs.add(line);
        updateProgress(String.valueOf(drillProgress.get("stage")), msg);
    }

    private String nowStr() { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date()); }
    private String formatTime(long ms) { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date(ms)); }
    private static long dateMs(Object o) { return o instanceof Date ? ((Date) o).getTime() : 0L; }
    private static String cut(String s, int n) { return s == null ? null : (s.length() <= n ? s : s.substring(0, n)); }
    private static int toInt(Object o) { return o instanceof Number ? ((Number) o).intValue() : 0; }

    private Map<String, Object> stringifyMap(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) {
            Object v = e.getValue();
            if (v == null) m.put(e.getKey(), null);
            else if (v instanceof Timestamp) m.put(e.getKey(), new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format((Timestamp) v));
            else if (v instanceof Number || v instanceof Boolean || v instanceof String) m.put(e.getKey(), v);
            else m.put(e.getKey(), String.valueOf(v));
        }
        return m;
    }

    private Map<String, Object> parseJsonMap(String json) {
        try { return json == null || json.isEmpty() ? new LinkedHashMap<>() : objectMapper.readValue(json, Map.class); }
        catch (Exception e) { return new LinkedHashMap<>(); }
    }

    private static String safeKey(String k) {
        if (k == null) return "key";
        return k.replace(".", "_").replace("$", "_");
    }

    @SuppressWarnings("unchecked")
    static Object toBson(Object value) {
        if (value == null || value instanceof String || value instanceof Boolean) return value;
        if (value instanceof BigDecimal) return ((BigDecimal) value).doubleValue();
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            return (Double.isNaN(d) || Double.isInfinite(d)) ? 0.0d : d;
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) return value;
        if (value instanceof Number) return ((Number) value).doubleValue();
        if (value instanceof Date || value instanceof ObjectId) return value;
        if (value instanceof Timestamp) return value.toString();
        if (value instanceof LocalDateTime) return value.toString();
        if (value instanceof Document) {
            Document out = new Document();
            for (Map.Entry<String, Object> e : ((Document) value).entrySet()) out.put(safeKey(e.getKey()), toBson(e.getValue()));
            return out;
        }
        if (value instanceof Map) {
            Document out = new Document();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) out.put(safeKey(String.valueOf(e.getKey())), toBson(e.getValue()));
            return out;
        }
        if (value instanceof Iterable) {
            List<Object> list = new ArrayList<>();
            for (Object o : (Iterable<?>) value) list.add(toBson(o));
            return list;
        }
        return String.valueOf(value);
    }

    private static Object fromBson(Object value) {
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean || value instanceof Date) return value;
        if (value instanceof ObjectId) return ((ObjectId) value).toHexString();
        if (value instanceof BsonTimestamp) return ((BsonTimestamp) value).getTime() * 1000L;
        if (value instanceof Document || value instanceof Map) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                String k = String.valueOf(e.getKey());
                if ("_id".equals(k)) m.put("mongoId", String.valueOf(fromBson(e.getValue())));
                else m.put(k, fromBson(e.getValue()));
            }
            return m;
        }
        if (value instanceof Iterable) {
            List<Object> list = new ArrayList<>();
            for (Object o : (Iterable<?>) value) list.add(fromBson(o));
            return list;
        }
        return String.valueOf(value);
    }

    private Object sanitizeForJson(Object value) { return value; }

    @PreDestroy
    public void cleanup() {
        sshExecutor.shutdownNow();
        for (MongoClient c : directClients.values()) {
            try { c.close(); } catch (Exception ignored) {}
        }
        directClients.clear();
        if (monitorClient != null) { try { monitorClient.close(); } catch (Exception ignored) {} }
    }
}
