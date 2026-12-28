#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
读取 experiments/ 下 M4 三组真实演练原始 CSV / JSON / 日志统计，生成 SVG 矢量图与 M4 总报告。
纯 Python 标准库实现，不依赖 matplotlib（保证任何环境可复现出图）。
"""
import html
import json
import os
import statistics
import time

ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
EXP = os.path.join(ROOT, "experiments")
OUT = os.path.join(EXP, "m4-report")
FIG = os.path.join(OUT, "figures")
os.makedirs(FIG, exist_ok=True)

COLORS = ["#2563eb", "#dc2626", "#16a34a", "#f59e0b", "#7c3aed"]


def esc(s):
    return html.escape(str(s))


def write_svg(name, content):
    with open(os.path.join(FIG, name), "w", encoding="utf-8") as f:
        f.write(content)


def load_csv3(path):
    rows = []
    for line in open(path, encoding="utf-8"):
        p = line.strip().split(",")
        if len(p) >= 3 and p[1] in ("OK", "FAIL"):
            try:
                rows.append((int(p[0]), p[1], int(p[2])))
            except ValueError:
                pass
    return rows


# ---------------- 读取 TiKV 探针 ----------------
tikv_dir = os.path.join(EXP, "m4-tikv", "raw")
tk = load_csv3(os.path.join(tikv_dir, "probe.csv"))
tk_kill = int(open(os.path.join(tikv_dir, "kill_epoch_ms.txt")).read().splitlines()[0].strip())
tk_rec = int(open(os.path.join(tikv_dir, "recover_epoch_ms.txt")).read().splitlines()[0].strip())
tk_rel = [((t - tk_kill) / 1000.0, lat, st) for t, st, lat in tk]

# ---------------- 读取 Mongo 硬杀与优雅停机 ----------------
mk_dir = os.path.join(EXP, "m4-mongo-rs", "hard-kill")
mk = load_csv3(os.path.join(mk_dir, "mongo_probe.csv"))
mk_kill = int(open(os.path.join(mk_dir, "kill_epoch_ms.txt")).read().splitlines()[0].strip())
mk_rec = int(open(os.path.join(mk_dir, "recover_epoch_ms.txt")).read().splitlines()[0].strip())
mk_rel = [((t - mk_kill) / 1000.0, lat, st) for t, st, lat in mk]

mg_dir = os.path.join(EXP, "m4-mongo-rs", "graceful-stop")
mg = load_csv3(os.path.join(mg_dir, "mongo_probe.csv"))
mg_kill = int(open(os.path.join(mg_dir, "kill_epoch_ms.txt")).read().splitlines()[0].strip())
mg_rec = int(open(os.path.join(mg_dir, "recover_epoch_ms.txt")).read().splitlines()[0].strip())

# ---------------- 读取 AI 降级 ----------------
ai = json.load(open(os.path.join(EXP, "m4-ai-degradation", "ai-degradation-result.json"), encoding="utf-8"))


# ---------------- 图1：TiKV 探针时延曲线（对数纵轴展示 10ms~15s 全跨度）+ Leader 迁移 ----------------
def tikv_chart():
    import math
    W, H = 960, 560
    ml, mr, mt, mb = 90, 40, 70, 65
    pw, ph = W - ml - mr, 230
    xmin, xmax = -6, 50
    lmin, lmax = 0, math.log10(20000)  # 1ms ~ 20s
    def X(x): return ml + pw * (x - xmin) / (xmax - xmin)
    def Y(v): return mt + ph - ph * ((math.log10(max(1, v)) - lmin) / (lmax - lmin))
    p = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" style="background:#fff;font-family:Microsoft YaHei,Arial,sans-serif">']
    p.append(f'<text x="{W/2}" y="32" text-anchor="middle" font-size="19" font-weight="bold">TiKV Leader 节点宕机演练：读写探针延迟与 Leader 迁移</text>')
    # down band
    p.append(f'<rect x="{X(0):.1f}" y="{mt}" width="{X((tk_rec-tk_kill)/1000)-X(0):.1f}" height="{ph}" fill="#fee2e2" opacity="0.55"/>')
    p.append(f'<line x1="{X(0):.1f}" y1="{mt}" x2="{X(0):.1f}" y2="{mt+ph}" stroke="#dc2626" stroke-width="2" stroke-dasharray="6,4"/>')
    p.append(f'<line x1="{X((tk_rec-tk_kill)/1000):.1f}" y1="{mt}" x2="{X((tk_rec-tk_kill)/1000):.1f}" y2="{mt+ph}" stroke="#16a34a" stroke-width="2" stroke-dasharray="6,4"/>')
    p.append(f'<text x="{X(0)+6:.1f}" y="{mt+16}" font-size="12" fill="#dc2626">docker stop tikv1 (0s)</text>')
    p.append(f'<text x="{X((tk_rec-tk_kill)/1000)+6:.1f}" y="{mt+16}" font-size="12" fill="#16a34a">docker start (+25.5s)</text>')
    for v in (10, 100, 1000, 10000):
        y = Y(v)
        lbl = f"{v}ms" if v < 1000 else f"{v/1000:.0f}s"
        p.append(f'<line x1="{ml}" y1="{y:.1f}" x2="{ml+pw}" y2="{y:.1f}" stroke="#e5e7eb"/>')
        p.append(f'<text x="{ml-10}" y="{y+4:.1f}" text-anchor="end" font-size="11" fill="#6b7280">{lbl}</text>')
    for x in range(-5, 51, 5):
        p.append(f'<text x="{X(x):.1f}" y="{mt+ph+20}" text-anchor="middle" font-size="11" fill="#6b7280">{x}s</text>')
    # polyline
    pts = " ".join(f"{X(r):.1f},{Y(lat):.1f}" for r, lat, _ in tk_rel)
    p.append(f'<polyline fill="none" stroke="{COLORS[0]}" stroke-width="1.6" points="{pts}"/>')
    for r, lat, st in tk_rel:
        if lat > 500:
            p.append(f'<circle cx="{X(r):.1f}" cy="{Y(lat):.1f}" r="6" fill="{COLORS[1]}"/>')
            p.append(f'<text x="{X(r)+12:.1f}" y="{Y(lat)+4:.1f}" font-size="12" font-weight="bold" fill="{COLORS[1]}">峰值 {lat}ms（15.18s 后成功返回）</text>')
    # bar section leader counts
    by0 = 355
    p.append(f'<text x="{W/2}" y="{by0}" text-anchor="middle" font-size="15" font-weight="bold">PD 观测：各 TiKV store Region Leader 数量变化</text>')
    groups = [("演练前", [36, 31, 35]), ("tikv1 停止期间", [1, 47, 54]), ("恢复节点后", [28, 37, 37])]
    labels = ["tikv1 (被停节点)", "tikv2", "tikv3"]
    gx = 130
    for gi, (gname, vals) in enumerate(groups):
        x0 = gx + gi * 280
        for si, v in enumerate(vals):
            bh = min(105, v * 1.7)
            bx = x0 + si * 56
            p.append(f'<rect x="{bx}" y="{by0+135-bh:.1f}" width="44" height="{bh:.1f}" fill="{COLORS[si]}" rx="3"/>')
            p.append(f'<text x="{bx+22}" y="{by0+130-bh:.1f}" text-anchor="middle" font-size="12" font-weight="bold">{v}</text>')
        p.append(f'<text x="{x0+80}" y="{by0+158}" text-anchor="middle" font-size="12">{esc(gname)}</text>')
    for si, lb in enumerate(labels):
        p.append(f'<rect x="{110+si*230}" y="{H-18}" width="12" height="12" fill="{COLORS[si]}"/><text x="{126+si*230}" y="{H-8}" font-size="11">{esc(lb)}</text>')
    p.append("</svg>")
    write_svg("fig1_tikv_probe_and_leaders.svg", "\n".join(p))


def mongo_chart():
    W, H = 960, 560
    ml, mr, mt, mb = 85, 40, 70, 60
    pw, ph = W - ml - mr, 240
    xmax = 31
    def X(r): return ml + pw * (r + 4) / (xmax + 4)
    def Y(v): return mt + ph - ph * min(1.0, v / 1800.0)
    p = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" style="background:#fff;font-family:Microsoft YaHei,Arial,sans-serif">']
    p.append(f'<text x="{W/2}" y="30" text-anchor="middle" font-size="19" font-weight="bold">MongoDB rs0 副本集硬杀 Primary：w:majority 写入探针时序</text>')
    p.append(f'<rect x="{X(0):.1f}" y="{mt}" width="{X(9.31)-X(0):.1f}" height="{ph}" fill="#fee2e2" opacity="0.75"/>')
    p.append(f'<rect x="{X(9.31):.1f}" y="{mt}" width="{X((mk_rec-mk_kill)/1000)-X(9.31):.1f}" height="{ph}" fill="#dcfce7" opacity="0.45"/>')
    p.append(f'<text x="{X(0)+8:.1f}" y="{mt+18}" font-size="12" font-weight="bold" fill="#dc2626">写不可用窗口 ≈ 9.31s（选举期）</text>')
    p.append(f'<text x="{X(11):.1f}" y="{mt+18}" font-size="12" fill="#15803d">新 Primary（27017）稳定服务</text>')
    p.append(f'<text x="{X(27):.1f}" y="{mt+36}" font-size="12" fill="#15803d">原节点重启恢复</text>')
    for v in (0, 300, 600, 1200, 1800):
        y = Y(v)
        p.append(f'<line x1="{ml}" y1="{y:.1f}" x2="{ml+pw}" y2="{y:.1f}" stroke="#e5e7eb"/>')
        p.append(f'<text x="{ml-10}" y="{y+4:.1f}" text-anchor="end" font-size="11" fill="#6b7280">{v}ms</text>')
    for x in (-4, 0, 4, 8, 12, 16, 20, 24, 28):
        p.append(f'<text x="{X(x):.1f}" y="{mt+ph+20}" text-anchor="middle" font-size="11" fill="#6b7280">{x}s</text>')
    pts = " ".join(f"{X(r):.1f},{Y(min(1800, lat)):.1f}" for r, lat, _ in mk_rel if r <= xmax and r >= -4)
    p.append(f'<polyline fill="none" stroke="{COLORS[0]}" stroke-width="1.6" points="{pts}"/>')
    for r, lat, st in mk_rel:
        if r < -4 or r > xmax:
            continue
        if st == "FAIL":
            p.append(f'<circle cx="{X(r):.1f}" cy="{Y(lat):.1f}" r="5" fill="{COLORS[1]}"/>')
    p.append(f'<circle cx="{ml+20}" cy="{mt+ph+45}" r="5" fill="{COLORS[1]}"/><text x="{ml+32}" y="{mt+ph+49}" font-size="12">写入失败点（共 6 次超时/连接失败，全部位于前 7.87s 内）</text>')

    # bottom comparison bars: graceful vs kill
    by0 = 445
    p.append(f'<text x="{ml}" y="{by0-8}" font-size="13" font-weight="bold">优雅停机交接 vs SIGKILL 硬杀对比（w:majority 探针）</text>')
    items = [("优雅停机 docker stop（交接选举）", 0, "#16a34a"), ("硬宕机 docker kill（故障选举）", 6, "#dc2626")]
    for i, (lb, fcnt, c) in enumerate(items):
        yy = by0 + 10 + i * 32
        bw = fcnt * 45 if fcnt else 3
        p.append(f'<rect x="{ml+260}" y="{yy}" width="{bw}" height="20" fill="{c}" rx="3"/>')
        p.append(f'<text x="{ml}" y="{yy+15}" font-size="12">{esc(lb)}</text>')
        p.append(f'<text x="{ml+270+bw}" y="{yy+15}" font-size="12" font-weight="bold" fill="{c}">失败 {fcnt} 次</text>')
    p.append("</svg>")
    write_svg("fig2_mongo_election_probe.svg", "\n".join(p))


def ai_chart():
    W, H = 920, 450
    ml, mr, mt, mb = 80, 40, 75, 65
    pw, ph = W - ml - mr, 280
    p = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" style="background:#fff;font-family:Microsoft YaHei,Arial,sans-serif">']
    p.append(f'<text x="{W/2}" y="32" text-anchor="middle" font-size="19" font-weight="bold">AI 服务正常 → 降级 → 恢复：接口耗时与生成模式</text>')
    bmax = 8500.0
    for k in range(6):
        v = bmax * k / 5
        y = mt + ph - ph * v / bmax
        p.append(f'<line x1="{ml}" y1="{y:.1f}" x2="{ml+pw}" y2="{y:.1f}" stroke="#e5e7eb"/>')
        p.append(f'<text x="{ml-10}" y="{y+4:.1f}" text-anchor="end" font-size="11" fill="#6b7280">{v:,.0f}</text>')
    slot = pw / 3
    for i, ph_rec in enumerate(ai["phases"]):
        cx = ml + slot * i + slot / 2
        vals = [ph_rec["calls"]["plan"]["elapsedMs"], ph_rec["calls"]["resume"]["elapsedMs"]]
        modes = [ph_rec["latestPlanMode"], ph_rec["latestResumeMode"]]
        for j, (v, m) in enumerate(zip(vals, modes)):
            bh = ph * v / bmax
            bx = cx - 68 + j * 74
            by = mt + ph - bh
            col = "#2563eb" if m == "LLM" else "#f59e0b"
            p.append(f'<rect x="{bx:.1f}" y="{by:.1f}" width="62" height="{bh:.1f}" fill="{col}" rx="4"/>')
            p.append(f'<text x="{bx+31:.1f}" y="{by-6:.1f}" text-anchor="middle" font-size="11" font-weight="bold">{v:,.0f}ms</text>')
            p.append(f'<text x="{bx+31:.1f}" y="{by+18:.1f}" text-anchor="middle" font-size="11" fill="#fff" font-weight="bold">{m}</text>')
        p.append(f'<text x="{cx:.1f}" y="{mt+ph+24}" text-anchor="middle" font-size="13" font-weight="bold">{esc(ph_rec["phase"])}</text>')
        p.append(f'<text x="{cx:.1f}" y="{mt+ph+43}" text-anchor="middle" font-size="11" fill="#4b5563">规划版本={ph_rec["planVersionCount"]} / 简历版本={ph_rec["resumeVersionCount"]}</text>')
    p.append(f'<rect x="{ml+40}" y="48" width="14" height="14" fill="#2563eb"/><text x="{ml+62}" y="60" font-size="12">LLM 真实模型调用</text>')
    p.append(f'<rect x="{ml+220}" y="48" width="14" height="14" fill="#f59e0b"/><text x="{ml+242}" y="60" font-size="12">OFFLINE_RULE 本地离线模板降级</text>')
    p.append("</svg>")
    write_svg("fig3_ai_degradation_latency.svg", "\n".join(p))


tikv_chart()
mongo_chart()
ai_chart()

# 计算统计数字用于报告
def window_stats(rel, k0, k1):
    seg = [r for r in rel if k0 <= r[0] < k1]
    ok = sum(1 for r in seg if r[2] == "OK")
    fail = sum(1 for r in seg if r[2] == "FAIL")
    lats = sorted(r[1] for r in seg if r[2] == "OK")
    p50 = statistics.median(lats) if lats else 0
    p99 = lats[int(len(lats)*0.99)] if lats else 0
    mx = max(lats) if lats else 0
    return len(seg), ok, fail, p50, p99, mx

tk_s = [window_stats(tk_rel, -100, 0), window_stats(tk_rel, 0, (tk_rec-tk_kill)/1000), window_stats(tk_rel, (tk_rec-tk_kill)/1000, 9999)]
mk_s = [window_stats(mk_rel, -100, 0), window_stats(mk_rel, 0, (mk_rec-mk_kill)/1000), window_stats(mk_rel, (mk_rec-mk_kill)/1000, 9999)]
mg_s = [window_stats([((t-mg_kill)/1000, l, s) for t, s, l in mg], -100, 0),
        window_stats([((t-mg_kill)/1000, l, s) for t, s, l in mg], 0, (mg_rec-mg_kill)/1000)]

md = f"""# M4 分布式高可用与服务降级演练总报告

