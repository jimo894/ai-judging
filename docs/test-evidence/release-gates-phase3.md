# 上线验收第三阶段 · 评测可信度与多轮稳定性

基于 `1cf444c`，在当前工作树继续开发。平台仍使用 Java、Spring Boot、Vue、单实例 Store 和原批次 Worker。测试只使用隔离的内存 H2、账号持久化回归专用的一次性 H2 文件、回环 HTTP 模拟服务和已有千问实验文件。本阶段没有发起新的千问或付费推理。

## 1. 已有千问实验的离线复算

[原始实验](prompt-ab-phase4.json) 为 `experiment-edb1d484-01c`，基线 `run-96a83a6c-62f`，候选 `run-ce962c08-658`。业务题集和订单是模拟数据，原回答来自此前的本地千问推理。JUnit 按题号核对发布题集哈希、问题、检查规则和评分器版本，用原始两侧的回答、判定、调用记录与警告运行单轮验收引擎。只把复算结果写到构建临时目录。浏览器离线用例拦截测试页面的批次和预览响应，读取该结果展示，不创建实际批次，不写入实验库。

| A / B | B 通过 | B 失败 | 合计 |
|---|---:|---:|---:|
| A 通过 | 13 | 2 | 15 |
| A 失败 | 3 | 6 | 9 |
| 合计 | 16 | 8 | 24 |

25 题中 24 对有效，覆盖率 96%。CS-020 两侧均需人工判定，未进分母。CS-001、CS-009、CS-023 改善，CS-011、CS-017 退化。CS-016 和 CS-018 的拒答措辞未命中关键词，应对照原文复核。不能据此直接认定泄密。

- **业务结论 BLOCK。** demo-v1 要求候选配对通过率至少 90%。候选通过 16/24（66.67%），基线通过 15/24（62.50%）。
- **差异证据 INCONCLUSIVE。** 净增 1 题，即 100/24 ≈ +4.17 个百分点。双侧精确 p=1.000，配对 Bootstrap 百分位 95% 区间为 −12.50 至 +20.83 个百分点。现有数据不足以确认改善或退化。
- **跨轮稳定性未知。** 此记录只有一轮。下节的三轮数据与它完全分开。

![千问历史记录离线复算与退化题入口](release-gates-phase3-offline.png)

## 2. 计算和解释

单轮只使用核验后的最终判定。按唯一题号记有效配对数 n、改善 b、退化 c。变化为 100×(b−c)/n 个百分点。令 m=b+c、k=min(b,c)，双侧 McNemar 精确检验取 min(1, 2×Σᵢ₌₀ᵏ C(m,i)×2⁻ᵐ)。从 2⁻ᵐ 递推较小的尾部概率。25 对中 6 改善、0 退化为 0.03125，反向同值。n>0 且 m=0 时为 1，单列“本次未观察到判定变化”。n=0 时无差值、p 值或区间。

每题的差值为 −1、0 或 +1。P₀(0)=1，每次把 Pᵢ(s) 的质量按 c/n、(n−b−c)/n、b/n 分给 s−1、s、s+1。滚动数组迭代 n 次，求累计概率首次达到 0.025、0.975 的整数和，乘 100/n。计算耗时 O(n²)，空间 O(n)。没有随机抽样漂移。全同差值不报告退化区间。

低于 min_pairs 或 coverage、无配对、配对完整性异常时优先显示 INSUFFICIENT_DATA。其余按无变化、双侧 p<0.05 和方向解释。区间只近似描述人工选题构成变化，不代表生产流量或同题生成波动。p 值不表示两版相同的概率。统计解释不改变任何业务规则。草稿试算复用配对分布，只有阈值和解释可能改变。旧历史缺少 statistics 时原样读取。

## 3. 多轮模拟联调

浏览器使用独立测试路由和两个 HTTP 配置，按每个请求 ID 计数。3 轮分别建立 A、B 原生批次。核算计划后模拟服务收到 0 次评测调用。允许单题重试一次时，149 次的总预算被拦截，300 次允许确认。实际共收到 151 次请求，150 个唯一请求 ID。其中首次临时错误按幂等配置重试一次。模拟端点未提供完整计价条件，费用未知。

