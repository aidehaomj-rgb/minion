# 内网效能升级与统一插件平台 · Phase 1 记录（2026-12-07）

> **状态**：W6～W10 代码完成、离线单测通过；**W5（Win7 内网实机验收，Phase 0 遗留）仍未执行**。
> 本记录按开发说明第 8 节的模板写。所有数字都来自本机（Windows 11、Zulu 8u514）的离线回归与单测，
> 不能替代内网 Win7 实机与真实内网模型上的结果。Phase 0 的部分见
> `2026-12-07-内网效能升级与统一插件平台-Phase0-record.md`。

## 1. 来源与范围

- 开发说明：`docs/superpowers/plans/2026-12-06-内网效能升级与统一插件平台开发说明.md`。本记录做 Phase 1（W6～W10）。
- 基准：`release-v2.4` 的 `18cd548`。全部工作在分支 **`feat/intranet-plugin-platform`** 上：Phase 0 的 6 个提交之后，
  Phase 1 是 10 个代码提交（W6 两个、W7 一个、W8 四个、W9 一个、W10 两个）加 1 个只动测试的稳定性修复，另加本记录所在的
  收口提交；**没有推送、没有合并回 `release-v2.4`、没有改版本号**（`BuildInfo.VERSION` 仍是 2.4.25）。
- 测试环境：Windows 11（10.0.26100）、Zulu JDK 8u514、离线 Maven 仓库、Python 3.14。目标环境是 Win7 + Zulu 8u222 +
  Python 3.7.6，见第 6 节。

## 2. 已完成的工作包与提交

