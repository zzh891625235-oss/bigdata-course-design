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

    /** FOUR_YEAR 等 */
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

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