- 演练时间：2026-12-28
- 集群环境：VMware Ubuntu 虚拟机（IP `192.168.71.129`）Docker 容器集群
  - TiDB v7.5.1 + TiKV × 3（v7.5.0，`max-replicas=3`）+ PD × 3
  - MongoDB 8.0 三节点副本集 `rs0`（`192.168.71.129:27017 / 27018 / 27019`）
  - Spring Boot 后端运行在 Windows 本机（Java 8），通过副本集连接串 `replicaSet=rs0&w=majority` 跨机连接 MongoDB
- 原始证据：所有探针 CSV、PD `stores/status/members` JSON、容器原始 `docker logs`、后端 WARN 日志与接口快照均完整归档在 `experiments/` 对应子目录中。

---

## 一、实验 1：TiKV Raft Leader 故障切换演练

### 1. 实验设计
- 探针脚本：`源码/scripts/fault-drill.sh`（在虚拟机宿主机执行，避免 `docker exec` 抖动污染时延）。
- 探针负载：每轮同时执行 ① 向专用表 `fault_probe_tidb` 单行 `INSERT` 与 ② 对 `learning_behavior_event`（100 万行）按主键点查 `event_id IN (1,50001,100001,200001,300001)`。
- 故障注入：根据演练前 PD 快照选择 Leader 最多的 `tikv1`（当时 36 个 Leader，`tikv2` 31 个，`tikv3` 35 个），`docker stop zhitu-tikv1` 持续约 25.5 秒后 `docker start` 恢复。