| 工作包 | 提交 | 改动范围（文件数） | 做了什么 |
| --- | --- | --- | --- |
| W6 外部包插件的贡献点 | `b3a182a`（29） | `PluginLoader`、`HookSystem`、`McpManager`、`AgentDefinitions`、`AgentLoop`、`ProjectTrustStore`、`CommandDispatcher`、`SlashSuggester`、`SessionManager`、`Main`、`SdkControlHandlers`；4 个新测试类 + 1 个测试支撑类（`PidFakeMcpServer`），6 个已有测试类 | 插件 Hook、托管 MCP、插件命令、子代理定义正文与 modelTier；`/plugin approve` / `revoke`；信任库进程内共享 |
| W6 补漏 | `ab58d17`（2） | `SessionManager`、`PluginContributionsIntegrationTest` | 批准插件后**新建**的会话拿不到托管 MCP 的工具 |
| W7 声明式脚本工具 | `7e3d6d2`（20） | 新增 `ScriptToolDeclaration` / `ScriptToolRunner` / `ScriptPluginTool`；`PluginLoader`、`AgentLoop`、`Tool`、`ToolResult`、`ConfirmGate`、`PythonRuntime`、`GeneratedArtifactCollector`、`Config`、`SessionManager`、`CommandDispatcher` + 两个 properties；2 个新测试类 + 2 个已有测试类 | `tools/<名>.json` 加工具（python / cmd / powershell / bash），四道闸门，Windows Job 治理 |
| W8 之一 | `61aac51`（9） | `PluginInstaller`、`PluginPackageVerifier`、新增 `PluginSignature`、`Config` + 两个 properties、`SdkControlHandlers`、`SessionManager`；新增 `PluginPlatformLifecycleTest` | 单包 .zip 离线导入、完整性清单全覆盖、离线公钥验签、`plugins.requireSignature` |
| W8 之二 | `c2d7de1`（6） | 新增 `PluginDependencies` / `PluginLock`；`PluginInstaller`、`PluginMarketplace`；2 个测试类 | 传递依赖自动安装、安装事务回滚、`plugins-lock.json`、健康检查不再依赖市场源 |
| W8 之三 | `f16f75d`（11） | 新增 `PluginPermissions`；`PluginLoader`、`PluginManifest`、`ScriptPluginTool`、`ScriptToolDeclaration`、`McpManager`、`SessionManager`；4 个测试类（`PluginPermissionListingTest` 是新的） | 声明式权限 `permissions`：进批准材料、进指纹、矛盾条目跳过、执行前复核 |
| W8 之四 | `6c418b9`（14） | 新增 `PluginRuntimeSnapshot` / `HeadlessPlugins`；`PluginControl`、`PluginLoader`、`AgentLoop`、`HeadlessRunner`、`MinionCli`、`SdkControlHandlers`、`SessionManager`；3 个测试类（`HeadlessPluginsTest` 是新的） | 统一 `PluginControl` 门面、启停下一轮生效、无界面模式装载插件与 `--plugin-dir` |
| W9 设置页「插件与工具」 | `2e3f00a`（31） | 新增 `gui/plugin/` 下 `PluginBridge` / `PluginDialogs` / `PluginManagerPane` / `PluginMarketDialog` / `PluginPackagesPane` / `PluginTasks`；`SettingsDialog`、`ToolsPane`、`Main`、`SessionManager`、`PluginControl`、`PluginInstaller` 与 13 个只改提示文案的类（「设置 → 工具」→「设置 → 插件与工具」）；新增 `PluginManagerPaneFxTest` | 内置工具插件与扩展插件包同屏；启停 / 安装 / 卸载 / 回退 / 审批 / 市场源都有界面入口 |
| W10 之一 MCP | `3488963`（32） | 新增 `McpOwnTransport` / `McpHttpTransport` / `McpStdioTransport` / `McpStreamableHttpTransport` / `McpLegacySseTransport` / `McpSse` / `McpSsl` / `McpToolResult`；`AjMcpClient`、`McpManager`、`McpElicitation`、`McpHandle`、`McpProxyTool`、`ElicitationDialog`、`Config` + 两个 properties、`HeadlessRunner`、`SdkControlHandlers`、`SettingsDialog`、`SessionManager`；3 个新测试类 + 2 个测试支撑类，2 个已有测试类 | 自有传输、协议协商、Roots、list_changed、elicitation、退避重连与熔断、企业根证书 |
| W10 之二 技能金样例评测 | `fd2ca99`（11） | 新增 `SkillGoldenEval`；`EvalCli`、`EvalEngine`、`EvalTrace`、`HeadlessPlugins`、`CommandDispatcher`、`SessionManager`、`docs/ARCHITECTURE.md`；新增 `SkillGoldenEvalTest`、`SkillEvalCommandTest` 与测试支撑类 `ScriptedSkillModel` | `minion eval skill <技能名|all>`、`/skill-eval`、三条新断言、无界面会话装载项目技能 |
| 测试稳定性 | `0d1a0a5`（2，只动测试） | `BashToolTest`、`ToolExecutionGuardResourceTest` | 进程残留检测只认本类起的 sleep；并发交叠用例等待放宽（见第 5 节） |
| Phase 1 收口 | 本记录所在的提交 | 本记录、README 顶部、待完善清单 | 文档同步 |

每个提交的说明里有完整的改动点、A/B 证据与受影响套件，`docs/ARCHITECTURE.md`「内网效能升级 Phase 1」一节有行为说明。

## 3. 核对后与开发说明不一致、或说明里没有的地方

动手前逐条对着代码核对了说明里的“证据”，下面是实现时按实际情况改做法或补充的。行号以当时的代码为准。

