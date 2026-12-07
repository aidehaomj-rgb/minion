# 内网效能升级与统一插件平台 · Phase 0 记录（2026-12-07）

> **状态**：W1～W4 代码完成、离线单测通过；**W5（Win7 内网实机验收）没有执行**，只备好了材料与记录模板。
> 本记录按开发说明第 8 节的模板写。所有数字都来自本机（Windows 11、Zulu 8u514）的离线回归与单测，
> 不能替代内网 Win7 实机与真实内网模型上的结果。

## 1. 来源与范围

用户要求：“你先查清楚那个问题修复，然后做好全量回归，保证现在的代码没问题，再按照那个开发文档的任务完成开发”。

- 开发说明：`docs/superpowers/plans/2026-12-06-内网效能升级与统一插件平台开发说明.md`。本轮做 Phase 0（W1～W5）。
- 基准：`release-v2.4` 的 `18cd548`。全部工作在分支 **`feat/intranet-plugin-platform`** 上：5 个代码提交 + 1 个收口的文档提交；
  **没有推送、没有合并回 `release-v2.4`、没有改版本号**（`BuildInfo.VERSION` 仍是 2.4.25）。要不要合并、出包、推送由你定。
- 测试环境：Windows 11（10.0.26100）、Zulu JDK 8u514、离线 Maven 仓库。目标环境是 Win7 + Zulu 8u222，见第 7 节。

## 2. 动手前先修掉的稳定失败（`13f32b2`）

`WindowsJobObjectsTest` 单独跑必失败。根因：根进程是启动之后才被 `AssignProcessToJobObject` 的，挂入之前它拉起的子孙进程
不在 Job 里。JVM 里第一次 `track()` 要先加载 JNA（实测约 295ms），而 `cmd` 几毫秒就把 `start /b` 的 `ping` 生出来，
所以每个 JVM 第一条被跟踪的命令必然漏掉子孙进程，之后只是碰巧赢了窗口；单独跑测试必是冷启动，于是稳定失败。

修法：`track()` 挂入根进程后用 Toolhelp 快照找出后代、逐个挂入，多轮直到没有新增（每一级要求子进程创建时间不早于父进程，
父 PID 被复用时不误收无关进程）；`ProcessImpl.handle` 的反射只解析一次。A/B：收养逻辑接入前新用例失败
（子孙进程 14912 应在根进程的 Job 里），接入后 3 次全新 JVM 各 3 项全过。

改动的文件：`core/tools/WindowsJobObjects.java`、`WindowsJobObjectsTest.java`、`docs/ARCHITECTURE.md`。

## 3. 已完成的工作包与提交

| 工作包 | 提交 | 改动范围 | 做了什么 |
| --- | --- | --- | --- |
| 失败修复 | `13f32b2` | `WindowsJobObjects` + 测试 | 见第 2 节 |
| W1 内网模型提速 | `edb6299`（20 个文件） | `ContextManager`、`AgentLoop`、`SubAgentLoop`、`SystemPromptBuilder`、`InstructionLoader`、`DeepSeekClient`、`HeadlessRunner`、`SessionManager`、`SkillTool`；新增 `CachedTextFile`；`Config` + `config.properties`；7 个测试类 | 请求前缀保持（`preserveProjection`）、Qwen 并行工具调用、单轮投影缓存、小文件缓存 |
| W2 GrepTool 走随包 rg | `36421c9`（7 个文件） | `GrepTool`（重写）、`RipgrepSidecar`、`ProcessCleanup`；3 个测试类 | 增强参数与 multiline 全部走 rg.exe；结果整形只有一份（`GrepSink`）；rg 输出用 `-0` 解析；rg 进程挂进 Job |
| W3 技能四项 | `fbf63f3`（19 个文件） | `SkillPathActivation`（重写）、`SkillTool`、`SkillAdminTool`、`AgentLoop`、`Session`、`SystemPromptBuilder`、`DynamicContextBuilder`、`GitignoreFilter`、`MonitorTool`、`CommandDispatcher`、`SessionManager`；4 个新测试类 + 3 个已有测试类 | 嵌套技能发现（以工作区为上界、跳过被忽略目录、扫描缓存）、`disable-model-invocation`、斜杠技能走 `SkillTool` 完整链路、frontmatter 保留、`MonitorTool` 改走轮边界队列 |
| W4 GUI / 命令 / 凭据 | `1e13242`（29 个文件） | `RewindSelector`、`ToolsPane`、新增 `ComputerUseInfoDialog`、`CommandDispatcher`、`SessionManager`、`Main`、`HeadlessRunner`、新增 `McpStatusReport`、新增 `SecretRef` / `CredentialProtector`、`ToolStore`、`McpStore`、`McpManager`、`SecretStore`、`SecretsTool`、`Config` + 两个 properties、`tools/win7-updater/Import-Old-Settings.ps1`；6 个新测试类 + 3 个已有测试类 | 见下 |
| Phase 0 收口 | 本记录所在的提交 | 本记录、README 顶部、待完善清单、冒烟记录的 W5 模板 | 文档同步 |

