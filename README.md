# AgentLens · AI Agent 评测与可观测性平台

依据本目录中的 Demo 开发计划实现的本地演示系统。支持 25 条自建客服问题、HTTP 模拟 Agent A/B、后台评测、人工复核、配对对比、步骤详情和离线报告。

**所有预置业务问题、Agent、故障和价格均为模拟数据，不代表企业实测。** 外部接入已支持 OpenAI 兼容、Dify、Coze 和通用 HTTP。验证使用本机协议服务，尚未完成真实企业或供应商联调。

仓库地址：<https://gitee.com/jimo1/agentlens>（GitHub 镜像：<https://github.com/jimo894/ai-judging>）

## 失败案例竞赛演示

打开 [CS-001 离线回放](docs/test-evidence/CS-001.html)，查看退款条件遗漏从收录到复测验证的过程。现场操作请双击 `start-competition.cmd`，自动彩排请双击 `verify-competition.cmd`。两者使用独立演示库和本机千问。

[三分钟演示手册](docs/竞赛演示-CS-001.md) · [第五步联调验收记录](docs/test-evidence/failure-competition-acceptance.md)

## 本机直接运行

首次使用请阅读 [从 Gitee 克隆并使用 AI 智能体运行项目](docs/从Gitee克隆并使用AI智能体运行项目.md)，包含环境准备、可复制的智能体提示词、启动验证和常见问题处理。

获取源码：

```powershell
git clone https://gitee.com/jimo1/agentlens.git
```

从 Gitee 克隆的仓库包含源码，不包含构建产物；请先按下方“从源码构建”生成 JAR。已打包的提交 ZIP 包含 JAR，可直接启动。