| # | 工作包 | 说明的说法 | 核实结果与处理 |
| --- | --- | --- | --- |
| 1 | W6 | `lsp` / `statusLine` 是插件贡献点 | 代码里没有执行接线。明确列为不支持（`unsupportedCapabilities`），不假装支持 |
| 2 | W6 | —— | 说明了复核开关就是既有的 `trust.store.v2`，没有新增键；关掉时（应急排障）可执行能力不经复核即启用，但逐条明示「未经复核」 |
| 3 | W6 | `ProjectTrustStore` 各处 `load` | 多个实例各持一份内存副本，后批准的会覆盖别人批准的条目。改成进程内共享实例（`ProjectTrustStore.shared`），`Main` 与 `SessionManager` 都用它 |
| 4 | W6 | 子代理定义的 Markdown 正文成为角色提示词 | 核实此前 frontmatter 之后的正文直接丢掉。已接上；超过 16384 字符截断 |
| 5 | W7 | 技能目录的脚本工具做成 `SkillScriptTool` | 没有单独做一个工具类：技能目录下的 `tools/<名>.json` 走与插件同一条批准链（`/plugin approve skill:<技能名>`） |
| 6 | W7 | —— | **多加了一个配置键 `plugins.scriptTools.readOnlySkipConfirm`**（默认 false）。另：`Tool.validateInput` 此前没有调用方，`AgentLoop` 现在对所有工具调用它（参数校验先于确认；现有工具都没覆写，行为不变） |
| 7 | W7 | —— | Win7 的约束是写测试时才补上的：参数经临时 JSON 文件与环境变量传（GBK 命令行放不下中文）；`.ps1` 要带 UTF-8 BOM（PowerShell 2.0）；cmd 入口经一层固定的 ASCII 包装脚本 |
| 8 | W8 | `integrity` 写成 `files: [{path, sha256}]` | 沿用现有的 `integrity: { "<路径>": "<sha256>" }`，语义相同（全覆盖） |
| 9 | W8 | 按 `PluginVersion` 做 BFS | 实现为深度优先的后序遍历（同样的约束检查，直接得到拓扑序） |
| 10 | W8 | 「运行时对照已批准权限执行最小权限检查」 | 本机没有 OS 沙箱（红线），`fsRead` / `fsWrite` / `network` 拦不住脚本。没有假装能拦：实现为进批准材料 + 进指纹 + 可机械核对的一致性检查 |
| 11 | W8 | 停用后「下一轮起完全失效」 | 现有代码里没有这句文案。实际口径：命令 / Hook / MCP / 脚本工具当场生效，技能与子代理定义下一轮生效 |
| 12 | W8 | —— | 完整性收紧会影响**已安装**的插件：带 `integrity` 清单但清单没有盖住全部文件的旧包，升级后安装 / 回退 / 健康检查 / 装载都按篡改拒。没有回退键 |
| 13 | W9 | 操作栏「安装本地包（目录 / .zip）」 | .zip 走 `installArchive`；「目录」没有做成「选一个插件目录就装」（安装器的口径是从市场里装），放进「管理市场源」：登记本地目录市场再装 |
| 14 | W10 | 新增键只有 `mcp.ssl.trustStore` | 另加了 `mcp.ssl.trustStorePassword`（密钥库多数有口令，默认 `changeit`） |
| 15 | W10 | 「协商 2025-06-18 / 2025-03-26 / 2024-11-05」 | 库自己只发一次 initialize、不重试，所以协商在 `AjMcpClient.connect` 里做（先报 2025-06-18，握手不了换一条新传输降一级重试） |
| 16 | W10 | elicitation 的 decline | 不再带 `reason`（标准里 decline 只有 action） |
| 17 | W10 | —— | `tools/list_changed` 推来后经 `McpManager.notifyListeners` → `registerMcpToolsToAllSessions` 立即增删各会话的工具，不走 W8 的 `PluginRuntimeSnapshot` 版本号 |
| 18 | W10 | —— | 文档只写「心跳 5~10 秒探测池」，实现为线程池并行、每个探测最多 5 秒，连着两次探测失败才断开（网络抖一下不重连）；活满 60 秒的连接断了不算失败 |
| 19 | W10 之二 | 输出与 `eval` 同格式的 `summary.md` 和 `results.json` | 原有字段不变，另多出技能字段：`results.json` 每个用例 `skill` / `skillHit`、顶层 `skills: [{name, cases, hit, hitRate}]`；`summary.md` 与控制台每个技能一行命中率 |
| 20 | W10 之二 | —— | 多了 `--skills-root <目录>` 选项（项目把技能放在别的目录时要用）；`all` 是文档没有的目标写法之外的补充（各根目录下所有带 golden.json 的技能） |
| 21 | W10 之二 | 「校验 … 技能命中率」 | 设了 `disable-model-invocation` 的技能直接报错不评（模型不能自己加载它）；输入自己就是 `/技能名 …` 或 `/skill 技能名 …` 的算命中 |
| 22 | W10 之二 | 斜杠命令 `/skill-eval <name>` | 评测跑的是**会话当前的模型**，地址 / 密钥 / 名称 / 供应方 / 思考开关以 `--config` 交给评测子进程；当前模型没有接口地址时直接拒绝。密钥因此出现在子进程的命令行上（子进程运行期间本机可见），与手工 `minion eval --config model.key=…` 相同 |
| 23 | W10 之二 | —— | 为了让评测跑得起来，无界面会话（`minion -p` / SDK）现在也装载**工作区里的项目技能**（此前只有插件技能，`Skill` 工具在无界面模式下等于摆设）。内置技能仍然不带。这是行为变化，见第 7 节 |

