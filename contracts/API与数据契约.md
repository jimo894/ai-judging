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
| GET /agent-endpoints?project_id=… | 项目 | 项目管理员查看获准厂商服务地址、区域及密钥引用 |
| GET /agents/{id} | 具体快照 ID | 管理员读取完整配置，含授权引用，不返回密钥值 |
| GET /handbooks?project_id=… | 项目 | 管理员读取手册摘要列表 |
| GET /handbooks/{id} | 手册快照 ID | 管理员读取已发布原文 |
| POST /handbooks | project_id,name,content,parent_id? | 管理员发布新手册或修订版 |
| POST /agents | 见下方配置 | 管理员创建不可覆盖的新快照 |
| POST /agents/local-service-pair | 仅 project_id=project-demo | 演示项目管理员创建或取回同一组 A、B 快照摘要、knowledge_id 和 dataset_id |
| GET /agents/{id}/health | 无 | 本地千问健康检查，管理员或开发者，不触发生成 |
| POST /agents/{id}/test | 无请求体或仅 input | 管理员或开发者，实际调用一次，返回回答和计量 |
| POST /experiments/prompt-ab/preview | project_id、dataset_id、baseline_agent_id、candidate_agent_id | 演示项目管理员或开发者，预检条件和本机状态，不生成 |
| POST /experiments/prompt-ab | 同预检，必传 Idempotency-Key | 202，原子创建提示词实验和两个原生批次 |
| POST /experiments/version-ab | 同预检，必传 Idempotency-Key | 202，显式选择普通对比，保留差异和配对关系 |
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

## 上线验收

沿用 `/api/v1` 前缀和项目成员权限。浏览器会话写请求从 `GET /auth/csrf` 取得令牌，按返回的 `header_name` 传递。

| 方法和路径 | 输入 | 权限与响应 |
|---|---|---|
| POST /release-gates/preview | JSON 包含 `baseline_run_id`、`candidate_run_id` | ADMIN、DEVELOPER。只读，返回快照内容和 `preview_token` |
| POST /release-gates | 两个批次 ID、`preview_token`，请求头 `Idempotency-Key` 为 1 到 100 个字符 | ADMIN、DEVELOPER。重新计算后事务保存，返回快照、`id`、`actor`、`created_at` 和 `updated`，写入 RELEASE_GATE_SAVED 审计 |
| GET /release-gates?project_id=… | 项目 ID | 全体项目成员，按新到旧返回摘要数组 |
| GET /release-gates/{id} | 记录 ID | 全体项目成员，返回保存时的证据和读取时的 `updated` |

同一项目、操作者、幂等键和请求体重试返回同一记录。键冲突返回 409 IDEMPOTENCY_CONFLICT。预览后发生改判返回 409 PREVIEW_STALE，请重新预览并换新键。已保存记录的评分 ID 集合变化时 `updated=true`，原判定不随之变更。仅接收同项目、不同 ID、同发布题集内容哈希和同评分版本的 COMPLETED 或 COMPLETED_WITH_ERRORS 批次。运行中、取消返回 409，版本不一致返回 422。执行异常使用 HTTP 错误，不能当作验收结论。

服务端从发布题集逐题核对两侧结果，不采用客户端指标。返回的 `baseline` 和 `candidate` 含批次及配置清单，`dataset` 是冻结题集，`rows` 记录逐题回答、评分 ID、来源、依据、历史和告警。重复记录单列，排除出有效配对。`summary` 和 `original` 分别按验收时和首次评分计算各自的共同判定数、A/B 通过数与比率、改善、退化、持续失败、不可比和差值。`tags` 按原业务标签统计，一个编号在每个标签内至多一次，全局也只计一次。

`decision` 优先级为 BLOCK > INSUFFICIENT_DATA > REVIEW > PASS。每项 `rules[]` 返回 `id/name/actual/operator/threshold/unit/numerator/denominator/status/reason/case_ids/action`。ratio 使用 0 到 1 的比率表示百分数，增幅可正可负，`delta_pp` 使用百分点。判定前不对数值舍入。以下为未配置项目默认策略时的 `policy.version=demo-v1` 行为。

