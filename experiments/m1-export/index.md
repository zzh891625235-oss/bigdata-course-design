# M1 导出素材索引（全部来自虚拟机 192.168.71.129 的 TiDB/MongoDB 实查，数字未加千分位）

- D:/桌面/大数据存储课程设计/experiments/m1-export\01_tidb_tables_rows_size.csv —— TiDB 全部表精确行数、数据大小MB、索引大小MB（来源 information_schema + COUNT(*)）。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\02_user_sample.csv —— user 表前 500 行原始字段抽样。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\03_student_profile_sample.csv —— student_profile 表前 500 行抽样。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\04_study_plan_sample.csv —— study_plan 表前 500 行抽样。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\05_notification_sample.csv —— notification 表前 500 行抽样。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\06_learning_behavior_log_oulad_sample.csv —— OULAD 真实学习日志表前 1000 行原始样本。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\07_learning_behavior_log_opt_sample.csv —— AUTO_RANDOM 对照表前 200 行样本。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\08_growth_record_big_text_sample.csv —— growth_record 最长 30 条大文本（前300字预览+真实字符数）。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\08b_growth_record_normal_sample.csv —— growth_record 普通记录前 200 行。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\09_learning_behavior_event_sample.csv —— learning_behavior_event 事件表前 1000 行（含 JSON extra_data）。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\10_event_top20_hot_users.csv —— 事件表 Top20 热点用户事件数与占比%。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\11_event_top20_hot_courses.csv —— 事件表 Top20 热门课程事件数与占比%。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\12_event_type_distribution.csv —— 7 种事件类型行数、占比%、平均时长秒、起止时间。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\13_oulad_top50_hot_resources.csv —— OULAD Top50 热点资源记录数与点击总量。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\14_oulad_module_presentation_dist.csv —— OULAD 各课程模块+开课期次行数、去重学生数、总点击。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\15b_autoinc_vs_autorandom_shard_dist.csv —— id>>58 主键高位分片桶(0~31)分布：自增全在桶0，AUTO_RANDOM 分散32桶。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
- D:/桌面/大数据存储课程设计/experiments/m1-export\19_cross_db_join_check.csv —— Mongo learning_event_context 抽10条按 eventId 回查 TiDB 的一致性核对。来源：TiDB/MongoDB 直接查询导出，小数点为英文句点。
