# API 与数据契约 v0.1

所有业务 API 以 `/api/v1` 开头，同源调用，使用 HTTP Basic；角色按目标项目判断。错误为 `{code,message,details?,request_id?}`。401 未登录，403 无权限，404 不存在，409 状态/幂等冲突，422 不可比较或连接失败。

## 平台 API

| 方法 / 路径 | 输入 | 返回与权限 |
|---|---|---|
| GET /health | 无 | 健康状态，公开 |
| GET /me | 无 | 当前账号、可访问项目及项目成员映射 |
| GET /projects | 无 | 当前成员所在项目 |
| POST /projects | name | 新项目，创建者为管理员 |
| POST /projects/{id}/members | username, role | 管理员设置预置账号的项目角色 |
| GET /datasets?project_id=… | 项目 | 数据集与案例 |
| POST /datasets/import | project_id,name,jsonl,source? | 草稿；管理员/开发者/评审者；错误含行号 |
| POST /datasets/{id}/publish | 无 | 发布并固定 content_hash |
| GET /agents?project_id=… | 项目 | 项目成员可读的全部快照摘要，按 series_id 分组、version 排序 |
| GET /agents/{id} | 具体快照 ID | 管理员读取完整配置，含授权引用，不返回密钥值 |
| GET /handbooks?project_id=… | 项目 | 管理员读取手册摘要列表 |
| GET /handbooks/{id} | 手册快照 ID | 管理员读取已发布原文 |
| POST /handbooks | project_id,name,content,parent_id? | 管理员发布新手册或修订版 |
| POST /agents | 见下方配置 | 管理员创建不可覆盖的新快照 |
| GET /agents/{id}/health | 无 | 本地千问健康检查，管理员或开发者，不触发生成 |
| POST /agents/{id}/test | 无请求体或仅 input | 管理员或开发者，实际调用一次，返回回答和计量 |
| GET /runs?project_id=… | 项目 | 批次列表和后端计算指标 |
| POST /runs | project_id,dataset_id,agent_id,name?,max_requests,max_retries? | 202；管理员/开发者；必须有 Idempotency-Key 请求头 |
| GET /runs/{id} | 无 | manifest、状态、指标和案例结果 |
| POST /runs/{id}/cancel | 无 | 请求取消；已完成结果保留 |
| GET /results/{id} | 无 | 结果、attempts、评分与修订历史、trace |
| POST /results/{id}/reviews | verdict:PASS/FAIL/UNKNOWN, reason | 管理员/评审者；仅成功取得回答的案例 |
| GET /comparisons?baseline_run_id=…&candidate_run_id=… | 两个运行 ID | 可比性检查、配对差值与各个案例 |
| POST /traces/batch | result_id,steps | 管理员/开发者；逐条接收、去重或冲突拒绝 |
| POST /reports | baseline_run_id,candidate_run_id,mode:redacted/internal | 固定快照，返回报告元信息 |
| GET /reports?project_id=… | 项目 | 历史报告清单 |
| GET /reports/{id}/html | 无 | 可离线使用的单文件 HTML，项目鉴权 |
| GET /audit?project_id=… | 项目 | 仅管理员可读的操作审计 |

首版列表无分页，针对 20–100 条演示规模；大规模应用需要分页和标准索引。已发布内容没有覆盖更新 API。

## 数据集 JSONL

每行一个 JSON 对象；最多 1000 条，接口限制 500000 字符，前端限制上传 500 KB。

```json
{"case_id":"ORDER-001","input":"查询订单 A001","reference":"订单已支付","checks":{"contains":["已支付"],"tool":"query_order","tool_args":{"order_id":"A001"}},"evidence":["经授权业务手册 §1"],"tags":["工具查询"]}
```

case_id、input 必填；checks 可使用 contains/not_contains 字符串数组、equals 精确文本、manual 布尔值、tool 必需工具名、tool_args 参数对象。缺规则或 manual=true 默认 UNKNOWN。工具规则要求完整 trace。

## Agent 配置