已构建时，双击根目录 `start-demo.cmd`，或执行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/start.ps1
```

浏览器打开 http://127.0.0.1:8080 。需要 Java 21 及以上；当前环境使用 Java 25 验证。首次启动自动创建本地 H2 数据库、问题集、两个 Agent 配置和项目账号。关闭窗口或按 Ctrl+C 停止，数据保存在 `data/`。

| 账号 | 角色 | 演示密码 |
|---|---|---|
| admin | 管理员，可管理配置、执行和复核 | Demo2026! |
| developer | 开发者，可运行评测、接收 trace | Demo2026! |
| reviewer | 评审者，可管理数据集、复核评分 | Demo2026! |
| outsider | 另一隔离项目的查看者 | Demo2026! |

默认仅监听本机地址。浏览器支持开放注册、会话登录、退出和修改密码，刷新页面会自动恢复有效登录。新账号默认没有项目权限，可以创建自己的项目，或由项目管理员添加为成员。`admin` 还可在“账号管理”中创建普通账号；项目管理员与平台管理员是独立权限。

账号及密码哈希保存在原有数据库中；浏览器使用 HttpOnly 会话 Cookie，不保存明文密码。会话无请求 12 小时后过期；退出撤销当前会话，改密使所有浏览器会话失效。服务进程重启后需重新登录，账号和项目数据保留。Cookie 写操作包含 CSRF 校验，原有命令行 HTTP Basic 接口仍兼容。连续 5 次错误密码后，账号登录锁定 15 分钟。

`DEMO_PASSWORD` 只用于首次创建缺失的演示账号，不会在重启时覆盖已修改的密码。通过 HTTPS 部署时设置 `SESSION_COOKIE_SECURE=true`。详细操作与验收记录见 [账号与项目管理说明](docs/账号与项目管理说明.md)。


## 本地千问试问

构建后用 `start-local-ai.cmd` 启动。以项目管理员身份进入「Agent 接入中心 → 添加配置」，选择「本地千问」和 `qwen2.5-1.5b-instruct`，填写名称并保存。在弹出的试问框输入任意问题，点击「发送试问」。开发者可用已保存的配置试问。检查服务状态不会生成回答。

本地千问与失败分析共用一个 llama.cpp 进程，各自构造请求。试问用量独立记录。新建评测、单条和批量复测都能选择同一配置。本地千问支持系统提示词、解码参数和已发布业务手册的全文注入。概览中的「运行 A/B 演示」仍使用模拟 Agent。

在演示项目以管理员进入「Agent 接入中心」，点击「创建本地客服 A/B」。两个版本使用相同的本地千问、模拟手册和只读订单，系统提示词不同。试问“帮我看下 demo-022 寄出了没？”，展开程序链路，核对 query_order 的单号、执行状态与上下文摘要。「添加配置」也可单独选择「自建客服 Agent」并指定项目手册。详见[离线步骤](docs/local-ai.md#自建客服与只读订单)和[第三阶段实测](docs/test-evidence/local-service-phase3.md)。

[本机启动与排错](docs/local-ai.md) · [接入契约](contracts/API与数据契约.md) · [第一阶段实测记录](docs/test-evidence/local-qwen-phase1.md)

## 本地千问 · 提示词对比

通过 `start-local-ai.cmd` 启动，在演示项目的「项目概览」进入「本地千问 · 提示词对比」。首次由管理员点击「准备预设客服 A/B」。展开逐行差异，确认模型就绪后，管理员或开发者点击「运行提示词对比」。同一组 25 题，每侧各生成一次。运行时可分别取消，刷新可恢复进度。有其他配置差异时，只提供普通版本对比。

在历史实验中选择「查看逐题对比」，筛选退化或持续失败，点击「并排对照」查看双方回答、规则、订单证据和当时的配置。CS-020 留给人工复核。模型为本地真实推理，手册和订单均为模拟数据。原「运行 A/B 演示」使用 MOCK，指标独立。

[第四阶段实测与案例](docs/test-evidence/prompt-ab-phase4.md) · [脱敏 HTML 报告](docs/test-evidence/prompt-ab-phase4-redacted.html) · [三分钟离线展示](docs/local-ai.md#三分钟离线展示)

## 上线验收与风险判定

在「版本对比」里选基线 A 和候选 B，点击「预览验收」。管理员和开发者可保存结论。项目成员可从「验收历史」查看当时的回答和评分。点击规则旁的案例编号并排查看证据，管理员或评审者可打开当前结果复核。改判后请重新预览和保存，历史快照不变。

管理员可直接进入「版本对比 → 上线验收 → 管理策略」，先选已发布题集，再从标准、严格、客服、成本敏感或性能敏感示例新建草稿。配置全局门槛、P0/P1 必测范围、P2/P3 普通题及可选的业务组门槛。首次配置不用选择批次。填写变更理由、保存草稿后，可用两个已完成的可比批次「对比试算」。试算复用已有评分，不调用模型，也不写验收历史。

「发布版本」冻结配置，「设为默认」才会切换同项目相同题集内容的正式验收标准。开发者与评审、查看角色可从「策略版本」查阅生效版、历史版及其差异。管理员可以把任一发布版恢复为新草稿，或复制为独立策略。重新启用历史版也需要显式选择。评分或绑定变化后请重新预览。历史记录分别标明评分和策略是否更新。

未启用项目策略时保留 `demo-v1`。只有演示项目内与预置客服题集内容相同的发布版本命中内置必测题。其他题集在管理员配置并启用必测范围前不能自动通过。保存验收结论不会部署 Agent。

[策略操作与第二阶段回归](docs/test-evidence/release-gates-phase2.md) · [四种结论与第一阶段离线回放](docs/test-evidence/release-gates-phase1.md) · [接口与计算口径](contracts/API与数据契约.md#上线验收)

## 外部 Agent 接入

项目管理员在「Agent 接入中心」选择接入方式。OpenAI 兼容模型可单独使用，也可作为自建客服底层模型。Dify 分为对话和工作流，Coze 按区域选择服务。保存后可单条试问，再从「新建评测」选择快照，在批次明细核对回答、用量和尝试记录。失败案例沿用单条和批量复测。

- [授权绑定、请求示例和官方协议](contracts/API与数据契约.md#外部接入协议)
- [本机离线验证与故障排查](docs/local-ai.md#离线验证外部接入)
- [第五阶段验证记录](docs/test-evidence/external-phase5.md)

## 配置和手册版本

1. 项目管理员在「Agent 接入中心 → 业务手册」录入文本或导入 UTF-8 文件，核对预览后发布。复制修订会产生新的手册 ID。
2. 在「添加配置」选择本地千问和手册版本，保存后试问。在卡片上选择「发布新版本」调整参数，填写变更说明。HTTP 支持登记外部知识库来源及工具版本。
3. 进入「版本历史」，选择查看版本和对比基准。管理员可查看完整差异、复制为独立 Agent，或把旧配置恢复为新快照。开发者可试问指定版本。并发提交冲突时，页面保留当前草稿。
4. 新建批次时选择具体版本。批次详情底部可查运行清单，管理员可直接打开该批次的完整配置。已发布手册和历史批次不会随新版改变。

详见[本机验收记录](docs/agent-versions.md)和[接口契约](contracts/API与数据契约.md)。

## 最小失败案例库

双击 `start-local-ai.cmd` 使用本地千问起草失败原因、辅助判断复测结果，人工审核后再保存。详见[本地 AI 使用说明与操作截图](docs/local-ai.md)。

左侧「失败案例库」支持手动新增、查看列表、查看详情，以及修改失败原因和人工确认的参考答案。数据通过 Spring Boot 接口写入本地数据库，按项目隔离。操作与接口说明见 [最小失败案例库](docs/最小失败案例库.md)。

## 推荐演示流程

1. 使用 admin 登录，项目概览点击“运行 A/B 演示”。
2. 等待两个批次完成，打开批次查看 25 条案例及异常。
3. 进入“版本对比”，选择基线 A 和候选 B，点击“开始对比”。
4. 初始规则评分预期：改善 6 条、退化 1 条、维持 15 条、不可比 3 条；共同判定 22 条。通过率差值按配对样本计算，约 +22.7 个百分点。人工改判后这些数字会变化。
5. 筛选退化，打开 CS-007 的 B 详情，查看回答缺少业务要点与模拟步骤。
6. 可输入业务理由人工复核；所有修订追加保存。
7. 进入“验收报告”，选择内部完整或脱敏演示，生成、预览并下载 HTML。

完整操作脚本见 `docs/演示与验收指南.md`。

## 从源码构建

需要 Node.js 22.12+ 或 24、Java 21+、Maven 3.9.9。当前目录 `.tools/apache-maven-3.9.9` 已下载时，脚本自动使用；否则使用 PATH 中的 `mvn.cmd`。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build.ps1
```

