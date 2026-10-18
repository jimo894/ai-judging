# AgentLens：从 Gitee 克隆并使用 AI 智能体运行项目

适用对象：首次接触项目的团队成员。操作环境：Windows 10/11 + PowerShell。编写日期：2026-10-14。

仓库地址：https://gitee.com/jimo1/agentlens

GitHub 镜像：https://github.com/jimo894/ai-judging （内容与 Gitee 同步，以 Gitee 为准）

本文针对当前 Demo v0.1 的脚本编写。推荐先在本机运行 H2 数据库演示模式；Docker + MySQL 是另一条部署路线，当前机器尚未实测，不作为首次启动的前置条件。

## 1. 先理解要完成什么

操作顺序：准备开发工具 → 从 Gitee 下载源码 → 在 AI 编程工具中打开整个项目文件夹 → 让智能体检查并构建 → 启动后端服务 → 浏览器登录 → 完成 A/B 演示。

“用 AI 智能体打开项目”是指使用能够读取本地文件、编辑代码并执行终端命令的编程工具。单纯的聊天模型不能直接读取你电脑上的项目，需要由宿主工具提供文件和终端能力。请使用自己已安装、已登录的 AI 编程工具，界面按钮名称以实际版本为准。

本项目自带模拟 Agent。**运行模拟 Demo 不需要购买模型额度，不需要填写 OpenAI 或其他模型 API Key。** AI 编程工具本身的登录、订阅或模型服务配置，与本项目是两件事。

## 2. 准备开发环境

| 工具 | 建议版本 | 用途 | 必须安装？ |
|---|---|---|---|
| Git for Windows | 当前稳定版 | 克隆和更新代码 | 使用 git clone 时需要 |
| JDK | 21，或已验证可运行的 25 | 编译和运行 Java 后端 | 是，必须是包含 javac 的 JDK |
| Node.js | 24 LTS；也可使用 22.12 及以上的 22.x | 构建 Vue 前端 | 首次构建需要 |
| npm | 随 Node.js 安装 | 下载前端依赖 | 是 |
| Maven | 3.9.9 | 构建后端、运行测试 | 是，见下面两种安装位置 |
| AI 编程工具 | 支持本地文件与终端的版本 | 辅助执行和排错 | AI 操作路线需要 |
| 浏览器 | Edge / Chrome 等 | 访问平台 | 是 |

安装来源建议：Git 使用 https://git-scm.com/downloads/win ，JDK 可使用 https://adoptium.net/temurin/releases/ ，Node.js 使用 https://nodejs.org/ 。下载慢时可以使用国内镜像，确认发布版本与校验值，不使用来源不明的整合安装包。

Maven 可从 https://maven.apache.org/download.cgi 获取，或在国内 Apache 镜像目录查找指定版本，例如 https://mirrors.tuna.tsinghua.edu.cn/apache/maven/ 。镜像不一定保留旧版本，3.9.9 也可通过 Apache 官方归档 https://archive.apache.org/dist/maven/maven-3/3.9.9/binaries/ 获取。

Maven 二选一配置即可：

- 常规安装：解压 Maven，将其 bin 目录加入用户 PATH，新开 PowerShell 后能执行 `mvn.cmd -version`。
- 项目内便携安装：将 Maven 3.9.9 解压到项目根目录的 `.tools\apache-maven-3.9.9`，确保存在 `.tools\apache-maven-3.9.9\bin\mvn.cmd`。项目构建脚本会优先使用它。

安装 JDK 时配置 JAVA_HOME 为 JDK 安装目录（不是 bin），并将其 bin 目录加入 PATH。修改环境变量后，要关闭并重新打开 PowerShell 和 AI 编程工具。

在 PowerShell 执行检查：

```powershell
git --version
java -version
javac -version
node --version
npm.cmd --version
mvn.cmd -version
```

如果 Maven 采用项目内便携安装，请进入项目根目录后使用：

