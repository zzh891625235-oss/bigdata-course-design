#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
智途AI · 大数据存储课程设计 —— 并发压测脚本（P50 / P95 / P99 + 原始延迟日志）

支持 4 类负载：
    tidb_read    热点/均匀点查聚合：按 site_id + 日期范围统计点击量
    tidb_write   写入压测：--table 选择自增主键表或 AUTO_RANDOM 对照表
    mongo_read   热点/均匀查询：按 userId + chatType 取最近 20 条对话
    （localhost 直连 TiDB / MongoDB，不经过后端 HTTP 层）

用法：
    pip install -r scripts/requirements.txt
    # TiDB 热点读 30 秒、32 并发
    python scripts/bench.py --workload tidb_read --dist hot --concurrency 32 --duration 30
    # TiDB 均匀读
    python scripts/bench.py --workload tidb_read --dist uniform --concurrency 32 --duration 30
    # 写入热点对比：自增主键（热点） vs AUTO_RANDOM（打散）
    python scripts/bench.py --workload tidb_write --table learning_behavior_log     --concurrency 32 --duration 30
    python scripts/bench.py --workload tidb_write --table learning_behavior_log_opt --concurrency 32 --duration 30
    # MongoDB 热点读 / 均匀读
    python scripts/bench.py --workload mongo_read --dist hot     --concurrency 32 --duration 30
    python scripts/bench.py --workload mongo_read --dist uniform --concurrency 32 --duration 30

输出（默认写到 课程设计目录/experiments/logs/）：
    <bash-output-dir>/latencies.csv   每一次操作的原始延迟（ts_ms, thread, latency_ms, ok）
    <bash-output-dir>/summary.json    P50/P90/P95/P99、QPS、失败数等汇总

说明：
    * 每次操作单连接单请求（autocommit=True），衡量的是数据库端到端延迟；
    * tidb_write 写入的压测行 code_module='BMK'，结束后默认删除（--keep-bench-rows 可保留）；
    * mongo_read 依赖 chat_message 上的复合索引 (userId, chatType, createdAt)，脚本会自动确保索引存在。
