#!/usr/bin/env bash
# ============================================================
# 智途AI · 大数据存储课程设计 —— TiKV Leader 故障演练（Raft 选举观察）
#
# 运行环境：与 docker-compose-cluster.yml 同机（宿主机已装 docker，集群容器在跑）
#
# 做什么：
#   1. 记录演练前 PD 成员、TiKV 各 store 的 leader_count / region_count；
#   2. 启动一个探针容器，每 0.5s 对 learning_behavior_log 做跨 Region 点查并记 OK/FAIL；
#   3. 找到 leader 最多的 TiKV 容器并 docker stop（模拟节点宕机）；
#   4. 观察 30s：探针延迟/错误、PD store 状态与日志；
#   5. docker start 恢复节点，再等 20s，验证写入与查询恢复；
#   6. 把 PD / TiKV / TiDB 原始日志与快照全部保存到 logs 目录。
#
# 用法：
#   bash scripts/fault-drill.sh
#   可用环境变量覆盖：PD_EXPOSE_PORT（默认 2379）、TIKV_STOP_SECONDS（默认 30）
#
# 产出（默认 课程设计目录/experiments/logs/fault-drill-<时间戳>/）：
#   drill.log           本脚本完整输出
#   probe.csv           探针原始记录（时间戳, OK/FAIL）
#   stores-before.json / stores-after.json / stores-recovered.json
#   leader-before.json / members-before.json
#   tikv-*.log  pd-*.log  tidb.log   事件窗口的原始容器日志
#   summary.txt         关键结论汇总
# ============================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
LOG_ROOT="${ROOT_DIR}/../experiments/logs"
TS="$(date +%Y%m%d-%H%M%S)"
LOGDIR="${LOG_ROOT}/fault-drill-${TS}"
mkdir -p "$LOGDIR"

PD_PORT="${PD_EXPOSE_PORT:-2379}"
PD_URL="http://127.0.0.1:${PD_PORT}"
NETWORK="${NETWORK:-zhitu-cluster_default}"
MYSQL_IMAGE="${MYSQL_IMAGE:-mysql:8.0}"
STOP_SECONDS="${TIKV_STOP_SECONDS:-30}"
RECOVER_SECONDS="${TIKV_RECOVER_SECONDS:-20}"

exec > >(tee -a "${LOGDIR}/drill.log") 2>&1

log() { echo "[$(date '+%H:%M:%S')] $*"; }

if ! command -v docker >/dev/null 2>&1; then
  log "未找到 docker 命令，请在本机（或集群宿主机）执行本脚本"
  exit 1
fi
if ! docker inspect zhitu-pd1 >/dev/null 2>&1; then
  log "未找到集群容器 zhitu-pd1，请先在 源码/ 目录执行："
  log "  docker compose -f docker-compose-cluster.yml up -d"
  exit 1
fi
if ! curl -fsS "${PD_URL}/pd/api/v1/leader" >/dev/null 2>&1; then
  log "无法访问 PD API ${PD_URL}，请确认 PD_EXPOSE_PORT 与集群状态"
  exit 1
fi

# 在容器网络内执行 SQL（复用 mysql 镜像里的客户端）
run_sql() {
  docker run --rm --network "$NETWORK" "$MYSQL_IMAGE" \
    mysql -h tidb -P 4000 -uroot --default-character-set=utf8mb4 -N -B -e "$1" 2>/dev/null
}

store_table() {
  # 参数：stores json 文件
  python3 - "$1" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
stores = d.get("stores", [])
rows = []
for s in stores:
    st = s.get("store", {}) or {}
    status = s.get("status", {}) or {}
    rows.append((st.get("address", "?"), status.get("leader_count", 0) or 0,
                 status.get("region_count", 0) or 0, st.get("state_name", "?")))
rows.sort(key=lambda x: -x[1])
print("%-22s %12s %12s  %s" % ("store", "leader_cnt", "region_cnt", "state"))
for r in rows:
    print("%-22s %12s %12s  %s" % r)
PY
}

