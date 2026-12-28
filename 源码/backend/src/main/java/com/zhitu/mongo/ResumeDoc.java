package com.zhitu.mongo;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 简历 / 成长档案文档。
 *
 * 简历正文是「在线可编辑 + 可导出」的自由结构，字段集合随模板变化，用文档保存最自然。
 * 课设 M2 起：每次生成或修改都新增一条带 version 的文档，保留历史版本供回溯；
 * userId 改为普通索引（不再唯一），由 MongoIndexMigration 负责清理历史遗留的 userId 唯一索引。
 */
@Data
@Document(collection = "resume")
@CompoundIndex(name = "resume_user_created_v2", def = "{'userId': 1, 'createdAt': -1}")
public class ResumeDoc {

    @Id
    private String id;

    /** 所属用户（非唯一索引：一个用户对应多个历史版本） */
    @Indexed(name = "resume_user_idx")
    private Long userId;

    private Map<String, Object> content = new LinkedHashMap<>();

    private String template;

    /** 版本号，从 1 开始递增 */
    private Integer version;

    /** 生成模式：LLM / OFFLINE_RULE / MANUAL_EDIT */
    private String mode;

    /** 成长档案总结文本 */
    private String summary;

    /** 本次生成时从 TiDB 聚合的五类记录统计快照 */
    private Map<String, Object> recordStats = new LinkedHashMap<>();

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
