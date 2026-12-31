package com.zhitu.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhitu.ai.AIService;
import com.zhitu.ai.MajorDirection;
import com.zhitu.entity.Major;
import com.zhitu.entity.StudentProfile;
import com.zhitu.entity.User;
import com.zhitu.exception.ProfileNotReadyException;
import com.zhitu.mapper.MajorMapper;
import com.zhitu.mapper.StudentProfileMapper;
import com.zhitu.mapper.UserMapper;
import com.zhitu.mongo.AiPlanDoc;
import com.zhitu.mongo.AiPlanRepository;
import com.zhitu.mongo.ChatMessage;
import com.zhitu.mongo.ChatMessageRepository;
import com.zhitu.mongo.MongoMaps;
import com.zhitu.service.FourYearPlanService;
import com.zhitu.service.RedisCacheService;
import com.zhitu.service.StudyTime;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
public class FourYearPlanServiceImpl implements FourYearPlanService {

    public static final Set<String> SUPPORTED_PLAN_TYPES = new LinkedHashSet<>(
        Arrays.asList("FOUR_YEAR", "WEEK", "MONTH", "WEAK", "COMPETITION"));

    /** 批量造数脚本生成的模板流水特征：竞赛/成果统计只保留学生本人录入（非模板描述）的记录，与 GrowthCrossDbService 口径一致 */
    private static final String PERSONAL_COND = "(description IS NULL OR (description NOT LIKE '参与%完成主要任务并通过验收%' AND description NOT LIKE '【第%份复盘】%'))";

    private final StudentProfileMapper profileMapper;
    private final UserMapper userMapper;
    private final AiPlanRepository aiPlanRepository;
    private final MajorMapper majorMapper;
    private final AIService aiService;
    private final ChatMessageRepository chatMessageRepository;
    private final JdbcTemplate jdbcTemplate;
    private final MongoTemplate mongoTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 保留 6 参构造器以兼容既有单元测试（此路径不查 Jdbc/MongoTemplate 扩展指标） */
    public FourYearPlanServiceImpl(StudentProfileMapper profileMapper, UserMapper userMapper,
                                    AiPlanRepository aiPlanRepository, MajorMapper majorMapper,
                                    AIService aiService, ChatMessageRepository chatMessageRepository) {
        this(profileMapper, userMapper, aiPlanRepository, majorMapper, aiService, chatMessageRepository, null, null);
    }

