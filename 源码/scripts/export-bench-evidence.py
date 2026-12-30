import argparse
import csv
import json
import math
import re
import time
import urllib.request
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RAW_DIR = ROOT / "experiments" / "bench-m3" / "raw"
EVIDENCE_DIR = ROOT / "experiments" / "bench-m3" / "evidence"
FIG_DIR = ROOT / "experiments" / "bench-m3" / "figs"
LEGACY_FIG_DIR = ROOT / "experiments" / "bench-m3" / "figures"
REPORT_FIG_DIR = ROOT / "output" / "report-build" / "stage2" / "figures"
MARKER = "\nLATENCIES_MS="


def api(base, method, path, token=None, body=None):
    headers = {"Accept": "application/json"}
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode("utf-8")
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=180) as resp:
        payload = json.loads(resp.read().decode("utf-8"))
    if isinstance(payload, dict) and "code" in payload:
        if payload["code"] != 200:
            raise RuntimeError(f"{path}: {payload}")
        return payload.get("data")
    return payload


def login(base, phone, password):
    data = api(base, "POST", "/auth/login", body={"phone": phone, "password": password})
    token = data.get("token") or data.get("tokenValue")
    if not token:
        raise RuntimeError("登录响应缺少 token")
    return token


def save_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


def percentile(sorted_values, ratio):
    if not sorted_values:
        return 0.0
    index = math.ceil(ratio * len(sorted_values)) - 1
    index = min(max(index, 0), len(sorted_values) - 1)
    return sorted_values[index]


def round2(value):
    return round(value + 1e-9, 2)


def stats_of(item):
    if isinstance(item.get("stats"), dict):
        return item["stats"]
    if isinstance(item.get("result"), dict) and isinstance(item["result"].get("stats"), dict):
        return item["result"]["stats"]
    return {}


def safe_name(item):
    label = str(item.get("label") or item.get("benchType") or item.get("type") or "bench")
    return re.sub(r"[^0-9A-Za-z_-]+", "_", label).strip("_")[:70]


def export_samples(history):
    EVIDENCE_DIR.mkdir(parents=True, exist_ok=True)
    rows = []
    exported = 0
    for item in history:
        raw_log = item.get("rawLog") or ""
        if MARKER not in raw_log:
            continue
        samples = json.loads(raw_log.split(MARKER, 1)[1])
        samples = [float(v) for v in samples]
        if not samples:
            continue
        stats = stats_of(item)
        record_id = item.get("recordId") or item.get("id") or "unknown"
        stem = f"{record_id}_{safe_name(item)}"
        csv_path = EVIDENCE_DIR / f"{stem}.csv"
        ordered = sorted(samples)
        with csv_path.open("w", encoding="utf-8-sig", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["sequence", "latency_ms"])
            writer.writerows(enumerate(samples, 1))
        calculated = {
            "count": len(samples),
            "p50Ms": round2(percentile(ordered, 0.50)),
            "p95Ms": round2(percentile(ordered, 0.95)),
            "p99Ms": round2(percentile(ordered, 0.99)),
            "maxMs": round2(ordered[-1]),
        }
        stored = {
            "count": stats.get("totalRequests"),
            "p50Ms": stats.get("p50Ms"),
            "p95Ms": stats.get("p95Ms"),
            "p99Ms": stats.get("p99Ms"),
            "maxMs": stats.get("maxMs"),
        }
        match = all(
            stored[key] is None or abs(float(stored[key]) - float(value) < 0.011)
            for key, value in calculated.items()
        )
        rows.append({
            "recordId": record_id,
            "label": item.get("label"),
            "csv": csv_path.name,
            "stored": stored,
            "recalculated": calculated,
            "match": match,
        })
        exported += 1
    save_json(EVIDENCE_DIR / "percentile-recalculation.json", rows)
    with (EVIDENCE_DIR / "percentile-recalculation.csv").open("w", encoding="utf-8-sig", newline="") as f:
        fields = ["recordId", "label", "csv", "sampleCount", "storedP50", "actualP50", "storedP95", "actualP95", "storedP99", "actualP99", "match"]
        writer = csv.DictWriter(f, fieldnames=fields)
        writer.writeheader()
        for row in rows:
            writer.writerow({
                "recordId": row["recordId"], "label": row["label"], "csv": row["csv"],
                "sampleCount": row["recalculated"]["count"],
                "storedP50": row["stored"]["p50Ms"], "actualP50": row["recalculated"]["p50Ms"],
                "storedP95": row["stored"]["p95Ms"], "actualP95": row["recalculated"]["p95Ms"],
                "storedP99": row["stored"]["p99Ms"], "actualP99": row["recalculated"]["p99Ms"],
                "match": row["match"],
            })
    return rows, exported


