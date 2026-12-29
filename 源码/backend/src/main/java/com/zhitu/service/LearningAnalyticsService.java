package com.zhitu.service;

import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * 学习行为分析跨库聚合服务。
 *
 * TiDB：learning_behavior_event 负责结构化聚合（事件总量、时长、DAU、7 类行为分布、
 *       热门课程 Top10、用户活跃度排行、热点用户倾斜分析、月度趋势、设备分布）。
 * MongoDB：learning_event_context 保存复杂学习上下文与大 Value 原始载荷，
 *          通过 eventId 回查 TiDB 事件行完成跨库核对。
 */
@Service
public class LearningAnalyticsService {

    private final JdbcTemplate jdbcTemplate;
    private final MongoTemplate mongoTemplate;
    private final ObjectProvider<RedisCacheService> redisCache;
    public static final long OVERVIEW_CACHE_TTL_SEC = 300L;

    public LearningAnalyticsService(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate) {
        this(jdbcTemplate, mongoTemplate, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LearningAnalyticsService(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate,
                                    ObjectProvider<RedisCacheService> redisCache) {
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
        this.redisCache = redisCache;
    }

    public Map<String, Object> overview(Long userId) {
        return overview(userId, null, null, null);
    }

    /** 绕过缓存直接查询 TiDB 的行为概览（用于「直查数据库 vs 缓存命中」真实耗时对比） */
    public Map<String, Object> overviewDirect(Long userId, String startDate, String endDate, String eventType) {
        Long courseId = null;
        return overviewFromDb(userId, startDate, endDate, eventType, courseId);
    }

    /** 读取当前行为行为类型、热门课程、活跃用户等概要（带缓存标记的轻量输出） */
    public Map<String, Object> thinOverview(Long userId) {
        return overview(userId, null, null, null);
    }

    /** 缓存 key：全平台或指定学生的行为概览（时间/行为类型筛选维度不同 key，互不串扰） */
    public static String overviewCacheKey(Long userId, String startDate, String endDate, String eventType) {
        StringBuilder sb = new StringBuilder("zhitu:stats:behavior_overview:v2:");
        sb.append(userId == null ? "global" : ("user:" + userId));
        if (startDate != null && !startDate.isEmpty()) sb.append(":from:").append(startDate);
        if (endDate != null && !endDate.isEmpty()) sb.append(":to:").append(endDate);
        if (eventType != null && !eventType.isEmpty()) sb.append(":type:").append(eventType);
        return sb.toString();
    }

    /**
     * 多维筛选聚合：支持全平台/指定学生、时间范围（yyyy-MM-dd 起止）、行为类型（支持 COURSE_FAVORITE 别名）。
     * 查询结果走 Redis String 缓存（TTL 300 秒）：命中直接返回并标注 source，未命中查询 TiDB 后回写缓存。
     */
    public Map<String, Object> overview(Long userId, String startDate, String endDate, String eventType) {
        return overview(userId,startDate,endDate,eventType,null);
    }

    public Map<String,Object> overview(Long userId,String startDate,String endDate,String eventType,Long courseId) {
        validate(userId,courseId,startDate,endDate,eventType);
        RedisCacheService cache = redisCache == null ? null : redisCache.getIfAvailable();
        if (cache != null && cache.redis() != null) {
            String key = overviewCacheKey(userId, startDate, endDate, eventType) + (courseId==null ? "" : ":course:"+courseId);
            Map<String, Object> wrapped = cache.getOrLoadJson(key, OVERVIEW_CACHE_TTL_SEC,
                    () -> overviewFromDb(userId, startDate, endDate, eventType, courseId));
            @SuppressWarnings("unchecked")
            Map<String, Object> val = (Map<String, Object>) wrapped.get("value");
            if (val != null) {
                val.put("cacheSource", wrapped.get("source"));
                val.put("cacheHit", wrapped.get("cacheHit"));
                val.put("cacheLookupMs", wrapped.get("cacheLookupMs"));
                if (wrapped.get("dbQueryMs") != null) val.put("dbQueryMs", wrapped.get("dbQueryMs"));
                val.put("cacheKey", key);
                val.put("cacheWritten", Boolean.TRUE.equals(wrapped.get("cacheWritten")));
            }
            return val;
        }
        return overviewFromDb(userId, startDate, endDate, eventType, courseId);
    }

    private static void validate(Long user, Long course, String start, String end, String type) {
        if ((user!=null && user<=0)||(course!=null && course<=0)) throw new IllegalArgumentException("学生和课程编号必须为正整数");
        try {
            if(start!=null) java.time.LocalDate.parse(start);
            if(end!=null) java.time.LocalDate.parse(end);
        } catch(java.time.DateTimeException e){ throw new IllegalArgumentException("日期应为 yyyy-MM-dd"); }
        if(start!=null && end!=null && start.compareTo(end)>0) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if(type!=null && !type.matches("[A-Za-z_]{2,32}")) throw new IllegalArgumentException("行为类型无效");
    }

    private Map<String, Object> overviewFromDb(Long userId, String startDate, String endDate, String eventType, Long courseId) {
        long t0 = System.currentTimeMillis();
        Where where = buildWhere(userId, startDate, endDate, eventType, "");
        Where ew = buildWhere(userId, startDate, endDate, eventType, "e");
        if(courseId!=null){ where=where.course(courseId, ""); ew=ew.course(courseId,"e."); }
        String from = "FROM learning_behavior_event";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", userId != null ? "USER" : "GLOBAL");
        out.put("userId", userId);
        Map<String, Object> filterEcho = new LinkedHashMap<>();
        filterEcho.put("userId", userId);
        filterEcho.put("courseId", courseId);
        filterEcho.put("startDate", startDate);
        filterEcho.put("endDate", endDate);
        filterEcho.put("eventType", eventType);
        out.put("filters", filterEcho);

        // 1. 总体指标（总次数、总时长、平均时长、计划完成率、JSON 完成状态标记）
        long sumStart = System.currentTimeMillis();
        Map<String, Object> summary = jdbcTemplate.queryForMap(
            "SELECT COUNT(*) AS total_events, COALESCE(SUM(duration),0) AS total_duration_sec, " +
            "COALESCE(ROUND(AVG(duration), 1),0) AS avg_duration_sec, " +
            "COALESCE(SUM(CASE WHEN event_type = 'PLAN_COMPLETE' THEN 1 ELSE 0 END),0) AS plan_complete_count, " +
            "COALESCE(SUM(CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(extra_data, '$.completed')) = 'true' THEN 1 ELSE 0 END),0) AS completed_flag_count " +
            from + where.sql(), where.args());
        long totalEvents = ((Number) summary.get("total_events")).longValue();
        summary.put("planCompleteRate", totalEvents == 0 ? 0 : round2(((Number) summary.get("plan_complete_count")).doubleValue() * 100.0 / totalEvents));
        summary.put("completedFlagRate", totalEvents == 0 ? 0 : round2(((Number) summary.get("completed_flag_count")).doubleValue() * 100.0 / totalEvents));
        List<Object> params = new ArrayList<>();
        StringBuilder planSql = new StringBuilder("SELECT COUNT(*) AS tasks, COALESCE(SUM(is_completed),0) AS done FROM study_plan WHERE 1=1");
        if(userId!=null){ planSql.append(" AND user_id=?"); params.add(userId); }
        if(courseId!=null){ planSql.append(" AND course_id=?"); params.add(courseId); }
        if(startDate!=null){ planSql.append(" AND plan_date>=?"); params.add(startDate); }
        if(endDate!=null){ planSql.append(" AND plan_date<=?"); params.add(endDate); }
        Map<String,Object> tasks=jdbcTemplate.queryForMap(planSql.toString(),params.toArray());
        long total=((Number)tasks.get("tasks")).longValue(), done=((Number)tasks.get("done")).longValue();
        summary.put("taskTotal",total); summary.put("taskDone",done);
        summary.put("taskCompletionPct",total==0 ? null : round2(100.0*done/total));
        out.put("summary", summary);
        long sumCost = System.currentTimeMillis() - sumStart;

        // 2. 日活跃用户数（DAU）序列：日均 DAU、峰值 DAU 与每日明细
        long dauStart = System.currentTimeMillis();
        List<Map<String, Object>> dauRows = jdbcTemplate.queryForList(
            "SELECT DATE_FORMAT(event_time, '%Y-%m-%d') AS day, COUNT(DISTINCT user_id) AS dau " +
            from + where.sql() + " GROUP BY day ORDER BY day DESC LIMIT 400", where.args());
        Collections.reverse(dauRows);
        long dauCost = System.currentTimeMillis() - dauStart;
        out.put("dailyActive", dauRows);
        out.put("dauSummary", summarizeDau(dauRows));

        // 3. 7 种事件类型分布（库中 FAVORITE 统一展示为课程收藏 COURSE_FAVORITE，不改动百万行存量数据）
        long typeStart = System.currentTimeMillis();
        List<Map<String, Object>> types = jdbcTemplate.queryForList(
            "SELECT CASE WHEN event_type = 'FAVORITE' THEN 'COURSE_FAVORITE' ELSE event_type END AS event_type, " +
            "COUNT(*) AS cnt, COALESCE(ROUND(AVG(duration), 1),0) AS avg_duration_sec, COALESCE(SUM(duration),0) AS total_duration_sec " +
            from + where.sql() + " GROUP BY event_type ORDER BY cnt DESC", where.args());
        for (Map<String, Object> row : types) {
            long c = ((Number) row.get("cnt")).longValue();
            row.put("pct", totalEvents == 0 ? 0 : round2(c * 100.0 / totalEvents));
        }
        long typeCost = System.currentTimeMillis() - typeStart;
        out.put("eventTypes", types);

        // 4. 热门课程 Top10（左连 course 取课程名）
        String hotCourseFilter = ew.sql() + (ew.sql().isEmpty() ? " WHERE " : " AND ") + "e.course_id IS NOT NULL";
        List<Map<String, Object>> hotCourses = jdbcTemplate.queryForList(
            "SELECT e.course_id, COALESCE(c.name, CONCAT('课程 #', e.course_id)) AS course_name, COUNT(*) AS cnt, " +
            "COALESCE(SUM(e.duration),0) AS total_duration_sec " +
            "FROM learning_behavior_event e LEFT JOIN course c ON c.id = e.course_id" + hotCourseFilter +
            " GROUP BY e.course_id, c.name ORDER BY cnt DESC LIMIT 10", ew.args());
        out.put("topCourses", hotCourses);

        // 5. 月度活跃度趋势
        List<Map<String,Object>> trend = jdbcTemplate.queryForList(
            "SELECT DATE_FORMAT(event_time,'%Y-%m') AS month, COUNT(*) AS cnt, SUM(duration) AS raw_sec FROM learning_behavior_event" + where.sql() + " GROUP BY month ORDER BY month",where.args());
        Map<String,Long> byMonth = new HashMap<>();
        for(Map<String,Object> r:jdbcTemplate.queryForList("SELECT DATE_FORMAT(event_time,'%Y-%m') AS month, SUM(seconds_used) AS sec FROM ("+StudyTime.contributions(where.sql())+") effective GROUP BY month",where.args()))
            byMonth.put(String.valueOf(r.get("month")),((Number)r.get("sec")).longValue());
        for(Map<String,Object> r:trend) r.put("total_duration_sec",byMonth.getOrDefault(String.valueOf(r.get("month")),0L));
        summary.put("effective_duration_sec",byMonth.values().stream().mapToLong(Long::longValue).sum());
        out.put("monthlyTrend", trend);

        // 6. 终端设备分布
        List<Map<String, Object>> devices = jdbcTemplate.queryForList(
            "SELECT COALESCE(device_type, 'UNKNOWN') AS device_type, COUNT(*) AS cnt FROM learning_behavior_event" +
            where.sql() + " GROUP BY device_type ORDER BY cnt DESC", where.args());
        out.put("devices", devices);

        // 7. 用户活跃度排行 Top20 + 去重学生数
        long rankStart = System.currentTimeMillis();
        List<Map<String, Object>> userRank = jdbcTemplate.queryForList(
            "SELECT user_id, COUNT(*) AS event_cnt, COALESCE(SUM(duration),0) AS total_duration_sec, " +
            "COUNT(DISTINCT DATE(event_time)) AS active_days, COALESCE(ROUND(AVG(duration),1),0) AS avg_duration_sec " +
            from + where.sql() + " GROUP BY user_id ORDER BY event_cnt DESC LIMIT 20", where.args());
        long rankCost = System.currentTimeMillis() - rankStart;
        out.put("userRank", userRank);

        long userCnt = 0;
        if (totalEvents > 0) {
            Number c = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT user_id) FROM learning_behavior_event" + where.sql(), Number.class, where.args());
            userCnt = c == null ? 0 : c.longValue();
        }

        // 8. 热点 Key 倾斜分析：Top5 热点用户 vs 全平台普通均值、Top5 热门课程集中度
        out.put("hotspot", computeHotspotMetrics(totalEvents, userCnt, userRank, hotCourses));

        Map<String, Object> costs = new LinkedHashMap<>();
        costs.put("summaryQueryMs", sumCost);
        costs.put("dauQueryMs", dauCost);
        costs.put("typeQueryMs", typeCost);
        costs.put("rankQueryMs", rankCost);
        costs.put("totalBackendMs", System.currentTimeMillis() - t0);
        out.put("cost", costs);
        return out;
    }

    /**
     * 跨库上下文回查：从 Mongo 按条件取上下文文档（支持 skip 翻页），按 eventId 回查 TiDB 对应事件行并配对。
     */
    public Map<String, Object> contexts(int limit, Long userId) {
        return contexts(limit, userId, 0, null);
    }

    public Map<String, Object> contexts(int limit, Long userId, int skip, String eventType) {
        long t0 = System.currentTimeMillis();
        return contexts(limit,userId,skip,eventType,null,null,null);
    }
    public Map<String,Object> contexts(int limit,Long userId,int skip,String eventType,Long courseId,String startDate,String endDate) {
        validate(userId,courseId,startDate,endDate,eventType);
        long t0=System.currentTimeMillis();
        int lim = Math.max(1, Math.min(50, limit));
        int safeSkip = Math.max(0, Math.min(1000000, skip));

        List<Bson> filters = new ArrayList<>();
        if(courseId!=null) filters.add(Filters.eq("courseId",courseId));
        // The generator stores TiDB wall-clock DATETIME literally as UTC in BSON.
        if(startDate!=null) filters.add(Filters.gte("occurredAt",java.util.Date.from(java.time.LocalDate.parse(startDate).atStartOfDay().toInstant(java.time.ZoneOffset.UTC))));
        if(endDate!=null) filters.add(Filters.lt("occurredAt",java.util.Date.from(java.time.LocalDate.parse(endDate).plusDays(1).atStartOfDay().toInstant(java.time.ZoneOffset.UTC))));
        if (userId != null) filters.add(Filters.eq("userId", userId));
        if (eventType != null && !eventType.trim().isEmpty() && !"ALL".equalsIgnoreCase(eventType)) {
            if ("COURSE_FAVORITE".equalsIgnoreCase(eventType) || "FAVORITE".equalsIgnoreCase(eventType)) {
                filters.add(Filters.in("eventType", "FAVORITE", "COURSE_FAVORITE"));
            } else {
                filters.add(Filters.eq("eventType", eventType.trim()));
            }
        }
        Bson mongoFilter = filters.isEmpty() ? new Document() : Filters.and(filters);

        long mongoStart = System.currentTimeMillis();
        List<Document> docs = mongoTemplate.getCollection("learning_event_context")
                .find(mongoFilter)
                .sort(new Document("_id", 1))
                .skip(safeSkip)
                .limit(lim)
                .into(new ArrayList<>());
        long mongoCost = System.currentTimeMillis() - mongoStart;

        List<Long> eventIds = new ArrayList<>();
        for (Document d : docs) {
            Object eid = d.get("eventId");
            if (eid instanceof Number) eventIds.add(((Number) eid).longValue());
        }

        Map<Long, Map<String, Object>> tidbMap = new HashMap<>();
        long tidbStart = System.currentTimeMillis();
        if (!eventIds.isEmpty()) {
            String placeholders = String.join(", ", Collections.nCopies(eventIds.size(), "?"));
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT event_id, user_id, course_id, event_type, DATE_FORMAT(event_time, '%Y-%m-%d %H:%i:%s') AS event_time, duration, device_type " +
                "FROM learning_behavior_event WHERE event_id IN (" + placeholders + ")", eventIds.toArray());
            for (Map<String, Object> r : rows) {
                Object eid = r.get("event_id");
                if (eid instanceof Number) tidbMap.put(((Number) eid).longValue(), r);
            }
        }
        long tidbCost = System.currentTimeMillis() - tidbStart;

        List<Map<String, Object>> items = new ArrayList<>();
        int matched = 0;
        for (Document d : docs) {
            Object eidObj = d.get("eventId");
            Long eid = eidObj instanceof Number ? ((Number) eidObj).longValue() : null;
            Map<String, Object> tRow = eid != null ? tidbMap.get(eid) : null;
            if (tRow != null && tRow.get("event_type") != null
                    && "FAVORITE".equals(tRow.get("event_type").toString())) {
                tRow = new LinkedHashMap<>(tRow);
                tRow.put("event_type", "COURSE_FAVORITE");
            }
            boolean ok = tRow != null && d.get("userId") != null && tRow.get("user_id") != null
                    && ((Number) d.get("userId")).longValue() == ((Number) tRow.get("user_id")).longValue();

            Map<String, Object> mView = new LinkedHashMap<>();
            mView.put("eventId", eid);
            mView.put("sessionId", d.getString("sessionId"));
            mView.put("eventType", d.getString("eventType"));
            mView.put("context", d.get("context"));
            Object payload = d.get("rawPayload");
            String pStr = payload == null ? "" : String.valueOf(payload);
            mView.put("payloadPreview", pStr.length() > 120 ? pStr.substring(0, 120) + "..." : pStr);
            mView.put("payloadChars", pStr.length());

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("matched", ok);
            item.put("tidb", tRow);
            item.put("mongo", mView);
            items.add(item);
            if (ok) matched++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalContexts", items.size());
        out.put("matchedCount", matched);
        out.put("skip", safeSkip);
        out.put("mongoQueryMs", mongoCost);
        out.put("tidbBatchQueryMs", tidbCost);
        out.put("costMs", System.currentTimeMillis() - t0);
        out.put("items", items);
        return out;
    }

    /** 拼接安全参数化 WHERE 子句（返回不带 WHERE 关键字的条件体与参数列表） */
    static Where buildWhere(Long userId, String startDate, String endDate, String eventType, String alias) {
        String prefix = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        List<String> conds = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        if (userId != null) {
            conds.add(prefix + "user_id = ?");
            args.add(userId);
        }
        String s = normalizeDate(startDate, false);
        String e = normalizeDate(endDate, true);
        if (s != null) {
            conds.add(prefix + "event_time >= ?");
            args.add(s);
        }
        if (e != null) {
            conds.add(prefix + "event_time <= ?");
            args.add(e);
        }
        if (eventType != null && !eventType.trim().isEmpty() && !"ALL".equalsIgnoreCase(eventType)) {
            String et = eventType.trim();
            if (!et.matches("[A-Za-z_]{2,32}")) {
                throw new IllegalArgumentException("不支持的行为类型：" + et);
            }
            if ("COURSE_FAVORITE".equalsIgnoreCase(et) || "FAVORITE".equalsIgnoreCase(et)) {
                conds.add(prefix + "event_type IN ('FAVORITE', 'COURSE_FAVORITE')");
            } else {
                conds.add(prefix + "event_type = ?");
                args.add(et.toUpperCase());
            }
        }
        return new Where(conds.isEmpty() ? "" : " WHERE " + String.join(" AND ", conds), args);
    }

    static String normalizeDate(String raw, boolean endOfDay) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String v = raw.trim();
        if (v.matches("\\d{4}-\\d{2}-\\d{2}")) {
            return v + (endOfDay ? " 23:59:59" : " 00:00:00");
        }
        if (v.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")) {
            return v;
        }
        throw new IllegalArgumentException("日期格式需为 yyyy-MM-dd，当前输入：" + raw);
    }

