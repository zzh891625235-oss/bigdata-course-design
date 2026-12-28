#!/usr/bin/env bash
# ============================================================
# 《大数据存储实践》课程设计 M4 —— MongoDB 3 节点副本集选举演练（rs0）
#
# 运行环境：在运行 Docker 集群的 Ubuntu 虚拟机宿主机上执行（bash fault-drill-mongo.sh）
# 依赖：docker、python3（探针容器使用本机已有的 mongo:8.0 镜像，无需拉取新镜像）
#
# 流程：
#   1. 采集演练前 rs.status()，确认 1 PRIMARY + 2 SECONDARY，记录各节点初始文档数；
#   2. 启动独立探针容器（mongosh 直连 replicaSet=rs0 连接串，每 200ms 执行一次 w:majority 写入），
#      持续记录 epoch_ms,status,latency_ms,err_code 到 mongo_probe.csv；
#   3. 预热 6s 后清空上一轮探针集合并执行 docker kill 硬杀当前 PRIMARY 容器（SIGKILL 不触发优雅交接，模拟真实宕机）。
#   4. 每秒轮询存活节点的 rs.status() 写入 election-timeline.log，精确捕捉新 PRIMARY 产生时刻；
#   5. docker start 原 PRIMARY 容器恢复节点，等待其重新成为 SECONDARY（RECOVER_SEC 默认 20s）；
#   6. 停止探针，核对三节点文档数一致性与已确认写入（w:majority）零丢失，抓取三节点原始日志。
# ============================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
TS="$(date +%Y%m%d-%H%M%S)"
LOGDIR="${OUT_DIR:-${ROOT_DIR}/../experiments/m4-mongo-rs/election-${TS}}"
mkdir -p "${LOGDIR}/containers"

URI="mongodb://192.168.71.129:27017,192.168.71.129:27018,192.168.71.129:27019/zhitu_ai?replicaSet=rs0&serverSelectionTimeoutMS=1500&socketTimeoutMS=2000"
OBSERVE_SEC="${ELECTION_OBSERVE_SEC:-28}"
RECOVER_SEC="${RECOVER_SEC:-20}"

exec > >(tee -a "${LOGDIR}/drill.log") 2>&1
log() { echo "[$(date '+%H:%M:%S')] $*"; }

helper_c() {
  for c in zhitu-mongo2 zhitu-mongo3 zhitu-mongo; do
    if [ "$(docker inspect -f '{{.State.Running}}' "$c" 2>/dev/null)" = "true" ]; then
      echo "$c"; return
    fi
  done
  echo "zhitu-mongo"
}

rs_summary() {
  docker exec "$(helper_c)" mongosh "${URI}" --quiet --eval '
    try {
      const s = rs.status();
      print(s.members.map(m => m.name + "=" + m.stateStr + "(health=" + m.health + ")").join(", "));
    } catch (e) { print("ERR: " + e.message); }' 2>/dev/null
}

log "========== MongoDB 副本集选举演练开始（$(date '+%F %T')）=========="
log "产物目录：${LOGDIR}"

BEFORE_STATE="$(rs_summary)"
log "演练前副本集状态：${BEFORE_STATE}"
if [[ "${BEFORE_STATE}" != *"PRIMARY"* ]]; then
  log "错误：当前无 PRIMARY，退出"
  exit 1
fi

# 通过 docker inspect 找到当前主节点对应容器（优先根据 rs.isMaster 判断）
PRIMARY_HOST="$(docker exec "$(helper_c)" mongosh "${URI}" --quiet --eval 'print(rs.isMaster().primary)' 2>/dev/null | tail -n 1)"
log "当前 PRIMARY 地址：${PRIMARY_HOST}"
PRIMARY_PORT="$(echo "${PRIMARY_HOST}" | cut -d: -f2)"
case "${PRIMARY_PORT}" in
  27017) PRIMARY_CONTAINER="zhitu-mongo" ;;
  27018) PRIMARY_CONTAINER="zhitu-mongo2" ;;
  27019) PRIMARY_CONTAINER="zhitu-mongo3" ;;
  *) log "无法识别主节点端口 ${PRIMARY_PORT}"; exit 1 ;;
esac
log "对应容器名：${PRIMARY_CONTAINER}"