### 2. 实测结果

| 阶段 | 探针样本 | 成功 OK | 失败 FAIL | 成功率 | 成功请求延迟 P50 | P99 | 最大延迟 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 故障前预热期 | {tk_s[0][0]} | {tk_s[0][1]} | {tk_s[0][2]} | {tk_s[0][1]/tk_s[0][0]*100:.2f}% | {tk_s[0][3]:.0f}ms | {tk_s[0][4]}ms | {tk_s[0][5]}ms |
| 节点停止期间（25.5s） | {tk_s[1][0]} | {tk_s[1][1]} | {tk_s[1][2]} | {tk_s[1][1]/tk_s[1][0]*100:.2f}% | {tk_s[1][3]:.0f}ms | {tk_s[1][4]}ms | **{tk_s[1][5]}ms（15.18s）** |
| 恢复节点后 | {tk_s[2][0]} | {tk_s[2][1]} | {tk_s[2][2]} | {tk_s[2][1]/tk_s[2][0]*100:.2f}% | {tk_s[2][3]:.0f}ms | {tk_s[2][4]}ms | {tk_s[2][5]}ms |

- **Leader 迁移与再均衡**（PD 原始 `stores-*.json` 实测）：
  - 演练前：`tikv1=36 / tikv2=31 / tikv3=35`
  - `tikv1` 停止后：`tikv1=Disconnected(0~1) / tikv2=47 / tikv3=54`（原 tikv1 的 Raft Group 在存活两副本上重选 Leader）
  - 恢复后：`tikv1=28 / tikv2=37 / tikv3=37`（PD balance-leader 调度自动将部分 Leader 迁回）