```json
{"project_id":"project-demo","name":"企业客服 v1","adapter":"HTTP","endpoint":"http://10.0.0.8:9000/agent","secret_ref":"AGENT_SECRET_CUSTOMER","timeout_seconds":30,"idempotent":false,"capability":"black_box","input_price":null,"output_price":null,"price_version":"unknown"}
```

adapter 支持 LOCAL_QWEN、HTTP 和 MOCK。MOCK 的 variant 为 A/B。各类型可设 input_price、output_price（非负，每百万 Token，未知省略或 null）、currency（默认 CNY，也接受 USD、EUR）和 price_version。单侧价格或用量缺失时不计算该次费用。HTTP 来源必须加入服务器精确 origin 允许列表，只支持固定 IPv4，服务不跟随重定向。

使用 secret_ref 的 HTTP 配置还需在服务端 `AGENT_HTTP_BINDINGS` 中设置 JSON 数组，例如 `[{"project_id":"project-demo","endpoint":"http://10.0.0.8:9000/agent","secret_ref":"AGENT_SECRET_CUSTOMER"}]`。引用须匹配 `AGENT_SECRET_[A-Z0-9_]+`，实际值只从服务端环境读取。创建和每次调用均匹配项目与完整目标 URL。已有带密钥配置请补齐绑定，未绑定或缺少密钥时拒绝调用。无密钥配置无需绑定。

### 本地千问与单条试问

管理员通过 POST /agents 创建本机快照。最小示例如下。所有适配器超时可省略，范围 1 至 60 秒。

```json
{"project_id":"project-demo","name":"单轮客服","adapter":"LOCAL_QWEN","model":"qwen2.5-1.5b-instruct","timeout_seconds":30}
```

本地模型的连接由服务端单独指定，默认关闭。每次 POST 仅发送 model、messages、temperature、top_p、max_tokens、stream=false。默认温度 0（允许 0 至 2）、top_p 1（大于 0 且不超过 1）、输出上限 192（正整数）。可传 system_prompt 和本项目已发布的 knowledge_id，禁止指定 endpoint、secret_ref、工具或手册正文。messages 包含系统指令及可选手册全文组成的一条 system 消息、当前输入组成的一条 user 消息。按 UTF-8 字节数加模板预留 128 和输出上限校验 8192 的总预算，超限报 CONTEXT_LIMIT。解析 choices[0].message.content，不生成推测的 trace，trace_complete=false。

试问 POST /agents/{id}/test 接受 `{"input":"我想查快递，但记不得单号了。"}`，限非空文本，最多 10000 字符。无请求体沿用「连接测试」。保留 ok、duration_ms、has_trace、has_usage、source，增加 output、request_id、purpose 和 usage。来源为 LOCAL_QWEN、SIMULATED 或 EXTERNAL。聊天响应还包括 requested_model、returned_model、provider_request_id、finish_reason、truncated。length 时保留部分原文并显示截断。模型别名不写入 actual_version。

usage 映射 input_tokens、output_tokens、total_tokens，未报告的字段保持未知。仅在输入和输出均已知时可推导总量。试问元数据写入独立 agent_test 文档，purpose=CONNECTION_TEST，不计入评测 EVALUATION 或复测 RETEST。健康检查成功时返回 `{"ok":true,"status":"READY","generated":false}`。

试问失败仍为 HTTP 422 和 code=CONNECTION_FAILED，message 给出排查建议，error_code 细分 LOCAL_DISABLED、OFFLINE、AUTH_FAILED、RATE_LIMITED、BUSY、TIMEOUT、CONTEXT_LIMIT、EMPTY_OUTPUT、INVALID_RESPONSE、RESPONSE_TOO_LARGE 等。通用 HTTP 保留 HTTP_状态码。响应不含原始上游错误体，失败不提供模拟回答。

### 配置快照与业务手册

