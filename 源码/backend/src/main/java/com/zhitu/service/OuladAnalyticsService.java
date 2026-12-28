package com.zhitu.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 课设「OULAD 大数据分析中心」服务：
 * 基于真实公开数据集 learning_behavior_log（10,655,280 行点击明细）与三张官方维表
 * （oulad_vle_resource / oulad_student_info / oulad_course）做实时 OLAP 聚合分析。
 *
 * 性能设计：
 * 1. 5 组分析 SQL 提交到独立线程池并发打到 TiDB，取最慢一条的时间作为整体冷查询耗时；
 * 2. 学业结局关联不直接在 1065 万行上做三键 JOIN + COUNT(DISTINCT)（实测约 11.5s），
 *    而是先做单表 GROUP BY 取回约 2.92 万学生-课程汇总行，在 Java 内存哈希关联 3.26 万维表行（毫秒级）；
 * 3. 结果按「模块|期次」缓存 10 分钟（OULAD 为历史静态数据），支持 refresh=true 强制实时重算。
 */
@Service
public class OuladAnalyticsService {

    private static final long CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final long META_TTL_MS = 30 * 60 * 1000L;

    private static final String[] OUTCOME_ORDER = {"Distinction", "Pass", "Fail", "Withdrawn"};

    private static final Map<String, String> ACTIVITY_LABELS;
    static {
        Map<String, String> m = new HashMap<>();
        m.put("resource", "资料文档");
        m.put("subpage", "子页面");
        m.put("oucontent", "课件阅读");
        m.put("url", "外部链接");
        m.put("forumng", "课程论坛");
        m.put("quiz", "在线测验");
        m.put("page", "静态页面");
        m.put("oucollaborate", "协作空间");
        m.put("questionnaire", "问卷调查");
        m.put("ouwiki", "课程维基");
        m.put("dataplus", "数据工具");
        m.put("externalquiz", "外部测验");
        m.put("homepage", "课程主页");
        m.put("ouelluminate", "在线直播课");
        m.put("glossary", "术语表");
        m.put("dualpane", "双栏阅读");
        m.put("repeatactivity", "重复练习");
        m.put("htmlactivity", "HTML互动页");
        m.put("sharedsubpage", "共享子页");
        m.put("folder", "资料文件夹");
        m.put("unknown", "未分类资源");
        ACTIVITY_LABELS = Collections.unmodifiableMap(m);
    }

    private static final String[][] TIERS = {
        {"低活跃 (<500)", "0", "500"},
        {"中低活跃 (500-2k)", "500", "2000"},
        {"中等活跃 (2k-5k)", "2000", "5000"},
        {"较活跃 (5k-1w)", "5000", "10000"},
        {"高活跃 (1w-2w)", "10000", "20000"},
        {"超高活跃 (2w+)", "20000", String.valueOf(Long.MAX_VALUE)}
    };

    private final JdbcTemplate jdbcTemplate;
    private final ExecutorService olapExecutor;
    private final ConcurrentHashMap<String, CacheEntry> dashboardCache = new ConcurrentHashMap<>();

    private volatile MetaSnapshot metaSnapshot;

    private static class CacheEntry {
        final long cachedAtMs;
        final Map<String, Object> data;
        CacheEntry(Map<String, Object> data) {
            this.cachedAtMs = System.currentTimeMillis();
            this.data = data;
        }
    }

    private static class MetaSnapshot {
        final long loadedAtMs;
        final List<Map<String, Object>> infoRows;
        final Map<String, List<Map<String, Object>>> infoByStudentId;
        final Map<String, Integer> courseLengths;
        MetaSnapshot(List<Map<String, Object>> infoRows, Map<String, Integer> courseLengths) {
            this.loadedAtMs = System.currentTimeMillis();
            this.infoRows = infoRows;
            this.courseLengths = courseLengths;
            this.infoByStudentId = new HashMap<>();
            for (Map<String, Object> r : infoRows) {
                String sid = String.valueOf(((Number) r.get("id_student")).longValue());
                List<Map<String, Object>> list = infoByStudentId.get(sid);
                if (list == null) {
                    list = new ArrayList<>();
                    infoByStudentId.put(sid, list);
                }
                list.add(r);
            }
        }
    }

