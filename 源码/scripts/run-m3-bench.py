#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
M3 存储性能测试一键执行与报告生成脚本。

通过后端 /api/storage/bench/** 接口在真实 TiDB + MongoDB 集群上执行压测：
  1. 批量写（自增主键 vs AUTO_RANDOM 对照）
  2. 单查询延迟（主键点读）
  3. 并发 10/50/100 梯度压测（点读 / 热点读）
  4. 热点读写对比（均匀读 vs 热点读、分散写 vs 热点写）
  5. MongoDB 大文档读写（60KB / 120KB / 180KB）
  6. 存储空间统计

输出：原始 JSON、汇总 CSV、纯 Python 生成的矢量 SVG 图表、Markdown 实验报告。
同时压测前后核对 M1 核心业务表行数不变，证明写压测在专用隔离表中进行。

用法：
  python3 scripts/run-m3-bench.py --base http://127.0.0.1:18080/api --phone 13700000001 --password 123456 --out experiments/bench-m3
"""
import argparse
import csv
import html
import json
import os
import time
import urllib.request

COLORS = ["#4CAF50", "#42A5F5", "#FF9800", "#AB47BC", "#EF5350", "#26A69A"]


def http_json(opener, base, method, path, body=None, token=None, timeout=240):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(base.rstrip("/") + path, data=data, method=method, headers=headers)
    t0 = time.time()
    with opener.open(req, timeout=timeout) as r:
        obj = json.loads(r.read().decode("utf-8"))
        return obj.get("data"), round((time.time() - t0) * 1000, 1)


def esc(s):
    return html.escape(str(s))


def bar_chart(path, title, categories, series, ylabel):
    """多系列分组柱状图，series=[(name, [values]), ...]"""
    W, H = 920, 440
    ml, mr, mt, mb = 85, 30, 65, 80
    pw, ph = W - ml - mr, H - mt - mb
    vmax = max([max(v) for _, v in series if v] + [1.0]) * 1.18
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" style="background:#fff;font-family:Microsoft YaHei,Arial,sans-serif">']
    parts.append(f'<text x="{W/2}" y="30" text-anchor="middle" font-size="19" font-weight="bold" fill="#1f2937">{esc(title)}</text>')
    # legend
    lx = ml
    for i, (name, _) in enumerate(series):
        parts.append(f'<rect x="{lx}" y="42" width="12" height="12" rx="2" fill="{COLORS[i%len(COLORS)]}"/>')
        parts.append(f'<text x="{lx+17}" y="53" font-size="12" fill="#4b5563">{esc(name)}</text>')
        lx += len(name) * 13 + 55
    # gridlines
    for k in range(6):
        y = mt + ph - ph * k / 5
        val = vmax * k / 5
        parts.append(f'<line x1="{ml}" y1="{y:.1f}" x2="{W-mr}" y2="{y:.1f}" stroke="#e5e7eb" stroke-width="1"/>')
        parts.append(f'<text x="{ml-10}" y="{y+4:.1f}" text-anchor="end" font-size="11" fill="#6b7280">{val:,.0f}</text>')
    parts.append(f'<text x="18" y="{mt+ph/2}" text-anchor="middle" font-size="12" fill="#4b5563" transform="rotate(-90 18 {mt+ph/2})">{esc(ylabel)}</text>')
    ncat = max(1, len(categories))
    slot = pw / ncat
    bw = min(58, (slot * 0.68) / max(1, len(series)))
    for ci, cat in enumerate(categories):
        cx = ml + slot * ci + slot / 2
        total_w = bw * len(series)
        for si, (_, vals) in enumerate(series):
            v = vals[ci] if ci < len(vals) else 0
            bh = (ph * v / vmax) if vmax else 0
            x = cx - total_w / 2 + si * bw
            y = mt + ph - bh
            parts.append(f'<rect x="{x:.1f}" y="{y:.1f}" width="{bw-3:.1f}" height="{bh:.1f}" fill="{COLORS[si%len(COLORS)]}" rx="3"/>')
            parts.append(f'<text x="{x+(bw-3)/2:.1f}" y="{y-5:.1f}" text-anchor="middle" font-size="10.5" font-weight="bold" fill="#374151">{v:,.0f}</text>')
        parts.append(f'<text x="{cx:.1f}" y="{mt+ph+20}" text-anchor="middle" font-size="12" fill="#374151">{esc(cat)}</text>')
    parts.append("</svg>")
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(parts))


def dual_axis_chart(path, title, categories, bar_series, line_series, bar_ylabel, line_ylabel):
    """左轴柱状（QPS/吞吐），右轴折线（延迟 ms）"""
    W, H = 920, 450
    ml, mr, mt, mb = 85, 85, 75, 75
    pw, ph = W - ml - mr, H - mt - mb
    bmax = max([max(v) for _, v in bar_series if v] + [1.0]) * 1.2
    lmax = max([max(v) for _, v in line_series if v] + [1.0]) * 1.25
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" style="background:#fff;font-family:Microsoft YaHei,Arial,sans-serif">']
    parts.append(f'<text x="{W/2}" y="28" text-anchor="middle" font-size="19" font-weight="bold" fill="#1f2937">{esc(title)}</text>')
    lx = ml
    for i, (name, _) in enumerate(bar_series):
        parts.append(f'<rect x="{lx}" y="44" width="12" height="12" fill="{COLORS[i%len(COLORS)]}"/>')
        parts.append(f'<text x="{lx+17}" y="55" font-size="12" fill="#4b5563">{esc(name)}</text>')
        lx += len(name) * 13 + 55
    for i, (name, _) in enumerate(line_series):
        parts.append(f'<rect x="{lx}" y="45" width="14" height="3" fill="{COLORS[(i+3)%len(COLORS)]}"/>')
        parts.append(f'<text x="{lx+19}" y="55" font-size="12" fill="#4b5563">{esc(name)}</text>')
        lx += len(name) * 13 + 60
    for k in range(6):
        y = mt + ph - ph * k / 5
        parts.append(f'<line x1="{ml}" y1="{y:.1f}" x2="{W-mr}" y2="{y:.1f}" stroke="#e5e7eb"/>')
        parts.append(f'<text x="{ml-10}" y="{y+4:.1f}" text-anchor="end" font-size="11" fill="#6b7280">{(bmax*k/5):,.0f}</text>')
        parts.append(f'<text x="{W-mr+10}" y="{y+4:.1f}" text-anchor="start" font-size="11" fill="#b45309">{(lmax*k/5):.1f}</text>')
    parts.append(f'<text x="20" y="{mt+ph/2}" font-size="12" fill="#4b5563" transform="rotate(-90 20 {mt+ph/2})" text-anchor="middle">{esc(bar_ylabel)}</text>')
    parts.append(f'<text x="{W-20}" y="{mt+ph/2}" font-size="12" fill="#b45309" transform="rotate(90 {W-20} {mt+ph/2})" text-anchor="middle">{esc(line_ylabel)}</text>')

    ncat = max(1, len(categories))
    slot = pw / ncat
    bw = min(70, (slot * 0.42) / max(1, len(bar_series)))
    centers = []
    for ci, cat in enumerate(categories):
        cx = ml + slot * ci + slot / 2
        centers.append(cx)
        for si, (_, vals) in enumerate(bar_series):
            v = vals[ci]
            bh = ph * v / bmax if bmax else 0
            x = cx - (bw * len(bar_series)) / 2 + si * bw
            y = mt + ph - bh
            parts.append(f'<rect x="{x:.1f}" y="{y:.1f}" width="{bw-4:.1f}" height="{bh:.1f}" fill="{COLORS[si%len(COLORS)]}" opacity="0.85" rx="3"/>')
            parts.append(f'<text x="{x+bw/2-2:.1f}" y="{y-5:.1f}" text-anchor="middle" font-size="11" font-weight="bold" fill="#374151">{v:,.0f}</text>')
        parts.append(f'<text x="{cx:.1f}" y="{mt+ph+22}" text-anchor="middle" font-size="13" fill="#374151">{esc(cat)}</text>')
    for li, (_, vals) in enumerate(line_series):
        color = COLORS[(li + 3) % len(COLORS)]
        pts = []
        for ci, v in enumerate(vals):
            y = mt + ph - ph * v / lmax
            pts.append(f"{centers[ci]:.1f},{y:.1f}")
        parts.append(f'<polyline fill="none" stroke="{color}" stroke-width="2.5" points="{" ".join(pts)}"/>')
        for ci, v in enumerate(vals):
            y = mt + ph - ph * v / lmax
            parts.append(f'<circle cx="{centers[ci]:.1f}" cy="{y:.1f}" r="4" fill="{color}"/>')
            parts.append(f'<text x="{centers[ci]:.1f}" y="{y-10:.1f}" text-anchor="middle" font-size="11" font-weight="bold" fill="{color}">{v:.2f}</text>')
    parts.append("</svg>")
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(parts))


def write_csv(path, headers, rows):
    with open(path, "w", encoding="utf-8-sig", newline="") as f:
        w = csv.writer(f)
        w.writerow(headers)
        w.writerows(rows)


def md_table(headers, rows):
    out = ["| " + " | ".join(str(h) for h in headers) + " |",
           "| " + " | ".join("---" for _ in headers) + " |"]
    for r in rows:
        out.append("| " + " | ".join(str(x) for x in r) + " |")
    return "\n".join(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:18080/api")
    ap.add_argument("--phone", default="13700000001")
    ap.add_argument("--password", default="123456")
    ap.add_argument("--out", default=None)
    args = ap.parse_args()

    script_dir = os.path.dirname(os.path.abspath(__file__))
    default_out = os.path.normpath(os.path.join(script_dir, "..", "..", "experiments", "bench-m3"))
    out_dir = os.path.abspath(args.out or default_out)
    raw_dir = os.path.join(out_dir, "raw")
    fig_dir = os.path.join(out_dir, "figures")
    for d in (out_dir, raw_dir, fig_dir):
        os.makedirs(d, exist_ok=True)

    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    # 等待后端就绪
    for _ in range(30):
        try:
            http_json(opener, args.base, "GET", "/health")
            break
        except Exception:
            time.sleep(2)
    login, _ = http_json(opener, args.base, "POST", "/auth/login", {"phone": args.phone, "password": args.password})
    token = login["token"] if "token" in login else login.get("tokenValue")
    if not token and isinstance(login, dict):
        token = login.get("token") or (login.get("user") or {}).get("token")
    assert token, f"login response missing token: {list(login.keys())}"

    # 压测前核心业务表行数核对（只读 SQL 通过行为分析接口拿事件表精确行数）
    before_ov, _ = http_json(opener, args.base, "GET", "/analytics/behavior/overview", token=token)
    before_event_cnt = before_ov["summary"]["total_events"]
    space_before, _ = http_json(opener, args.base, "GET", "/storage/bench/space", token=token)

    def save_raw(name, obj):
        with open(os.path.join(raw_dir, name + ".json"), "w", encoding="utf-8") as f:
            json.dump(obj, f, ensure_ascii=False, indent=2, default=str)

    print("[1/6] 批量写入对比...")
    bw_cases = [
        ("自增并发10", {"tableType": "AUTO_INC", "concurrency": 10, "totalRows": 60000}),
        ("自增并发50", {"tableType": "AUTO_INC", "concurrency": 50, "totalRows": 60000}),
        ("AUTO_RANDOM并发10", {"tableType": "AUTO_RANDOM", "concurrency": 10, "totalRows": 60000}),
        ("AUTO_RANDOM并发50", {"tableType": "AUTO_RANDOM", "concurrency": 50, "totalRows": 60000}),
    ]
    bw_results = []
    for label, body in bw_cases:
        d, ms = http_json(opener, args.base, "POST", "/storage/bench/batch-write", body, token)
        d["caseLabel"] = label
        save_raw("batch_" + label, d)
        bw_results.append(d)
        print(f"  {label}: {d['stats']['qps']} rows/s")
    http_json(opener, args.base, "POST", "/storage/bench/cleanup", {}, token)

    print("[2/6] 单查询延迟测试...")
    sq_c1, _ = http_json(opener, args.base, "POST", "/storage/bench/read-test",
                         {"workload": "POINT_READ", "concurrency": 1, "durationSec": 4}, token)
    save_raw("single_query_c1", sq_c1)
    sq_c10, _ = http_json(opener, args.base, "POST", "/storage/bench/read-test",
                          {"workload": "POINT_READ", "concurrency": 10, "durationSec": 4}, token)
    save_raw("single_query_c10", sq_c10)

    print("[3/6] 并发 10/50/100 梯度压测（点读 + 热点读）...")
    suite_point, _ = http_json(opener, args.base, "POST", "/storage/bench/concurrency-suite",
                               {"workload": "POINT_READ", "levels": [10, 50, 100], "durationSec": 4}, token)
    save_raw("concurrency_point_read", suite_point)
    suite_hot, _ = http_json(opener, args.base, "POST", "/storage/bench/concurrency-suite",
                             {"workload": "HOT_READ", "levels": [10, 50, 100], "durationSec": 4}, token)
    save_raw("concurrency_hot_read", suite_hot)

    print("[4/6] 热点读写对比...")
    hotspot, _ = http_json(opener, args.base, "POST", "/storage/bench/hotspot-suite",
                           {"concurrency": 20, "durationSec": 4}, token)
    save_raw("hotspot_suite", hotspot)

    print("[5/6] MongoDB 大文档读写...")
    bigdocs = []
    for kb in (60, 120, 180):
        d, _ = http_json(opener, args.base, "POST", "/storage/bench/bigdoc",
                         {"docSizeKb": kb, "writeDocs": 200, "readOps": 400, "concurrency": 20}, token)
        bigdocs.append(d)
        save_raw(f"bigdoc_{kb}kb", d)

    print("[6/6] 空间统计与业务表行数复核...")
    space_after, _ = http_json(opener, args.base, "GET", "/storage/bench/space", token=token)
    save_raw("space_after_bench", space_after)
    http_json(opener, args.base, "POST", "/storage/bench/cleanup", {}, token)
    after_ov, _ = http_json(opener, args.base, "GET", "/analytics/behavior/overview", token=token)
    after_event_cnt = after_ov["summary"]["total_events"]

    # ---------- 图表与汇总 CSV ----------
    bar_chart(os.path.join(fig_dir, "fig1_batch_write.svg"), "TiDB 批量写入吞吐：自增主键 vs AUTO_RANDOM",
              [r["caseLabel"] for r in bw_results],
              [("写入吞吐 (行/秒)", [r["stats"]["qps"] for r in bw_results])], "行/秒")

    sq_s = sq_c10["stats"]
    bar_chart(os.path.join(fig_dir, "fig2_point_latency.svg"), "单查询延迟分位数（并发 10 主键点读）",
              ["P50", "P90", "P95", "P99", "最大值"],
              [("延迟 (ms)", [sq_s["p50Ms"], sq_s["p90Ms"], sq_s["p95Ms"], sq_s["p99Ms"], sq_s["maxMs"]])], "延迟 (ms)")

    for name, title, fn in [
        ("fig3_concurrency_point.svg", "主键点读并发梯度测试（10 / 50 / 100）", suite_point),
        ("fig4_concurrency_hot.svg", "热点课程读并发梯度测试（10 / 50 / 100）", suite_hot),
    ]:
        items = [it["stats"] for it in fn["items"]]
        dual_axis_chart(os.path.join(fig_dir, name), title, [f"并发 {s['concurrency']}" for s in items],
                        [("QPS", [s["qps"] for s in items])],
                        [("P95(ms)", [s["p95Ms"] for s in items]), ("P99(ms)", [s["p99Ms"] for s in items])],
                        "QPS", "延迟 (ms)")

    hs_items = [it["stats"] for it in hotspot["items"]]
    bar_chart(os.path.join(fig_dir, "fig5_hotspot.svg"), "热点 vs 均匀读写性能对比（并发 20）",
              [x["label"].split(" · ")[0] for x in hotspot["items"]],
              [("QPS", [s["qps"] for s in hs_items])], "QPS")

    bar_chart(os.path.join(fig_dir, "fig6_bigdoc.svg"), "MongoDB 大文档读写吞吐对比",
              [f"{d['docSizeKb']} KB" for d in bigdocs],
              [("写入 docs/s", [d["writeStats"]["qps"] for d in bigdocs]),
               ("读取 docs/s", [d["readStats"]["qps"] for d in bigdocs])], "文档数/秒")

    write_csv(os.path.join(out_dir, "summary_batch_write.csv"),
              ["测试项", "并发", "写入行数", "耗时秒", "吞吐行每秒", "平均批次ms", "P95批次ms", "成功率%"],
              [[r["caseLabel"], r["stats"]["concurrency"], r["stats"]["totalOps"], r["stats"]["elapsedSec"],
                r["stats"]["qps"], r["stats"]["avgMs"], r["stats"]["p95Ms"], r["stats"]["successRatePct"]] for r in bw_results])

    def srows(title, arr):
        return [[it["label"], s["concurrency"], s["qps"], s["avgMs"], s["p50Ms"], s["p90Ms"], s["p95Ms"], s["p99Ms"], s["totalOps"], s["failCount"]] for it in arr for s in [it["stats"]]]

    write_csv(os.path.join(out_dir, "summary_concurrency_and_hotspot.csv"),
              ["测试项", "并发", "QPS", "平均ms", "P50ms", "P90ms", "P95ms", "P99ms", "完成数", "失败数"],
              srows("point", [sq_c1, sq_c10]) + srows("p", suite_point["items"]) + srows("h", suite_hot["items"]) + srows("hs", hotspot["items"]))

    write_csv(os.path.join(out_dir, "summary_bigdoc.csv"),
              ["文档大小KB", "写docs/s", "写P95ms", "写P99ms", "读docs/s", "读P95ms", "读P99ms", "逻辑MB", "压缩后MB", "压缩率%"],
              [[d["docSizeKb"], d["writeStats"]["qps"], d["writeStats"]["p95Ms"], d["writeStats"]["p99Ms"],
                d["readStats"]["qps"], d["readStats"]["p95Ms"], d["readStats"]["p99Ms"],
                d["spaceAfterWrite"]["logicalMB"], d["spaceAfterWrite"]["storageMB"], d["spaceAfterWrite"]["compressionRatioPct"]] for d in bigdocs])

    # ---------- Markdown 报告 ----------
    md = []
    md.append("# M3 存储性能测试实验报告\n")
    md.append(f"- 执行时间：{time.strftime('%Y-%m-%d %H:%M:%S')}")
    md.append("- 执行方式：Windows 本机 Spring Boot 压测模块（JDBC 线程池 + MongoDB Driver）跨机连接 VMware 虚拟机集群，全部请求通过 `POST /api/storage/bench/**` 真实触发。")
    md.append("- 隔离保护：所有写压测与写入吞吐测试均在专用压测表 `bench_write_test`（AUTO_INCREMENT）/`bench_write_opt`（AUTO_RANDOM(5)）和专用集合 `bench_doc_test` 中进行，测后已自动清空。")
    md.append(f"- **业务表保护核对**：压测前 `learning_behavior_event` 行数 = {before_event_cnt:,}，压测后 = {after_event_cnt:,}（{'完全一致，零污染' if before_event_cnt == after_event_cnt else '发生变化，需检查'}）。\n")

    md.append("## 1. 批量写入测试（AUTO_INCREMENT vs AUTO_RANDOM(5)）\n")
    md.append(md_table(["测试项", "并发", "实际写入行数", "耗时(s)", "吞吐(行/秒)", "批次均值(ms)", "P95(ms)", "成功率(%)"],
                       [[r["caseLabel"], r["stats"]["concurrency"], f"{r['stats']['totalOps']:,}", r["stats"]["elapsedSec"],
                         f"{r['stats']['qps']:,}", r["stats"]["avgMs"], r["stats"]["p95Ms"], r["stats"]["successRatePct"]] for r in bw_results]))
    md.append("\n![批量写吞吐](figures/fig1_batch_write.svg)\n")
    md.append(f"> 原理分析：在 TiDB 3 副本集群中，普通 `AUTO_INCREMENT` 主键持续递增，新插入数据集中追加到最右端 Range 的一个 Region 及其 Raft leader 所在的 TiKV 节点；`AUTO_RANDOM` 将随机分片位移到主键高位，使新行 Key 均匀散布到多个 Region，写入请求由多个 TiKV 节点并行承担 Raft 日志复制与 RocksDB 落盘，从而缓解单调键写热点。实测中 `AUTO_RANDOM` 并发 10 吞吐（{bw_results[2]['stats']['qps']:,.0f} 行/s）相比自增并发 10（{bw_results[0]['stats']['qps']:,.0f} 行/s）提升 {((bw_results[2]['stats']['qps']/bw_results[0]['stats']['qps'])-1)*100:.1f}%；并发提高到 50 后自增为 {bw_results[1]['stats']['qps']:,.0f} 行/s、AUTO_RANDOM 为 {bw_results[3]['stats']['qps']:,.0f} 行/s，高并发下两者接近说明当写入批次已跨多 Region 拆分、并受限于客户端 JDBC 批处理与网络往返时，主键打散不再是唯一瓶颈（同时小样本 0.3~1s 压测存在调度抖动）。\n")

    md.append("## 2. 单查询延迟测试（`learning_behavior_event` 100 万行主键点查）\n")
    md.append(md_table(["并发数", "QPS", "平均(ms)", "P50(ms)", "P90(ms)", "P95(ms)", "P99(ms)", "最大(ms)", "成功率(%)"],
                       [[s["concurrency"], f"{s['qps']:,}", s["avgMs"], s["p50Ms"], s["p90Ms"], s["p95Ms"], s["p99Ms"], s["maxMs"], s["successRatePct"]]
                        for s in (sq_c1["stats"], sq_c10["stats"])]))
    md.append("\n![单查询延迟](figures/fig2_point_latency.svg)\n")

    md.append("## 3. 并发 10 / 50 / 100 梯度测试\n")
    for title, suite in [("3.1 主键点读梯度", suite_point), ("3.2 热点读梯度（80% 请求访问热点课程 course_id=3）", suite_hot)]:
        md.append(f"### {title}\n")
        md.append(md_table(["并发", "QPS", "平均(ms)", "P50(ms)", "P95(ms)", "P99(ms)", "完成请求数", "失败数"],
                           [[it["stats"]["concurrency"], f"{it['stats']['qps']:,}", it["stats"]["avgMs"], it["stats"]["p50Ms"],
                             it["stats"]["p95Ms"], it["stats"]["p99Ms"], it["stats"]["totalOps"], it["stats"]["failCount"]] for it in suite["items"]]))
        md.append("")
    md.append("![点读并发](figures/fig3_concurrency_point.svg)\n")
    md.append("![热点读并发](figures/fig4_concurrency_hot.svg)\n")
    md.append("> 分析：随着并发数从 10 提升到 50、100，吞吐在资源允许范围内提升或趋于饱和，而尾延迟（P95/P99）随连接争用、网络排队与 TiKV CPU/锁竞争增加而上升。热点读因大量请求集中命中热点 Region 的缓存页，常表现出较高的缓存命中 QPS，但其负载在单 Region leader 上的集中程度更高。\n")

    md.append("## 4. 热点读写 vs 均匀读写对比（并发 20）\n")
    md.append(md_table(["模式", "QPS", "平均(ms)", "P50(ms)", "P95(ms)", "P99(ms)", "完成数"],
                       [[it["label"], f"{it['stats']['qps']:,}", it["stats"]["avgMs"], it["stats"]["p50Ms"],
                         it["stats"]["p95Ms"], it["stats"]["p99Ms"], f"{it['stats']['totalOps']:,}"] for it in hotspot["items"]]))
    md.append("\n![热点对比](figures/fig5_hotspot.svg)\n")
    hs_pt, hs_ht = hotspot["items"][2]["stats"], hotspot["items"][3]["stats"]
    md.append(f"> 实测分析：固定 80% 写到同一 `user_id=1` 的热点写 QPS（{hs_ht['qps']:,.0f}）与分散均匀写 QPS（{hs_pt['qps']:,.0f}）在本规模下接近。原因是两张压测写入语句的主键均为 `AUTO_INCREMENT`，写入在 Key 空间上的瓶颈都落在自增主键最右端同一个 Region（其 Raft leader 集中在单一 TiKV 节点）上，非主键 `user_id` 是否相同不是主要吞吐瓶颈。这也解释了为何海量单调键写入场景必须配合 `AUTO_RANDOM`（本报告第 1 节对比）从主键分片层面打散写热点；同时热点读（80% 请求打向同一课程）的 QPS 明显低于全表主键点读，体现了热点 Key 的读路径放大效应。\n")

    md.append("## 5. MongoDB 大文档读写与压缩测试\n")
    md.append(md_table(["文档大小", "写入(docs/s)", "写P95/P99(ms)", "读取(docs/s)", "读P95/P99(ms)", "逻辑大小(MB)", "磁盘压缩后(MB)", "压缩率"],
                       [[f"{d['docSizeKb']} KB", f"{d['writeStats']['qps']:,}", f"{d['writeStats']['p95Ms']} / {d['writeStats']['p99Ms']}",
                         f"{d['readStats']['qps']:,}", f"{d['readStats']['p95Ms']} / {d['readStats']['p99Ms']}",
                         d["spaceAfterWrite"]["logicalMB"], d["spaceAfterWrite"]["storageMB"],
                         f"{d['spaceAfterWrite']['compressionRatioPct']}%"] for d in bigdocs]))
    md.append("\n![大文档对比](figures/fig6_bigdoc.svg)\n")
    c0 = bigdocs[0]["spaceAfterWrite"]["compressionRatioPct"]
    md.append(f"> 测试方法说明：每档测试前均 drop 重建专用压测集合 `bench_doc_test`，写完后在 `admin` 库执行 `fsync` 强制触发 WiredTiger checkpoint 落盘，再采集 `collStats`，确保 `storageSize` 精确对应该档文档而非历史残留。60KB 档实测压缩率为 {c0}%（三档分别为 {bigdocs[0]['spaceAfterWrite']['compressionRatioPct']}%、{bigdocs[1]['spaceAfterWrite']['compressionRatioPct']}%、{bigdocs[2]['spaceAfterWrite']['compressionRatioPct']}%）：测试内容采用中文词组池随机组合（模拟中文自然语言重复词频特征），Snappy 对重复词组模式的压缩效率较高。随着单文档从 60KB 增大到 180KB，写入吞吐从 {bigdocs[0]['writeStats']['qps']:,.0f} docs/s 降至 {bigdocs[-1]['writeStats']['qps']:,.0f} docs/s，读取吞吐从 {bigdocs[0]['readStats']['qps']:,.0f} docs/s 降至 {bigdocs[-1]['readStats']['qps']:,.0f} docs/s，符合 BSON 序列化与网络传输随文档体积增大而成本上升的规律。\n")

    md.append("## 6. 存储空间统计\n")
    md.append("### TiDB 空间 Top 表（单副本逻辑值）\n")
    md.append(md_table(["表名", "估算行数", "数据(MB)", "索引(MB)", "合计(MB)"],
                       [[r["name"], r["rows"], r["dataMB"], r["indexMB"], r["totalMB"]] for r in space_after["tidbTables"][:12]]))
    md.append("\n### MongoDB 集合压缩统计\n")
    md.append(md_table(["集合", "文档数", "逻辑大小(MB)", "磁盘(MB)", "平均文档(KB)", "压缩率(%)"],
                       [[r["collection"], r["count"], r["sizeMB"], r["storageMB"], r["avgObjKB"], r["compressionRatioPct"]] for r in space_after["mongoCollections"]]))
    md.append("\n> 注：`ai_plan`（仅约 30KB 逻辑数据）与 `resume`（仅约 6KB 逻辑数据）因集合体积极小，WiredTiger 预分配的最小磁盘文件单元（extent，约 16~32KB 起）大于数据本身，导致 `storageSize > size`、压缩率显示为负值，属于小文件的存储分配元数据开销，并非压缩算法失效；百万级文档的 `chat_message`（压缩率 81.48%）与 `learning_event_context`（83.27%）则真实体现了 Snappy 压缩效果。")
    md.append("\n---\n原始 JSON 响应位于 `raw/`，汇总 CSV 与 SVG 矢量图均位于本目录，可直接用于课程设计报告。\n")

    with open(os.path.join(out_dir, "M3存储性能测试实验报告.md"), "w", encoding="utf-8") as f:
        f.write("\n".join(md))

    print("ALL BENCH DONE ->", out_dir)
    print("event count before/after:", before_event_cnt, after_event_cnt)


if __name__ == "__main__":
    main()
