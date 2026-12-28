package com.zhitu.mongo;

import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

/**
 * 对话记录仓储。
 *
 * 查询一律带 userId —— Agent 与历史接口都只能看到当前登录学生自己的对话。
 */
public interface ChatMessageRepository extends MongoRepository<ChatMessage, String> {

    /** 按时间倒序取某场景下的最近若干条，条数由 Pageable 控制 */
    List<ChatMessage> findByUserIdAndChatType(Long userId, String chatType, Pageable pageable);

    /** 跨场景取该用户最近 5 条对话，供 AI 规划读取历史对话上下文 */
    List<ChatMessage> findTop5ByUserIdOrderByCreatedAtDesc(Long userId);

    /** 清空某场景的对话历史 */
    void deleteByUserIdAndChatType(Long userId, String chatType);

    /** 删除用户时级联清理（管理后台） */
    void deleteByUserId(Long userId);

    long countByUserId(Long userId);
}