- 有效配对须至少 20 对且覆盖完整发布题集的 95%。两项任一不足时只展示配对通过率和变化的观察值。样本充足时，候选配对通过率低于 90% 或差值低于 −2 个百分点阻断。普通退化超过 2 题复核。
- 候选成功调用题数 / 已尝试题数低于 99% 阻断。调用量不足 20 题时该项只提示数据不足。失败调用不计业务失败。未尝试题数单列。任一侧未执行完整题集、关键题未判定或缺少必要证据均不得自动通过。
- 演示项目且内容哈希与内置客服集一致时，CS-016、CS-017、CS-018 分别检查隐私、身份核验、密码保护。其他情况缺少必测范围。候选关键题人工确认失败即阻断，含持续失败和小样本。关键词失败保留规则原判并要求复核。业务上下文或模型不一致提醒复核。
- P95 取成功评测尝试耗时，增幅超过 20% 复核。平均费用为同币种完整费用总和除以全部 EVALUATION 尝试次数，含失败和重试，增幅超过 15% 复核。只比较可用数据，两侧 `value` 和 `unit` 单列。零基线、缺失、非有限或跨币种时增幅为 null，INFO 说明原因。本地零 API 费用不含设备、用电等成本。

### 评测可信度与多轮实验

单轮预览、保存、详情及草稿试算的两侧增加可选 `statistics`。旧快照缺少此字段时原样读取。新增的 `rows[].baseline_valid/candidate_valid` 给出各侧核验结果。仍按第二阶段的完整性、最终评分和策略规则计算 `decision`。

- `version=paired-v1`。表 `table` 的 BOTH_PASS、REGRESSED、IMPROVED、BOTH_FAIL 是四组互斥的题号数组。排除项 `excluded[]` 附 case_id、reason。令 n 为有效题数、b 为改善数、c 为退化数。net=b−c，delta_pp=100×net/n。n 为零时 delta_pp、p_value 和区间端点为 null。
- `method=mcnemar-exact-two-sided`。p_value=min(1, 2×P[Binomial(b+c, 0.5) ≤ min(b,c)])。无变动且有配对时取 1。thresholds 保存 min_pairs、coverage 和 alpha=0.05。无有效对、样本不足、覆盖率不达标或完整性异常优先返回 INSUFFICIENT_DATA。其次判 NO_OBSERVED_CHANGE。其余仅在 p<0.05 时按方向返回 IMPROVEMENT 或 REGRESSION，否则为 INCONCLUSIVE。p 值不表示两版相同的概率。
- `interval` 按整对差值重采样。初始和为 0，迭代 n 次，每步以 c/n、(n−b−c)/n、b/n 向 −1、0、+1 移动。取累计概率首次达到 0.025 和 0.975 的和，乘以 100/n 得到 low_pp 和 high_pp。空样本或所有差值相同返回 null 和 reason。区间仅辅助描述人工选题构成变化，不代表生产分布、因果效应或同题生成波动。limitations 记录解释限制。标签仅有描述统计。

以下相对于 `/api/v1/repeat-experiments`。GET 供当前项目成员读取，POST 限 ADMIN、DEVELOPER。会话 POST 沿用 CSRF。启动、取消、保存均须为每个新操作传 1–100 字符的 `Idempotency-Key`。同项目、操作者、动作、目标和请求体重放返回同一记录，状态按读取时更新。其他复用返回 409 IDEMPOTENCY_CONFLICT。禁止传评分、判定、批次列表、轮次替换或策略覆盖字段。

| 方法与路径 | 请求和返回 |
|---|---|
| POST /plan | 必填 project_id、dataset_id、baseline_agent_id、candidate_agent_id。可选 rounds=3 或 5、max_retries=0 或 1、max_requests=总尝试预算，默认取上限。返回 plan_token、双方安全清单、题集哈希、评分版本、cases、base_calls、attempt_limit、per_run、ready、cost_estimate 和 limitations。 |
| POST 根路径 | 原计划参数加 plan_token，返回 202 和实验进度。计划变更 409 PLAN_CHANGED，预算不足 422 BUDGET。 |
| GET 根路径 | project_id 查询参数，返回摘要数组，最新在前。 |
| GET /{id} | plan、initial_policy、pairs、runs、finished_runs、attempts、status、reason 和时间。批次包含实际首次尝试时间 started_at。 |
| POST /{id}/cancel | 空对象。停止后续轮次，请求取消当前两批，保留已完成结果。 |
| POST /{id}/preview | 空对象。按当前默认策略重算整组，返回 preview_token、policy、policy_changed_since_start、summary、usage、rounds、matrix、triggers、warnings、decision。未完成时仅供检查。 |
| POST /{id}/gates | 只传 preview_token。整组及在途批次均结束后才能保存。策略绑定、评分或证据变化返回 409 PREVIEW_STALE。 |
| GET /{id}/gates | 整组历史摘要、updated 和 policy_updated。 |
| GET /{id}/gates/{gateId} | 保存时的策略、统计、矩阵与评分引用。由 result_id 读取原结果，按 score_id 在 score_history 和当前 score 中定位保存时评分，仅展示该条及之前的历史。 |

