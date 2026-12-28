-- ============================================================
-- 智途AI · 大学生成长规划平台
-- 01 / 05 —— 关系库结构（DDL）
-- 主库：TiDB（兼容 MySQL 协议与语法，同样可在 MySQL 8 上执行）
-- 编码：utf8mb4
--
-- 执行顺序（全部可重复执行）：
--   1. schema.sql            建库建表        ← 本文件
--   2. majors.sql            专业字典（175 个专业）
--   3. data.sql              课程 / 知识点 / 演示账号
--   4. competition-seed.sql  竞赛字典（101 场，按 name 幂等 upsert）
--   5. bilibili-seed.sql     B 站公开课字典（按 title 幂等 upsert）
--
-- 一键执行：
--   Windows :  powershell -ExecutionPolicy Bypass -File scripts/init-db.ps1
--   macOS/Linux: bash scripts/init-db.sh
--   Docker  :  docker compose up -d（编排里自带 TiDB 与初始化容器）
--
-- ============================================================
-- 关于两个库的分工
-- ============================================================
--   TiDB（本文件）：用户、档案、专业、课程、竞赛、打卡、成长档案、通知等
--                    需要唯一约束、事务与聚合统计的关系型业务数据。
--   MongoDB        ：AI 产物 —— 对话记录（含工具调用轨迹与引用来源）、
--                    四年规划、简历。它们的结构随工具清单与 Prompt 演进，
--                    用文档保存最自然，也省掉了「JSON 字符串列被写坏」这类故障。
--   因此本文件不再包含 ai_plan / ai_chat / resume 三张表。
--
-- ============================================================
-- 关于 TiDB 的三点差异（都不影响本项目）
-- ============================================================
--   1. 不使用存储过程。TiDB 不支持 CREATE PROCEDURE，
--      因此「旧库缺列/缺唯一键时自动补齐」这段幂等迁移改由后端启动时的
--      SchemaMigration 负责（只补列）；唯一键已全部内联在下面的建表语句里，
--      新库一次到位。老库升级请用 init-db.ps1 -Reset 重建。
--   2. 不指定 COLLATE。TiDB 默认 utf8mb4_bin，且 utf8mb4_unicode_ci
--      需要集群在首次引导时开启新排序规则框架；省略后两个数据库都能直接执行。
--      本项目的排序都落在 created_at / id / sort_order 上，不依赖中文排序规则。
--   3. AUTO_INCREMENT 在 TiDB 上按段分配，主键值可能不连续，
--      但自增回填（MyBatis-Plus IdType.AUTO）行为与 MySQL 一致。
-- ============================================================

CREATE DATABASE IF NOT EXISTS zhitu_ai DEFAULT CHARACTER SET utf8mb4;
USE zhitu_ai;

-- ============================================================
-- 用户表
-- ============================================================
CREATE TABLE IF NOT EXISTS user (
    id BIGINT NOT NULL AUTO_INCREMENT,
    phone VARCHAR(20) NOT NULL COMMENT '手机号（登录账号）',
    password VARCHAR(255) NOT NULL COMMENT 'BCrypt 加密后的密码',
    nickname VARCHAR(50) DEFAULT NULL,
    avatar VARCHAR(500) DEFAULT NULL,
    role VARCHAR(20) DEFAULT 'STUDENT' COMMENT 'STUDENT / ADMIN',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id), UNIQUE KEY uk_phone (phone)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 用户级 AI 配置表
-- 「API 设置」页面依赖此表：用户可用自己的 Key 调用大模型
-- ============================================================
CREATE TABLE IF NOT EXISTS user_settings (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    api_key VARCHAR(255) DEFAULT NULL COMMENT '用户自备的 API Key',
    api_url VARCHAR(255) DEFAULT NULL COMMENT '兼容 OpenAI 协议的接口地址',
    model VARCHAR(100) DEFAULT NULL COMMENT '模型名，如 deepseek-chat',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id), UNIQUE KEY uk_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 专业字典表（数据见 majors.sql）
-- ============================================================
CREATE TABLE IF NOT EXISTS major (
    id BIGINT NOT NULL AUTO_INCREMENT,
    name VARCHAR(100) NOT NULL,
    description TEXT,
    category VARCHAR(50) COMMENT '学科门类：工学 / 理学 / 医学 ...',
    sort_order INT DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id), UNIQUE KEY uk_major_name (name), KEY idx_category (category)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 学生档案表
