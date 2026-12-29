package com.zhitu.ai.agent.tools;

import com.zhitu.ai.agent.JsonTool;
import com.zhitu.ai.agent.ToolSchemas;
import com.zhitu.mongo.AiPlanDoc;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 跨库学习综合分析工具（TiDB + MongoDB 一次真实联合查询）。
 *
 * <p>TiDB 提供结构化统计：学习行为事件次数与时长、按行为类型分组、日计划执行条数、成长记录条数；
 * MongoDB 提供复杂上下文：AI 动态学习计划版本、执行反馈、上下文摘要、历史对话与简历/成长快照计数。
 * 结果同时返回两库各自的查询耗时与可用状态，供 Function Calling、MCP 调用以及离线规则编排共用。
 */
@Component
public class CrossDbInsightTool extends JsonTool {

    private final JdbcTemplate jdbcTemplate;
    private final MongoTemplate mongoTemplate;

    public CrossDbInsightTool(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public String name() {
        return "get_cross_db_insight";
    }

    @Override
    public String description() {
        return "跨库联合读取该学生的学习数据：TiDB 的结构化学习行为统计、计划完成与成长记录条数 + "
                + "MongoDB 的 AI 学习计划版本、执行反馈、上下文摘要、历史对话与简历/成长档案文档数。"
                + "当用户问「跨库分析我的学习情况」「综合最近学习表现与 AI 规划给出建议」「我的整体学习数据怎么样」时优先调用。";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("days", ToolSchemas.intProp("统计最近多少个数据日的学习行为，默认 30，范围 7~365"));
        return ToolSchemas.object(props);
    }

    @Override
    public String execute(Long userId, Map<String, Object> arguments) {
        int days = Math.max(7, Math.min(365, integer(arguments, "days", 30)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("studentId", userId);

        // ---------------- TiDB：结构化行为与事务表 ----------------
        long t0 = System.currentTimeMillis();
        Map<String, Object> tidb = new LinkedHashMap<>();
        tidb.put("database", "TiDB (zhitu_ai)");
        tidb.put("tables", Arrays.asList("learning_behavior_event", "study_plan", "growth_record"));
        try {
            String windowSql = com.zhitu.service.StudyTime.recent(days);
            Map<String, Object> rawEv = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS totalEvents, COALESCE(SUM(duration),0) AS totalDurationSec, " +
                    "COUNT(DISTINCT DATE(event_time)) AS activeDays, MIN(event_time) AS windowStart, MAX(event_time) AS windowEnd " +
                    "FROM learning_behavior_event" + windowSql, userId, userId);
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("totalEvents", rawEv.get("totalEvents"));
            ev.put("rawDurationSec",rawEv.get("totalDurationSec"));
            ev.put("totalDurationSec",jdbcTemplate.queryForObject(com.zhitu.service.StudyTime.total(windowSql),Long.class,userId,userId));
            ev.put("activeDays", rawEv.get("activeDays"));
            ev.put("windowStart", rawEv.get("windowStart") == null ? null : String.valueOf(rawEv.get("windowStart")));
            ev.put("windowEnd", rawEv.get("windowEnd") == null ? null : String.valueOf(rawEv.get("windowEnd")));
            tidb.put("behaviorWindow", ev);
            List<Map<String, Object>> typeRows = jdbcTemplate.queryForList(
                    "SELECT event_type AS eventType, COUNT(*) AS cnt FROM learning_behavior_event" + windowSql + " GROUP BY event_type ORDER BY cnt DESC LIMIT 7", userId,userId);
            tidb.put("behaviorByType", typeRows);
            Map<String, Object> plan = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS planTotal, COALESCE(SUM(is_completed),0) AS planCompleted FROM study_plan WHERE user_id=?", userId);
            tidb.put("studyPlanDaily", plan);
            tidb.put("growthRecordTotal", jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM growth_record WHERE user_id=?", Long.class, userId));
            tidb.put("available", true);
        } catch (Exception e) {
            tidb.put("available", false);
            tidb.put("error", String.valueOf(e.getMessage()));
        }
        tidb.put("queryCostMs", System.currentTimeMillis() - t0);
        out.put("tidb", tidb);

        // ---------------- MongoDB：计划版本、反馈、上下文与文档计数 ----------------
        long m0 = System.currentTimeMillis();
        Map<String, Object> mongo = new LinkedHashMap<>();
        mongo.put("database", "MongoDB (zhitu_ai)");
        mongo.put("collections", Arrays.asList("ai_plan", "chat_message", "resume", "growth_archive"));
        try {
            Query q = new Query(Criteria.where("userId").is(userId))
                    .with(Sort.by(Sort.Direction.DESC, "updatedAt")).limit(3);
            List<AiPlanDoc> plans = mongoTemplate.find(q, AiPlanDoc.class);
            List<Map<String, Object>> planBriefs = new ArrayList<>();
            for (AiPlanDoc p : plans) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("planType", p.getPlanType());
                b.put("version", p.getVersion());
                b.put("status", p.getStatus());
                b.put("mode", p.getMode());
                b.put("executionRate", p.getExecutionRate());
                b.put("contextSummary", trim(p.getContextSummary(), 160));
                b.put("feedback", trim(p.getFeedback(), 120));
                b.put("updatedAt", String.valueOf(p.getUpdatedAt()));
                planBriefs.add(b);
            }
            mongo.put("latestAiPlans", planBriefs);
            mongo.put("aiPlanCount", mongoTemplate.count(new Query(Criteria.where("userId").is(userId)), "ai_plan"));
            mongo.put("chatMessageCount", mongoTemplate.count(new Query(Criteria.where("userId").is(userId)), "chat_message"));
            mongo.put("resumeCount", mongoTemplate.count(new Query(Criteria.where("userId").is(userId)), "resume"));
            mongo.put("growthArchiveCount", mongoTemplate.count(new Query(Criteria.where("userId").is(userId)), "growth_archive"));
            mongo.put("available", true);
        } catch (Exception e) {
            mongo.put("available", false);
            mongo.put("error", String.valueOf(e.getMessage()));
        }
        mongo.put("queryCostMs", System.currentTimeMillis() - m0);
        out.put("mongodb", mongo);

        // ---------------- 跨库融合摘要（明确标注来源库） ----------------
        Map<String, Object> cross = new LinkedHashMap<>();
        cross.put("joinKey", "业务主键 user_id = studentId = Mongo userId（TiDB 存事实与统计，Mongo 存计划版本与上下文）");
        if (Boolean.TRUE.equals(tidb.get("available"))) {
            @SuppressWarnings("unchecked")
            Map<String, Object> ev = (Map<String, Object>) tidb.get("behaviorWindow");
            cross.put("tidbActiveDaysInWindow", ev == null ? 0 : ev.get("activeDays"));
            cross.put("tidbEventsInWindow", ev == null ? 0 : ev.get("totalEvents"));
        }
        if (Boolean.TRUE.equals(mongo.get("available"))) {
            cross.put("mongoAiPlanVersions", mongo.get("aiPlanCount"));
            cross.put("mongoHistoryChatRounds", mongo.get("chatMessageCount"));
        }
        cross.put("bothDatabasesUsed", Boolean.TRUE.equals(tidb.get("available")) && Boolean.TRUE.equals(mongo.get("available")));
        out.put("crossDbSummary", cross);
        return json(out);
    }

    private static long safeId(Long id) {
        return id == null ? 0L : id.longValue();
    }

    private static String trim(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    @Override
    public String dataDomain() {
        return "private:cross_db_tidb_mongo";
    }
}
