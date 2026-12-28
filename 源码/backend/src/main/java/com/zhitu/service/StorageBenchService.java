package com.zhitu.service;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Projections;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.*;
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
    private volatile boolean tablesReady = false;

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
        tablesReady = true;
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

        ExecutorService pool = Executors.newFixedThreadPool(conc);
        List<Future<List<Double>>> futures = new ArrayList<>();
        long t0 = System.nanoTime();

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
        double elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0;
        int okBatches = successBatches.intValue();

        Map<String, Object> stats = buildStats(allLat, okBatches * batchSize, failBatches.intValue(), elapsedSec, conc, "ROWS_PER_SEC");
        Map<String, Object> res = wrapResult("BATCH_WRITE", table + " 批量写入（batch=" + batchSize + "）", stats,
            "目标行数 " + rows + "，实际成功写入约 " + stats.get("totalOps") + " 行");
        addHistory(res);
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
            // 仅在明确请求时清表；默认由调用方决定
            cleanWriteTable(table);
        }

        ExecutorService pool = Executors.newFixedThreadPool(conc);
        CountDownLatch ready = new CountDownLatch(conc);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<List<Double>>> futures = new ArrayList<>();
        final LongAdder okCount = new LongAdder();
        final LongAdder failCount = new LongAdder();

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
        List<Double> allLat = collectFutures(futures);
        pool.shutdown();
        double elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0;

        Map<String, Object> stats = buildStats(allLat, okCount.intValue(), failCount.intValue(), elapsedSec, conc, "OPS_PER_SEC");
        String label = workloadLabel(wl) + " · 并发 " + conc;
        Map<String, Object> res = wrapResult(wl, label, stats, "持续压测窗口 " + dur + " 秒");
        addHistory(res);
        return res;
    }

    private String workloadLabel(String wl) {
        switch (wl) {
            case "HOT_READ": return "热点读（80%热点课程）";
            case "POINT_WRITE": return "均匀写（分散用户）";
            case "HOTSPOT_WRITE": return "热点写（80%同一用户）";
            case "POINT_READ":
            default: return "单查询主键点读";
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
        int kb = clamp(docSizeKb, 20, 256);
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
        addHistory(out);

        // 默认自动清理本轮压测大文档，避免反复测试撑大磁盘
        col.deleteMany(new Document("benchBatch", batchTag));
        out.put("cleanedUp", true);
        return out;
    }

    private String randomWordsText(int targetBytes) {
        StringBuilder sb = new StringBuilder(targetBytes + 64);
        Random r = ThreadLocalRandom.current();
        int approxBytes = 0;
        while (approxBytes < targetBytes) {
            String w = WORDS[r.nextInt(WORDS.length)];
            sb.append(w).append(' ');
            approxBytes += w.getBytes().length + 1;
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
        for (String name : Arrays.asList("chat_message", "learning_event_context", "ai_plan", "resume", "bench_doc_test")) {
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

        out.put("note", "TiDB information_schema 统计为单副本逻辑数据/索引大小（集群默认 3 副本）；MongoDB storageMB 为 WiredTiger 压缩后磁盘占用。");
        return out;
    }

    // ==================== 清理与历史 ====================

    public Map<String, Object> cleanup() {
        ensureTables();
        cleanWriteTable("bench_write_test");
        cleanWriteTable("bench_write_opt");
        mongoTemplate.getCollection("bench_doc_test").deleteMany(new Document());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", "专用压测表 bench_write_test / bench_write_opt 与集合 bench_doc_test 已清空（业务表未做任何改动）");
        return m;
    }

    private void cleanWriteTable(String table) {
        try { jdbcTemplate.execute("TRUNCATE TABLE " + table); } catch (Exception ignored) {}
    }

    public List<Map<String, Object>> getHistory() {
        return new ArrayList<>(history);
    }

    private void addHistory(Map<String, Object> item) {
        history.addFirst(item);
        while (history.size() > 50) history.removeLast();
    }

    // ==================== 统计工具 ====================

    private Map<String, Object> buildStats(List<Double> latMs, long totalOps, long failCount,
                                           double elapsedSec, int concurrency, String throughputUnit) {
        Collections.sort(latMs);
        int n = latMs.size();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("concurrency", concurrency);
        s.put("elapsedSec", round2(elapsedSec));
        s.put("totalOps", totalOps);
        s.put("failCount", failCount);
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
}