```powershell
.\.tools\apache-maven-3.9.9\bin\mvn.cmd -version
```

检查 Maven 输出中的 Java version / Java home，确认它使用 JDK 21 或更高版本。如果 java 与 javac 版本不一致，先修正 JAVA_HOME 和 PATH，再构建。

## 3. 从 Gitee 克隆到本地

下文统一使用 `D:\Projects\agentlens` 作为示例路径。没有 D 盘时，可替换为 `C:\Projects\agentlens`。不要把示例路径与自己的实际目录混用。

首次下载，在 PowerShell 执行：

```powershell
New-Item -ItemType Directory -Force -Path 'D:\Projects' | Out-Null
Set-Location 'D:\Projects'
git clone https://gitee.com/jimo1/agentlens.git
Set-Location 'D:\Projects\agentlens'
git status
git remote -v
Get-ChildItem
```

仓库目前公开，克隆时通常不需要 Gitee 账号或登录。上传代码和访问私有仓库才需要相应授权。

目录正确时，应看到：

```text
agentlens/
  backend/
  frontend/
  contracts/
  demo-data/
  deployment/
  docs/
  scripts/
  README.md
  start-demo.cmd
```

**不要只打开 frontend 或 backend，应打开包含两个目录的项目根目录。** 从 Gitee 克隆的源码不包含 JAR、node_modules、Maven 缓存或已有运行数据库，需要先构建。

如果目录已经存在，不要反复执行 clone，也不要删除已有文件。先进入该目录执行 `git status` 和 `git remote -v`，确认是不是这个项目；后续更新见第 10 节。

### Gitee 克隆失败时

依赖镜像与 Gitee 源码下载是两回事，修改 npm 镜像不能解决 gitee.com 无法连接。先检查浏览器能否访问仓库，确认当前网络或已配置代理是否可用。

临时替代路径：浏览器打开仓库 → Code → Download ZIP → 解压到本地 → 打开解压后同时包含 README、backend、frontend 的目录。

ZIP 下载仍需要访问 Gitee，且解压目录通常名为 `agentlens-main`（默认分支为 master 时为 `agentlens-master`），并不是 Git 仓库，不能直接执行 git pull。它适合先运行；准备长期开发时仍建议使用 clone。不要把 Gitee 令牌或私有代码交给不受信任的下载代理。

## 4. 用 AI 编程智能体打开项目

1. 打开你已登录的 AI 编程工具。
2. 在项目、工作区或“打开文件夹”入口中，选择 `D:\Projects\agentlens`。如果使用 ZIP，选择实际解压目录。
3. 确认文件树同时显示 backend、frontend、scripts、README.md。
4. 创建项目内聊天，选择支持编码和工具调用的模型；仅启动本项目不要求特定模型品牌或型号。
5. 使用能够执行操作的智能体模式，而不是仅输出建议的聊天模式。遇到终端、依赖下载或目录权限请求时，核对目标后授权。
6. 发送下方提示词。密码、验证码、模型密钥应在对应工具的官方设置或授权页面填写，不放进项目文件或聊天提示词。

### 可直接复制给 AI 智能体的完整提示词