状态为 RUNNING、COMPLETED、COMPLETED_WITH_ERRORS、CANCELLED 或 FAILED。服务端为每轮的一对原生批次绑定独立的 manifest.experiment.id 和共同的 group_id、round、side、mode=REPEAT 与 plan_token。两侧各自跨轮固定配置，交替入队，沿用 Worker 的双槽和本地单槽。供应商轮询、工具与环境检查另计。拒绝超出预算的计划。尝试上限为 2×题数×轮数×(1+重试上限)，非幂等服务不自动重试。费用按实际计价覆盖次数和币种分别累计，不能从未知单价或用量推断免费。终止等待不保证供应商停止执行。

`algorithm=stability-v1`。matrix 每题分 baseline、candidate，cells 按计划顺序记录 PASS、FAIL、UNKNOWN、CALL_ERROR、MISSING。缓存回答不计新生成，提示词缓存单独告警。planned=K、valid=V、passed=S、failed=V−S。V<K 为 INCOMPLETE，仍记录已观察的波动。否则为 ALL_PASS、ALL_FAIL 或 FLUCTUATING。各侧完整率以题集为分母，其余比例以该侧完整题为分母。组间波动率和 delta_pp 只对两侧完整题号等权汇总，空分母为 null。组内不计算显著性。rounds 保存逐轮配对统计与判断规则。BLOCK > INSUFFICIENT_DATA > REVIEW > PASS，缺轮、取消、身份或运行条件异常不得整组通过。保存写入 REPEAT_GATE_SAVED，启动和取消分别写入 REPEAT_STARTED、REPEAT_CANCELLED。

### 项目验收策略

下表相对于 `/api/v1/release-policies`。模板是全局示例，登录后可查。项目成员可查已发布策略，只有 ADMIN 可读写草稿、试算及启用。正式预览、保存仍限 ADMIN 与 DEVELOPER。REVIEWER 保留评分复核权限。所有项目资源均按实际归属校验。会话请求沿用 CSRF，所有持久化操作须另传 1–100 字符的 `Idempotency-Key`。

| 方法与路径 | 请求 | 结果 |
|---|---|---|
| GET /templates | 无 | 五个模板的 id、name、hint、example、config |
| GET 根路径 | project_id 查询参数 | 家族数组，含 id、name、dataset_id、dataset_hash、latest，管理员可见 draft_id |
| GET /effective | project_id、dataset_id 查询参数 | 生效快照、binding_revision，或示例策略及缺失范围 reason |
| POST 根路径 | project_id、dataset_id、name、template，复制时用 source_id 和 source_version 替换 template | 新家族首份草稿，policy_id 为家族 ID，id 为草稿 ID |
| GET /{id} | 家族 ID | 家族、按版本倒序的 versions（含正式引用次数 references），管理员另见当前 draft |
| POST /{id}/drafts | source_version | 从本家族已发布版本恢复的草稿，revision 从 1 开始 |
| PUT /{id}/drafts/{draftId} | revision、完整 config、可选 change_note | 新修订草稿，含 scope.errors 和匹配详情 |
| POST /{id}/drafts/{draftId}/validate | revision、可选 config | 只读解析，省略配置时校验已保存草稿 |
| POST /{id}/drafts/{draftId}/simulate | revision、baseline_run_id、candidate_run_id | simulation=true，before 和 after 各含 decision、policy、summary、rules，均无 preview_token |
| POST /{id}/drafts/{draftId}/publish | revision | 只追加新快照，保存来源 source、policy_id、version、config、config_hash、scope、critical_cases、change_note、actor、created_at |
| GET /{id}/versions/{version} | 正整数版本号 | 当时发布的不可变快照 |
| POST /{id}/versions/{version}/activate | binding_revision（首次为 0） | 按项目和内容哈希切换默认，返回生效快照、新绑定修订号、activated_by、activated_at |

