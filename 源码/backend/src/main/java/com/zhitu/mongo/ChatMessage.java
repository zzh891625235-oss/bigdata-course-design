package com.zhitu.mongo;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * AI 对话记录（MongoDB 文档）。
 *
 * <h3>为什么放在 MongoDB 而不是关系库</h3>
 * 一轮 Agent 问答的产出是「一段答案 + 若干工具调用轨迹 + 若干引用来源 + 事实校验结果」，
 * 结构会随工具清单与 Prompt 一起演进，用关系表要么拆成四五张子表、要么塞进一个 JSON 列。
 * 这里直接按文档存：新增一个工具、新增一类事件都不需要改表结构。
 *
 * <h3>轨迹是真的落库了</h3>
 * 改造前 ai_chat 只存 question / answer，事件流里的 tool_call、citations、verify
 * 推给前端就丢了，用户事后无法回看「这个答案到底查了哪些数据」。
 * 现在这些都以子文档形式随对话一起保存，可在历史记录里回放。
 */
@Data
@Document(collection = "chat_message")
@CompoundIndex(name = "chat_user_type_created", def = "{'userId': 1, 'chatType': 1, 'createdAt': -1}")
public class ChatMessage {

    @Id
    private String id;

    /** 所属用户；所有查询都带这个条件，保证数据隔离 */
    private Long userId;

    /** 对话场景（GENERAL / PLAN / COMPETITION ...），按场景分别维护上下文 */
    private String chatType;

    private String question;

    private String answer;

    /** LLM_DRIVEN / RULE_DRIVEN / BLOCKED，如实记录这一轮是谁在编排 */
    private String mode;

    /** 这一轮答案是否真的来自大模型（离线模板模式为 false） */
    private boolean real;

    /** 工具调用轨迹：模型声明查了什么、查到了什么 */
    private List<ToolTrace> toolCalls = new ArrayList<>();

    /** 本轮 RAG 命中的引用来源 */
    private List<CitationTrace> citations = new ArrayList<>();

    /** 事实校验里被标为「疑似无出处」的说法 */
    private List<String> suspects = new ArrayList<>();

    private LocalDateTime createdAt;

    /** 单次工具调用 */
    @Data
    public static class ToolTrace {
        /** 第几轮工具循环 */
        private int step;
        private String name;
        /** 工具自述的数据域，例如 private:competition */
        private String dataDomain;
        /** 模型给出的入参 */
        private Map<String, Object> arguments;
        /** 结果摘要（截断后的预览），避免把整份工具结果重复存一份 */
        private String preview;
        private boolean ok;
    }

    /** 单条引用来源 */
    @Data
    public static class CitationTrace {
        private String id;
        private String source;
        private String title;
        private double score;
        private String excerpt;
    }
}
