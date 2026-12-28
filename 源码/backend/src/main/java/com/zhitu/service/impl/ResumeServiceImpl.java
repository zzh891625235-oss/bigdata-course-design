package com.zhitu.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zhitu.exception.ProfileNotReadyException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhitu.ai.AIService;
import com.zhitu.ai.MajorDirection;
import com.zhitu.entity.*;
import com.zhitu.mapper.*;
import com.zhitu.mongo.MongoMaps;
import com.zhitu.mongo.ResumeDoc;
import com.zhitu.mongo.ResumeRepository;
import com.zhitu.service.ResumeService;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;

@Service
public class ResumeServiceImpl implements ResumeService {

    private final StudentProfileMapper profileMapper;
    private final UserMapper userMapper;
    private final LearningRecordMapper learnMapper;
    private final GrowthRecordMapper growthMapper;
    private final ResumeRepository resumeRepository;
    private final MajorMapper majorMapper;
    private final AIService aiService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 用字段注入避免改动原 7 参构造器签名（兼容已有单元测试的纯 Mockito 实例化） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    public ResumeServiceImpl(StudentProfileMapper profileMapper, UserMapper userMapper,
                              LearningRecordMapper learnMapper, GrowthRecordMapper growthMapper,
                              ResumeRepository resumeRepository, MajorMapper majorMapper,
                              AIService aiService) {
        this.profileMapper = profileMapper;
        this.userMapper = userMapper;
        this.learnMapper = learnMapper;
        this.growthMapper = growthMapper;
        this.resumeRepository = resumeRepository;
        this.majorMapper = majorMapper;
        this.aiService = aiService;
    }

    @Override
    public Map<String, Object> generateResume(Long userId) {
        StudentProfile profile = profileMapper.selectOne(
            new LambdaQueryWrapper<StudentProfile>().eq(StudentProfile::getUserId, userId));
        if (profile == null) throw new ProfileNotReadyException();
        User user = userMapper.selectById(userId);

        List<LearningRecord> learnRecords = learnMapper.selectList(
            new LambdaQueryWrapper<LearningRecord>().eq(LearningRecord::getUserId, userId));
        List<GrowthRecord> growthRecords = growthMapper.selectList(
            new LambdaQueryWrapper<GrowthRecord>().eq(GrowthRecord::getUserId, userId));

        // 课设 M2：TiDB 五类记录聚合统计
        Map<String, Object> stats = collectFiveRecordStats(userId, profile, learnRecords, growthRecords);
        String summary = buildSummary(profile, user, stats);

        try {
            String prompt = buildPrompt();
            String msg = buildUserMessage(profile, user, learnRecords, growthRecords) + "\n五类记录统计：" + stats;
            String aiResp = aiService.chatForUser(userId, prompt, msg);
            String json = extractJson(aiResp);
            Map<String, Object> resume = objectMapper.readValue(json,
                new TypeReference<Map<String, Object>>() {});

            // AI 降级时返回离线模板文本，extractJson 会退化成 "{}"，
            // 直接保存会导致简历页显示一张空白 A4 纸
            if (resume.isEmpty() || resume.get("name") == null) {
                return buildFallbackResume(profile, user, learnRecords, growthRecords, userId, stats, summary);
            }

            persistResume(userId, resume, resolveMode(userId, true), summary, stats);
            return resume;
        } catch (Exception e) {
            return buildFallbackResume(profile, user, learnRecords, growthRecords, userId, stats, summary);
        }
    }

    @Override
    public Map<String, Object> getResume(Long userId) {
        ResumeDoc doc = resumeRepository.findFirstByUserIdOrderByCreatedAtDesc(userId).orElse(null);
        if (doc == null || doc.getContent() == null || doc.getContent().isEmpty()) return null;
        return doc.getContent();
    }