def render_chart(raw, filename, title):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
    plt.rcParams["axes.unicode_minus"] = False
    items = [entry["stats"] for entry in raw["items"]]
    labels = [str(item["concurrency"]) for item in items]
    qps = [item["qps"] for item in items]
    p95 = [item["p95Ms"] for item in items]
    p99 = [item["p99Ms"] for item in items]
    fig, left = plt.subplots(figsize=(10, 5.4), dpi=160)
    right = left.twinx()
    left.plot(labels, qps, marker="o", linewidth=2.2, color="#16845E", label="QPS")
    right.plot(labels, p95, marker="s", linewidth=2, color="#2878B5", label="P95(ms)")
    right.plot(labels, p99, marker="^", linewidth=2, color="#D9534F", label="P99(ms)")
    left.set_title(title, fontsize=15, fontweight="bold")
    left.set_xlabel("并发数")
    left.set_ylabel("QPS", color="#16845E")
    right.set_ylabel("延迟（ms）")
    left.grid(axis="y", alpha=0.22)
    lines = left.get_lines() + right.get_lines()
    left.legend(lines, [line.get_label() for line in lines], loc="upper left")
    fig.tight_layout()
    for directory in (FIG_DIR, LEGACY_FIG_DIR, REPORT_FIG_DIR):
        directory.mkdir(parents=True, exist_ok=True)
        fig.savefig(directory / f"{filename}.png", bbox_inches="tight")
        svg_path = directory / f"{filename}.svg"
        fig.savefig(svg_path, bbox_inches="tight")
        svg_path.write_text("\n".join(line.rstrip() for line in svg_path.read_text(encoding="utf-8").splitlines()) + "\n", encoding="utf-8")
    plt.close(fig)


def write_summary(history, rows, exported):
    lines = [
        "# 压测逐请求样本与独立复算说明",
        "",
        f"导出时间：{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}",
        "",
        "`storage-bench-history.json` 来自后端历史导出接口；同名 CSV 保存每次真实请求的延迟序列。",
        "独立复算采用与后端一致的升序分位索引 `ceil(p×N)-1`，不由汇总值反推样本。",
        "",
        f"含逐请求样本的记录数：{exported}",
        "",
        "| 记录 | 测试项 | 样本数 | P50 复算(ms) | P95 复算(ms) | P99 复算(ms) | 与存储值一致 |",
        "|---|---|---:|---:|---:|---:|---|",
    ]
    for row in rows:
        actual = row["recalculated"]
        lines.append(f"| {row['recordId']} | {row['label']} | {actual['count']} | {actual['p50Ms']} | {actual['p95Ms']} | {actual['p99Ms']} | {'是' if row['match'] else '否'} |")
    lines.extend([
        "",
        "说明：历史旧记录若只有汇总 JSON，会保留在原目录但不参与本次独立复算；新记录均包含 `LATENCIES_MS` 原始样本。",
        "每组只读压测持续 4 秒，属于数据库短窗微基准，不表述为长时稳定性测试。",
    ])
    (EVIDENCE_DIR / "README.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    save_json(EVIDENCE_DIR / "storage-bench-history.json", history)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8080/api")
    parser.add_argument("--phone", default="13700000001")
    parser.add_argument("--password", default="123456")
    parser.add_argument("--refresh", action="store_true")
    parser.add_argument("--duration", type=int, default=4)
    args = parser.parse_args()
    token = login(args.base, args.phone, args.password)
    if args.refresh:
        for workload, filename in [("POINT_READ", "concurrency_point_read.json"), ("HOT_READ", "concurrency_hot_read.json")]:
            result = api(args.base, "POST", "/storage/bench/concurrency-suite", token, {
                "workload": workload,
                "levels": [10, 50, 100],
                "durationSec": args.duration,
            })
            save_json(RAW_DIR / filename, result)
            print(f"REFRESHED {filename}")
    for workload, filename in [("POINT_READ", "concurrency_point_read.json"), ("HOT_READ", "concurrency_hot_read.json")]:
        saved = json.loads((RAW_DIR / filename).read_text(encoding="utf-8"))
        render_chart(saved, "fig3_concurrency_point" if workload == "POINT_READ" else "fig4_concurrency_hot", "主键点读并发梯度测试（10 / 50 / 100）" if workload == "POINT_READ" else "热点课程读并发梯度测试（10 / 50 / 100）")
    history = api(args.base, "GET", "/storage/bench/history/export?format=json", token)
    rows, exported = export_samples(history)
    write_summary(history, rows, exported)
    print(f"EVIDENCE_DIR={EVIDENCE_DIR}")
    print(f"SAMPLE_RECORDS={exported}")
    if args.refresh and exported < 6:
        raise RuntimeError("新压测记录的逐请求样本不足 6 条")
    mismatches = [row for row in rows if not row["match"]]
    if mismatches:
        raise RuntimeError(f"独立复算与存储值不一致：{mismatches}")


if __name__ == "__main__":
    main()