W4 的四件事：

1. **回退选择器**：回退点行的解析只有一份；回退挪到后台线程，期间按钮禁用、不许关窗；对主窗口模态。
2. **设置窗「工具」页**：按插件 id 区分配置入口，`computerUse` 开只读说明而不是浏览器配置框，未知插件不给入口。
3. **斜杠命令**：`/plugins` 等价 `/plugin list`；`/mcp [list]` 列出真实的服务器状态（不回显令牌）。
4. **凭据收口**：`tools.json` 的数据库密码 / SSH 密码与口令、`mcp.json` 的鉴权头和敏感 headers / env，磁盘上只存
   `secret:<密钥名>`，值进 `SecretStore`；旧明文读入时自动迁移并写回；密钥库不可用时退回明文；`/doctor` 多了「凭据引用」一行。

每个提交的说明里有完整的改动点、A/B 证据与受影响套件，`docs/ARCHITECTURE.md`「内网效能升级 Phase 0」一节有行为说明。

## 4. 核对后与开发说明不一致、或说明里没有的地方

动手前逐条对着代码核对了说明里的“证据”，下面是实现时按实际情况改做法或补充的。行号以当时的代码为准。

| # | 工作包 | 说明的说法 | 核实结果与处理 |
| --- | --- | --- | --- |
| 1 | W1 | `registry.schemas()` 要加缓存 | 没加。它是纯内存构建、插件开关是拉模式；带缓存打破检测的哈希实测约 1.3ms/次，缓存收益抵不过失效逻辑的复杂度 |
| 2 | W1 | 状态行估算与建请求共用一次投影 | 两个状态是不同历史状态，各投影一次；建请求路径一轮一次 |
| 3 | W1 | —— | 缓存打破检测默认是开的（`cost.cachebreak.detect=true`），不是关的；`toolResults.budget.enabled` 在前缀保持模式下不生效（它要原地改写旧工具输出） |
| 4 | W2 | rg 输出可用 `--json` | `--json` 不能与 `-c` 同用，改用 `-0` 解析 |
| 5 | W2 | —— | JVM 里第一次 `track()` 约 300ms，瞬间结束的进程可能来不及挂入 Job（`track()` 返回 false，不影响结果）；rg 带的 `conhost.exe` 一并挂入 |
| 6 | W3 | `SessionManager` 那一行改为总是创建激活器 | 改了。**补测时才发现**最初 3 条用例是手工装配的循环，盖不到这一行；把接线改回旧逻辑它们照样通过。已补一条经 `SessionManager.createSession` 真实装配的用例，旧接线下失败 |
| 7 | W3 | —— | 无界面模式（`HeadlessRunner`）没有接技能路径激活，行为不变；旧的无上界静态 `discoverNested` 留给既有调用方 |
| 8 | W3 | 不信任模型 JSON 里的 `userGesture` | 核实属实，而且旧实现信任它：模型自己写上这个字段就能加载 `disable-model-invocation` 的技能。已改成内部方法参数 |
| 9 | W4 | 保持 `Modality.WINDOW_MODAL` | 核实时选择器**并没有**设模态（只有 `initOwner`）。已显式设上 |
| 10 | W4 | `computerUse` 显示只读说明或安全配置弹窗 | 这一行没有可编辑的表单（参数只在 `tools.json` 里手改），所以是只读说明 |
| 11 | W4 | `/mcp` 重定向到“列出当前 MCP 服务与健康状态” | 没有现成的文本清单可重定向（SDK 的 `mcp_status` 是 JSON），新写了 `McpStatusReport` |
| 12 | W4 | 凭据接入 `SecretStore` | 没有用 Gson 适配器拦截字段，而是在两棵 JSON 树上按“条目名 + 字段”定位敏感格（`CredentialProtector`），内存对象始终是明文，读取方没改 |
| 13 | W4 | —— | **多加了一个配置键 `credentials.protect`**（说明第 7 节的总表里没有）：默认行为变了，按第 8 节模板要给回退键 |
| 14 | W4 | 范围是 `tools.json` 与 `mcp.json` | 按说明只做这两个文件。MCP stdio 的启动参数、`model.json` 的 apiKey 仍是明文 |
| 15 | W4 | —— | `Import-Old-Settings.ps1` 原先不拷 `.minion\master.key`；收口后不带它，同机同用户导入过去凭据也解不开。已补上 |