    public OuladAnalyticsService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        final AtomicInteger seq = new AtomicInteger(1);
        this.olapExecutor = Executors.newFixedThreadPool(6, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "oulad-olap-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });
    }

    @PreDestroy
    public void shutdown() {
        olapExecutor.shutdownNow();
    }

    // ======================= 主分析大盘 =======================

    public Map<String, Object> dashboard(String codeModule, String codePresentation, boolean refresh) {
        String cm = normalize(codeModule);
        String cp = normalize(codePresentation);
        String key = cm + "|" + cp;
        long tStart = System.currentTimeMillis();
        if (!refresh) {
            CacheEntry hit = dashboardCache.get(key);
            if (hit != null && tStart - hit.cachedAtMs < CACHE_TTL_MS) {
                Map<String, Object> copy = new LinkedHashMap<>(hit.data);
                Map<String, Object> cost = new LinkedHashMap<>();
                cost.putAll((Map<String, Object>) hit.data.get("cost"));
                cost.put("cacheHit", true);
                cost.put("totalBackendMs", System.currentTimeMillis() - tStart);
                cost.put("cachedAtMs", hit.cachedAtMs);
                copy.put("cost", cost);
                return copy;
            }
        }

        MetaSnapshot meta = loadMeta(refresh);

        FilterParts logWhere = buildFilter(cm, cp, "");
        FilterParts joinWhere = buildFilter(cm, cp, "l.");

        // 并行执行 5 组 TiDB 分析 SQL
        long pStart = System.currentTimeMillis();
        CompletableFuture<long[]> summaryF = supplyQuery(() -> {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT COUNT(*) AS rowCount, COALESCE(SUM(sum_click), 0) AS totalClicks FROM learning_behavior_log" + logWhere.where,
                logWhere.params.toArray());
            Map<String, Object> r = rows.get(0);
            return new long[]{((Number) r.get("rowCount")).longValue(), ((Number) r.get("totalClicks")).longValue()};
        });

        // 模块全景始终统计全量 22 个「模块×期次」，便于横向对比（不随筛选条件缩成单个模块）
        CompletableFuture<List<Map<String, Object>>> modulesF = supplyQuery(() ->
            jdbcTemplate.queryForList(
                "SELECT code_module AS codeModule, code_presentation AS codePresentation, " +
                "COUNT(*) AS recordCount, COALESCE(SUM(sum_click),0) AS totalClicks, " +
                "COUNT(DISTINCT student_id) AS studentCount FROM learning_behavior_log " +
                "GROUP BY code_module, code_presentation ORDER BY code_module, code_presentation"));

        CompletableFuture<List<Map<String, Object>>> dailyF = supplyQuery(() ->
            jdbcTemplate.queryForList(
                "SELECT event_date AS date, COALESCE(SUM(sum_click),0) AS clicks, COUNT(*) AS records " +
                "FROM learning_behavior_log" + logWhere.where + " GROUP BY event_date ORDER BY event_date",
                logWhere.params.toArray()));

        CompletableFuture<List<Map<String, Object>>> activityF = supplyQuery(() ->
            jdbcTemplate.queryForList(
                "SELECT COALESCE(r.activity_type, 'unknown') AS activityType, COALESCE(SUM(l.sum_click),0) AS totalClicks, " +
                "COUNT(*) AS recordCount, COUNT(DISTINCT l.site_id) AS distinctSites " +
                "FROM learning_behavior_log l LEFT JOIN oulad_vle_resource r ON l.site_id = r.id_site" +
                joinWhere.where + " GROUP BY r.activity_type ORDER BY totalClicks DESC",
                joinWhere.params.toArray()));