- **数据一致性**：演练前 `learning_behavior_event` = 1,000,000 行，恢复后 = **1,000,000 行**；探针表累计写入 **190 行 = 190 次成功 INSERT**，无丢失、无重复放大。

![TiKV 探针与 Leader 迁移](figures/fig1_tikv_probe_and_leaders.svg)

### 3. Raft 协议行为与原生日志对应分析
1. **Leader 宕机与选举超时**：`zhitu-tikv1.log` 记录 `05:35:46.376 UTC stop raft store thread`，`05:35:46.382 batch system raftstore-1 is stopped`。其余两副本失去 Leader 心跳后进入选举倒计时。
2. **新 Leader 产生**：存活节点 `zhitu-tikv2.log` / `zhitu-tikv3.log` 的首条 `["became leader at term 9"]` 出现在 `05:35:50.343 UTC`，即停机后 **4.07 秒**首次选出新 Leader；随后各 Region 陆续完成选举，窗口内共记录到 31 次 `became leader` 事件，最晚一条持续到 `05:35:59.172 UTC`（停机后约 12.9 秒）。
3. **为何 0 失败却出现 15.18s 尾延迟**：业务 SQL（一条 INSERT + 一条多主键 IN 查询）会拆成多个 Region 的 KV 请求。TiDB 遇到 Region Leader 不可达时会进行 region cache 失效、backoff 重试并等待新 Leader 就绪。被阻塞的首条探针在 `kill+0.12s` 发出，直到相关 Region 全部完成重选举与日志追平（`kill+15.18s` 左右）后才返回成功。由于 TiKV 默认配置下 Region Leader 租约超时与随机化选举超时叠加，单 Region 切换一般数秒内完成，跨多 Region 复合操作的最坏尾延迟可达十余秒——这是 Raft「多数派确认 + 日志复制后才能服务写」机制的必然表现，而非数据丢失。

