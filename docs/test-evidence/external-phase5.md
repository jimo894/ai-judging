# 第五阶段验收 · 外部 Agent 接入

2026 年 12 月 29 日（北京时间）在 Windows、Java 25、独立内存 H2、无头 Edge 下验证。端点和 AgentLens 分别监听临时回环端口。测试脚本为本次进程生成临时鉴权值。未连接真实厂商、未使用企业数据，未修改日常数据库。

## 验证结果

使用同一道人工判定题 `external-1`。每个协议保存 v1 后分别发起试问、单题正式批次、单条复测和单案例批量复测。每批预算 1 次，无重试。五个批次各收到一条协议服务的固定文本，每条仅有一次尝试。下表中的 Token 是测试服务提供的合成计数，价格未知，不能推算实际模型成本或速度。

| 接入 | 批次 | 结果 | 成功数 | 总 Token |
| --- | --- | --- | ---: | ---: |
| OPENAI | `run-94e5e8e5-b58` | `result-73fc37f0-b0a` | 1/1 | 9 |
| DIFY_CHAT | `run-516c7969-d1f` | `result-259340d7-72d` | 1/1 | 9 |
| DIFY_WORKFLOW | `run-b805e1b2-348` | `result-97f10c37-87c` | 1/1 | 9 |
| COZE | `run-41ef0cda-ff3` | `result-0e21a4d8-7de` | 1/1 | 9 |
| HTTP | `run-2cae30af-0dd` | `result-f36a6c4a-af6` | 1/1 | 9 |

[批次、结果、复测编号与计量](external-phase5.json) · [脱敏报告](external-phase5-redacted.html) · [Coze 试问](external-phase5-coze.png) · [Dify 窄屏表单](external-phase5-workflow.png)

- 对比前两批，唯一一题尚未人工复核，共同判定 0、不可比 1，改善、退化和维持均为 0。差值为 null，报告显示“暂无可比样本”。报告编号 `report-23d06f01-139`。
- Coze 从进行中进入完成，轮询一次。返回的工具消息被排除。另建批次 `run-3d1633f8-4ec` 在轮询时取消，结果为 CANCELLED 和 USER_CANCELLED。这里只验证平台停止等待，未验证供应商侧停止执行。
- Dify 对话返回测试知识库标识，工作流以 issue 接收问题，从 custom.reply 取回答。v2 修改输入变量后没有继承旧验证，v1 批次仍指向原配置。
- OpenAI 兼容试问遇到 429 后显示连接异常，后续成功试问显示协议测试通过。自建客服试问 DEMO-022 记录了客服程序调用 query_order 的证据。此处模拟订单工具真实运行，生成端使用本机协议服务。
- 自定义 HTTP 映射通过，旧 HTTP 契约另由 JUnit 覆盖。项目开发者能试问，但不能读取获准端点与密钥引用列表。试问、列表和脱敏报告均检查了敏感信息边界。

## 复现

```powershell
.\scripts\build.ps1
node scripts/test-external.mjs external.spec.ts agent-versions.spec.ts agent-connections.spec.ts demo.spec.ts regression.spec.ts prompt-ab.spec.ts customer-service.spec.ts
```

Vue 类型检查、Vite 打包和 Spring Boot 构建通过。JUnit 103 项通过，其中 10 项为新增协议测试。Playwright 11 项通过，5 项因未启用真实千问或未指定历史批次而跳过。新增测试文件另经 TypeScript 严格检查。

[协议测试源码](../../backend/src/test/java/cn/agentlens/ExternalProtocolsTest.java)覆盖五条路径的鉴权失败、限流、响应超时、无回答、缺用量、畸形 JSON、凭据回显和重定向。另测拒答与截断、工作流失败与暂停、Coze 会话标识和终态、危险映射与跨项目授权。浏览器脚本用真实前后端和本机协议服务验证结果持久化及复测路径。脚本退出时关闭本次服务并释放内存库，编号可在上述导出文件核对。

## 未验证范围

未获准外部测试环境，实际服务版本、厂商鉴权范围、网关转发、区域可用性、真实用量和费用均待联调。未运行 Docker/MySQL，已检查 Compose YAML 与变量名。本轮没有重跑本地千问 25 对实验，既有真实生成记录单独见[第四阶段验收](prompt-ab-phase4.md)。
