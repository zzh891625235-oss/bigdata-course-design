#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
智途AI · 大数据存储课程设计 —— 合成业务数据（含倾斜分布）

生成内容（默认全量，合计约 520 万行 TiDB + 110 万 MongoDB 文档）：
    TiDB:
      1. user                  100,000 行（手机号 137 + 8 位，密码统一 123456 的 BCrypt）
      2. student_profile       100,000 行（与合成用户一一对应）
      3. study_plan            2,000,000 行（70% 热点用户 / 20% 次热用户 / 10% 均匀）
      4. notification          1,000,000 行（50% 热点用户 / 20% 次热 / 30% 均匀）
      5. growth_record         1,000,000 行（1% 大 value：description 约 9~21 KB 中文）
      6. learning_behavior_event 1,000,000 行（课设「学习行为数据模块」：
         30% 热点用户 / 40% 热门课程；event_id 与 event_time 单调递增；
         7 种 event_type：VIEW_COURSE / COURSE_STUDY / CHECK_IN / QUIZ_SUBMIT /
         FAVORITE / PLAN_COMPLETE / COMPETITION_VIEW）
    MongoDB:
      7. chat_message          1,000,000 文档（50% 热点用户；0.5% 大文档：轨迹/答案约 60~180 KB）
      8. learning_event_context  100,000 文档（学习事件原始上下文；0.5% 大文档：
         rawPayload 约 20~60k 汉字 = 60~180 KB，对应「大 Value」）

用法：
    pip install -r scripts/requirements.txt
    # 冒烟（几秒钟）
    python scripts/gen-bigdata.py --users 1000 --study-plans 10000 --notifications 5000 \
        --growth 10000 --chats 5000 --events 20000 --event-contexts 2000
    # 全量（默认参数，不加参数即可；主机/库名用环境变量或参数指定）
    python scripts/gen-bigdata.py --mysql-host 192.168.184.101 \
        --mongo-uri mongodb://192.168.184.101:27017/zhitu_ai
    # 只生成学习行为事件（第一阶段 100 万，后续可 --events 3000000 扩到 300 万）
    python scripts/gen-bigdata.py --users 0 --study-plans 0 --notifications 0 \
        --growth 0 --chats 0 --events 1000000

说明：
    * 合成数据依赖现有 zhitu_ai 库的 major / course 种子数据（先执行 database/ 下 SQL）。
    * 重复执行会追加 study_plan / notification / growth_record / chat_message /
      learning_behavior_event / learning_event_context；
      需要重来请加 --reset（TRUNCATE 三张业务表）、--reset-events（TRUNCATE 事件表）
      与 --reset-mongo（drop chat_message 与 learning_event_context）。
    * learning_behavior_event 显式写入 event_id（从 max(event_id)+1 往后递增），
      这样 MongoDB learning_event_context 的 eventId 与 TiDB 行一一对应。
    * --reset / --reset-events 会清空演示账号（13800000000）的 study_plan /
      growth_record / learning_behavior_event，脚本生成结束后会自动为演示账号补齐真实数据；
      只需修复演示账号时可执行 python scripts/gen-bigdata.py --demo-only。