---

## 二、实验 2：MongoDB 三节点副本集 `rs0` 选举演练

### 1. 副本集搭建与数据迁移核对
- 在保留原 `mongo-data` 命名卷的前提下为 `mongo` 增加 `--replSet rs0`，新增 `mongo2`（宿主机 27018）、`mongo3`（宿主机 27019）两个独立数据卷节点，WiredTiger Cache 分别限制为 0.5 / 0.4 / 0.4 GB。
- 成员地址统一配置为 `192.168.71.129:27017/27018/27019`（Windows 与 Docker 容器网络双向可达）。
- 初始同步完成后实测三节点文档数完全一致：`chat_message=1,000,000`、`learning_event_context=100,000`、`ai_plan=9`、`resume=2`（原始记录见 `../m4-mongo-rs/setup/counts-after-sync.txt`）。

### 2. 对比实验设计：优雅停机交接 vs SIGKILL 硬宕机
- 探针：`w:majority, wtimeout=1500ms` 向 `fault_probe_mongo` 循环插入文档（每 200ms 一次），记录 `epoch_ms,status,latency_ms,err_code`。
- 对照组 A（`docker stop` 优雅停机）：MongoDB 收到 SIGTERM 后主动 `Stepping down` 并执行 `Handing off election`（原生日志 `target="192.168.71.129:27018"`，耗时仅 1ms 完成角色切换 `PRIMARY -> SECONDARY`）。该组 **142/142 写入全部成功、0 失败**，三节点探针文档均为 326 条。
- 实验组 B（`docker kill` SIGKILL 硬宕机，`源码/scripts/fault-drill-mongo.sh`）：硬杀当前 Primary `zhitu-mongo2`（27018），`docker kill` 命令本身仅耗时 155ms，无优雅交接。

