package com.zhitu.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zhitu.ai.AIService;
import com.zhitu.entity.Major;
import com.zhitu.entity.StudentProfile;
import com.zhitu.entity.User;
import com.zhitu.mapper.MajorMapper;
import com.zhitu.mapper.StudentProfileMapper;
import com.zhitu.mapper.UserMapper;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 学生成长档案跨库关联分析服务（功能四）。
 *
 * TiDB：学生基本信息(student_profile/user/major)、课程进度与学习时长(learning_record)、
 *       学习打卡与计划完成(study_plan)、学习行为统计(learning_behavior_event)、
 *       竞赛/项目/证书/实习/获奖记录(growth_record)。
 * MongoDB：AI 成长总结与简历项目描述(resume)、执行反馈与计划要点(ai_plan)、对话学习心得(chat_message)；
 *          成长档案快照按版本追加写入 growth_archive 集合（绝不删除旧版本）。
 */
@Service
public class GrowthCrossDbService {

    /** 批量造数脚本生成的模板流水特征：个人成果统计只保留学生本人录入（非模板描述）的记录 */
    private static final String PERSONAL_COND = "(description IS NULL OR (description NOT LIKE '参与%完成主要任务并通过验收%' AND description NOT LIKE '【第%份复盘】%'))";
    private static final List<String> RADAR_DIMS = Arrays.asList("学业基础", "学习投入", "计划执行", "竞赛实践", "证书技能", "成长活跃");
    private static final Map<String, String> FORMULAS = new LinkedHashMap<>();
    static {
        FORMULAS.put("学业基础", "GPA/4.0*100；有 learning_record 课程平均进度时按 7:3 加权，无课程记录时不混入行为占比");
        FORMULAS.put("学习投入", "min(100, round(25 + 近30天学习行为时长(分钟)/120))，30天窗口锚定该生最新行为时间");
        FORMULAS.put("计划执行", "study_plan 全部任务完成率 = SUM(is_completed)/COUNT(*) * 100");
        FORMULAS.put("竞赛实践", "min(100, 个人竞赛记录数*25 + 个人项目经历数*15)（仅计本人录入成果，不含批量模板流水）");
        FORMULAS.put("证书技能", "min(100, 个人证书记录数*25 + 编程/专业基础自评映射分)（仅计本人录入证书）");
        FORMULAS.put("成长活跃", "近 30 天有学习行为的去重天数 / 30 * 100（窗口终点为该生最新行为时间）");
    }

    private final JdbcTemplate jdbcTemplate;
    private final MongoTemplate mongoTemplate;
    private final StudentProfileMapper profileMapper;
    private final UserMapper userMapper;
    private final MajorMapper majorMapper;
    private final AIService aiService;

    public GrowthCrossDbService(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate,
                                StudentProfileMapper profileMapper, UserMapper userMapper,
                                MajorMapper majorMapper, AIService aiService) {
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
        this.profileMapper = profileMapper;
        this.userMapper = userMapper;
        this.majorMapper = majorMapper;
        this.aiService = aiService;
    }

    /** 实时跨库汇总（不写快照，供页面打开即看真实跨库数据） */
    public Map<String, Object> buildCrossSummary(Long userId) {
        StudentProfile profile = profileMapper.selectOne(
            new LambdaQueryWrapper<StudentProfile>().eq(StudentProfile::getUserId, userId));
        User user = userMapper.selectById(userId);
        String majorName = resolveMajorName(profile != null ? profile.getMajorId() : null);

        Map<String, Object> student = new LinkedHashMap<>();
        student.put("userId", userId);
        student.put("name", user != null && user.getNickname() != null ? user.getNickname() : ("学生" + userId));
        student.put("school", profile != null ? profile.getSchool() : "");
        student.put("majorName", majorName);
        student.put("grade", profile != null ? profile.getGrade() : "");
        student.put("gpa", profile != null ? profile.getGpa() : "");
        student.put("careerGoal", profile != null ? profile.getCareerGoal() : "");

        // ---- 1. TiDB 课程进度与学习记录 ----
        long courseCount = 0, completedCourses = 0, totalStudyMinutes = 0;
        double avgProgress = 0;
        boolean fromLearningRecord = false;
        List<Map<String, Object>> courseBuckets = new ArrayList<>();
        String courseBasis = "TiDB learning_record 课程学习记录";
        try {
            Map<String, Object> lr = jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS cnt, COALESCE(SUM(CASE WHEN status='COMPLETED' THEN 1 ELSE 0 END),0) AS done, " +
                "COALESCE(ROUND(AVG(progress),1),0) AS avg_p, COALESCE(SUM(study_minutes),0) AS mins FROM learning_record WHERE user_id = ?", userId);
            courseCount = num(lr.get("cnt"));
            completedCourses = num(lr.get("done"));
            avgProgress = numD(lr.get("avg_p"));
            totalStudyMinutes = num(lr.get("mins"));
        } catch (Exception ignored) {}

