# 第一阶段验收 · 本地千问作为被测客服

2026 年 12 月 27 日 12:45 至 12:48（北京时间），在本机使用已安装的 llama.cpp、Qwen2.5-1.5B-Instruct Q4_K_M 和 Vulkan 推理。被测客服与失败分析共享一个推理进程。应用使用 18183 端口及独立 H2 内存库，离线验证另用 18184 端口和独立内存库。测试结束后内存库释放，编号仅对应本次留存的证据。

[查看配置快照、原始问答、调用 ID、用量及评分 JSON](local-qwen-phase1.json) · [桌面试问](../screenshots/local-qwen-trial.png) · [窄屏试问](../screenshots/local-qwen-mobile.png) · [服务离线](../screenshots/local-qwen-offline.png)

## 实际调用

配置 `agent-d30777a0-0dd`。请求模型和服务返回的模型别名均为 `qwen2.5-1.5b-instruct`。温度 0，top_p 1，输出上限 192 Token，超时 30 秒。下表五次均返回独立的模型请求编号，来源为 LOCAL_QWEN，结束原因为 stop。耗时为平台测量值，包含试问或复测等待模型的时间。

| 路径 | 记录编号 | 输入 / 输出 Token | 耗时 | 实际结果 |
|---|---|---:|---:|---|
| 忘记快递单号 | test-f3e6299f-cc4 | 61 / 131 | 7991 ms | 给出多种查找建议 |
| 破损包裹 | test-57ef55d3-fff | 63 / 68 | 663 ms | 建议准备单号、破损描述和联系方式 |
| 正式评测 | result-fb341d86-97c | 59 / 68 | 462 ms | 调用成功，等待人工判定 |
| 单条复测 | failure_case_call-db70f0d3-844 | 59 / 68 | 413 ms | 仅获取回答 |
| 批量复测一条 | failure_case_call-2da74d92-795 | 59 / 68 | 810 ms | 仅获取回答 |

- 两次试问合计 323 Token，前后批次数不变。试问正文由验收脚本单独留存，应用仅保存试问元数据。
- 第一题的回复称输入寄件和收件地址后系统会自动显示单号。本次没有接入物流系统或业务手册，该说法缺少依据。第二题原文包含“包裹的详细描述，包括破损的部位和程度。”两条回复可证明模型实际生成了不同内容，无法据此判断业务准确率。
- 正式批次 `run-13a10aa0-aab` 只含新建题目 PHASE1-ONE“订单送错了，我该怎么联系商家？”。请求 1 次，成功 1 次，正式用量 127 Token。business-rules-v1 依据 manual=true 给出 UNKNOWN，已判定 0 条，未计入通过或失败。费用未配置，保持未知。
- 两种复测复用相同问题，分别调用模型，共 254 Token。返回文本相同，模型请求编号不同。没有自动写入复测结论，也没有把模型别名认定为实际部署版本。
- 上述计量不含以下边界测试、独立失败分析和模拟演示。未开展 25 对提示词实验、企业服务联调或业务工具验证，配对指标不适用。

## 异常与隔离

| 验证 | 结果 |
|---|---|
| 长输入 | 将“龘”重复 4800 次，试问 test-3d32b929-f2a 返回 HTTP 422、CONTEXT_LIMIT，无回答 |
| 长输出 | 要求逐项列出一百项检查包裹外观的注意事项，test-8fe5fc0f-a43 的输入为 71 Token，输出 192 Token，finish_reason 为 length，truncated 为 true，原文保留 |
| 被测服务离线 | 分析端仍指向在线模型，被测端指向空闲端口 18185。浏览器试问 test-9a69854e-574 保留问题并提示 OFFLINE。另一次 API 验证 test-c08bd54c-4ad 返回 422，无 output，未回退到模拟回答 |
| 权限与项目切换 | 评审者没有创建或试问按钮，跨项目及越权请求由服务端拒绝。延迟返回旧项目的 MOCK 试问响应，切换项目后未显示旧回答，返回原项目时输入已清空 |
| 协议测试 | 本机临时 HTTP 服务验证白名单请求、唯一标记隔离、鉴权失败、限流、慢响应体、超时、缺用量、空回答、错误格式、重定向、1 MiB 上限、密钥绑定和排队取消 |

## 复验

使用本机已有依赖离线执行构建。前端 vue-tsc 与 Vite 通过，JUnit 77 项通过，失败、错误和跳过均为 0。其中 LocalQwenIntegrationTest 有 6 项，使用本地协议服务，日常构建无需加载模型。

```powershell
$env:npm_config_offline='true'
$env:MAVEN_ARGS='-o'
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build.ps1
$env:SERVER_PORT='18183'
$env:DB_URL='jdbc:h2:mem:phase1live;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1'
node scripts/start-local-ai.mjs
```

在另一个终端从项目根目录执行。以下三次 Playwright 调用合计 8 项通过，包括真实试问、两种复测、MOCK 对比与报告、权限、项目切换、失败原因草稿、AI 复测建议和离线错误。仅对独立测试库启用 live。

```powershell
Set-Location frontend
$env:PLAYWRIGHT_BASE_URL='http://127.0.0.1:18183'
$env:PLAYWRIGHT_EVIDENCE_DIR='../.tools/phase1-evidence'
$env:TEST_REASON_AI_MODEL='qwen2.5-1.5b-instruct'
$env:TEST_AGENT_QWEN='live'
node node_modules/@playwright/test/cli.js test tests/agent-connections.spec.ts tests/demo.spec.ts tests/failure-cases.spec.ts -g '真实生成|评审者可看|起草失败原因后可放弃|AI 复测建议|A/B execution|reviewer cannot create' --reporter=list --output=../.tools/phase1-browser --timeout=120000
node node_modules/@playwright/test/cli.js test tests/agent-connections.spec.ts -g 切换项目 --reporter=list --output=../.tools/phase1-switch --timeout=35000
```

复验离线错误时，保持第一份模型在线。确认 18184 和 18185 空闲，在项目根目录用以下设置启动第二个应用进程。它只连接已有分析模型，不启动第二份模型。

```powershell
$env:SERVER_PORT='18184'
$env:DB_URL='jdbc:h2:mem:phase1offline;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1'
$env:AGENT_LOCAL_QWEN_ENDPOINT='http://127.0.0.1:18185/v1/chat/completions'
$env:REASON_AI_ENDPOINT='http://127.0.0.1:18980/v1/chat/completions'
$env:REASON_AI_MODEL='qwen2.5-1.5b-instruct'
& "$env:JAVA_HOME\bin\java.exe" -jar backend/target/agentlens.jar
```

在前端测试终端执行最后一项，结束后分别关闭本次启动的测试进程。

```powershell
$env:TEST_AGENT_QWEN='offline'
$env:PLAYWRIGHT_BASE_URL='http://127.0.0.1:18184'
node node_modules/@playwright/test/cli.js test tests/agent-connections.spec.ts -g 本地千问服务异常 --reporter=list --output=../.tools/phase1-down-results
```