### 3. SIGKILL 硬宕机实测结果

| 阶段 | 样本数 | 成功 OK | 失败 FAIL | 成功率 | 成功写入延迟 P50 | P99 |
| --- | --- | --- | --- | --- | --- | --- |
| 故障前预热期 | {mk_s[0][0]} | {mk_s[0][1]} | {mk_s[0][2]} | {mk_s[0][1]/mk_s[0][0]*100:.2f}% | {mk_s[0][3]:.0f}ms | {mk_s[0][4]}ms |
| 原 Primary 硬杀宕机期间 | {mk_s[1][0]} | {mk_s[1][1]} | **{mk_s[1][2]}** | {mk_s[1][1]/mk_s[1][0]*100:.2f}% | {mk_s[1][3]:.0f}ms | {mk_s[1][4]}ms |
| 原 Primary 恢复后 | {mk_s[2][0]} | {mk_s[2][1]} | {mk_s[2][2]} | {mk_s[2][1]/mk_s[2][0]*100:.2f}% | {mk_s[2][3]:.0f}ms | {mk_s[2][4]}ms |

- **写不可用窗口**：首次写失败发生在 `kill + 0.11s`，最后一次失败在 `kill + 7.87s`，首次恢复成功写入在 **`kill + 9.42s`**，即副本集整体写不可用窗口约 **9.31s**（与 MongoDB 默认 `electionTimeoutMillis = 10000`（10 秒）加心跳探测开销高度吻合）。
- **恢复与新主**：存活两节点（27017、27019）在拥有多数派（2/3）的前提下选出 `192.168.71.129:27017` 为新 Primary。`zhitu-mongo2` 恢复重启后自动作为 `SECONDARY` 加入并追赶 Oplog，最终状态稳定为 `27017=PRIMARY, 27018=SECONDARY, 27019=SECONDARY`。
- **已确认写入零丢失验证**：脚本在清除前 6 秒预热产生的 31 条探针文档后才开始故障计时；故障窗口前后剩余 **263 次**成功确认的 `w:majority` 写入（294 总 OK - 31 预热清理前 OK），与事后逐个直连三个节点读取到的 `fault_probe_mongo` 文档数 **263 / 263 / 263** **完全相等**。业务 `chat_message` 三节点也均保持 1,000,000 条。

