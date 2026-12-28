package com.zhitu.mongo;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

/**
 * AI 规划仓储。
 *
 * 课设 M2 起：每次生成新规划都新增一条带 version 的文档，历史版本全部保留；
 * 最新规划按创建时间倒序取第一条，历史版本列表同样按时间倒序返回。
 * 仅在用户修改专业方向或管理员删除账号时才按 userId 清理。
 */
public interface AiPlanRepository extends MongoRepository<AiPlanDoc, String> {

    Optional<AiPlanDoc> findFirstByUserIdAndPlanTypeOrderByCreatedAtDesc(Long userId, String planType);

    List<AiPlanDoc> findByUserIdAndPlanTypeOrderByCreatedAtDesc(Long userId, String planType);

    Optional<AiPlanDoc> findFirstByUserIdAndPlanTypeOrderByVersionDesc(Long userId, String planType);

    List<AiPlanDoc> findByUserIdAndPlanTypeOrderByVersionDesc(Long userId, String planType);

    long countByUserIdAndPlanType(Long userId, String planType);

    void deleteByUserIdAndPlanType(Long userId, String planType);

    void deleteByUserId(Long userId);

    long countByPlanType(String planType);
}
