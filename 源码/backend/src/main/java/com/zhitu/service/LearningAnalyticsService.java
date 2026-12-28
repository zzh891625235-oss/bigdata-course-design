package com.zhitu.service;

import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 海量学习行为分析（课设跨库功能①）：
 * TiDB 负责 learning_behavior_event 的多维指标聚合（时长、完成率、活跃度趋势、热门课程、设备分布），
 * MongoDB 负责 learning_event_context 的原始会话上下文存储与按 eventId 批量回查。
 */
@Service
public class LearningAnalyticsService {

    private final JdbcTemplate jdbcTemplate;
    private final MongoTemplate mongoTemplate;

    public LearningAnalyticsService(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
    }

    public Map<String, Object> overview(Long userId) {
        long t0 = System.currentTimeMillis();
        boolean byUser = userId != null;
        String where = byUser ? " WHERE user_id = ? " : " ";
        Object[] args = byUser ? new Object[]{userId} : new Object[0];

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", byUser ? "USER" : "GLOBAL");
        out.put("userId", userId);

        // 1. 总体指标（总次数、总时长、平均时长、计划完成率、JSON 标记完成率）
        long sumStart = System.currentTimeMillis();
        Map<String, Object> summary = jdbcTemplate.queryForMap(
            "SELECT COUNT(*) AS total_events, COALESCE(SUM(duration),0) AS total_duration_sec, " +
            "COALESCE(ROUND(AVG(duration), 1),0) AS avg_duration_sec, " +
            "COALESCE(SUM(CASE WHEN event_type = 'PLAN_COMPLETE' THEN 1 ELSE 0 END),0) AS plan_complete_count, " +
            "COALESCE(SUM(CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(extra_data, '$.completed')) = 'true' THEN 1 ELSE 0 END),0) AS completed_flag_count " +
            "FROM learning_behavior_event" + where, args);
        long totalEvents = ((Number) summary.get("total_events")).longValue();
        summary.put("planCompleteRate", totalEvents == 0 ? 0 : round4(((Number) summary.get("plan_complete_count")).doubleValue() * 100.0 / totalEvents));
        summary.put("completedFlagRate", totalEvents == 0 ? 0 : round4(((Number) summary.get("completed_flag_count")).doubleValue() * 100.0 / totalEvents));
        out.put("summary", summary);
        long sumCost = System.currentTimeMillis() - sumStart;

        // 2. 7 种事件类型分布
        List<Map<String, Object>> types = jdbcTemplate.queryForList(
            "SELECT event_type, COUNT(*) AS cnt, COALESCE(ROUND(AVG(duration), 1),0) AS avg_duration_sec, COALESCE(SUM(duration),0) AS total_duration_sec " +
            "FROM learning_behavior_event" + where + " GROUP BY event_type ORDER BY cnt DESC", args);
        for (Map<String, Object> row : types) {
            long c = ((Number) row.get("cnt")).longValue();
            row.put("pct", totalEvents == 0 ? 0 : round4(c * 100.0 / totalEvents));
        }
        out.put("eventTypes", types);

        // 3. 热门课程 Top10（左连 course 取课程名，未匹配到字典的显示课程 ID）
        List<Map<String, Object>> hotCourses = jdbcTemplate.queryForList(
            "SELECT e.course_id, COALESCE(c.name, CONCAT('课程 #', e.course_id)) AS course_name, COUNT(*) AS cnt, " +
            "COALESCE(SUM(e.duration),0) AS total_duration_sec " +
            "FROM learning_behavior_event e LEFT JOIN course c ON c.id = e.course_id" +
            (byUser ? " WHERE e.user_id = ? " : " ") + " GROUP BY e.course_id, c.name ORDER BY cnt DESC LIMIT 10", args);
        out.put("topCourses", hotCourses);

        // 4. 月度活跃度趋势
        List<Map<String, Object>> trend = jdbcTemplate.queryForList(
            "SELECT DATE_FORMAT(event_time, '%Y-%m') AS month, COUNT(*) AS cnt, COALESCE(SUM(duration),0) AS total_duration_sec " +
            "FROM learning_behavior_event" + where + " GROUP BY month ORDER BY month", args);
        out.put("monthlyTrend", trend);

        // 5. 设备分布
        List<Map<String, Object>> devices = jdbcTemplate.queryForList(
            "SELECT device_type, COUNT(*) AS cnt FROM learning_behavior_event" + where +
            " GROUP BY device_type ORDER BY cnt DESC", args);
        out.put("devices", devices);

        Map<String, Object> costs = new LinkedHashMap<>();
        costs.put("summaryQueryMs", sumCost);
        costs.put("totalBackendMs", System.currentTimeMillis() - t0);
        out.put("cost", costs);
        return out;
    }

    /**
     * 跨库上下文回查：从 Mongo 取上下文文档，按 eventId 回查 TiDB 对应事件行并配对，
     * 证明两库数据通过逻辑键 eventId 精确关联。
     */
    public Map<String, Object> contexts(int limit, Long userId) {
        long t0 = System.currentTimeMillis();
        int lim = Math.max(1, Math.min(50, limit));

        List<Document> docs = mongoTemplate.getCollection("learning_event_context")
                .find((userId != null ? new Document("userId", userId) : new Document()))
                .sort(new Document("eventId", 1)).limit(lim).into(new ArrayList<>());

        List<Long> eventIds = new ArrayList<>();
        for (Document d : docs) {
            Object eid = d.get("eventId");
            if (eid instanceof Number) eventIds.add(((Number) eid).longValue());
        }

        Map<Long, Map<String, Object>> tidbMap = new HashMap<>();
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

        List<Map<String, Object>> items = new ArrayList<>();
        int matched = 0;
        for (Document d : docs) {
            Object eidObj = d.get("eventId");
            Long eid = eidObj instanceof Number ? ((Number) eidObj).longValue() : null;
            Map<String, Object> tRow = eid != null ? tidbMap.get(eid) : null;
            boolean ok = tRow != null && d.get("userId") != null && tRow.get("user_id") != null
                    && ((Number) d.get("userId")).longValue() == ((Number) tRow.get("user_id")).longValue();

            Map<String, Object> mView = new LinkedHashMap<>();
            mView.put("eventId", eid);
            mView.put("sessionId", d.getString("sessionId"));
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
        out.put("costMs", System.currentTimeMillis() - t0);
        out.put("items", items);
        return out;
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