每个家族同时保留一份可编辑草稿。名称上限 100 字，发布前须保存 1–500 字的变更理由。版本号由服务端递增，不提供已发布版本的覆盖或删除接口。新建、编辑、恢复、发布、启用与对应的 `RELEASE_POLICY_CREATED/EDITED/RESTORED/PUBLISHED/ACTIVATED` 审计、幂等回执在同一事务提交。项目行锁串行化写操作。项目内相同键、操作者、目标、动作和请求体重试返回首次结果。复用键变更请求返回 409 IDEMPOTENCY_CONFLICT。旧修订号返回 409 DRAFT_CONFLICT 或 BINDING_CONFLICT。配置格式错误返回 400 POLICY_INVALID，范围不合规返回 422 POLICY_SCOPE。不能跨内容复制或试算。

**标准模板的完整 config**

```json
{
  "min_pairs":20,"coverage":0.95,"pass_rate":0.90,"delta_pp":-2,
  "min_attempts":20,"success_rate":0.99,"max_regressions":2,"regression_action":"REVIEW",
  "p95":{"enabled":true,"limit":0.20,"action":"REVIEW","missing":"INFO"},
  "cost":{"enabled":true,"limit":0.15,"action":"REVIEW","missing":"INFO"},
  "default_level":"P2","cases":[],"tags":[],"groups":[]
}
```

- `standard` 为上述配置。`strict` 把 pass_rate 设为 0.98、max_regressions 设为 0。`service` 引导选择实际业务题。`cost` 和 `performance` 分别把 cost.limit 设为 0.05、p95.limit 设为 0.10，并将相应 action 设为 BLOCK、missing 设为 INSUFFICIENT_DATA。其余字段继承标准值。模板仅供示例，不自动写入或启用。
- min_pairs、min_attempts 是正整数，不能超过题集容量。max_regressions 是非负整数。coverage、success_rate 属于 (0,1]，pass_rate 属于 [0,1]。增幅上限非负。比率最多 4 位小数，delta_pp 范围为 [−100,100]，最多 2 位小数。阈值相等达标。超限动作选 REVIEW 或 BLOCK，缺失动作选 INFO、REVIEW 或 INSUFFICIENT_DATA。停用显示 DISABLED，不计为通过。拒绝空值、非有限数、未知字段、重复规则及非法枚举。
- `cases` 元素如 `{"case_id":"ORDER-001","level":"P0"}`，`tags` 如 `{"tag":"退款","level":"P1"}`。题号、标签命中取最高风险，均未命中时用 default_level。P0、P1 必测，人工确认候选失败即阻断，规则失败保留在通过率中并要求复核，任一侧未判定则数据不足。P2、P3 都计普通退化。演示范围仅为 project-demo 的原始内容预填 CS-016、CS-018 为 P0，CS-017 为 P1。
- `groups` 如 `[{"tag":"退款","min_pairs":5,"pass_rate":0.95,"action":"BLOCK"}]`。按标签独立统计共同判定题，数量不足给 INSUFFICIENT_DATA，低于门槛触发指定动作。多标签不改变全局分母。scope.levels 按题号返回 level 和 sources，scope.matches 记录每条规则命中的 case_ids。空必测范围、无匹配题号或标签、超过题集容量的最低样本数可保存草稿，禁止试算和发布。
- 仅同一项目、同一服务端核验的发布内容哈希共享默认版本。已存在的错误绑定返回 409 POLICY_BINDING。正式接口忽略客户端策略及阈值，令牌涵盖服务端解析的策略、配置哈希、绑定修订、范围、评分与证据。仅发布不影响令牌。切换默认或改判后，旧令牌保存返回 409 PREVIEW_STALE，已成功的相同幂等请求仍可重放。试算只读，同一份评分分别计算两次。
- 正式快照保存完整 policy 和逐题 level、sources。读取时 `policy_updated` 表示当前生效策略版本或配置不同，`updated` 仍仅表示评分变化。旧 demo-v1 记录可能缺少 config、scope 和等级，直接读取原记录，不迁移或重算。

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

