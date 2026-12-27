# 最小失败案例库验收记录

验证日期：2026-12-10（Asia/Shanghai）。

## 结果

- Vue TypeScript 检查与 Vite 生产构建通过。
- Spring Boot 完整测试：28 项通过，0 失败、0 错误，其中新增失败案例接口测试 3 项。
- 浏览器验收：Microsoft Edge / Playwright，2 项通过。
- 真实新增链路：填写 Vue 表单 → POST 返回 201 → GET 列表返回新增记录 → Vue 展示标题、创建时间和「已确认」。
- 详情完整显示多行输入、原因和参考答案；包含 HTML 标签的文本按普通文本展示。
- 编辑提交 PUT 成功；刷新页面后重新读取到编辑结果，标题与原始输入保留。
- 模拟服务端保存失败时，表单内容保留并可取消或重试。
- 停止测试后端后，通过 H2 Shell 直接查询磁盘数据库 `documents` 表，找到 `failure_case-b375a831-3be`，类型为 `failure_case`。
- 重新启动独立 Java 进程并读取同一案例，重启前后的 JSON 完全一致。

## 证据

- `failure-cases-verification.json`：SQL 查询输出、测试数据库位置、重启前后完整 JSON。
- `../../frontend/test-results/`：Playwright 运行产物（本地构建目录）。
- `../screenshots/failure-case-detail.png`：刷新后展示编辑结果的真实页面截图。
- `../../backend/target/surefire-reports/`：全部 Java 测试报告。

验收使用 `.tools/failure-cases-acceptance-*` 下独立数据库，测试服务已停止；测试案例没有写入日常使用的 `data/agentlens.mv.db`。

首次构建中的现有账号持久化测试因沙箱阻止系统临时目录清理而失败；获准在沙箱外重跑完整构建后全部通过。首次重启验收发现 Windows Java PATH 启动器遗留子进程，脚本已改为从 `java.home` 定位真实 JVM，重新完整验收通过。

## 重现

在项目根目录先执行 `./scripts/build.ps1`，然后执行：

```powershell
node scripts/verify-failure-cases.mjs
```

脚本在 18081 端口启动测试后端，使用独立文件数据库，运行浏览器测试、直接 SQL 核对及进程重启检查，最后停止测试服务。需要本机 Edge、Java 和项目内已安装的依赖。默认演示账号仅用于该新建测试库。
