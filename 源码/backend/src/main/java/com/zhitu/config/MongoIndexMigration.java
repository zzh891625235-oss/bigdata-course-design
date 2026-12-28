package com.zhitu.config;

import com.mongodb.MongoException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * MongoDB 索引迁移（课设 M2 版本保留改造配套）。
 *
 * 旧版简历集合存在 {@code resume_user_unique}（userId 唯一索引），与「保留多个历史版本」冲突。
 * Spring Data 的自动建索引只增不删，这里在应用启动、演示数据种子写入之前主动移除该旧唯一索引。
 * MongoDB 不可达或索引不存在时只打日志，不阻断应用启动。
 */
@Component
@Order(0)
public class MongoIndexMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(MongoIndexMigration.class);
    private final MongoTemplate mongoTemplate;

    public MongoIndexMigration(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> names = mongoTemplate.getCollection("resume").listIndexes().into(new java.util.ArrayList<>())
                    .stream().map(d -> String.valueOf(d.get("name"))).collect(java.util.stream.Collectors.toList());
            if (names.contains("resume_user_unique")) {
                mongoTemplate.getCollection("resume").dropIndex("resume_user_unique");
                log.info("已移除 resume 集合旧唯一索引 resume_user_unique，简历历史版本保留功能就绪");
            }
        } catch (MongoException | IllegalStateException e) {
            log.warn("检查/清理 resume 旧唯一索引未完成（不影响应用启动）：{}", e.getMessage());
        }
    }
}