"""
import argparse
import csv
import json
import math
import os
import queue
import random
import sys
import threading
import time
from datetime import datetime

import pymysql

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))  # 源码/
DEFAULT_OUT_ROOT = os.path.normpath(os.path.join(BASE_DIR, "..", "experiments", "logs"))
# OULAD 实测 Top5 热点学习资源（按记录数排序）
DEFAULT_HOT_SITES = [882537, 716238, 716216, 882545, 909013]


def log(msg):
    print(time.strftime("[%H:%M:%S] ") + msg, flush=True)


def parse_args():
    p = argparse.ArgumentParser(description="课设并发压测（TiDB / MongoDB）")
    p.add_argument("--workload", required=True, choices=["tidb_read", "tidb_write", "mongo_read"])
    p.add_argument("--dist", default="hot", choices=["hot", "uniform"], help="读负载的数据分布")
    p.add_argument("--table", default="learning_behavior_log",
                   choices=["learning_behavior_log", "learning_behavior_log_opt"])
    p.add_argument("--concurrency", type=int, default=32)
    p.add_argument("--duration", type=int, default=30, help="压测秒数（默认 30）")
    p.add_argument("--warmup", type=int, default=3, help="预热秒数（默认 3，不计入统计）")
    p.add_argument("--host", default=os.environ.get("DB_HOST", "127.0.0.1"))
    p.add_argument("--port", type=int, default=int(os.environ.get("DB_PORT", "4000")))
    p.add_argument("--user", default=os.environ.get("DB_USERNAME", "root"))
    p.add_argument("--password", default=os.environ.get("DB_PASSWORD", ""))
    p.add_argument("--database", default=os.environ.get("DB_NAME", "zhitu_ai"))
    p.add_argument("--mongo-uri", default=os.environ.get("MONGO_URI", "mongodb://127.0.0.1:27017/zhitu_ai"))
    p.add_argument("--hot-sites", default=",".join(str(x) for x in DEFAULT_HOT_SITES),
                   help="热点 site_id 列表，逗号分隔")
    p.add_argument("--out-root", default=DEFAULT_OUT_ROOT)
    p.add_argument("--keep-bench-rows", action="store_true", help="tidb_write 结束后保留压测行")
    p.add_argument("--tag", default="", help="输出目录后缀标签（可选）")
    p.add_argument("--seed", type=int, default=42)
    return p.parse_args()


# ------------------------- 样本准备 -------------------------

def mysql_connect(args):
    return pymysql.connect(
        host=args.host, port=args.port, user=args.user, password=args.password,
        database=args.database, charset="utf8mb4", autocommit=True,
        connect_timeout=10, read_timeout=60, write_timeout=60,
    )


def sample_site_ids(args, conn):
    """取一批非热点 site_id 作为均匀分布的候选（利用 idx_site 索引，取 3000 个即可）"""
    hot = set(args.hot_keys)
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT DISTINCT site_id FROM learning_behavior_log LIMIT 4000")
            ids = [int(r[0]) for r in cur.fetchall()]
        pool = [x for x in ids if x not in hot]
        if pool:
            return pool
    except Exception as e:
        log("采样 site_id 失败（%s），回退使用 hot 列表" % e)
    return list(hot)


def get_hot_sites(args):
    out = []
    for s in args.hot_sites.split(","):
        s = s.strip()
        if s.isdigit():
            out.append(int(s))
    return out or DEFAULT_HOT_SITES


def load_synthetic_user_ids(args):
    """合成用户（手机号 137 开头）按 id 升序；前 5 个是 gen-bigdata 的热点用户"""
    conn = mysql_connect(args)
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT id, phone FROM user WHERE phone LIKE '137%%' ORDER BY id")
            rows = cur.fetchall()
        return [int(r[0]) for r in rows if str(r[1] or "").startswith("137") and len(str(r[1])) == 11]
    finally:
        conn.close()


# ------------------------- 单个操作 -------------------------

def tidb_read_op(conn, args, sites, hot_pool):
    site = random.choice(hot_pool) if args.dist == "hot" else random.choice(sites)
    start = random.randint(-30, 60)
    end = start + random.randint(30, 120)
    with conn.cursor() as cur:
        cur.execute(
            "SELECT COUNT(*), COALESCE(SUM(sum_click), 0) FROM learning_behavior_log "
            "WHERE site_id = %s AND event_date BETWEEN %s AND %s",
            (site, start, end),
        )
        cur.fetchone()


def tidb_write_op(conn, args):
    with conn.cursor() as cur:
        cur.execute(
            "INSERT INTO `%s` (code_module, code_presentation, student_id, site_id, event_date, sum_click) "
            "VALUES ('BMK', '2026J', %%s, %%s, %%s, 1)" % args.table,
            (random.randint(100000, 999999), random.randint(100000, 999999), random.randint(0, 268)),
        )


def mongo_read_op(col, args, user_ids, hot_users, warm_users):
    r = random.random()
    if args.dist == "hot":
        if r < 0.70:
            uid = random.choice(hot_users)
        elif r < 0.90:
            uid = random.choice(warm_users)
        else:
            uid = random.choice(user_ids)
    else:
        uid = random.choice(user_ids)
    ct = random.choice(["GENERAL", "PLAN", "COMPETITION", "COURSE"])
    list(col.find({"userId": int(uid), "chatType": ct}).sort("createdAt", -1).limit(20))


# ------------------------- 压测主循环 -------------------------

def worker_tidb(idx, args, stop_event, q, measure_start, hot_sites, sites, stats):
    conn = None
    try:
        conn = mysql_connect(args)
    except Exception as e:
        log("线程 %d 连接失败：%s" % (idx, e))
        stats["conn_fail"] += 1
        return
    try:
        while not stop_event.is_set():
            t0 = time.perf_counter()
            ok = True
            try:
                if args.workload == "tidb_read":
                    tidb_read_op(conn, args, sites, hot_sites)
                else:
                    tidb_write_op(conn, args)
            except Exception:
                ok = False
                try:
                    conn.ping(reconnect=True)
                except Exception:
                    pass
            dt = (time.perf_counter() - t0) * 1000.0
            if time.perf_counter() >= measure_start:
                q.put((time.time(), idx, round(dt, 3), 1 if ok else 0))
    finally:
        try:
            conn.close()
        except Exception:
            pass


def worker_mongo(idx, args, stop_event, q, measure_start, col, user_ids, hot_users, warm_users, stats):
    from pymongo import MongoClient
    try:
        client = MongoClient(args.mongo_uri, serverSelectionTimeoutMS=8000)
        c = client.get_database(args.database)["chat_message"]
    except Exception as e:
        log("线程 %d 连接 Mongo 失败：%s" % (idx, e))
        stats["conn_fail"] += 1
        return
    try:
        while not stop_event.is_set():
            t0 = time.perf_counter()
            ok = True
            try:
                mongo_read_op(c, args, user_ids, hot_users, warm_users)
            except Exception:
                ok = False
            dt = (time.perf_counter() - t0) * 1000.0
            if time.perf_counter() >= measure_start:
                q.put((time.time(), idx, round(dt, 3), 1 if ok else 0))
    finally:
        try:
            client.close()
        except Exception:
            pass


def percentile(sorted_vals, p):
    if not sorted_vals:
        return 0.0
    k = max(1, int(math.ceil(p / 100.0 * len(sorted_vals))))
    return sorted_vals[min(k - 1, len(sorted_vals) - 1)]


def main():
    args = parse_args()
    random.seed(args.seed)
    hot_sites = get_hot_sites(args)
    args.hot_keys = hot_sites

    # 输出目录
    sub = args.dist if args.workload != "tidb_write" else args.table
    tag = ("-" + args.tag) if args.tag else ""
    run_name = "%s-%s-%s%s" % (args.workload, sub, datetime.now().strftime("%Y%m%d-%H%M%S"), tag)
    out_dir = os.path.join(args.out_root, run_name)
    os.makedirs(out_dir, exist_ok=True)
    csv_path = os.path.join(out_dir, "latencies.csv")
    json_path = os.path.join(out_dir, "summary.json")

    # 负载样本准备
    sites, hot_users, warm_users, user_ids = [], [], [], []
    if args.workload == "tidb_read":
        conn = mysql_connect(args)
        try:
            with conn.cursor() as cur:
                cur.execute("SELECT COUNT(*) FROM learning_behavior_log")
                log("learning_behavior_log 行数：%s" % cur.fetchone()[0])
            sites = sample_site_ids(args, conn)
        finally:
            conn.close()
        log("读负载：dist=%s，热点站点=%s，均匀候选=%d" % (args.dist, hot_sites, len(sites)))
    elif args.workload == "tidb_write":
        conn = mysql_connect(args)
        try:
            with conn.cursor() as cur:
                cur.execute("SELECT COUNT(*) FROM `%s`" % args.table)
                log("写入目标 %s 当前行数：%s" % (args.table, cur.fetchone()[0]))
        finally:
            conn.close()
        log("写负载：table=%s，concurrency=%d，duration=%ds" % (args.table, args.concurrency, args.duration))
    elif args.workload == "mongo_read":
        from pymongo import MongoClient
        user_ids = load_synthetic_user_ids(args)
        if not user_ids:
            log("未找到合成用户（137 开头），请先运行 scripts/gen-bigdata.py")
            return 2
        hot_users = user_ids[:5]
        warm_users = user_ids[5:505] or user_ids[:1]
        client = MongoClient(args.mongo_uri, serverSelectionTimeoutMS=8000)
        col = client.get_database(args.database)["chat_message"]
        col.create_index([("userId", 1), ("chatType", 1), ("createdAt", -1)],
                         name="chat_user_type_created")
        log("chat_message 文档数：%d，合成用户 %d 个，热点用户 %s" % (col.count_documents({}), len(user_ids), hot_users))
        client.close()
        log("Mongo 读负载：dist=%s，concurrency=%d，duration=%ds" % (args.dist, args.concurrency, args.duration))

    # 启动写 CSV 线程
    q = queue.Queue(maxsize=200000)
    writer_done = threading.Event()
    written = {"rows": 0}

    def csv_writer():
        with open(csv_path, "w", encoding="utf-8", newline="") as fh:
            w = csv.writer(fh)
            w.writerow(["ts_ms", "thread", "latency_ms", "ok"])
            while True:
                item = q.get()
                if item is None:
                    break
                w.writerow([int(item[0] * 1000), item[1], item[2], item[3]])
                written["rows"] += 1
        writer_done.set()

    wt = threading.Thread(target=csv_writer, daemon=True)
    wt.start()

    stop_event = threading.Event()
    stats = {"conn_fail": 0}
    time.sleep(0.5)  # 让 writer 就绪
    measure_start = None
    threads = []

    if args.workload in ("tidb_read", "tidb_write"):
        t0 = time.perf_counter()
        measure_start = t0 + args.warmup
        for i in range(args.concurrency):
            th = threading.Thread(target=worker_tidb, daemon=True,
                                  args=(i, args, stop_event, q, measure_start, hot_sites, sites, stats))
            th.start()
            threads.append(th)
    else:
        from pymongo import MongoClient
        client = MongoClient(args.mongo_uri, serverSelectionTimeoutMS=8000)
        col = client.get_database(args.database)["chat_message"]
        t0 = time.perf_counter()
        measure_start = t0 + args.warmup
        for i in range(args.concurrency):
            th = threading.Thread(target=worker_mongo, daemon=True,
                                  args=(i, args, stop_event, q, measure_start, col, user_ids, hot_users, warm_users, stats))
            th.start()
            threads.append(th)

    log("预热 %ds，压测 %ds ..." % (args.warmup, args.duration))
    time.sleep(args.warmup + args.duration)
    stop_event.set()
    for th in threads:
        th.join(timeout=10)
    q.put(None)
    writer_done.wait(timeout=60)

    # 统计
    lats, total, fails = [], 0, 0
    with open(csv_path, "r", encoding="utf-8") as fh:
        r = csv.DictReader(fh)
        for row in r:
            total += 1
            if row["ok"] == "1":
                lats.append(float(row["latency_ms"]))
            else:
                fails += 1
    lats.sort()
    elapsed = args.duration
    summary = {
        "workload": args.workload,
        "dist": args.dist if args.workload != "tidb_write" else None,
        "table": args.table if args.workload == "tidb_write" else None,
        "concurrency": args.concurrency,
        "duration_s": elapsed,
        "total_ops": total,
        "ok_ops": len(lats),
        "fail_ops": fails,
        "conn_fail": stats["conn_fail"],
        "qps": round(len(lats) / elapsed, 1) if elapsed else 0,
        "p50_ms": round(percentile(lats, 50), 3),
        "p90_ms": round(percentile(lats, 90), 3),
        "p95_ms": round(percentile(lats, 95), 3),
        "p99_ms": round(percentile(lats, 99), 3),
        "p999_ms": round(percentile(lats, 99.9), 3),
        "max_ms": round(lats[-1], 3) if lats else 0.0,
        "min_ms": round(lats[0], 3) if lats else 0.0,
        "started_at": datetime.now().isoformat(timespec="seconds"),
        "csv": csv_path,
    }
    with open(json_path, "w", encoding="utf-8") as fh:
        json.dump(summary, fh, ensure_ascii=False, indent=2)

    # tidb_write 清理压测行
    if args.workload == "tidb_write" and not args.keep_bench_rows:
        try:
            conn = mysql_connect(args)
            with conn.cursor() as cur:
                cur.execute("DELETE FROM `%s` WHERE code_module = 'BMK'" % args.table)
                log("已清理压测行 code_module='BMK'")
            conn.close()
        except Exception as e:
            log("清理压测行失败（可手动执行 DELETE FROM %s WHERE code_module='BMK'）：%s" % (args.table, e))

    print()
    print("========== 压测结果 ==========")
    print("workload=%s  %s  concurrency=%d  duration=%ds" % (
        args.workload, ("table=" + args.table) if args.workload == "tidb_write" else ("dist=" + args.dist),
        args.concurrency, args.duration))
    print("ops=%d  ok=%d  fail=%d  qps=%.1f" % (total, len(lats), fails, summary["qps"]))
    print("P50=%.2fms  P90=%.2fms  P95=%.2fms  P99=%.2fms  P99.9=%.2fms  max=%.2fms" % (
        summary["p50_ms"], summary["p90_ms"], summary["p95_ms"], summary["p99_ms"],
        summary["p999_ms"], summary["max_ms"]))
    print("原始日志：%s" % csv_path)
    print("汇总 JSON：%s" % json_path)
    return 0 if len(lats) > 0 else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        log("已中断")
        sys.exit(130)