## 4. A/B 对比验证记录

每一项都是“把改动关掉（或换回旧逻辑）→ 新用例失败；恢复 → 通过”，不是只写永远通过的断言。

| 工作包 | 关掉改动时 | 改后 | 用例 |
| --- | --- | --- | --- |
| W6 插件贡献点 | 14 处改动逐项关掉，对应测试分别转红 | 通过 | `PluginContributionsIntegrationTest`、`PluginLoaderTest`、`HookSystemPluginTest`、`McpManagerManagedTest`、`SubAgentDefinitionDispatchTest`、`ProjectTrustStoreTest`、`CommandDispatcherTest`、`SlashSuggesterTest` |
| W6 写测试时当场抓到的实现错误 | 修前转红：插件 hook 按项目目录算指纹（批准过的一条都不执行）；一条畸形 `mcpServers` 让所有插件的技能一起消失；`Outcome.executed` 把被复核跳过的也算执行过 | 通过 | 同上 |
| W6 补漏 | 批准后新建的会话拿不到托管 MCP 的 `fake_tool`（`:248` 转红） | 通过 | `PluginContributionsIntegrationTest` |
| W7 脚本工具 | 11 处关掉后对应用例转红：信任复核、参数校验、Job 跟踪、路径越界、成果收集、免确认判定、新会话注册、已开会话同步、超时强杀等 | 通过 | `ScriptPluginToolTest`（14 项，四种运行时实跑）、`ScriptToolSessionIntegrationTest` |
| W8 之一 | 覆盖检查、强制验签、带签名须带清单、签名无效拒绝、条目名校验、重复条目检测分别关掉后转红 | 通过 | `PluginPlatformLifecycleTest` |
| W8 之二 | 事务撤销、循环检测、冲突复核、安装顺序、健康检查的依赖来源、锁文件摘要核对分别关掉后转红；停用的依赖没有自动启用、卸载误报失败是修复前的自然红 | 通过 | `PluginPlatformLifecycleTest`（共 14 项） |
| W8 之三 | 批准闸门、一致性检查、无效声明的处理、脚本工具与 MCP 的执行前复核分别关掉后 5 个用例转红 | 通过 | `PluginLoaderTest`、`ScriptPluginToolTest`、`McpManagerManagedTest`、`PluginPermissionListingTest` |
| W8 之四 | 每轮刷新、`--plugin-dir`、门面重载接线、Headless 注册脚本工具、写回活跃会话分别关掉后 5 个用例转红 | 通过 | `ScriptToolSessionIntegrationTest`、`HeadlessPluginsTest` |
| W9 设置页 | 四批共 14 个用例次转红（开关不接 `PluginControl` 4、不弹审批 2、重载不对会话生效 + 动作后不刷新 5、列表改在界面线程上读盘 + 市场弹窗不报告改动 + 永远说没有更早版本 3） | 通过 | `PluginManagerPaneFxTest`（6 项） |
| W10 之一 MCP | 10 批开关共 25 个用例变红（不挂 Job 且只杀直接子进程、不回调断连、不报 Roots、在读线程上同步处理 list_changed 与 elicitation、立刻重试且不熔断且不清零、单线程心跳、只认 2024-11-05、不带请求头、忽略企业根证书、不复核界面答案、换清单不断开、重名直接跳过、不传图片、不开事件流） | 通过 | `McpLifecycleResilienceTest`（14 项）、`McpHttpTransportTest`（9 项）、`SessionManagerMcpToolNamesTest`（2 项） |
| W10 之二 技能评测 | 13 批开关共 19 个用例变红：无界面会话不装载项目技能（2）、调了 `Skill` 不要求加载成功也算命中（1）、`final_contains` 只做原样包含（2）、`skill_hit` 不认输入里的显式调用（1）、golden.json 不校验 `expectedContains` 非空 / 金样例重名（各 1）、`required_tool` 断言不认（1）、`/skill-eval` 不接线且 `/help` 不列（3）、会话模型的名称不交给子进程（2）、没有接口地址的模型也放行（1）、命中数不统计（2）、`results.json` 的 `skillHit` 一律写 false（1）、用例 fixture 里不带技能目录（1） | 通过 | `SkillGoldenEvalTest`（7 项）、`SkillEvalCommandTest`（3 项） |