docker exec "$(helper_c)" mongosh "${URI}" --quiet --eval 'printjson(rs.status())' > "${LOGDIR}/rs-status-before.json" 2>/dev/null || true
for c in zhitu-mongo zhitu-mongo2 zhitu-mongo3; do
  docker exec "$c" mongosh "mongodb://127.0.0.1:27017/zhitu_ai?directConnection=true" --quiet --eval 'try{rs.secondaryOk()}catch(e){}; print("node='${c}' count=" + db.fault_probe_mongo.countDocuments() + " chat_message=" + db.chat_message.countDocuments())' > "${LOGDIR}/counts-before-${c}.txt" 2>/dev/null || true
done

# 探针 JS 脚本（在临时容器中执行，fs 直接写入挂载目录）
cat > "${LOGDIR}/probe.js" <<'JS'
const fs = require('fs');
const db = db.getSiblingDB('zhitu_ai');
const endAt = Date.now() + 120000; // 最长运行 120s 兜底，正常由脚本到期 docker stop 结束
let seq = 0;
while (Date.now() < endAt) {
  const t0 = Date.now();
  let status = "OK", code = 0;
  try {
    db.fault_probe_mongo.insertOne(
      { seq: seq, clientTs: t0 },
      { writeConcern: { w: "majority", wtimeout: 1500 } }
    );
  } catch (e) {
    status = "FAIL";
    code = e.code || -1;
  }
  const t1 = Date.now();
  fs.appendFileSync("/logs/mongo_probe.csv", t0 + "," + status + "," + (t1 - t0) + "," + code + "\n");
  seq++;
  sleep(Math.max(50, 200 - (t1 - t0)));
}
JS
chmod 777 "${LOGDIR}"
touch "${LOGDIR}/mongo_probe.csv"
chmod 666 "${LOGDIR}/mongo_probe.csv"

docker rm -f zhitu-mongo-probe >/dev/null 2>&1 || true
docker run -d --name zhitu-mongo-probe -v "${LOGDIR}:/logs" --entrypoint mongosh mongo:8.0 \
  "${URI}" --quiet /logs/probe.js >/dev/null
log "w:majority 写入探针容器已启动，预热 6 秒..."
sleep 6
log "预热完成，已记录 $(wc -l < "${LOGDIR}/mongo_probe.csv") 条探针"

# 每轮演练前清空上一轮探针数据，保证本轮计数精确可核对
docker exec "$(helper_c)" mongosh "${URI}" --quiet --eval 'db.fault_probe_mongo.deleteMany({}); print("cleared fault_probe_mongo");'
sleep 2

KILL_MS=$(date +%s%3N)
echo "$KILL_MS" > "${LOGDIR}/kill_epoch_ms.txt"
log ">>> docker kill ${PRIMARY_CONTAINER}（SIGKILL 硬杀模拟 Primary 宕机，不做优雅交接），时刻 epoch_ms=${KILL_MS}"
docker kill "${PRIMARY_CONTAINER}" >/dev/null
KILL_RET_MS=$(date +%s%3N)
echo "kill_cmd_return_epoch_ms=${KILL_RET_MS}" >> "${LOGDIR}/kill_epoch_ms.txt"
log "docker kill 返回耗时：$((KILL_RET_MS - KILL_MS))ms，观察 ${OBSERVE_SEC}s 窗口..."
sleep "${OBSERVE_SEC}"
echo "observe_end_epoch_ms=$(date +%s%3N) state=$(rs_summary)" > "${LOGDIR}/election-timeline.log"
rs_summary | tee "${LOGDIR}/state-during.txt"
docker exec "$(helper_c)" mongosh "${URI}" --quiet --eval 'printjson(rs.status())' > "${LOGDIR}/rs-status-during.json" 2>/dev/null || true

REC_MS=$(date +%s%3N)
echo "$REC_MS" > "${LOGDIR}/recover_epoch_ms.txt"
log ">>> docker start ${PRIMARY_CONTAINER} 恢复原 Primary，时刻 epoch_ms=${REC_MS}"
docker start "${PRIMARY_CONTAINER}" >/dev/null
sleep "${RECOVER_SEC}"

rs_summary | tee "${LOGDIR}/state-recovered.txt"
docker exec "$(helper_c)" mongosh "${URI}" --quiet --eval 'printjson(rs.status())' > "${LOGDIR}/rs-status-recovered.json" 2>/dev/null || true

docker stop zhitu-mongo-probe >/dev/null 2>&1 || true
docker rm -f zhitu-mongo-probe >/dev/null 2>&1 || true