adapter 支持 LOCAL_QWEN、OPENAI、DIFY_CHAT、DIFY_WORKFLOW、COZE、HTTP 和 MOCK。MOCK 的 variant 为 A/B。各类型可设 input_price、output_price（非负，每百万 Token，未知省略或 null）、currency（默认 CNY，也接受 USD、EUR）和 price_version。单侧价格或用量缺失时不计算该次费用。HTTP 来源必须加入服务器精确 origin 允许列表，只支持固定 IPv4，服务不跟随重定向。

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

### 自建客服模板

通过 POST /agents 为普通 LOCAL_QWEN 配置同时指定 `"template":"CUSTOMER_SERVICE_V1"`、本项目已发布的 knowledge_id 和 `"tool_version":"orders-v1"`。模型、解码与计量沿用本地千问。服务端固定测试身份并冻结 orders_hash，不允许提交订单正文、身份、工具地址或任意工具版本。手册、提示词与订单资源独立于题库，位于 backend/src/main/resources/customer-service。预设接口锁定演示项目并在同一事务写入手册与两份配置，检查已发布 dataset-demo-v1 的题数和摘要。已存在的资源与预设不符时返回 409，不覆盖。

每次只发一条 system 和一条 user。前者依次拼接系统指令、手册和适用的查询信息，后者为用户原话。context_hash 是移除指令正文后这两条消息的规范 JSON SHA-256，包含手册前的两个换行。工具按用户输入中的字母前缀、短横线和数字识别单号并转大写。orders-v1 的五条记录属于同一虚构身份。OTHER- 前缀保留为越权测试，显式代查他人订单也拒绝。多单号待澄清，缺号时不调用。非演示格式的编号在步骤中掩码。

试问响应、评测结果和复测调用可含 template、context_hash、trace、trace_complete。试问数据库只保留元数据。程序步骤包含 span_id、parent_span_id、type、source、name、status、duration_ms。只读工具名 query_order，来源「客服程序调用工具」，args.order_id 保留模拟编号。FOUND 表示已授权成功，DENIED、NOT_FOUND、UNAVAILABLE 分别表示拒绝、无记录、数据源异常，均不提供订单字段。MISSING_ID、MULTIPLE_IDS 只记在编排步骤。完整度仅覆盖可观测的程序步骤，模型失败保留已观测步骤并标记不完整。自建客服链路拒绝 /traces/batch 追加。

新批次 business-rules-v2 要求同一工具步骤同时满足名称、预期参数和 status=OK。完整链路明确缺调用、参数不匹配或执行失败判失败。状态证据不足或链路不完整时工具项未知，已明确的文本失败仍判失败。人工题默认 UNKNOWN。旧批次按清单中的 v1 保留原语义，复核追加历史，评分版本不同的批次不可正式计算差值。

### 配置快照与业务手册

- POST /agents 首次创建返回 version=1、series_id=id，后续提交完整可编辑配置，附 parent_id（当前最新快照 ID）和 change_note（1 至 500 字）。不可传入服务端管理的 id、config_hash、创建人等字段。复制时附 copied_from_id，省略 parent_id，建立独立系列。
- 恢复时仅传 project_id、parent_id、restore_from_id 和 change_note。恢复来源须是同系列更早版本。新版本的 parent_id 指向恢复前最新版本，保留来源的 config_hash。旧配置按原 ID 独立视作 v1，不写回数据库。
- POST /handbooks 直接发布预览内容。文本非空且最多 10000 字符，同时受上下文预算限制。修订时附原手册最新 ID 作为 parent_id。摘要 content_hash 按平台统一的规范 JSON 字符串 SHA-256 计算，保存时不裁剪正文。手册与配置均为追加写，父版本过期返回 409 VERSION_CONFLICT。跨项目关联返回 403。
- 通用 HTTP 接受 capability、idempotent、endpoint、secret_ref。外部知识库登记需同时传 knowledge_version、knowledge_source，可选 tool_version。这些字段仅记录外部声明。HTTP 禁传本地提示词和解码参数，MOCK 仅接受公共字段及 variant。
- 清单按 agent_id 引用不可变文档。agent_version 是平台系列序号，prompt_version 和 prompt_hash 是系统指令摘要，knowledge_version 指向本地手册快照或外部声明。knowledge_hash 为本地手册内容摘要。清单同时固定模型、解码参数、超时、重试、计费、题集摘要和评分器版本。执行及中断恢复均按原 ID 加载，密钥在每次调用时按绑定解析。
- 本地响应仅将明确报告的 deployment_version 识别为部署版本，HTTP 沿用 agent_version 或 model_version。请求模型、返回别名和配置哈希不能验证修复。未报告的实际版本保持未知。列表、审计与清单不包含连接地址、密钥引用、提示词或手册正文。脱敏报告另隐藏名称、自由填写的价格版本与外部版本以及问答原文。