    @Override
    public List<Map<String, Object>> getResumeVersions(Long userId) {
        List<ResumeDoc> docs = resumeRepository.findByUserIdOrderByCreatedAtDesc(userId);
        java.time.format.DateTimeFormatter fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        List<Map<String, Object>> out = new ArrayList<>();
        int size = docs.size();
        for (int i = 0; i < docs.size(); i++) {
            ResumeDoc d = docs.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", d.getVersion() != null ? d.getVersion() : (size - i));
            m.put("mode", d.getMode() != null ? d.getMode() : "LLM");
            m.put("createdAt", d.getCreatedAt() != null ? d.getCreatedAt().format(fmt) : "");
            m.put("summary", d.getSummary() != null ? d.getSummary() : "");
            m.put("recordStats", d.getRecordStats() != null ? d.getRecordStats() : Collections.emptyMap());
            m.put("targetPosition", d.getContent() != null ? String.valueOf(d.getContent().getOrDefault("targetPosition", "")) : "");
            out.add(m);
        }
        return out;
    }

    @Override
    public Map<String, Object> getResumeVersion(Long userId, Integer version) {
        if (version == null) return getResume(userId);
        List<ResumeDoc> docs = resumeRepository.findByUserIdOrderByCreatedAtDesc(userId);
        int size = docs.size();
        for (int i = 0; i < docs.size(); i++) {
            ResumeDoc d = docs.get(i);
            Integer v = d.getVersion() != null ? d.getVersion() : (size - i);
            if (version.equals(v) && d.getContent() != null) {
                Map<String, Object> view = new LinkedHashMap<>(d.getContent());
                if (d.getSummary() != null) view.put("summary", d.getSummary());
                return view;
            }
        }
        return null;
    }

    /** 在线编辑时允许写入的字段，其余一律忽略 */
    private static final String[] RESUME_LIST_FIELDS = {
            "skills", "courses", "projects", "competitions", "certificates"
    };

    /**
     * 在线编辑保存：只接收白名单字段并做长度/数量清洗。
     * 页面用文本插值渲染，这里主要防止超长内容、控制字符或任意嵌套结构
     * 混进简历文档，导致下次读取时结构错乱、简历渲染成空白。
     */
    @Override
    public Map<String, Object> saveResume(Long userId, Map<String, Object> input) {
        if (input == null) throw new IllegalArgumentException("简历内容不能为空");

        Map<String, Object> clean = new LinkedHashMap<>();
        clean.put("name", text(input.get("name"), 40, "同学"));
        clean.put("targetPosition", text(input.get("targetPosition"), 80, ""));
        clean.put("advantages", text(input.get("advantages"), 600, ""));

        Object eduRaw = input.get("education");
        @SuppressWarnings("unchecked")
        Map<String, Object> eduIn = eduRaw instanceof Map
                ? (Map<String, Object>) eduRaw : Collections.emptyMap();
        Map<String, String> edu = new LinkedHashMap<>();
        edu.put("school", text(eduIn.get("school"), 80, ""));
        edu.put("major", text(eduIn.get("major"), 80, ""));
        edu.put("grade", text(eduIn.get("grade"), 40, ""));
        clean.put("education", edu);

        for (String key : RESUME_LIST_FIELDS) {
            clean.put(key, textList(input.get(key)));
        }

        persistResume(userId, clean, "MANUAL_EDIT", null, null);
        return clean;
    }

