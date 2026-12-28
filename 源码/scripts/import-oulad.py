#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
将 OULAD 公开数据集 studentVle.csv 导入 TiDB（课设专用）

用法（在能连到 TiDB 的机器上执行）：
    pip install -r scripts/requirements.txt
    python scripts/import-oulad.py --host 192.168.184.101 --port 4000

常用参数：
    --table learning_behavior_log       目标表（默认主表，AUTO_INCREMENT）
    --table learning_behavior_log_opt   导入对照表（TiDB AUTO_RANDOM，用于写热点对比）
    --limit 100000                      只导入前 10 万行（冒烟测试）
    --fresh                             先 TRUNCATE 目标表再导入
    --batch 2000                        每批行数
    --csv <路径>                        默认自动定位 data-sources/oulad/extracted/studentVle.csv

断点续传：
    脚本默认以目标表当前行数作为已导入行数，跳过对应 CSV 行继续导入；
    中断后重新执行同一条命令即可续传（每批一个事务，不会出现半批数据）。
"""
import argparse
import csv
import os
import sys
import time

import pymysql

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))  # 源码/
DEFAULT_CSV = os.path.normpath(os.path.join(
    BASE_DIR, "..", "data-sources", "oulad", "extracted", "studentVle.csv"
))

COLUMNS = ["code_module", "code_presentation", "student_id", "site_id", "event_date", "sum_click"]
INSERT_PREFIX = "INSERT INTO {table} ({cols}) VALUES ".format(
    table="{table}", cols=",".join(COLUMNS)
)


def log(msg):
    print(time.strftime("[%H:%M:%S] ") + msg, flush=True)


def build_args():
    p = argparse.ArgumentParser(description="导入 OULAD studentVle.csv 到 TiDB")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=4000)
    p.add_argument("--user", default="root")
    p.add_argument("--password", default="")
    p.add_argument("--database", default="zhitu_ai")
    p.add_argument("--csv", default=DEFAULT_CSV, help="studentVle.csv 路径")
    p.add_argument("--table", default="learning_behavior_log",
                   choices=["learning_behavior_log", "learning_behavior_log_opt"])
    p.add_argument("--batch", type=int, default=2000)
    p.add_argument("--limit", type=int, default=0, help="只导入前 N 行，0 表示全量")
    p.add_argument("--fresh", action="store_true", help="先 TRUNCATE 目标表")
    return p.parse_args()


def main():
    args = build_args()
    csv_path = os.path.abspath(args.csv)
    if not os.path.isfile(csv_path):
        log("找不到 CSV：" + csv_path)
        log("请从 data-sources/oulad/ 解压后重试，或用 --csv 指定路径")
        return 2

    log("连接 TiDB %s:%d/%s ..." % (args.host, args.port, args.database))
    conn = pymysql.connect(
        host=args.host, port=args.port, user=args.user, password=args.password,
        database=args.database, charset="utf8mb4", autocommit=False,
        connect_timeout=15, read_timeout=120, write_timeout=120,
    )

    table = args.table
    try:
        with conn.cursor() as cur:
            if args.fresh:
                log("清空目标表 %s ..." % table)
                cur.execute("TRUNCATE TABLE `%s`" % table)
                conn.commit()
            cur.execute("SELECT COUNT(*) FROM `%s`" % table)
            existing = int(cur.fetchone()[0])

        if args.limit > 0 and existing >= args.limit:
            log("目标表已有 %d 行，已达到 --limit %d，无需继续导入" % (existing, args.limit))
            return 0
        if existing > 0:
            log("检测到目标表已有 %d 行，将从第 %d 行续传" % (existing, existing + 1))
        else:
            log("目标表为空，从头导入")

        target = args.limit if args.limit > 0 else None
        rows_total = existing
        started = time.time()
        done_this_run = 0
        batch = []
        batch_no = 0
        last_report = started

        csv.field_size_limit(10 * 1024 * 1024)
        log("开始读取 %s" % csv_path)
        with open(csv_path, "r", encoding="utf-8", errors="replace", newline="") as fh:
            reader = csv.reader(fh)
            header = next(reader, None)
            if not header:
                log("CSV 为空")
                return 1
            # 跳过已导入的行
            for _ in range(existing):
                try:
                    next(reader)
                except StopIteration:
                    break

            with conn.cursor() as cur:
                for line in reader:
                    if target is not None and rows_total >= target:
                        break
                    if len(line) < 6:
                        continue
                    try:
                        row = (
                            line[0].strip(),
                            line[1].strip(),
                            int(line[2]),
                            int(line[3]),
                            int(line[4]),
                            int(line[5]),
                        )
                    except ValueError:
                        continue
                    batch.append(row)
                    rows_total += 1
                    if len(batch) >= args.batch:
                        exec_batch(conn, cur, table, batch)
                        done_this_run += len(batch)
                        batch = []
                        batch_no += 1
                        now = time.time()
                        if now - last_report >= 2 or batch_no % 50 == 0:
                            rate = done_this_run / max(now - started, 0.001)
                            remain = (target - rows_total) if target else None
                            eta = (" ETA %.0fs" % (remain / rate)) if (remain and rate > 0) else ""
                            log("已导入 %d 行  (%.0f 行/秒)%s" % (rows_total, rate, eta))
                            last_report = now
                if batch:
                    exec_batch(conn, cur, table, batch)
                    done_this_run += len(batch)

        elapsed = time.time() - started
        log("完成：本次导入 %d 行，表内共 %d 行，耗时 %.1fs（%.0f 行/秒）" % (
            done_this_run, rows_total, elapsed, done_this_run / max(elapsed, 0.001)))
        return 0
    finally:
        conn.close()


def exec_batch(conn, cur, table, batch):
    placeholders = ",".join(["(%s,%s,%s,%s,%s,%s)"] * len(batch))
    sql = "INSERT INTO `%s` (%s) VALUES %s" % (table, ",".join(COLUMNS), placeholders)
    flat = [v for row in batch for v in row]
    cur.execute(sql, flat)
    conn.commit()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        log("已中断（本批未提交，重新执行同一命令可续传）")
        sys.exit(130)
    except pymysql.err.OperationalError as e:
        log("数据库连接/执行失败：%s" % (e,))
        log("请检查 TiDB 是否已启动、账号密码与端口（默认 4000）是否正确")
        sys.exit(3)