```text
请帮我把当前工作区的 AgentLens 项目在 Windows 本机实际构建并运行，不要只给操作建议。

仓库：https://gitee.com/jimo1/agentlens
当前项目根目录：D:\Projects\agentlens（请先确认实际工作区路径，如不同则使用实际路径）。

请依次完成：
1. 阅读 README.md、适用的 AGENTS.md（如有）、scripts/build.ps1、scripts/start.ps1、frontend/package.json 和 backend/pom.xml。
2. 检查 Git、JDK 21+（含 javac）、Node.js 24 或 22.12+、npm、Maven 3.9.9。
   Maven 可以使用项目内 .tools/apache-maven-3.9.9/bin/mvn.cmd。
3. 如果缺少工具，先说明缺项及适合本机的安装方法；有安装权限时完成安装，涉及系统修改按工具要求取得授权。
4. 使用项目已有的国内下载配置：frontend/.npmrc 的 npmmirror，以及 deployment/maven-settings.xml 的阿里云 Maven 镜像。
   保留锁文件与完整性校验，不通过关闭 TLS 验证解决网络错误。
5. 检查 8080 端口和 http://127.0.0.1:8080/api/v1/health。
   若本项目已运行，先验证并复用；需要重新构建时先确认并停止本项目实例，避免 JAR 文件锁。
   不要关闭不属于本项目的服务。
6. 在项目根目录执行：
   powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build.ps1
   首次构建保留测试。失败时查明日志原因，不用删除测试或永久跳过测试来伪造成功。
7. 构建成功后执行：
   powershell -NoProfile -ExecutionPolicy Bypass -File scripts/start.ps1
   使用可持续运行的终端或工具会话，保持服务进程，不要在验证前关闭会话。
8. 验证健康接口返回 UP，首页返回 HTTP 200，并报告端口、进程状态和访问地址。
   如果具备浏览器操作能力，登录并完成一次模拟 A/B 演示；否则明确说明浏览器步骤由我操作，不宣称已测试。
9. 最后告诉我访问地址、演示账号、停止方法、数据保存位置和实际未完成项。

范围：先使用本地 H2 + 模拟 Agent，不需要 MySQL、Docker 或模型 API Key。
保留已有源码和 data 数据，不做破坏性重置，不自动上传或推送 Gitee。
临时文件留在项目 .tools 或日志目录。对无法取得的权限或联网条件说明真实阻塞，不编造执行结果。
```

已构建过、只是再次启动时，可以用短提示词：

```text
请检查当前 AgentLens 项目的健康接口和端口。若已经运行，验证后给我访问地址；
若未运行且 backend/target/agentlens.jar 存在，从项目根目录执行 scripts/start.ps1 启动。
只有 JAR 缺失或我要求更新代码时才重新构建。保持服务运行，验证首页 HTTP 200 和健康状态 UP。
不要重置数据库、不要重装无关工具、不要推送 Gitee。告诉我如何登录和停止服务。
```

## 5. 手动构建：与智能体执行的是同一条路径

打开 PowerShell，进入项目根目录：

```powershell
Set-Location 'D:\Projects\agentlens'
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build.ps1
```

ExecutionPolicy Bypass 只作用于这次启动的 PowerShell 进程，不需要永久修改系统执行策略。

脚本会依次完成：

1. 若 frontend/node_modules 不存在，使用 npm ci 安装锁定的前端依赖。
2. 运行前端 TypeScript 检查和 Vite 构建。
3. 将前端构建结果复制到后端静态资源目录。
4. 使用项目内或 PATH 中的 Maven 构建后端并运行测试。
5. 输出 `backend\target\agentlens.jar`。

正常结束应看到 Maven 的 BUILD SUCCESS 和脚本的 Build complete。可检查构建产物：

```powershell
Get-Item '.\backend\target\agentlens.jar'
```

首次安装依赖需要联网，耗时取决于网络和缓存。不要因为终端暂时没有新输出就重复启动多个构建进程。如果失败，保存末尾错误日志给 AI 智能体排查。

当前依赖源：npm 使用 https://registry.npmmirror.com ，Maven 使用 https://maven.aliyun.com/repository/public 。配置仅限本项目。

## 6. 启动、访问与停止