    private static String text(Object v, int max, String fallback) {
        if (v == null) return fallback;
        String s = String.valueOf(v).trim().replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
        if (s.isEmpty()) return fallback;
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static List<String> textList(Object v) {
        List<String> out = new ArrayList<>();
        if (!(v instanceof Collection)) return out;
        for (Object o : (Collection<?>) v) {
            if (out.size() >= 40) break;
            String s = text(o, 300, "");
            if (!s.isEmpty() && !out.contains(s)) out.add(s);
        }
        return out;
    }

    /**
     * 落库（保留历史版本）：每次生成或在线修改都新增一条带递增 version 的文档，
     * 不再删除旧版本，便于在 MongoDB 中回溯任意一次成长档案快照。
     */
    private void persistResume(Long userId, Map<String, Object> resume, String mode,
                               String summary, Map<String, Object> recordStats) {
        int maxV = 0;
        List<ResumeDoc> existing = resumeRepository.findByUserIdOrderByCreatedAtDesc(userId);
        for (ResumeDoc d : existing) {
            if (d.getVersion() != null && d.getVersion() > maxV) maxV = d.getVersion();
        }
        ResumeDoc doc = new ResumeDoc();
        doc.setUserId(userId);
        doc.setVersion(maxV + 1);
        doc.setMode(mode);
        doc.setSummary(summary);
        doc.setRecordStats(recordStats != null ? new LinkedHashMap<>(recordStats) : new LinkedHashMap<>());
        doc.setContent(MongoMaps.sanitize(resume));
        doc.setTemplate("DEFAULT");
        doc.setCreatedAt(LocalDateTime.now());
        doc.setUpdatedAt(LocalDateTime.now());
        resumeRepository.save(doc);
    }

    private String resolveMode(Long userId, boolean aiParsedOk) {
        if (!aiParsedOk) return "OFFLINE_RULE";
        try {
            Map<String, Object> st = aiService.status(userId);
            if (st != null && st.get("lastCallReal") instanceof Boolean) {
                return (Boolean) st.get("lastCallReal") ? "LLM" : "OFFLINE_RULE";
            }
        } catch (Exception ignored) {
        }
        return "LLM";
    }

    /** 聚合 TiDB 五类记录：1档案 2学习计划 3学习行为事件 4学习记录 5成长记录 */
    private Map<String, Object> collectFiveRecordStats(Long userId, StudentProfile p,
                                                        List<LearningRecord> lr, List<GrowthRecord> gr) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("profileSchool", p.getSchool() == null ? "" : p.getSchool());
        s.put("profileGrade", p.getGrade() == null ? "" : p.getGrade());

        long planTotal = 0, planDone = 0, eventTotal = 0, eventSec = 0;
        if (jdbcTemplate != null) {
            try {
                Map<String, Object> r = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS total, COALESCE(SUM(is_completed),0) AS done FROM study_plan WHERE user_id = ?", userId);
                planTotal = ((Number) r.get("total")).longValue();
                planDone = ((Number) r.get("done")).longValue();
            } catch (Exception ignored) {}
            try {
                Map<String, Object> r = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS total, COALESCE(SUM(duration),0) AS total_sec FROM learning_behavior_event WHERE user_id = ?", userId);
                eventTotal = ((Number) r.get("total")).longValue();
                eventSec = ((Number) r.get("total_sec")).longValue();
            } catch (Exception ignored) {}
        }
        long learnMinutes = lr.stream().mapToLong(x -> x.getStudyMinutes() == null ? 0 : x.getStudyMinutes()).sum();
        Map<String, Integer> grByType = new LinkedHashMap<>();
        for (GrowthRecord g : gr) {
            String t = g.getRecordType() == null ? "OTHER" : g.getRecordType();
            grByType.put(t, grByType.getOrDefault(t, 0) + 1);
        }
        s.put("studyPlanTotal", planTotal);
        s.put("studyPlanCompleted", planDone);
        s.put("behaviorEventCount", eventTotal);
        s.put("behaviorTotalMinutes", eventSec / 60);
        s.put("learningRecordCount", lr.size());
        s.put("learningRecordMinutes", learnMinutes);
        s.put("growthRecordCount", gr.size());
        s.put("growthRecordByType", grByType);
        return s;
    }

    private String buildSummary(StudentProfile p, User u, Map<String, Object> s) {
        Object school = s.getOrDefault("profileSchool", "");
        Object grade = s.getOrDefault("profileGrade", "");
        return String.format(
            "成长档案总结：%s %s（%s），累计学习计划 %s 项（已完成 %s 项），学习行为事件 %s 次、行为累计时长 %s 分钟，学习记录 %s 条，成长档案记录 %s 项。",
            school, resolveMajorName(p.getMajorId()), grade,
            s.get("studyPlanTotal"), s.get("studyPlanCompleted"), s.get("behaviorEventCount"),
            s.get("behaviorTotalMinutes"), s.get("learningRecordCount"), s.get("growthRecordCount"));
    }

