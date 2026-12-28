package com.zhitu.mongo;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Optional;

/**
 * AI 规划仓储。
 *
 * 每个学生同一 planType 只保留最新一份（重新生成时先删后插），
 * 因此读取统一走「按创建时间倒序取第一条」。
 */
public interface AiPlanRepository extends MongoRepository<AiPlanDoc, String> {

    Optional<AiPlanDoc> findFirstByUserIdAndPlanTypeOrderByCreatedAtDesc(Long userId, String planType);

    void deleteByUserIdAndPlanType(Long userId, String planType);

    void deleteByUserId(Long userId);

    long countByPlanType(String planType);
}