    @Autowired
    public FourYearPlanServiceImpl(StudentProfileMapper profileMapper, UserMapper userMapper,
                                    AiPlanRepository aiPlanRepository, MajorMapper majorMapper,
                                    AIService aiService, ChatMessageRepository chatMessageRepository,
                                    JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate) {
        this.profileMapper = profileMapper;
        this.userMapper = userMapper;
        this.aiPlanRepository = aiPlanRepository;
        this.majorMapper = majorMapper;
        this.aiService = aiService;
        this.chatMessageRepository = chatMessageRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public Map<String, Object> generatePlan(Long userId) {
        return generatePlan(userId, "FOUR_YEAR");
    }

    @Override
    public Map<String, Object> generatePlan(Long userId, String planType) {
        String pt = normalizePlanType(planType);
        StudentProfile profile = profileMapper.selectOne(
            new LambdaQueryWrapper<StudentProfile>().eq(StudentProfile::getUserId, userId));
        if (profile == null) throw new ProfileNotReadyException();

        User user = userMapper.selectById(userId);
        if (user == null) {
            user = new User();
            user.setNickname("同学");
        }

        List<AiPlanDoc> historyPlans = safeFindHistoryPlans(userId, pt);
        List<ChatMessage> recentChats = safeFindRecentChats(userId);
        Map<String, Object> facts = collectBehaviorFacts(userId);
        Map<String, Object> adjustment = computeDynamicAdjustment(facts);

        int feedbackCount = 0;
        for (AiPlanDoc d : historyPlans) if (d.getFeedback() != null && !d.getFeedback().trim().isEmpty()) feedbackCount++;
        String contextSummary = String.format(
            "参考 MongoDB 历史规划 %d 份、近期对话 %d 条、历史执行反馈 %d 条 + TiDB 学生档案/课程进度/7日打卡/近30天学习行为",
            historyPlans.size(), recentChats.size(), feedbackCount);

        String systemPrompt = "FOUR_YEAR".equals(pt) ? buildSystemPrompt() : buildTypedSystemPrompt(pt);
        String userMessage = buildUserMessage(profile, user) + buildHistoryContext(historyPlans, recentChats)
            + buildBehaviorPromptBlock(facts, adjustment);

        try {
            String aiResponse = aiService.chatForUser(userId, systemPrompt, userMessage);
            String jsonStr = extractJson(aiResponse);
            Map<String, Object> plan = objectMapper.readValue(jsonStr, new TypeReference<Map<String, Object>>() {});

            boolean valid = "FOUR_YEAR".equals(pt)
                ? (plan.get("freshman") != null && !plan.isEmpty())
                : (plan.get("overview") != null && plan.get("sections") instanceof List && !((List<?>) plan.get("sections")).isEmpty());

            if (!valid) {
                Map<String, Object> fallback = buildTypedFallbackPlan(profile, pt, facts, adjustment, historyPlans);
                fallback.put("dynamicAdjustment", adjustment);
                savePlan(userId, pt, fallback, contextSummary, "OFFLINE_RULE");
                return fallback;
            }

            plan.put("planType", pt);
            plan.put("dynamicAdjustment", adjustment);
            savePlan(userId, pt, plan, contextSummary, resolveMode(userId, true));
            return plan;
        } catch (Exception e) {
            Map<String, Object> fallback = buildTypedFallbackPlan(profile, pt, facts, adjustment, historyPlans);
            fallback.put("dynamicAdjustment", adjustment);
            savePlan(userId, pt, fallback, contextSummary, "OFFLINE_RULE");
            return fallback;
        }
    }

    @Override
    public Map<String, Object> getPlan(Long userId) {
        AiPlanDoc doc = aiPlanRepository
                .findFirstByUserIdAndPlanTypeOrderByCreatedAtDesc(userId, "FOUR_YEAR")
                .orElse(null);
        if (doc == null || doc.getContent() == null || doc.getContent().isEmpty()) return null;
        return doc.getContent();
    }

    @Override
    public Map<String, Object> getLatestPlan(Long userId, String planType) {
        String pt = normalizePlanType(planType);
        List<AiPlanDoc> list = safeFindHistoryPlans(userId, pt);
        if (list.isEmpty() || list.get(0).getContent() == null || list.get(0).getContent().isEmpty()) return null;
        return wrapVersionDetail(list.get(0));
    }

    @Override
    public List<Map<String, Object>> getPlanVersions(Long userId) {
        return getPlanVersions(userId, "FOUR_YEAR");
    }

    @Override
    public List<Map<String, Object>> getPlanVersions(Long userId, String planType) {
        String pt = normalizePlanType(planType);
        List<AiPlanDoc> docs = safeFindHistoryPlans(userId, pt);
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        List<Map<String, Object>> out = new ArrayList<>();
        int size = docs.size();
        for (int i = 0; i < docs.size(); i++) {
            AiPlanDoc d = docs.get(i);
            out.add(versionMeta(d, d.getVersion() != null ? d.getVersion() : (size - i), fmt));
        }
        return out;
    }

    @Override
    public Map<String, Object> getPlanVersion(Long userId, Integer version) {
        return getPlanVersion(userId, "FOUR_YEAR", version);
    }

    @Override
    public Map<String, Object> getPlanVersion(Long userId, String planType, Integer version) {
        String pt = normalizePlanType(planType);
        if (version == null) {
            Map<String, Object> latest = getLatestPlan(userId, pt);
            return latest == null ? null : castMap(latest.get("content"));
        }
        for (AiPlanDoc d : safeFindHistoryPlans(userId, pt)) {
            if (version.equals(d.getVersion()) && d.getContent() != null) {
                return d.getContent();
            }
        }
        return null;
    }

    @Override
    public Map<String, Object> submitFeedback(Long userId, String planType, Integer version,
                                              String feedback, Integer executionRate) {
        String pt = normalizePlanType(planType);
        if (version == null) throw new IllegalArgumentException("请指定要反馈的规划版本号");
        String fb = feedback == null ? "" : feedback.trim();
        if (fb.isEmpty()) throw new IllegalArgumentException("执行反馈内容不能为空");
        if (fb.length() > 500) fb = fb.substring(0, 500);
        int rate = executionRate == null ? 0 : Math.max(0, Math.min(100, executionRate));

        AiPlanDoc target = null;
        for (AiPlanDoc d : safeFindHistoryPlans(userId, pt)) {
            if (version.equals(d.getVersion())) { target = d; break; }
        }
        if (target == null) throw new IllegalArgumentException("未找到该规划版本：planType=" + pt + ", version=" + version);

        LocalDateTime now = LocalDateTime.now();
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        target.setFeedback(fb);
        target.setExecutionRate(rate);
        target.setFeedbackAt(now);
        target.setUpdatedAt(now);

        List<Map<String, Object>> mh = target.getModifyHistory() == null
            ? new ArrayList<>() : new ArrayList<>(target.getModifyHistory());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("time", now.format(fmt));
        entry.put("action", "EXEC_FEEDBACK");
        entry.put("detail", "执行反馈更新（自评完成度 " + rate + "%）：" + fb);
        mh.add(entry);
        target.setModifyHistory(mh);

        aiPlanRepository.save(target);
        return wrapVersionDetail(target);
    }

    @Override
    public Map<String, Object> compareVersions(Long userId, String planType, Integer fromVersion, Integer toVersion) {
        String pt = normalizePlanType(planType);
        AiPlanDoc fromDoc = findVersionDoc(userId, pt, fromVersion);
        AiPlanDoc toDoc = findVersionDoc(userId, pt, toVersion);
        if (fromDoc == null || toDoc == null) {
            throw new IllegalArgumentException("对比版本不存在，请检查 version 参数");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", wrapVersionDetail(fromDoc));
        out.put("to", wrapVersionDetail(toDoc));
        Map<String, List<String>> diff = diffPlanItems(fromDoc.getContent(), toDoc.getContent());
        out.put("addedInTo", diff.get("added"));
        out.put("removedInFrom", diff.get("removed"));
        return out;
    }

    /** 可选注入 Redis 缓存：高频学习统计结果走缓存，减少百万级 learning_behavior_event 聚合重复压库 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RedisCacheService redisCache;

    @Override
    public Map<String, Object> getBehaviorInsight(Long userId) {
        if (redisCache != null && userId != null && redisCache.redis() != null) {
            String key = "zhitu:stats:behavior_insight:v2:" + userId;
            try {
                String cached = redisCache.getString(key);
                if (cached != null) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> parsed = new com.fasterxml.jackson.databind.ObjectMapper().readValue(cached, Map.class);
                    parsed.put("cacheSource", "REDIS_CACHE");
                    parsed.put("cacheHit", true); parsed.remove("dbQueryMs");
                    return parsed;
                }
            } catch (Exception ignored) {}
            long t0 = System.currentTimeMillis();
            Map<String, Object> facts = collectBehaviorFacts(userId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("facts", facts);
            out.put("adjustment", computeDynamicAdjustment(facts));
            out.put("cacheSource", "TIDB_DATABASE");
            out.put("cacheHit", false);
            out.put("dbQueryMs", System.currentTimeMillis() - t0);
            try {
                if(facts.containsKey("behavior30d") && facts.containsKey("studyPlan")) out.put("cacheWritten", redisCache.putStringQuiet(key, new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().writeValueAsString(out), 180L));
            } catch (Exception ignored) {}
            return out;
        }
        Map<String, Object> facts = collectBehaviorFacts(userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("facts", facts);
        out.put("adjustment", computeDynamicAdjustment(facts));
        return out;
    }

    private AiPlanDoc findVersionDoc(Long userId, String pt, Integer version) {
        if (version == null) return null;
        for (AiPlanDoc d : safeFindHistoryPlans(userId, pt)) {
            if (version.equals(d.getVersion())) return d;
        }
        return null;
    }

    private Map<String, Object> wrapVersionDetail(AiPlanDoc d) {
        Map<String, Object> m = versionMeta(d, d.getVersion(), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        m.put("content", d.getContent());
        m.put("modifyHistory", d.getModifyHistory() == null ? new ArrayList<>() : d.getModifyHistory());
        return m;
    }

    private Map<String, Object> versionMeta(AiPlanDoc d, Integer version, DateTimeFormatter fmt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", version);
        m.put("planType", d.getPlanType());
        m.put("mode", d.getMode() != null ? d.getMode() : "LLM");
        m.put("createdAt", d.getCreatedAt() != null ? d.getCreatedAt().format(fmt) : "");
        m.put("overview", d.getContent() != null ? String.valueOf(d.getContent().getOrDefault("overview", "")) : "");
        m.put("contextSummary", d.getContextSummary() != null ? d.getContextSummary() : "");
        m.put("feedback", d.getFeedback() != null ? d.getFeedback() : "");
        m.put("executionRate", d.getExecutionRate());
        m.put("modifyCount", d.getModifyHistory() == null ? 0 : d.getModifyHistory().size());
        return m;
    }

    static String normalizePlanType(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "FOUR_YEAR";
        String pt = raw.trim().toUpperCase(Locale.ROOT);
        if (!SUPPORTED_PLAN_TYPES.contains(pt)) {
            throw new IllegalArgumentException("不支持的规划类型：" + raw + "，支持 " + SUPPORTED_PLAN_TYPES);
        }
        return pt;
    }

    private List<AiPlanDoc> safeFindHistoryPlans(Long userId, String planType) {
        try {
            List<AiPlanDoc> list = aiPlanRepository.findByUserIdAndPlanTypeOrderByCreatedAtDesc(userId, planType);
            if (list == null) return Collections.emptyList();
            // 同秒内多次生成时按版本号倒序保证最新版在前
            List<AiPlanDoc> sorted = new ArrayList<>(list);
            sorted.sort((a, b) -> {
                int va = a.getVersion() == null ? 0 : a.getVersion();
                int vb = b.getVersion() == null ? 0 : b.getVersion();
                return Integer.compare(vb, va);
            });
            return sorted;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private List<ChatMessage> safeFindRecentChats(Long userId) {
        try {
            if (chatMessageRepository == null) return Collections.emptyList();
            List<ChatMessage> list = chatMessageRepository.findTop5ByUserIdOrderByCreatedAtDesc(userId);
            return list == null ? Collections.emptyList() : list;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private String buildHistoryContext(List<AiPlanDoc> plans, List<ChatMessage> chats) {
        StringBuilder sb = new StringBuilder();
        if (!plans.isEmpty()) {
            sb.append("\n该生此前已生成过 ").append(plans.size()).append(" 版规划，最近版本要点（供本次动态调整参考，不要简单照抄）：\n");
            int limit = Math.min(3, plans.size());
            for (int i = 0; i < limit; i++) {
                AiPlanDoc d = plans.get(i);
                Object ov = d.getContent() == null ? null : d.getContent().get("overview");
                sb.append("- 第 ").append(d.getVersion() != null ? d.getVersion() : (plans.size() - i))
                  .append(" 版：").append(ov == null ? "" : ov.toString()).append("\n");
                if (d.getFeedback() != null && !d.getFeedback().trim().isEmpty()) {
                    sb.append("  执行反馈（完成度 ").append(d.getExecutionRate() == null ? "-" : d.getExecutionRate())
                      .append("%）：").append(d.getFeedback()).append("\n");
                }
            }
        }
        if (!chats.isEmpty()) {
            sb.append("\n该生近期在平台上的对话关注点（可融入规划建议）：\n");
            for (ChatMessage c : chats) {
                String q = c.getQuestion() == null ? "" : c.getQuestion().replaceAll("\\s+", " ");
                if (q.length() > 80) q = q.substring(0, 80) + "...";
                sb.append("- 问：").append(q).append("\n");
            }
        }
        return sb.toString();
    }

    /** 从 TiDB 与 MongoDB 读取真实学习行为事实 */
    private Map<String, Object> collectBehaviorFacts(Long userId) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("available", jdbcTemplate != null);
        if (jdbcTemplate == null) return facts;

        boolean usedBehaviorFallback = false;
        try {
            Map<String, Object> lr = new LinkedHashMap<>(jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS total_courses, COALESCE(SUM(CASE WHEN status='COMPLETED' THEN 1 ELSE 0 END),0) AS completed_courses, " +
                "COALESCE(ROUND(AVG(progress),1),0) AS avg_progress, COALESCE(SUM(study_minutes),0) AS total_study_minutes " +
                "FROM learning_record WHERE user_id = ?", userId));
            if (num(lr.get("total_courses")) == 0) {
                // 兼容纯行为数据用户：未录入 learning_record 时用 learning_behavior_event 课程学习事件聚合
                try {
                    Map<String, Object> bc = jdbcTemplate.queryForMap(
                        "SELECT COUNT(DISTINCT course_id) AS total_courses, " +
                        "COUNT(DISTINCT CASE WHEN extra_data LIKE '%\"completed\": true%' THEN course_id END) AS completed_courses " +
                        "FROM learning_behavior_event WHERE user_id = ? AND event_type = 'COURSE_STUDY' AND course_id IS NOT NULL", userId);
                    long tc = num(bc.get("total_courses"));
                    long cc = num(bc.get("completed_courses"));
                    lr.put("total_courses", tc);
                    lr.put("completed_courses", cc);
                    lr.put("avg_progress", tc == 0 ? 0 : round1(cc * 100.0 / tc));
                    long effectiveSec = jdbcTemplate.queryForObject(StudyTime.total(" WHERE user_id=?"), Long.class, userId);
                    lr.put("total_study_minutes", effectiveSec / 60);
                    lr.put("source", "learning_behavior_event");
                    usedBehaviorFallback = true;
                } catch (Exception ignored) {
                    lr.put("source", "learning_record");
                }
            } else {
                lr.put("source", "learning_record");
            }
            facts.put("learningRecord", lr);
        } catch (Exception e) { facts.put("learningRecordError", e.getMessage()); }

        try {
            Map<String, Object> sp = jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS total_plans, COALESCE(SUM(is_completed),0) AS completed_plans, " +
                "COALESCE(SUM(CASE WHEN plan_date BETWEEN DATE_SUB(CURDATE(), INTERVAL 6 DAY) AND CURDATE() THEN 1 ELSE 0 END),0) AS plans_7d, " +
                "COALESCE(SUM(CASE WHEN plan_date BETWEEN DATE_SUB(CURDATE(), INTERVAL 6 DAY) AND CURDATE() AND is_completed = 1 THEN 1 ELSE 0 END),0) AS completed_7d " +
                "FROM study_plan WHERE user_id = ?", userId);
            facts.put("studyPlan", sp);
        } catch (Exception e) { facts.put("studyPlanError", e.getMessage()); }

