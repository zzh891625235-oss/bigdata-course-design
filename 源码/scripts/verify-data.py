#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
智途AI · 大数据存储课程设计 —— 数据量与倾斜分布验证脚本

做四件事（全部只读，不改数据）：
  1. TiDB 各表行数 + 数据/索引占用（exact COUNT(*) + information_schema）；
  2. MongoDB 各集合文档数 + 存储占用（collStats）+ 文档大小分布（$bsonSize）；
  3. 倾斜分布验证：
       * 热点 Key：learning_behavior_event 的 Top5 用户 / Top5 课程占比，
                   OULAD learning_behavior_log 的 Top10 资源占比；
       * 单调键  ：event_id 与 event_time 的最小/最大值、是否单调连续；
       * 大 Value：growth_record 大文本条数、MongoDB 大文档条数（> 50KB）；
  4. 按「100 万–1000 万条业务数据」要求做达标判定，输出 JSON + Markdown 报告
     （默认写到 课程设计目录/experiments/verify/）。

用法：
    pip install -r scripts/requirements.txt
    python scripts/verify-data.py
    python scripts/verify-data.py --host 192.168.184.101 --mongo-uri mongodb://192.168.184.101:27017/zhitu_ai
    python scripts/verify-data.py --skip-mongo-size        # 跳过全表 $bsonSize 扫描（更快）
