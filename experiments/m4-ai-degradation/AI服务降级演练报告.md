# M4-3 AI 服务降级与恢复演练报告

- 执行时间：2026-12-28 13:41:18
- 测试账号：`13700000001`（`user_id=3`）
- AI 配置方式：通过 TiDB `user_settings` 表为用户配置 OpenAI 兼容接口地址（`chatForUser` 优先读取用户级 `api_key/api_url`）。
- 故障注入方式：**直接终止 Mock LLM 服务进程**（模拟真实 AI 服务宕机导致 TCP 连接拒绝），不修改后端业务代码。
- 后端行为：接口层保持 HTTP 200 与正常 JSON 结构返回，内部自动回退本地离线规则模板（`OFFLINE_RULE`），并将结果作为**新版本追加写入 MongoDB**，绝不覆盖历史版本。

## 1. 三阶段实测结果汇总

| 阶段 | 模拟场景 | 规划返回码/耗时 | 规划最新 mode | 规划版本数 | 简历返回码/耗时 | 简历最新 mode | 简历版本数 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| A_normal_llm | Mock LLM 服务正常可达，验证真实 HTTP 推理链路（预期 mode=LLM） | 200 / 232.5ms | `LLM` | 7 | 200 / 2004.6ms | `LLM` | 3 |
| B_degrade_offline | 停止 Mock LLM 进程（AI API 不可达/连接拒绝），验证离线模板降级与历史版本保留（预期 mode=OFFLINE_RULE） | 200 / 6267.0ms | `OFFLINE_RULE` | 8 | 200 / 7071.9ms | `OFFLINE_RULE` | 4 |
| C_recover_llm | 重启 Mock LLM 服务，验证 AI 调用恢复且降级版本与正常版本全部保留（预期 mode=LLM） | 200 / 97.9ms | `LLM` | 9 | 200 / 916.7ms | `LLM` | 5 |

## 2. 核心验证结论

- **自动降级有效性**：AI 服务不可达时，规划模式由 `LLM` 自动切换为 `OFFLINE_RULE`，简历模式由 `LLM` 切换为 `OFFLINE_RULE`，业务接口仍正常返回。
- **恢复能力**：Mock 服务重启后，规划与简历均恢复 `LLM` 模式。
- **版本完整保留**：规划版本数 `7 → 8 → 9`，简历版本数 `3 → 4 → 5`，每次生成均新增版本且历史版本零丢失。
- **综合判定**：✅ 全部符合预期

## 3. 版本演进明细（新→旧排序）

- **A_normal_llm**：规划 `[(7, 'LLM'), (6, 'OFFLINE_RULE'), (5, 'OFFLINE_RULE'), (4, 'OFFLINE_RULE'), (3, 'OFFLINE_RULE'), (2, 'OFFLINE_RULE'), (1, 'OFFLINE_RULE')]`；简历 `[(3, 'LLM'), (2, 'OFFLINE_RULE'), (1, 'OFFLINE_RULE')]`
- **B_degrade_offline**：规划 `[(8, 'OFFLINE_RULE'), (7, 'LLM'), (6, 'OFFLINE_RULE'), (5, 'OFFLINE_RULE'), (4, 'OFFLINE_RULE'), (3, 'OFFLINE_RULE'), (2, 'OFFLINE_RULE'), (1, 'OFFLINE_RULE')]`；简历 `[(4, 'OFFLINE_RULE'), (3, 'LLM'), (2, 'OFFLINE_RULE'), (1, 'OFFLINE_RULE')]`
- **C_recover_llm**：规划 `[(9, 'LLM'), (8, 'OFFLINE_RULE'), (7, 'LLM'), (6, 'OFFLINE_RULE'), (5, 'OFFLINE_RULE'), (4, 'OFFLINE_RULE'), (3, 'OFFLINE_RULE'), (2, 'OFFLINE_RULE'), (1, 'OFFLINE_RULE')]`；简历 `[(5, 'LLM'), (4, 'OFFLINE_RULE'), (3, 'LLM'), (2, 'OFFLINE_RULE'), (1, 'OFFLINE_RULE')]`

原始接口响应、各阶段 `/versions` 快照、MongoDB 落盘文档 `mode` 核对及 `user_settings` 备份见 `raw/` 目录。
