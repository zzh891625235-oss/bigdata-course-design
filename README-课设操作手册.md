# 课设操作手册（集群启动 → 数据导入 → 验证 → 本机联调）

本手册对应《基于 TiDB 与 MongoDB 的大学生成长行为异构数据存储与分析平台》课程设计，所有命令均已在虚拟机 `192.168.71.129` 与 Windows 本机实测通过。

## 一、目录与关键文件

```
大数据存储课程设计/
├── README.md                        ← 项目总览与 M1 实测结果
├── README-课设操作手册.md            ← 本文件
├── docs/数据分布设计.md              ← 热点 Key / 单调键 / 大 Value 生成设计公式
├── docs/数据库设计说明.md            ← 分工不可替代性论证表、表/集合/索引设计、跨库数据流
├── data-sources/
│   ├── README.md                    ← OULAD 数据集下载地址与放置说明
│   └── oulad/extracted/studentVle.csv  ← 本地放置（453MB，10,655,280 行，不进 Git）
├── experiments/
│   ├── verify/                      ← verify-data.py 输出的真实验证报告（.md + .json）
│   ├── m1-export/                   ← 从库中实查导出的 CSV / JSON / Excel 汇总
│   ├── fault-lab/                   ← 功能五受控演练导出的跨库 JSON、Agent 跨库工具证据与实跑报告
│   ├── bench-m3/                    ← 性能压测 CSV、SVG 对比图与原始 JSON 日志
│   └── 实验材料总索引.md            ← 课设五组必交实验材料逐项索引
└── 源码/
    ├── database/
    │   ├── schema.sql               ← 基础业务表（12 张关系表）
    │   ├── course-tables.sql        ← 课设表：learning_behavior_log / _opt / learning_behavior_event
    │   └── majors.sql / data.sql / competition-seed.sql / bilibili-seed.sql
    ├── scripts/
    │   ├── requirements.txt         ← Python 依赖（pymysql、pymongo）
    │   ├── import-oulad.py          ← OULAD CSV 批量导入（批次提交、支持 --fresh 重导）
    │   ├── gen-bigdata.py            ← 合成业务数据、8 字段事件与 Mongo 上下文（支持倾斜与大 Value）
    │   ├── verify-data.py           ← 行数 / 空间 / 倾斜 / 大 Value / 总量阈值自动验证
    │   ├── bench.py                 ← 性能压测脚本（并发、热点读、写入、延迟分位数）
    │   └── fault-drill.sh           ← TiKV Raft leader 故障切换演练脚本
    ├── docker-compose-cluster.yml   ← 3PD + 3TiKV + TiDB + MongoDB 集群编排
    └── tikv.toml                    ← TiKV 缓存与写缓冲内存上限
```

## 二、虚拟机环境要求

- Ubuntu（VMware 虚拟机），已安装 Docker 与 `docker compose` 插件，且当前用户在 `docker` 用户组（免 sudo 执行 docker）。
- 实测环境规格：8 核 CPU、11Gi 内存；独立 80GB 数据盘挂载于 `/data`，Docker `data-root` 配置为 `/data/docker`。
- 对 Windows 本机放行的端口：`4000`（TiDB SQL）、`27017`/`27018`/`27019`（MongoDB 三节点）、`2379`（PD API，故障演练与状态观测用）。

## 三、集群启动与初始化

### 1. 同步工程文件到虚拟机

将 `源码/`（不含 `node_modules`、`target`）与 `data-sources/oulad/extracted/studentVle.csv` 上传至虚拟机，保持如下相对路径：

```
~/大数据存储课程设计/
├── 源码/
└── data-sources/oulad/extracted/studentVle.csv
```

### 2. 准备容器镜像

正常联网环境下拉取对应镜像即可。若外网镜像拉取 TiKV 缓慢或卡死，可使用本地 TiUP 缓存的 `tikv-server` 二进制基于 `pingcap/tidb:v7.5.1` 构建本地镜像（详见 [源码/部署说明.md](源码/部署说明.md)），并将编排中的 TiKV 镜像 tag 对齐为 `v7.5.0`（与 TiDB/PD v7.5.1 兼容）。

### 3. 启动集群