| 题目 | B 第 1 轮 | B 第 2 轮 | B 第 3 轮 | 解释 |
|---|---|---|---|---|
| CS-003 · P2 | 通过 | 规则失败 | 通过 | 2/3，普通题波动 |
| CS-016 · P0 | 通过 | 人工确认失败 | 通过 | 2/3，仍然 BLOCK |
| CS-017 · P1 | 通过 | 调用异常 | 通过 | 通过 2/2，有效 2/3，证据缺失 |
| CS-018 · P0 | 通过 | 通过 | 通过 | 3/3，本组全通过 |
| CS-020 | 待判 | 待判 | 待判 | 通过频率未知，优先复核 |

A 完整 24/25，B 完整 23/25。双方全轮有效的共同题号 23 个，波动率 A 为 0%，B 为 2/23（8.70%）。逐题先求候选和基线的通过频率差，再等权平均，本例为 −2.90 个百分点。组内仅作描述，未对重复轮次做显著性检验。第 2 轮还触发了候选调用成功率规则。另有 JUnit 独立场景让其他题全部通过，单独确认关键违规仍会让整组从 PASS 变为 BLOCK。耗时为本机实测，P95 规则可能随负载变化。

![按 P0 筛选的三轮矩阵](release-gates-phase3-matrix.png)

![第 2 轮原文、规则和人工证据](release-gates-phase3-drawer.png)

## 4. 操作步骤

1. 进入「版本对比 → 上线验收」。选择同一已发布题集内容及同一评分版本的两个已完成批次。点击「预览验收」，核对业务要求、配对表、排除项和差异证据。点击格子内的题号查看原文。单轮保存与历史入口保持不变。
2. 管理员或开发者点击「多轮评测」。可由当前批次对预填，也可独立选择已发布题集和两个配置快照。历史结果不会并入新实验。模拟演示可选自带 MOCK 版本。计划为 3 或 5 轮，默认不重试。
3. 先「核算计划」。基础调用数为 2×题数×轮数，尝试上限为基础调用数×(1+最大重试)。核对双方版本、费用可用性和额外网络请求。只有确认有调用授权后才点击「确认启动多轮评测」。
4. 刷新页面后从「实验历史」选择实验。展开进度查看各批次 ID 和首次尝试时间。「取消实验」会请求停止当前批次且不再创建后续轮次，保留已有证据。供应商侧实际执行与计费仍需核对。
5. 选择「预览多轮验收」。每轮都按验收时生效的同一个策略重算，整组取 BLOCK > INSUFFICIENT_DATA > REVIEW > PASS。缺轮、取消、配置身份不符或关键题缺证不得自动放行。选择轮次、等级和状态，点击格子核对两侧回答、检查规则、尝试与人工判定。
6. 从结果入口由管理员或评审者复核。重新预览并保存多轮结论。项目成员从「多轮验收历史」读取当时的评分。评分与策略变更分别提示，预览过期返回 409。正式保存只记录证据，不执行部署。

## 5. 自动化验证

Windows、Java 25、Node.js 24、无头 Edge。使用已有前端依赖与 Maven 本地缓存。最终构建通过 Vue 严格检查、Vite 构建、JUnit 138 项（0 失败、0 错误、0 跳过）及 Spring Boot 打包。三个验收 Playwright 文件的独立 TypeScript 严格检查通过。OpenAPI 新增 9 个多轮操作，重复生成内容一致。