snapshot_pd() {
  local name="$1"
  curl -fsS "${PD_URL}/pd/api/v1/leader" -o "${LOGDIR}/leader-${name}.json" || true
  curl -fsS "${PD_URL}/pd/api/v1/members" -o "${LOGDIR}/members-${name}.json" || true
  curl -fsS "${PD_URL}/pd/api/v1/stores" -o "${LOGDIR}/stores-${name}.json" || true
  log "---- PD store 状态（${name}）----"
  store_table "${LOGDIR}/stores-${name}.json"
}

log "========== TiKV Leader 故障演练开始（$(date '+%F %T')）=========="
log "日志目录：${LOGDIR}"

# 0) 数据量自检
DATA_COUNT="$(run_sql 'SELECT COUNT(*) FROM zhitu_ai.learning_behavior_log' || echo 'ERR')"
log "演练前 learning_behavior_log 行数：${DATA_COUNT}"
if [ "$DATA_COUNT" = "0" ]; then
  log "[提示] 表为空，探针查询不会触达真实数据；建议先执行 import-oulad.py"
fi

# 1) 演练前快照
snapshot_pd before

# 选择 leader 最多的 TiKV 容器
LEADER_STORE="$(python3 - "${LOGDIR}/stores-before.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
best, best_cnt = None, -1
for s in d.get("stores", []):
    st = s.get("store", {}) or {}
    status = s.get("status", {}) or {}
    cnt = status.get("leader_count", 0) or 0
    if cnt > best_cnt:
        best, best_cnt = st.get("address", ""), cnt
print(best.split(":")[0] if best else "")
PY
)"
if [ -z "$LEADER_STORE" ]; then
  LEADER_STORE="tikv1"
  log "[警告] 未能从 PD API 解析 leader 最多的 store，回退选择 tikv1"
fi
LEADER_CONTAINER="zhitu-${LEADER_STORE}"
if ! docker inspect "$LEADER_CONTAINER" >/dev/null 2>&1; then
  log "[警告] 未找到容器 ${LEADER_CONTAINER}（如为多机部署请手动指定），回退 zhitu-tikv1"
  LEADER_CONTAINER="zhitu-tikv1"
fi
log "被选为演练目标的 TiKV leader 节点：${LEADER_CONTAINER}"

# 2) 启动探针容器（独立容器，持续点查并记录）
touch "${LOGDIR}/probe.csv"
chmod 666 "${LOGDIR}/probe.csv"
chmod 777 "${LOGDIR}"
rm -f "${LOGDIR}/stop-probe"
docker rm -f zhitu-probe >/dev/null 2>&1 || true
docker run -d --name zhitu-probe --network "$NETWORK" -v "${LOGDIR}:/logs" --entrypoint sh "$MYSQL_IMAGE" -c '
  while [ ! -f /logs/stop ]; do
    ts=$(date +%s.%N)
    if mysql -h tidb -P 4000 -uroot -N -B -e "SELECT COUNT(*) FROM zhitu_ai.learning_behavior_log WHERE id IN (1,1000001,2000001,3000001,4000001,5000001,6000001,7000001,8000001,9000001,10000001)" >/dev/null 2>&1; then
      echo "$ts,OK" >> /logs/probe.csv
    else
      echo "$ts,FAIL" >> /logs/probe.csv
    fi
    sleep 0.5
  done
' >/dev/null
log "探针已启动，预热 5 秒 ..."
sleep 5
BASELINE_OK="$(grep -c ',OK$' "${LOGDIR}/probe.csv" 2>/dev/null || true)"
BASELINE_FAIL="$(grep -c ',FAIL$' "${LOGDIR}/probe.csv" 2>/dev/null || true)"
log "预热期探针：OK=${BASELINE_OK} FAIL=${BASELINE_FAIL}"