![MongoDB 选举探针](figures/fig2_mongo_election_probe.svg)

> 结论：在单副本 MongoDB 下，进程宕机即全库不可用；升级为 3 节点副本集后，优雅停机可做到业务零感知，硬宕机也仅造成一次秒级（约 9.3s）选举中断，且经 `w:majority` 确认的数据在故障与恢复全程零丢失。

---

## 三、实验 3：AI 服务降级与恢复演练

### 1. 实验链路
- 后端接口：`POST /api/ai/generate-plan` 与 `POST /api/ai/generate-resume`（登录账号 `13700000001`，`user_id=3`）。
- 用户级 AI 配置：通过 TiDB `user_settings` 表给该用户配置 `api_key='sk-mock'`、`api_url='http://127.0.0.1:8899/v1'`（`DeepSeekProvider.chatForUser` 优先使用用户级配置）。Mock 服务为项目自带 `mock-ai-server.mjs`，实现 OpenAI `/chat/completions`（含 SSE 流式）协议，返回内容带 `[MOCK-AI]` 标记。
- 降级判定：服务依据 `AIService.status(userId).lastCallReal` 判定本轮是真实模型链路（写入 `mode='LLM'`）还是离线规则降级（写入 `mode='OFFLINE_RULE'`）。
- 故障注入：在保持后端与数据库持续运行的前提下**终止 Mock LLM 进程**，模拟外部 AI 服务不可达。

### 2. 三阶段实测结果

| 阶段 | 场景 | 规划接口码 / 耗时 | 规划最新 mode | 规划版本数 | 简历接口码 / 耗时 | 简历最新 mode | 简历版本数 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| A 正常 | Mock LLM 运行中 | 200 / {ai['phases'][0]['calls']['plan']['elapsedMs']}ms | `{ai['phases'][0]['latestPlanMode']}` | {ai['phases'][0]['planVersionCount']} | 200 / {ai['phases'][0]['calls']['resume']['elapsedMs']}ms | `{ai['phases'][0]['latestResumeMode']}` | {ai['phases'][0]['resumeVersionCount']} |
| B 降级 | 停止 Mock LLM | 200 / {ai['phases'][1]['calls']['plan']['elapsedMs']}ms | `{ai['phases'][1]['latestPlanMode']}` | {ai['phases'][1]['planVersionCount']} | 200 / {ai['phases'][1]['calls']['resume']['elapsedMs']}ms | `{ai['phases'][1]['latestResumeMode']}` | {ai['phases'][1]['resumeVersionCount']} |
| C 恢复 | 重启 Mock LLM | 200 / {ai['phases'][2]['calls']['plan']['elapsedMs']}ms | `{ai['phases'][2]['latestPlanMode']}` | {ai['phases'][2]['planVersionCount']} | 200 / {ai['phases'][2]['calls']['resume']['elapsedMs']}ms | `{ai['phases'][2]['latestResumeMode']}` | {ai['phases'][2]['resumeVersionCount']} |

![AI 降级时延](figures/fig3_ai_degradation_latency.svg)

### 3. 后端原始日志与版本一致性核对
- 后端原始 WARN 日志（`experiments/m4-ai-degradation/raw/backend-warn-error.log`）清楚记录了降级全过程：
  - 第 1 次失败：`13:41:01.012 Connection refused`
  - 第 2 次失败：`13:41:03.058 Connection refused`（间隔约 2.05s 重试退避）
  - 第 3 次失败：`13:41:05.112 Connection refused`
  - 最终降级：`13:41:05.112 AI 调用最终失败，已降级为离线模板`
  - 这正好解释了降级阶段 6.27s / 7.07s 的接口耗时（3 次尝试 × 2s 固定退避），且整个过程用户请求**无 500 错误、无异常堆栈抛给前端**，均拿到结构完整的离线规划/简历。
