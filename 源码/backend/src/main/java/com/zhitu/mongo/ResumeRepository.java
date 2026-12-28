package com.zhitu.mongo;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

/**
 * 简历仓储（保留全部历史版本）。
 */
public interface ResumeRepository extends MongoRepository<ResumeDoc, String> {

    Optional<ResumeDoc> findFirstByUserId(Long userId);

    Optional<ResumeDoc> findFirstByUserIdOrderByCreatedAtDesc(Long userId);

    List<ResumeDoc> findByUserIdOrderByCreatedAtDesc(Long userId);

    void deleteByUserId(Long userId);

    long countByUserId(Long userId);
}