"""
import argparse
import json
import os
import random
import re
import sys
import time
from datetime import date, datetime, timedelta

import pymysql

# 与 data.sql 中演示账号一致的 BCrypt 哈希（明文 123456）
BCRYPT_123456 = "$2a$10$Cdp6ZQ1X9bqElozp94P3j.iTnR6Wpp/fVEhfjtyjd/CeeiWnHGBGG"
PHONE_RE = re.compile(r"^137\d{8}$")
DEMO_PHONE = "13800000000"
DEMO_PLAN_TARGET = 30          # 演示账号学习计划目标条数
DEMO_EVENT_RECENT = 450        # 演示账号近 30 天学习行为事件目标条数
DEMO_EVENT_MONTH = 180         # 演示账号近 6 个自然月每月学习行为事件目标条数

GRADES = ["2022", "2023", "2024", "2025"]
SCHOOLS = ["智途大学", "黄河理工学院", "中原科技大学", "华中信息学院"]
GPA = ["3.2", "3.4", "3.5", "3.6", "3.7", "3.8", "3.9"]
CAREER_GOALS = ["后端开发", "算法工程师", "数据分析师", "前端开发", "产品经理", "测试开发", "考研", "出国"]
COURSE_NAMES = ["数据结构", "操作系统", "计算机网络", "数据库原理", "高等数学", "线性代数",
                "概率论与数理统计", "Java 程序设计", "Python 程序设计", "机器学习基础",
                "大学英语", "软件工程", "计算机组成原理", "算法设计与分析"]
PLAN_TEMPLATES = [
    "完成《{c}》第{n}章学习并整理笔记",
    "复盘《{c}》第{n}章错题 {m} 道",
    "完成《{c}》配套习题 {m} 道",
    "观看《{c}》第{n}章视频并画思维导图",
    "复习《{c}》第{n}章知识点并自测",
    "预习《{c}》第{n}章内容",
]
NOTIF_TITLES = [
    "「{c}」本周学习计划待打卡",
    "《{c}》第{n}章新章节已解锁",
    "竞赛报名提醒：蓝桥杯报名还剩 {m} 天",
    "学习周报：上周累计学习 {m} 分钟",
    "系统提醒：你有一条 AI 学习建议待查看",
]
NOTIF_CONTENT = [
    "请按计划完成《{c}》第{n}章的学习，并在打卡页记录本轮进度。",
    "你关注的《{c}》已更新，共 {m} 个知识点，建议本周内完成。",
    "该竞赛报名将于 {m} 天后截止，请尽快完善报名材料。",
    "坚持就是胜利，继续加油！",
]
GROWTH_TYPES = ["PROJECT", "COMPETITION", "CERTIFICATE", "INTERNSHIP", "HONOR"]
GROWTH_TITLES = [
    "课程设计：{c} 学生成绩管理系统",
    "{c} 课程实验报告",
    "校级编程竞赛",
    "蓝桥杯省赛",
    "项目实战：{c} 可视化平台",
    "志愿服务与社会实践",
    "英语四级证书",
]
BIG_PARAGRAPH = (
    "项目背景与复盘：本项目围绕课程核心知识点展开，完成了需求分析、数据建模、接口设计、"
    "存储方案对比与性能验证。过程中对关键查询建立了索引，对批量写入做了分批提交，"
    "并通过日志定位了慢查询与连接池瓶颈；最终结果证明方案可行，也暴露出对极端数据分布"
    "考虑不足的问题。后续计划补充压力测试、完善异常处理，并把复盘结论沉淀为团队文档。"
)
QUESTION_TEMPLATES = [
    "我是{major}专业{grade}级学生，想参加{cname}，应该怎么准备？",
    "帮我规划一下《{c}》这门课的学习路线",
    "我目前在学《{c}》，每天能投入 {m} 小时，怎么安排比较合理？",
    "{cname}报名截止时间是什么时候？需要准备哪些材料？",
    "我最近学习状态不太好，有什么调整建议？",
    "帮我看看我和{cname}的匹配度怎么样",
]
MAJORS_FALLBACK = ["计算机科学与技术", "软件工程", "数据科学与大数据技术", "人工智能", "网络工程"]
TOOL_NAMES = ["query_competition", "query_courses", "query_profile", "query_growth", "rag_search", "plan_generate"]
DATA_DOMAINS = ["public:competition", "public:course", "private:profile", "private:growth", "rag:corpus", "private:study_plan"]
CHAT_TYPES = ["GENERAL", "PLAN", "COMPETITION", "COURSE"]
# 学习行为事件类型及总体占比（合计 1.00）
EVENT_TYPES = [
    ("COURSE_STUDY", 0.32),      # 课程学习
    ("VIEW_COURSE", 0.24),       # 观看课程
    ("CHECK_IN", 0.12),          # 学习打卡
    ("QUIZ_SUBMIT", 0.10),       # 测验提交
    ("FAVORITE", 0.06),          # 收藏课程
    ("PLAN_COMPLETE", 0.09),     # 学习计划完成
    ("COMPETITION_VIEW", 0.07),  # 竞赛浏览
]
EVENT_TYPE_WEIGHTS = [w for _, w in EVENT_TYPES]
EVENT_TYPE_NAMES = [n for n, _ in EVENT_TYPES]
DEVICE_TYPES = ["PC", "ANDROID", "IOS", "TABLET"]
DEVICE_WEIGHTS = [0.50, 0.25, 0.18, 0.07]
EVENT_SPAN_DAYS = 650
EVENT_START_TIME = datetime.now().replace(microsecond=0) - timedelta(days=EVENT_SPAN_DAYS)
ANSWER_TEMPLATES = [
    "结合你的档案与学习记录，建议先补齐《{c}》基础，再参加{cname}，按每周 {m} 小时的节奏推进。",
    "「{cname}」的报名窗口较短，建议本周内完成报名，并列一份 4 周备赛计划。",
    "从你目前的进度看，《{c}》是薄弱环节，建议先复习第 {n} 章并完成配套练习。",
    "已为你生成阶段计划：第 1-2 周打基础，第 3-4 周做真题，第 5 周复盘总结。",
]


def log(msg):
    print(time.strftime("[%H:%M:%S] ") + msg, flush=True)


def parse_args():
    p = argparse.ArgumentParser(description="生成课设合成数据（TiDB + MongoDB，含倾斜）")
    p.add_argument("--mysql-host", default=os.environ.get("DB_HOST", "127.0.0.1"))
    p.add_argument("--mysql-port", type=int, default=int(os.environ.get("DB_PORT", "4000")))
    p.add_argument("--mysql-user", default=os.environ.get("DB_USERNAME", "root"))
    p.add_argument("--mysql-password", default=os.environ.get("DB_PASSWORD", ""))
    p.add_argument("--mysql-db", default=os.environ.get("DB_NAME", "zhitu_ai"))
    p.add_argument("--mongo-uri", default=os.environ.get("MONGO_URI", "mongodb://127.0.0.1:27017/zhitu_ai"))
    p.add_argument("--users", type=int, default=100000, help="合成用户数（默认 100000）")
    p.add_argument("--study-plans", type=int, default=2000000, help="study_plan 行数（默认 200 万）")
    p.add_argument("--notifications", type=int, default=1000000, help="notification 行数（默认 100 万）")
    p.add_argument("--growth", type=int, default=1000000, help="growth_record 行数（默认 100 万）")
    p.add_argument("--chats", type=int, default=1000000, help="MongoDB chat_message 文档数（默认 100 万）")
    p.add_argument("--events", type=int, default=1000000,
                   help="TiDB learning_behavior_event 行数（默认 100 万；可设 3000000 扩到 300 万）")
    p.add_argument("--event-contexts", type=int, default=100000,
                   help="MongoDB learning_event_context 文档数（默认 10 万，上限为 events）")
    p.add_argument("--big-ratio", type=float, default=0.01, help="growth_record 大 value 比例（默认 1%%）")
    p.add_argument("--big-doc-ratio", type=float, default=0.005, help="chat_message 大文档比例（默认 0.5%%）")
    p.add_argument("--event-big-ratio", type=float, default=0.005,
                   help="learning_event_context 大文档比例（默认 0.5%%）")
    p.add_argument("--batch", type=int, default=2000, help="SQL 每批行数（默认 2000）")
    p.add_argument("--mongo-batch", type=int, default=1000, help="Mongo 每批文档数（默认 1000）")
    p.add_argument("--seed", type=int, default=42)
    p.add_argument("--reset", action="store_true", help="先 TRUNCATE study_plan / notification / growth_record")
    p.add_argument("--reset-events", action="store_true",
                   help="先 TRUNCATE learning_behavior_event（会清空已导入的学习行为事件）")
    p.add_argument("--reset-mongo", action="store_true",
                   help="先 drop chat_message 与 learning_event_context 集合（危险）")
    p.add_argument("--skip-chats", action="store_true", help="跳过 MongoDB chat_message 部分")
    p.add_argument("--skip-event-contexts", action="store_true",
                   help="跳过 MongoDB learning_event_context 部分")
    p.add_argument("--demo-only", action="store_true",
                   help="仅补齐演示账号（手机号 13800000000）的 study_plan / growth_record / 近30天行为事件")
    return p.parse_args()


def make_big_texts(rng, count=16):
    texts = []
    base_len = len(BIG_PARAGRAPH)
    for i in range(count):
        target_chars = rng.randint(3000, 6800)
        body = (("【第 %d 份复盘】" % (i + 1)) + BIG_PARAGRAPH) * (target_chars // (base_len + 12) + 1)
        texts.append(body[:target_chars])
    return texts


def build_big_doc_preview(rng, chars=20000):
    """构造约 2 万汉字（约 60 KB）的长轨迹摘要"""
    base = "工具返回结果摘要：该学习资源与目标竞赛相关，近 7 天共有 1832 名学生学习，平均完成率 62.4%。"
    return (base * (chars // len(base) + 1))[:chars]


# ---------------------------- TiDB 合成 ----------------------------

def sql_flush(conn, cur, head, ncols, batch, tail=""):
    ph = ",".join(["(" + ",".join(["%s"] * ncols) + ")"] * len(batch))
    cur.execute(head + ph + tail, [v for row in batch for v in row])
    conn.commit()


def gen_users(conn, cur, n, batch):
    if n <= 0:
        return []
    log("生成合成用户 %d 个 ..." % n)
    head = ("INSERT INTO user (phone, password, nickname, role) VALUES ")
    tail = " ON DUPLICATE KEY UPDATE nickname=VALUES(nickname)"
    batch_rows = []
    started = time.time()
    for i in range(1, n + 1):
        batch_rows.append(("137%08d" % i, BCRYPT_123456, "学生%06d" % i, "STUDENT"))
        if len(batch_rows) >= batch:
            sql_flush(conn, cur, head, 4, batch_rows, tail)
            batch_rows = []
        if i % 20000 == 0:
            log("  user %d/%d (%.0f 行/秒)" % (i, n, i / max(time.time() - started, 0.001)))
    if batch_rows:
        sql_flush(conn, cur, head, 4, batch_rows, tail)

    # 查询所有合成用户（按手机号排序，前 5 个为热点用户）
    cur.execute("SELECT id, phone FROM user WHERE phone LIKE '137%%'")
    pairs = [(int(phone[3:]), int(uid)) for uid, phone in cur.fetchall() if PHONE_RE.match(phone or "")]
    pairs.sort()
    ids = [uid for _, uid in pairs]
    log("合成用户就绪：%d 个（id 示例 %s ...）" % (len(ids), ids[:3]))
    return ids


def gen_profiles_safe(conn, cur, user_ids, major_ids, batch, rng):
    """带幂等 upsert 的 profile 生成（重跑不报唯一键冲突）"""
    if not user_ids:
        return
    log("生成 student_profile %d 行 ..." % len(user_ids))
    head = ("INSERT INTO student_profile (user_id, school, major_id, grade, gpa, career_goal) VALUES ")
    tail = " ON DUPLICATE KEY UPDATE school=VALUES(school)"
    buf = []
    started = time.time()
    for idx, uid in enumerate(user_ids, 1):
        buf.append((
            uid, rng.choice(SCHOOLS), rng.choice(major_ids) if major_ids else None,
            rng.choice(GRADES), rng.choice(GPA), rng.choice(CAREER_GOALS),
        ))
        if len(buf) >= batch:
            ph = ",".join(["(%s,%s,%s,%s,%s,%s)"] * len(buf))
            cur.execute(head + ph + tail, [v for row in buf for v in row])
            conn.commit()
            buf = []
        if idx % 20000 == 0:
            log("  profile %d/%d (%.0f 行/秒)" % (idx, len(user_ids), idx / max(time.time() - started, 0.001)))
    if buf:
        ph = ",".join(["(%s,%s,%s,%s,%s,%s)"] * len(buf))
        cur.execute(head + ph + tail, [v for row in buf for v in row])
        conn.commit()


def pick_user(rng, hot, warm, all_ids):
    """70% 热点 / 20% 次热 / 10% 均匀"""
    r = rng.random()
    if r < 0.70:
        return rng.choice(hot), "hot"
    if r < 0.90:
        return rng.choice(warm), "warm"
    return rng.choice(all_ids), "uniform"


def gen_study_plans(conn, cur, n, user_ids, course_ids, batch, rng):
    if n <= 0 or not user_ids:
        return
    log("生成 study_plan %d 行（70%% 热点用户）..." % n)
    hot = user_ids[:5] or user_ids[:1]
    warm = user_ids[5:505] or user_ids[:1]
    all_ids = user_ids
    courses = course_ids or [None]
    base_date = date(2025, 1, 1)
    head = "INSERT INTO study_plan (user_id, course_id, plan_date, content, is_completed) VALUES "
    buf = []
    started = time.time()
    for i in range(1, n + 1):
        uid, _ = pick_user(rng, hot, warm, all_ids)
        cname = rng.choice(COURSE_NAMES)
        content = rng.choice(PLAN_TEMPLATES).format(c=cname, n=rng.randint(1, 12), m=rng.randint(5, 40))
        d = base_date + timedelta(days=rng.randint(0, 729))
        buf.append((uid, rng.choice(courses), d.isoformat(), content[:500], rng.randint(0, 1)))
        if len(buf) >= batch:
            sql_flush(conn, cur, head, 5, buf)
            buf = []
            if i % 100000 == 0:
                log("  study_plan %d/%d (%.0f 行/秒)" % (i, n, i / max(time.time() - started, 0.001)))
    if buf:
        sql_flush(conn, cur, head, 5, buf)


def gen_notifications(conn, cur, n, user_ids, batch, rng):
    if n <= 0 or not user_ids:
        return
    log("生成 notification %d 行（50%% 热点用户）..." % n)
    hot = user_ids[:5] or user_ids[:1]
    warm = user_ids[5:505] or user_ids[:1]
    all_ids = user_ids
    start = datetime(2025, 1, 1)
    head = "INSERT INTO notification (user_id, title, content, is_read, created_at) VALUES "
    buf = []
    started = time.time()
    for i in range(1, n + 1):
        r = rng.random()
        if r < 0.50:
            uid = rng.choice(hot)
        elif r < 0.70:
            uid = rng.choice(warm)
        else:
            uid = rng.choice(all_ids)
        cname = rng.choice(COURSE_NAMES)
        n_ch = rng.randint(1, 12)
        m = rng.randint(1, 30)
        title = rng.choice(NOTIF_TITLES).format(c=cname, n=n_ch, m=m)
        content = rng.choice(NOTIF_CONTENT).format(c=cname, n=n_ch, m=m)
        created = start + timedelta(seconds=rng.randint(0, 63000000))
        buf.append((uid, title[:200], content[:1000], rng.randint(0, 1), created.strftime("%Y-%m-%d %H:%M:%S")))
        if len(buf) >= batch:
            sql_flush(conn, cur, head, 5, buf)
            buf = []
            if i % 100000 == 0:
                log("  notification %d/%d (%.0f 行/秒)" % (i, n, i / max(time.time() - started, 0.001)))
    if buf:
        sql_flush(conn, cur, head, 5, buf)


def gen_growth(conn, cur, n, user_ids, batch, rng, big_ratio):
    if n <= 0 or not user_ids:
        return
    log("生成 growth_record %d 行（%.1f%% 大 value）..." % (n, big_ratio * 100))
    hot = user_ids[:5] or user_ids[:1]
    warm = user_ids[5:505] or user_ids[:1]
    all_ids = user_ids
    big_texts = make_big_texts(rng)
    base_date = date(2024, 1, 1)
    head = "INSERT INTO growth_record (user_id, record_type, title, description, record_date) VALUES "
    buf = []
    started = time.time()
    for i in range(1, n + 1):
        uid, _ = pick_user(rng, hot, warm, all_ids)
        rtype = rng.choice(GROWTH_TYPES)
        title = rng.choice(GROWTH_TITLES).format(c=rng.choice(COURSE_NAMES))
        if rng.random() < big_ratio:
            desc = rng.choice(big_texts)
        else:
            desc = "参与%s，完成主要任务并通过验收，累计投入约 %d 小时。" % (title, rng.randint(4, 80))
        d = base_date + timedelta(days=rng.randint(0, 1095))
        buf.append((uid, rtype, title[:200], desc, d.isoformat()))
        if len(buf) >= batch:
            sql_flush(conn, cur, head, 5, buf)
            buf = []
            if i % 100000 == 0:
                log("  growth_record %d/%d (%.0f 行/秒)" % (i, n, i / max(time.time() - started, 0.001)))
    if buf:
        sql_flush(conn, cur, head, 5, buf)


def _event_extra(etype, device, rng):
    """按行为类型生成合理的 extra_data（JSON）"""
    if etype == "QUIZ_SUBMIT":
        return {"chapter": rng.randint(1, 12), "quizScore": rng.randint(40, 100),
                "totalQuestions": rng.randint(5, 20),
                "source": "APP" if device != "PC" else "WEB"}
    if etype == "VIEW_COURSE":
        return {"chapter": rng.randint(1, 12),
                "resourceType": rng.choice(["video", "doc", "slides"]),
                "progress": round(rng.random(), 2)}
    if etype == "COURSE_STUDY":
        return {"chapter": rng.randint(1, 12),
                "studyMode": rng.choice(["video", "reading", "exercise"]),
                "completed": rng.random() < 0.6}
    if etype == "CHECK_IN":
        return {"streakDays": rng.randint(1, 60), "minutes": rng.randint(5, 180)}
    if etype == "FAVORITE":
        return {"chapter": rng.randint(1, 12), "from": rng.choice(["list", "detail", "recommend"])}
    if etype == "PLAN_COMPLETE":
        return {"planId": rng.randint(1, 2000000), "onTime": rng.random() < 0.7}
    return {"competitionId": rng.randint(1, 101), "source": rng.choice(["list", "detail", "recommend"])}


def _event_duration(etype, rng):
    if etype == "COURSE_STUDY":
        return rng.randint(300, 5400)
    if etype == "VIEW_COURSE":
        return rng.randint(10, 600)
    if etype == "QUIZ_SUBMIT":
        return rng.randint(300, 3600)
    if etype == "COMPETITION_VIEW":
        return rng.randint(30, 900)
    if etype == "FAVORITE":
        return rng.randint(1, 15)
    return 0  # CHECK_IN / PLAN_COMPLETE


def gen_behavior_events(conn, cur, n, user_ids, course_ids, batch, rng):
    """写入 learning_behavior_event，返回 (起始 event_id, 行数)。

    * 显式写入 event_id = max(event_id)+1 起递增，MongoDB 上下文可按 eventId 精确关联；
    * 倾斜：30% 热点用户（前 5 个） / 20% 次热用户（第 6~505 个） / 50% 均匀；
             40% 热门课程（前 5 门） / 20% 次热课程（第 6~105 门） / 40% 均匀；
    * 单调键：event_id 递增，event_time 按 step 均匀递增，窗口结束于生成时刻并向前覆盖 650 天。
    """
    if n <= 0 or not user_ids:
        return 0, 0
    cur.execute("SELECT COALESCE(MAX(event_id), 0) FROM learning_behavior_event")
    start_id = int(cur.fetchone()[0] or 0) + 1
    log("生成 learning_behavior_event %d 行（起始 event_id=%d；30%% 热点用户 / 40%% 热门课程）..."
        % (n, start_id))
    hot_u = user_ids[:5] or user_ids[:1]
    warm_u = user_ids[5:505] or user_ids[:1]
    all_u = user_ids
    hot_c = course_ids[:5] or course_ids[:1] or [None]
    warm_c = course_ids[5:105] or course_ids[:1] or [None]
    all_c = course_ids or [None]
    head = ("INSERT INTO learning_behavior_event "
            "(event_id, user_id, course_id, event_type, event_time, duration, device_type, extra_data) VALUES ")
    step = max(1.0, (EVENT_SPAN_DAYS * 24 * 3600) / float(n))
    buf = []
    started = time.time()
    for i in range(1, n + 1):
        r = rng.random()
        if r < 0.30:
            uid = rng.choice(hot_u)
        elif r < 0.50:
            uid = rng.choice(warm_u)
        else:
            uid = rng.choice(all_u)
        r = rng.random()
        if r < 0.40:
            cid = rng.choice(hot_c)
        elif r < 0.60:
            cid = rng.choice(warm_c)
        else:
            cid = rng.choice(all_c)
        etype = rng.choices(EVENT_TYPE_NAMES, weights=EVENT_TYPE_WEIGHTS, k=1)[0]
        if etype == "COMPETITION_VIEW":
            cid = None
        device = rng.choices(DEVICE_TYPES, weights=DEVICE_WEIGHTS, k=1)[0]
        event_time = EVENT_START_TIME + timedelta(seconds=int((i - 1) * step))
        duration = _event_duration(etype, rng)
        extra = json.dumps(_event_extra(etype, device, rng), ensure_ascii=False, separators=(",", ":"))
        buf.append((start_id + i - 1, uid, cid, etype,
                    event_time.strftime("%Y-%m-%d %H:%M:%S"), duration, device, extra))
        if len(buf) >= batch:
            sql_flush(conn, cur, head, 8, buf)
            buf = []
            if i % 100000 == 0:
                log("  learning_behavior_event %d/%d (%.0f 行/秒)"
                    % (i, n, i / max(time.time() - started, 0.001)))
    if buf:
        sql_flush(conn, cur, head, 8, buf)
    log("learning_behavior_event 完成：%d 行，耗时 %.1fs" % (n, time.time() - started))
    return start_id, n


def ensure_demo_seed(conn, cur, rng, course_ids):
    """为演示账号（手机号 13800000000）保障真实业务数据。

    --reset / --reset-events 会清空 study_plan / growth_record / learning_behavior_event，
    而合成用户的热点集合不包含演示账号；若不单独补齐，前端「学生成长档案」跨库汇总会全部为 0。
    按目标量增量补齐（缺多少补多少），可安全重复执行：
      study_plan              target 30 条（过去已完成 + 今天起待完成）
      growth_record           target 11 条（项目/竞赛/证书/荣誉/实习）
      learning_behavior_event 近 30 天 450 条，近 6 个自然月每月 180 条
    """
    cur.execute("SELECT id FROM `user` WHERE phone=%s LIMIT 1", (DEMO_PHONE,))
    row = cur.fetchone()
    if not row:
        log("未找到演示账号 %s，跳过演示数据保障" % DEMO_PHONE)
        return
    uid = int(row[0])

    cur.execute("SELECT id, name FROM course ORDER BY id LIMIT 5000")
    course_rows = [(int(r[0]), str(r[1])) for r in cur.fetchall()]
    if not course_rows:
        course_rows = [(cid, cname) for cid, cname in zip(course_ids or [], COURSE_NAMES)] or [(None, c) for c in COURSE_NAMES]

    today = date.today()

    # 1) study_plan：基础 10 条 + 增量补齐到 30 条
    cur.execute("SELECT plan_date FROM study_plan WHERE user_id=%s", (uid,))
    existing_dates = {r[0].isoformat() if hasattr(r[0], "isoformat") else str(r[0])
                      for r in cur.fetchall() if r[0] is not None}
    if not existing_dates:
        rows = []
        past_contents = [
            "复习线性表：手写单链表反转与环检测，完成 3 道 LeetCode",
            "动态规划入门：01 背包与最长递增子序列，完成 4 道题",
            "为课程项目补上统一异常处理与参数校验",
        ]
        for offset, content in zip((3, 2, 1), past_contents):
            cid, _ = rng.choice(course_rows)
            rows.append((uid, cid, (today - timedelta(days=offset)).isoformat(), content[:500], 1))
        future_contents = [
            "二叉树专题：前中后序非递归遍历 + 层序遍历",
            "索引原理与执行计划分析，优化 3 条慢查询",
            "TCP 三次握手四次挥手 + HTTP 缓存机制整理成笔记",
            "给项目做移动端适配，完成响应式布局改造",
        ]
        for offset in range(7):
            cid, cname = rng.choice(course_rows)
            if offset < len(future_contents):
                content = future_contents[offset]
            else:
                content = rng.choice(PLAN_TEMPLATES).format(
                    c=cname, n=rng.randint(1, 12), m=rng.randint(5, 40))
            rows.append((uid, cid, (today + timedelta(days=offset)).isoformat(), content[:500], 0))
        cur.executemany(
            "INSERT INTO study_plan (user_id, course_id, plan_date, content, is_completed) "
            "VALUES (%s,%s,%s,%s,%s)", rows)
        existing_dates.update(r[2] for r in rows)
        log("演示账号 study_plan 已初始化 %d 条（3 条已完成 + 7 条待完成）" % len(rows))

    cur.execute("SELECT COUNT(*) FROM study_plan WHERE user_id=%s", (uid,))
    plan_total = int(cur.fetchone()[0] or 0)
    if plan_total < DEMO_PLAN_TARGET:
        need = DEMO_PLAN_TARGET - plan_total
        rows = []
        for offset in range(23, 3, -1):
            if len(rows) >= need:
                break
            d = (today - timedelta(days=offset)).isoformat()
            if d in existing_dates:
                continue
            cid, cname = rng.choice(course_rows)
            content = rng.choice(PLAN_TEMPLATES).format(
                c=cname, n=rng.randint(1, 12), m=rng.randint(5, 40))
            rows.append((uid, cid, d, content[:500], 1 if offset >= 11 else 0))
            existing_dates.add(d)
        if rows:
            cur.executemany(
                "INSERT INTO study_plan (user_id, course_id, plan_date, content, is_completed) "
                "VALUES (%s,%s,%s,%s,%s)", rows)
            log("演示账号 study_plan 增量补齐 %d 条（目标 %d 条）" % (len(rows), DEMO_PLAN_TARGET))

    # 2) growth_record：按 title 查重补齐到 11 条（项目 3 / 竞赛 3 / 证书 2 / 荣誉 2 / 实习 1）
    growth_records = [
        ("PROJECT", "校园二手交易平台",
         "基于 Spring Boot + Vue 3 的前后端分离项目，实现商品发布、搜索、订单与即时通讯，独立完成数据库设计与后端接口开发",
         today - timedelta(days=120)),
        ("PROJECT", "个人博客系统",
         "使用 Vue 3 + Vite 搭建，支持 Markdown 渲染与标签检索，已部署至云服务器",
         today - timedelta(days=60)),
        ("PROJECT", "课程设计：分布式存储监控平台",
         "基于 Spring Boot + TiDB + MongoDB 实现多源存储监控与性能压测对比，独立完成数据建模与接口开发",
         today - timedelta(days=45)),
        ("COMPETITION", "蓝桥杯省赛三等奖",
         "Java 组个人赛，负责全部算法题训练与参赛",
         today - timedelta(days=200)),
        ("COMPETITION", "全国大学生数学建模竞赛省级二等奖",
         "三人团队，负责数据清洗与建模求解，按时提交完整论文",
         today - timedelta(days=240)),
        ("COMPETITION", "中国大学生计算机设计大赛省级三等奖",
         "作品：智慧校园数据可视化平台，负责后端接口与数据库设计",
         today - timedelta(days=330)),
        ("CERTIFICATE", "大学英语四级（CET-4）", "总分 538",
         today - timedelta(days=300)),
        ("CERTIFICATE", "大学英语六级（CET-6）", "总分 512",
         today - timedelta(days=180)),
        ("HONOR", "校级一等奖学金", "2024-2025 学年，专业排名前 10%",
         today - timedelta(days=150)),
        ("HONOR", "校级三好学生", "2025-2026 学年，综合测评专业前 5%",
         today - timedelta(days=90)),
        ("INTERNSHIP", "某科技公司后端开发实习生",
         "参与订单服务接口开发与单元测试编写，熟悉 Git 协作与 Code Review 流程",
         today - timedelta(days=30)),
    ]
    cur.execute("SELECT title FROM growth_record WHERE user_id=%s", (uid,))
    existing_titles = {str(r[0]) for r in cur.fetchall() if r[0] is not None}
    to_add = [rec for rec in growth_records if rec[1] not in existing_titles]
    if to_add:
        cur.executemany(
            "INSERT INTO growth_record (user_id, record_type, title, description, record_date) "
            "VALUES (%s,%s,%s,%s,%s)",
            [(uid, rt, t, d, dt.isoformat()) for rt, t, d, dt in to_add])
        log("演示账号 growth_record 补齐 %d 条（共 %d 条）" % (len(to_add), len(growth_records)))

    # 3) learning_behavior_event：近 30 天 450 条 + 近 6 个自然月每月 180 条
    cur.execute("SELECT NOW()")
    db_now = cur.fetchone()[0] or datetime.now()
    cur.execute("SELECT COALESCE(MAX(event_id), 0) FROM learning_behavior_event")
    next_id = int(cur.fetchone()[0] or 0) + 1

    def _ins_events(payload_rows):
        nonlocal next_id
        if not payload_rows:
            return
        rows = [(next_id + i, r[0], r[1], r[2], r[3], r[4], r[5], r[6])
                for i, r in enumerate(payload_rows)]
        ph = ",".join(["(%s,%s,%s,%s,%s,%s,%s,%s)"] * len(rows))
        cur.execute(
            "INSERT INTO learning_behavior_event "
            "(event_id, user_id, course_id, event_type, event_time, duration, device_type, extra_data) "
            "VALUES " + ph, [v for r in rows for v in r])
        next_id += len(rows)

    def _build_events(start, end, n):
        span = max(1, int((end - start).total_seconds()))
        step = span / float(n)
        out = []
        for i in range(n):
            etype = rng.choices(EVENT_TYPE_NAMES, weights=EVENT_TYPE_WEIGHTS, k=1)[0]
            cid, _ = rng.choice(course_rows)
            if etype == "COMPETITION_VIEW":
                cid = None
            device = rng.choices(DEVICE_TYPES, weights=DEVICE_WEIGHTS, k=1)[0]
            etime = start + timedelta(seconds=int((i + 0.5) * step))
            if etime >= end:
                etime = end - timedelta(seconds=1)
            if etime < start:
                etime = start
            duration = _event_duration(etype, rng)
            extra = json.dumps(_event_extra(etype, device, rng), ensure_ascii=False, separators=(",", ":"))
            out.append((uid, cid, etype, etime.strftime("%Y-%m-%d %H:%M:%S"),
                        duration, device, extra))
        return out

    def _count_events(start, end):
        cur.execute(
            "SELECT COUNT(*) FROM learning_behavior_event "
            "WHERE user_id=%s AND event_time >= %s AND event_time < %s",
            (uid, start, end))
        return int(cur.fetchone()[0] or 0)

    recent_start = db_now - timedelta(days=29)
    have = _count_events(recent_start, db_now + timedelta(seconds=1))
    if have < DEMO_EVENT_RECENT:
        add = DEMO_EVENT_RECENT - have
        _ins_events(_build_events(recent_start, db_now, add))
        log("演示账号 learning_behavior_event 近 30 天补齐 %d 条（目标 %d）" % (add, DEMO_EVENT_RECENT))

    for k in range(0, 6):
        y, m = db_now.year, db_now.month - k
        while m <= 0:
            m += 12
            y -= 1
        month_start = datetime(y, m, 1)
        next_month = datetime(y + 1, 1, 1) if m == 12 else datetime(y, m + 1, 1)
        month_end = min(next_month, db_now)
        have = _count_events(month_start, next_month)
        if have < DEMO_EVENT_MONTH:
            add = DEMO_EVENT_MONTH - have
            _ins_events(_build_events(month_start, month_end, add))
            log("演示账号 learning_behavior_event 补齐 %04d-%02d 月 %d 条（目标 %d）" % (y, m, add, DEMO_EVENT_MONTH))

    conn.commit()


# ---------------------------- MongoDB 合成 ----------------------------

def gen_chats(args, user_ids, rng, major_names):
    if args.chats <= 0 or args.skip_chats or not user_ids:
        return
    from pymongo import MongoClient
    from bson import ObjectId

    log("连接 MongoDB %s ..." % args.mongo_uri)
    client = MongoClient(args.mongo_uri, serverSelectionTimeoutMS=8000)
    db = client.get_database(args.mysql_db)
    col = db["chat_message"]
    if args.reset_mongo:
        log("drop chat_message 集合（--reset-mongo）...")
        col.drop()

    hot = user_ids[:5] or user_ids[:1]
    warm = user_ids[5:505] or user_ids[:1]
    all_ids = user_ids
    big_preview = build_big_doc_preview(rng)
    n = args.chats
    log("生成 chat_message %d 文档（50%% 热点用户，%.2f%% 大文档）..." % (n, args.big_doc_ratio * 100))
    start = datetime(2025, 1, 1)
    buf = []
    started = time.time()

    def one(i):
        r = rng.random()
        if r < 0.50:
            uid = rng.choice(hot)
        elif r < 0.80:
            uid = rng.choice(warm)
        else:
            uid = rng.choice(all_ids)
        c = rng.choice(COURSE_NAMES)
        major = rng.choice(major_names) if major_names else "计算机科学与技术"
        cname = rng.choice(["蓝桥杯", "数学建模竞赛", "互联网+大赛", "挑战杯", "ACM 校赛"])
        q = rng.choice(QUESTION_TEMPLATES).format(
            major=major, grade=rng.choice(GRADES), cname=cname, c=c, m=rng.choice([1, 2, 3, 4, 6]))
        ans = rng.choice(ANSWER_TEMPLATES).format(c=c, cname=cname, m=rng.randint(2, 10), n=rng.randint(1, 12))
        steps = rng.randint(1, 4)
        tool_calls = []
        for s in range(1, steps + 1):
            tool_calls.append({
                "step": s,
                "name": rng.choice(TOOL_NAMES),
                "dataDomain": rng.choice(DATA_DOMAINS),
                "arguments": {"query": c, "limit": rng.randint(3, 20)},
                "preview": ("工具结果：命中 %d 条记录，最高匹配度 %.2f" % (rng.randint(1, 30), rng.random())),
                "ok": True,
            })
        citations = []
        for j in range(rng.randint(0, 3)):
            citations.append({
                "id": str(ObjectId()),
                "source": rng.choice(["rag:corpus", "db:course", "db:competition"]),
                "title": "%s 相关资料 %d" % (c, j + 1),
                "score": round(rng.uniform(0.55, 0.99), 3),
                "excerpt": "%s 的核心知识点与学习建议（摘录 %d）" % (c, j + 1),
            })
        doc = {
            "_id": str(ObjectId()),
            "userId": int(uid),
            "chatType": rng.choice(CHAT_TYPES),
            "question": q,
            "answer": ans,
            "mode": "LLM_DRIVEN",
            "real": True,
            "toolCalls": tool_calls,
            "citations": citations,
            "suspects": [],
            "createdAt": start + timedelta(seconds=rng.randint(0, 62000000)),
        }
        if rng.random() < args.big_doc_ratio:
            doc["answer"] = ans + " " + big_preview[:12000]
            doc["toolCalls"][-1]["preview"] = big_preview
        return doc

    for i in range(1, n + 1):
        buf.append(one(i))
        if len(buf) >= args.mongo_batch:
            col.insert_many(buf, ordered=False)
            buf = []
            if i % 50000 < args.mongo_batch:
                log("  chat_message %d/%d (%.0f 文档/秒)" % (i, n, i / max(time.time() - started, 0.001)))
    if buf:
        col.insert_many(buf, ordered=False)
    log("chat_message 完成：%d 文档，耗时 %.1fs" % (n, time.time() - started))
    client.close()


def gen_event_contexts(args, conn, event_range, rng):
    """从 learning_behavior_event 抽样，生成 MongoDB 原始事件上下文。

    文档与 TiDB 的 eventId 一一对应（按 eventId 回查 TiDB 行，避免"拼凑"）；
    0.5% 为「大 Value」大文档：rawPayload 约 20~60k 汉字（60~180 KB）。
    """
    start_id, n_events = event_range
    if args.skip_event_contexts or n_events <= 0 or args.event_contexts <= 0:
        return
    from pymongo import MongoClient
    from bson import ObjectId

    want = min(args.event_contexts, n_events)
    if want >= n_events:
        sample_ids = list(range(start_id, start_id + n_events))
    else:
        sample_ids = sorted(rng.sample(range(start_id, start_id + n_events), want))

    log("生成 learning_event_context %d 文档（按 eventId 关联 TiDB，%.2f%% 大文档）..."
        % (want, args.event_big_ratio * 100))
    client = MongoClient(args.mongo_uri, serverSelectionTimeoutMS=8000)
    db = client.get_database(args.mysql_db)
    col = db["learning_event_context"]
    if args.reset_mongo:
        log("drop learning_event_context 集合（--reset-mongo）...")
        col.drop()

    page_by_type = {
        "COURSE_STUDY": "/course/study", "VIEW_COURSE": "/course/detail",
        "CHECK_IN": "/study-plan", "QUIZ_SUBMIT": "/course/quiz",
        "FAVORITE": "/courses", "PLAN_COMPLETE": "/study-plan",
        "COMPETITION_VIEW": "/competitions",
    }
    big_pool = [build_big_doc_preview(rng, chars=rng.randint(20000, 60000)) for _ in range(4)]
    started = time.time()
    buf = []
    done = 0
    chunk_size = 500
    with conn.cursor() as qcur:
        for k in range(0, len(sample_ids), chunk_size):
            chunk = sample_ids[k:k + chunk_size]
            ph = ",".join(["%s"] * len(chunk))
            qcur.execute(
                "SELECT event_id, user_id, course_id, event_type, event_time, duration, device_type, extra_data "
                "FROM learning_behavior_event WHERE event_id IN (%s) ORDER BY event_id" % ph, chunk)
            rows = qcur.fetchall()
            for row in rows:
                eid, uid, cid, etype, etime, duration, device, extra = row
                try:
                    extra_obj = json.loads(extra) if extra else {}
                except Exception:
                    extra_obj = {}
                session = "sess-%d-%d" % (uid, int(etime.timestamp()) // 1800)
                raw = {
                    "traceId": str(ObjectId()),
                    "summary": "事件回放：%s" % etype,
                    "steps": [
                        {"t": 0, "action": "open", "page": page_by_type.get(etype, "/home")},
                        {"t": int(duration or 0), "action": "finish", "ok": True},
                    ],
                    "e2eMs": int(duration or 0) * 1000,
                }
                if rng.random() < args.event_big_ratio:
                    raw = {"traceId": str(ObjectId()), "note": rng.choice(big_pool),
                           "stepCount": 200, "e2eMs": int(duration or 0) * 1000}
                doc = {
                    "_id": str(ObjectId()),
                    "eventId": int(eid),
                    "userId": int(uid),
                    "courseId": int(cid) if cid is not None else None,
                    "eventType": etype,
                    "occurredAt": etime,
                    "durationSec": int(duration or 0),
                    "deviceType": device,
                    "sessionId": session,
                    "context": {
                        "page": page_by_type.get(etype, "/home"),
                        "referrer": rng.choice(["/home", "/courses", "/study-plan", "/competitions"]),
                        "clientVersion": rng.choice(["1.7.2", "1.8.0", "1.8.3"]),
                        "chapter": extra_obj.get("chapter"),
                        "studyMode": extra_obj.get("studyMode"),
                        "resourceType": extra_obj.get("resourceType"),
                        "extra": extra_obj,
                    },
                    "rawPayload": raw,
                    "createdAt": etime,
                }
                buf.append(doc)
                done += 1
                if len(buf) >= args.mongo_batch:
                    col.insert_many(buf, ordered=False)
                    buf = []
                    if done % 10000 < args.mongo_batch:
                        log("  learning_event_context %d/%d (%.0f 文档/秒)"
                            % (done, want, done / max(time.time() - started, 0.001)))
    if buf:
        col.insert_many(buf, ordered=False)
    log("learning_event_context 完成：%d 文档，耗时 %.1fs" % (done, time.time() - started))
    client.close()


def main():
    args = parse_args()
    rng = random.Random(args.seed)
    conn = pymysql.connect(
        host=args.mysql_host, port=args.mysql_port, user=args.mysql_user,
        password=args.mysql_password, database=args.mysql_db, charset="utf8mb4",
        autocommit=False, connect_timeout=15, read_timeout=180, write_timeout=180,
    )
    started = time.time()
    try:
        with conn.cursor() as cur:
            if args.reset:
                log("TRUNCATE study_plan / notification / growth_record（--reset）...")
                for t in ["study_plan", "notification", "growth_record"]:
                    cur.execute("TRUNCATE TABLE `%s`" % t)
                conn.commit()
            if args.reset_events:
                log("TRUNCATE learning_behavior_event（--reset-events）...")
                cur.execute("TRUNCATE TABLE learning_behavior_event")
                conn.commit()

            if args.demo_only:
                cur.execute("SELECT id FROM course LIMIT 5000")
                course_ids = [r[0] for r in cur.fetchall()]
                ensure_demo_seed(conn, cur, rng, course_ids)
                log("演示账号数据补齐完成")
                return 0

            cur.execute("SELECT id, name FROM major")
            major_rows = cur.fetchall()
            major_ids = [r[0] for r in major_rows]
            major_names = [r[1] for r in major_rows] or MAJORS_FALLBACK
            cur.execute("SELECT id FROM course LIMIT 5000")
            course_ids = [r[0] for r in cur.fetchall()]
            log("现有种子：major=%d, course=%d" % (len(major_ids), len(course_ids)))

            user_ids = gen_users(conn, cur, args.users, args.batch)
            if not user_ids:
                cur.execute("SELECT id FROM user ORDER BY id LIMIT 1000")
                user_ids = [r[0] for r in cur.fetchall()]
                log("未生成合成用户，回退使用现有 %d 个用户" % len(user_ids))

            gen_profiles_safe(conn, cur, user_ids, major_ids, args.batch, rng)
            gen_study_plans(conn, cur, args.study_plans, user_ids, course_ids, args.batch, rng)
            gen_notifications(conn, cur, args.notifications, user_ids, args.batch, rng)
            gen_growth(conn, cur, args.growth, user_ids, args.batch, rng, args.big_ratio)
            event_range = gen_behavior_events(conn, cur, args.events, user_ids, course_ids, args.batch, rng)
            ensure_demo_seed(conn, cur, rng, course_ids)

        gen_chats(args, user_ids, rng, major_names)
        gen_event_contexts(args, conn, event_range, rng)
        log("全部完成，总耗时 %.1fs" % (time.time() - started))
        log("提示：重新执行前如需清空历史生成结果，请加 --reset（三张业务表）"
            " / --reset-events（事件表） / --reset-mongo（Mongo 两个集合）")
        return 0
    finally:
        conn.close()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        log("已中断；本批可能未提交，重跑前建议加 --reset 或直接重跑")
        sys.exit(130)
    except pymysql.err.OperationalError as e:
        log("MySQL/TiDB 错误：%s" % (e,))
        sys.exit(3)
    except Exception as e:  # noqa
        log("执行失败：%s: %s" % (type(e).__name__, e))
        sys.exit(4)