        if (courseCount > 0) {
            fromLearningRecord = true;
            try {
                courseBuckets.add(bucket("已完成", num(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM learning_record WHERE user_id = ? AND status='COMPLETED'", Long.class, userId))));
                courseBuckets.add(bucket("进行中(<60%)", num(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM learning_record WHERE user_id = ? AND status<>'COMPLETED' AND progress < 60", Long.class, userId))));
                courseBuckets.add(bucket("接近完成(60-99%)", num(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM learning_record WHERE user_id = ? AND status<>'COMPLETED' AND progress >= 60", Long.class, userId))));
            } catch (Exception ignored) {}
        } else {
            // 兼容纯行为数据用户：用 learning_behavior_event 的课程学习/计划完成/测验提交事件统计课程学习完成情况
            try {
                Map<String, Object> bc = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS total, " +
                    "COALESCE(SUM(CASE WHEN event_type='COURSE_STUDY' THEN 1 ELSE 0 END),0) AS study, " +
                    "COALESCE(SUM(CASE WHEN event_type='PLAN_COMPLETE' THEN 1 ELSE 0 END),0) AS plan_done, " +
                    "COALESCE(SUM(CASE WHEN event_type='QUIZ_SUBMIT' THEN 1 ELSE 0 END),0) AS quiz " +
                    "FROM learning_behavior_event WHERE user_id = ?", userId);
                courseCount = num(bc.get("total"));
                completedCourses = num(bc.get("plan_done"));
                avgProgress = courseCount == 0 ? 0 : round1(completedCourses * 100.0 / courseCount);
                courseBuckets.add(bucket("课程学习事件", num(bc.get("study"))));
                courseBuckets.add(bucket("计划完成事件", num(bc.get("plan_done"))));
                courseBuckets.add(bucket("测验提交事件", num(bc.get("quiz"))));
                courseBasis = "TiDB learning_behavior_event 课程学习/计划完成/测验提交事件分布（该生未录入 learning_record）";
            } catch (Exception ignored) {}
        }

        // ---- 2. TiDB 打卡、学习行为与竞赛/证书/项目 ----
        long planTotal = 0, planDone = 0;
        try {
            Map<String, Object> sp = jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS t, COALESCE(SUM(is_completed),0) AS d FROM study_plan WHERE user_id = ?", userId);
            planTotal = num(sp.get("t"));
            planDone = num(sp.get("d"));
        } catch (Exception ignored) {}
        double planRate = planTotal == 0 ? 0 : round1(planDone * 100.0 / planTotal);

        long studySec30d = 0, events30d = 0, activeDays30d = 0;
        String activityWindowEnd = "";
        try {
            Object maxT = jdbcTemplate.queryForObject(
                "SELECT MAX(event_time) FROM learning_behavior_event WHERE user_id = ? AND event_time<=NOW()", Object.class, userId);
            if (maxT != null) {
                java.sql.Timestamp anchor;
                if (maxT instanceof java.sql.Timestamp) anchor = (java.sql.Timestamp) maxT;
                else if (maxT instanceof java.time.LocalDateTime) anchor = java.sql.Timestamp.valueOf((java.time.LocalDateTime) maxT);
                else anchor = java.sql.Timestamp.valueOf(String.valueOf(maxT));
                java.sql.Timestamp nowTs = new java.sql.Timestamp(System.currentTimeMillis());
                if (nowTs.before(anchor)) anchor = nowTs;
                activityWindowEnd = new SimpleDateFormat("yyyy-MM-dd").format(anchor);
                Map<String, Object> ev = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS cnt, COALESCE(SUM(duration),0) AS sec, COUNT(DISTINCT DATE(event_time)) AS days " +
                    "FROM learning_behavior_event WHERE user_id = ? AND event_time >= DATE_SUB(DATE(?), INTERVAL 29 DAY) AND event_time <= ?", userId, anchor, anchor);
                events30d = num(ev.get("cnt"));
                studySec30d = num(jdbcTemplate.queryForObject(StudyTime.total(StudyTime.recent(30)),Long.class,userId,userId));
                activeDays30d = num(ev.get("days"));
            }
        } catch (Exception ignored) {}

        Map<String, Long> typeCounts = new LinkedHashMap<>();
        Map<String, Long> rawTypeCounts = new LinkedHashMap<>();
        for (String t : Arrays.asList("COMPETITION", "PROJECT", "CERTIFICATE", "INTERNSHIP", "HONOR", "AWARD")) {
            typeCounts.put(t, 0L);
            rawTypeCounts.put(t, 0L);
        }
        List<Map<String, Object>> recordsByType = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT record_type, COUNT(*) AS cnt FROM growth_record WHERE user_id = ? AND " + PERSONAL_COND + " GROUP BY record_type", userId)) {
                if (typeCounts.containsKey(String.valueOf(r.get("record_type")))) {
                    typeCounts.put(String.valueOf(r.get("record_type")), num(r.get("cnt")));
                }
            }
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT record_type, COUNT(*) AS cnt FROM growth_record WHERE user_id = ? GROUP BY record_type", userId)) {
                if (rawTypeCounts.containsKey(String.valueOf(r.get("record_type")))) {
                    rawTypeCounts.put(String.valueOf(r.get("record_type")), num(r.get("cnt")));
                }
            }
            recordsByType = jdbcTemplate.queryForList(
                "SELECT record_type, LEFT(title, 80) AS title, LEFT(description, 80) AS description, DATE_FORMAT(record_date, '%Y-%m-%d') AS record_date " +
                "FROM growth_record WHERE user_id = ? AND " + PERSONAL_COND + " ORDER BY record_date DESC, id DESC LIMIT 60", userId);
        } catch (Exception ignored) {}

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("courseCount", courseCount);
        stats.put("completedCourses", completedCourses);
        stats.put("avgProgress", avgProgress);
        stats.put("totalStudyMinutes", totalStudyMinutes);
        stats.put("planTotal", planTotal);
        stats.put("planCompleted", planDone);
        stats.put("planCompletionRate", planRate);
        stats.put("events30d", events30d);
        stats.put("studyHours30d", round1(studySec30d / 3600.0));
        stats.put("activeDays30d", activeDays30d);
        stats.put("activityWindowEnd", activityWindowEnd);
        stats.put("activityBasis", "近30天窗口终点锚定该生最新行为日期 " + (activityWindowEnd.isEmpty() ? "N/A" : activityWindowEnd) + "（离线数据时间与当前时钟存在时间差）");
        long compCount = typeCounts.get("COMPETITION");
        stats.put("competitionCount", compCount);
        stats.put("projectCount", typeCounts.get("PROJECT"));
        stats.put("certificateCount", typeCounts.get("CERTIFICATE"));
        stats.put("internshipCount", typeCounts.get("INTERNSHIP"));
        stats.put("honorCount", typeCounts.get("HONOR") + typeCounts.get("AWARD"));
        long growthTotal = 0, rawGrowthTotal = 0;
        for (Long v : typeCounts.values()) growthTotal += v;
        for (Long v : rawTypeCounts.values()) rawGrowthTotal += v;
        stats.put("growthTotal", growthTotal);
        stats.put("rawGrowthTotal", rawGrowthTotal);
        stats.put("rawCompetitionCount", rawTypeCounts.get("COMPETITION"));
        stats.put("personalBasis", "个人成果口径：仅统计学生本人录入记录（剔除批量生成的模板流水）；TiDB 该生含批量流水原始记录共 " + rawGrowthTotal + " 条");

        List<Map<String, Object>> compList = new ArrayList<>();
        List<Map<String, Object>> projList = new ArrayList<>();
        List<Map<String, Object>> certList = new ArrayList<>();
        for (Map<String, Object> r : recordsByType) {
            Map<String, Object> clean = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : r.entrySet()) clean.put(e.getKey(), e.getValue() == null ? "" : String.valueOf(e.getValue()));
            String rt = String.valueOf(r.get("record_type"));
            if ("COMPETITION".equals(rt) && compList.size() < 8) compList.add(clean);
            if ("PROJECT".equals(rt) && projList.size() < 8) projList.add(clean);
            if ("CERTIFICATE".equals(rt) && certList.size() < 8) certList.add(clean);
        }
        stats.put("competitionList", compList);
        stats.put("projectList", projList);
        stats.put("certificateList", certList);

        // ---- 3. 5 张图表的真实数据序列 ----
        List<Map<String, Object>> studyTrend = new ArrayList<>();
        try {
            List<Map<String, Object>> rawTrend = jdbcTemplate.queryForList(
                "SELECT DATE_FORMAT(event_time, '%Y-%m') AS month, ROUND(SUM(seconds_used)/3600.0, 1) AS hours " +
                "FROM (" + StudyTime.contributions(" WHERE user_id = ? AND event_time<=NOW()") + ") effective GROUP BY month ORDER BY month DESC LIMIT 6", userId);
            Collections.reverse(rawTrend);
            for (Map<String, Object> r : rawTrend) {
                Map<String, Object> clean = new LinkedHashMap<>();
                clean.put("month", String.valueOf(r.get("month")));
                clean.put("hours", round1(numD(r.get("hours"))));
                studyTrend.add(clean);
            }
        } catch (Exception ignored) {}

        List<Map<String, Object>> compStats = new ArrayList<>();
        compStats.add(bucket("竞赛经历", compCount));
        compStats.add(bucket("项目经历", typeCounts.get("PROJECT")));
        compStats.add(bucket("证书", typeCounts.get("CERTIFICATE")));
        compStats.add(bucket("实习", typeCounts.get("INTERNSHIP")));
        compStats.add(bucket("获奖荣誉", stats.get("honorCount") instanceof Long ? ((Long) stats.get("honorCount")).longValue() : 0L));

        List<Map<String, Object>> growthProgress = new ArrayList<>();
        String growthBasis = "TiDB learning_behavior_event 近 6 个数据月份学习行为累计次数（按月累加）";
        try {
            long cum = 0;
            for (Map<String, Object> m : studyTrend) {
                Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM learning_behavior_event WHERE user_id = ? AND DATE_FORMAT(event_time,'%Y-%m') = ?",
                    Integer.class, userId, m.get("month"));
                cum += cnt != null ? cnt.intValue() : 0;
                growthProgress.add(bucket(String.valueOf(m.get("month")), cum));
            }
        } catch (Exception ignored) {}

        Map<String, Object> charts = new LinkedHashMap<>();
        charts.put("studyTrend", studyTrend);
        charts.put("compStats", compStats);
        charts.put("courseCompletion", courseBuckets);
        charts.put("courseBasis", courseBasis);
        charts.put("growthProgress", growthProgress);
        charts.put("growthBasis", growthBasis);

        // ---- 4. MongoDB 成长总结/项目描述/执行反馈心得/对话上下文 ----
        Map<String, Object> mongoSources = readMongoSources(userId);

        // ---- 5. 能力六维雷达分 ----
        String programmingLevel = profile != null ? profile.getProgrammingLevel() : null;
        double gpaScore = parseGpaScore(profile != null ? profile.getGpa() : null);
        Map<String, Double> scores = computeAbilityScores(
            gpaScore, fromLearningRecord ? avgProgress : 0.0, studySec30d / 60.0, planRate, compCount,
            (Long) stats.get("projectCount"), (Long) stats.get("certificateCount"), activeDays30d, programmingLevel);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("student", student);
        out.put("stats", stats);
        out.put("abilityScores", scores);
        out.put("abilityFormulas", FORMULAS);
        out.put("abilityOrder", RADAR_DIMS);
        out.put("charts", charts);
        out.put("mongoSources", mongoSources);
        out.put("courseAnalysis", String.format("统计口径：%s；课程相关样本/记录 %d 条，已完成/计划完成 %d 项，整体进度/完成占比 %.1f%%。",
            courseBasis, courseCount, completedCourses, avgProgress));
        out.put("contextSummary", "TiDB（student_profile/user/major/learning_record/study_plan/learning_behavior_event/growth_record） + MongoDB（resume/ai_plan/chat_message）跨库融合");
        return out;
    }

    /** 生成跨库成长档案快照：AI 个人能力总结 + 写入 Mongo growth_archive 新版本 */
    public Map<String, Object> generateSnapshot(Long userId) {
        Map<String, Object> summary = buildCrossSummary(userId);
        Map<String, Object> mongoSources = (Map<String, Object>) summary.get("mongoSources");
        Map<String, Object> stats = (Map<String, Object>) summary.get("stats");
        Map<String, Object> student = (Map<String, Object>) summary.get("student");

        String summaryText;
        String mode = "OFFLINE_RULE";
        try {
            String sys = "你是大学生成长档案分析专家。请根据学生跨库聚合的真实学习数据与历史总结，写一段 120~180 字的中文个人能力总结（summary），" +
                "要求客观指出学业、执行力、竞赛项目方面的优势与短板，严格输出 JSON：{\"summary\":\"...\"}";
            StringBuilder msg = new StringBuilder();
            msg.append("学生：").append(student.get("name")).append("，专业：").append(student.get("majorName"))
               .append("，年级：").append(student.get("grade")).append("，GPA：").append(student.get("gpa")).append("\n");
            msg.append("TiDB 统计：课程数=").append(stats.get("courseCount")).append("，平均进度=").append(stats.get("avgProgress"))
               .append("%，计划完成率=").append(stats.get("planCompletionRate")).append("%，近30天学习行为=").append(stats.get("events30d"))
               .append(" 次、时长 ").append(stats.get("studyHours30d")).append(" 小时，竞赛 ").append(stats.get("competitionCount"))
               .append(" 项、项目 ").append(stats.get("projectCount")).append(" 项、证书 ").append(stats.get("certificateCount")).append(" 个\n");
            msg.append("Mongo 历史简历总结：").append(mongoSources.get("resumeSummary")).append("\n");
            msg.append("Mongo 执行反馈心得：").append(mongoSources.get("planFeedbackSamples")).append("\n");
            String resp = aiService.chatForUser(userId, sys, msg.toString());
            int s = resp.indexOf("{"), e = resp.lastIndexOf("}");
            if (s >= 0 && e > s) {
                Map<String, Object> parsed = new com.fasterxml.jackson.databind.ObjectMapper().readValue(resp.substring(s, e + 1), Map.class);
                Object sumObj = parsed.get("summary");
                if (sumObj != null && sumObj.toString().length() >= 20) {
                    summaryText = sumObj.toString();
                    mode = "LLM";
                } else {
                    summaryText = buildRuleSummary(student, stats, mongoSources);
                }
            } else {
                summaryText = buildRuleSummary(student, stats, mongoSources);
            }
        } catch (Exception e) {
            summaryText = buildRuleSummary(student, stats, mongoSources);
        }

        int nextVersion = nextVersion(userId);
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
        summary.put("version", nextVersion);
        summary.put("createdAt", now);
        summary.put("mode", mode);
        summary.put("summary", summaryText);

        Document doc = new Document();
        doc.put("userId", userId);
        doc.put("version", nextVersion);
        doc.put("mode", mode);
        doc.put("summary", summaryText);
        doc.put("createdAt", now);
        doc.put("payload", new Document(summary));
        ensureArchiveIndex();
        mongoTemplate.getDb().getCollection("growth_archive").insertOne(doc);
        return summary;
    }

    public List<Map<String, Object>> getVersions(Long userId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Document d : mongoTemplate.getDb().getCollection("growth_archive")
                .find(new Document("userId", userId)).sort(new Document("version", -1)).limit(50)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", d.get("version"));
            m.put("mode", d.get("mode"));
            m.put("createdAt", d.get("createdAt"));
            m.put("summary", d.get("summary"));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> getVersion(Long userId, Integer version) {
        Document d = mongoTemplate.getDb().getCollection("growth_archive")
            .find(new Document("userId", userId).append("version", version)).first();
        if (d == null) return null;
        Document payload = (Document) d.get("payload");
        if (payload == null) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : payload.keySet()) out.put(k, payload.get(k));
        out.put("version", d.get("version"));
        out.put("createdAt", d.get("createdAt"));
        out.put("mode", d.get("mode"));
        out.put("summary", d.get("summary"));
        return out;
    }

    public Map<String, Object> compareVersions(Long userId, Integer fromVersion, Integer toVersion) {
        Map<String, Object> from = getVersion(userId, fromVersion);
        Map<String, Object> to = getVersion(userId, toVersion);
        if (from == null || to == null) throw new IllegalArgumentException("对比的成长档案版本不存在");
        Map<String, Object> fromScores = (Map<String, Object>) from.get("abilityScores");
        Map<String, Object> toScores = (Map<String, Object>) to.get("abilityScores");
        List<Map<String, Object>> deltas = new ArrayList<>();
        for (String dim : RADAR_DIMS) {
            double a = fromScores != null && fromScores.get(dim) != null ? numD(fromScores.get(dim)) : 0;
            double b = toScores != null && toScores.get(dim) != null ? numD(toScores.get(dim)) : 0;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("dim", dim);
            row.put("fromScore", a);
            row.put("toScore", b);
            row.put("delta", round1(b - a));
            deltas.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fromVersion", fromVersion);
        out.put("toVersion", toVersion);
        out.put("fromCreatedAt", from.get("createdAt"));
        out.put("toCreatedAt", to.get("createdAt"));
        out.put("fromSummary", from.get("summary"));
        out.put("toSummary", to.get("summary"));
        out.put("fromScores", fromScores);
        out.put("toScores", toScores);
        out.put("abilityOrder", RADAR_DIMS);
        out.put("deltas", deltas);
        return out;
    }

    private Map<String, Object> readMongoSources(Long userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        String resumeSummary = "";
        List<String> resumeProjects = new ArrayList<>();
        try {
            Document rd = mongoTemplate.getDb().getCollection("resume")
                .find(new Document("userId", userId)).sort(new Document("createdAt", -1)).first();
            if (rd != null) {
                resumeSummary = rd.getString("summary") == null ? "" : rd.getString("summary");
                Document content = (Document) rd.get("content");
                if (content != null && content.get("projects") instanceof List) {
                    for (Object p : (List<?>) content.get("projects")) {
                        if (resumeProjects.size() >= 5) break;
                        if (p instanceof Map) {
                            Object name = ((Map<?, ?>) p).get("name");
                            if (name == null) name = ((Map<?, ?>) p).get("title");
                            resumeProjects.add(String.valueOf(name != null ? name : p));
                        } else resumeProjects.add(String.valueOf(p));
                    }
                }
            }
        } catch (Exception ignored) {}
        m.put("resumeSummary", resumeSummary);
        m.put("resumeProjects", resumeProjects);

        List<String> feedbacks = new ArrayList<>();
        String planOverview = "";
        try {
            for (Document ad : mongoTemplate.getDb().getCollection("ai_plan")
                    .find(new Document("userId", userId)).sort(new Document("createdAt", -1)).limit(10)) {
                Object fb = ad.get("feedback");
                if (fb != null && feedbacks.size() < 3) feedbacks.add(String.valueOf(fb));
                if (planOverview.isEmpty() && ad.get("content") instanceof Document) {
                    Object ov = ((Document) ad.get("content")).get("overview");
                    if (ov != null) planOverview = String.valueOf(ov);
                }
            }
        } catch (Exception ignored) {}
        m.put("planFeedbackSamples", feedbacks);
        m.put("aiPlanOverview", planOverview);

        List<String> chatHighlights = new ArrayList<>();
        try {
            for (Document cd : mongoTemplate.getDb().getCollection("chat_message")
                    .find(new Document("userId", userId)).sort(new Document("createdAt", -1)).limit(5)) {
                Object q = cd.get("question");
                if (q != null) {
                    String s = q.toString().replaceAll("\\s+", " ");
                    chatHighlights.add(s.length() > 50 ? s.substring(0, 50) + "..." : s);
                }
            }
        } catch (Exception ignored) {}
        m.put("chatHighlights", chatHighlights);
        return m;
    }

    private String buildRuleSummary(Map<String, Object> st, Map<String, Object> stats, Map<String, Object> mongo) {
        StringBuilder sb = new StringBuilder();
        sb.append(st.get("name")).append("同学（").append(st.get("majorName")).append(" · ").append(st.get("grade")).append("），");
        sb.append("基于跨库真实数据统计：累计学习行为覆盖 ").append(stats.get("courseCount")).append(" 个样本，学习计划完成率 ")
          .append(stats.get("planCompletionRate")).append("%，近 30 天学习行为 ").append(stats.get("events30d"))
          .append(" 次、累计学习 ").append(stats.get("studyHours30d")).append(" 小时（活跃 ").append(stats.get("activeDays30d")).append(" 天）。");
        sb.append("实践方面已记录竞赛 ").append(stats.get("competitionCount")).append(" 项、项目 ").append(stats.get("projectCount"))
          .append(" 项、证书 ").append(stats.get("certificateCount")).append(" 个。");
        List<String> fb = (List<String>) mongo.get("planFeedbackSamples");
        if (fb != null && !fb.isEmpty()) {
            sb.append("结合 MongoDB 近期学习执行反馈（「").append(fb.get(0)).append("」），后续应重点针对反馈中的薄弱环节调整任务节奏。");
        } else {
            sb.append("建议继续保持学习打卡与阶段复盘，并将课程成果沉淀为竞赛或项目经历。");
        }
        return sb.toString();
    }

    static double parseGpaScore(String gpa) {
        if (gpa == null || gpa.trim().isEmpty()) return -1;
        String s = gpa.trim();
        try {
            double v = Double.parseDouble(s);
            if (v <= 4.5) return clamp100(v / 4.0 * 100.0);
            return clamp100(v);
        } catch (Exception ignored) {}
        if (s.contains("优秀")) return 92;
        if (s.contains("良好")) return 82;
        if (s.contains("中等")) return 72;
        if (s.contains("及格")) return 60;
        return -1;
    }

    static Map<String, Double> computeAbilityScores(double gpaScore, double avgProgress, double studyMinutes30d,
                                                     double planRate, long compCount, long projCount, long certCount,
                                                     long activeDays30d, String programmingLevel) {
        Map<String, Double> m = new LinkedHashMap<>();
        double acad = gpaScore >= 0
            ? (avgProgress > 0 ? gpaScore * 0.7 + avgProgress * 0.3 : gpaScore)
            : avgProgress;
        m.put("学业基础", round1(clamp100(acad)));
        m.put("学习投入", round1(clamp100(25.0 + studyMinutes30d / 120.0)));
        m.put("计划执行", round1(clamp100(planRate)));
        m.put("竞赛实践", round1(clamp100(compCount * 25.0 + projCount * 15.0)));
        m.put("证书技能", round1(clamp100(certCount * 25.0 + skillBaseScore(programmingLevel))));
        m.put("成长活跃", round1(clamp100(activeDays30d / 30.0 * 100.0)));
        return m;
    }

    private static double skillBaseScore(String level) {
        if (level == null) return 0;
        if (level.contains("精通") || level.contains("熟练")) return 75;
        if (level.contains("良好") || level.contains("扎实")) return 65;
        if (level.contains("中等") || level.contains("基础")) return 55;
        if (level.contains("入门") || level.contains("初学")) return 40;
        return 0;
    }

    private volatile boolean archiveIndexEnsured = false;

    private void ensureArchiveIndex() {
        if (archiveIndexEnsured) return;
        try {
            mongoTemplate.getDb().getCollection("growth_archive").createIndex(new Document("userId", 1).append("version", -1));
            archiveIndexEnsured = true;
        } catch (Exception ignored) {}
    }

    private int nextVersion(Long userId) {
        int maxV = 0;
        for (Document d : mongoTemplate.getDb().getCollection("growth_archive")
                .find(new Document("userId", userId)).projection(new Document("version", 1))) {
            Object v = d.get("version");
            if (v instanceof Number && ((Number) v).intValue() > maxV) maxV = ((Number) v).intValue();
        }
        return maxV + 1;
    }

    private String resolveMajorName(Long majorId) {
        if (majorId == null) return "未填写";
        try {
            Major m = majorMapper.selectById(majorId);
            return m == null ? "未填写" : m.getName();
        } catch (Exception e) {
            return "未填写";
        }
    }

    private static Map<String, Object> bucket(String name, long value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value);
        return m;
    }

    private static long num(Object o) { return o instanceof Number ? ((Number) o).longValue() : 0L; }
    private static double numD(Object o) { return o instanceof Number ? ((Number) o).doubleValue() : 0.0; }
    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
    private static double clamp100(double v) { return Math.max(0.0, Math.min(100.0, v)); }
}
