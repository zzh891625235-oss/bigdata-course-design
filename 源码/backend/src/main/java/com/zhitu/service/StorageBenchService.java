package com.zhitu.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Projections;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * 存储性能测试引擎（课设 M3）。
 *
 * 直接在后端 JVM 内通过 JDBC（TiDB）与 MongoDB Driver 发起真实多线程压测，
 * 避免 Python 脚本与页面之间的跨语言桥接开销。写入与写压测统一使用专用隔离表
 * bench_write_test / bench_write_opt 和专用集合 bench_doc_test，绝不修改 M1 业务表行数。
 */
@Service
public class StorageBenchService {

    private final JdbcTemplate jdbcTemplate;
    private final MongoTemplate mongoTemplate;
    private final Deque<Map<String, Object>> history = new ConcurrentLinkedDeque<>();

    /** 可选注入 Redis（单测直接 new StorageBenchService(null, null) 时为 null，Redis 测试方法给出明确报错而非 NPE） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RedisCacheService redisCache;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private volatile boolean tablesReady = false;
    private volatile boolean mongoIndexReady = false;
    private volatile long[] mongoSampleUserIds = new long[0];

    /** 用于拼接近似真实文本压缩率的中文词语池 */
    private static final String[] WORDS = {
        "数据库", "分布式", "学习行为", "课程章节", "时间戳", "索引", "副本集", "一致性", "吞吐率", "延迟分布",
        "学生档案", "教学资源", "点击流", "知识图谱", "算法训练", "存储引擎", "压缩比", "分片键", "事务日志", "缓存命中",
        "消息队列", "微服务", "聚合统计", "负载均衡", "持久化", "容灾恢复", "网络协议", "线程池", "内存页", "数据块"
    };

    public StorageBenchService(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
    }

    public synchronized void ensureTables() {
        if (tablesReady) return;
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS bench_write_test (" +
            "id BIGINT NOT NULL AUTO_INCREMENT, user_id BIGINT NOT NULL, course_id BIGINT DEFAULT NULL, " +
            "event_type VARCHAR(32) NOT NULL DEFAULT 'BENCH_WRITE', duration INT NOT NULL DEFAULT 0, " +
            "payload VARCHAR(128) DEFAULT NULL, created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3), " +
            "PRIMARY KEY (id), KEY idx_bwt_user (user_id, duration)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS bench_write_opt (" +
            "id BIGINT NOT NULL AUTO_RANDOM(5), user_id BIGINT NOT NULL, course_id BIGINT DEFAULT NULL, " +
            "event_type VARCHAR(32) NOT NULL DEFAULT 'BENCH_WRITE', duration INT NOT NULL DEFAULT 0, " +
            "payload VARCHAR(128) DEFAULT NULL, created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3), " +
            "PRIMARY KEY (id), KEY idx_bwo_user (user_id, duration)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS storage_bench_record (" +
            "id BIGINT NOT NULL AUTO_RANDOM(5), bench_type VARCHAR(32) NOT NULL, label VARCHAR(255) DEFAULT NULL, " +
            "params_json TEXT, start_time VARCHAR(32) NOT NULL, end_time VARCHAR(32) NOT NULL, " +
            "qps DOUBLE DEFAULT 0, p50_ms DOUBLE DEFAULT 0, p95_ms DOUBLE DEFAULT 0, p99_ms DOUBLE DEFAULT 0, " +
            "error_rate_pct DOUBLE DEFAULT 0, result_json LONGTEXT, raw_log MEDIUMTEXT, " +
            "PRIMARY KEY (id), KEY idx_bbr_end_time (end_time)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='存储压测历史持久化记录'");
        tablesReady = true;
        ensureMongoBenchIndex();
    }

    /** 为 MongoDB 条件查询负载建立 {userId:1, eventType:1} 复合索引（幂等，10 万上下文文档走索引而非全表扫描） */
    private void ensureMongoBenchIndex() {
        if (mongoIndexReady) return;
        try {
            mongoTemplate.getCollection("learning_event_context").createIndex(
                new Document("userId", 1).append("eventType", 1),
                new IndexOptions().name("idx_ctx_user_type"));
            Set<Long> ids = new LinkedHashSet<>();
            for (Document d : mongoTemplate.getCollection("learning_event_context")
                    .find().projection(new Document("userId", 1).append("_id", 0)).limit(20000)) {
                Object uid = d.get("userId");
                if (uid instanceof Number) ids.add(((Number) uid).longValue());
            }
            long[] arr = new long[ids.size()];
            int i = 0;
            for (Long v : ids) arr[i++] = v;
            if (arr.length > 0) mongoSampleUserIds = arr;
        } catch (Exception ignored) {}
        mongoIndexReady = true;
    }

    // ==================== 1. 批量写入测试 ====================

    public Map<String, Object> batchWrite(int concurrency, int totalRows, String tableType) {
        ensureTables();
        int conc = clamp(concurrency, 1, 100);
        int rows = clamp(totalRows, 1000, 200000);
        final String table = "AUTO_RANDOM".equalsIgnoreCase(tableType) ? "bench_write_opt" : "bench_write_test";
        final int batchSize = 500;
        final int batches = Math.max(1, rows / batchSize);
        final AtomicInteger nextBatch = new AtomicInteger(0);
        final LongAdder successBatches = new LongAdder();
        final LongAdder failBatches = new LongAdder();
        final String startTime = nowMs();
        final List<String> rawLogs = Collections.synchronizedList(new ArrayList<>());
        rawLogs.add("[" + startTime + "] START batch-write table=" + table + " targetRows=" + rows
            + " concurrency=" + conc + " batchSize=" + batchSize);
        final AtomicBoolean running = new AtomicBoolean(true);
        final long startNano = System.nanoTime();

        Thread sampler = new Thread(() -> {
            long lastDone = 0;
            while (running.get()) {
                try { Thread.sleep(400); } catch (InterruptedException ie) { break; }
                long done = (long) successBatches.sum() * batchSize;
                if (done <= 0 || done >= rows) continue;
                double sec = (System.nanoTime() - startNano) / 1_000_000_000.0;
                rawLogs.add("[" + nowMs() + "] progress elapsed=" + round2(sec) + "s rowsDone=" + done
                    + " deltaRowsPerSec=" + (long) ((done - lastDone) / 0.4));
                lastDone = done;
                if (rawLogs.size() > 120) break;
            }
        }, "bench-log-sampler");
        sampler.setDaemon(true);

        ExecutorService pool = Executors.newFixedThreadPool(conc);
        List<Future<List<Double>>> futures = new ArrayList<>();
        long t0 = System.nanoTime();
        sampler.start();

        for (int i = 0; i < conc; i++) {
            futures.add(pool.submit(() -> {
                List<Double> lat = new ArrayList<>();
                Random rng = ThreadLocalRandom.current();
                while (true) {
                    int b = nextBatch.getAndIncrement();
                    if (b >= batches) break;
                    long bt = System.nanoTime();
                    try {
                        jdbcTemplate.update(buildBatchInsertSql(table, batchSize), buildBatchArgs(batchSize, rng));
                        successBatches.increment();
                        lat.add((System.nanoTime() - bt) / 1_000_000.0);
                    } catch (Exception e) {
                        failBatches.increment();
                    }
                }
                return lat;
            }));
        }
        List<Double> allLat = collectFutures(futures);
        pool.shutdown();
        running.set(false);
        double elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0;
        int okBatches = successBatches.intValue();
        String endTime = nowMs();

        Map<String, Object> stats = buildStats(allLat, okBatches * batchSize, failBatches.longValue(), elapsedSec, conc, "ROWS_PER_SEC");
        Map<String, Object> res = wrapResult("BATCH_WRITE", table + " 批量写入（batch=" + batchSize + "）", stats,
            "目标行数 " + rows + "，实际成功写入约 " + stats.get("totalOps") + " 行");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("tableType", tableType);
        params.put("table", table);
        params.put("targetRows", rows);
        params.put("concurrency", conc);
        params.put("batchSize", batchSize);
        res.put("params", params);
        res.put("startTime", startTime);
        res.put("endTime", endTime);
        rawLogs.add("[" + endTime + "] END elapsed=" + stats.get("elapsedSec") + "s qps=" + stats.get("qps")
            + " successRows=" + stats.get("successCount") + " failBatches=" + stats.get("failCount")
            + " p95BatchMs=" + stats.get("p95Ms"));
        res.put("rawLog", joinLogs(rawLogs));
        persistRecord(res, params, startTime, endTime, String.valueOf(res.get("rawLog")));
        return res;
    }

