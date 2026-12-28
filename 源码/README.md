# 源码工程说明 —— 基于 TiDB 与 MongoDB 的大学生成长行为异构数据存储与分析平台

本目录是《大数据存储实践》课程设计的代码工程，承载异构存储平台的业务后端、前端界面、容器编排、数据库脚本与实验脚本。

- 项目总览与实测数据：见上级目录 [../README.md](../README.md)
- 完整操作手册：见上级目录 [../README-课设操作手册.md](../README-课设操作手册.md)
- 跨机部署细节：见 [部署说明.md](部署说明.md)
- 课程设计技术方案：见 [docs/课程设计技术方案.md](docs/课程设计技术方案.md)

## 1. 技术栈

- **后端**：Java 17、Spring Boot 2.7.18、MyBatis-Plus（连 TiDB，走 MySQL 协议）、Spring Data MongoDB（连 MongoDB）、JWT 鉴权
- **前端**：Vue 3 + Vite
- **分布式存储**：TiDB v7.5.1（PD ×3 + TiKV ×3 + SQL 层）+ MongoDB 8.0
- **数据与实验脚本**：Python 3（`pymysql`、`pymongo`）

## 2. 工程目录

```
backend/                        Spring Boot 后端工程（Maven）
  src/main/java/com/zhitu/ai/   业务接口、AI 工具、Mongo 文档模型与仓储
  src/main/resources/
    application.yml             数据源与 AI 配置（全部支持环境变量覆盖，默认连 127.0.0.1）
    db/                         应用内置演示数据
  src/test/java/                单元测试
frontend/                       Vue 3 + Vite 前端工程
database/
  schema.sql                    基础关系表结构
  course-tables.sql             课设新增：learning_behavior_log、learning_behavior_log_opt、learning_behavior_event
  majors.sql / data.sql / competition-seed.sql / bilibili-seed.sql   字典与业务种子数据
docker-compose-cluster.yml      虚拟机多节点集群编排（3PD + 3TiKV + TiDB + MongoDB）
docker-compose-db.yml           轻量双库编排（单 TiDB + MongoDB）
docker-compose.yml              全栈容器编排（数据库 + 后端 + 前端）
tikv.toml                       TiKV 缓存/写缓冲限制（3 实例同机部署防爆内存）
scripts/                        数据导入、生成、验证、压测、故障演练与启动脚本
docs/                           课设技术方案、架构、数据库、API、部署等技术文档
experiments/                    在虚拟机执行实验时生成的导入与压测原始日志
```

## 3. 连接配置（环境变量）

| 环境变量 | 本机默认值 | 连接虚拟机集群时的值 |
| --- | --- | --- |
| `DB_HOST` | `127.0.0.1` | `192.168.71.129`（按实际虚拟机 IP 修改） |
| `DB_PORT` | `4000` | `4000` |
| `DB_NAME` | `zhitu_ai` | `zhitu_ai` |
| `DB_PASSWORD` | 空 | 空（默认 root 无密码） |
| `MONGO_URI` | `mongodb://127.0.0.1:27017/zhitu_ai` | `mongodb://192.168.71.129:27017,192.168.71.129:27018,192.168.71.129:27019/zhitu_ai?replicaSet=rs0&w=majority` |
| `AI_API_KEY` | 空（使用本地离线模板降级） | 按需配置，留空也能正常运行 |

## 4. 脚本速查（均在 `scripts/` 下）

| 脚本 | 用途 |
| --- | --- |
| `import-oulad.py` | 将 OULAD `studentVle.csv` 导入 TiDB；`--table` 指定目标表，`--limit` 限行数，`--fresh` 清空重导，`--batch` 批大小 |
| `gen-bigdata.py` | 合成用户/档案/计划/通知/成长记录/对话，以及 `learning_behavior_event` 和 `learning_event_context`；含 `--reset`、`--reset-events`、`--reset-mongo` |
| `verify-data.py` | 只读校验数据量、空间、热点倾斜、事件类型分布与大文档占比，生成 Markdown + JSON 报告 |
| `bench.py` | 并发压测脚本，输出 QPS、P50/P90/P95/P99 延迟与原始延迟 CSV |
| `fault-drill.sh` | TiKV Raft leader 故障切换与恢复数据探针演练 |
| `init-db.sh` / `init-db.ps1` | 自动执行 6 个 SQL 初始化脚本 |

> 压测、故障演练与性能统计模块会随 M3、M4 阶段继续扩展并在对应目录归档原始日志。
