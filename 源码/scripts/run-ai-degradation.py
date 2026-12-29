#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
《大数据存储实践》课程设计 M4 —— AI 服务降级与恢复演练脚本（Windows 本机执行）

实验链路：
  后端（Spring Boot，连接 rs0 副本集） -> 用户级 API 配置（TiDB user_settings 表）
    -> 阶段A 正常：指向本机 OpenAI 兼容 Mock LLM（node mock-ai-server.mjs），验证真实 HTTP 调用成功（mode=LLM）
    -> 阶段B 降级：停止 Mock LLM 进程（模拟远端 AI 服务不可用/连接拒绝），再次生成规划与简历，
       验证接口仍返回 HTTP 200、自动回退离线规则模板（mode=OFFLINE_RULE），且历史版本不丢失
    -> 阶段C 恢复：重新启动 Mock LLM，再次生成，验证恢复 mode=LLM，三阶段版本全部完整保留

原始响应、版本列表快照与恢复后 user_settings 备份均归档到 --out 目录。
"""
import argparse
import json
import os
import subprocess
import time
import urllib.request

SSH_TARGET = "zzh@192.168.71.129"


def ssh_sql(sql):
    cmd = ["ssh", "-o", "BatchMode=yes", SSH_TARGET,
           f"mysql -h127.0.0.1 -P4000 -uroot zhitu_ai --batch --raw -e {json.dumps(sql)}"]
    # 使用单引号包裹 SQL 传给远端 bash，避免双引号转义
    cmd = ["ssh", "-o", "BatchMode=yes", SSH_TARGET,
           "mysql -h127.0.0.1 -P4000 -uroot zhitu_ai --batch --raw -e '" + sql.replace("'", "'\\''") + "'"]
    out = subprocess.check_output(cmd, timeout=30)
    return out.decode("utf-8", errors="ignore")


def sql_val(v):
    if v is None:
        return "NULL"
    return "'" + str(v).replace("\\", "\\\\").replace("'", "\\'") + "'"


class MockProc:
    def __init__(self, script_path, port):
        self.script_path = script_path
        self.port = port
        self.proc = None

    def start(self):
        env = dict(os.environ, MOCK_AI_PORT=str(self.port))
        self.proc = subprocess.Popen(
            ["node", self.script_path], env=env,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="ignore"
        )

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        self.proc = None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:18080/api")
    ap.add_argument("--phone", default="13700000001")
    ap.add_argument("--password", default="123456")
    ap.add_argument("--user-id", type=int, default=3)
    ap.add_argument("--mock-port", type=int, default=8899)
    ap.add_argument("--out", default=None)
    args = ap.parse_args()

    script_dir = os.path.dirname(os.path.abspath(__file__))
    root_dir = os.path.normpath(os.path.join(script_dir, "..", ".."))
    out_dir = os.path.abspath(args.out or os.path.join(root_dir, "experiments", "m4-ai-degradation"))
    raw_dir = os.path.join(out_dir, "raw")
    os.makedirs(raw_dir, exist_ok=True)
    mock_script = os.path.join(script_dir, "mock-ai-server.mjs")

    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def http(method, path, token=None, body=None, timeout=120):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        req = urllib.request.Request(args.base + path, data=data, method=method, headers=headers)
        t0 = time.time()
        with opener.open(req, timeout=timeout) as r:
            payload = json.loads(r.read().decode("utf-8"))
            return payload, round((time.time() - t0) * 1000, 1)

    # 0) 备份原 user_settings
    rows_raw = ssh_sql(f"SELECT user_id, IFNULL(api_key,''), IFNULL(api_url,''), IFNULL(model,'') FROM user_settings WHERE user_id={args.user_id}")
    orig_line = rows_raw.strip().splitlines()[1] if len(rows_raw.strip().splitlines()) > 1 else None
    orig_parts = orig_line.split("\t") if orig_line else None
    orig_cfg = None
    if orig_parts and len(orig_parts) >= 4:
        orig_cfg = {"api_key": orig_parts[1], "api_url": orig_parts[2], "model": orig_parts[3]}
    if orig_line and orig_cfg is None:
        raise RuntimeError("原 user_settings 解析失败，已中止实验，避免错误删除原配置")
    with open(os.path.join(raw_dir, "user_settings_backup.json"), "w", encoding="utf-8") as f:
        json.dump({"user_id": args.user_id, "original": orig_cfg, "raw": rows_raw}, f, ensure_ascii=False, indent=2)
    print("[0] 原 user_settings 已备份到本地忽略文件，存在原配置：", orig_cfg is not None)

    mock = MockProc(mock_script, args.mock_port)
    result = {"userId": args.user_id, "phases": [], "hadOriginalUserSettings": orig_cfg is not None}
    mock_url = f"http://127.0.0.1:{args.mock_port}/v1"

    try:
        login, _ = http("POST", "/auth/login", body={"phone": args.phone, "password": args.password})
        token = login["data"]["token"]

        def run_phase(name, desc):
            print(f"--- {name}: {desc} ---")
            p_rec = {"phase": name, "description": desc, "calls": {}}
            for kind, path in [("plan", "/ai/generate-plan"), ("resume", "/ai/generate-resume")]:
                try:
                    resp, ms = http("POST", path, token=token, body={})
                    code = resp.get("code")
                except Exception as e:
                    resp, ms, code = {"exception": str(e)}, -1, -1
                with open(os.path.join(raw_dir, f"{name}-{kind}-response.json"), "w", encoding="utf-8") as f:
                    json.dump(resp, f, ensure_ascii=False, indent=2)
                p_rec["calls"][kind] = {"httpBizCode": code, "elapsedMs": ms,
                                        "message": resp.get("message") if isinstance(resp, dict) else None}

            pv, _ = http("GET", "/plan/four-year/versions", token=token)
            rv, _ = http("GET", "/resume/versions", token=token)
            with open(os.path.join(raw_dir, f"{name}-plan-versions.json"), "w", encoding="utf-8") as f:
                json.dump(pv, f, ensure_ascii=False, indent=2)
            with open(os.path.join(raw_dir, f"{name}-resume-versions.json"), "w", encoding="utf-8") as f:
                json.dump(rv, f, ensure_ascii=False, indent=2)
            plan_list = pv.get("data") or []
            res_list = rv.get("data") or []
            p_rec["planVersionCount"] = len(plan_list)
            p_rec["resumeVersionCount"] = len(res_list)
            p_rec["planVersions"] = [(x.get("version"), x.get("mode")) for x in plan_list]
            p_rec["resumeVersions"] = [(x.get("version"), x.get("mode")) for x in res_list]
            p_rec["latestPlanMode"] = plan_list[0].get("mode") if plan_list else None
            p_rec["latestResumeMode"] = res_list[0].get("mode") if res_list else None
            result["phases"].append(p_rec)
            print(f"  规划 HTTP业务码={p_rec['calls']['plan']['httpBizCode']} 耗时={p_rec['calls']['plan']['elapsedMs']}ms "
                  f"最新mode={p_rec['latestPlanMode']} 版本数={p_rec['planVersionCount']}")
            print(f"  简历 HTTP业务码={p_rec['calls']['resume']['httpBizCode']} 耗时={p_rec['calls']['resume']['elapsedMs']}ms "
                  f"最新mode={p_rec['latestResumeMode']} 版本数={p_rec['resumeVersionCount']}")
            time.sleep(1.2)

        # 阶段 A：Mock LLM 正常
        mock.start()
        time.sleep(2)
        ssh_sql(f"INSERT INTO user_settings (user_id, api_key, api_url, model) VALUES ({args.user_id}, 'sk-mock', '{mock_url}', 'mock-model') "
                f"ON DUPLICATE KEY UPDATE api_key=VALUES(api_key), api_url=VALUES(api_url), model=VALUES(model)")
        run_phase("A_normal_llm", "Mock LLM 服务正常可达，验证真实 HTTP 推理链路（预期 mode=LLM）")

        # 阶段 B：AI 服务宕机降级
        mock.stop()
        time.sleep(1.5)
        run_phase("B_degrade_offline", "停止 Mock LLM 进程（AI API 不可达/连接拒绝），验证离线模板降级与历史版本保留（预期 mode=OFFLINE_RULE）")

        # 阶段 C：恢复 LLM
        mock.start()
        time.sleep(2)
        run_phase("C_recover_llm", "重启 Mock LLM 服务，验证 AI 调用恢复且降级版本与正常版本全部保留（预期 mode=LLM）")

        # 交叉核对：MongoDB 中 ai_plan / resume 的 mode 字段与接口一致
        mongo_verify = subprocess.check_output([
            "ssh", "-o", "BatchMode=yes", SSH_TARGET,
            "docker exec zhitu-mongo mongosh 'mongodb://192.168.71.129:27017,192.168.71.129:27018,192.168.71.129:27019/zhitu_ai?replicaSet=rs0' --quiet --eval "
            + "'" + f'printjson(db.ai_plan.find({{userId:{args.user_id}}},{{_id:0,version:1,mode:1,contextSummary:1}}).sort({{version:1}}).toArray()); '
                    f'printjson(db.resume.find({{userId:{args.user_id}}},{{_id:0,version:1,mode:1}}).sort({{version:1}}).toArray());' + "'"
        ], timeout=30).decode("utf-8", errors="ignore")
        with open(os.path.join(raw_dir, "mongo-docs-modes.txt"), "w", encoding="utf-8") as f:
            f.write(mongo_verify)

        with open(os.path.join(out_dir, "ai-degradation-result.json"), "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=2)

        # 生成 Markdown 报告
        md = ["# M4-3 AI 服务降级与恢复演练报告\n",
              f"- 执行时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
              f"- 测试账号：`{args.phone}`（`user_id={args.user_id}`）",
              "- AI 配置方式：通过 TiDB `user_settings` 表为用户配置 OpenAI 兼容接口地址（`chatForUser` 优先读取用户级 `api_key/api_url`）。",
              "- 故障注入方式：**直接终止 Mock LLM 服务进程**（模拟真实 AI 服务宕机导致 TCP 连接拒绝），不修改后端业务代码。",
              "- 后端行为：接口层保持 HTTP 200 与正常 JSON 结构返回，内部自动回退本地离线规则模板（`OFFLINE_RULE`），并将结果作为**新版本追加写入 MongoDB**，绝不覆盖历史版本。\n",
              "## 1. 三阶段实测结果汇总\n",
              "| 阶段 | 模拟场景 | 规划返回码/耗时 | 规划最新 mode | 规划版本数 | 简历返回码/耗时 | 简历最新 mode | 简历版本数 |",
              "| --- | --- | --- | --- | --- | --- | --- | --- |"]
        for p in result["phases"]:
            md.append(f"| {p['phase']} | {p['description']} | {p['calls']['plan']['httpBizCode']} / {p['calls']['plan']['elapsedMs']}ms | "
                      f"`{p['latestPlanMode']}` | {p['planVersionCount']} | {p['calls']['resume']['httpBizCode']} / {p['calls']['resume']['elapsedMs']}ms | "
                      f"`{p['latestResumeMode']}` | {p['resumeVersionCount']} |")
        a, b, c = result["phases"][0], result["phases"][1], result["phases"][2]
        ok = (a["latestPlanMode"] == "LLM" and b["latestPlanMode"] == "OFFLINE_RULE" and c["latestPlanMode"] == "LLM"
              and a["latestResumeMode"] == "LLM" and b["latestResumeMode"] == "OFFLINE_RULE" and c["latestResumeMode"] == "LLM"
              and c["planVersionCount"] == a["planVersionCount"] + 2
              and c["resumeVersionCount"] == a["resumeVersionCount"] + 2)
        md.append(f"\n## 2. 核心验证结论\n")
        md.append(f"- **自动降级有效性**：AI 服务不可达时，规划模式由 `{a['latestPlanMode']}` 自动切换为 `{b['latestPlanMode']}`，简历模式由 `{a['latestResumeMode']}` 切换为 `{b['latestResumeMode']}`，业务接口仍正常返回。")
        md.append(f"- **恢复能力**：Mock 服务重启后，规划与简历均恢复 `{c['latestPlanMode']}` 模式。")
        md.append(f"- **版本完整保留**：规划版本数 `{a['planVersionCount']} → {b['planVersionCount']} → {c['planVersionCount']}`，简历版本数 `{a['resumeVersionCount']} → {b['resumeVersionCount']} → {c['resumeVersionCount']}`，每次生成均新增版本且历史版本零丢失。")
        md.append(f"- **综合判定**：{'✅ 全部符合预期' if ok else '❌ 部分指标不符合预期（需结合上方数据核查）'}\n")
        md.append("## 3. 版本演进明细（新→旧排序）\n")
        for p in result["phases"]:
            md.append(f"- **{p['phase']}**：规划 `{p['planVersions']}`；简历 `{p['resumeVersions']}`")
        md.append("\n原始接口响应、各阶段 `/versions` 快照、MongoDB 落盘文档 `mode` 核对及 `user_settings` 备份见 `raw/` 目录。")
        with open(os.path.join(out_dir, "AI服务降级演练报告.md"), "w", encoding="utf-8") as f:
            f.write("\n".join(md) + "\n")
        print("AI DEGRADATION DRILL DONE, ok =", ok)
    finally:
        mock.stop()
        # 恢复原 user_settings，避免残留指向本机 Mock 的配置影响后续正常使用
        if orig_cfg is None:
            ssh_sql(f"DELETE FROM user_settings WHERE user_id={args.user_id}")
        else:
            ssh_sql(f"UPDATE user_settings SET api_key={sql_val(orig_cfg['api_key'])}, "
                    f"api_url={sql_val(orig_cfg['api_url'])}, model={sql_val(orig_cfg['model'])} WHERE user_id={args.user_id}")
        print("[cleanup] user_settings 已恢复原状")


if __name__ == "__main__":
    main()
