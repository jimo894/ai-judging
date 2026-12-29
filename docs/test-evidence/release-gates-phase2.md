# 项目验收策略管理 · 第二阶段验收

以 `64eda4a` 为第一阶段基线，在当前工作树完成。运行环境为 Windows、Java 25、Node.js 24、无头 Edge。项目服务使用单实例 Store。浏览器脚本从独立临时目录启动 Spring Boot、内存 H2 和回环 HTTP 服务，禁用本机千问与分析模型端点。新旧验收集成测试各用独立内存 H2。现有账号持久化回归使用 JUnit `@TempDir` 下的一次性 H2 文件以验证重开行为。未操作日常库，未调用真实供应商，未部署或推送代码。

## 页面操作

1. 管理员进入「版本对比 → 上线验收 → 管理策略」，选择已发布题集。此时可以没有批次。页面上方展示正式生效版本、必测数量和绑定修订。管理区所选题集可以与上方的正式验收批次不同。
2. 展开「从示例模板新建策略」，填写策略名称，选择标准、严格、客服、成本敏感或性能敏感并创建草稿。阈值输入 90 表示 90%，最低配对变化输入 −2 表示下降最多 2 个百分点。模板仅供演示，样本数量超过题集容量时须由管理员核对。
3. 在「必测范围」选择新增规则等级，按实际标签批选，或搜索题号和问题后勾选。检查每题最终等级和全部来源。P0、P1 均必测，未命中规则时默认 P2。单独为业务组设置最低有效配对、最低通过率和 REVIEW 或 BLOCK 动作。
4. 检查「差异与试算」列出的降级、移出必测、阈值和开关变化。填写理由后「保存草稿」。若有两个同项目、同内容、同评分版本且已结束未取消的批次，可以选择 A、B 点击「对比试算」。试算只读，无正式令牌。编辑配置或切换选择会清除结果。
5. 点击「发布版本」冻结配置，然后在「版本历史」核对发布人、时间、来源、历史引用和逐项差异。仅「设为默认」会切换正式标准。默认范围是本项目中内容相同的已发布题集。新内容需重新核对配置并启用。
6. 回到「上线验收」，管理员或开发者预览并保存。点击规则旁的编号查看原文和评分，按需复核或补测。所有成员都能查看历史。评分变化和策略变化各自标记。非管理员从「策略版本」只读查看发布历史。
7. 在「查看版本」选择旧版，点击「恢复为新草稿」，填写理由、保存并发布即可生成新版本。每个策略家族同时保留一份可编辑草稿，也可用「复制为新策略」独立维护。并发编辑遇到 409 时可先导出本地修改，再刷新策略，核对后重新编辑。

## 同一对批次的独立演练

Playwright 在内存库导入独立的 25 题模拟题集，追加「隐私必测」标签以改变内容哈希。初始确认没有套用演示编号。使用本机模拟回答和脚本提交的模拟人工复核，构造 A 通过 23/25、B 通过 24/25、两侧全部有效、P0 和 P1 全通过。以下操作复用同一对批次，不改回答、分数或判定。

| 步骤 | 实际结果 |
|---|---|
| 从标准模板建立 v1，按标签选 P0、按题号选 P1，启用后保存 | PASS，候选 96%，相对基线提高 4 个百分点 |
| 从 v1 恢复草稿，仅把候选门槛改至 98% | 试算由 PASS 变为 BLOCK，只有候选配对通过率规则改变，差 2 个百分点。历史条数不变 |
| 发布 v2，暂不启用 | 默认仍为 v1，正式预览 PASS |
| 启用 v2，提交启用前的预览 | HTTP 409 PREVIEW_STALE |
| 重新预览并保存 | 新记录 BLOCK，原 PASS 保留 90% 门槛，updated=false、policy_updated=true |
| 恢复 v1 并发布 | 生成 v3，三个版本均可查看，生效版仍为 v2 |
| 开发者指定旧版、降低客户端阈值或直接调用启用接口 | 正式预览仍为 v2 BLOCK，启用返回 403 |

![同一候选在 90% 门槛下通过，在 98% 门槛下阻断](release-gates-phase2-simulation.png)

另用两个浏览器标签页同时编辑同一份草稿。先保存 95%，旧窗口提交 93% 会冲突，输入仍为 93% 且可导出。确认刷新后显示服务端的 95%。测试还覆盖取消离开页面、禁止小数题数、420 像素宽度的管理区和切换批次清空试算。

## 只读回放

第一阶段的 `ReleaseGateTest#readonlyPhase4Replay` 从 [原始千问实验](prompt-ab-phase4.json) 读取并核对题目和规则。25 题、24 对有效，A 通过 15/24，B 通过 16/24，改善 3 题、退化 2 题、持续失败 6 题、不可比 1 题。候选 66.67% 低于演示门槛 90%，结论 BLOCK。关键词未命中仍需核对，不能据此认定泄密。没有新推理，也没有改写实验文件。