"""
import argparse
import json
import os
import sys
import time
from datetime import datetime

import pymysql

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))  # 源码/
DEFAULT_OUT_DIR = os.path.normpath(os.path.join(BASE_DIR, "..", "experiments", "verify"))

# 业务表（参与「业务数据量」统计，不含 major/course/competition/bilibili 等字典表）
BUSINESS_TABLES = ["user", "student_profile", "study_plan", "notification", "growth_record",
                   "learning_behavior_event", "learning_behavior_log", "learning_behavior_log_opt"]
DICT_TABLES = ["major", "course", "knowledge_point", "competition", "bilibili_resource"]
BUSINESS_MONGO = ["chat_message", "learning_event_context"]
DICT_MONGO = ["ai_plan", "resume"]


def log(msg):
    print(time.strftime("[%H:%M:%S] ") + msg, flush=True)


def parse_args():
    p = argparse.ArgumentParser(description="验证课设数据量、倾斜分布与存储空间")
    p.add_argument("--host", default=os.environ.get("DB_HOST", "127.0.0.1"))
    p.add_argument("--port", type=int, default=int(os.environ.get("DB_PORT", "4000")))
    p.add_argument("--user", default=os.environ.get("DB_USERNAME", "root"))
    p.add_argument("--password", default=os.environ.get("DB_PASSWORD", ""))
    p.add_argument("--database", default=os.environ.get("DB_NAME", "zhitu_ai"))
    p.add_argument("--mongo-uri", default=os.environ.get("MONGO_URI", "mongodb://127.0.0.1:27017/zhitu_ai"))
    p.add_argument("--mongo-db", default=os.environ.get("DB_NAME", "zhitu_ai"))
    p.add_argument("--min-business-rows", type=int, default=1000000,
                   help="业务数据量下限判定阈值（默认 100 万）")
    p.add_argument("--out-dir", default=DEFAULT_OUT_DIR)
    p.add_argument("--skip-mongo-size", action="store_true", help="跳过 MongoDB 全表 $bsonSize 扫描")
    p.add_argument("--skip-oulad-skew", action="store_true",
                   help="跳过 1065 万行 OULAD 表的 GROUP BY 倾斜统计（较慢）")
    return p.parse_args()


def human_bytes(n):
    if n is None:
        return "-"
    n = float(n)
    for unit in ["B", "KB", "MB", "GB", "TB"]:
        if abs(n) < 1024.0:
            return "%.1f %s" % (n, unit)
        n /= 1024.0
    return "%.1f PB" % n


def pct(part, total):
    return round(float(part or 0) * 100.0 / float(total), 2) if total else 0.0


def md_table(headers, rows):
    out = ["| " + " | ".join(headers) + " |",
           "| " + " | ".join(["---"] * len(headers)) + " |"]
    for r in rows:
        out.append("| " + " | ".join("" if v is None else str(v) for v in r) + " |")
    return "\n".join(out)


def main():
    args = parse_args()
    ts = datetime.now().strftime("%Y%m%d-%H%M%S")
    os.makedirs(args.out_dir, exist_ok=True)
    report = {"generatedAt": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
              "tidb": {}, "mongo": {}, "skew": {}, "verdict": {}}
    md = []
    md.append("# 数据量与倾斜分布验证报告（%s）" % report["generatedAt"])
    md.append("")
    md.append("数据库：TiDB `%s@%s:%s`，MongoDB `%s`" % (args.database, args.host, args.port, args.mongo_uri))
    md.append("")

    # ---------------- TiDB ----------------
    conn = pymysql.connect(host=args.host, port=args.port, user=args.user, password=args.password,
                           database=args.database, charset="utf8mb4", autocommit=True,
                           connect_timeout=15, read_timeout=600)
    try:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT table_name, table_rows, data_length, index_length "
                "FROM information_schema.tables WHERE table_schema=%s ORDER BY table_name",
                (args.database,))
            meta = {r[0]: {"approx_rows": int(r[1] or 0), "data_bytes": int(r[2] or 0),
                           "index_bytes": int(r[3] or 0)} for r in cur.fetchall()}

            total_data = total_index = 0
            tidb_rows = []
            exact_counts = {}
            for t in sorted(meta.keys()):
                data_b = meta[t]["data_bytes"]
                index_b = meta[t]["index_bytes"]
                total_data += data_b
                total_index += index_b
                if t in BUSINESS_TABLES or t in DICT_TABLES or t in ("ai_plan", "ai_chat", "resume"):
                    try:
                        cur.execute("SELECT COUNT(*) FROM `%s`" % t)
                        cnt = int(cur.fetchone()[0])
                        exact_counts[t] = cnt
                    except Exception as e:  # noqa
                        cnt = None
                        log("COUNT(%s) 失败：%s" % (t, e))
                else:
                    cnt = meta[t]["approx_rows"]
                tidb_rows.append([t, cnt, human_bytes(data_b), human_bytes(index_b),
                                  "是" if t in BUSINESS_TABLES else ("字典" if t in DICT_TABLES else "")])

            report["tidb"] = {
                "tables": {t: {"rows": exact_counts.get(t, meta[t]["approx_rows"]),
                               "data_bytes": meta[t]["data_bytes"],
                               "index_bytes": meta[t]["index_bytes"]} for t in meta},
                "exact_counts": exact_counts,
                "total_data_bytes": total_data,
                "total_index_bytes": total_index,
                "is_tidb": None,
            }
            try:
                cur.execute("SELECT VERSION()")
                report["tidb"]["version"] = cur.fetchone()[0]
            except Exception:  # noqa
                report["tidb"]["version"] = "unknown"

            md.append("## 1. TiDB 表行数与存储占用")
            md.append("")
            md.append(md_table(["表", "行数", "数据大小", "索引大小", "类型"], tidb_rows))
            md.append("")
            md.append("TiDB 数据合计 **%s**，索引合计 **%s**；版本 `%s`。"
                      % (human_bytes(total_data), human_bytes(total_index), report["tidb"]["version"]))
            md.append("")

            # ---- 倾斜：学习行为事件 ----
            skew = {}
            md.append("## 2. 倾斜分布验证（热点 Key / 单调键 / 大 Value）")
            md.append("")
            ev = exact_counts.get("learning_behavior_event", 0)
            if ev:
                cur.execute("SELECT user_id, COUNT(*) c FROM learning_behavior_event "
                            "GROUP BY user_id ORDER BY c DESC LIMIT 10")
                top_u = cur.fetchall()
                top5_u = sum(int(r[1]) for r in top_u[:5])
                cur.execute("SELECT course_id, COUNT(*) c FROM learning_behavior_event "
                            "WHERE course_id IS NOT NULL GROUP BY course_id ORDER BY c DESC LIMIT 10")
                top_c = cur.fetchall()
                top5_c = sum(int(r[1]) for r in top_c[:5])
                cur.execute("SELECT event_type, COUNT(*) c FROM learning_behavior_event "
                            "GROUP BY event_type ORDER BY c DESC")
                types = [(r[0], int(r[1])) for r in cur.fetchall()]
                cur.execute("SELECT MIN(event_time), MAX(event_time), MIN(event_id), MAX(event_id) "
                            "FROM learning_behavior_event")
                t_range = cur.fetchone()
                cur.execute("SELECT COUNT(DISTINCT user_id), COUNT(DISTINCT course_id) "
                            "FROM learning_behavior_event")
                n_users, n_courses = cur.fetchone()
                skew["event"] = {
                    "rows": ev,
                    "distinct_users": int(n_users or 0),
                    "distinct_courses": int(n_courses or 0),
                    "top5_user_rows": top5_u,
                    "top5_user_share": pct(top5_u, ev),
                    "top_users": [[int(r[0]), int(r[1])] for r in top_u],
                    "top5_course_rows": top5_c,
                    "top5_course_share": pct(top5_c, ev),
                    "top_courses": [[int(r[0]), int(r[1])] for r in top_c],
                    "event_types": [{"type": t, "rows": c, "share": pct(c, ev)} for t, c in types],
                    "event_time_min": str(t_range[0]),
                    "event_time_max": str(t_range[1]),
                    "event_id_min": int(t_range[2] or 0),
                    "event_id_max": int(t_range[3] or 0),
                    "event_id_monotonic": bool(t_range[2] is not None and
                                               (int(t_range[3]) - int(t_range[2]) + 1) == ev),
                }
                md.append("### 2.1 learning_behavior_event（%d 行）" % ev)
                md.append("")
                md.append("- **热点 Key（用户）**：Top5 用户（共 %d 个用户）贡献 **%.2f%%** 事件"
                          % (n_users or 0, skew["event"]["top5_user_share"]))
                md.append("  Top5：%s" % "、".join("user %s → %d 条" % (u, c) for u, c in top_u[:5]))
                md.append("- **热点 Key（课程）**：Top5 课程（共 %d 门课程）贡献 **%.2f%%** 事件"
                          % (n_courses or 0, skew["event"]["top5_course_share"]))
                md.append("  Top5：%s" % "、".join("course %s → %d 条" % (u, c) for u, c in top_c[:5]))
                md.append("- **单调键**：event_id %s~%s（连续=%s）；event_time %s ~ %s"
                          % (t_range[2], t_range[3], "是" if skew["event"]["event_id_monotonic"] else "否",
                             t_range[0], t_range[1]))
                md.append("- **event_type 分布**：")
                md.append("")
                md.append(md_table(["event_type", "行数", "占比"],
                                   [[t, c, "%.2f%%" % pct(c, ev)] for t, c in types]))
                md.append("")

            # ---- 倾斜：OULAD ----
            ou = exact_counts.get("learning_behavior_log", 0)
            if ou and not args.skip_oulad_skew:
                log("统计 OULAD 1065 万行的资源倾斜（GROUP BY site_id，可能耗时 10~60 秒）...")
                cur.execute("SELECT site_id, COUNT(*) c FROM learning_behavior_log "
                            "GROUP BY site_id ORDER BY c DESC LIMIT 100")
                top_sites = cur.fetchall()
                top10 = sum(int(r[1]) for r in top_sites[:10])
                cur.execute("SELECT SUM(sum_click), MAX(sum_click) FROM learning_behavior_log")
                clicks, max_click = cur.fetchone()
                cur.execute("SELECT COUNT(DISTINCT site_id), COUNT(DISTINCT student_id) "
                            "FROM learning_behavior_log")
                n_sites, n_students = cur.fetchone()
                skew["oulad"] = {
                    "rows": ou,
                    "distinct_sites": int(n_sites or 0),
                    "distinct_students": int(n_students or 0),
                    "top10_site_rows": int(top10),
                    "top10_site_share": pct(top10, ou),
                    "top_sites": [[int(r[0]), int(r[1])] for r in top_sites[:10]],
                    "total_clicks": int(clicks or 0),
                    "max_click": int(max_click or 0),
                }
                md.append("### 2.2 learning_behavior_log（OULAD 真实数据，%d 行）" % ou)
                md.append("")
                md.append("- **热点 Key（学习资源）**：Top10 资源（共 %d 个）贡献 **%.2f%%** 记录"
                          % (n_sites or 0, skew["oulad"]["top10_site_share"]))
                md.append("- **长尾 / 大 Value**：总点击 %s，单条记录最大点击 **%s**"
                          % (format(skew["oulad"]["total_clicks"], ","), format(skew["oulad"]["max_click"], ",")))
                md.append("- 覆盖 %s 名学生、%s 个学习资源" % (n_students, n_sites))
                md.append("")

            # ---- 大 Value：growth_record ----
            g = exact_counts.get("growth_record", 0)
            if g:
                cur.execute("SELECT COUNT(*), SUM(CHAR_LENGTH(description) > 5000), "
                            "MAX(CHAR_LENGTH(description)), AVG(CHAR_LENGTH(description)) "
                            "FROM growth_record")
                big_cnt, big_rows, max_len, avg_len = cur.fetchone()
                skew["growth_big_value"] = {
                    "rows": g, "big_rows": int(big_rows or 0),
                    "big_share": pct(big_rows or 0, g),
                    "max_chars": int(max_len or 0), "avg_chars": round(float(avg_len or 0), 1),
                }
                md.append("### 2.3 growth_record 大 Value（TiDB 文本）")
                md.append("")
                md.append("- 超过 5000 字符的大文本记录 **%d 条（%.2f%%）**，最大 **%d 字符**，平均 %.1f 字符"
                          % (skew["growth_big_value"]["big_rows"], skew["growth_big_value"]["big_share"],
                             skew["growth_big_value"]["max_chars"], skew["growth_big_value"]["avg_chars"]))
                md.append("")
            report["skew"] = skew

            business_tidb = sum(exact_counts.get(t, 0) for t in BUSINESS_TABLES)
    finally:
        conn.close()

    # ---------------- MongoDB ----------------
    mongo_info = {}
    try:
        from pymongo import MongoClient
        client = MongoClient(args.mongo_uri, serverSelectionTimeoutMS=8000)
        db = client.get_database(args.mongo_db)
        names = sorted(db.list_collection_names())
        md.append("## 3. MongoDB 集合与存储占用")
        md.append("")
        m_rows = []
        mongo_business = 0
        for name in names:
            st = db.command("collStats", name)
            cnt = int(st.get("count", 0))
            info = {"count": cnt, "size_bytes": int(st.get("size", 0)),
                    "storage_bytes": int(st.get("storageSize", 0)),
                    "index_bytes": int(st.get("totalIndexSize", 0)),
                    "avg_obj_bytes": round(float(st.get("avgObjSize", 0) or 0), 1),
                    "indexes": int(st.get("nindexes", 0))}
            if name in BUSINESS_MONGO:
                mongo_business += cnt
            # 文档大小分布（$bsonSize）
            if not args.skip_mongo_size and cnt > 0:
                try:
                    col = db[name]
                    agg = list(col.aggregate([
                        {"$group": {"_id": None, "n": {"$sum": 1},
                                    "avg": {"$avg": {"$bsonSize": "$$ROOT"}},
                                    "max": {"$max": {"$bsonSize": "$$ROOT"}}}}]))
                    if agg:
                        info["avg_bson_bytes"] = round(float(agg[0]["avg"]), 1)
                        info["max_bson_bytes"] = int(agg[0]["max"])
                    big = list(col.aggregate([
                        {"$match": {"$expr": {"$gt": [{"$bsonSize": "$$ROOT"}, 50000]}}},
                        {"$count": "n"}]))
                    info["big_docs_gt_50k"] = int(big[0]["n"]) if big else 0
                except Exception as e:  # noqa
                    info["size_stats_error"] = str(e)
            mongo_info[name] = info
            m_rows.append([name, cnt, human_bytes(info["size_bytes"]),
                           human_bytes(info["storage_bytes"]), human_bytes(info["index_bytes"]),
                           info.get("big_docs_gt_50k", "-")])
        md.append(md_table(["集合", "文档数", "逻辑大小", "存储大小", "索引大小", ">50KB 大文档"], m_rows))
        md.append("")
        if mongo_info:
            total_docs = sum(v["count"] for v in mongo_info.values())
            total_storage = sum(v["storage_bytes"] for v in mongo_info.values())
            md.append("MongoDB 合计 **%d 文档**，存储占用 **%s**。"
                      % (total_docs, human_bytes(total_storage)))
            md.append("")
        report["mongo"] = mongo_info
        client.close()
    except Exception as e:  # noqa
        log("MongoDB 检查失败：%s" % e)
        report["mongo"] = {"error": str(e)}
        mongo_business = 0
        md.append("## 3. MongoDB 集合与存储占用")
        md.append("")
        md.append("> MongoDB 连接失败：%s" % e)
        md.append("")

    # ---------------- 达标判定 ----------------
    total_business = business_tidb + mongo_business
    ok = total_business >= args.min_business_rows
    report["verdict"] = {
        "business_rows_tidb": business_tidb,
        "business_docs_mongo": mongo_business,
        "business_total": total_business,
        "threshold": args.min_business_rows,
        "pass_1m": ok,
    }
    md.append("## 4. 达标判定")
    md.append("")
    md.append("| 项 | 值 |")
    md.append("| --- | --- |")
    md.append("| TiDB 业务表行数合计 | %s |" % format(business_tidb, ","))
    md.append("| MongoDB 业务集合文档数合计 | %s |" % format(mongo_business, ","))
    md.append("| **业务数据总量** | **%s** |" % format(total_business, ","))
    md.append("| 要求（≥ %s） | %s |" % (format(args.min_business_rows, ","), "✅ 达标" if ok else "❌ 未达标"))
    md.append("")
    md.append("> 说明：字典表（major / course / competition / bilibili_resource 等）不计入业务数据量。")

    json_path = os.path.join(args.out_dir, "verify-%s.json" % ts)
    md_path = os.path.join(args.out_dir, "verify-%s.md" % ts)
    with open(json_path, "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)
    with open(md_path, "w", encoding="utf-8") as f:
        f.write("\n".join(md) + "\n")

    print("\n".join(md))
    log("报告已写入：%s" % md_path)
    log("JSON 已写入：%s" % json_path)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
    except pymysql.err.OperationalError as e:
        log("TiDB 连接/查询失败：%s" % (e,))
        sys.exit(3)
    except Exception as e:  # noqa
        log("执行失败：%s: %s" % (type(e).__name__, e))
        sys.exit(4)