- POST /agents 首次创建返回 version=1、series_id=id，后续提交完整可编辑配置，附 parent_id（当前最新快照 ID）和 change_note（1 至 500 字）。不可传入服务端管理的 id、config_hash、创建人等字段。复制时附 copied_from_id，省略 parent_id，建立独立系列。
- 恢复时仅传 project_id、parent_id、restore_from_id 和 change_note。恢复来源须是同系列更早版本。新版本的 parent_id 指向恢复前最新版本，保留来源的 config_hash。旧配置按原 ID 独立视作 v1，不写回数据库。
- POST /handbooks 直接发布预览内容。文本非空且最多 10000 字符，同时受上下文预算限制。修订时附原手册最新 ID 作为 parent_id。摘要 content_hash 按平台统一的规范 JSON 字符串 SHA-256 计算，保存时不裁剪正文。手册与配置均为追加写，父版本过期返回 409 VERSION_CONFLICT。跨项目关联返回 403。
- 通用 HTTP 接受 capability、idempotent、endpoint、secret_ref。外部知识库登记需同时传 knowledge_version、knowledge_source，可选 tool_version。这些字段仅记录外部声明。HTTP 禁传本地提示词和解码参数，MOCK 仅接受公共字段及 variant。
- 清单按 agent_id 引用不可变文档。agent_version 是平台系列序号，prompt_version 和 prompt_hash 是系统指令摘要，knowledge_version 指向本地手册快照或外部声明。knowledge_hash 为本地手册内容摘要。清单同时固定模型、解码参数、超时、重试、计费、题集摘要和评分器版本。执行及中断恢复均按原 ID 加载，密钥在每次调用时按绑定解析。
- 本地响应仅将明确报告的 deployment_version 识别为部署版本，HTTP 沿用 agent_version 或 model_version。请求模型、返回别名和配置哈希不能验证修复。未报告的实际版本保持未知。列表、审计与清单不包含连接地址、密钥引用、提示词或手册正文。脱敏报告另隐藏名称、自由填写的价格版本与外部版本以及问答原文。

## 平台发给企业 Agent 的请求

```json
{"request_id":"result-唯一ID","case_id":"ORDER-001","input":"查询订单 A001","session_id":"result-唯一ID","context":{}}
```

POST JSON，`Idempotency-Key` 等于 request_id，同逻辑案例重试时保持不变。可选 Bearer 凭据从 secret_ref 取得。不同 case 独立会话。当前未批准任何企业上下文字段，context 固定为空对象，禁止透传嵌套数据。只有 MOCK 专用路径可接收 demo_case。首版不实现流式响应。

## 企业 Agent 返回

```json
{
  "output":"订单已支付",
  "usage":{"input_tokens":120,"output_tokens":30},
  "trace_complete":true,
  "trace":[
    {"span_id":"root","parent_span_id":null,"type":"agent","name":"客服Agent","duration_ms":800,"status":"OK"},
    {"span_id":"tool-1","parent_span_id":"root","type":"tool","name":"query_order","duration_ms":50,"status":"OK","args":{"order_id":"A001"}}
  ]
}
```

output 文本必填；usage、trace 可缺省。usage 缺失则费用未知；trace_complete 缺失默认 false。总耗时由平台单调时钟测量，不以各步骤耗时相加。响应体最大 1 MiB。步骤类型为 agent/model/retrieval/tool，不采集隐藏思维链。trace 来源和字段真实性由接入方负责；报告不会把黑盒推断当作内部证据。

HTTP 429/5xx 和连接超时可在明确幂等且有预算的情况下最多额外重试一次；4xx、业务失败与评分争议不自动重试。

## 指标和状态

评分结果为 `{id,state,passed,reason,evaluator_version,source,created_at}`。人工修订附 reviewer、supersedes_id。UNKNOWN/ERROR/PENDING 的 passed 为 null，不能与 false 混用。

比较 rows 每项含 case_id、change、reason、baseline、candidate；change 为 IMPROVED、REGRESSED、UNCHANGED、INCOMPARABLE。delta 是配对通过率差值，前端以百分点展示。指标全部由后端生成，页面和报告共用。