## 自动化验证

- Vue 严格类型检查、Vite 构建、Spring Boot 打包及两个验收 Playwright 文件的独立 TypeScript 严格检查通过。OpenAPI 生成器重复运行输出相同，新增 12 个策略操作。
- JUnit 共 130 项通过、0 失败、0 跳过。验收模块共 27 项，包括原计算器 10 项、原集成测试 4 项、新策略计算与校验 5 项、新策略集成 8 项。验证角色、跨项目、内容复用与变更、异常绑定、标签重叠、P3 退化、独立分组、精确门槛、缺失与停用、并发编辑发布启用、幂等冲突、审计回滚、正式令牌、历史及试算隔离。
- 最初沙箱内 Mockito 动态附加未完成，指定代理后遇到临时目录权限和中文路径加载问题。使用本机系统临时目录与依赖缓存中的 Mockito 代理重跑成功。首轮完整构建为 128 项，新增跨项目与幂等审计用例后最终构建 130 项。
- Playwright 合计 52 个不同用例。最终构建的常规批次排除在途取消，51 项中 43 通过、7 跳过、1 失败。原有自动获取回答用例在保存完成前用 listitem 匹配到调用进度的 3 个列表项。追踪确认页面随后正确显示复测历史。保留原断言，增加等待「复测历史」恰有一条的断言，隔离复跑连续 3 次通过。仅该用例在修正测试后重新运行。
- 取消运行用例单独验证。800 毫秒模拟延迟下首次未观察到在途请求，断言失败。调整为 2000 毫秒后 1 项通过。该用例逻辑和断言保持原样。
- 合并常规批次和以上单独复验，去重后 45 项通过、7 项跳过，没有遗留失败。跳过项为真实千问接入 1 项、真实客服与指定订单批次 2 项、分析模型建议与分类 2 项、指定千问实验与取消 2 项。第一阶段验收流程与两项新增策略流程均通过。

## 复现命令

在仓库根目录使用 PowerShell。以下离线构建使用已有的前端依赖和项目 Maven 缓存，环境变量仅作用于当前终端。测试脚本启动临时端口，不使用已运行的日常服务。

```powershell
$env:DB_URL='jdbc:h2:mem:phase2;MODE=MySQL;DB_CLOSE_DELAY=-1'
$env:MAVEN_ARGS='-o -DargLine=-javaagent:../.tools/m2/org/mockito/mockito-core/5.17.0/mockito-core-5.17.0.jar'
node scripts/generate-openapi.mjs
.\scripts\build.ps1
Push-Location frontend
node node_modules/typescript/bin/tsc --strict --noEmit --target ES2022 --moduleResolution Bundler --module ESNext --skipLibCheck --types node tests/release-policies.spec.ts tests/release-gates.spec.ts
Pop-Location
$env:TEST_REASON_AI_MODEL=''
$env:TEST_MOCK_DELAY_MS='5'
node scripts/test-external.mjs ".spec.ts" --grep-invert "live cancel preserves"
node scripts/test-external.mjs failure-cases.spec.ts --grep "自动获取仅回填回答" --repeat-each=3
$env:TEST_MOCK_DELAY_MS='2000'
node scripts/test-external.mjs run-status.spec.ts --grep "live cancel preserves"
Remove-Item Env:TEST_MOCK_DELAY_MS
```

只复验验收模块时，构建后使用 `node scripts/test-external.mjs release-gates.spec.ts release-policies.spec.ts`。仅核对第一阶段离线实验的 Maven 命令见[第一阶段验收记录](release-gates-phase1.md)。

## 文件索引

| 目录 | 新增 | 修改 |
|---|---|---|
| `backend/src/main/java/cn/agentlens/` | PolicyValidator.java、PolicyScope.java、ReleasePolicyService.java、ReleasePolicyApi.java | ReleaseGateCalculator.java、ReleaseGateService.java |
| `backend/src/test/java/cn/agentlens/` | ReleasePolicyTest.java、ReleasePolicyIntegrationTest.java | 无 |
| `frontend/src/components/` | PolicyEditor.vue、PolicyManager.vue、PolicyDiff.vue | ReleaseGate.vue |
| `frontend/` | tests/release-policies.spec.ts | src/App.vue、tests/failure-cases.spec.ts |
| 文档与契约 | 本记录和 release-gates-phase2-simulation.png | README.md、contracts/API与数据契约.md、scripts/generate-openapi.mjs、contracts/openapi.json |

## 边界

本轮未验证 MySQL、多实例部署或真实模型服务。策略版本和幂等回执沿用 Store 文档存储，发布历史仅追加。没有实现第三阶段统计分析、自动审批、部署或 GitHub 自动化。