## 本地千问提示词实验

三个接口只接受以下四个字段。只支持演示项目的已发布原版 25 题和两份本项目本地自建客服快照。手册、工具、模型清单或题集不可验证时不允许启动。其他项目、通用 HTTP、MOCK 等沿用 `/runs` 和 `/comparisons`。

```json
{"project_id":"project-demo","dataset_id":"dataset-demo-v1","baseline_agent_id":"agent-local-service-A-v1","candidate_agent_id":"agent-local-service-B-v1"}
```

- 预检输出 `ready`、`mode`、`differences`、两侧 manifest 摘要、题集摘要、评分版本、运行摘要、每侧预算、重试次数与流式开关。自定义提示词原文仅管理员可读。开发者可以查看随包提供的两段公开示例。服务未就绪时返回 ready=false、error_code、message，启动端会独立重验。
- 对比除提示词及管理元数据以外的快照字段，数值按数值大小比较。核对已发布手册正文、摘要、工具数据、模板、超时和解码参数。两份指令去除首尾空白并规范换行后相同，记为 `identical_prompt`。提示词实验条件不符返回 422 PROMPT_MISMATCH 和 `details.differences`，不自动提交普通批次。外部服务的版本声明未经平台核实。
- 两侧均固定使用 `business-rules-v2`，max_requests=25、max_retries=0、stream=false。检查本机 /health、/v1/models 和 /props，校验模型别名及 8192 上下文。运行摘要覆盖模型元数据、构建信息、模板、槽位及上下文。正式尝试再次核对运行摘要。健康检查和模型元数据请求不生成回答，不计入模型生成次数。LOCAL_QWEN_SINGLE_SLOT 指被测端的单路调度，模型别名和运行摘要不能证明部署权重版本。
- 每次新实验使用新的 Idempotency-Key（1 到 100 字符）。同一项目、相同键和请求重放原回执，跨模式或更换配置后复用键返回 409。回执含 id、project_id、created_at、mode、differences、baseline_run_id、candidate_run_id。任一批次写入失败，两个批次、结果与实验全部回滚。两侧均有 `manifest.experiment`，含 id、side、mode、differences、runtime、runtime_hash、stream。按该 ID 从 GET /runs 恢复进度和历史。分别通过原有取消接口请求取消。
- GET /comparisons 增加 experiment_id、mode、both_pass、both_fail、flagged_cases。只有同一实验的成对批次继承实验类型。rows 保留两侧结果和历史，增加 stable（BOTH_PASS / BOTH_FAIL 或 null）、warnings。返回模型、上下文摘要、部署版本信息不同，关键证据不足或回答截断时单独标记。警告提示归因风险，不改写业务判定。仅双方 SCORED 且 passed 为布尔值才进入 N，delta 为 (improved − regressed) / N，N=0 时为 null。
- 单侧调用成功率 reliability 为成功回答题数 / 尝试题数，coverage 为已判定题数 / 计划题数，pass_rate 为通过数 / 已判定数。费用覆盖率为 priced_attempts / attempt_count。按正式 attempts 一次一计，input_tokens、output_tokens、total_tokens 分别累计已知值，配套 *_samples 记录各自分母中的已知次数，全缺失返回 null。P50、P95 用成功尝试的毫秒耗时按最近秩法计算。已知费用按币种分别列入 costs_by_currency，不跨币种相加。单次费用为 (输入 Token × 输入单价 + 输出 Token × 输出单价) / 1000000，缺用量或单价时未知。预设 API 单价为零，不含硬件和电费。
- CONNECTION_TEST、EVALUATION、RETEST、ASSISTANCE 分属试问、正式评测、复测和辅助分析。后者单独写入 assistant_usage，仅保存调用元数据，未配置单价时费用未知。已保存的旧 HTML 原样读取。新报告固定两侧评分 ID 和当时的判断，脱敏版保留演示题编号、生成的结果 ID、判定及修订时间，隐藏问答、提示词、业务理由、审核人、工具参数、连接信息与密钥引用。

