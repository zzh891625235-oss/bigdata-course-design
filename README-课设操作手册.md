# 智途AI · 大数据存储课程设计（独立课设项目）

> 本目录是**课程设计专用**，与传智杯比赛作品包（`智途AI-完整作品包-提交版 - 副本/智途AI-完整作品包/`）完全隔离。
> 比赛包里的任何文件都不要改；本目录的源码是从比赛版复制出来的副本，后续只在副本上改造。

## 一、目录结构

```
大数据存储课程设计/
├── README-课设操作手册.md         ← 本文件
├── docs/
│   └── 数据分布设计.md             ← 倾斜分布设计方法说明（热点 Key / 单调键 / 大 Value）
├── data-sources/
│   └── oulad/                     ← OULAD 真实公开数据集（Zip 46.7MB + 解压后 453MB，不进提交包）
│       ├── oulad-uci.zip
│       └── extracted/
│           ├── studentVle.csv     ← 10,655,280 行学习行为日志（导入 TiDB 用这个）
│           ├── studentInfo.csv / studentRegistration.csv / vle.csv ...
└── 源码/
    ├── database/
    │   ├── schema.sql             ← 比赛版的 12 张业务表
    │   ├── course-tables.sql      ← 课设新增：learning_behavior_log / learning_behavior_log_opt /
    │   │                            learning_behavior_event（学习行为事件表）
    │   └── majors.sql / data.sql / competition-seed.sql / bilibili-seed.sql
    ├── scripts/
    │   ├── requirements.txt       ← pymysql + pymongo
    │   ├── import-oulad.py        ← 导入 OULAD 1065 万行（断点续传）
    │   ├── gen-bigdata.py         ← 合成业务数据 + 学习行为事件（含倾斜、大 value，TiDB + MongoDB）
    │   ├── verify-data.py         ← 数据量 / 倾斜分布 / 存储空间验证（输出 JSON + Markdown）
    │   ├── bench.py               ← 并发压测（P50/P99 + 原始延迟 CSV）
    │   └── fault-drill.sh         ← TiKV leader 故障演练（Raft 选举观察 + 原始日志）
    ├── docker-compose-cluster.yml ← 3 PD + 3 TiKV + TiDB + MongoDB + 初始化容器
    └── backend/ frontend/ ...     ← 比赛版源码副本（本阶段尚未改动）
```

## 二、虚拟机要求

- Ubuntu 22.04 / 24.04，已装 Docker 与 `docker compose` 插件
- **建议 8 GB 内存、4 核 CPU、100 GB 磁盘**（3 副本 TiKV + MongoDB + 数据集解压）
- 放行端口：`4000`（TiDB）、`27017`（MongoDB）、`2379`（PD，故障演练脚本用）

## 三、操作步骤（在虚拟机里执行）

### 1. 传文件到虚拟机

把本目录整体传到虚拟机（排除 `源码/frontend/node_modules`）。保持 `源码/` 与 `data-sources/` 的相对位置不变，否则 `import-oulad.py` 默认路径会找不到 CSV。

### 2. 启动 3 副本集群

```bash
cd ~/大数据存储课程设计/源码
docker compose -f docker-compose-cluster.yml up -d
docker logs -f zhitu-db-init        # 看到「关系库初始化完成」后 Ctrl+C
docker compose -f docker-compose-cluster.yml ps
```

预期：`zhitu-pd1/2/3`、`zhitu-tikv1/2/3`、`zhitu-tidb`、`zhitu-mongo` 为 Up；`zhitu-db-init` 为 `Exited (0)`。
首次启动 3 个 PD 需要选举，TiDB 就绪通常要 30~90 秒，`db-init` 最多等 300 秒。

### 3. 安装 Python 依赖

```bash
cd ~/大数据存储课程设计/源码
pip install -r scripts/requirements.txt
```

### 4. 导入 OULAD 真实数据（1065 万行）

先小批量冒烟，再全量：

```bash
# 冒烟：10 万行，确认链路通
python3 scripts/import-oulad.py --limit 100000 --fresh

# 全量：默认表 learning_behavior_log（AUTO_INCREMENT 主键）
python3 scripts/import-oulad.py

# 对照表：导入 100 万行到 AUTO_RANDOM 表，用于写热点对比压测
python3 scripts/import-oulad.py --table learning_behavior_log_opt --limit 1000000 --fresh
```

- 全量约 1065 万行，预计 15~40 分钟（看虚拟机磁盘与 CPU）
- 中断后重跑同一条命令会自动从已导入行数续传
- 校验行数：`docker run --rm --network zhitu-cluster_default mysql:8.0 mysql -h tidb -P 4000 -uroot -e "SELECT COUNT(*) FROM zhitu_ai.learning_behavior_log"`

### 5. 生成合成业务数据（约 520 万 TiDB 行 + 110 万 Mongo 文档）

```bash
# 冒烟（约 1 分钟）
python3 scripts/gen-bigdata.py --users 1000 --study-plans 10000 --notifications 5000 \
    --growth 10000 --chats 5000 --events 20000 --event-contexts 2000

# 全量（默认参数：10 万用户 / 200 万打卡 / 100 万通知 / 100 万成长记录 /
#       100 万学习行为事件 / 100 万对话 / 10 万事件上下文）
python3 scripts/gen-bigdata.py

# 第一阶段只生成「学习行为事件」100 万条 + 10 万条上下文（其它数量为 0 则跳过）
python3 scripts/gen-bigdata.py --users 0 --study-plans 0 --notifications 0 \
    --growth 0 --chats 0 --events 1000000 --event-contexts 100000

# 想重新生成：--reset（清空三张业务表）、--reset-events（清空事件表）、
#             --reset-mongo（drop chat_message 与 learning_event_context）
```