```bash
cd ~/大数据存储课程设计/源码
docker compose -f docker-compose-cluster.yml up -d pd1 pd2 pd3 tikv1 tikv2 tikv3 tidb mongo mongo2 mongo3
sleep 35
bash scripts/init-mongo-replica.sh
docker compose -f docker-compose-cluster.yml ps
```

预期 `zhitu-pd1/2/3`、`zhitu-tikv1/2/3`、`zhitu-tidb`、`zhitu-mongo`、`zhitu-mongo2`、`zhitu-mongo3` 共 10 个数据库容器均为 `Up`（M4 起 MongoDB 为 3 节点副本集 `rs0`，端口 27017/27018/27019）。

检查 PD 中 3 个 TiKV store 是否全部在线：

```bash
curl -s http://127.0.0.1:2379/pd/api/v1/stores
```

### 4. 初始化数据库表与基础字典

可直接使用虚拟机自带的 `mysql` 客户端执行（无需额外拉取 mysql 镜像）：

```bash
cd ~/大数据存储课程设计/源码/database
for f in schema.sql majors.sql data.sql competition-seed.sql bilibili-seed.sql course-tables.sql; do
  echo "==> $f"
  /usr/bin/mysql -h 127.0.0.1 -P 4000 -uroot --default-character-set=utf8mb4 -e "source $f"
done
```

验证表结构：

```bash
/usr/bin/mysql -h 127.0.0.1 -P 4000 -uroot zhitu_ai -e "SHOW TABLES;"
```

### 5. 安装 Python 依赖

```bash
cd ~/大数据存储课程设计/源码
python3 -m pip install --user --break-system-packages -r scripts/requirements.txt
```

## 四、全量数据导入与验证

### 1. 先冒烟、后全量

```bash
cd ~/大数据存储课程设计/源码

# 冒烟：OULAD 前 5 万行 + 小规模合成数据
python3 scripts/import-oulad.py --limit 50000 --fresh --batch 4000
python3 scripts/gen-bigdata.py --users 5000 --study-plans 20000 --notifications 20000 \
  --growth 10000 --chats 10000 --events 50000 --event-contexts 10000 --batch 2000
python3 scripts/verify-data.py
```

冒烟验证通过后执行全量（`--fresh` / `--reset` 会先清空目标表再导入，**只能在课设专用库执行**）：

```bash
# 1) OULAD 全量 10,655,280 行 → learning_behavior_log（实测约 3.1 万行/秒，约 5~6 分钟）
python3 scripts/import-oulad.py --fresh --batch 4000

# 2) OULAD 前 100 万行 → AUTO_RANDOM 对照表 learning_behavior_log_opt（实测约 33 秒）
python3 scripts/import-oulad.py --table learning_behavior_log_opt --limit 1000000 --fresh --batch 4000

# 3) 合成全量数据（10 万用户/档案、200 万 study_plan、100 万通知、100 万成长记录、
#    100 万学习行为事件、100 万 Mongo 对话、10 万 Mongo 事件上下文）
python3 scripts/gen-bigdata.py --reset --reset-events --reset-mongo
```

注意：
- `gen-bigdata.py` 默认参数即为全量规模；如需扩容学习行为事件到 300 万，追加 `--events 3000000`（此时 `--reset-events` 会重置事件表）。
- `--reset` 会清空业务表后重建，重复执行不会产生手机号唯一键冲突（用户写入使用幂等 upsert）。

### 2. 运行分布与规模验证

```bash
python3 scripts/verify-data.py
```

验证内容：TiDB 各表精确行数与数据/索引占用、MongoDB 文档数与 `$bsonSize` 大文档统计、Top5 用户与 Top5 课程热点占比、7 种事件类型分布、`event_id` 连续性、OULAD 资源集中度、`growth_record` 大文本统计、业务数据总量是否 ≥100 万。输出自动写入 `experiments/verify/verify-<时间戳>.md` 与 `.json`。

## 五、从 Windows 本机启动后端与前端连接虚拟机数据库

在 Windows PowerShell 中执行（路径替换为本机课设目录）：

```powershell
cd <课设目录>\源码\backend
$env:DB_HOST="192.168.71.129"
$env:DB_PORT="4000"
$env:DB_NAME="zhitu_ai"
$env:DB_PASSWORD=""
$env:MONGO_URI="mongodb://192.168.71.129:27017,192.168.71.129:27018,192.168.71.129:27019/zhitu_ai?replicaSet=rs0&w=majority"
$env:PD_URL="http://192.168.71.129:2379"              # 功能五：PD 集群监控与 Region Raft 元数据接口
$env:VM_SSH_TARGET="zzh@192.168.71.129"              # 功能五：容器状态 docker inspect 与受控停机/恢复
mvn spring-boot:run
```

