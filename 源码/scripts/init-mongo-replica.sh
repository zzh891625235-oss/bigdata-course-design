#!/usr/bin/env bash
set -euo pipefail

VM_HOST="${VM_HOST:-192.168.71.129}"

for container in zhitu-mongo zhitu-mongo2 zhitu-mongo3; do
  running="$(docker inspect -f '{{.State.Running}}' "$container" 2>/dev/null || true)"
  if [ "$running" != "true" ]; then
    printf '容器未运行：%s\n' "$container" >&2
    exit 1
  fi
done

docker exec -i zhitu-mongo mongosh --quiet <<EOF
const expected = [
  { _id: 0, host: '${VM_HOST}:27017' },
  { _id: 1, host: '${VM_HOST}:27018' },
  { _id: 2, host: '${VM_HOST}:27019' }
]
let initialized = false
try {
  const status = rs.status()
  const hosts = status.members.map(member => member.name).sort()
  const wanted = expected.map(member => member.host).sort()
  if (status.set !== 'rs0' || JSON.stringify(hosts) !== JSON.stringify(wanted)) {
    throw new Error('现有副本集成员与课程设计配置不一致，请在 rs.conf() 中核对，不自动覆盖')
  }
  print('副本集 rs0 已初始化，跳过 rs.initiate')
} catch (error) {
  if (String(error).includes('不一致')) {
    throw error
  }
  printjson(rs.initiate({
    _id: 'rs0',
    members: expected,
    settings: { electionTimeoutMillis: 10000 }
  }))
  initialized = true
}
EOF

primary=""
for _ in $(seq 1 45); do
  primary="$(docker exec zhitu-mongo mongosh --quiet --eval 'try { rs.status().members.some(m => m.stateStr === "PRIMARY") } catch (e) { false }' 2>/dev/null || true)"
  if [ "$primary" = "true" ]; then
    break
  fi
  sleep 2
done

if [ "$primary" != "true" ]; then
  printf '90 秒内未确认 PRIMARY，请执行 docker logs zhitu-mongo 检查\n' >&2
  exit 1
fi

docker exec zhitu-mongo mongosh --quiet --eval 'printjson(rs.status().members.map(m => ({name:m.name,stateStr:m.stateStr,health:m.health})))'
printf 'MongoDB 副本集 rs0 初始化与主节点检查完成\n'