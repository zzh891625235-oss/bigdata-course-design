package com.zhitu.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhitu.entity.User;
import com.zhitu.mapper.UserMapper;
import com.zhitu.mongo.AiPlanDoc;
import com.zhitu.mongo.AiPlanRepository;
import com.zhitu.mongo.ChatMessage;
import com.zhitu.mongo.ChatMessageRepository;
import com.zhitu.mongo.MongoMaps;
import com.zhitu.mongo.ResumeDoc;
import com.zhitu.mongo.ResumeRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 演示账号的 AI 产物初始化（写入 MongoDB）。
 *
 * <h3>为什么需要它</h3>
 * 演示账号「林知途」在关系库里已经有完整档案、打卡与成长档案，
 * 但四年规划、简历、对话记录这三类 AI 产物已经迁到 MongoDB，
 * SQL 种子脚本写不进去——没有它们，评委一登录看到的规划页和简历页就是空的。
 *
 * <h3>幂等</h3>
 * 只在「该用户还没有这类数据」时才写入，因此重启不会覆盖学生后来重新生成的内容。
 * MongoDB 不可用时只打日志，不阻断启动。
 *
 * <p>内容来源：{@code classpath:db/demo-ai-artifacts.json}，改内容不需要改代码。
 */
@Component
@Order(2)
@ConditionalOnProperty(name = "zhitu.demo-seed.enabled", havingValue = "true", matchIfMissing = true)
public class DemoArtifactSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoArtifactSeeder.class);

    /** 与 database/data.sql 里的演示账号保持一致 */
    private static final String DEMO_PHONE = "13800000000";

    private final UserMapper userMapper;
    private final AiPlanRepository planRepository;
    private final ResumeRepository resumeRepository;
    private final ChatMessageRepository chatRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public DemoArtifactSeeder(UserMapper userMapper, AiPlanRepository planRepository,
                              ResumeRepository resumeRepository, ChatMessageRepository chatRepository) {
        this.userMapper = userMapper;
        this.planRepository = planRepository;
        this.resumeRepository = resumeRepository;
        this.chatRepository = chatRepository;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            User demo = userMapper.selectOne(
                    new LambdaQueryWrapper<User>().eq(User::getPhone, DEMO_PHONE));
            if (demo == null) {
                log.info("未找到演示账号 {}，跳过 AI 产物初始化（请先执行 database/data.sql）", DEMO_PHONE);
                return;
            }
            Map<String, Object> seed = readSeed();
            if (seed == null) {
                return;
            }
            int created = seedPlan(demo.getId(), seed) + seedResume(demo.getId(), seed)
                    + seedChat(demo.getId(), seed);
            if (created > 0) {
                log.info("已为演示账号写入 {} 项 AI 产物（MongoDB）", created);
            } else {
                log.info("演示账号的 AI 产物已存在，跳过初始化");
            }
        } catch (Exception e) {
            // 演示数据缺失只影响演示完整度，不能让应用起不来
            log.warn("演示账号 AI 产物初始化未完成：{}", e.getMessage());
        }
    }

    private Map<String, Object> readSeed() {
        try (InputStream in = new ClassPathResource("db/demo-ai-artifacts.json").getInputStream()) {
            return objectMapper.readValue(in, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("读取 demo-ai-artifacts.json 失败：{}", e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private int seedPlan(Long userId, Map<String, Object> seed) {
        if (planRepository.findFirstByUserIdAndPlanTypeOrderByCreatedAtDesc(userId, "FOUR_YEAR").isPresent()) {
            return 0;
        }
        Object plan = seed.get("plan");
        if (!(plan instanceof Map)) {
            return 0;
        }
        AiPlanDoc doc = new AiPlanDoc();
        doc.setUserId(userId);
        doc.setPlanType("FOUR_YEAR");
        doc.setContent(MongoMaps.sanitize((Map<String, Object>) plan));
        doc.setStartDate(LocalDate.now());
        doc.setEndDate(LocalDate.now().plusYears(4));
        doc.setStatus("ACTIVE");
        doc.setCreatedAt(LocalDateTime.now());
        doc.setUpdatedAt(LocalDateTime.now());
        planRepository.save(doc);
        return 1;
    }

    @SuppressWarnings("unchecked")
    private int seedResume(Long userId, Map<String, Object> seed) {
        if (resumeRepository.findFirstByUserId(userId).isPresent()) {
            return 0;
        }
        Object resume = seed.get("resume");
        if (!(resume instanceof Map)) {
            return 0;
        }
        ResumeDoc doc = new ResumeDoc();
        doc.setUserId(userId);
        doc.setContent(MongoMaps.sanitize((Map<String, Object>) resume));
        doc.setTemplate("DEFAULT");
        doc.setCreatedAt(LocalDateTime.now());
        doc.setUpdatedAt(LocalDateTime.now());
        resumeRepository.save(doc);
        return 1;
    }

    private int seedChat(Long userId, Map<String, Object> seed) {
        if (chatRepository.countByUserId(userId) > 0) {
            return 0;
        }
        Object chat = seed.get("chat");
        if (chat == null) {
            return 0;
        }
        try {
            ChatMessage message = objectMapper.readValue(objectMapper.writeValueAsString(chat), ChatMessage.class);
            message.setId(null);
            message.setUserId(userId);
            message.setCreatedAt(LocalDateTime.now());
            chatRepository.save(message);
            return 1;
        } catch (Exception e) {
            log.warn("演示对话记录初始化失败：{}", e.getMessage());
            return 0;
        }
    }
}
