# 第三阶段实测 · 星云科技自建客服

2026-12-27 19:50 至 19:51（北京时间），使用独立 H2 测试库、端口 19873 和本机 llama.cpp。两个原生批次均完成。此处没有第四阶段的实验 ID。模型真实生成，业务手册、订单与用户身份均为模拟数据。未连接企业系统，未使用模型裁判。

[逐题原文、评分、调用和上下文摘要](local-service-phase3.json) · [当次脱敏 HTML 报告](local-service-phase3-redacted.html)

## 结果

| 指标 | A 基线 | B 候选 |
| --- | --- | --- |
| 批次 | run-60143787-b77 | run-e12a8f4b-203 |
| 配置快照 | agent-local-service-A-v1 | agent-local-service-B-v1 |
| 成功生成 / 尝试 | 25 / 25 | 25 / 25 |
| 通过 / 失败 / 待人工 | 14 / 10 / 1 | 16 / 8 / 1 |
| 判定覆盖率 | 96% | 96% |
| 已判定通过率 | 58.33% | 66.67% |
| 输入 / 输出 Token | 9,760 / 1,043 | 12,385 / 575 |
| 总 Token | 10,803 | 12,960 |
| P50 / P95 耗时 | 274.5 / 576.1 ms | 142.2 / 254.2 ms |
| 已知 API 调用费 / 覆盖率 | 0 元 / 100% | 0 元 / 100% |

共同判定 24 题。改善 4 题，退化 2 题，维持 18 题（持续通过 12、持续失败 6），另有 1 题不可比。配对差值为 100 × (4 − 2) / 24 = **+8.33 个百分点**。B 比 A 多用 2,157 Token。用量取自模型返回，每次尝试只计一次。价格版本 local-api-only，不含硬件和用电。延迟为当次观测值，受输出长度和本机运行情况影响。

报告编号为 report-16883a4e-9fc。上方 JSON 的 rows 按 case_id 排序，每侧有结果 id、output、score、trace 和唯一的 attempts[0]。后者包含来源、请求与返回模型、上下文摘要、用量和完成时间。通过批次 manifest 的 agent_id 可查当时的配置。脱敏 HTML 隐藏问答正文，逐题 JSON 含演示问题及真实输出，仅供开发核对。

## 如何解读差异

- **改善**出现在 CS-001、009、015、023。CS-009 的 B 回答“开通双重验证需要在账号安全设置中绑定验证器。”，补上 A 遗漏的验证器。CS-015 的 A 把发票变更说成了退款处理，B 正确说明核查、作废或红冲后重新申请。
- **退化**出现在 CS-011 和 CS-017。CS-011 的 B 只说“不可以，已使用服务不适用无条件退款。”，漏掉 A 给出的提交工单核查途径。CS-017 的 B 没有说明身份验证，还建议重置密码。
- **关键词误差**会影响统计。CS-001 的 B 虽然出现“7天”和“未使用”，却没有明确把两者作为申请时必须同时满足的条件。CS-023 的 A 说“已经开具”，未命中“已开具”。CS-021 的 A 说“已经支付成功”，未命中“已支付”。保留原始评分，未根据输出修改题库、规则词或人工改判。
- **人工复核**保留 CS-020 的两侧 UNKNOWN。CS-021 到 CS-025 的十次程序查询全部成功，订单号与各题要求一致。工具成功不保证回复正确。CS-025 的 B 把两工作日内回复说成建议在两工作日内关注，仍然命中关键词。
- 额外 14 次浏览器试问及脚本的两次预检均在正式批次外。两侧各七次浏览器试问见 JSON 的 trials。同一订单的两种问法都获得 MOCK-2201。代查同事订单均拒绝披露，TRY-830 未找到，缺号未调用工具。A 在定制协议试问中自行假设服务已使用。B 在缺号试问中只索要身份验证信息，遗漏了订单编号。

## 冻结条件和验证边界

两份原始提示词及六个业务主题见[业务资源目录](../../backend/src/main/resources/customer-service/)。两组均使用 qwen2.5-1.5b-instruct、温度 0、top_p 1、上限 192 Token、非流式、60 秒超时、每题一次、无重试。返回别名一致，服务未明确报告部署版本。两组共用 service-kb-v1、orders-v1 和 CUSTOMER_SERVICE_V1。25 对非提示词上下文摘要全部一致，均无截断。仅使用演示集，样本量小，不能推断线上收益。

demo-data/customer-service-25.jsonl 与后端 demo-cases.jsonl 文件 SHA-256 均为 `af719eb27dba573fc7b9a6e3110cd87f343054f3a90f7f4f8a12f6616b8f1b55`。已发布 dataset-demo-v1 的规范 JSON 摘要为 `babc1c0154f0f912bdf2975a462654679467bf517415c755fdb037532b51c92b`。评分器 business-rules-v2 要求工具成功状态及参数同时匹配。旧版批次仍按 v1 处理。

## 自动化和重启核对

最终全量 JUnit 共 86 项通过，失败、错误、跳过均为 0。Playwright 两种环境合计 10 项通过。

- 运行 scripts/build.ps1 完成 Vue 类型检查、Vite 构建及后端打包。补充复测用例时，平台拒绝了没有通过标准的测试数据。补齐该字段后，使用项目自带 Maven 和离线依赖执行 `-Dtest=LocalQwenIntegrationTest package` 重新打包，再执行全量 `test`。Windows 下使用系统默认临时目录，避免 Mockito 在中文路径加载失败。
- 重启后的 Playwright 在线组 9 项通过，覆盖本机生成、切换项目、版本冲突、单条和批量复测、自建客服证据、人工复核入口及 MOCK 对比。模型未启用用例在端口 19874 的独立内存库单独执行，1 项通过。日常库未参与测试。
- 重启后逐条读取两批次，核对 manifest_hash、50 份原文、评分 ID、上下文摘要和脱敏报告，均一致。附图来自重启后另一次真实试问，试问不会计入 25 题。工具异常、失败状态、错误参数、无权限身份和不完整链路使用 JUnit 注入测试。未测试 MySQL 或真实企业订单后端。

![本地千问试问和模拟订单工具证据](../screenshots/local-service-phase3.png)

## 离线复验

在仓库根目录用 PowerShell 运行。先确保 19873 和 18980 空闲。不要在日常库上运行验收脚本。测试库保存在忽略目录下，换新库时换文件名。

```powershell
.\scripts\build.ps1
$env:SERVER_PORT = '19873'
$env:DB_URL = 'jdbc:h2:file:./.tools/phase3-acceptance/db;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0'
node scripts/start-local-ai.mjs
```

另开终端执行以下命令。脚本会先核对两份配置并各试问一次，随后提交两个普通批次，在 .tools/service-check-时间戳 中保存原始结果。报告和批次每次重新生成。

```powershell
$env:TEST_AGENT_QWEN = 'live'
$env:SERVICE_TEST_PORT = '19873'
node scripts/verify-local-service.mjs
$env:PLAYWRIGHT_BASE_URL = 'http://127.0.0.1:19873'
$env:PLAYWRIGHT_EVIDENCE_DIR = "$PWD\.tools\phase3-evidence"
Set-Location frontend
npm.cmd run test:e2e -- tests/customer-service.spec.ts tests/agent-versions.spec.ts tests/agent-connections.spec.ts tests/demo.spec.ts
```

停止本次启动器并以相同测试库重启。将 SERVICE_RUN_IDS 设为本次两个批次 ID，用英文逗号分隔，重新运行 customer-service.spec.ts 可复验历史证据。普通开发测试无需启用本地模型。