- MongoDB 落盘版本核对（`raw/mongo-docs-modes.txt`）：
  - `ai_plan` 中 user 3 的版本依次为 `v1~v6 OFFLINE_RULE → v7 LLM → v8 OFFLINE_RULE → v9 LLM`，且 `contextSummary` 显示 v7/v8/v9 分别参考了 MongoDB 中已有的 6 / 7 / 8 份历史规划与最近 5 条对话——证明降级版与恢复版都在持续读取并吸收历史版本上下文，而非相互覆盖。
  - `resume` 版本序列为 `v3 LLM → v4 OFFLINE_RULE → v5 LLM`，全部历史简历完整保留。
- 演练结束后脚本自动将 `user_settings` 恢复为实验前原状（本实验前用户 3 无自定义 Key，已自动删除测试配置行）。

---

## 四、高可用设计总结对照表

| 存储/服务组件 | 高可用机制 | 本次实测关键指标 | 故障时业务表现 | 数据持久性结论 |
| --- | --- | --- | --- | --- |
| TiKV（TiDB 存储层） | 3 副本 Raft Group、Leader 重选举、PD 自动 balance-leader | Leader 切换约 4.07s 起、部分 Region 持续至约 12.9s；业务探针 0 失败 | 短暂跨 Region 阻塞尖刺（最大 15.18s），随后自动恢复 | 1,000,000 行业务数据不变，190/190 探针写入全落盘 |
| MongoDB（文档存储层） | 3 节点副本集 `rs0`、多数派选举、`w:majority` 写确认 | 硬杀选举写中断约 9.31s；优雅停机交接 0 失败 | 硬宕机期间 6 次写超时/拒绝，新主选出后自动恢复 | 263 次确认写入在 3 节点全部存在（263/263/263） |
| AI 大模型服务 | 应用层多重重试（3 次 + 2s 退避）+ 本地规则模板降级 + Mongo 多版本追加 | 降级接口耗时约 6.3~7.1s，恢复后约 0.1~0.9s | HTTP 200 始终可用，模式 `LLM ↔ OFFLINE_RULE` 自动切换 | 所有版本（含降级版本）均作为新文档持久保存 |

---

## 五、原始产物索引

- TiKV 演练：`../m4-tikv/raw/`（`probe.csv`、`summary.txt`、`stores-before/during/recovered.json`、`containers/*.log`、`raft-key-events.txt`）
- MongoDB 副本集：`../m4-mongo-rs/`
  - `setup/`：`rs.initiate` 日志、`rs-conf.json`、三节点初始数据一致性核对
  - `hard-kill/`：SIGKILL 演练 `mongo_probe.csv`、`summary.txt`、选举状态 JSON、三节点容器日志与摘录
  - `graceful-stop/`：`docker stop` 优雅停机交接对照组原始日志
- AI 服务降级：`../m4-ai-degradation/`（`AI服务降级演练报告.md`、`ai-degradation-result.json`、`raw/` 下各阶段响应与版本快照、后端 WARN 日志、Mongo 文档 mode 核对、`user_settings` 备份）
"""
with open(os.path.join(OUT, "M4故障与高可用演练总报告.md"), "w", encoding="utf-8") as f:
    f.write(md)

# 给 graceful-stop 旧汇总加一行补充说明，避免误读旧措辞
gs = os.path.join(mg_dir, "summary.txt")
txt = open(gs, encoding="utf-8").read()
note = "\n[补充说明] 本组使用 docker stop 优雅停机：原生日志显示 MongoDB 在收到 SIGTERM 后立即执行 StepDown 与 Handing off election 将主角色移交给 27018，因此 0 写失败属于预期的优雅交接行为（并非探针异常）。\n"
if "补充说明" not in txt:
    open(gs, "w", encoding="utf-8").write(txt + note)

print("M4 report and figures generated ->", OUT)