    private String buildPrompt() {
        return "你是简历专家。根据学生信息生成简历JSON：\n" +
               "{\"name\":\"\",\"education\":{\"school\":\"\",\"major\":\"\",\"grade\":\"\"},\"skills\":[],\"courses\":[],\"projects\":[],\"competitions\":[],\"certificates\":[],\"advantages\":\"个人优势(50字)\",\"targetPosition\":\"意向岗位\"}\n" +
               "skills/courses/projects/competitions/certificates都是字符串数组。基于实际数据填写，不要编造。";
    }

    private String buildUserMessage(StudentProfile p, User u, List<LearningRecord> lr, List<GrowthRecord> gr) {
        StringBuilder sb = new StringBuilder();
        sb.append("学生：").append(u.getNickname()).append("\n");
        sb.append("学校:").append(p.getSchool())
          .append(" 专业:").append(resolveMajorName(p.getMajorId()))
          .append(" 年级:").append(p.getGrade()).append("\n");
        // 非计算机专业不要写「编程/Java/Python」这些字段，否则简历会跑偏
        if (!MajorDirection.isIT(resolveMajorName(p.getMajorId()))) {
            sb.append("专业方向：").append(resolveMajorName(p.getMajorId())).append("\n");
            sb.append("英语:").append(p.getEnglishLevel()).append("\n");
        } else {
            sb.append("编程:").append(p.getProgrammingLevel()).append(" Java:").append(p.getJavaLevel())
              .append(" Python:").append(p.getPythonLevel()).append(" 英语:").append(p.getEnglishLevel()).append("\n");
        }
        sb.append("兴趣:").append(p.getInterests()).append(" 目标:").append(p.getCareerGoal()).append("\n");
        if (!lr.isEmpty()) {
            sb.append("学习记录:").append(lr.size()).append("条\n");
        }
        if (!gr.isEmpty()) {
            sb.append("成长记录:\n");
            int lim = Math.min(30, gr.size());
            for (int i = 0; i < lim; i++) {
                GrowthRecord g = gr.get(i);
                sb.append("- [").append(g.getRecordType()).append("] ").append(g.getTitle()).append("\n");
            }
        }
        return sb.toString();
    }

    private String extractJson(String text) {
        int s = text.indexOf("{"), e = text.lastIndexOf("}");
        return (s >= 0 && e > s) ? text.substring(s, e + 1) : "{}";
    }