## 5. Maven 离线回归数据

命令（每个工作包末跑受影响的套件；阶段末跑全量）：

```
mvn -o -Dmaven.repo.local=<离线仓库> -DargLine="-Djava.io.tmpdir=<临时目录>" [-Dtest=<受影响的套件>] test
```

| 时点 | 范围 | 测试类 | tests | failures | errors | skipped |
| --- | --- | --- | --- | --- | --- | --- |
| Phase 0 末（`1e13242`） | 全量 | 574 | 4125 | 0 | 0 | 37 |
| W6（`b3a182a`） | 受影响的套件 | 102 | 725 | 0 | 0 | — |
| W7（`7e3d6d2`） | 受影响的套件 | 111 | 863 | 0 | 0 | — |
| W8 之四（`6c418b9`） | 受影响的套件 | 142 | 1042 | 0 | 0 | 2 |
| W9（`2e3f00a`） | 受影响的套件 | 143 | 1048 | 0 | 0 | 2 |
| W10 之一（`3488963`） | 受影响的套件 | 149 | 1083 | 0 | 0 | 2 |
| W10 之二（`fd2ca99`） | 受影响的套件（机器上同时有别的 sleep 循环在跑） | 151 | 1093 | 0 | 0 | 2 |
| **Phase 1 末（`0d1a0a5`，9 分 30 秒）** | **全量** | **589** | **4243** | **0** | **0** | **37** |

- 比 Phase 0 末多 118 项（4125 → 4243）、15 个测试类（574 → 589），没有删测试。
- 37 项跳过：构成与 Phase 0 相同（22 项要显式指定 Python 运行时、1 项要已装 OCR、14 项是前置条件不满足的 Assume 跳过），没有新增跳过。

- 受影响套件的过滤条件（W10）：`Plugin*Test,Script*Test,GeneratedArtifactCollectorTest,AgentDefinitionsTest,SubAgentDefinitionDispatchTest,Hook*Test,Mcp*Test,AjMcpClient*Test,SdkControlHandlersTest,ProjectTrustStoreTest,TrustGateTest,TrustedExecutable*Test,CommandDispatcherTest,SlashSuggesterTest,SessionManager*Test,Sdk*Test,Skill*Test,Task*Test,AgentLoop*Test,Headless*Test,InputView*Test,SettingsDialog*Test,Main*Test,ConfirmGate*Test,Python*Test,BashToolTest,WindowsJobObjectsTest,MinionCli*Test,AcceptanceBaselineTest,PromptReplayMatrixTest,Eval*Test,Tool*Test,StreamJson*Test`（前面几个工作包的过滤条件逐次加宽，数字只增不减）。
- 开发中被测试当场抓到的实现错误（都已修）：见第 8 节。
- 回归过程中遇到的两类**假失败**（都不是产品问题，记下来免得下次再查一遍）：
  1. A/B 脚本把源码从备份恢复后，源码的修改时间比编译出的 class 旧，Maven 认为没变化就不重编——之后那次广域回归跑的是**带着切换状态的旧 class**（子进程里不装载项目技能、fixture 里不带技能目录），技能评测的两个真跑用例失败。脚本已在恢复后补 `touch`；判断依据是单跑通过、同组合在脚本之后必失败、任何一处改动触发整模块重编后恢复。
  2. `BashToolTest` 的进程残留检测把“本测试开始之后机器上新出现的 sleep.exe”都算作本测试的。我用 `until …; do sleep 3; done` 等后台回归跑完，这个循环每 3 秒起一个 sleep，于是三次广域回归各误报 1～3 个“sleep 残留”（单独跑该类 4 次全过，监视脚本看到的是每 3 秒一个、各活 3 秒的 `sleep.exe 3`）。检测已改为只认命令行带标记（本类起的 sleep 统一写成 `sleep 30.007`）的进程，取不到命令行时才退回“活满 8 秒才算残留”；注入一个带标记的 sleep 时两条用例照样转红，注入一个不带标记的长 sleep 时全过，开着两种 sleep 循环重跑广域回归全绿（`0d1a0a5`，只动测试）。同一轮里 `ToolExecutionGuardResourceTest` 的并发交叠断言在机器忙时超时一次，等待从 3 秒放宽到 15 秒（被挡住的话等多久都会失败，不削弱断言）。