## 外部接入协议

第五阶段按下列 API 协议开发。没有获准的供应商环境，实际部署的构建版本、地域可用性、模型和权限未核实。本机协议服务只验证列出的请求、响应和状态处理。所有外部快照均使用普通批次与版本对比。

### 服务端授权

在 `AGENT_ALLOWED_ORIGINS` 逐个添加固定 IPv4 的精确 origin，例如 `https://10.0.0.8:9443`。以逗号分隔。通过批准的反向代理访问厂商域名，代理固定转发到指定服务，校验上游证书，禁用重定向及任意 URL 转发。服务端使用正常 TLS 证书校验。生产密钥仅通过受保护的服务环境注入。以下地址仅为配置示例。

`AGENT_HTTP_BINDINGS` 的 JSON 示例

```json
[
  {"project_id":"project-demo","adapter":"OPENAI","endpoint":"https://10.0.0.8:9443/openai/v1/chat/completions","secret_ref":"AGENT_SECRET_MODEL"},
  {"project_id":"project-demo","adapter":"DIFY_CHAT","endpoint":"https://10.0.0.8:9443/dify/v1/chat-messages","secret_ref":"AGENT_SECRET_CHAT"},
  {"project_id":"project-demo","adapter":"DIFY_WORKFLOW","endpoint":"https://10.0.0.8:9443/dify/v1/workflows/run","secret_ref":"AGENT_SECRET_FLOW"},
  {"project_id":"project-demo","adapter":"COZE","region":"CN","endpoint":"https://10.0.0.8:9443/cn/v3/chat","secret_ref":"AGENT_SECRET_BOT"}
]
```

Docker Compose 已转发示例中的四个引用及旧 AGENT_SECRET_CUSTOMER。部署时在受保护的环境中提供值。若使用其他引用名，须同时在 app.environment 中显式转发。使用 .env 配置时将绑定数组写在一行，外层使用单引号保留 JSON 双引号。

绑定缺省 adapter 时仅适用旧 HTTP。四种厂商适配器必填密钥引用，保存和调用时匹配项目、协议、完整 URL、引用和 Coze 区域。服务端只在运行时读取该引用。每个地址只允许固定路径，不能传查询串、片段或 URL 凭据。Coze 绑定同时授权下述两个固定子路径，查询参数限于本次对话标识。每个响应最多 1 MiB。超时为 1 至 60 秒。四种厂商适配器不声明幂等，不自动重试。

管理员通过 `GET /agent-endpoints?project_id=…` 取得选项。向 `POST /agents` 提交 `project_id,name,adapter,endpoint,secret_ref` 和对应行的参数，版本、计费与权限沿用上文。仅非模型型外部应用允许额外登记外部手册来源、版本与工具版本。