        try {
            Map<String, Object> ev = jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS events_30d, COALESCE(SUM(duration),0) AS duration_sec_30d, " +
                "COALESCE(SUM(CASE WHEN event_type='QUIZ_SUBMIT' THEN 1 ELSE 0 END),0) AS quiz_30d " +
                "FROM learning_behavior_event"+StudyTime.recent(30),userId,userId);
            ev.put("raw_duration_sec_30d",ev.get("duration_sec_30d"));
            ev.put("duration_sec_30d",jdbcTemplate.queryForObject(StudyTime.total(StudyTime.recent(30)),Long.class,userId,userId));
            facts.put("behavior30d", ev);
        } catch (Exception e) { facts.put("behaviorError", e.getMessage()); }

        List<Map<String, Object>> weakCourses = new ArrayList<>();
        try {
            weakCourses = jdbcTemplate.queryForList(
                "SELECT lr.course_id, COALESCE(c.name, CONCAT('课程 #', lr.course_id)) AS course_name, " +
                "COALESCE(lr.progress,0) AS progress, COALESCE(lr.study_minutes,0) AS study_minutes " +
                "FROM learning_record lr LEFT JOIN course c ON c.id = lr.course_id " +
                "WHERE lr.user_id = ? AND COALESCE(lr.progress,0) < 60 ORDER BY lr.progress ASC LIMIT 6", userId);
            if (weakCourses.isEmpty() && usedBehaviorFallback) {
                // 无 learning_record 时按行为事件完成率识别薄弱课程（完成事件占比 < 60%，按投入时长降序）
                weakCourses = jdbcTemplate.queryForList(
                    "SELECT e.course_id, COALESCE(c.name, CONCAT('课程 #', e.course_id)) AS course_name, " +
                    "ROUND(100.0 * SUM(CASE WHEN e.extra_data LIKE '%\"completed\": true%' THEN 1 ELSE 0 END) / COUNT(*), 0) AS progress, " +
                    "ROUND(SUM(e.duration) / 60, 0) AS study_minutes " +
                    "FROM learning_behavior_event e LEFT JOIN course c ON c.id = e.course_id " +
                    "WHERE e.user_id = ? AND e.event_type = 'COURSE_STUDY' " +
                    "GROUP BY e.course_id, c.name " +
                    "HAVING ROUND(100.0 * SUM(CASE WHEN e.extra_data LIKE '%\"completed\": true%' THEN 1 ELSE 0 END) / COUNT(*), 0) < 60 " +
                    "ORDER BY SUM(e.duration) DESC LIMIT 6", userId);
            }
        } catch (Exception ignored) {}
        facts.put("weakCourses", weakCourses);

        List<Map<String, Object>> comps = new ArrayList<>();
        try {
            comps = jdbcTemplate.queryForList(
                "SELECT name, COALESCE(type,'综合竞赛') AS comp_type, COALESCE(difficulty,'MEDIUM') AS difficulty " +
                "FROM competition WHERE status='ACTIVE' ORDER BY id LIMIT 8");
        } catch (Exception ignored) {}
        facts.put("activeCompetitions", comps);

        try {
            Long compCnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM growth_record WHERE user_id = ? AND record_type = 'COMPETITION' AND " + PERSONAL_COND, Long.class, userId);
            facts.put("competitionRecords", compCnt == null ? 0L : compCnt);
        } catch (Exception ignored) { facts.put("competitionRecords", 0L); }

        List<String> mongoContexts = new ArrayList<>();
        if (mongoTemplate != null) {
            try {
                for (Document d : mongoTemplate.getCollection("learning_event_context")
                        .find(new Document("userId", userId))
                        .projection(new Document("eventType", 1).append("durationSec", 1).append("_id", 0))
                        .limit(20)) {
                    mongoContexts.add(String.valueOf(d.get("eventType")) + "(" + d.get("durationSec") + "s)");
                }
            } catch (Exception ignored) {}
        }
        facts.put("mongoContextSamples", mongoContexts);
        return facts;
    }

    /** 纯函数动态调整引擎：根据 TiDB 真实打卡完成率、学习时长与薄弱课程给出调整策略 */
    static Map<String, Object> computeDynamicAdjustment(Map<String, Object> facts) {
        Map<String, Object> adj = new LinkedHashMap<>();
        List<String> actions = new ArrayList<>();
        List<String> focusPoints = new ArrayList<>();

        long plans7d = 0, completed7d = 0, totalMinutes = 0, events30d = 0;
        double completionRate7d = -1;
        Object spObj = facts.get("studyPlan");
        if (spObj instanceof Map) {
            Map<?, ?> sp = (Map<?, ?>) spObj;
            plans7d = num(sp.get("plans_7d"));
            completed7d = num(sp.get("completed_7d"));
            if (plans7d > 0) completionRate7d = round1(completed7d * 100.0 / plans7d);
        }
        Object lrObj = facts.get("learningRecord");
        if (lrObj instanceof Map) {
            totalMinutes = num(((Map<?, ?>) lrObj).get("total_study_minutes"));
        }
        Object evObj = facts.get("behavior30d");
        if (evObj instanceof Map) {
            events30d = num(((Map<?, ?>) evObj).get("events_30d"));
        }

        List<Map<String, Object>> weak = new ArrayList<>();
        Object wc = facts.get("weakCourses");
        if (wc instanceof List) {
            for (Object o : (List<?>) wc) {
                if (o instanceof Map) weak.add((Map<String, Object>) o);
            }
        }

        if (completionRate7d < 0) {
            actions.add("近 7 天暂无打卡计划记录：本周先建立最小可执行任务清单（每日 2 项核心任务 + 1 次学习打卡），培养稳定节奏");
        } else if (completionRate7d < 60.0) {
            actions.add(String.format("近 7 天计划完成率仅 %.1f%%（%d/%d）：下调后续新任务量约 30%%，优先收尾未完成任务并拆分为 25~45 分钟微任务", completionRate7d, completed7d, plans7d));
        } else if (completionRate7d >= 85.0) {
            actions.add(String.format("近 7 天计划完成率达 %.1f%%（%d/%d）：执行良好，后续在巩固基础上适度增加拔高训练与项目/竞赛实战比重", completionRate7d, completed7d, plans7d));
        } else {
            actions.add(String.format("近 7 天计划完成率 %.1f%%（%d/%d）：整体节奏可控，保持任务总量并针对薄弱环节微调先后顺序", completionRate7d, completed7d, plans7d));
        }

        if (!weak.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Map<String, Object> w : weak) {
                String name = String.valueOf(w.get("course_name"));
                names.add(name);
                focusPoints.add(name + "（当前进度 " + w.get("progress") + "%）");
            }
            actions.add("识别到 " + weak.size() + " 门低进度薄弱课程（" + String.join("、", names.subList(0, Math.min(3, names.size())))
                + "），建议将约 40% 的学习时间优先分配给这些薄弱知识点");
        } else if (facts.containsKey("learningRecord")) {
            actions.add("当前无进度低于 60% 的严重薄弱课程，可将增量时间用于项目实践与综合题型训练");
        }

        if (totalMinutes < 600 && events30d < 20) {
            actions.add("累计学习时长偏低（" + totalMinutes + " 分钟）且近 30 天行为事件较少：建议每天固定两个 45 分钟无干扰学习时段，并开启打卡监督");
        } else if (totalMinutes > 0) {
            actions.add("累计课程学习时长 " + totalMinutes + " 分钟、近 30 天行为事件 " + events30d + " 次：结合时段分布错峰安排重难点学习");
        }

        adj.put("completionRate7d", completionRate7d < 0 ? null : completionRate7d);
        adj.put("plans7d", plans7d);
        adj.put("completed7d", completed7d);
        adj.put("weakCount", weak.size());
        adj.put("focusPoints", focusPoints);
        adj.put("actions", actions);
        adj.put("summary", "基于 TiDB 近 7 天打卡完成率（" + (completionRate7d < 0 ? "暂无记录" : completionRate7d + "%")
            + "）、课程进度与近 30 天学习行为计算，共生成 " + actions.size() + " 条动态调整策略。");
        return adj;
    }

    private String buildBehaviorPromptBlock(Map<String, Object> facts, Map<String, Object> adjustment) {
        if (facts == null || !facts.containsKey("learningRecord")) return "";
        StringBuilder sb = new StringBuilder("\n\n【跨库真实学习行为数据（TiDB 实时聚合 + Mongo 上下文），请据此动态调整后续任务】：\n");
        sb.append("课程进度与学习时长：").append(facts.get("learningRecord")).append("\n");
        sb.append("学习计划打卡：").append(facts.get("studyPlan")).append("\n");
        sb.append("近30天学习行为事件：").append(facts.get("behavior30d")).append("\n");
        sb.append("薄弱课程（进度<60%）：");
        Object wc = facts.get("weakCourses");
        if (wc instanceof List && !((List<?>) wc).isEmpty()) {
            for (Object o : (List<?>) wc) {
                if (o instanceof Map) sb.append(((Map<?, ?>) o).get("course_name")).append("(进度")
                    .append(((Map<?, ?>) o).get("progress")).append("%) ");
            }
        } else {
            sb.append("无明显低进度课程");
        }
        sb.append("\n可参与竞赛方向：");
        Object comps = facts.get("activeCompetitions");
        if (comps instanceof List) {
            int i = 0;
            for (Object o : (List<?>) comps) {
                if (o instanceof Map && i++ < 5) sb.append(((Map<?, ?>) o).get("name")).append("、");
            }
        }
        sb.append("\n系统动态调整预策略：").append(adjustment.get("actions")).append("\n");
        return sb.toString();
    }

    private String resolveMode(Long userId, boolean aiParsedOk) {
        if (!aiParsedOk) return "OFFLINE_RULE";
        try {
            Map<String, Object> st = aiService.status(userId);
            if (st != null) {
                Object lastReal = st.get("lastCallReal");
                if (lastReal instanceof Boolean) return (Boolean) lastReal ? "LLM" : "OFFLINE_RULE";
            }
        } catch (Exception ignored) {
        }
        String key = null;
        try { key = aiService.getUserApiKey(userId); } catch (Exception ignored) {}
        return (key != null && !key.trim().isEmpty()) ? "LLM" : "OFFLINE_RULE";
    }

    private void savePlan(Long userId, String planType, Map<String, Object> plan, String contextSummary, String mode) {
        // 课设要求：保留历史版本，绝不删除旧规划。同一 planType 下 version 递增追加。
        List<AiPlanDoc> existing = safeFindHistoryPlans(userId, planType);
        int maxV = 0;
        for (AiPlanDoc d : existing) {
            if (d.getVersion() != null && d.getVersion() > maxV) maxV = d.getVersion();
        }
        AiPlanDoc doc = new AiPlanDoc();
        doc.setUserId(userId);
        doc.setPlanType(planType);
        doc.setVersion(maxV + 1);
        doc.setMode(mode);
        doc.setContextSummary(contextSummary);
        doc.setContent(MongoMaps.sanitize(plan));
        doc.setStartDate(LocalDate.now());
        if ("WEEK".equals(planType)) doc.setEndDate(LocalDate.now().plusDays(7));
        else if ("MONTH".equals(planType)) doc.setEndDate(LocalDate.now().plusMonths(1));
        else doc.setEndDate(LocalDate.now().plusYears(4));
        doc.setStatus("ACTIVE");
        LocalDateTime now = LocalDateTime.now();
        doc.setCreatedAt(now);
        doc.setUpdatedAt(now);
        Map<String, Object> initLog = new LinkedHashMap<>();
        initLog.put("time", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        initLog.put("action", "GENERATE");
        initLog.put("detail", "生成第 " + (maxV + 1) + " 版（mode=" + mode + "）");
        doc.setModifyHistory(new ArrayList<>(Arrays.asList(initLog)));
        aiPlanRepository.save(doc);
    }

    private String buildSystemPrompt() {
        return "你是一名大学生成长规划专家。请根据学生信息生成大学四年成长规划。\n" +
               "严格输出JSON格式：\n" +
               "{\n" +
               "  \"overview\": \"总体概述(30字)\",\n" +
               "  \"freshman\": { \"theme\": \"大一主题\", \"goals\": [\"目标1\"], \"courses\": [\"课程1\"], \"skills\": [\"技能1\"], \"competitions\": [\"比赛1\"], \"tips\": \"建议\" },\n" +
               "  \"sophomore\": { \"theme\": \"大二主题\", \"goals\": [], \"courses\": [], \"skills\": [], \"competitions\": [], \"tips\": \"\" },\n" +
               "  \"junior\": { \"theme\": \"大三主题\", \"goals\": [], \"courses\": [], \"skills\": [], \"competitions\": [], \"tips\": \"\" },\n" +
               "  \"senior\": { \"theme\": \"大四主题\", \"goals\": [], \"courses\": [], \"skills\": [], \"competitions\": [], \"tips\": \"\" },\n" +
               "  \"risks\": [\"风险提醒1\",\"风险提醒2\"],\n" +
               "  \"certificates\": [\"推荐证书1\",\"推荐证书2\"]\n" +
               "}\n" +
               "根据学生当前年级，已完成年份标记为completed。结合学生的职业目标(就业/考研/保研/考公)给出具体建议。";
    }

    private String buildTypedSystemPrompt(String planType) {
        String scope = "一周（按第1~2天/第3~4天/第5~6天/第7天复盘拆分）";
        if ("MONTH".equals(planType)) scope = "一个月（按第1~4周拆分）";
        else if ("WEAK".equals(planType)) scope = "薄弱知识点专项提升（按薄弱课程或核心薄弱模块拆分为3~4个专项）";
        else if ("COMPETITION".equals(planType)) scope = "竞赛备赛准备（按组队报名/核心考点突破/真题模拟/冲刺打磨4阶段拆分）";

        return "你是一名大学生学习规划专家。请根据学生的专业背景、TiDB 真实学习行为数据与 MongoDB 历史规划/执行反馈，生成" + scope + "的学习计划。\n" +
            "必须体现动态调整：根据近7天打卡完成率决定加量还是减量，针对进度<60%的薄弱课程重点安排，并回应上次执行反馈。\n" +
            "严格只输出 JSON，格式如下：\n" +
            "{\n" +
            "  \"overview\": \"本计划核心思路概述（50字内）\",\n" +
            "  \"sections\": [\n" +
            "    { \"title\": \"阶段/时间段名称\", \"theme\": \"本阶段主题\", \"goals\": [\"目标1\"], \"tasks\": [\"具体任务1\",\"具体任务2\"], \"resources\": [\"课程/资料1\"], \"tips\": \"执行提示\" }\n" +
            "  ],\n" +
            "  \"adjustments\": [\"相对上一版的动态调整说明1\"],\n" +
            "  \"risks\": [\"执行风险提醒1\"]\n" +
            "}";
    }

    private String buildUserMessage(StudentProfile p, User u) {
        StringBuilder sb = new StringBuilder();
        sb.append("学生信息：\n");
        sb.append("昵称：").append(u.getNickname()).append("\n");
        sb.append("学校：").append(p.getSchool()).append("\n");
        sb.append("专业：").append(resolveMajorName(p.getMajorId())).append("\n");
        sb.append("年级：").append(p.getGrade()).append("\n");
        sb.append("成绩：").append(p.getGpa()).append("\n");
        if (p.getSkillAssessment() != null && !p.getSkillAssessment().trim().isEmpty()) {
            sb.append("说明：该生为").append(resolveMajorName(p.getMajorId()))
              .append("专业，非计算机方向，请按该专业的特点给出规划。\n");
        } else {
            sb.append("编程基础：").append(p.getProgrammingLevel()).append("\n");
        }
        sb.append("英语水平：").append(p.getEnglishLevel()).append("\n");
        sb.append("兴趣：").append(p.getInterests()).append("\n");
        sb.append("职业目标：").append(p.getCareerGoal()).append("\n");
        return sb.toString();
    }

    private String extractJson(String text) {
        if (text == null) return "{}";
        int s = text.indexOf("{"), e = text.lastIndexOf("}");
        return (s >= 0 && e > s) ? text.substring(s, e + 1) : "{}";
    }

    private String resolveMajorName(Long majorId) {
        if (majorId == null) return "未填写";
        try {
            Major major = majorMapper.selectById(majorId);
            return major == null ? "未填写" : major.getName();
        } catch (Exception e) {
            return "未填写";
        }
    }

    private Map<String, Object> buildTypedFallbackPlan(StudentProfile p, String planType,
                                                        Map<String, Object> facts, Map<String, Object> adjustment,
                                                        List<AiPlanDoc> historyPlans) {
        if ("FOUR_YEAR".equals(planType)) return buildFallbackPlan(p);

        MajorDirection direction = MajorDirection.resolve(resolveMajorName(p.getMajorId()));
        MajorDirection.YearPlan[] years = direction.years();
        String majorName = resolveMajorName(p.getMajorId());
        List<String> adjustments = (List<String>) adjustment.get("actions");

        List<String> weakNames = new ArrayList<>();
        Object wc = facts.get("weakCourses");
        if (wc instanceof List) {
            for (Object o : (List<?>) wc) {
                if (o instanceof Map && ((Map<?, ?>) o).get("course_name") != null) {
                    weakNames.add(String.valueOf(((Map<?, ?>) o).get("course_name")));
                }
            }
        }

        List<Map<String, Object>> sections = new ArrayList<>();
        if ("WEEK".equals(planType)) {
            String[] titles = {"第 1~2 天", "第 3~4 天", "第 5~6 天", "第 7 天（复盘日）"};
            String[] themes = {"薄弱点优先攻坚", "核心课程推进", "练习与项目实战", "测验自测与下周调整"};
            for (int i = 0; i < titles.length; i++) {
                List<String> tasks = new ArrayList<>();
                tasks.add("完成 1 次平台学习打卡并记录学习时长（45 分钟以上）");
                if (i == 0 && !weakNames.isEmpty()) tasks.add("专项复习薄弱课程：" + weakNames.get(0));
                else tasks.add("推进「" + years[Math.min(i, 3)].courses.get(0) + "」核心章节学习");
                tasks.add(i == 3 ? "复盘本周计划完成率并提交执行反馈" : "完成配套习题 15 题并整理错题");
                sections.add(section(titles[i], themes[i], Arrays.asList("当日任务闭环完成"), tasks,
                    Arrays.asList("专业课程章节", "B站课堂配套视频"), "若当天未完成，次日先补卡再开启新内容"));
            }
        } else if ("MONTH".equals(planType)) {
            String[] titles = {"第 1 周 · 查漏补缺", "第 2 周 · 核心强化", "第 3 周 · 实战应用", "第 4 周 · 综合测评"};
            for (int i = 0; i < 4; i++) {
                List<String> tasks = new ArrayList<>();
                tasks.add(i == 0 && !weakNames.isEmpty() ? "集中攻克薄弱课程：" + weakNames.get(0) : "系统学习「" + years[Math.min(i, 3)].theme + "」相关核心模块");
                tasks.add("完成 1 个小项目/章节作品并上传至成长档案");
                tasks.add("每周至少打卡 5 天，月末复盘完成率");
                sections.add(section(titles[i], "月度阶段目标 " + (i + 1), Arrays.asList("完成本阶段里程碑目标"), tasks,
                    years[Math.min(i, 3)].courses, "结合周计划执行反馈滚动调整下周强度"));
            }
        } else if ("WEAK".equals(planType)) {
            List<String> pool = weakNames.isEmpty() ? years[1].courses : weakNames;
            for (int i = 0; i < Math.min(4, pool.size()); i++) {
                sections.add(section("薄弱专项 " + (i + 1) + "：" + pool.get(i), "概念重构 → 例题精练 → 变式自测",
                    Arrays.asList("掌握核心概念与典型题型", "章节测试正确率达到 80% 以上"),
                    Arrays.asList("重读教材/课件核心概念并绘制思维导图", "精做 20 道基础与变式例题", "整理错题本并在 AI 助手中追问不懂的知识点"),
                    Arrays.asList(pool.get(i) + " 课程章节", "专业核心题库"), "优先在精力最好的上午时段学习该薄弱点"));
            }
        } else { // COMPETITION
            List<String> compNames = new ArrayList<>();
            Object comps = facts.get("activeCompetitions");
            if (comps instanceof List) {
                for (Object o : (List<?>) comps) {
                    if (o instanceof Map) compNames.add(String.valueOf(((Map<?, ?>) o).get("name")));
                }
            }
            String targetComp = compNames.isEmpty() ? "专业相关学科竞赛" : compNames.get(0);
            sections.add(section("阶段 1 · 报名与组队", "锁定赛道：" + targetComp,
                Arrays.asList("确认报名时间与赛题规则", "完成组队与分工"),
                Arrays.asList("核对竞赛中心官方报名链接与截止时间", "明确个人负责模块（算法/建模/论文/答辩）"), compNames, "优先选择 1 项与专业方向高度匹配的竞赛，避免贪多"));
            sections.add(section("阶段 2 · 核心考点突破", "知识体系搭建",
                Arrays.asList("覆盖 70% 核心考点"), Arrays.asList("系统刷基础题型与历年真题分类汇编", "整理常用模板与工具链"), years[2].courses, "结合薄弱课程同步补强基础理论"));
            sections.add(section("阶段 3 · 真题模拟", "限时全真模拟",
                Arrays.asList("完成至少 3 套完整模拟卷/往届赛题"), Arrays.asList("按正式比赛时长限时训练", "赛后逐题复盘失分原因"), Arrays.asList("往届真题", "模拟评测平台"), "把模拟成绩波动控制在 15% 以内"));
            sections.add(section("阶段 4 · 冲刺打磨", "查漏补缺与作品/答卷精修",
                Arrays.asList("形成稳定得分策略"), Arrays.asList("重点复盘高频错题", "打磨项目文档与答辩演示材料"), Arrays.asList("错题本", "答辩演示文稿"), "考前一周不再大量学习新知识点，以稳为主"));
        }

        // 吸收 MongoDB 历史执行反馈：无 LLM Key 的离线规则模式下同样形成「反馈 -> 调整 -> 新版本差异」闭环
        String prevFeedback = null;
        Integer prevRate = null;
        if (historyPlans != null) {
            for (AiPlanDoc hp : historyPlans) {
                if (hp.getFeedback() != null && !hp.getFeedback().trim().isEmpty()) {
                    prevFeedback = hp.getFeedback().trim();
                    prevRate = hp.getExecutionRate();
                    break;
                }
            }
        }
        if (prevFeedback != null) {
            String shortFb = prevFeedback.length() > 32 ? prevFeedback.substring(0, 32) + "…" : prevFeedback;
            String fbTask = "针对上版执行反馈（完成度 " + (prevRate == null ? "-" : prevRate) + "%：「" + shortFb + "」）优先补齐未完成项并下调新增任务量";
            if (!sections.isEmpty()) {
                Map<String, Object> s0 = sections.get(0);
                List<String> tasks = new ArrayList<>();
                tasks.add(fbTask);
                Object oldTasks = s0.get("tasks");
                if (oldTasks instanceof List) tasks.addAll((List<String>) oldTasks);
                s0.put("tasks", tasks);
            }
        }

        String fbNote = prevFeedback != null ? "已吸收上一版执行反馈进行动态修正" : "首版基线计划";
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("overview", "基于「" + majorName + "」专业方向与 TiDB 真实学习行为生成的"
            + planTypeLabel(planType) + "（" + fbNote + "；离线规则兜底模式：配置大模型 Key 后由 LLM 个性化生成，动态调整策略与版本对比照常可用）。");
        plan.put("planType", planType);
        plan.put("sections", sections);
        plan.put("adjustments", adjustments);
        plan.put("risks", Arrays.asList("任务安排过满导致完成率进一步下降", "只学新内容而忽视薄弱知识点错题复盘", "缺少打卡反馈导致后续调整依据不足"));
        return plan;
    }

    private Map<String, Object> section(String title, String theme, List<String> goals, List<String> tasks,
                                        List<String> resources, String tips) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("theme", theme);
        m.put("goals", goals);
        m.put("tasks", tasks);
        m.put("resources", resources);
        m.put("tips", tips);
        return m;
    }

    private static String planTypeLabel(String pt) {
        switch (pt) {
            case "WEEK": return "本周学习计划";
            case "MONTH": return "本月学习计划";
            case "WEAK": return "薄弱知识点提升计划";
            case "COMPETITION": return "竞赛准备计划";
            default: return "大学四年规划";
        }
    }

    /** 递归提取规划正文中的目标/任务/课程/技能/竞赛条目集合，供版本对比去重比对 */
    static Set<String> collectPlanItems(Map<String, Object> content) {
        Set<String> out = new TreeSet<>();
        if (content == null) return out;
        collectInto(content, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void collectInto(Object node, Set<String> out) {
        if (node instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) node;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                if ("goals".equals(k) || "tasks".equals(k) || "courses".equals(k)
                        || "skills".equals(k) || "competitions".equals(k) || "theme".equals(k)) {
                    if (v instanceof List) {
                        for (Object x : (List<?>) v) if (x != null) out.add(String.valueOf(x).trim());
                    } else if (v instanceof String) {
                        out.add(((String) v).trim());
                    }
                } else if (v instanceof Map || v instanceof List) {
                    collectInto(v, out);
                }
            }
        } else if (node instanceof List) {
            for (Object item : (List<?>) node) collectInto(item, out);
        }
    }

    /** 返回 to 相对 from 的新增条目（added）与 from 被移除条目（removed） */
    static Map<String, List<String>> diffPlanItems(Map<String, Object> fromContent, Map<String, Object> toContent) {
        Set<String> a = collectPlanItems(fromContent);
        Set<String> b = collectPlanItems(toContent);
        List<String> added = new ArrayList<>();
        for (String s : b) if (!a.contains(s)) added.add(s);
        List<String> removed = new ArrayList<>();
        for (String s : a) if (!b.contains(s)) removed.add(s);
        Map<String, List<String>> out = new LinkedHashMap<>();
        out.put("added", added);
        out.put("removed", removed);
        return out;
    }

    private Map<String, Object> buildFallbackPlan(StudentProfile p) {
        MajorDirection direction = MajorDirection.resolve(resolveMajorName(p.getMajorId()));
        MajorDirection.YearPlan[] years = direction.years();
        String career = (p.getCareerGoal() == null || p.getCareerGoal().isEmpty()) ? "就业" : p.getCareerGoal();

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("overview", "这是为你（" + direction.label() + " · " + p.getGrade() + " · 目标" + career
            + "）生成的规划框架。在「API 设置」中配置 Key 后，AI 会结合你的具体基础给出更贴合的版本。");

        plan.put("freshman", toYearMap(years[0]));
        plan.put("sophomore", toYearMap(years[1]));
        plan.put("junior", toYearMap(years[2], careerGoals(career, true)));
        plan.put("senior", toYearMap(years[3], careerGoals(career, false)));
        plan.put("risks", direction.risks());
        plan.put("certificates", direction.certificates());
        return plan;
    }

    private List<String> careerGoals(String career, boolean junior) {
        if ("考研".equals(career) || "保研".equals(career)) {
            return junior ? Arrays.asList("确定目标院校与导师", "开始系统复习") : Arrays.asList("完成考研 / 保研", "准备复试");
        }
        if ("考公".equals(career)) {
            return junior ? Arrays.asList("开始行测与申论学习") : Arrays.asList("参加国考 / 省考");
        }
        if ("创业".equals(career)) {
            return junior ? Arrays.asList("验证商业想法，做小范围尝试") : Arrays.asList("推进项目落地");
        }
        return junior ? Arrays.asList("争取一份对口实习", "提前准备秋招") : Arrays.asList("完成秋招签约");
    }

    private Map<String, Object> toYearMap(MajorDirection.YearPlan year) {
        return toYearMap(year, Collections.<String>emptyList());
    }

    private Map<String, Object> toYearMap(MajorDirection.YearPlan year, List<String> extraGoals) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("theme", year.theme);
        List<String> goals = new ArrayList<>(year.goals);
        goals.addAll(extraGoals);
        map.put("goals", goals);
        map.put("courses", year.courses);
        map.put("skills", year.skills);
        map.put("competitions", year.competitions);
        map.put("tips", year.tips);
        return map;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0L;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