    static Map<String, Object> summarizeDau(List<Map<String, Object>> dailyRows) {
        Map<String, Object> m = new LinkedHashMap<>();
        long sum = 0, peak = 0, activeDays = 0;
        String peakDate = null;
        for (Map<String, Object> r : dailyRows) {
            long dau = ((Number) r.get("dau")).longValue();
            sum += dau;
            activeDays++;
            if (dau > peak) {
                peak = dau;
                peakDate = String.valueOf(r.get("day"));
            }
        }
        m.put("avgDau", activeDays == 0 ? 0 : round2((double) sum / activeDays));
        m.put("peakDau", peak);
        m.put("peakDauDate", peakDate);
        m.put("activeDays", activeDays);
        return m;
    }

    static Map<String, Object> computeHotspotMetrics(long totalEvents, long distinctUsers,
                                                      List<Map<String, Object>> userRank,
                                                      List<Map<String, Object>> topCourses) {
        Map<String, Object> h = new LinkedHashMap<>();
        long top5Sum = 0;
        List<Map<String, Object>> top5Users = new ArrayList<>();
        int limit = Math.min(5, userRank == null ? 0 : userRank.size());
        for (int i = 0; i < limit; i++) {
            Map<String, Object> u = userRank.get(i);
            long cnt = ((Number) u.get("event_cnt")).longValue();
            top5Sum += cnt;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("userId", ((Number) u.get("user_id")).longValue());
            item.put("eventCnt", cnt);
            item.put("sharePct", totalEvents == 0 ? 0 : round2(cnt * 100.0 / totalEvents));
            top5Users.add(item);
        }
        long top5CoursesSum = 0;
        int cLimit = Math.min(5, topCourses == null ? 0 : topCourses.size());
        for (int i = 0; i < cLimit; i++) {
            top5CoursesSum += ((Number) topCourses.get(i).get("cnt")).longValue();
        }

        double avgPerUser = distinctUsers == 0 ? 0 : (double) totalEvents / distinctUsers;
        double top5Avg = limit == 0 ? 0 : (double) top5Sum / limit;
        double ratio = avgPerUser == 0 ? 0 : top5Avg / avgPerUser;
        double top5Share = totalEvents == 0 ? 0 : top5Sum * 100.0 / totalEvents;

        h.put("top5Users", top5Users);
        h.put("distinctUsers", distinctUsers);
        h.put("avgEventsPerUser", round2(avgPerUser));
        h.put("top5AvgEvents", round2(top5Avg));
        h.put("top5EventCount", top5Sum);
        h.put("top5SharePct", round2(top5Share));
        h.put("hotToAvgRatio", round2(ratio));
        h.put("top5CourseSharePct", totalEvents == 0 ? 0 : round2(top5CoursesSum * 100.0 / totalEvents));
        h.put("conclusion", String.format(
            "当前筛选范围内共有 %d 个活跃用户，Top5 热点用户合计产生 %d 条事件（占 %.2f%%），人均 %.0f 次；全平台人均仅 %.2f 次，热点用户人均活跃度是普通均值的 %.1f 倍，体现典型热点 Key 倾斜。",
            distinctUsers, top5Sum, top5Share, top5Avg, avgPerUser, ratio));
        return h;
    }

    static class Where {
        private final String sql;
        private final List<Object> args;
        Where(String sql, List<Object> args) {
            this.sql = sql;
            this.args = args;
        }
        Where course(Long id,String prefix) {
            List<Object> next=new ArrayList<>(args); next.add(id);
            return new Where(sql+(sql.isEmpty()?" WHERE ":" AND ")+prefix+"course_id = ?",next);
        }
        String sql() { return sql; }
        Object[] args() { return args.toArray(new Object[0]); }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