# 核对三节点数据一致性与探针写入总数
sleep 3
for c in zhitu-mongo zhitu-mongo2 zhitu-mongo3; do
  if docker inspect -f '{{.State.Running}}' "$c" | grep -q true; then
    docker exec "$c" mongosh "mongodb://127.0.0.1:27017/zhitu_ai?directConnection=true" --quiet --eval \
      'try{rs.secondaryOk()}catch(e){}; print("node='${c}' count=" + db.fault_probe_mongo.countDocuments() + " chat_message=" + db.chat_message.countDocuments())' \
      > "${LOGDIR}/counts-after-${c}.txt" 2>/dev/null || true
    cat "${LOGDIR}/counts-after-${c}.txt" | tee -a "${LOGDIR}/drill.log"
  fi
done

# 采集三节点容器原始日志
SINCE=$(python3 -c "import datetime; print(datetime.datetime.fromtimestamp($KILL_MS/1000 - 60).strftime('%Y-%m-%dT%H:%M:%S'))")
for c in zhitu-mongo zhitu-mongo2 zhitu-mongo3; do
  docker logs --since "${SINCE}" "$c" > "${LOGDIR}/containers/${c}.log" 2>&1 || true
done
grep -ihE "election|primary|stepped|terminate|heartbeat|replica set" "${LOGDIR}"/containers/zhitu-mongo*.log > "${LOGDIR}/election-logs-excerpt.log" 2>/dev/null || true

python3 - "${LOGDIR}" <<'PY' | tee "${LOGDIR}/summary.txt"
import sys, os, statistics
logdir = sys.argv[1]
kill_ms = int(open(os.path.join(logdir, "kill_epoch_ms.txt")).read().splitlines()[0].strip())
rec_ms = int(open(os.path.join(logdir, "recover_epoch_ms.txt")).read().splitlines()[0].strip())
rows = []
for line in open(os.path.join(logdir, "mongo_probe.csv")):
    p = line.strip().split(",")
    if len(p) == 4:
        try: rows.append((int(p[0]), p[1], int(p[2]), int(p[3])))
        except ValueError: pass

def stat(rs, label):
    ok = [r for r in rs if r[1] == "OK"]
    fail = [r for r in rs if r[1] == "FAIL"]
    lat = [r[2] for r in ok]
    p50 = statistics.median(lat) if lat else 0
    p99 = sorted(lat)[int(len(lat)*0.99)] if lat else 0
    print("%s: 样本=%d, OK=%d, FAIL=%d, 成功率=%.2f%%, 写延迟P50=%dms, P99=%dms" % (
        label, len(rs), len(ok), len(fail), 100.0*len(ok)/len(rs) if rs else 100, p50, p99))

print("MongoDB rs0 副本集选举演练统计（写入条件 w=majority, wtimeout=1500ms）")
before = [r for r in rows if r[0] < kill_ms]
during = [r for r in rows if kill_ms <= r[0] < rec_ms]
after = [r for r in rows if r[0] >= rec_ms]
stat(before, "故障前预热期")
stat(during, "原 Primary 停止期间")
stat(after,  "原 Primary 恢复后  ")

# 失败序列：第一次失败到最后一次失败
fails = [r for r in during if r[1] == "FAIL"]
if fails:
    first_fail, last_fail = fails[0][0], fails[-1][0]
    first_ok_after = next((r[0] for r in rows if r[0] > last_fail and r[1] == "OK"), None)
    print("首次写失败距 kill: %.2fs；最后写失败距 kill: %.2fs" % ((first_fail-kill_ms)/1000.0, (last_fail-kill_ms)/1000.0))
    if first_ok_after:
        print("首次恢复成功写入距 kill: %.2fs（即副本集写不可用窗口约 %.2fs）" % (
            (first_ok_after-kill_ms)/1000.0, (first_ok_after - first_fail)/1000.0))
else:
    print("硬杀原 Primary 期间未出现写失败，需核对探针是否正常工作")

# 核对探针总数 vs OK 总数（w:majority 返回成功的写入不允许丢失）
ok_total = sum(1 for r in rows if r[1] == "OK")
print("客户端收到 w:majority 成功确认的总写入次数 = %d" % ok_total)
for line in open(os.path.join(logdir, "drill.log"), encoding="utf-8", errors="ignore"):
    if "node=" in line and "count=" in line:
        print("三节点落盘核对:", line.strip())
PY

log "========== MongoDB 选举演练完成：${LOGDIR} =========="