## 5. A/B 对比验证记录

每一项都是“把改动关掉（或换回旧逻辑）→ 新用例失败；恢复 → 通过”，不是只写永远通过的断言。

| 行为 | 旧代码 / 关掉改动时 | 改后 | 用例 |
| --- | --- | --- | --- |
| Job 收养子孙进程 | 新用例失败：子孙进程 14912 不在根进程的 Job 里 | 3 次全新 JVM 各 3 项全过 | `WindowsJobObjectsTest` |
| W1 请求前缀保持 | 4 次相同工具输出后已发历史被改写；记忆写入后 system 变化 | 5 个请求的 system / tools / 前 N-1 条消息逐字节一致，首个请求前只投影 1 次 | `AgentHttpCachePrefixTest`（MockWebServer 上比请求体）、`ContextManagerPrefixCacheTest` 8 条 |
| W1 Qwen 并行开关 | 普通请求带 `parallel_tool_calls=false` | 不带；auto / true / false 与恢复轮 7 条 | `DeepSeekClientTest` |
| W1 schema 路由 | 路由开着时两个任务的 tools 数组不同 | 关掉后相同 | `AgentHttpCachePrefixTest` |
| W1 小文件缓存 | 调用点直接读盘时缓存条数为 0 | 命中；修改后 4 秒内不进缓存 | `CachedTextFileTest` 4 条、`SystemPromptBuilderTest`、`InstructionLoaderTest` |
| W2 增强参数走 rg | 8 条全部失败（“应当真实启动 rg.exe，而不是退回 Java 遍历”） | 8/8；rg 与 Java 回退 8 组参数输出逐行相同 | `GrepToolRipgrepEnhancedTest` |
| W2 multiline | 返回“multiline 模式当前不支持” | 真实走 rg | `GrepParamsTest` |
| W2 rg 进程守卫 | 关掉守卫里的 `track` 时失败（“运行中的 rg 应当挂在 Job 里”） | 进程与 conhost 在 Job 里、close 后都退出 | `GrepToolRipgrepEnhancedTest` |
| W3 MonitorTool 线程安全 | 3/3 必红：`ConcurrentModificationException` | 通过；事件在 tool 结果之后注入，`tool_calls` 与 `tool` 相邻 | `ControlNoticeBoundaryTest` |
| W3 嵌套技能接线 | 失败在“没有条件技能的会话也要有路径激活器” | 通过 | `NestedSkillActivationWiringTest`（4 条） |
| W3 被忽略目录 / 扫描缓存 | 开发中被测试打红：`node_modules/pkg` 里的技能被发现；NTFS 目录修改时间新建后再变，缓存不命中 | 通过 | `SkillPathActivationNestedTest`（7 条） |
| W3 斜杠技能 | `$ARGUMENTS` 原样进上下文 ×2；fork 不走子代理；伪造 `userGesture` 可加载用户专属技能 | 通过 | `CommandDispatcherTest` 4 条 |
| W3 frontmatter | `save` 抹掉 `paths` / `context` / `allowed-tools` | 通过 | `SkillAdminFrontmatterTest` 3 条 |
| W3 用户专属技能 | 列给模型 | 不列 | `SystemPromptBuilderTest` |
| W4 回退后刷新 | 回退一次后列表为空（期望剩 1 条，实际 `[]`） | 剩余回退点仍在；按钮禁用后恢复 | `RewindSelectorFxTest`、`RewindSelectorTest` |
| W4 工具页 | 计算机使用这一行是「配置」按钮、打开浏览器弹窗 | 打开只读说明 | `ToolsPaneTest`（3 条，2 条转红） |
| W4 `/plugins`、`/mcp` | 回过时提示 / 回“MCP 功能尚未注册” | 真实列表 | `CommandDispatcherTest` 3 条、`SessionManagerMcpCommandTest` 2 条 |
| W4 凭据迁移 | 磁盘仍是明文 | 磁盘只有引用、密钥库是密文、重启解回明文 | `CredentialMigrationTest` 11 条、`SessionManagerCredentialsWiringTest` 2 条；关掉收口后 13 条里 9 条转红 |