构建成功后，在项目根目录执行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/start.ps1
```

也可以双击项目根目录的 start-demo.cmd。该方式同样要求 JAR 已构建成功。

启动后保持终端窗口打开，在浏览器访问 http://127.0.0.1:8080 。这个地址只访问当前电脑的服务；其他成员在各自电脑上运行时也使用同一个地址。

| 账号 | 角色 | 默认演示密码 |
|---|---|---|
| admin | 管理员，推荐首次演示使用 | Demo2026! |
| developer | 开发者 | Demo2026! |
| reviewer | 评审者 | Demo2026! |
| outsider | 隔离项目查看者 | Demo2026! |

如果配置过 DEMO_PASSWORD，以环境变量中的实际值为准。演示密码不用于真实企业部署。账号登录状态只存在浏览器内存中，刷新页面后可能需要重新登录。

停止：回到运行 Java 的终端按 Ctrl+C，等服务退出。由智能体启动时，让它停止自己创建的进程或会话，不要直接关闭所有 Java 程序。

本地数据保存在项目根目录的 data 文件夹，重启后仍会保留。**不要为了重新演示而删除 data**；可以创建新评测批次。

### 端口 8080 已被其他服务占用

确认占用服务不是本项目后，可以换用 8081：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/start.ps1 -Port 8081
```

此时访问 http://127.0.0.1:8081 。同一个本地 H2 数据目录仍然只允许一个本项目实例运行，换端口不等于可以重复启动。

## 7. 验证系统确实启动成功

另外打开一个 PowerShell 窗口执行：

```powershell
Invoke-RestMethod 'http://127.0.0.1:8080/api/v1/health'
(Invoke-WebRequest 'http://127.0.0.1:8080/' -UseBasicParsing).StatusCode
```

预期健康接口返回 status 为 UP、version 为 0.1.0；首页状态码为 200。若换端口，两条地址也要同步修改。

然后人工走一遍页面：

1. 使用 admin 登录。
2. 在项目概览点击“运行 A/B 演示”。
3. 等待两个批次结束；预置调用错误使其显示“完成 · 含异常”，这是模拟案例的预期结果。
4. 打开“版本对比”，确认基线选 A、候选选 B，点击开始对比。
5. 未经人工改判的预置样例应得到改善 6 条、退化 1 条、维持 15 条、不可比 3 条。
6. 筛选退化，打开案例详情，查看回答、业务判定和模拟步骤。
7. 进入验收报告，生成并下载 HTML，断网后仍可打开查看。

这些数据用于验证演示流程，不代表真实企业性能或业务收益。人工复核后数字变化是正常现象，需结合评分历史解释。

## 8. 继续开发时的打开方式

日常体验使用打包后的 8080 地址即可。修改前端时可另开终端启动 Vite：

```powershell
Set-Location 'D:\Projects\agentlens\frontend'
npm.cmd ci
npm.cmd run dev
```

访问 http://127.0.0.1:5173 。Vite 会将 /api 代理到 8080，所以后端仍需运行。首次进入前端开发环境或更新锁文件后执行 npm ci；依赖未变化的日常启动可仅执行 npm.cmd run dev。

如果后端改为 8081，当前 `frontend/vite.config.ts` 的代理仍指向 8080；开发时需要同步修改代理，或者继续用集成页面的 8081 地址。

修改 Java 后端后，停止旧服务 → 重新构建 → 重新启动。不要在 Windows 中一边运行同一个 target JAR，一边覆盖构建该 JAR。

## 9. 常见问题与可复制的排错请求