        CompletableFuture<List<Map<String, Object>>> studentAggF = supplyQuery(() ->
            jdbcTemplate.queryForList(
                "SELECT code_module AS codeModule, code_presentation AS codePresentation, student_id AS studentId, " +
                "COALESCE(SUM(sum_click),0) AS clicks, COUNT(DISTINCT event_date) AS activeDays " +
                "FROM learning_behavior_log" + logWhere.where +
                " GROUP BY code_module, code_presentation, student_id",
                logWhere.params.toArray()));

        try {
            CompletableFuture.allOf(summaryF, modulesF, dailyF, activityF, studentAggF).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("OULAD 并行查询被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IllegalStateException("OULAD 分析查询失败: " + cause, cause);
        }
        long parallelWallMs = System.currentTimeMillis() - pStart;

        long[] summary = summaryF.join();
        long rowCount = summary[0];
        long totalClicks = summary[1];

        // 后处理：补齐课程长度、人均指标
        List<Map<String, Object>> modules = new ArrayList<>();
        List<Map<String, Object>> rawModules = modulesF.join();
        Map<String, Map<String, Object>> moduleTotals = new LinkedHashMap<>();
        for (Map<String, Object> r : rawModules) {
            Map<String, Object> row = new LinkedHashMap<>();
            String m = String.valueOf(r.get("codeModule"));
            String p = String.valueOf(r.get("codePresentation"));
            long clicks = ((Number) r.get("totalClicks")).longValue();
            long stu = ((Number) r.get("studentCount")).longValue();
            row.put("codeModule", m);
            row.put("codePresentation", p);
            row.put("recordCount", ((Number) r.get("recordCount")).longValue());
            row.put("totalClicks", clicks);
            row.put("studentCount", stu);
            row.put("lengthDays", meta.courseLengths.get(m + "|" + p));
            row.put("avgClicksPerStudent", stu == 0 ? 0 : round2(clicks / (double) stu));
            modules.add(row);

            Map<String, Object> agg = moduleTotals.get(m);
            if (agg == null) {
                agg = new LinkedHashMap<>();
                agg.put("codeModule", m);
                agg.put("totalClicks", 0L);
                agg.put("recordCount", 0L);
                agg.put("presentations", 0L);
                moduleTotals.put(m, agg);
            }
            agg.put("totalClicks", ((Long) agg.get("totalClicks")) + clicks);
            agg.put("recordCount", ((Long) agg.get("recordCount")) + ((Number) r.get("recordCount")).longValue());
            agg.put("presentations", ((Long) agg.get("presentations")) + 1L);
        }
        List<Map<String, Object>> moduleSummary = new ArrayList<>(moduleTotals.values());
        for (Map<String, Object> ms : moduleSummary) {
            long c = (Long) ms.get("totalClicks");
            ms.put("clickPct", totalClicksOfModules(modules) == 0 ? 0 : round2(c * 100.0 / totalClicksOfModules(modules)));
        }

        // 资源类型中文标签与占比
        List<Map<String, Object>> activityTypes = new ArrayList<>();
        long distinctSites = 0;
        for (Map<String, Object> r : activityF.join()) {
            Map<String, Object> row = new LinkedHashMap<>();
            String type = String.valueOf(r.get("activityType"));
            long clicks = ((Number) r.get("totalClicks")).longValue();
            row.put("activityType", type);
            row.put("label", activityLabel(type));
            row.put("fullLabel", activityLabel(type) + "(" + type + ")");
            row.put("totalClicks", clicks);
            row.put("recordCount", ((Number) r.get("recordCount")).longValue());
            row.put("distinctSites", ((Number) r.get("distinctSites")).longValue());
            row.put("clickPct", totalClicks == 0 ? 0 : round2(clicks * 100.0 / totalClicks));
            activityTypes.add(row);
            distinctSites += ((Number) r.get("distinctSites")).longValue();
        }

        // 学习节律峰值与开课前预习占比
        List<Map<String, Object>> dailyTrend = dailyF.join();
        long preCourseClicks = 0;
        List<Map<String, Object>> sortedByClicks = new ArrayList<>(dailyTrend);
        for (Map<String, Object> d : dailyTrend) {
            if (((Number) d.get("date")).longValue() < 0) {
                preCourseClicks += ((Number) d.get("clicks")).longValue();
            }
        }
        Collections.sort(sortedByClicks, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                return Long.compare(((Number) b.get("clicks")).longValue(), ((Number) a.get("clicks")).longValue());
            }
        });
        List<Map<String, Object>> peaks = new ArrayList<>();
        for (int i = 0; i < Math.min(5, sortedByClicks.size()); i++) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("date", sortedByClicks.get(i).get("date"));
            p.put("clicks", sortedByClicks.get(i).get("clicks"));
            peaks.add(p);
        }
        Map<String, Object> rhythm = new LinkedHashMap<>();
        rhythm.put("preCourseClicks", preCourseClicks);
        rhythm.put("preCourseClicksPct", totalClicks == 0 ? 0 : round2(preCourseClicks * 100.0 / totalClicks));
        rhythm.put("topPeaks", peaks);

        // 学生-课程汇总 → 去重学生、学生二八分层、学业结局关联
        List<Map<String, Object>> studentAgg = studentAggF.join();
        Map<String, long[]> aggByPair = new HashMap<>();
        Map<Long, Long> studentClicks = new HashMap<>();
        Set<Long> distinctStudentIds = new HashSet<>();
        for (Map<String, Object> r : studentAgg) {
            long sid = ((Number) r.get("studentId")).longValue();
            long clicks = ((Number) r.get("clicks")).longValue();
            long activeDays = ((Number) r.get("activeDays")).longValue();
            String pk = pairKey(String.valueOf(r.get("codeModule")), String.valueOf(r.get("codePresentation")), sid);
            aggByPair.put(pk, new long[]{clicks, activeDays});
            distinctStudentIds.add(sid);
            Long prev = studentClicks.get(sid);
            studentClicks.put(sid, (prev == null ? 0L : prev) + clicks);
        }

        List<Map<String, Object>> filteredInfo = filterInfoRows(meta.infoRows, cm, cp);
        long enrolledPairs = filteredInfo.size();
        long zeroClickPairs = Math.max(0, enrolledPairs - aggByPair.size());

        List<Map<String, Object>> studentTiers = buildStudentTiers(studentClicks, totalClicks);
        Map<String, Object> pareto = buildPareto(studentClicks);
        List<Map<String, Object>> outcomes = buildOutcomes(filteredInfo, aggByPair);

        long distinctStudents = distinctStudentIds.size();
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("rowCount", rowCount);
        kpi.put("totalClicks", totalClicks);
        kpi.put("distinctStudents", distinctStudents);
        kpi.put("distinctSites", distinctSites);
        kpi.put("avgClicksPerStudent", distinctStudents == 0 ? 0 : round2(totalClicks / (double) distinctStudents));
        kpi.put("enrolledPairs", enrolledPairs);
        kpi.put("zeroClickPairs", zeroClickPairs);
        kpi.put("zeroClickPairPct", enrolledPairs == 0 ? 0 : round2(zeroClickPairs * 100.0 / enrolledPairs));

        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("codeModule", cm);
        filter.put("codePresentation", cp);

        Map<String, Object> metaInfo = new LinkedHashMap<>();
        metaInfo.put("sourceTable", "learning_behavior_log");
        metaInfo.put("vleTable", "oulad_vle_resource");
        metaInfo.put("studentInfoTable", "oulad_student_info");
        metaInfo.put("courseTable", "oulad_course");
        metaInfo.put("dataset", "OULAD (Open University Learning Analytics Dataset)");

        Map<String, Object> cost = new LinkedHashMap<>();
        cost.put("cacheHit", false);
        cost.put("parallelWallMs", parallelWallMs);
        cost.put("totalBackendMs", System.currentTimeMillis() - tStart);
        cost.put("cacheTtlSeconds", CACHE_TTL_MS / 1000);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("filter", filter);
        result.put("meta", metaInfo);
        result.put("kpi", kpi);
        result.put("modules", modules);
        result.put("moduleSummary", moduleSummary);
        result.put("dailyTrend", dailyTrend);
        result.put("rhythm", rhythm);
        result.put("activityTypes", activityTypes);
        result.put("studentTiers", studentTiers);
        result.put("pareto", pareto);
        result.put("outcomes", outcomes);
        result.put("insights", buildInsights(filter, kpi, activityTypes, rhythm, pareto, outcomes, totalClicks));
        result.put("cost", cost);
        result.put("suggestedStudents", suggestedStudents());

        dashboardCache.put(key, new CacheEntry(result));
        return result;
    }

    // ======================= 学生个体下钻 =======================

    public Map<String, Object> studentDetail(Long studentId) {
        long t0 = System.currentTimeMillis();
        if (studentId == null || studentId <= 0) {
            throw new IllegalArgumentException("studentId 必须为正整数");
        }
        MetaSnapshot meta = loadMeta(false);

        Map<String, Object> summary = jdbcTemplate.queryForMap(
            "SELECT COUNT(*) AS recordCount, COALESCE(SUM(sum_click),0) AS totalClicks, " +
            "COUNT(DISTINCT event_date) AS activeDays, COUNT(DISTINCT site_id) AS siteCount " +
            "FROM learning_behavior_log WHERE student_id = ?", studentId);

        List<Map<String, Object>> byCourse = jdbcTemplate.queryForList(
            "SELECT code_module AS codeModule, code_presentation AS codePresentation, " +
            "SUM(sum_click) AS totalClicks, COUNT(*) AS recordCount FROM learning_behavior_log " +
            "WHERE student_id = ? GROUP BY code_module, code_presentation ORDER BY totalClicks DESC", studentId);

        List<Map<String, Object>> daily = jdbcTemplate.queryForList(
            "SELECT event_date AS date, SUM(sum_click) AS clicks FROM learning_behavior_log " +
            "WHERE student_id = ? GROUP BY event_date ORDER BY event_date", studentId);

        List<Map<String, Object>> topSites = jdbcTemplate.queryForList(
            "SELECT l.site_id AS siteId, COALESCE(r.activity_type, 'unknown') AS activityType, " +
            "SUM(l.sum_click) AS clicks, COUNT(*) AS recordCount FROM learning_behavior_log l " +
            "LEFT JOIN oulad_vle_resource r ON r.id_site = l.site_id " +
            "WHERE l.student_id = ? GROUP BY l.site_id, r.activity_type ORDER BY clicks DESC LIMIT 10", studentId);
        for (Map<String, Object> s : topSites) {
            String type = String.valueOf(s.get("activityType"));
            s.put("activityLabel", activityLabel(type));
        }

        List<Map<String, Object>> infoList = new ArrayList<>();
        List<Map<String, Object>> rawInfo = meta.infoByStudentId.get(String.valueOf(studentId));
        if (rawInfo != null) {
            for (Map<String, Object> r : rawInfo) {
                Map<String, Object> row = new LinkedHashMap<>();
                String res = String.valueOf(r.get("final_result"));
                row.put("codeModule", r.get("code_module"));
                row.put("codePresentation", r.get("code_presentation"));
                row.put("gender", r.get("gender"));
                row.put("ageBand", r.get("age_band"));
                row.put("highestEducation", r.get("highest_education"));
                row.put("finalResult", res);
                row.put("finalResultLabel", outcomeLabel(res));
                row.put("studiedCredits", r.get("studied_credits"));
                infoList.add(row);
            }
        }

        long totalClicks = ((Number) summary.get("totalClicks")).longValue();
        long activeDays = ((Number) summary.get("activeDays")).longValue();
        Map<String, Object> summaryOut = new LinkedHashMap<>();
        summaryOut.put("totalClicks", totalClicks);
        summaryOut.put("recordCount", ((Number) summary.get("recordCount")).longValue());
        summaryOut.put("activeDays", activeDays);
        summaryOut.put("siteCount", ((Number) summary.get("siteCount")).longValue());
        summaryOut.put("courseCount", byCourse.size());
        summaryOut.put("avgDailyClicks", activeDays == 0 ? 0 : round2(totalClicks / (double) activeDays));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("studentId", studentId);
        out.put("info", infoList);
        out.put("summary", summaryOut);
        out.put("byCourse", byCourse);
        out.put("daily", daily);
        out.put("topSites", topSites);
        out.put("costMs", System.currentTimeMillis() - t0);
        out.put("suggestedStudents", suggestedStudents());
        return out;
    }

    public List<Map<String, Object>> suggestedStudents() {
        List<Map<String, Object>> list = new ArrayList<>();
        long[][] seeds = {{80868L}, {630905L}, {188278L}, {159954L}};
        String[] tags = {"超高活跃热点生", "超高活跃热点生", "中等活跃典型生", "退课低活跃典型生"};
        for (int i = 0; i < seeds.length; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("studentId", seeds[i][0]);
            m.put("tag", tags[i]);
            list.add(m);
        }
        return list;
    }

    // ======================= 纯内存计算（可单测） =======================

    static String activityLabel(String type) {
        String label = ACTIVITY_LABELS.get(type);
        return label != null ? label : type;
    }

    static String outcomeLabel(String result) {
        if (result == null) return "未知";
        switch (result) {
            case "Distinction": return "优异(Distinction)";
            case "Pass": return "通过(Pass)";
            case "Fail": return "未通过(Fail)";
            case "Withdrawn": return "退课(Withdrawn)";
            default: return result;
        }
    }

    static String pairKey(String module, String presentation, long studentId) {
        return module + "|" + presentation + "|" + studentId;
    }

    static List<Map<String, Object>> buildStudentTiers(Map<Long, Long> studentClicks, long totalClicks) {
        long[] counts = new long[TIERS.length];
        long[] clickSums = new long[TIERS.length];
        for (Long clicksObj : studentClicks.values()) {
            long c = clicksObj == null ? 0L : clicksObj;
            for (int i = 0; i < TIERS.length; i++) {
                long lo = Long.parseLong(TIERS[i][1]);
                long hi = Long.parseLong(TIERS[i][2]);
                if (c >= lo && c < hi) {
                    counts[i]++;
                    clickSums[i] += c;
                    break;
                }
            }
        }
        long tierTotalStudents = 0;
        for (long n : counts) tierTotalStudents += n;
        long tierTotalClicks = 0;
        for (long s : clickSums) tierTotalClicks += s;

        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < TIERS.length; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tier", TIERS[i][0]);
            row.put("min", Long.parseLong(TIERS[i][1]));
            row.put("studentCount", counts[i]);
            row.put("studentPct", tierTotalStudents == 0 ? 0 : round2(counts[i] * 100.0 / tierTotalStudents));
            row.put("totalClicks", clickSums[i]);
            row.put("clickPct", tierTotalClicks == 0 ? 0 : round2(clickSums[i] * 100.0 / tierTotalClicks));
            out.add(row);
        }
        return out;
    }

    static Map<String, Object> buildPareto(Map<Long, Long> studentClicks) {
        List<Long> sorted = new ArrayList<>(studentClicks.values());
        Collections.sort(sorted, Collections.reverseOrder());
        long total = 0;
        for (long v : sorted) total += v;
        int[] pcts = {1, 5, 10, 20};
        List<Map<String, Object>> items = new ArrayList<>();
        for (int p : pcts) {
            int n = (int) Math.ceil(sorted.size() * p / 100.0);
            long sum = 0;
            for (int i = 0; i < n && i < sorted.size(); i++) sum += sorted.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("label", "Top " + p + "%");
            item.put("topPct", p);
            item.put("studentCount", n);
            item.put("clickSharePct", total == 0 ? 0 : round2(sum * 100.0 / total));
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        return out;
    }

    static List<Map<String, Object>> buildOutcomes(List<Map<String, Object>> infoRows, Map<String, long[]> aggByPair) {
        Map<String, long[]> acc = new LinkedHashMap<>();
        // acc 槽位: 0=enrolled, 1=active, 2=totalClicks, 3=totalActiveDays
        for (String name : OUTCOME_ORDER) acc.put(name, new long[4]);
        for (Map<String, Object> r : infoRows) {
            String res = String.valueOf(r.get("final_result"));
            long[] a = acc.get(res);
            if (a == null) {
                a = new long[4];
                acc.put(res, a);
            }
            long clicks = 0, days = 0;
            long[] pair = aggByPair.get(pairKey(String.valueOf(r.get("code_module")),
                    String.valueOf(r.get("code_presentation")),
                    ((Number) r.get("id_student")).longValue()));
            if (pair != null) {
                clicks = pair[0];
                days = pair[1];
            }
            a[0]++;
            if (pair != null) a[1]++;
            a[2] += clicks;
            a[3] += days;
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : acc.entrySet()) {
            long enrolled = e.getValue()[0];
            if (enrolled == 0) continue;
            long active = e.getValue()[1];
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("result", e.getKey());
            row.put("label", outcomeLabel(e.getKey()));
            row.put("enrolledCount", enrolled);
            row.put("activeCount", active);
            row.put("zeroClickCount", Math.max(0, enrolled - active));
            row.put("totalClicks", e.getValue()[2]);
            row.put("avgClicks", round2(e.getValue()[2] / (double) enrolled));
            row.put("avgActiveDays", round2(e.getValue()[3] / (double) enrolled));
            out.add(row);
        }
        return out;
    }

    private List<String> buildInsights(Map<String, Object> filter, Map<String, Object> kpi,
                                       List<Map<String, Object>> activityTypes, Map<String, Object> rhythm,
                                       Map<String, Object> pareto, List<Map<String, Object>> outcomes,
                                       long totalClicks) {
        List<String> out = new ArrayList<>();
        String scope = (filter.get("codeModule") == null ? "全部课程" : filter.get("codeModule"))
                + " / " + (filter.get("codePresentation") == null ? "全部期次" : filter.get("codePresentation"));
        out.add("当前范围「" + scope + "」共 " + fmtLong((Long) kpi.get("rowCount")) + " 条行为记录、累计 "
                + fmtLong((Long) kpi.get("totalClicks")) + " 次真实点击，覆盖去重学生 " + fmtLong((Long) kpi.get("distinctStudents"))
                + " 人、学习资源 " + fmtLong((Long) kpi.get("distinctSites")) + " 个。");

        if (activityTypes.size() >= 2) {
            Map<String, Object> a1 = activityTypes.get(0);
            Map<String, Object> a2 = activityTypes.get(1);
            double sumPct = ((Number) a1.get("clickPct")).doubleValue() + ((Number) a2.get("clickPct")).doubleValue();
            out.add("资源类型上，「" + a1.get("label") + "」(" + a1.get("activityType") + ") 与「" + a2.get("label") + "」("
                    + a2.get("activityType") + ") 合计贡献 " + String.format(Locale.ROOT, "%.2f", sumPct)
                    + "% 的点击量，是学习平台最核心的两类交互。");
        }

        List<Map<String, Object>> peaks = (List<Map<String, Object>>) rhythm.get("topPeaks");
        if (!peaks.isEmpty()) {
            out.add("学习节律上，点击最高峰出现在相对开课第 " + peaks.get(0).get("date") + " 天（单日 "
                    + fmtLong(((Number) peaks.get(0).get("clicks")).longValue()) + " 次）；开课前（event_date < 0）预习点击占 "
                    + rhythm.get("preCourseClicksPct") + "%，曲线上可观察到随作业与测验周期起伏的规律性峰值。");
        }

        List<Map<String, Object>> paretoItems = (List<Map<String, Object>>) pareto.get("items");
        for (Map<String, Object> p : paretoItems) {
            if ("Top 10%".equals(p.get("label"))) {
                out.add("学生活跃度呈明显长尾分布：前 10% 高活跃学生贡献了 " + p.get("clickSharePct")
                        + "% 的总点击量，印证了课设针对热点 Key 与热点用户做专项倾斜测试的必要性。");
            }
        }

        Map<String, Object> dist = null, wd = null;
        for (Map<String, Object> o : outcomes) {
            if ("Distinction".equals(o.get("result"))) dist = o;
            if ("Withdrawn".equals(o.get("result"))) wd = o;
        }
        if (dist != null && wd != null) {
            double avgDist = ((Number) dist.get("avgClicks")).doubleValue();
            double avgWd = ((Number) wd.get("avgClicks")).doubleValue();
            String ratio = avgWd == 0 ? "∞" : String.format(Locale.ROOT, "%.2f", avgDist / avgWd);
            out.add("学业结局与学习投入强相关：优异生（Distinction）平均每人点击 "
                    + String.format(Locale.ROOT, "%.0f", avgDist) + " 次、活跃 "
                    + String.format(Locale.ROOT, "%.1f", ((Number) dist.get("avgActiveDays")).doubleValue())
                    + " 天；而退课生（Withdrawn）平均仅点击 " + String.format(Locale.ROOT, "%.0f", avgWd)
                    + " 次（优异生约为其 " + ratio + " 倍），说明早期点击行为可用于学业风险预警。");
        }
        return out;
    }

    // ======================= 内部工具 =======================

    private MetaSnapshot loadMeta(boolean force) {
        MetaSnapshot cur = metaSnapshot;
        long now = System.currentTimeMillis();
        if (!force && cur != null && now - cur.loadedAtMs < META_TTL_MS) return cur;
        synchronized (this) {
            cur = metaSnapshot;
            if (!force && cur != null && now - cur.loadedAtMs < META_TTL_MS) return cur;
            List<Map<String, Object>> info = jdbcTemplate.queryForList(
                "SELECT code_module, code_presentation, id_student, gender, age_band, highest_education, final_result, studied_credits " +
                "FROM oulad_student_info");
            List<Map<String, Object>> courses = jdbcTemplate.queryForList(
                "SELECT code_module, code_presentation, module_presentation_length FROM oulad_course");
            Map<String, Integer> lengths = new HashMap<>();
            for (Map<String, Object> c : courses) {
                lengths.put(c.get("code_module") + "|" + c.get("code_presentation"),
                        ((Number) c.get("module_presentation_length")).intValue());
            }
            MetaSnapshot fresh = new MetaSnapshot(info, lengths);
            metaSnapshot = fresh;
            return fresh;
        }
    }

    private List<Map<String, Object>> filterInfoRows(List<Map<String, Object>> rows, String cm, String cp) {
        if (cm == null && cp == null) return rows;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (cm != null && !cm.equals(r.get("code_module"))) continue;
            if (cp != null && !cp.equals(r.get("code_presentation"))) continue;
            out.add(r);
        }
        return out;
    }

    private static class FilterParts {
        final String where;
        final List<Object> params;
        FilterParts(String where, List<Object> params) { this.where = where; this.params = params; }
    }

    private FilterParts buildFilter(String cm, String cp, String prefix) {
        List<String> conds = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (cm != null) { conds.add(prefix + "code_module = ?"); params.add(cm); }
        if (cp != null) { conds.add(prefix + "code_presentation = ?"); params.add(cp); }
        return new FilterParts(conds.isEmpty() ? "" : " WHERE " + String.join(" AND ", conds), params);
    }

    private String normalize(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() || "ALL".equalsIgnoreCase(t) ? null : t;
    }

    private long totalClicksOfModules(List<Map<String, Object>> modules) {
        long s = 0;
        for (Map<String, Object> m : modules) s += ((Number) m.get("totalClicks")).longValue();
        return s;
    }

    private String fmtLong(long n) {
        return new DecimalFormat("#,##0").format(n);
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private <T> CompletableFuture<T> supplyQuery(final QuerySupplier<T> supplier) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return supplier.get();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, olapExecutor);
    }

    private interface QuerySupplier<T> {
        T get() throws Exception;
    }
}