-- major_id 关联 major.id（后端统一使用专业表主键，勿再自行拼接 ID）
-- ============================================================
CREATE TABLE IF NOT EXISTS student_profile (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    school VARCHAR(100),
    major_id BIGINT COMMENT '关联 major.id',
    grade VARCHAR(20),
    gpa VARCHAR(10),
    programming_level VARCHAR(20),
    java_level VARCHAR(20),
    python_level VARCHAR(20),
    cpp_level VARCHAR(20),
    ds_level VARCHAR(20),
    db_level VARCHAR(20),
    web_level VARCHAR(20),
    ai_level VARCHAR(20),
    english_level VARCHAR(20),
    interests TEXT COMMENT 'JSON 数组字符串',
    career_goal VARCHAR(50),
    skill_assessment TEXT COMMENT '非计算机专业的能力自评 JSON：{template,items:[{label,value}]}',
    ai_portrait JSON COMMENT 'AI 生成的学生画像',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_id (user_id),
    KEY idx_major_id (major_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 课程表（专业学习地图）
-- ============================================================
CREATE TABLE IF NOT EXISTS course (
    id BIGINT NOT NULL AUTO_INCREMENT,
    major_id BIGINT COMMENT '关联 major.id',
    name VARCHAR(200) NOT NULL,
    description TEXT,
    difficulty VARCHAR(20) DEFAULT 'BEGINNER' COMMENT 'BEGINNER / INTERMEDIATE / ADVANCED',
    semester VARCHAR(20),
    category VARCHAR(50),
    sort_order INT DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_course_major_name (major_id, name),
    KEY idx_major_id (major_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 知识点表（课程下的学习节点）
-- ============================================================
CREATE TABLE IF NOT EXISTS knowledge_point (
    id BIGINT NOT NULL AUTO_INCREMENT,
    course_id BIGINT NOT NULL,
    name VARCHAR(200) NOT NULL,
    description TEXT,
    parent_id BIGINT,
    sort_order INT DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id), KEY idx_course_id (course_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 竞赛表
-- ============================================================
CREATE TABLE IF NOT EXISTS competition (
    id BIGINT NOT NULL AUTO_INCREMENT,
    name VARCHAR(200) NOT NULL,
    description TEXT,
    type VARCHAR(50) COMMENT '算法编程 / 数学建模 / 创新创业 ...',
    suitable_major VARCHAR(500) COMMENT 'JSON 数组：适配专业',
    suitable_grade VARCHAR(200),
    registration_start DATE,
    registration_end DATE,
    competition_start DATE,
    competition_end DATE,
    difficulty VARCHAR(20) DEFAULT 'EASY',
    official_url VARCHAR(500),
    recommend_days INT DEFAULT 30 COMMENT '建议提前备赛天数',
    status VARCHAR(20) DEFAULT 'ACTIVE',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id), UNIQUE KEY uk_competition_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 学习记录表（课程进度）
-- ============================================================
CREATE TABLE IF NOT EXISTS learning_record (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    course_id BIGINT,
    knowledge_point_id BIGINT,
    progress INT DEFAULT 0,
    study_minutes INT DEFAULT 0,
    status VARCHAR(20) DEFAULT 'IN_PROGRESS' COMMENT 'IN_PROGRESS / COMPLETED',
    notes TEXT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_course (user_id, course_id),
    KEY idx_user_record (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 每日学习计划表（打卡 + AI 动态调整）
-- ============================================================
CREATE TABLE IF NOT EXISTS study_plan (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    course_id BIGINT,
    plan_date DATE NOT NULL,
    content VARCHAR(500) NOT NULL,
    is_completed TINYINT(1) DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id), KEY idx_user_date (user_id, plan_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 成长档案表（项目 / 竞赛 / 证书 / 实习 / 荣誉）
-- ============================================================
CREATE TABLE IF NOT EXISTS growth_record (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    record_type VARCHAR(50) NOT NULL COMMENT 'PROJECT / COMPETITION / CERTIFICATE / INTERNSHIP / HONOR',
    title VARCHAR(200) NOT NULL,
    description TEXT,
    record_date DATE,
    evidence_url VARCHAR(500),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id), KEY idx_user_type (user_id, record_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 通知表（竞赛报名截止、计划提醒等站内信）
-- ============================================================
CREATE TABLE IF NOT EXISTS notification (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    title VARCHAR(200) NOT NULL,
    content TEXT,
    is_read TINYINT(1) DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id), KEY idx_user_read (user_id, is_read)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- B 站公开课资源表（专业学习地图的校外补充）
-- ============================================================
CREATE TABLE IF NOT EXISTS bilibili_resource (
    id BIGINT NOT NULL AUTO_INCREMENT,
    title VARCHAR(200) NOT NULL,
    uploader VARCHAR(100),
    category VARCHAR(50) NOT NULL,
    keywords VARCHAR(500),
    difficulty VARCHAR(20) DEFAULT 'BEGINNER',
    suitable_major VARCHAR(2000),
    description VARCHAR(500),
    url VARCHAR(300) NOT NULL,
    sort_order INT DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id), UNIQUE KEY uk_bili_title (title), KEY idx_bili_category (category)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ============================================================
-- 结构建立完成
--   接着执行 majors.sql → data.sql → competition-seed.sql → bilibili-seed.sql
--
--   演示账号的 AI 产物（四年规划 / 简历 / 一条带工具轨迹的对话）不在本文件里，
--   它们由后端启动时的 DemoArtifactSeeder 写入 MongoDB
--   （内容见 backend/src/main/resources/db/demo-ai-artifacts.json）。
-- ============================================================