| 现象 | 常见原因 | 处理方法 |
|---|---|---|
| git/java/node/mvn 不是可识别的命令 | 未安装或 PATH 尚未刷新 | 安装对应工具，重新打开终端和 AI 编程工具 |
| invalid target release: 21 | Maven 使用了低版本 Java | 执行 mvn.cmd -version，修正 JAVA_HOME |
| npm.ps1 无法加载、脚本被禁止 | PowerShell 执行策略影响 npm 的 ps1 入口 | 使用 npm.cmd；项目脚本已使用该入口 |
| Maven .tools 路径不存在 | Gitee 不包含下载缓存 | 将 Maven 放到指定便携目录，或安装到 PATH |
| JAR 不存在 | 克隆后尚未构建或构建失败 | 先运行 build.ps1 并确认 BUILD SUCCESS |
| Unable to rename agentlens.jar | 运行中的 Java 占用了 JAR | 停止本项目旧实例后重新构建 |
| Address already in use | 8080 被占用 | 检查已有健康接口，复用本项目或改端口 |
| Database may be already in use | 同一 H2 数据目录启动多个实例 | 保留一个实例，停止重复实例，不删除数据库 |
| 页面打不开 | 服务未就绪、已退出或访问端口不对 | 检查终端日志、health 接口和实际端口 |
| 5173 能打开但 API 请求失败 | 后端未启动或代理端口不一致 | 启动后端并检查 vite.config.ts |
| npm 下载慢、失败 | 镜像网络异常或代理设置问题 | 检查 frontend/.npmrc、网络及锁文件下载地址；保留 integrity 校验 |
| Maven 依赖下载失败 | 镜像不可用、网络或代理异常 | 检查 settings.xml，必要时临时回退官方仓库 |
| Gitee 超时、连接失败 | Gitee 网络连接问题 | 检查仓库网页、网络和代理；依赖镜像不能代替源码连接 |
| Start-Process 提示 Path/PATH 重复 | 某些运行环境出现大小写重复的环境键 | 使用文档中的直接启动命令，避免该后台启动方式 |
| 评分或调用出现未知/异常 | 样例特意包含缺 trace、缺 usage 和 503 | 查看案例证据，不把所有异常都当成部署失败 |

给 AI 的排错提示词：

```text
AgentLens 在执行以下命令时失败，请基于实际日志定位并修复。
工作目录：[填写实际目录]
执行命令：[填写失败命令]
错误日志：[粘贴终端末尾 30–80 行，移除密钥]

请先检查环境版本、工作目录、端口、进程和依赖镜像。
优先做最小修复，保留数据和现有修改，不删除测试、不关闭 TLS 校验。
修复后重新执行对应检查，并报告实际结果；不要只列出可能原因。
```

## 10. 后续从 Gitee 更新代码

先停止正在运行的本项目服务，再查看本地修改：

```powershell
Set-Location 'D:\Projects\agentlens'
git status
git remote -v
git pull --ff-only origin main
```

若存在自己的修改，先提交或另行备份再更新。若 fast-forward 失败，交由 AI 检查双方提交差异，不要直接 reset --hard 或强制覆盖。

更新可能改变前端锁文件。当前 build.ps1 在 node_modules 已存在时不会自动重装依赖，因此更新后建议明确执行一次 npm ci，再构建并启动：

```powershell
Set-Location 'D:\Projects\agentlens\frontend'
npm.cmd ci
Set-Location '..'
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/start.ps1
```

ZIP 解压版不能直接 pull，需重新下载源码并谨慎迁移本地数据和修改。

本项目最初通过 GitHub API 上传到 jimo894/ai-judging，之后整体迁移到 Gitee。早期本地目录与 Gitee 上的提交历史并不一致，不要在旧目录里直接把远程改成 Gitee 再 pull。这不影响按本文重新 clone 得到的新目录；若在旧目录遇到 unrelated histories，不要直接照搬强制同步命令。

## 11. 交给团队成员前的完成标准

- 能确认克隆来源是 jimo1/agentlens，并打开正确根目录。
- Java、Node.js、Maven 版本检查通过。
- 首次完整构建与测试成功，JAR 存在。
- 服务启动后 health 为 UP、首页 HTTP 200。
- 能登录、运行模拟 A/B、查看退化案例并导出离线报告。
- 知道如何停止、再次启动及保留 data 目录。
- 能区分本地模拟 Demo、AI 编程工具和后续真实企业 Agent 接入。

本文命令已与当前仓库脚本逐项核对；既有开发环境的构建、浏览器操作和恢复测试见 `docs/测试与交付记录.md`。未宣称已在所有团队成员的全新 Windows 电脑上验证，实际安装权限和网络条件需以各自环境为准。