    private String buildBatchInsertSql(String table, int n) {
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(table)
                .append(" (user_id, course_id, event_type, duration, payload) VALUES ");
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(",");
            sb.append("(?,?,?,?,?)");
        }
        return sb.toString();
    }

    private Object[] buildBatchArgs(int n, Random rng) {
        Object[] args = new Object[n * 5];
        for (int i = 0; i < n; i++) {
            int o = i * 5;
            args[o] = 1 + rng.nextInt(100000);
            args[o + 1] = 1 + rng.nextInt(1500);
            args[o + 2] = "BENCH_WRITE";
            args[o + 3] = rng.nextInt(3600);
            args[o + 4] = "bench-payload-" + rng.nextInt(1000000);
        }
        return args;
    }

    // ==================== 2. 通用读/写并发压测（时间窗驱动） ====================

    /**
     * @param workload POINT_READ(主键点查) / HOT_READ(80%打向热点课程与用户) / POINT_WRITE(单行写压测表) / HOTSPOT_WRITE(热点用户单行写)
     */
    public Map<String, Object> runLoad(String workload, int concurrency, int durationSec, boolean cleanBeforeWrite) {
        ensureTables();
        int conc = clamp(concurrency, 1, 100);
        int dur = clamp(durationSec, 1, 15);
        final String wl = workload == null ? "POINT_READ" : workload.toUpperCase(Locale.ROOT);
        final boolean isWrite = wl.contains("WRITE");
        final String table = wl.contains("OPT") ? "bench_write_opt" : "bench_write_test";
        if (isWrite && cleanBeforeWrite) {
            cleanWriteTable(table);
        }

        // 预生成 600 个时间范围窗口（每次 2 小时），避免压测热路径反复解析日期字符串
        final java.sql.Timestamp[] rangeStart = new java.sql.Timestamp[600];
        final java.sql.Timestamp[] rangeEnd = new java.sql.Timestamp[600];
        if ("RANGE_READ".equals(wl)) {
            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.set(2025, java.util.Calendar.JANUARY, 1, 0, 0, 0);
            long base = cal.getTimeInMillis();
            for (int i = 0; i < 600; i++) {
                rangeStart[i] = new java.sql.Timestamp(base + i * 86400_000L);
                rangeEnd[i] = new java.sql.Timestamp(base + i * 86400_000L + 2 * 3600_000L);
            }
        }

        ExecutorService pool = Executors.newFixedThreadPool(conc);
        CountDownLatch ready = new CountDownLatch(conc);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<List<Double>>> futures = new ArrayList<>();
        final LongAdder okCount = new LongAdder();
        final LongAdder failCount = new LongAdder();
        final String startTime = nowMs();
        final List<String> rawLogs = Collections.synchronizedList(new ArrayList<>());
        rawLogs.add("[" + startTime + "] START workload=" + wl + " concurrency=" + conc + " durationSec=" + dur);

        for (int i = 0; i < conc; i++) {
            futures.add(pool.submit(() -> {
                List<Double> lat = new ArrayList<>();
                Random rng = ThreadLocalRandom.current();
                ready.countDown();
                try { startGate.await(5, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                long stopAt = System.currentTimeMillis() + dur * 1000L;
                while (System.currentTimeMillis() < stopAt) {
                    long bt = System.nanoTime();
                    try {
                        switch (wl) {
                            case "INDEX_READ": {
                                // 普通二级索引查询：走 idx_event_user_time(user_id, event_time)
                                long uid = 1 + rng.nextInt(100000);
                                jdbcTemplate.queryForList("SELECT event_id, course_id, duration FROM learning_behavior_event WHERE user_id = ? LIMIT 20", uid);
                                break;
                            }
                            case "RANGE_READ": {
                                // 索引范围查询：走 idx_event_time(event_time)
                                int ri = rng.nextInt(rangeStart.length);
                                jdbcTemplate.queryForList("SELECT event_id, user_id, event_time FROM learning_behavior_event WHERE event_time >= ? AND event_time < ? LIMIT 100",
                                    rangeStart[ri], rangeEnd[ri]);
                                break;
                            }
                            case "MONGO_COND_READ": {
                                // MongoDB 条件查询：走 learning_event_context 的 {userId, eventType} 复合索引前缀，排除大字段 rawPayload
                                long[] uids = mongoSampleUserIds;
                                long muid = uids.length > 0 ? uids[rng.nextInt(uids.length)] : (1 + rng.nextInt(100000));
                                mongoTemplate.getCollection("learning_event_context")
                                    .find(new Document("userId", muid))
                                    .projection(new Document("eventId", 1).append("eventType", 1).append("sessionId", 1).append("durationSec", 1))
                                    .limit(20).into(new ArrayList<>());
                                break;
                            }
                            case "HOT_READ": {
                                if (rng.nextInt(100) < 80) {
                                    jdbcTemplate.queryForList("SELECT event_id, duration FROM learning_behavior_event WHERE course_id = 3 ORDER BY event_time DESC LIMIT 20");
                                } else {
                                    long uid = 1 + rng.nextInt(100000);
                                    jdbcTemplate.queryForList("SELECT event_id, duration FROM learning_behavior_event WHERE user_id = ? ORDER BY event_time DESC LIMIT 20", uid);
                                }
                                break;
                            }
                            case "POINT_WRITE": {
                                jdbcTemplate.update("INSERT INTO " + table + " (user_id, course_id, event_type, duration, payload) VALUES (?,?,?,?,?)",
                                    1 + rng.nextInt(100000), 1 + rng.nextInt(1500), "POINT_WRITE", rng.nextInt(3600), "p-" + rng.nextInt(1000000));
                                break;
                            }
                            case "HOTSPOT_WRITE": {
                                // 80% 固定写同一个热点用户 user_id=1（写局部性与热点 Key）
                                long uid = rng.nextInt(100) < 80 ? 1L : (1 + rng.nextInt(100000));
                                jdbcTemplate.update("INSERT INTO " + table + " (user_id, course_id, event_type, duration, payload) VALUES (?,?,?,?,?)",
                                    uid, 3, "HOT_WRITE", rng.nextInt(3600), "h-" + rng.nextInt(1000000));
                                break;
                            }
                            case "POINT_READ":
                            default: {
                                long eid = 1 + rng.nextInt(1000000);
                                jdbcTemplate.queryForList("SELECT event_id, user_id, event_type, duration FROM learning_behavior_event WHERE event_id = ?", eid);
                                break;
                            }
                        }
                        okCount.increment();
                        lat.add((System.nanoTime() - bt) / 1_000_000.0);
                    } catch (Exception e) {
                        failCount.increment();
                    }
                }
                return lat;
            }));
        }
        try { ready.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        long t0 = System.nanoTime();
        startGate.countDown();
        final long startNano = t0;
        final AtomicBoolean running = new AtomicBoolean(true);
        Thread sampler = new Thread(() -> {
            long lastOps = 0;
            while (running.get()) {
                try { Thread.sleep(400); } catch (InterruptedException ie) { break; }
                long ops = okCount.sum();
                double sec = (System.nanoTime() - startNano) / 1_000_000_000.0;
                if (sec >= 0.5) {
                    rawLogs.add("[" + nowMs() + "] sample t=" + round2(sec) + "s ops=" + ops
                        + " fail=" + failCount.sum() + " windowQps=" + (long) ((ops - lastOps) / 0.4));
                    lastOps = ops;
                    if (rawLogs.size() > 120) break;
                }
            }
        }, "bench-read-sampler");
        sampler.setDaemon(true);
        sampler.start();

        List<Double> allLat = collectFutures(futures);
        pool.shutdown();
        running.set(false);
        double elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0;
        String endTime = nowMs();

        Map<String, Object> stats = buildStats(allLat, okCount.intValue(), failCount.intValue(), elapsedSec, conc, "OPS_PER_SEC");
        String label = workloadLabel(wl) + " · 并发 " + conc;
        Map<String, Object> res = wrapResult(wl, label, stats, "持续压测窗口 " + dur + " 秒");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("workload", wl);
        params.put("concurrency", conc);
        params.put("durationSec", dur);
        res.put("params", params);
        res.put("startTime", startTime);
        res.put("endTime", endTime);
        rawLogs.add("[" + endTime + "] END elapsed=" + stats.get("elapsedSec") + "s totalRequests=" + stats.get("totalRequests")
            + " ok=" + stats.get("successCount") + " fail=" + stats.get("failCount") + " qps=" + stats.get("qps")
            + " p50=" + stats.get("p50Ms") + "ms p95=" + stats.get("p95Ms") + "ms p99=" + stats.get("p99Ms") + "ms errorRate=" + stats.get("errorRatePct") + "%");
        res.put("rawLog", joinLogs(rawLogs));
        persistRecord(res, params, startTime, endTime, String.valueOf(res.get("rawLog")));
        return res;
    }

    private String workloadLabel(String wl) {
        switch (wl) {
            case "INDEX_READ": return "普通索引查询（idx_event_user_time）";
            case "RANGE_READ": return "时间范围查询（idx_event_time）";
            case "MONGO_COND_READ": return "MongoDB 条件查询（userId+eventType）";
            case "HOT_READ": return "热点读（80%热点课程）";
            case "POINT_WRITE": return "均匀写（分散用户）";
            case "HOTSPOT_WRITE": return "热点写（80%同一用户）";
            case "POINT_READ":
            default: return "单查询主键点读（event_id）";
        }
    }

    // ==================== 3. 一键并发 10/50/100 套件 ====================

    public Map<String, Object> concurrencySuite(String workload, List<Integer> levels, int durationSec) {
        List<Integer> lv = (levels == null || levels.isEmpty()) ? Arrays.asList(10, 50, 100) : levels;
        boolean isWrite = workload != null && workload.toUpperCase(Locale.ROOT).contains("WRITE");
        if (isWrite) cleanWriteTable("bench_write_test");
        List<Map<String, Object>> items = new ArrayList<>();
        long t0 = System.currentTimeMillis();
        for (Integer c : lv) {
            Map<String, Object> r = runLoad(workload == null ? "POINT_READ" : workload, c == null ? 10 : c, durationSec, false);
            items.add(r);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("suite", "CONCURRENCY_SUITE");
        out.put("workload", workload);
        out.put("items", items);
        out.put("totalCostMs", System.currentTimeMillis() - t0);
        return out;
    }

    // ==================== 4. 热点读写对比套件 ====================

    public Map<String, Object> hotspotSuite(int concurrency, int durationSec) {
        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(runLoad("POINT_READ", concurrency, durationSec, false));
        items.add(runLoad("HOT_READ", concurrency, durationSec, false));
        cleanWriteTable("bench_write_test");
        items.add(runLoad("POINT_WRITE", concurrency, durationSec, false));
        cleanWriteTable("bench_write_test");
        items.add(runLoad("HOTSPOT_WRITE", concurrency, durationSec, false));
        cleanWriteTable("bench_write_test");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("suite", "HOTSPOT_SUITE");
        out.put("items", items);
        out.put("totalCostMs", System.currentTimeMillis() - t0);
        return out;
    }

    // ==================== 5. MongoDB 大文档读写测试 ====================

    public Map<String, Object> mongoBigDoc(int docSizeKb, int writeDocs, int readOps, int concurrency) {
        ensureTables();
        final String startTime = nowMs();
        int kb = clamp(docSizeKb, 10, 500);
        int wn = clamp(writeDocs, 50, 2000);
        int rn = clamp(readOps, 50, 5000);
        int conc = clamp(concurrency, 1, 50);

        MongoCollection<Document> col = mongoTemplate.getCollection("bench_doc_test");
        // 彻底 drop 压测专用集合以释放 WiredTiger 历史空洞分配空间，保证本档 storageSize 精确对应本档文档
        col.drop();
        final String batchTag = "bigdoc-" + System.currentTimeMillis();
        final List<String> chunks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            chunks.add(randomWordsText(kb * 1024 / 4));
        }

        // ---- 写入阶段 ----
        ExecutorService pool = Executors.newFixedThreadPool(conc);
        AtomicInteger writeSeq = new AtomicInteger(0);
        List<Future<List<Double>>> wFutures = new ArrayList<>();
        final LongAdder wOk = new LongAdder();
        final LongAdder wFail = new LongAdder();
        long tw0 = System.nanoTime();
        for (int i = 0; i < conc; i++) {
            wFutures.add(pool.submit(() -> {
                List<Double> lat = new ArrayList<>();
                Random rng = ThreadLocalRandom.current();
                while (true) {
                    int idx = writeSeq.getAndIncrement();
                    if (idx >= wn) break;
                    StringBuilder sb = new StringBuilder(kb * 1100);
                    sb.append(chunks.get(idx % 4)).append(chunks.get((idx + 1) % 4));
                    sb.append(chunks.get((idx + 2) % 4)).append(chunks.get((idx + 3) % 4));
                    long bt = System.nanoTime();
                    try {
                        col.insertOne(new Document("benchBatch", batchTag).append("seq", idx)
                            .append("docSizeKb", kb).append("content", sb.toString()));
                        wOk.increment();
                        lat.add((System.nanoTime() - bt) / 1_000_000.0);
                    } catch (Exception e) { wFail.increment(); }
                }
                return lat;
            }));
        }
        List<Double> wLat = collectFutures(wFutures);
        pool.shutdown();
        double wSec = (System.nanoTime() - tw0) / 1_000_000_000.0;

        // ---- 采集空间压缩比（清理前） ----
        double logicalMb = 0, storageMb = 0, compressPct = 0;
        int actualDocs = 0;
        String spaceError = null;
        try {
            // fsync 为 admin 库专属命令：必须在 admin 库执行以强制触发 WiredTiger checkpoint
            mongoTemplate.getMongoDatabaseFactory().getMongoDatabase("admin")
                    .runCommand(new Document("fsync", 1));
            Document st = mongoTemplate.getDb().runCommand(new Document("collStats", "bench_doc_test"));
            logicalMb = ((Number) st.getOrDefault("size", 0)).doubleValue() / 1048576.0;
            storageMb = ((Number) st.getOrDefault("storageSize", 0)).doubleValue() / 1048576.0;
            actualDocs = ((Number) st.getOrDefault("count", 0)).intValue();
            compressPct = logicalMb > 0 ? Math.round((1 - storageMb / logicalMb) * 1000.0) / 10.0 : 0;
        } catch (Exception e) {
            spaceError = e.getClass().getSimpleName() + ": " + e.getMessage();
        }

        // ---- 读取阶段（按刚写入文档的 _id 随机点读完整大文档） ----
        List<Object> ids = new ArrayList<>();
        for (Document d : col.find(new Document("benchBatch", batchTag)).projection(Projections.include("_id"))) {
            ids.add(d.get("_id"));
        }
        ExecutorService rpool = Executors.newFixedThreadPool(conc);
        AtomicInteger readSeq = new AtomicInteger(0);
        List<Future<List<Double>>> rFutures = new ArrayList<>();
        final LongAdder rOk = new LongAdder();
        final LongAdder rFail = new LongAdder();
        long tr0 = System.nanoTime();
        for (int i = 0; i < conc; i++) {
            rFutures.add(rpool.submit(() -> {
                List<Double> lat = new ArrayList<>();
                long checksum = 0;
                while (true) {
                    int idx = readSeq.getAndIncrement();
                    if (idx >= rn || ids.isEmpty()) break;
                    Object id = ids.get(idx % ids.size());
                    long bt = System.nanoTime();
                    try {
                        Document d = col.find(new Document("_id", id)).first();
                        if (d != null && d.getString("content") != null) checksum += d.getString("content").length();
                        rOk.increment();
                        lat.add((System.nanoTime() - bt) / 1_000_000.0);
                    } catch (Exception e) { rFail.increment(); }
                }
                if (checksum == Long.MIN_VALUE) throw new IllegalStateException("unreachable");
                return lat;
            }));
        }
        List<Double> rLat = collectFutures(rFutures);
        rpool.shutdown();
        double rSec = (System.nanoTime() - tr0) / 1_000_000_000.0;

        Map<String, Object> wStats = buildStats(wLat, wOk.intValue(), wFail.intValue(), wSec, conc, "DOCS_PER_SEC");
        Map<String, Object> rStats = buildStats(rLat, rOk.intValue(), rFail.intValue(), rSec, conc, "DOCS_PER_SEC");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "MONGO_BIGDOC");
        out.put("label", "MongoDB 大文档读写（约 " + kb + " KB/篇）");
        out.put("docSizeKb", kb);
        out.put("writeStats", wStats);
        out.put("readStats", rStats);
        Map<String, Object> space = new LinkedHashMap<>();
        space.put("logicalMB", round2(logicalMb));
        space.put("storageMB", round2(storageMb));
        space.put("compressionRatioPct", compressPct);
        space.put("docsInBenchCollection", actualDocs);
        if (spaceError != null) space.put("spaceError", spaceError);
        out.put("spaceAfterWrite", space);
        out.put("timestamp", nowStr());

        // 默认自动清理本轮压测大文档，避免反复测试撑大磁盘
        col.deleteMany(new Document("benchBatch", batchTag));
        out.put("cleanedUp", true);

        String endTime = nowMs();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("docSizeKb", kb);
        params.put("writeDocs", wn);
        params.put("readOps", rn);
        params.put("concurrency", conc);
        out.put("params", params);
        out.put("startTime", startTime);
        out.put("endTime", endTime);
        String rawLog = String.join("\n", Arrays.asList(
            "[" + startTime + "] START mongo-bigdoc sizeKb=" + kb + " writeDocs=" + wn + " readOps=" + rn + " concurrency=" + conc,
            "[" + nowMs() + "] WRITE DONE docs=" + wStats.get("totalOps") + " fail=" + wStats.get("failCount")
                + " qps=" + wStats.get("qps") + " p50=" + wStats.get("p50Ms") + "ms p95=" + wStats.get("p95Ms") + "ms p99=" + wStats.get("p99Ms") + "ms",
            "[" + nowMs() + "] READ DONE ops=" + rStats.get("totalOps") + " fail=" + rStats.get("failCount")
                + " qps=" + rStats.get("qps") + " p50=" + rStats.get("p50Ms") + "ms p95=" + rStats.get("p95Ms") + "ms p99=" + rStats.get("p99Ms") + "ms",
            "[" + endTime + "] SPACE logicalMB=" + space.get("logicalMB") + " storageMB=" + space.get("storageMB")
                + " compressionRatioPct=" + space.get("compressionRatioPct") + "% cleaned=" + out.get("cleanedUp")
        ));
        out.put("rawLog", rawLog);
        persistRecord(out, params, startTime, endTime, rawLog);
        return out;
    }

    private String randomWordsText(int targetBytes) {
        StringBuilder sb = new StringBuilder(targetBytes + 64);
        Random r = ThreadLocalRandom.current();
        int approxBytes = 0;
        while (approxBytes < targetBytes) {
            String w = WORDS[r.nextInt(WORDS.length)];
            sb.append(w).append(' ');
            approxBytes += w.getBytes(StandardCharsets.UTF_8).length + 1;
        }
        return sb.toString();
    }

    // ==================== 6. 空间统计 ====================

    public Map<String, Object> spaceStats() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> tidbTables = new ArrayList<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT table_name AS table_name, table_rows AS table_rows, data_length AS data_length, index_length AS index_length " +
                "FROM information_schema.tables WHERE table_schema = DATABASE() ORDER BY data_length DESC");
            long totalData = 0, totalIdx = 0;
            for (Map<String, Object> r : rows) {
                long dl = ((Number) r.getOrDefault("data_length", 0)).longValue();
                long il = ((Number) r.getOrDefault("index_length", 0)).longValue();
                totalData += dl; totalIdx += il;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", r.get("table_name"));
                m.put("rows", ((Number) r.getOrDefault("table_rows", 0)).longValue());
                m.put("dataMB", round2(dl / 1048576.0));
                m.put("indexMB", round2(il / 1048576.0));
                m.put("totalMB", round2((dl + il) / 1048576.0));
                tidbTables.add(m);
            }
            Map<String, Object> tSummary = new LinkedHashMap<>();
            tSummary.put("totalDataMB", round2(totalData / 1048576.0));
            tSummary.put("totalIndexMB", round2(totalIdx / 1048576.0));
            out.put("tidbSummary", tSummary);
        } catch (Exception e) {
            out.put("tidbError", e.getMessage());
        }
        out.put("tidbTables", tidbTables);

        List<Map<String, Object>> mongoCols = new ArrayList<>();
        Set<String> colNames = new LinkedHashSet<>();
        for (String n : mongoTemplate.getDb().listCollectionNames()) colNames.add(n);
        int colGuard = 0;
        for (String name : colNames) {
            if (++colGuard > 40) break;
            if (name.startsWith("system.")) continue;
            try {
                Document st = mongoTemplate.getDb().runCommand(new Document("collStats", name));
                if (st.getInteger("count", 0) == 0) continue;
                double sizeB = ((Number) st.getOrDefault("size", 0)).doubleValue();
                double stSizeB = ((Number) st.getOrDefault("storageSize", 0)).doubleValue();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("collection", name);
                m.put("count", st.getInteger("count", 0));
                m.put("sizeMB", round2(sizeB / 1048576.0));
                m.put("storageMB", round2(stSizeB / 1048576.0));
                m.put("avgObjKB", round2(sizeB / Math.max(1, st.getInteger("count", 1)) / 1024.0));
                m.put("compressionRatioPct", sizeB > 0 ? round2((1 - stSizeB / sizeB) * 100.0) : 0.0);
                mongoCols.add(m);
            } catch (Exception ignored) {}
        }
        out.put("mongoCollections", mongoCols);

        // Redis 内存占用与 key 空间（第三数据库：内存缓存）
        try {
            if (redisCache != null && redisCache.ping()) {
                StringRedisTemplate t = redisCache.redis();
                Properties info = t.execute((RedisCallback<Properties>) conn -> conn.serverCommands().info());
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("usedMemoryHuman", info == null ? null : info.getProperty("used_memory_human"));
                r.put("maxMemoryHuman", info == null ? null : info.getProperty("maxmemory_human"));
                r.put("maxMemoryPolicy", info == null ? null : info.getProperty("maxmemory_policy"));
                r.put("redisVersion", info == null ? null : info.getProperty("redis_version"));
                r.put("topology", "SINGLE_NODE");
                out.put("redis", r);
            }
        } catch (Exception ignored) {}
        out.put("note", "TiDB information_schema 统计为单副本逻辑数据/索引大小（集群默认 3 副本）；MongoDB storageMB 为 WiredTiger 压缩后磁盘占用；Redis 为单节点内存缓存（used_memory / maxmemory）。");
        return out;
    }

    // ==================== 清理与历史 ====================

    public Map<String, Object> cleanup() {
        ensureTables();
        cleanWriteTable("bench_write_test");
        cleanWriteTable("bench_write_opt");
        mongoTemplate.getCollection("bench_doc_test").deleteMany(new Document());
        long redisDeleted = 0;
        if (redisCache != null && redisCache.ping()) {
            try {
                StringRedisTemplate t = redisCache.redis();
                if (t != null) {
                    redisDeleted = redisCache.deleteKeysByPattern(REDIS_BENCH_PREFIX + "*");
                }
            } catch (Exception ignored) {}
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("redisKeysDeleted", redisDeleted);
        m.put("message", "专用压测表 bench_write_test / bench_write_opt、集合 bench_doc_test 与 Redis 测试 prefix(zhitu:bench:redis:*) 已清空（业务表与业务缓存未做任何改动）");
        return m;
    }

    // ==================== 7. Redis 性能测试（功能二：三数据库压测扩展） ====================

    private static final String REDIS_BENCH_PREFIX = "zhitu:bench:redis:";

    private void requireRedis() {
        if (redisCache == null || !redisCache.ping()) {
            throw new IllegalStateException("Redis 不可用：请检查 VM 上 zhitu-redis 容器与 REDIS_HOST/REDIS_PORT 配置");
        }
    }

    /**
     * Redis 综合性能测试：批量写入（Pipeline / 并发 SET）、单条查询（GET）、并发查询、并发写入、大 Value 读写、热点计数。
     *
     * @param mode         BATCH_WRITE / POINT_READ / CONCURRENT_READ / CONCURRENT_WRITE / LARGE_VALUE
     * @param concurrency  1~100
     * @param totalOps     操作数（批量写/写入轮次），1~200000
     * @param durationSec  时长型负载窗口（秒）
     * @param valueSizeKb  大 Value 字节大小（1~500 KB）
     */
    public Map<String, Object> redisBench(String mode, int concurrency, int totalOps, int durationSec, int valueSizeKb) {
        ensureTables();
        requireRedis();
        final String m = mode == null ? "BATCH_WRITE" : mode.toUpperCase(Locale.ROOT);
        final StringRedisTemplate redis = redisCache.redis();
        final String startTime = nowMs();
        final List<String> rawLogs = Collections.synchronizedList(new ArrayList<>());
        int conc = clamp(concurrency, 1, 100);
        int ops = clamp(totalOps, 1, 200000);
        int dur = clamp(durationSec, 1, 15);
        int kb = clamp(valueSizeKb, 1, 500);
        String runTag = UUID.randomUUID().toString();

        if ("BATCH_WRITE".equals(m) || "CONCURRENT_WRITE".equals(m)) {
            final int target = ops;
            final int pipeSize = "BATCH_WRITE".equals(m) ? 500 : 1;
            final AtomicInteger next = new AtomicInteger(0);
            ExecutorService pool = Executors.newFixedThreadPool(conc);
            CountDownLatch ready = new CountDownLatch(conc), start = new CountDownLatch(1);
            List<Future<List<Double>>> futures = new ArrayList<>();
            LongAdder ok = new LongAdder(), fail = new LongAdder();
            String payload = "{\"bench\":true,\"eventType\":\"BENCH_WRITE\",\"duration\":120}";
            long t0 = System.nanoTime();
            for (int i = 0; i < conc; i++) {
                futures.add(pool.submit(() -> {
                    List<Double> lat = new ArrayList<>();
                    ready.countDown();
                    try { start.await(5, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    if (pipeSize > 1) {
                        while (true) {
                            int batchStart = next.getAndAdd(pipeSize);
                            if (batchStart >= target) break;
                            int end = Math.min(batchStart + pipeSize, target);
                            long bt = System.nanoTime();
                            try {
                                redis.executePipelined((RedisCallback<Object>) conn -> {
                                    for (int k = batchStart; k < end; k++) {
                                        byte[] key = (REDIS_BENCH_PREFIX + runTag + ":w:" + k).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                                        byte[] val = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                                        conn.stringCommands().setEx(key, 300, val);
                                    }
                                    return null;
                                });
                                ok.add(end - batchStart);
                                lat.add((System.nanoTime() - bt) / 1_000_000.0);
                            } catch (Exception e) { fail.add(end - batchStart); }
                        }
                    } else {
                        while (true) {
                            int idx = next.getAndIncrement();
                            if (idx >= target) break;
                            long bt = System.nanoTime();
                            try {
                                redis.opsForValue().set(REDIS_BENCH_PREFIX + runTag + ":w:" + idx, payload, 300, TimeUnit.SECONDS);
                                ok.increment();
                                lat.add((System.nanoTime() - bt) / 1_000_000.0);
                            } catch (Exception e) { fail.increment(); }
                        }
                    }
                    return lat;
                }));
            }
            try { ready.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            start.countDown();
            List<Double> allLat = collectFutures(futures);
            pool.shutdown();
            double sec = (System.nanoTime() - t0) / 1_000_000_000.0;
            Map<String, Object> stats = buildStats(allLat, ok.sum(), fail.sum(), sec, conc,
                    "BATCH_WRITE".equals(m) ? "KEYS_PER_SEC" : "OPS_PER_SEC");
            if (pipeSize > 1) {
                stats.put("latencyUnit", "ms/batch");
                stats.put("amortizedMsPerKey", ok.sum()==0 ? null : allLat.stream().mapToDouble(Double::doubleValue).sum()/ok.sum());
            }
            String endTime = nowMs();
            String note = "BATCH_WRITE".equals(m)
                    ? "Pipeline 每批 " + pipeSize + " 个 SET EX 300 命令打包一次往返；P50/P95/P99 为整批延迟，吞吐为成功 key 数 / 总耗时"
                    : "并发单条 SET key value EX 300（测试 key 前缀 " + REDIS_BENCH_PREFIX + "）";
            Map<String, Object> res = wrapResult(m, "Redis " + ("BATCH_WRITE".equals(m) ? "Pipeline 批量写" : "并发单条写")
                    + " · 并发 " + conc + " · 目标 " + target + " key", stats, note);
            res.put("dataStructure", "String");
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("engine", "REDIS"); params.put("mode", m); params.put("concurrency", conc);
            params.put("totalOps", target); params.put("pipeSize", pipeSize); params.put("valueBytes", payload.length());
            res.put("params", params); res.put("startTime", startTime); res.put("endTime", endTime);
            rawLogs.add("[" + startTime + "] START redis-bench mode=" + m + " conc=" + conc + " targetOps=" + target);
            rawLogs.add("[" + endTime + "] END elapsed=" + stats.get("elapsedSec") + "s ok=" + ok.sum() + " fail=" + fail.sum()
                    + " qps=" + stats.get("qps") + " p95=" + stats.get("p95Ms") + "ms p99=" + stats.get("p99Ms") + "ms");
            res.put("rawLog", joinLogs(rawLogs));
            persistRecord(res, params, startTime, endTime, String.valueOf(res.get("rawLog")));
            return res;
        }

        if ("POINT_READ".equals(m) || "CONCURRENT_READ".equals(m)) {
            int seed = Math.min(ops, 10000);
            String cachedValue = "{\"bench\":true,\"mode\":\"READ_SEED\",\"payload\":\"redis-7\"}";
            for (int i = 0; i < seed; i++) {
                redis.opsForValue().set(REDIS_BENCH_PREFIX + runTag + ":r:" + i, cachedValue, 300, TimeUnit.SECONDS);
            }
            final int readWindowMode = "POINT_READ".equals(m) ? 1 : 0;
            final int concEff = "POINT_READ".equals(m) ? clamp(concurrency, 1, 10) : conc;
            final int targetSeed = seed;
            final AtomicInteger remainingReads = new AtomicInteger(ops);
            ExecutorService pool = Executors.newFixedThreadPool(concEff);
            CountDownLatch ready = new CountDownLatch(concEff), start = new CountDownLatch(1);
            List<Future<List<Double>>> futures = new ArrayList<>();
            LongAdder ok = new LongAdder(), fail = new LongAdder();
            long t0 = System.nanoTime();
            for (int i = 0; i < concEff; i++) {
                futures.add(pool.submit(() -> {
                    List<Double> lat = new ArrayList<>();
                    Random rng = ThreadLocalRandom.current();
                    ready.countDown();
                    try { start.await(5, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    long stopAt = System.currentTimeMillis() + dur * 1000L;
                    int seq = 0;
                    while (readWindowMode == 1 ? remainingReads.getAndDecrement() > 0 : System.currentTimeMillis() < stopAt) {
                        int idx = rng.nextInt(targetSeed);
                        long bt = System.nanoTime();
                        try {
                            String v = redis.opsForValue().get(REDIS_BENCH_PREFIX + runTag + ":r:" + idx);
                            if (v != null) ok.increment(); else fail.increment();
                            lat.add((System.nanoTime() - bt) / 1_000_000.0);
                        } catch (Exception e) { fail.increment(); }
                        seq++;
                    }
                    return lat;
                }));
            }
            try { ready.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            start.countDown();
            List<Double> allLat = collectFutures(futures);
            pool.shutdown();
            double sec = (System.nanoTime() - t0) / 1_000_000_000.0;
            Map<String, Object> stats = buildStats(allLat, ok.sum(), fail.sum(), sec, concEff, "OPS_PER_SEC");
            String endTime = nowMs();
            Map<String, Object> res = wrapResult(m, "Redis " + ("POINT_READ".equals(m) ? "单条 GET 查询" : "并发 GET 查询")
                    + " · 并发 " + concEff, stats, "数据来自 " + seed + " 个真实写入的缓存 key");
            res.put("dataStructure", "String");
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("engine", "REDIS"); params.put("mode", m); params.put("concurrency", concEff);
            params.put("seedKeys", seed); if (readWindowMode == 1) params.put("totalOps", ops); params.put("durationSec", dur);
            res.put("params", params); res.put("startTime", startTime); res.put("endTime", endTime);
            rawLogs.add("[" + startTime + "] START redis-read mode=" + m + " conc=" + concEff + " seedKeys=" + seed);
            rawLogs.add("[" + endTime + "] END ok=" + ok.sum() + " fail=" + fail.sum() + " qps=" + stats.get("qps")
                    + " p50=" + stats.get("p50Ms") + "ms p95=" + stats.get("p95Ms") + "ms");
            res.put("rawLog", joinLogs(rawLogs));
            persistRecord(res, params, startTime, endTime, String.valueOf(res.get("rawLog")));
            return res;
        }

        if ("LARGE_VALUE".equals(m)) {
            if (ops > 2000 || (long) ops * kb > 32768) throw new IllegalArgumentException("大值测试上限 2000 次、单轮 32 MiB，请降低次数");
            int writeOps = ops;
            int readOps = writeOps * 2;
            char[] bytes = new char[kb * 1024];
            Arrays.fill(bytes, 'v');
            String value = new String(bytes);
            ExecutorService pool = Executors.newFixedThreadPool(conc);
            CountDownLatch ready = new CountDownLatch(conc), start = new CountDownLatch(1);
            List<Future<List<Double>>> wF = new ArrayList<>();
            final AtomicInteger wSeq = new AtomicInteger(0);
            LongAdder wOk = new LongAdder(), wFail = new LongAdder();
            long tw0 = System.nanoTime();
            for (int i = 0; i < conc; i++) {
                wF.add(pool.submit(() -> {
                    List<Double> lat = new ArrayList<>();
                    ready.countDown();
                    try { start.await(5, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    while (true) {
                        int idx = wSeq.getAndIncrement();
                        if (idx >= writeOps) break;
                        long bt = System.nanoTime();
                        try {
                            redis.opsForValue().set(REDIS_BENCH_PREFIX + runTag + ":big:" + idx, value, 300, TimeUnit.SECONDS);
                            wOk.increment();
                            lat.add((System.nanoTime() - bt) / 1_000_000.0);
                        } catch (Exception e) { wFail.increment(); }
                    }
                    return lat;
                }));
            }
            try { ready.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            start.countDown();
            List<Double> wLat = collectFutures(wF);
            double wSec = (System.nanoTime() - tw0) / 1_000_000_000.0;

            List<Future<List<Double>>> rF = new ArrayList<>();
            final AtomicInteger rSeq = new AtomicInteger(0);
            LongAdder rOk = new LongAdder(), rFail = new LongAdder();
            long tr0 = System.nanoTime();
            for (int i = 0; i < conc; i++) {
                rF.add(pool.submit(() -> {
                    List<Double> lat = new ArrayList<>();
                    while (true) {
                        int idx = rSeq.getAndIncrement();
                        if (idx >= readOps) break;
                        long bt = System.nanoTime();
                        try {
                            String v = redis.opsForValue().get(REDIS_BENCH_PREFIX + runTag + ":big:" + (idx % writeOps));
                            if (v != null) rOk.increment(); else rFail.increment();
                            lat.add((System.nanoTime() - bt) / 1_000_000.0);
                        } catch (Exception e) { rFail.increment(); }
                    }
                    return lat;
                }));
            }
            List<Double> rLat = collectFutures(rF);
            pool.shutdown();
            double rSec = (System.nanoTime() - tr0) / 1_000_000_000.0;

            Map<String, Object> ws = buildStats(wLat, wOk.sum(), wFail.sum(), wSec, conc, "OPS_PER_SEC");
            Map<String, Object> rs = buildStats(rLat, rOk.sum(), rFail.sum(), rSec, conc, "OPS_PER_SEC");
            String endTime = nowMs();
            Map<String, Object> res = wrapResult("REDIS_LARGE_VALUE", "Redis 大 Value 读写 · " + kb + "KB · 写入 " + writeOps + " 次",
                    ws, "对比 MongoDB 10KB~500KB 大文档读写测试；Redis 大 Value 限制为内存中整值读写");
            res.put("writeStats", ws); res.put("readStats", rs);
            res.put("valueSizeKb", kb); res.put("valueBytes", value.getBytes(StandardCharsets.UTF_8).length);
            res.put("dataStructure", "String（大 Value）");
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("engine", "REDIS"); params.put("mode", m); params.put("docSizeKb", kb);
            params.put("writeOps", writeOps); params.put("readOps", readOps); params.put("concurrency", conc);
            res.put("params", params); res.put("startTime", startTime); res.put("endTime", endTime);
            rawLogs.add("[" + startTime + "] START redis-bigvalue sizeKb=" + kb + " writeOps=" + writeOps + " concurrency=" + conc);
            rawLogs.add("[" + endTime + "] END writeQps=" + ws.get("qps") + " readQps=" + rs.get("qps")
                    + " writeP99=" + ws.get("p99Ms") + "ms readP99=" + rs.get("p99Ms") + "ms");
            res.put("rawLog", joinLogs(rawLogs));
            persistRecord(res, params, startTime, endTime, String.valueOf(res.get("rawLog")));
            return res;
        }

        throw new IllegalArgumentException("不支持的 Redis 测试模式：" + mode + "（可选 BATCH_WRITE / POINT_READ / CONCURRENT_READ / CONCURRENT_WRITE / LARGE_VALUE）");
    }

    private void cleanWriteTable(String table) {
        try { jdbcTemplate.execute("TRUNCATE TABLE " + table); } catch (Exception ignored) {}
    }

    void persistRecord(Map<String, Object> res, Map<String, Object> params,
                       String startTime, String endTime, String rawLog) {
        addHistoryMemory(res);
        try {
            Map<String, Object> st = (Map<String, Object>) res.get("stats");
            if (st == null) {
                Map<String, Object> ws = (Map<String, Object>) res.get("writeStats");
                st = ws != null ? ws : new LinkedHashMap<>();
            }
            double qps = numVal(st.get("qps"));
            double p50 = numVal(st.get("p50Ms"));
            double p95 = numVal(st.get("p95Ms"));
            double p99 = numVal(st.get("p99Ms"));
            double err = numVal(st.get("errorRatePct"));
            String type = String.valueOf(res.getOrDefault("type", "BENCH"));
            String label = String.valueOf(res.getOrDefault("label", type));
            String resJson = objectMapper.writeValueAsString(resWithoutRawLog(res));
            jdbcTemplate.update("INSERT INTO storage_bench_record " +
                "(bench_type, label, params_json, start_time, end_time, qps, p50_ms, p95_ms, p99_ms, error_rate_pct, result_json, raw_log) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                type, label, objectMapper.writeValueAsString(params), startTime, endTime,
                qps, p50, p95, p99, err, resJson, rawLog);
        } catch (Exception e) {
            throw new IllegalStateException("压测完成但历史写入失败，请检查 TiDB", e);
        }
    }

    private Map<String, Object> resWithoutRawLog(Map<String, Object> res) {
        Map<String, Object> copy = new LinkedHashMap<>(res);
        copy.remove("rawLog");
        return copy;
    }

    public List<Map<String, Object>> getHistory() {
        ensureTables();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, bench_type, label, params_json, start_time, end_time, result_json FROM storage_bench_record " +
                "ORDER BY end_time DESC, id DESC LIMIT 100");
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                try {
                    String rj = (String) r.get("result_json");
                    Map<String, Object> parsed = objectMapper.readValue(rj, new TypeReference<Map<String, Object>>() {});
                    m.putAll(parsed);
                } catch (Exception ex) {
                    m.put("type", r.get("bench_type"));
                    m.put("label", r.get("label"));
                }
                m.put("recordId", String.valueOf(r.get("id")));
                m.put("type", r.get("bench_type"));
                m.put("label", r.get("label"));
                m.put("startTime", r.get("start_time"));
                m.put("endTime", r.get("end_time"));
                m.put("timestamp", r.get("end_time"));
                m.put("paramsJson", r.get("params_json"));
                out.add(m);
            }
            return out;
        } catch (Exception e) {
            return new ArrayList<>(history);
        }
    }

    public Map<String, Object> getHistoryDetail(long recordId) {
        ensureTables();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT id, bench_type, label, params_json, start_time, end_time, result_json, raw_log " +
            "FROM storage_bench_record WHERE id = ?", recordId);
        if (rows.isEmpty()) throw new IllegalArgumentException("压测历史记录不存在：id=" + recordId);
        Map<String, Object> r = rows.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recordId", String.valueOf(r.get("id")));
        out.put("type", r.get("bench_type"));
        out.put("label", r.get("label"));
        out.put("paramsJson", r.get("params_json"));
        out.put("startTime", r.get("start_time"));
        out.put("endTime", r.get("end_time"));
        out.put("rawLog", r.get("raw_log"));
        try {
            out.put("result", objectMapper.readValue((String) r.get("result_json"), new TypeReference<Map<String, Object>>() {}));
        } catch (Exception e) {
            out.put("result", r.get("result_json"));
        }
        return out;
    }

    public ResponseEntity<byte[]> exportHistoryCsv() {
        List<Map<String, Object>> list = getHistory();
        StringBuilder sb = new StringBuilder("﻿");
        sb.append("记录ID,结束时间,测试类型,测试项,并发,请求总数,成功请求数,失败请求数,QPS或吞吐,平均延迟ms,P50ms,P95ms,P99ms,错误率%\n");
        for (Map<String, Object> m : list) {
            Map<String, Object> s = extractMainStats(m);
            sb.append(m.get("recordId") == null ? "" : m.get("recordId")).append(",")
              .append(csvEsc(String.valueOf(m.get("endTime")))).append(",")
              .append(csvEsc(String.valueOf(m.get("type")))).append(",")
              .append(csvEsc(String.valueOf(m.get("label")))).append(",")
              .append(s.get("concurrency") == null ? "" : s.get("concurrency")).append(",")
              .append(s.get("totalRequests") == null ? (s.get("totalOps") == null ? "" : s.get("totalOps")) : s.get("totalRequests")).append(",")
              .append(s.get("totalOps") == null ? "" : s.get("totalOps")).append(",")
              .append(s.get("failCount") == null ? "" : s.get("failCount")).append(",")
              .append(s.get("qps") == null ? "" : s.get("qps")).append(",")
              .append(s.get("avgMs") == null ? "" : s.get("avgMs")).append(",")
              .append(s.get("p50Ms") == null ? "" : s.get("p50Ms")).append(",")
              .append(s.get("p95Ms") == null ? "" : s.get("p95Ms")).append(",")
              .append(s.get("p99Ms") == null ? "" : s.get("p99Ms")).append(",")
              .append(s.get("errorRatePct") == null ? "" : s.get("errorRatePct")).append("\n");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
        headers.setContentDispositionFormData("attachment", "storage-bench-history.csv");
        return new ResponseEntity<>(sb.toString().getBytes(StandardCharsets.UTF_8), headers, org.springframework.http.HttpStatus.OK);
    }

    public ResponseEntity<byte[]> exportHistoryJson() {
        List<Map<String, Object>> list = getHistory();
        for (Map<String, Object> m : list) {
            // 导出 JSON 时附带完整原始日志
            Object rid = m.get("recordId");
            if (rid != null) {
                try {
                    Map<String, Object> detail = getHistoryDetail(Long.parseLong(rid.toString()));
                    m.put("rawLog", detail.get("rawLog"));
                } catch (Exception ignored) {}
            }
        }
        try {
            byte[] bytes = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(list);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setContentDispositionFormData("attachment", "storage-bench-history.json");
            return new ResponseEntity<>(bytes, headers, org.springframework.http.HttpStatus.OK);
        } catch (Exception e) {
            throw new IllegalStateException("导出 JSON 失败：" + e.getMessage());
        }
    }

    private Map<String, Object> extractMainStats(Map<String, Object> m) {
        Object s = m.get("stats");
        if (s instanceof Map) return (Map<String, Object>) s;
        Object ws = m.get("writeStats");
        if (ws instanceof Map) return (Map<String, Object>) ws;
        return m;
    }

    private String csvEsc(String v) {
        if (v == null || "null".equals(v)) return "";
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    private double numVal(Object o) {
        return o instanceof Number ? ((Number) o).doubleValue() : 0.0;
    }

    private String joinLogs(List<String> logs) {
        StringBuilder sb = new StringBuilder();
        synchronized (logs) {
            for (String s : logs) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    private void addHistoryMemory(Map<String, Object> item) {
        history.addFirst(item);
        while (history.size() > 50) history.removeLast();
    }

    // ==================== 统计工具 ====================

    Map<String, Object> buildStats(List<Double> latMs, long totalOps, long failCount,
                                   double elapsedSec, int concurrency, String throughputUnit) {
        Collections.sort(latMs);
        int n = latMs.size();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("concurrency", concurrency);
        s.put("elapsedSec", round2(elapsedSec));
        s.put("totalRequests", totalOps + failCount);
        s.put("totalOps", totalOps);
        s.put("successCount", totalOps);
        s.put("failCount", failCount);
        s.put("errorRatePct", totalOps + failCount > 0 ? round2(failCount * 100.0 / (totalOps + failCount)) : 0.0);
        s.put("successRatePct", totalOps + failCount > 0 ? round2(totalOps * 100.0 / (totalOps + failCount)) : 100.0);
        s.put("throughput", throughputUnit);
        s.put("qps", elapsedSec > 0 ? round2(totalOps / elapsedSec) : 0.0);
        s.put("avgMs", n > 0 ? round2(latMs.stream().mapToDouble(Double::doubleValue).average().orElse(0)) : 0.0);
        s.put("p50Ms", round2(percentile(latMs, 0.50)));
        s.put("p90Ms", round2(percentile(latMs, 0.90)));
        s.put("p95Ms", round2(percentile(latMs, 0.95)));
        s.put("p99Ms", round2(percentile(latMs, 0.99)));
        s.put("maxMs", n > 0 ? round2(latMs.get(n - 1)) : 0.0);
        return s;
    }

    private double percentile(List<Double> sorted, double p) {
        if (sorted == null || sorted.isEmpty()) return 0;
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sorted.size()) idx = sorted.size() - 1;
        return sorted.get(idx);
    }

    private List<Double> collectFutures(List<Future<List<Double>>> futures) {
        List<Double> all = new ArrayList<>();
        for (Future<List<Double>> f : futures) {
            try { all.addAll(f.get(60, TimeUnit.SECONDS)); }
            catch (Exception ignored) {}
        }
        return all;
    }

    private Map<String, Object> wrapResult(String type, String label, Map<String, Object> stats, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("label", label);
        m.put("stats", stats);
        m.put("note", note);
        m.put("timestamp", nowStr());
        return m;
    }

    private static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }
    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static String nowStr() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
    }

    private static String nowMs() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date());
    }
}