脚本构建前端、复制静态页面进后端资源、运行 Java 测试并生成 `backend/target/agentlens.jar`。依赖首次下载需要网络。前端独立开发：在 `frontend/` 执行 `npm ci`、`npm run dev`，通过 5173 端口访问，API 代理到 8080。

按下载偏好，npm 默认使用 npmmirror，Maven 默认使用阿里云公共仓库，配置仅作用于本项目，不修改全局配置。依赖仍使用锁定版本与原完整性校验。Docker Hub 镜像加速应使用你所在环境已验证的加速服务，不预设不可靠的公共代理。镜像故障时，可临时用 `npm ci --registry=https://registry.npmjs.org`，或 Maven 省略 `-s deployment/maven-settings.xml` 回退官方仓库。

## Docker + MySQL

```powershell
Copy-Item deployment/.env.example deployment/.env
# 编辑 deployment/.env，填写数据库及登录密码
docker compose --env-file deployment/.env -f deployment/compose.yml up -d --build
```

浏览器同样访问 http://127.0.0.1:8080 。包含 MySQL 8.4、Spring Boot 和 Nginx。容器内以非 root 用户运行 Java；MySQL 使用具名卷持久化。首次初始化 schema 由 `schema.sql` 完成。

**本机没有 Docker/MySQL，因此该部署路径提供配置但未在当前机器实测。** 不将它列为已通过的验收项。

## 项目结构

```text
backend/       Spring Boot API、权限、规则、Worker、报告、JUnit 测试
frontend/      Vue3 + TypeScript 页面、Playwright 浏览器测试
contracts/     HTTP 接口与数据格式说明
demo-data/     25 条明确标注的模拟问题
deployment/    Dockerfile、Compose、Nginx、环境变量示例
scripts/       构建、启动、备份、样本生成与打包
docs/          操作、设计取舍、验证结果、截图与示例报告
```

## 实现范围与边界

- P0 主流程已实现：项目角色、JSONL 导入与发布、HTTP 接入、批次运行与取消、规则及人工评分、版本对比、观测详情、报告快照。
- 采用 Spring JDBC 的持久化文档快照表，兼容本地 H2 和 MySQL SQL；相比原计划的 MyBatis-Plus 规范化实体表，优先简化了首轮存储层。运行、结果、审核与审计仍持久化，记录此变更见架构说明。
- 仅支持单应用实例和 2 个并发执行槽位。应用锁配合数据库事务协调任务；不支持多 Worker 实例抢占，不应复制部署实例。
- 人工判定按历史追加；导出的 HTML 与所引用评分 ID 固定保存。没有提供原始结果修改或删除 API。
- 外部接口限定于获准的固定 IPv4 或固定出口网关。企业 HTTP 支持受限 JSON 字段映射。密钥按项目和目标服务在服务端解析。
- 不支持节点 SDK、定时回归、模型 judge、多模态、多企业 SaaS，以及邮箱找回密码、SSO 等完整账号生命周期功能。
- 当前只支持规则要求文本要点/禁止内容/精确值、人工审核、必需工具及参数。未实现语义忠实度自动判断、复杂工具顺序或 JSON Schema 评分器。
- 未执行 10 万 trace 性能测试；不可将这个 Demo 视为已完成企业生产验收。

详细验证状态见 `docs/测试与交付记录.md`。