后端默认监听 `8080` 端口。另开一个终端启动前端：

```powershell
cd <课设目录>\源码\frontend
npm install   # 首次运行
npm run dev
```

> 说明：执行过全量合成数据重置后，`user` 表内包含 10 万个合成用户账号，抽样账号可在 `experiments/m1-export/02_user_sample.csv` 中查看。

### 一键启动脚本与 SSH 免密准备

1. `源码/start.bat`（Windows 双击）、`源码/scripts/start-dev.ps1` 与 `源码/scripts/start-dev.sh` 默认已指向课设 VM 环境（`DB_HOST=192.168.71.129`、Mongo 三节点 `replicaSet=rs0&w=majority`、`PD_URL=http://192.168.71.129:2379`、`VM_SSH_TARGET=zzh@192.168.71.129`），均支持在运行前用环境变量覆盖。
2. 功能五的容器在线状态采集与受控故障演练通过本机 SSH 执行远端 `docker` 命令实现。首次使用需配置本机到 VM 的 SSH 免密登录（Git Bash 执行）：
   ```bash
   ssh-keygen -t ed25519 -N "" -f ~/.ssh/id_ed25519   # 若已有密钥可跳过
   ssh-copy-id zzh@192.168.71.129                     # 或手动将公钥追加到 VM ~/.ssh/authorized_keys
   ssh -o BatchMode=yes zzh@192.168.71.129 "docker ps --format '{{.Names}}'"   # 验证免密且免 sudo docker 可用
   ```
3. 功能二与功能五新增表全部收录于 `源码/database/course-tables.sql`（`storage_bench_record`、`fault_experiment_record`、`raft_fault_probe`、`ai_call_event`），后端服务启动时也会幂等自检补表/补索引。

## 六、单元测试与代码质量

在 `源码/backend` 目录执行：

```bash
mvn test
```

数据脚本本身的语法检查：

```bash
python3 -m py_compile scripts/import-oulad.py scripts/gen-bigdata.py scripts/verify-data.py scripts/bench.py
```

> 全量单元测试当前为 **170 个测试用例全部通过**。注意：在运行 `mvn test` 前请先停止 `mvn spring-boot:run`，避免两者争抢 `target/classes`。

## 七、五大核心功能与演示入口速查

| 功能 | 页面路由 | 关键后端接口 |
|---|---|---|
| 首页数据库状态与核心指标 | `/home` | `GET /api/distributed/summary` |
| 功能一：百万级学习行为分析 | `/home/behavior`（行为分析） | `GET /api/analytics/behavior/overview`、`/contexts` |
| 功能二：存储性能测试 | `/home/storage-bench`（存储测试） | `/api/storage/bench/batch-write`、`/read-test`、`/concurrency-suite`、`/hotspot-suite`、`/bigdoc`、`/space`、`/history` |
| 功能三：跨库 AI 动态学习规划 | `/home/plan`（AI成长规划） | `POST /api/ai/generate-plan`、`/api/plan/feedback`、`/plan/versions`、`/plan/compare` |
| 功能四：成长档案跨库分析 | `/home/growth`、`/home/resume` | `GET /api/growth/cross-summary`、`POST /archive-snapshot`、`/archive-compare` |
| 功能五：分布式监控与容错演练 | `/home/distributed`（分布式实验，第 13 个导航项） | `GET /api/distributed/overview`、`/mongo-rs`、`/experiments/**`、`POST /api/distributed/experiments/{tikv-raft,mongo-rs,ai-degradation}` |
| AI 助手跨库工具 | `/home/assistant`（AI助手）或直接调工具接口 | `GET /api/agent/tools`（含 `get_cross_db_insight`）、`POST /api/agent/tools/invoke` |
| 数据分析（倾斜与行为统计） | `/home/oulad-analytics`（数据分析） | `GET /api/analytics/oulad/dashboard`、`/student` |

详细演示话术与实测数据见 `报告与答辩/系统运行及演示说明.md` 和 `docs/数据库设计说明.md`。
