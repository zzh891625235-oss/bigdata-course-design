import argparse
import json
import time
from datetime import datetime
from pathlib import Path

import pymysql

ROOT = Path(__file__).resolve().parents[2]
EVIDENCE = ROOT / "experiments" / "data-window" / "event-window-shift.json"


def fetch_one(cur, sql, args=None):
    cur.execute(sql, args)
    return cur.fetchone()


def snapshot(cur):
    total, min_id, max_id, min_time, max_time, last30 = fetch_one(
        cur,
        "SELECT COUNT(*), MIN(event_id), MAX(event_id), MIN(event_time), MAX(event_time), "
        "SUM(event_time >= DATE_SUB(NOW(), INTERVAL 30 DAY)) FROM learning_behavior_event",
    )
    user3_last30 = fetch_one(
        cur,
        "SELECT COUNT(*) FROM learning_behavior_event WHERE user_id=3 AND event_time >= DATE_SUB(NOW(), INTERVAL 30 DAY)",
    )[0]
    return {
        "total": int(total),
        "minEventId": int(min_id),
        "maxEventId": int(max_id),
        "minTime": str(min_time),
        "maxTime": str(max_time),
        "last30Days": int(last30 or 0),
        "user3Last30Days": int(user3_last30 or 0),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="192.168.71.129")
    parser.add_argument("--port", type=int, default=4000)
    parser.add_argument("--user", default="root")
    parser.add_argument("--password", default="")
    parser.add_argument("--database", default="zhitu_ai")
    parser.add_argument("--batch-size", type=int, default=20000)
    parser.add_argument("--target-end")
    args = parser.parse_args()

    target_end = datetime.fromisoformat(args.target_end) if args.target_end else datetime.now().replace(microsecond=0)
    conn = pymysql.connect(
        host=args.host,
        port=args.port,
        user=args.user,
        password=args.password,
        database=args.database,
        charset="utf8mb4",
        autocommit=True,
    )
    cur = conn.cursor()
    before = snapshot(cur)
    current_end = datetime.fromisoformat(before["maxTime"])
    shift_seconds = int((target_end - current_end).total_seconds())
    if shift_seconds <= 0:
        print(json.dumps({"before": before, "shiftSeconds": 0, "message": "事件窗口已覆盖当前时间，无需平移"}, ensure_ascii=False, indent=2))
        conn.close()
        return

    started = time.time()
    total_batches = 0
    for lower in range(before["minEventId"], before["maxEventId"] + 1, args.batch_size):
        upper = min(lower + args.batch_size - 1, before["maxEventId"])
        cur.execute(
            "UPDATE learning_behavior_event SET event_time=DATE_ADD(event_time, INTERVAL %s SECOND) "
            "WHERE event_id BETWEEN %s AND %s",
            (shift_seconds, lower, upper),
        )
        total_batches += 1
        if total_batches % 10 == 0:
            updated = min(upper - before["minEventId"] + 1, before["total"])
            print(f"progress={updated}/{before['total']} batches={total_batches} elapsedSec={time.time()-started:.1f}", flush=True)
    after = snapshot(cur)
    if after["total"] != before["total"]:
        raise RuntimeError(f"事件总数发生变化：{before['total']} -> {after['total']}")
    if after["last30Days"] <= 0:
        raise RuntimeError("平移后近30天事件数仍为0")
    evidence = {
        "time": datetime.now().isoformat(timespec="seconds"),
        "targetEnd": str(target_end),
        "shiftSeconds": shift_seconds,
        "shiftDays": round(shift_seconds / 86400, 2),
        "batchSize": args.batch_size,
        "batches": total_batches,
        "elapsedSeconds": round(time.time() - started, 2),
        "before": before,
        "after": after,
    }
    EVIDENCE.parent.mkdir(parents=True, exist_ok=True)
    EVIDENCE.write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(evidence, ensure_ascii=False, indent=2))
    conn.close()


if __name__ == "__main__":
    main()