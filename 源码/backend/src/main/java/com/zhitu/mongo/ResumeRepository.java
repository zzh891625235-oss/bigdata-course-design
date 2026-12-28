package com.zhitu.mongo;

import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Optional;

/**
 * 简历仓储。
 */
public interface ResumeRepository extends MongoRepository<ResumeDoc, String> {

    Optional<ResumeDoc> findFirstByUserId(Long userId);

    void deleteByUserId(Long userId);

    long countByUserId(Long userId);
}
