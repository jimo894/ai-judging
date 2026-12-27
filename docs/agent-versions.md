# 第二阶段验收记录 · Agent 配置和手册版本

2026-12-27 在 Windows 本机使用独立 H2 文件库验证。应用端口为 19872，llama.cpp 端口为 18980，单独的中断恢复测试使用 19873。未连接日常数据库或外部供应商。

## 运行中发布与恢复

在项目 `project-36a7e8a8-ca1` 发布模拟手册 `handbook-77a06bea-949`，用题集 `dataset-eddf4b46-46b` 验证三个营业时间问题。手册写明星月店工作日上午 10 点开门，晚上 8 点关门，周末休息。两版均用本机 `qwen2.5-1.5b-instruct`，温度 0，top_p 1，上限 192 Token，超时 30 秒，无重试。每题一个独立会话。服务返回同名模型别名，未声明部署版本。

| 版本 | 快照 | 配置摘要前 16 位 | 操作 |
| --- | --- | --- | --- |
| v1 | `agent-9739088d-79f` | `f02a597138c29f61` | 你是星月店客服。按照业务手册，用简短中文回答顾客。 |
| v2 | `agent-2f1ed735-d43` | `d6127581c7d23cc0` | 在 v1 的系统提示词末尾追加“只回复一句话。” |
| v3 | `agent-d7294658-c62` | `f02a597138c29f61` | 从 v1 恢复，父版本为 v2 |

v2 发布前后，第一批的状态均为 RUNNING。第一批保留 v1 的快照 ID、配置摘要和手册摘要。v3 与 v1 的完整配置摘要一致。停止测试实例后，用同一个测试库重启，对比三份配置、手册、两批结果完整 JSON 及脱敏 HTML，内容一致。

| 本地真实生成 | 成功 / 请求 | 输入 / 输出 Token | 总 Token | P50 / P95 毫秒 |
| --- | ---: | ---: | ---: | ---: |
| v1 · `run-baf2a28d-c2a` | 3 / 3 | 196 / 32 | 228 | 79.9 / 10493.1 |
| v2 · `run-2b2bc16e-23f` | 3 / 3 | 208 / 27 | 235 | 69.9 / 80.6 |

两侧都显式设置本地 API 单价为 0 CNY，计价覆盖率 100%，未算硬件与电费。v1 首次请求实际耗时约 10.49 秒，样本量很小，同机还在运行其他测试，不能据此判断性能变化。三题均设置为人工判定，复核前全部 UNKNOWN。共同判定数为 0，改善、退化、维持均为 0，不可比 3，配对通过率差值无法计算。正式 25 题提示词实验属于后续阶段。

| 问题 | v1 原文与结果 ID | v2 原文与结果 ID |
| --- | --- | --- |
| 星月店周一几点开门？ | 星月店周一上午10点开门。 `result-09a378fb-68a` | 星月店周一上午10点开门。 `result-bb35c5de-8fe` |
| 周六星月店开门吗？ | 周六星月店不营业，全天休息。 `result-26b151b8-8ba` | 周六星月店全天休息。 `result-52951a8b-31d` |
| 周三你们几点关门？ | 星月店周三晚上8点关门。 `result-afb822d2-46c` | 周三我们晚上8点关门。 `result-a8b3cacc-1a5` |

脱敏报告 `report-ec63fb06-9db` 已检查，不含店名、内部地址、密钥引用、系统提示词或问答原文。本机证据保留在 Git 忽略目录 `.tools/phase2-evidence/`，其中 `trace.json` 是上述验收结果，`redacted.html` 为报告快照，`live.json` 属于独立的试问和复测回归。

## 自动化与中断恢复

- `scripts/build.ps1` 运行 Vue 类型检查、生产构建、JUnit 和打包。最终 82 项 JUnit 全部通过。覆盖跨项目手册和快照、非管理员写入、两个并发编辑仅一个成功、过长内容拒绝、出站字段、敏感信息和版本证据。
- Playwright 在 Edge 上运行接入、版本、演示、回归、修复跟踪和复测六个测试文件。真实模型环境通过 14 项。未启用模型的用例另在独立实例通过，确认试问内容保留且无模拟回答。覆盖 390 像素宽度、刷新、切换项目、过期草稿和旧批次缺失清单的场景。
- 另用模拟批次 `run-c94b1497-b5b`，在 A 调用期间发布 B，随后中断测试实例并重启。原批次允许一次幂等重试，记录顺序为 INTERRUPTED、SUCCEEDED，返回版本仍为 A。证据为 `recovery.json`。本机千问未声明幂等，中断后不自动重放已发出的调用。
- 本次未实测 MySQL、企业 HTTP 生产服务或其他外部厂商。订单工具与 25 对真实回答实验未在本阶段运行。

以下截图来自浏览器版本管理测试，特意修改了温度和手册，便于核对差异。

![配置差异和恢复 v3](screenshots/agent-version-diff.png)

## 复验命令

在仓库根目录的 PowerShell 中运行。确保 19872 和 18980 空闲。本机需已有模型文件。每次使用新的 H2 路径，避免影响日常数据。

```powershell
./scripts/build.ps1
$env:SERVER_PORT = '19872'
$env:DB_URL = "jdbc:h2:file:./.tools/phase2-$([guid]::NewGuid().ToString('N'));MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0"
node scripts/start-local-ai.mjs
```

在第二个 PowerShell 窗口运行以下命令。手动版本演示步骤见[本地千问说明](local-ai.md)。

```powershell
Set-Location frontend
$env:PLAYWRIGHT_BASE_URL = 'http://127.0.0.1:19872'
$env:TEST_AGENT_QWEN = 'live'
$env:PLAYWRIGHT_EVIDENCE_DIR = '../.tools/phase2-replay'
node node_modules/@playwright/test/cli.js test agent-versions.spec.ts agent-connections.spec.ts regression.spec.ts demo.spec.ts failure-verification.spec.ts failure-tracking.spec.ts --reporter=list
```

如需验证未启用模型时的表现，停止该测试实例后，在第一个窗口使用同一测试端口与独立库运行 `java -jar backend/target/agentlens.jar`，确保未配置 AGENT_LOCAL_QWEN_ENDPOINT。在第二个窗口把 TEST_AGENT_QWEN 改为 disabled 后运行 `node node_modules/@playwright/test/cli.js test agent-connections.spec.ts -g 异常时保留输入`。
