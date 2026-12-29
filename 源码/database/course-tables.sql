-- ============================================================
-- 智途AI · 大数据存储课程设计 —— 课设专用表
-- 在比赛版 schema.sql（12 张业务表）之后执行
--
-- 说明：
--   1. learning_behavior_log 存放 OULAD 真实公开数据集的 studentVle 全量
--      （10,655,280 行），由 scripts/import-oulad.py 导入；
--   2. learning_behavior_log_opt 是列结构相同的对照表，主键用 TiDB 的
--      AUTO_RANDOM 打散写入，用于「单调键写热点 vs AUTO_RANDOM 优化」对比；
--      AUTO_RANDOM 是 TiDB 特性，MySQL 8 不支持，不要在 MySQL 上执行本表；
--   3. 两个表都不建外键：OULAD 的 student_id / site_id 来自公开数据集，
--      与本地 user / course 表没有对应关系，属于独立的行为日志数据域。
-- ============================================================

USE zhitu_ai;

-- ============================================================
-- 学习行为点击日志表（OULAD studentVle.csv 全量）
-- ============================================================
CREATE TABLE IF NOT EXISTS learning_behavior_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code_module VARCHAR(16) NOT NULL COMMENT '课程模块编码，如 AAA / BBB',
    code_presentation VARCHAR(16) NOT NULL COMMENT '开课期次，如 2013J / 2014B',
    student_id BIGINT NOT NULL COMMENT 'OULAD id_student（真实匿名学生编号）',
    site_id BIGINT NOT NULL COMMENT 'OULAD id_site（学习资源编号）',
    event_date INT NOT NULL COMMENT '相对开课日的天数，可为负（开课前）',
    sum_click INT NOT NULL DEFAULT 0 COMMENT '该生当天在该资源上的点击次数',
    PRIMARY KEY (id),
    KEY idx_student_date (student_id, event_date),
    KEY idx_site (site_id),
    KEY idx_module_presentation (code_module, code_presentation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='OULAD 学习行为点击日志（真实公开数据集，1065 万行）';

-- ============================================================
-- 对照表：AUTO_RANDOM 主键打散（TiDB 专用）
-- 与 learning_behavior_log 列结构完全一致，仅主键生成策略不同：
--   * 主表：AUTO_INCREMENT，按写入顺序落在同一 Region → 单调键写热点
--   * 本表：AUTO_RANDOM，主键随机打散到多个 Region → 消除写热点
-- 两张表由 scripts/import-oulad.py --table 选择目标，导入相同的 OULAD 数据。
-- ============================================================
CREATE TABLE IF NOT EXISTS learning_behavior_log_opt (
    id BIGINT NOT NULL AUTO_RANDOM COMMENT 'TiDB AUTO_RANDOM 主键，随机分片',
    code_module VARCHAR(16) NOT NULL COMMENT '课程模块编码',
    code_presentation VARCHAR(16) NOT NULL COMMENT '开课期次',
    student_id BIGINT NOT NULL COMMENT 'OULAD id_student',
    site_id BIGINT NOT NULL COMMENT 'OULAD id_site',
    event_date INT NOT NULL COMMENT '相对开课日天数',
    sum_click INT NOT NULL DEFAULT 0 COMMENT '当天点击次数',
    PRIMARY KEY (id),
    KEY idx_student_date (student_id, event_date),
    KEY idx_site (site_id),
    KEY idx_module_presentation (code_module, code_presentation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='OULAD 日志对照表：AUTO_RANDOM 主键（TiDB 专用）';

-- ============================================================
-- 大学生学习行为事件表（课设「学习行为数据模块」）
-- 由 scripts/gen-bigdata.py --events N 生成，字段与课设要求一致：
--   event_id（单调递增主键）/ user_id / course_id / event_type /
--   event_time / duration / device_type / extra_data(JSON)
-- 三类倾斜：
--   * 热点 Key：30% 事件落在 5 个热点用户，40% 事件落在 5 门热门课程
--   * 单调键  ：event_id 与 event_time 按写入顺序持续递增
--   * 大 Value：由 MongoDB 集合 learning_event_context 的 rawPayload 承担
-- 说明：user_id / course_id 是逻辑外键（关联 user.id / course.id），
--       为方便百万级批量造数没有建物理外键约束。
-- ============================================================
CREATE TABLE IF NOT EXISTS learning_behavior_event (
    event_id BIGINT NOT NULL AUTO_INCREMENT COMMENT '事件编号（单调递增，写入热点）',
    user_id BIGINT NOT NULL COMMENT '用户编号（逻辑关联 user.id）',
    course_id BIGINT DEFAULT NULL COMMENT '课程编号（逻辑关联 course.id；竞赛浏览等可为空）',
    event_type VARCHAR(32) NOT NULL COMMENT '行为类型：VIEW_COURSE/COURSE_STUDY/CHECK_IN/QUIZ_SUBMIT/FAVORITE/PLAN_COMPLETE/COMPETITION_VIEW',
    event_time DATETIME NOT NULL COMMENT '行为发生时间（单调递增）',
    duration INT NOT NULL DEFAULT 0 COMMENT '学习时长（秒）',
    device_type VARCHAR(16) DEFAULT NULL COMMENT '设备类型：PC/ANDROID/IOS/TABLET',
    extra_data JSON DEFAULT NULL COMMENT '扩展数据（章节、资源类型、完成进度、测验分数等）',
    PRIMARY KEY (event_id),
    KEY idx_event_user_time (user_id, event_time),
    KEY idx_event_course_time (course_id, event_time),
    KEY idx_event_type_time (event_type, event_time),
    KEY idx_event_time (event_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='大学生学习行为事件表（百万级，含热点Key/单调键倾斜）';

-- ============================================================
-- M3 存储性能测试专用写入压测表（隔离表，不污染上述业务表行数）
-- bench_write_test：普通自增主键；bench_write_opt：AUTO_RANDOM(5) 对照
-- ============================================================
CREATE TABLE IF NOT EXISTS bench_write_test (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    course_id BIGINT DEFAULT NULL,
    event_type VARCHAR(32) NOT NULL DEFAULT 'BENCH_WRITE',
    duration INT NOT NULL DEFAULT 0,
    payload VARCHAR(128) DEFAULT NULL,
    created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_bwt_user (user_id, duration)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='存储性能测试专用写入表（自增主键，可清空重测）';

CREATE TABLE IF NOT EXISTS bench_write_opt (
    id BIGINT NOT NULL AUTO_RANDOM(5),
    user_id BIGINT NOT NULL,
    course_id BIGINT DEFAULT NULL,
    event_type VARCHAR(32) NOT NULL DEFAULT 'BENCH_WRITE',
    duration INT NOT NULL DEFAULT 0,
    payload VARCHAR(128) DEFAULT NULL,
    created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_bwo_user (user_id, duration)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='存储性能测试写入对照表（AUTO_RANDOM(5)）';

-- 存储压测历史持久化记录（功能二：测试参数/起止时间/指标结果/原始日志落库，支持重启后查询与导出）
CREATE TABLE IF NOT EXISTS storage_bench_record (
    id BIGINT NOT NULL AUTO_RANDOM(5),
    bench_type VARCHAR(32) NOT NULL COMMENT '测试类型：BATCH_WRITE/POINT_READ/INDEX_READ/RANGE_READ/MONGO_COND_READ/MONGO_BIGDOC 等',
    label VARCHAR(255) DEFAULT NULL COMMENT '测试项描述',
    params_json TEXT COMMENT '测试参数 JSON（并发、行数、时长、文档大小等）',
    start_time VARCHAR(32) NOT NULL COMMENT '开始时间 yyyy-MM-dd HH:mm:ss.SSS',
    end_time VARCHAR(32) NOT NULL COMMENT '结束时间',
    qps DOUBLE DEFAULT 0,
    p50_ms DOUBLE DEFAULT 0,
    p95_ms DOUBLE DEFAULT 0,
    p99_ms DOUBLE DEFAULT 0,
    error_rate_pct DOUBLE DEFAULT 0,
    result_json LONGTEXT COMMENT '完整测试结果 JSON',
    raw_log MEDIUMTEXT COMMENT '压测过程实时采样原始日志',
    PRIMARY KEY (id),
    KEY idx_bbr_end_time (end_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='存储压测历史持久化记录';

-- ============================================================
-- 功能五：分布式容错与运行监控实验持久化表
-- 详细故障前/中/后状态快照、选举时间线、日志存 MongoDB fault_experiment_log 集合，
-- TiDB 存实验检索元数据，并通过 mongo_log_id 与 Mongo _id 双向关联。
-- ============================================================
CREATE TABLE IF NOT EXISTS fault_experiment_record (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    experiment_type VARCHAR(32) NOT NULL COMMENT 'TIKV_RAFT / MONGO_RS / AI_DEGRADATION',
    experiment_name VARCHAR(160) NOT NULL,
    target_container VARCHAR(64) DEFAULT NULL,
    start_time DATETIME(3) NOT NULL,
    end_time DATETIME(3) DEFAULT NULL,
    duration_ms BIGINT DEFAULT 0,
    status VARCHAR(32) NOT NULL DEFAULT 'SUCCESS',
    before_summary VARCHAR(1000) DEFAULT NULL,
    data_verify_result VARCHAR(1500) DEFAULT NULL,
    recovery_result VARCHAR(1500) DEFAULT NULL,
    probe_total INT DEFAULT 0,
    probe_ok INT DEFAULT 0,
    probe_fail INT DEFAULT 0,
    summary_json LONGTEXT,
    mongo_log_id VARCHAR(32) DEFAULT NULL,
    created_by BIGINT DEFAULT NULL,
    created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_fer_type_time (experiment_type, start_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分布式故障演练实验元数据记录（关联Mongo详细日志）';

CREATE TABLE IF NOT EXISTS raft_fault_probe (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    probe_key VARCHAR(80) NOT NULL,
    phase VARCHAR(16) NOT NULL,
    probe_ts DOUBLE NOT NULL DEFAULT 0,
    created_at BIGINT NOT NULL,
    UNIQUE KEY uk_rfp_key (probe_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='TiKV Raft故障演练独立读写探针表';

CREATE TABLE IF NOT EXISTS ai_call_event (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    source VARCHAR(48) NOT NULL DEFAULT 'DEEPSEEK_BUSINESS',
    event_type VARCHAR(24) NOT NULL,
    endpoint VARCHAR(255) DEFAULT NULL,
    model VARCHAR(64) DEFAULT NULL,
    attempt_no INT DEFAULT 0,
    max_attempts INT DEFAULT 0,
    success TINYINT NOT NULL DEFAULT 0,
    timeout_hit TINYINT NOT NULL DEFAULT 0,
    latency_ms BIGINT DEFAULT 0,
    error_msg VARCHAR(500) DEFAULT NULL,
    detail VARCHAR(500) DEFAULT NULL,
    created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_ace_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI接口调用失败/超时/降级/恢复遥测记录';

-- ============================================================
-- 功能三：Redis 缓存优化扩展（缓存指标不落关系库，使用 Redis HASH zhitu:cache:metrics 与键空间前缀 zhitu:*）
-- 说明：
--   1) Redis 定位为内存缓存加速层，不作为核心业务原始数据的唯一存储；
--   2) 所有缓存 key 均设置 TTL（行为概览 300s、热门课程 600s、学生画像 Hash 1800s、排行榜 ZSet 120s 等）；
--   3) 数据更新时可调用 /api/cache/evict-behavior 或业务写入后主动失效，保证缓存与 TiDB/MongoDB 最终一致；
--   4) 单节点 Redis 容器（zhitu-redis）默认 allkeys-lru + AOF everysec，未配置副本/哨兵，不具备高可用自动切换。
-- ============================================================
