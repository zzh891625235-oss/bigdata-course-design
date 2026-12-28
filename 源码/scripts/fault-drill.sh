#!/usr/bin/env bash
# ============================================================
# 《大数据存储实践》课程设计 M4 —— TiKV Raft Leader 故障切换演练
#
# 运行环境：在运行 Docker 集群的 Ubuntu 虚拟机宿主机上执行（bash fault-drill.sh）
#   依赖：docker、curl、python3、宿主机 mysql 客户端
#
# 流程：
#   1. 核对业务表行数，建立专用探针表 fault_probe_tidb，采集演练前 PD stores/leader 快照；
#   2. 启动宿主机读写探针（每 0.2s 写入 1 行探针表并点查业务表，记录 epoch_ms,status,latency_ms）；
#   3. 预热 5s 后 docker stop 当前 Region Leader 最多的 TiKV 节点（模拟节点宕机）；
#   4. 持续观察 STOP_SECONDS 秒（默认 25s），采集停止后 PD stores 快照；
#   5. docker start 恢复节点，继续观察 RECOVER_SECONDS 秒（默认 25s）；
#   6. 抓取 PD / TiKV / TiDB 原始容器日志与 Raft 选举关键日志摘录，核对恢复后数据与业务行数。
#
# 环境变量可覆盖：PD_PORT(默认2379)、OUT_DIR、TIKV_STOP_SECONDS、TIKV_RECOVER_SECONDS
# ============================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
TS="$(date +%Y%m%d-%H%M%S)"
LOGDIR="${OUT_DIR:-${ROOT_DIR}/../experiments/m4-tikv/raw/fault-drill-${TS}}"
mkdir -p "${LOGDIR}/containers"

PD_URL="http://127.0.0.1:${PD_PORT:-2379}"
STOP_SECONDS="${TIKV_STOP_SECONDS:-25}"
RECOVER_SECONDS="${TIKV_RECOVER_SECONDS:-25}"

exec > >(tee -a "${LOGDIR}/drill.log") 2>&1
log() { echo "[$(date '+%H:%M:%S')] $*"; }

sql() { mysql -h127.0.0.1 -P4000 -uroot --connect-timeout=3 zhitu_ai -N -B -e "$1" 2>/dev/null; }

if ! curl -fsS "${PD_URL}/pd/api/v1/leader" >/dev/null 2>&1; then
  log "错误：无法访问 PD API ${PD_URL}"
  exit 1
fi
if ! docker inspect zhitu-pd1 >/dev/null 2>&1; then
  log "错误：未找到 zhitu-pd1 容器"
  exit 1
fi

snapshot_pd() {
  local tag="$1"
  curl -fsS "${PD_URL}/pd/api/v1/leader"  -o "${LOGDIR}/leader-${tag}.json"  || true
  curl -fsS "${PD_URL}/pd/api/v1/stores"  -o "${LOGDIR}/stores-${tag}.json"  || true
  curl -fsS "${PD_URL}/pd/api/v1/members" -o "${LOGDIR}/members-${tag}.json" || true
  python3 - "${LOGDIR}/stores-${tag}.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
rows = []
for s in d.get("stores", []):
    st, status = s.get("store", {}), s.get("status", {})
    rows.append((st.get("address", "?"), st.get("state_name", "?"), status.get("leader_count", 0) or 0, status.get("region_count", 0) or 0))
rows.sort(key=lambda r: -r[2])
print("store                 state        leaders   regions")
for r in rows:
    print("%-22s %-12s %7d %9d" % r)
PY
}

log "========== TiKV Raft Leader 故障演练开始（$(date '+%F %T')）=========="
log "产物目录：${LOGDIR}"

BIZ_CNT_BEFORE="$(sql 'SELECT COUNT(*) FROM learning_behavior_event' || echo ERR)"
LOG_CNT_BEFORE="$(sql 'SELECT COUNT(*) FROM learning_behavior_log' || echo ERR)"
log "演练前 learning_behavior_event 行数=${BIZ_CNT_BEFORE}，learning_behavior_log 行数=${LOG_CNT_BEFORE}"

