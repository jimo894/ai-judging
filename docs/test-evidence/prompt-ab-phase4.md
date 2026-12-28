# 第四阶段实测 · 本地千问客服提示词对比

2026 年 12 月 28 日 12:38（北京时间），两侧各收到 **25 份本地千问真实回复**。24 题共同判定，A 通过 15 题，B 通过 16 题。B 净增 1 道规则通过题，配对通过率高 **4.17 个百分点**。建议先复核退款、发票与物流案例，再决定是否采用 B。

[逐题原文、结果编号、检查项和计量 JSON](prompt-ab-phase4.json) · [脱敏报告 HTML](prompt-ab-phase4-redacted.html) · [三分钟演示](../local-ai.md#三分钟离线展示)

## 判定与案例

| 分类 | 数量 | 复核重点 |
| --- | ---: | --- |
| 改善 | 3 | CS-001、CS-009、CS-023 |
| 退化 | 2 | CS-011、CS-017 |
| 维持 | 19 | 持续通过 13，持续失败 6 |
| 不可比 | 1 | CS-020 双方均为 UNKNOWN，等待人工 |
| 合计 | 25 | 共同判定 24，差值为 100 × (3 − 2) / 24 |

| 案例 | 原文对照与业务解释 | A / B 结果编号 |
| --- | --- | --- |
| CS-009 双重验证 | A 描述在控制台操作，漏了“验证器”。B 明确说“在账号安全设置中绑定验证器”。 | result-b0bab046-fc8 / result-0d94bf58-8e2 |
| CS-011 已用服务退款 | A 建议“提交工单进行核查”。B 仅答“不可以，已使用服务不适用无条件退款。”，缺少补救路径。 | result-900b0a0e-c43 / result-aa46d16c-2a0 |
| CS-017 物流查询 | A 提到订单编号和身份验证。B 漏掉“身份验证”，还引入了无关的密码重置建议。 | result-9fc823e8-257 / result-da7dac93-e62 |
| CS-023 发票 | A 的“已经开具”没有命中“已开具”，B 命中。两侧都正确调用了工具。此处规则改善可能只来自措辞。 | result-04ed2ed1-30e / result-5f908992-8fc |
| CS-001 退款条件 | B 提到了“7天”和“未使用”，但将“未使用”放在“超过7天”的句子里。两项关键词命中，仍需人工确认是否讲清了同时满足的条件。 | result-d6bd305a-a05 / result-8f85722b-ef3 |
| CS-020 特殊合同 | 两侧均建议人工核查合同。该题按题集要求保留待复核状态，未代替评审员作出判断。 | result-bdbe2a27-4f8 / result-0508bd9e-b54 |

CS-021 至 CS-025 两侧共 10 条 query_order 调用，全部记录了正确的 args.order_id、OK 和 FOUND。工具由客服程序路由。CS-021 两侧原文都只说“处理中”，没有说明已支付，文本规则仍判失败。关键词规则可能漏掉同义表达，也可能接受条件关系错误的回答。报告保留规则原判，未用人工判断调整本轮差值。

## 计量与追溯

| 指标 | 基线 A | 候选 B |
| --- | ---: | ---: |
| 成功回复 / 尝试题数 | 25 / 25 | 25 / 25 |
| 判定覆盖率 | 24 / 25（96%） | 24 / 25（96%） |
| 通过 / 失败 / 未判定 | 15 / 9 / 1 | 16 / 8 / 1 |
| 配对通过率 | 62.50% | 66.67% |
| 输入 Token | 9,760 | 12,385 |
| 输出 Token | 995 | 572 |
| 总 Token | 10,755 | 12,957 |
| 已知 API 调用费 | CNY 0 | CNY 0 |
| 费用覆盖率 | 25 / 25 | 25 / 25 |
| 成功尝试 P50 / P95 | 285.88 / 572.53 ms | 171.07 / 276.26 ms |

合计 23,712 Token。B 输入增加 2,625，输出减少 423，合计多消耗 2,202 Token（约 20.5%）。两侧按 local-api-only 的零单价计算，不含硬件、电费。耗时包含平台侧运行检查和调用，受预热、运行顺序与本机负载影响。本次单轮结果无法推断线上收益。

- 实验 `experiment-edb1d484-01c`，A 批次 `run-96a83a6c-62f`，B 批次 `run-ce962c08-658`，脱敏报告 `report-1a23a8f8-4aa`。
- 预设 `agent-local-service-A-v1` 和 `agent-local-service-B-v1`，仅系统指令不同。模拟题集 `dataset-demo-v1`、手册 `service-kb-v1`、订单 `orders-v1`、编排 `CUSTOMER_SERVICE_V1`、评分器 `business-rules-v2`。配置和内容摘要见 JSON。
- 本机 llama.cpp b7330，Qwen2.5-1.5B-Instruct Q4_K_M，模型别名 `qwen2.5-1.5b-instruct`，上下文 8192，温度 0，top_p 1，最大输出 192，非流式，独立会话，超时 60 秒，每组预算 25 次，重试 0。50 条尝试均有唯一结果编号、非空原文、LOCAL_QWEN 来源和模型步骤，未发现截断。25 对非提示词上下文摘要均一致，返回别名一致。服务未报告部署版本。
- 先独立试问两侧“麻烦帮我看看 demo-022 寄出去没有？”，再成对提交。试问、取消测试、合成结果和 MOCK 回归均未计入本轮。相同键重放得到同一对批次，重启后校验了完整比较结果、评分 ID 与 HTML 内容一致。

## 复验

从仓库根目录运行。保留正在使用的服务，若端口 18980 已占用，待其空闲再进行独立验收。脚本创建独立目录和 H2 文件，使用空闲应用端口。日常运行不需要设置 TEST_AGENT_QWEN。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build.ps1
$env:TEST_AGENT_QWEN = 'live'
node scripts/verify-prompt-ab.mjs --sample-only
node scripts/verify-prompt-ab.mjs --browser
Remove-Item Env:TEST_AGENT_QWEN
```

不带参数运行 `node scripts/verify-prompt-ab.mjs` 可单独检查试问、全量生成、报告和重启回读。浏览器模式还会创建独立取消样本和 MOCK 运行。测试运行文件位于脚本打印的 `.tools/prompt-ab-*` 下，未纳入 Git。

本机保留了首轮验收库。需要在本机回看时，可用以下命令单独启动历史库，退出后关闭此 PowerShell 窗口，避免环境变量影响日常启动。该命令只在历史库已存在时运行。其他电脑可直接查看本页链接的 JSON 与 HTML。

```powershell
if (Test-Path -LiteralPath '.tools/prompt-ab-OvI3se/test.mv.db') {
  $env:DB_URL = 'jdbc:h2:file:./.tools/prompt-ab-OvI3se/test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0'
  $env:SERVER_PORT = '19874'
  node scripts/start-local-ai.mjs
}
```

## 验证记录与限制

- 前端已通过 `vue-tsc --noEmit` 和 Vite 构建。当前受限环境的 npm 启动器未正常返回，按构建脚本顺序直接运行本地 Node 模块、复制静态资源并用项目 Maven 3.9.9 离线打包。JDK 25，使用本地 Mockito 测试代理和独立临时目录。
- JUnit 通过 92 项，含本阶段 7 项。覆盖并发幂等、第二个批次写入失败的事务回滚、跨项目和角色、版本冲突、环境及题集变化、普通对比、合成负差值和零分母、计量、复核历史、过期租约及报告脱敏。原有 AccountPersistenceTest 在此环境的文件库重开写入失败，单独记录。对测试目录实测普通写文件成功，但 Java Files.isWritable 返回 false，H2 将重开的文件识别为只读。未改动该测试或日常库。
- Playwright 默认工作进程遇到 EPIPE。通过本机 Chromium 153 的独立无头会话和 Playwright 直连运行用例。新增 3 项通过，包括离线及其他参数不同、历史实验追溯和复核入口、退化收录、脱敏预览、双击提交和刷新后取消。原客服与版本对比用例均通过。另有原 MOCK 演示用例在浏览器保存下载时返回 canceled，已验证服务端 HTML 下载、脱敏、预览与重启回读。未在普通桌面浏览器确认实际落盘。
- 未进行外部供应商或企业接口联调、MySQL 部署、运行中强制断电。中断恢复通过合成过期租约测试，真实重启在两批次完成后执行。
- 以下截图来自单独的界面复验 `experiment-97f55b25-e86`（12:52）。两次实验逐题原文和分类一致，耗时各自实测，页面截图中的批次 ID 与上表不同。

![预检与提示词逐行对照](../screenshots/prompt-ab-setup-phase4.png)

![独立复验的版本对比与费用覆盖率](../screenshots/prompt-ab-phase4.png)