关掉收口后没转红的 4 条，是新旧行为相同的部分（不接密钥库的单参 `load`、开关关着、命名规则、配置键）。

开发中被测试当场抓到的实现错误（都已修）：`McpStatusReport` 路径多一个斜杠、丢显式端口；`GrepTool` 上下文行格式；
`ControlNoticeBoundaryTest` 自身的读线程窗口握手（W3 树的全量回归里 1 失败，是测试的问题不是产品的，已改成握手）。

## 6. Maven 离线回归数据

命令（每个阶段末）：

```
mvn -o -Dmaven.repo.local=<离线仓库> -DargLine="-Djava.io.tmpdir=<临时目录>" test
```

| 时点 | 测试类 | tests | failures | errors | skipped | 耗时 |
| --- | --- | --- | --- | --- | --- | --- |
| `18cd548`（动代码之前） | — | — | `WindowsJobObjectsTest` 稳定失败（那次全量的数字没有单独留档） | — | — | — |
| `13f32b2`（失败修掉之后） | — | 4041 | 0 | 0 | 37 | — |
| W1 提交前 | — | 4067 | 1（`runTurn` 行数契约，压回 250 行内后复跑通过） | 0 | 37 | — |
| W2 | `core.tools` 整包 154 类 | 1156 | 0 | 0 | 28 | — |
| W3 的树（`fbf63f3`） | 568 | 4097 | 0 | 0 | 37 | 8 分 06 秒 |
| **Phase 0 末（`1e13242`）** | **574** | **4125** | **0** | **0** | **37** | **8 分 25 秒** |

- 比阶段开始多 84 项：W1 26 项、W2 + W3 30 项、W4 28 项，没有删测试。
- 37 项跳过的构成：22 项要显式指定 Python 运行时（`Python integration requires explicit runtime` 17、`需显式已有Python环境` 5）、
  1 项要已装 OCR、14 项是前置条件不满足的 Assume 跳过。数量与本阶段开始时相同，没有新增跳过。
- `AgentLoopPhaseContractTest` 限制 `runTurn` 不超过 250 行：W1 加记忆索引位置判断时超了，压回后才提交。

## 7. 明确未做 / 待内网 Win7 实机验收

**只在单测、Mock 或本机（Windows 11 + 8u514）上验证过，需要在目标环境实测：**

| 项 | 本机验证到哪 | 实机上要看什么 |
| --- | --- | --- |
| Job 收养（`13f32b2`） | 本机原生测试通过 | Win7 上 `(sleep 30 &)`、`cmd` 再起 `ping.exe`：返回及时、任务管理器无残留；宿主禁止嵌套 Job 时的降级 |
| W1 提速 | 请求体逐字节比对、开关的 7 种组合 | **TTFT 与总耗时没有量过**（开发机上没有内网模型）。内网网关是否真的复用前缀缓存、Qwen 不带 `parallel_tool_calls=false` 后是否稳定 |
| W2 rg 搜索 | rg 真实启动、与 Java 回退输出一致 | Win7 上 rg.exe 实跑、大目录搜索耗时对比（PE 导入表的 Win7 兼容性此前已有测试） |
| W3 技能 | 发现、激活、展开、fork 子代理都是 Fake 模型 | 真实模型对 `[技能激活]` 提示与 fork 子代理的实际表现 |
| W4 凭据收口 | 密钥库用可注入的 mock；真实 DPAPI 只在 `SecretStoreV2Test.realDpapiRoundTrip` 里往返过一次 | Win7 上 Crypt32/DPAPI 实际可用；拿一份真实的 `tools.json` / `mcp.json` 做一次升级迁移，重启后数据库、SSH、MCP 都还能连 |
| W4 界面 | 窗口只装配不显示（`JFXPanel`），弹窗入口换成记录器 | 没有人手工点过：回退选择器的模态与后台执行、「计算机使用」说明窗、Ctrl+K 面板里的两条新命令 |

**W5 没有执行。** 材料、步骤与空白表格见 `2026-12-06-内网真实模型冒烟-record.md` 第 8 节；本机备好的东西见第 9 节。

**没有做、也不在本阶段范围：**

- `HeadlessRunner` 不接技能路径激活，也不加载内置 `ToolPluginManager`（外部包插件只在 SDK 的 `reload_plugins` 控制请求里加载）；
  无界面模式的插件装配与热生效是 W8 的范围。