sql "CREATE TABLE IF NOT EXISTS fault_probe_tidb (id BIGINT AUTO_INCREMENT PRIMARY KEY, probe_ts DOUBLE NOT NULL, created_at BIGINT NOT NULL)" || { log "创建探针表失败"; exit 1; }

snapshot_pd before

LEADER_STORE="$(python3 - "${LOGDIR}/stores-before.json" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
best, cnt_max = "", -1
for s in d.get("stores", []):
    st, status = s.get("store", {}), s.get("status", {})
    if st.get("state_name") != "Up":
        continue
    c = status.get("leader_count", 0) or 0
    if c > cnt_max:
        best, cnt_max = st.get("address", ""), c
print(best.split(":")[0])
PY
)"
LEADER_CONTAINER="zhitu-${LEADER_STORE}"
docker inspect "${LEADER_CONTAINER}" >/dev/null 2>&1 || LEADER_CONTAINER="zhitu-tikv1"
log "选定 Leader 最多的 TiKV 容器：${LEADER_CONTAINER}（store=${LEADER_STORE}）"

# 启动读写探针（直接跑在宿主机后台，避免 docker exec/run 启动开销污染延迟）
rm -f "${LOGDIR}/stop"
: > "${LOGDIR}/probe.csv"
(
  while [ ! -f "${LOGDIR}/stop" ]; do
    t0=$(date +%s%3N)
    if mysql -h127.0.0.1 -P4000 -uroot --connect-timeout=2 zhitu_ai -N -B -e \
      "INSERT INTO fault_probe_tidb (probe_ts, created_at) VALUES (UNIX_TIMESTAMP(NOW(6)), UNIX_TIMESTAMP()); SELECT event_id FROM learning_behavior_event WHERE event_id IN (1, 50001, 100001, 200001, 300001);" >/dev/null 2>&1; then
      st="OK"
    else
      st="FAIL"
    fi
    t1=$(date +%s%3N)
    echo "${t0},${st},$((t1 - t0))" >> "${LOGDIR}/probe.csv"
    sleep 0.2
  done
) &
PROBE_PID=$!

log "探针已启动（PID=${PROBE_PID}），预热 5 秒..."
sleep 5
log "预热完成：已记录 $(wc -l < "${LOGDIR}/probe.csv") 条探针"

KILL_MS=$(date +%s%3N)
echo "$KILL_MS" > "${LOGDIR}/kill_epoch_ms.txt"
log ">>> docker stop ${LEADER_CONTAINER} 开始于 epoch_ms=${KILL_MS}"
docker stop "${LEADER_CONTAINER}" >/dev/null

# 故障期间每 3 秒记录一次存活 TiKV 的 leader_count 变化
for i in $(seq 1 $((STOP_SECONDS / 3))); do
  sleep 3
  curl -fsS "${PD_URL}/pd/api/v1/stores" -o "${LOGDIR}/stores-during-${i}.json" 2>/dev/null || true
done
snapshot_pd during

REC_MS=$(date +%s%3N)
echo "$REC_MS" > "${LOGDIR}/recover_epoch_ms.txt"
log ">>> docker start ${LEADER_CONTAINER} 开始于 epoch_ms=${REC_MS}"
docker start "${LEADER_CONTAINER}" >/dev/null
sleep "$RECOVER_SECONDS"
snapshot_pd recovered

touch "${LOGDIR}/stop"
wait "${PROBE_PID}" 2>/dev/null || true
log "探针结束，共 $(wc -l < "${LOGDIR}/probe.csv") 条记录"

# 采集容器原始日志
SINCE=$(python3 -c "import datetime; print(datetime.datetime.fromtimestamp($KILL_MS/1000 - 60).strftime('%Y-%m-%dT%H:%M:%S'))")
log "采集容器原始日志（since=${SINCE}）..."
for c in zhitu-pd1 zhitu-pd2 zhitu-pd3 zhitu-tikv1 zhitu-tikv2 zhitu-tikv3 zhitu-tidb; do
  if docker inspect "$c" >/dev/null 2>&1; then
    docker logs --since "$SINCE" "$c" > "${LOGDIR}/containers/${c}.log" 2>&1 || true
  fi