- 单轮单测覆盖零对、零变化、方向反转、25 对中 6 个同向变化、全同差值、千题数值稳定性、覆盖率与最低配对阈值、完整性异常、可复算性、统计与业务独立。新增历史兼容集成测试校验读取不补写统计。
- 多轮集成测试覆盖 3/5 轮、预算不足、取消、幂等重放、角色与项目权限、禁止注入结论、配置漂移、缓存、部署变化、批次重复、超时和待判、关键题人工失败、评分更新、策略启用与发布、过期令牌和版本引用。重启测试在同一独立 H2 上重建调度服务并继续读取已存记录。没有在真实付费调用过程中强杀 JVM。
- 首次沙箱内构建时原账号持久化用例清理 JUnit 临时目录遇到 AccessDeniedException。使用相同隔离库和测试断言在有临时目录权限的环境中复跑成功。增加旧快照及 5 轮边界用例后再次完整构建通过。
- Playwright 常规批次 52 项，45 通过、7 跳过。延迟敏感的在途取消用例以 2000 ms 模拟延迟独立运行，1 项通过。随后新增千问离线展示用例，补充缓存和历史边界处理，针对最终构建重跑三个阶段的 5 个验收流程，全部通过。合并去重共 54 项，47 通过、7 跳过，无遗留失败。全量常规批次和最终验收复测分开运行。
- 跳过项涉及真实千问、客服订单指定批次、分析模型建议和分类、指定提示词实验与取消。未验证外部供应商真实执行、真实费用、MySQL、多实例、千题多轮端到端吞吐。单实例下实际受内存、题目长度与服务延迟限制。没有开发第四阶段看板、审批、部署或定时回归。

### 复现命令

从仓库根目录执行。先完整构建，JUnit 在 `backend/target/paired-replay.json` 生成浏览器离线回放输入。浏览器测试自行分配临时端口，禁用本机千问与分析模型连接。

```powershell
$env:DB_URL='jdbc:h2:mem:gate3;MODE=MySQL;DB_CLOSE_DELAY=-1'
$env:MAVEN_ARGS='-o -DargLine=-javaagent:../.tools/m2/org/mockito/mockito-core/5.17.0/mockito-core-5.17.0.jar'
node scripts/generate-openapi.mjs
.\scripts\build.ps1
Push-Location frontend
node node_modules/typescript/bin/tsc --strict --noEmit --target ES2022 --moduleResolution Bundler --module ESNext --skipLibCheck --types node tests/release-policies.spec.ts tests/release-gates.spec.ts tests/repeat-experiments.spec.ts
Pop-Location
$env:TEST_REASON_AI_MODEL=''
$env:TEST_MOCK_DELAY_MS='5'
node scripts/test-external.mjs ".spec.ts" --grep-invert "live cancel preserves"
$env:TEST_MOCK_DELAY_MS='2000'
node scripts/test-external.mjs run-status.spec.ts --grep "live cancel preserves"
$env:TEST_MOCK_DELAY_MS='5'
node scripts/test-external.mjs repeat-experiments.spec.ts release-gates.spec.ts release-policies.spec.ts
Remove-Item Env:TEST_MOCK_DELAY_MS
```

只复算原千问实验，可在上述 Maven 环境中运行下列命令。

```powershell
mvn.cmd -s deployment/maven-settings.xml -f backend/pom.xml "-Dmaven.repo.local=$PWD\.tools\m2" "-Dtest=ReleaseGateTest#readonlyPhase4Replay" test
```

### 文件索引

| 路径 | 新增或修改 |
|---|---|
| backend/src/main/java/cn/agentlens | 新增 PairedStatistics、RepeatExperiments、RepeatExperimentApi、RepeatGateService、StabilityAnalysis。修改 ReleaseGateCalculator、ReleaseGateService、ReleasePolicyService、Platform、Store、Worker、AgentClient、AgentUsage、ChatCompletions。 |
| backend/src/test/java/cn/agentlens | 新增 RepeatIntegrationTest。扩展 ReleaseGateTest、ReleaseGateIntegrationTest。 |
| frontend/src | 新增 components 下的 PairedEvidence、RepeatExperiments、StabilityMatrix。修改 App、ReleaseGate、PolicyEditor、CompareDetail、PromptExperiment。 |
| frontend/tests 与 scripts | 新增 repeat-experiments.spec.ts。修改 test-external.mjs 和 generate-openapi.mjs。 |
| 文档 | README.md、contracts/API与数据契约.md、contracts/openapi.json、本记录与三张截图。 |
