-- =============================================================
-- OULAD 大数据分析与跨表关联维表（课设「数据分析中心」专用）
-- 数据来源：OULAD 官方压缩包内 vle.csv / studentInfo.csv / courses.csv
-- 与 learning_behavior_log（10,655,280 行真实点击明细）配合分析
-- =============================================================

CREATE TABLE IF NOT EXISTS oulad_vle_resource (
  id_site BIGINT NOT NULL COMMENT 'OULAD id_site 资源编号（全局唯一）',
  code_module VARCHAR(16) NOT NULL COMMENT '课程模块编码',
  code_presentation VARCHAR(16) NOT NULL COMMENT '开课期次',
  activity_type VARCHAR(40) NOT NULL COMMENT '资源活动类型，如 oucontent/forumng/quiz/resource',
  week_from VARCHAR(8) DEFAULT NULL COMMENT '资源开放起始周（原数据 ? 记为 NULL）',
  week_to VARCHAR(8) DEFAULT NULL COMMENT '资源开放截止周',
  PRIMARY KEY (id_site),
  KEY idx_module_pres (code_module, code_presentation),
  KEY idx_activity_type (activity_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='OULAD VLE 学习资源维表（6364 行）';

CREATE TABLE IF NOT EXISTS oulad_student_info (
  id BIGINT NOT NULL AUTO_INCREMENT,
  code_module VARCHAR(16) NOT NULL,
  code_presentation VARCHAR(16) NOT NULL,
  id_student BIGINT NOT NULL COMMENT 'OULAD 匿名学生编号',
  gender VARCHAR(4) DEFAULT NULL COMMENT '性别 M/F',
  region VARCHAR(64) DEFAULT NULL COMMENT '所在地区',
  highest_education VARCHAR(64) DEFAULT NULL COMMENT '入学前最高学历',
  imd_band VARCHAR(16) DEFAULT NULL COMMENT '地区 deprivation 指数分档（原数据 ? 记为 Unknown）',
  age_band VARCHAR(16) DEFAULT NULL COMMENT '年龄段',
  num_of_prev_attempts INT DEFAULT NULL COMMENT '过往修读次数',
  studied_credits INT DEFAULT NULL COMMENT '修读学分数',
  disability VARCHAR(4) DEFAULT NULL COMMENT '是否残障 Y/N',
  final_result VARCHAR(20) DEFAULT NULL COMMENT '学业结局：Pass/Fail/Distinction/Withdrawn',
  PRIMARY KEY (id),
  UNIQUE KEY uk_course_student (code_module, code_presentation, id_student),
  KEY idx_student_id (id_student),
  KEY idx_final_result (final_result)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='OULAD 学生学籍与学业结局维表（32593 行）';

CREATE TABLE IF NOT EXISTS oulad_course (
  id BIGINT NOT NULL AUTO_INCREMENT,
  code_module VARCHAR(16) NOT NULL,
  code_presentation VARCHAR(16) NOT NULL,
  module_presentation_length INT NOT NULL COMMENT '课程持续天数',
  PRIMARY KEY (id),
  UNIQUE KEY uk_module_pres (code_module, code_presentation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='OULAD 课程期次长度表（22 行）';