含倾斜：
- `learning_behavior_event`：**30% 事件落在 5 个热点用户**、**40% 事件落在 5 门热门课程**；`event_id` 显式从 1 递增、`event_time` 从 2025-01-01 起按 650 天铺开，**单调递增**；7 种 `event_type`（COURSE_STUDY 32% / VIEW_COURSE 24% / CHECK_IN 12% / QUIZ_SUBMIT 10% / FAVORITE 6% / PLAN_COMPLETE 9% / COMPETITION_VIEW 7%），每条带合理的 `duration`、`device_type`、`extra_data` JSON。
- `study_plan` 70% 落在 5 个热点用户；`notification` 50% 落在热点；MongoDB `chat_message` 50% 落在热点；`growth_record` 1% 写入约 9~21 KB 的大 value；`chat_message` 0.5% 是 60 KB 以上的大文档；`learning_event_context` 0.5% 是 60~180 KB 的大文档（`rawPayload`）。
- 详细设计见 `docs/数据分布设计.md`。

### 6. 验证数据量与倾斜分布

```bash
python3 scripts/verify-data.py
# 可选：跳过 1065 万行 OULAD 的 GROUP BY 统计 / 跳过 Mongo 全表 $bsonSize 扫描
python3 scripts/verify-data.py --skip-oulad-skew --skip-mongo-size
```

输出：TiDB 各表行数与存储占用、MongoDB 各集合文档数与占用、Top5 用户与 Top5 课程占比、
`learning_behavior_event` 的 7 种类型分布、大 value 条数、业务数据总量是否 ≥ 100 万。
报告自动写入 `experiments/verify/verify-<时间戳>.json` 与 `.md`（可直接抄进课设报告）。

### 7. 并发压测（P50 / P99 + 原始日志）

```bash
# TiDB 热点读 vs 均匀读（各 30 秒、32 并发）
python3 scripts/bench.py --workload tidb_read --dist hot     --concurrency 32 --duration 30
python3 scripts/bench.py --workload tidb_read --dist uniform --concurrency 32 --duration 30

# TiDB 写入：自增主键表（单调键，热点） vs AUTO_RANDOM 表（打散）
python3 scripts/bench.py --workload tidb_write --table learning_behavior_log     --concurrency 32 --duration 30
python3 scripts/bench.py --workload tidb_write --table learning_behavior_log_opt --concurrency 32 --duration 30

# MongoDB 热点读 vs 均匀读
python3 scripts/bench.py --workload mongo_read --dist hot     --concurrency 32 --duration 30
python3 scripts/bench.py --workload mongo_read --dist uniform --concurrency 32 --duration 30
```

每次压测自动生成 `experiments/logs/<工作负载>-<分布/表>-<时间戳>/`：
- `latencies.csv`：每次操作的原始延迟（`ts_ms, thread, latency_ms, ok`）
- `summary.json`：P50/P90/P95/P99/P99.9、QPS、失败数
- 终端同时打印一行汇总，直接抄进报告表格

### 8. 故障演练（Raft 选举 + 原始日志）

```bash
bash scripts/fault-drill.sh
```

脚本会自动：记录 PD/TiKV store 的 leader 分布 → 启动探针容器每 0.5 秒点查 → `docker stop` 掉 leader 最多的 TiKV → 观察 30 秒 → 重启 → 再等 20 秒 → 保存所有原始日志。
产物在 `experiments/logs/fault-drill-<时间戳>/`：`drill.log`、`probe.csv`、`stores-*.json`、`zhitu-*.log`、`summary.txt`。

## 四、预期数据总览

| 数据 | 来源 | 数量 | 落库 |
| --- | --- | --- | --- |
| 学习行为日志 | OULAD `studentVle.csv` 全量 | 10,655,280 | TiDB `learning_behavior_log` |
| 对照表 | OULAD 前 100 万行 | 1,000,000 | TiDB `learning_behavior_log_opt` |
| 学习行为事件 | `gen-bigdata.py --events` | 1,000,000（可扩到 300 万） | TiDB `learning_behavior_event` |
| 合成用户 / 档案 | `gen-bigdata.py` | 各 100,000 | TiDB `user` / `student_profile` |
| 打卡 / 通知 / 成长记录 | `gen-bigdata.py` | 200 万 / 100 万 / 100 万 | TiDB `study_plan` / `notification` / `growth_record` |
| AI 对话文档 | `gen-bigdata.py` | 1,000,000 | MongoDB `chat_message`（含 0.5% 大文档） |
| 学习事件上下文 | `gen-bigdata.py --event-contexts` | 100,000 | MongoDB `learning_event_context`（含 0.5% 大文档） |

## 五、注意事项

1. **本机没有 Docker**，以上脚本和编排只做了语法/静态校验（YAML、内嵌 shell、Python 编译），**尚未在真实容器里跑过**。第一次在虚拟机执行时如果报错，把报错贴给我即可。
2. `learning_behavior_log_opt` 使用 TiDB 的 `AUTO_RANDOM`，**MySQL 8 不支持**，不要在 MySQL 上建这张表。
3. 若库里已有旧版 `course-tables.sql`（没有 `learning_behavior_event` 表），重新执行一次即可（`CREATE TABLE IF NOT EXISTS`，幂等）：`scripts/init-db.sh` 或 `mysql -h 127.0.0.1 -P 4000 -uroot < database/course-tables.sql`。
4. 课程设计报告尚未撰写；实验数据跑出来后，报告里的表格与图全部用 `experiments/` 下的真实结果填充。
5. 数据集不进提交包，提交时保留 `data-sources/` 在你自己的机器上即可；报告里注明 OULAD 来源与 CC-BY 4.0 许可。