- MCP stdio 的启动参数、`model.json` 的 apiKey 仍是明文。
- `/rewind code|both` 的消息级检查点、`CommandDispatcher.executeTool` 在循环未装载时的空指针等既有待办，见待完善清单。
- 没有打包、没有改版本号。

## 8. 默认值变化与升级影响

| 配置键 | 以前 | 现在 | 回退 | 影响 |
| --- | --- | --- | --- | --- |
| `llm.qwen.parallelToolCalls` | 对 Qwen 固定发 `false` | `auto` | 写 `false` | 输出预算够时 Qwen 一轮可以并行发多个工具调用 |
| `context.preservePrefixCache` | 无此键，行为等于 `false` | `true` | 写 `false` | 请求投影不再原地改写历史；上下文只靠正式压缩收敛，长对话会更早触发自动压缩；`toolResults.budget.enabled` 不再生效 |
| `tools.schemaRouter.enabled` | `true` | `false` | 写 `true` | 每次请求带全量已启用工具的 schema（tools 数组稳定）；`DiscoverTools` 照常可用 |
| `credentials.protect` | 无此键，凭据明文落盘 | `true` | 写 `false` | 见下 |

**凭据收口的升级影响**（默认值变了，这部分最需要知道）：

- 首次启动会把现有的明文 `tools.json` / `mcp.json` 就地迁移：文件里只剩 `secret:<密钥名>`，值在 `.minion/secrets.json`，
  由 `.minion/master.key` 保护，主密钥再用 DPAPI 按当前 Windows 用户加密。
- 所以整个安装目录拷到**别的机器或别的用户名**下，数据库密码、SSH 密码、MCP 令牌都解不开（界面上是空密码，
  `/doctor` 的「凭据引用」一行会报几项解不开），要重新填写。以前拷过去是能直接用的。
- 要把带密码的 `tools.json` 分发到多台机器，先在这些机器的 `config.properties` 里写 `credentials.protect=false`；
  读到的引用会被还原成明文写回文件。
- 密钥库不可用（DPAPI 不可用又没设主密码）时自动退回明文，不会丢配置；`/doctor` 会说明。
- 用旧安装目录导入时走 `Import-Old-Settings.ps1`，它现在会连 `master.key` 一起拷。

**没有回退键、但行为变了的地方**：Grep 一律优先用随包 rg.exe（没有开关；rg 不可用时才退回 Java）；Job 收养子孙进程；
嵌套技能会被发现并激活；`/skill` 走完整链路；回退选择器对主窗口模态；`/plugins`、`/mcp` 的输出；`Secrets` 工具不列、不许改 `cred.` 条目。

## 9. W5 的材料（已备好，没有实跑）

- **打包链路在本轮代码上走得通**：`mvn -o -DskipTests package` 18 秒出 fat jar（约 29MB）；`tools/offline_release.py` 产出离线更新包
  （18 个直接依赖）。试打产物在**仓库之外**：`<任务目录>\w5-trial\minion-offline-2.4.25-phase0-trial.zip`，
  `JAR_SHA256=F72D3F5EFD153EFFA9F996B1E7FA31573688D7DAA8CF4F5B186EA178ACD23CF7`，
  `ZIP_SHA256=73531BDCDA42E0D8697D9C02CB1C34364AAD3F77F1C35ACF7CC5182CFCF6EB02`。
  jar 里有本轮新增的类、随包 `ripgrep/rg.exe`、两个评测套件，以及带四个新配置键的 `config.properties`。
  **版本号没改（仍是 2.4.25）**：它只用来证明打包走得通，不是给内网机的正式包，也没有装到任何机器上跑过；
  更新器怎么对待“同版本号、内容不同”的包没有核实。
- **基线 jar 要自己打**：办公室在用的 2.4.19 跑不了这套评测（请求级事件、`--probe`、两个套件都是 12-06 才加的），
  所以 A 组要用 `18cd548` 另打一个，步骤在冒烟记录 8.1。
- **逐请求首字耗时的汇总脚本** `tools/qa/ttft_from_traces.py`：评测报告只留每条用例第一个请求的首字耗时，
  而 W1 前缀缓存的收益在后续请求上；轨迹里每条 `request` 事件都有 `first_delta_ms`，脚本按“首个请求 / 后续请求 / 含子 Agent”
  汇总出 n / p50 / p95 / 均值。只用标准库，语法按 3.7 校验过；**本机只有 Python 3.14，没在 3.7.6 解释器上实跑过**。
  `tools/qa/test_ttft_from_traces.py` 6 条单测通过（`cd tools\qa && python -m unittest test_ttft_from_traces`）。