    private Map<String, Object> buildFallbackResume(StudentProfile p, User u,
                                                     List<LearningRecord> lr, List<GrowthRecord> gr, Long userId,
                                                     Map<String, Object> stats, String summary) {
        String majorName = resolveMajorName(p.getMajorId());
        MajorDirection dir = MajorDirection.resolve(majorName);
        boolean it = MajorDirection.isIT(majorName);

        Map<String, Object> resume = new LinkedHashMap<>();
        resume.put("name", u.getNickname());

        Map<String, String> edu = new LinkedHashMap<>();
        edu.put("school", p.getSchool());
        edu.put("major", majorName);
        edu.put("grade", p.getGrade());
        resume.put("education", edu);

        // 技能：计算机方向看编程语言等级，其它方向用该方向四年规划里的技能项，
        // 否则护理学、会计学的简历上会写着「Java」「Spring Boot」。
        List<String> skills = new ArrayList<>();
        if (it) {
            if (!"BEGINNER".equals(p.getJavaLevel())) skills.add("Java/" + p.getJavaLevel());
            if (!"BEGINNER".equals(p.getPythonLevel())) skills.add("Python/" + p.getPythonLevel());
            skills.add("MySQL");
            skills.add("Spring Boot");
            skills.add("Git");
        } else {
            skills.addAll(directionSkills(dir, gradeIndex(p.getGrade())));
            if (skills.size() < 4) skills.add("Office 办公软件");
            if (skills.size() < 4) skills.add("团队协作与沟通");
        }
        resume.put("skills", skills);

        // 主修课程：直接取该方向当前年级的课程，让简历与专业对得上
        resume.put("courses", directionCourses(dir, gradeIndex(p.getGrade())));

        // 项目/竞赛/证书：提炼精华最多各取 8 条，长描述截断 120 字，避免百万级合成记录下简历膨胀至数 MB
        List<String> projects = new ArrayList<>();
        for (GrowthRecord g : gr) {
            if (projects.size() >= 8) break;
            if ("PROJECT".equals(g.getRecordType())) {
                String desc = g.getDescription() == null ? "" : g.getDescription();
                if (desc.length() > 120) desc = desc.substring(0, 120) + "...";
                projects.add(g.getTitle() + " - " + desc);
            }
        }
        if (projects.isEmpty()) projects.add("专业课程综合实践项目（" + dir.label() + "方向）");
        resume.put("projects", projects);

        List<String> competitions = new ArrayList<>();
        for (GrowthRecord g : gr) {
            if (competitions.size() >= 8) break;
            if ("COMPETITION".equals(g.getRecordType())) competitions.add(g.getTitle());
        }
        resume.put("competitions", competitions);

        List<String> certs = new ArrayList<>();
        for (GrowthRecord g : gr) {
            if (certs.size() >= 8) break;
            if ("CERTIFICATE".equals(g.getRecordType())) certs.add(g.getTitle());
        }
        resume.put("certificates", certs);

        resume.put("advantages", fallbackAdvantages(p, dir, it));
        resume.put("targetPosition", dir.positions().get(0));

        persistResume(userId, resume, "OFFLINE_RULE", summary, stats);
        return resume;
    }

    /** 大一→0、大二→1、大三→2、大四→3；无法识别时按大二处理 */
    private int gradeIndex(String grade) {
        if (grade == null) return 1;
        if (grade.contains("一")) return 0;
        if (grade.contains("三")) return 2;
        if (grade.contains("四")) return 3;
        return 1;
    }

    /** 汇总该方向当前年级及以后的技能项，去重后最多 6 条 */
    private List<String> directionSkills(MajorDirection dir, int idx) {
        List<String> out = new ArrayList<>();
        MajorDirection.YearPlan[] years = dir.years();
        for (int i = Math.max(0, idx); i < years.length; i++) {
            for (String s : years[i].skills) {
                if (!out.contains(s)) out.add(s);
            }
        }
        if (out.isEmpty() && years.length > 0) out.addAll(years[0].skills);
        return out.size() > 6 ? new ArrayList<>(out.subList(0, 6)) : out;
    }

    /** 该方向当前年级的主修课程（最多 6 门） */
    private List<String> directionCourses(MajorDirection dir, int idx) {
        MajorDirection.YearPlan[] years = dir.years();
        int i = Math.min(Math.max(0, idx), years.length - 1);
        List<String> c = new ArrayList<>(years[i].courses);
        return c.size() > 6 ? new ArrayList<>(c.subList(0, 6)) : c;
    }

    private String fallbackAdvantages(StudentProfile p, MajorDirection dir, boolean it) {
        if (it) {
            return "具备" + p.getProgrammingLevel() + "级编程基础，熟悉Java和Python，有良好的自学能力和团队协作精神。";
        }
        StringBuilder sb = new StringBuilder("专业基础扎实，");
        List<String> strengths = dir.strengths();
        for (int i = 0; i < strengths.size(); i++) {
            if (i > 0) sb.append("、");
            sb.append(strengths.get(i));
        }
        return sb.append("。有良好的学习能力与团队协作精神。").toString();
    }

    /** 查询专业名称；专业表不可用时回退为「未填写」，不影响简历生成 */
    private String resolveMajorName(Long majorId) {
        if (majorId == null) {
            return "未填写";
        }
        try {
            Major major = majorMapper.selectById(majorId);
            return major == null ? "未填写" : major.getName();
        } catch (Exception e) {
            return "未填写";
        }
    }
}