- `HookSystemTest` 的多 hook 合并用例在 W8 之四的一次长回归里偶发失败一次（单独跑与再跑整轮都通过，原因未定位），断言信息里已补字段便于下次定位。

## 6. 明确未做 / 待内网 Win7 实机验收

**只在单测、Mock 或本机（Windows 11 + 8u514 + Python 3.14）上验证过，需要在目标环境实测：**

| 项 | 本机验证到哪 | 实机上要看什么 |
| --- | --- | --- |
| W6 插件贡献点 | 真实 `SessionManager` + 伪 MCP 服务器走完「未批准 → 批准 → 撤销 → 再批准 → 停用」 | 真实内网插件包：Hook 进程在 Win7 上挂 Job、托管 MCP 的 `.cmd` 入口、批准弹窗里列出的内容 |
| W7 脚本工具 | 四种运行时在本机实跑（Python 3.14、PowerShell 5、cmd、Git Bash） | **Python 3.7.6 与 Win7 的 PowerShell 2.0 没有实跑过**（测试脚本避开了 3.8+ 的语法，`.ps1` 带 UTF-8 BOM 的要求是从 PowerShell 2.0 的行为推出来的） |
| W8 离线分发 | 单包导入、验签（RSA / ECDSA）、依赖、事务、锁文件都在单测里 | 内网的密钥管理与签发流程（openssl 签 `plugin.json`、公钥下发到 `.minion/trusted-keys`）、内网 Git 市场的 `git clone --depth 1`、Win7 上的原子改名 |
| W8 热生效 | 同一会话里停用插件，下一轮技能消失 | 真实长任务运行中启停插件的表现 |
| W9 设置页 | 窗口只装配不显示（`JFXPanel`） | **没有人手工点过**：滚动、模态审批弹窗、市场源弹窗、Win7 上的字体与 DPI |
| W10 MCP | 自写的 stdio / HTTP / SSE / HTTPS 假服务器 + keytool 现场生成的自签证书 | 内网网关要的请求头、企业根证书（JKS / PEM）、Win7 上关连接回收孙进程、elicitation 表单、老版本服务器的协商 |
| W10 技能评测 | MockWebServer 上的脚本化模型 | **真实模型上的技能命中率没有量过**；`golden.json` 要先用 `SkillAdminTool` 的 golden 子命令写 |

**W5 仍然没有执行**（Phase 0 的实机验收项），材料与模板见 Phase 0 记录第 9 节与冒烟记录第 8 节。

**没有做、也不在本阶段范围：**

- 插件 `permissions` 不做运行时强制（红线：没有 OS 沙箱），只有批准材料 + 指纹 + 一致性检查三处效力。
- MCP Sampling 宿主回调仍未做。
- 无界面模式仍不接技能路径激活（`paths` 条件技能拆分与嵌套技能发现那套装配只在 `SessionManager` 里）；W10 之二只是让无界面会话装载项目技能。
- MCP stdio 的启动参数、`model.json` 的 apiKey 仍是明文（Phase 0 的范围决定）。
- `lsp` / `statusLine` 两类插件贡献点明确不支持。
- 没有打包、没有改版本号。