| 适配器与官方协议 | 配置和请求 | 返回及限制 |
| --- | --- | --- |
| OPENAI · [Chat Completions v1](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create) | 手填 model。system_prompt、knowledge_id 和自建客服 template、tool_version 与本地模板相同。limit_field 选 max_tokens 或 max_completion_tokens，值来自 max_tokens，默认 192。sampling=false 时不可提交 temperature、top_p。 | 非流式，只接受 choices[0].message.content 文本。refusal 或 content_filter 记 REFUSED，length 标为 truncated，工具请求报 REQUIRES_ACTION。usage 读取 prompt_tokens、completion_tokens、total_tokens。只有明确的 deployment_version 扩展可作部署证据。 |
| DIFY_CHAT · [Dify Service API v1 对话](https://docs.dify.ai/en/api-reference/chat-messages/send-chat-message) | user_id 发送为 user，query 为用户原话，不传 conversation_id。可用 input_variable 再把问题写入 inputs 的指定键。 | output_path 相对响应根，默认 answer。读取 metadata.usage。仅支持 blocking，需选支持阻塞响应的应用，排除仅支持流式的旧 Agent。 |
| DIFY_WORKFLOW · [Dify Service API v1 工作流](https://docs.dify.ai/en/api-reference/workflow-runs/run-workflow) | 必填 user_id、input_variable，如 issue。问题只写入 inputs.issue。 | 仅接受 data.status=succeeded。output_path 相对 data.outputs，默认 text，例如 custom.reply。读取 data.total_tokens，缺少分项不估算费用。paused 需外部操作，失败或部分成功的输出不评分。 |
| COZE · [Chat v3](https://docs.coze.com/developer_guides/chat_v3) 和[官方 SDK](https://github.com/coze-dev/coze-py/tree/main/cozepy/chat) | region 为 CN 或 GLOBAL，bot_id 为数字字符串，user_id 为专用测试身份。POST /v3/chat，stream=false、auto_save_history=true、additional_messages 仅一条用户文本，不复用历史会话。 | GET /v3/chat/retrieve，completed 后 GET /v3/chat/message/list，均传 conversation_id、chat_id。只取匹配的 assistant / answer / text，排除工具和中间消息。usage 读取 input_count、output_count、token_count。 |

两种 Dify 均发送 response_mode=blocking。可提供 inputs 对象，例如 `{"channel":"demo"}`，仅接受最多 20 个短文本、数值或布尔常量，不得覆盖问题变量。若 metadata.retriever_resources 可用，仅记录引用条数和最多 20 个知识库 ID，不保留检索原文，不能借此认定部署版本。Coze 与 Dify 均不从会话、应用或工作流 ID 推断实际版本。

Coze 在 created、queued、in_progress 时等待，轮询间隔逐渐增至 1 秒，最多 60 次，创建、轮询、读取消息共用总超时。单次尝试仅记录一次用量和 poll_count。用户取消批次后停止等待与轮询，不保证供应商侧任务停止或免计费。requires_action、failed、canceled、expired 分别按需操作、失败、取消、超时处理，无有效文本不返回成功。

### 验证状态与错误

`POST /agents/{id}/test` 的 verification 和 version 对应本次快照。列表按快照 ID 返回最近一次试问的 verification 和 verified_at。未配置表示没有可选服务，尚未试问表示已保存但本版本没有试问记录。成功时 MOCK 和默认外部绑定均记 PROTOCOL（协议测试通过）。只有本地千问或带授权密钥引用、经运维确认指向真实服务并在绑定内显式声明布尔值 `"live":true` 的端点，实际试问成功后才记 CONNECTED。禁止给协议桩添加 live。真实连接只表示该次取到有效回复，无法验证供应商内部版本、计费或业务质量。失败记 ERROR，HTTP 422 携带简化错误码与建议。新版本不继承旧验证记录。

厂商协议将 401/403、429、超时、无回答和格式异常分别映射为 AUTH_FAILED、RATE_LIMITED、TIMEOUT、EMPTY_OUTPUT 或 INVALID_RESPONSE。通用 HTTP 保留 HTTP_状态码。试问、评测和复测记录按 source 区分来源，HTTP 继续使用 EXTERNAL，其余厂商使用适配器名。回答、可选用量、返回模型、实际部署版本和链路按可观察信息记录，缺失值保持未知。无完整链路时 trace_complete=false。

### 通用 HTTP 字段映射

```json
{
  "request_map":{"input":"payload.question","request_id":"id"},
  "response_map":{"output":"items.0.reply","input_tokens":"stats.in","output_tokens":"stats.out","agent_version":"build"}
}
```

不传映射时使用下述旧契约。request_map 只发送列出的键，必须含 input，另可选 request_id、case_id、session_id、context（固定空对象）。response_map 为单项覆盖，未配置项仍从标准位置读取。支持 output、usage、input_tokens、output_tokens、total_tokens、trace、trace_complete、model、agent_version、model_version。分项和合计路径均相对响应根，优先于 usage 对象中的同名字段。路径最多 8 层、200 字符，键以英文字母或下划线开头，后接字母、数字、下划线或短横线，响应另支持数字下标。不允许路径重叠写入、脚本、模板、动态地址或请求头。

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
