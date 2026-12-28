package com.zhitu.mongo;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 简历文档。
 *
 * 简历正文是「在线可编辑 + 可导出」的自由结构，字段集合随模板变化，
 * 用文档保存最自然；每个用户一份，重新生成时整体覆盖。
 */
@Data
@Document(collection = "resume")
public class ResumeDoc {

    @Id
    private String id;

    /** 每个用户一份简历，唯一索引 */
    @Indexed(name = "resume_user_unique", unique = true)
    private Long userId;

    private Map<String, Object> content = new LinkedHashMap<>();

    private String template;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