# 3) 制造故障：停掉 leader 节点
KILL_TS="$(date +%s)"
log ">>> 执行 docker stop ${LEADER_CONTAINER}（模拟 TiKV 节点宕机）..."
docker stop "$LEADER_CONTAINER" >/dev/null
log "已停止，观察 ${STOP_SECONDS}s ..."
sleep "$STOP_SECONDS"
snapshot_pd after

# 4) 恢复节点
RECOVER_TS="$(date +%s)"
log ">>> 执行 docker start ${LEADER_CONTAINER}（恢复节点）..."
docker start "$LEADER_CONTAINER" >/dev/null
log "等待 ${RECOVER_SECONDS}s 恢复 ..."
sleep "$RECOVER_SECONDS"
snapshot_pd recovered

# 5) 停止探针
touch "${LOGDIR}/stop-probe"
sleep 1
docker rm -f zhitu-probe >/dev/null 2>&1 || true

# 6) 采集原始日志（事件窗口前后）
SINCE="$(python3 - "$KILL_TS" <<'PY'
import sys, datetime
print(datetime.datetime.fromtimestamp(int(sys.argv[1]) - 30).strftime("%Y-%m-%dT%H:%M:%S"))
PY
)"
log "采集容器原始日志（since=${SINCE}）..."
for c in zhitu-pd1 zhitu-pd2 zhitu-pd3 zhitu-tikv1 zhitu-tikv2 zhitu-tikv3 zhitu-tidb; do
  if docker inspect "$c" >/dev/null 2>&1; then
    docker logs --since "$SINCE" "$c" > "${LOGDIR}/${c}.log" 2>&1 || true
  fi
done

# 7) 恢复后验证 SQL 写入与查询
log "恢复后验证 SQL："
run_sql "SELECT 1 AS alive" || true
run_sql "INSERT INTO zhitu_ai.notification (user_id, title, content, is_read) VALUES (1, 'fault-drill', '节点故障演练后写入验证', 0)" && log "  写入成功" || log "  写入失败（可稍后重试）"
run_sql "SELECT COUNT(*) FROM zhitu_ai.learning_behavior_log WHERE id = 1" || true

# 8) 汇总探针时间线
python3 - "${LOGDIR}" "$KILL_TS" "$RECOVER_TS" <<'PY' | tee "${LOGDIR}/summary.txt"
import sys, os
logdir, kill_ts, rec_ts = sys.argv[1], float(sys.argv[2]), float(sys.argv[3])
rows = []
with open(os.path.join(logdir, "probe.csv"), encoding="utf-8") as fh:
    for line in fh:
        parts = line.strip().split(",")
        if len(parts) == 2:
            try:
                rows.append((float(parts[0]), parts[1]))
            except ValueError:
                pass
before = [r for r in rows if r[0] < kill_ts]
during = [r for r in rows if kill_ts <= r[0] < rec_ts]
after = [r for r in rows if r[0] >= rec_ts]
def stat(rs):
    ok = sum(1 for _, s in rs if s == "OK")
    fail = sum(1 for _, s in rs if s == "FAIL")
    return "%d 次（OK=%d, FAIL=%d）" % (len(rs), ok, fail)
print("探针记录：总 %d 次" % len(rows))
print("  故障前：%s" % stat(before))
print("  停止期间：%s" % stat(during))
print("  恢复之后：%s" % stat(after))
if during:
    fails = [t for t, s in during if s == "FAIL"]
    if fails:
        print("  停止期间失败窗口：%.1fs ~ %.1fs（相对 stop 时刻 %.1fs 起）" % (
            fails[0] - kill_ts, fails[-1] - kill_ts, fails[0] - kill_ts))
    else:
        print("  停止期间探针全部成功：3 副本下 Raft 已完成 leader 切换，业务侧无感知")
PY

log "========== 演练完成，产物目录：${LOGDIR} =========="