done
grep -ihE "elect|leader|raft|region.*down|peer.*remove|store.*unavailable" "${LOGDIR}"/containers/zhitu-pd*.log "${LOGDIR}"/containers/zhitu-tikv*.log > "${LOGDIR}/raft-events-excerpt.log" 2>/dev/null || true

BIZ_CNT_AFTER="$(sql 'SELECT COUNT(*) FROM learning_behavior_event' || echo ERR)"
PROBE_ROWS="$(sql 'SELECT COUNT(*) FROM fault_probe_tidb' || echo ERR)"
echo "BIZ_CNT_BEFORE=${BIZ_CNT_BEFORE}"  > "${LOGDIR}/counts.txt"
echo "BIZ_CNT_AFTER=${BIZ_CNT_AFTER}"    >> "${LOGDIR}/counts.txt"
echo "LOG_CNT_BEFORE=${LOG_CNT_BEFORE}"  >> "${LOGDIR}/counts.txt"
echo "PROBE_TABLE_ROWS=${PROBE_ROWS}"    >> "${LOGDIR}/counts.txt"
log "恢复后业务表 learning_behavior_event 行数=${BIZ_CNT_AFTER}，探针表累计写入=${PROBE_ROWS} 行"

python3 - "${LOGDIR}" <<'PY' | tee "${LOGDIR}/summary.txt"
import sys, os, statistics
logdir = sys.argv[1]
kill_ms = int(open(os.path.join(logdir, "kill_epoch_ms.txt")).read().strip())
rec_ms = int(open(os.path.join(logdir, "recover_epoch_ms.txt")).read().strip())
rows = []
for line in open(os.path.join(logdir, "probe.csv")):
    p = line.strip().split(",")
    if len(p) == 3:
        rows.append((int(p[0]), p[1], int(p[2])))

def stat(rs, label):
    ok = sum(1 for r in rs if r[1] == "OK")
    fail = sum(1 for r in rs if r[1] == "FAIL")
    lat = [r[2] for r in rs if r[1] == "OK"]
    p50 = statistics.median(lat) if lat else 0
    p99 = sorted(lat)[int(len(lat)*0.99)] if lat else 0
    print("%s: 样本=%d, OK=%d, FAIL=%d, 成功率=%.2f%%, 延迟P50=%dms, P99=%dms" % (
        label, len(rs), ok, fail, 100.0*ok/len(rs) if rs else 100, p50, p99))

print("TiKV Raft Leader 故障演练探针统计（探针内容：单行 INSERT + 业务表点查）")
print("kill 时刻=%d, start 恢复时刻=%d, 故障持续=%.1fs" % (kill_ms, rec_ms, (rec_ms-kill_ms)/1000))
before = [r for r in rows if r[0] < kill_ms]
during = [r for r in rows if kill_ms <= r[0] < rec_ms]
after = [r for r in rows if r[0] >= rec_ms]
stat(before, "故障前预热期")
stat(during, "节点停止期间")
stat(after,  "恢复节点后  ")

fails_all = [r for r in rows if r[1] == "FAIL" and r[0] >= kill_ms]
if fails_all:
    first_fail = fails_all[0][0]
    last_fail = fails_all[-1][0]
    after_last_fail = [r for r in rows if r[0] > last_fail and r[1] == "OK"]
    first_ok_after = after_last_fail[0][0] if after_last_fail else None
    print("首次失败距 stop 时刻: %.2fs" % ((first_fail-kill_ms)/1000.0))
    print("最后一次失败距 stop 时刻: %.2fs（距 start 恢复时刻: %.2fs）" % ((last_fail-kill_ms)/1000.0, (last_fail-rec_ms)/1000.0))
    if first_ok_after:
        print("写服务恢复确认点（最后一次失败后的首次成功）: 距 stop %.2fs，距 start %.2fs，恢复探测间隔约 %.2fs" % (
            (first_ok_after-kill_ms)/1000.0, (first_ok_after-rec_ms)/1000.0,
            (first_ok_after - prev_fail_ts)/1000.0 if (prev_fail_ts := last_fail) else 0))
else:
    print("停止期间未发生探针失败。")
PY

log "========== TiKV 演练完成：${LOGDIR} =========="
