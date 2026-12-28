package com.zhitu.mongo;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI 规划（四年规划等）文档。
 *
 * 规划的 content 是一整棵由大模型产出的树（大一到大四的目标/课程/技能/竞赛/风险），
 * 结构随 Prompt 调整而变化，放进关系库只能塞 JSON 列；这里直接以嵌套文档保存，
 * 后续要按「某一年级的目标」做检索也只需要加索引，不用改表。
 */
@Data
@Document(collection = "ai_plan")
@CompoundIndex(name = "plan_user_type_created", def = "{'userId': 1, 'planType': 1, 'createdAt': -1}")
public class AiPlanDoc {

    @Id
    private String id;

    private Long userId;

    /** FOUR_YEAR / WEEK / MONTH / WEAK / COMPETITION */
    private String planType;

    /** 规划正文，键名由 Prompt 约定 */
    private Map<String, Object> content = new LinkedHashMap<>();

    private LocalDate startDate;

    private LocalDate endDate;

    private String status;

    /** 版本号：每次生成规划递增追加，历史版本全部保留（课设 M2 要求） */
    private Integer version;

    /** 生成模式：LLM（真实大模型）或 OFFLINE_RULE（离线模板降级） */
    private String mode;

    /** 本次规划参考的跨库上下文摘要（TiDB 档案 + Mongo 历史规划与历史对话） */
    private String contextSummary;

    /** 学生学习执行反馈（记录在当前版本中，供下次动态调整参考） */
    private String feedback;

    /** 自评执行完成度百分比 0~100 */
    private Integer executionRate;

    private LocalDateTime feedbackAt;

    /** 修改与反馈历史轨迹（追加保存，不覆盖） */
    private java.util.List<Map<String, Object>> modifyHistory = new java.util.ArrayList<>();

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