## 7. 默认值变化与升级影响

本阶段**没有改动任何既有配置键的默认值**，新增的键默认值都等于「行为不变」：

| 配置键 | 以前 | 现在 | 回退 | 影响 |
| --- | --- | --- | --- | --- |
| `plugins.scriptTools.readOnlySkipConfirm` | 无此键（脚本工具是 W7 的新功能） | `false` | —— | 脚本工具默认每次调用都要确认；写 `true` 才让「只读 + 已批准」的免确认 |
| `plugins.requireSignature` | 无此键 | `false` | —— | 写 `true` 后没有受信签名的包不装、不装载 |
| `mcp.ssl.trustStore` | 无此键，MCP 的 HTTPS 只用 JVM 默认信任 | 空 | 留空或删掉这一行 | 填了之后**叠加**在 JVM 默认信任之上，只给 MCP 的 HTTP 传输用 |
| `mcp.ssl.trustStorePassword` | 无此键 | `changeit` | —— | 密钥库口令；PEM 不需要 |

**没有回退键、但行为变了的地方**（升级前要知道）：

- **无界面模式（`minion -p` / SDK）的工具面变大了**：W8 起装载内置工具插件（数据库、SSH 等，按 `tools.json` 的启用状态，受 `--allowedTools` 约束）与默认已启用的已安装插件；W10 之二起还装载工作区里的项目技能。以前 `-p` 只有内置核心工具与插件技能。
- **完整性收紧**：带 `integrity` 清单的插件包，清单外的文件一律按篡改拒（以前只核对清单里列出的文件）。已安装的、清单没有盖住全部文件的旧包，升级后健康检查会报，回退 / 重装也会被拒。
- **`.minion/plugins/plugins-lock.json`**：装 / 卸 / 回退成功后自动写；只核对锁文件里有记录的插件（升级前装的没有记录，不做这项核对）。
- **插件启停不再需要「重载」**：落盘即重载；技能与子代理定义从各会话的下一轮起生效。
- **插件批准按指纹**：脚本内容变了、插件升级换了缓存目录，要重新批准；没批准的 Hook / 托管 MCP / 脚本工具不执行、不连接、不注册。W6 之前批准过的项目 Hook 继续有效（指纹口径没变）。
- **MCP**：连接意外断开后按 5 秒 → 15 秒 → 45 秒退避自动重连，连续失败 5 次熔断；手动断开不自动重连；与内置工具或别的服务器重名的工具改用 `mcp__<server>__<tool>` 注册（以前直接丢弃）；`mcp_set_servers` 换清单前先断开旧连接；心跳从单线程串行改为线程池并行。
- **`/plugin uninstall` 在 Windows 上的回报**：以前实际成功却报「卸载失败（元数据未更新）」，现在如实回报成功。

## 8. 顺带修掉的既有缺陷

都是写测试或核对时发现、不在开发说明的任务清单里：

- `ProjectTrustStore` 多个实例各持一份内存副本，后批准的覆盖别人批准的条目（W6）。
- 一条畸形的 `mcpServers` 声明让整个插件装载抛异常，所有插件的技能一起消失（W6）。
- 插件 hook 的执行前复核按项目目录算指纹，批准过的 hook 一条都不执行（W6）。
- 清单里数字型的 `args` / `env` 值被悄悄转成字符串放行；空正文的插件命令带参数时把「参数: x」单独发给模型；`Outcome.executed` 按匹配数报（W6）。
- `Tool.validateInput` 接口此前没有任何调用方（W7 接上）。
- Windows 上 `/plugin uninstall` 实际成功却回报失败——成功提示里拼了带 `*` 的路径，抛 `InvalidPathException`（W8 之二）。
- `PluginMarketplace.listPlugins()` 的 `DirectoryStream` 没有关闭（W8 之二）。
- MCP 的 `tools/list_changed` 回调在读线程上同步发 `tools/list`，stdio 下自己等自己到 120 秒超时，推送等于失效；elicitation 表单开着时同一条连接上的其它报文也停住（W10 之一）。
- SDK 的 `reload_plugins` 只回报数字、不落到活跃会话上（W8 之四）。
