# 内网效能升级与统一插件平台 · Phase 3 记录（2026-12-08 ～ 12-09）

> **状态**：W16～W18 代码完成、离线单测通过；**W5（Win7 内网实机验收，Phase 0 遗留）仍未执行**。
> 本记录按开发说明第 8 节的模板写。所有数字都来自本机（Windows 11、Zulu 8u514）的离线回归与单测，
> 不能替代内网 Win7 实机与真实内网模型上的结果。Phase 0 / Phase 1 / Phase 2 的部分见同目录的
> `2026-12-07-内网效能升级与统一插件平台-Phase0-record.md`、`…-Phase1-record.md`、`2026-12-08-…-Phase2-record.md`。

## 1. 来源与范围

- 开发说明：`docs/superpowers/plans/2026-12-06-内网效能升级与统一插件平台开发说明.md`。本记录做 Phase 3（W16～W18）。
- 基准：`release-v2.4` 的 `18cd548`。全部工作在分支 **`feat/intranet-plugin-platform`** 上：Phase 3 是 24 个代码提交
  （W16 一个、W17 十七个、回归里查出的 Job 回收竞态修复一个、W18 三个、收口时补的两个小修复），另加本记录所在的收口提交；
  **没有推送、没有合并回 `release-v2.4`、没有改版本号**（`BuildInfo.VERSION` 仍是 2.4.25）。
- 测试环境：Windows 11（10.0.26100）、Zulu JDK 8u514、离线 Maven 仓库。目标环境是 Win7 + Zulu 8u222 + Chrome 109，见第 6 节。
- 有两个提交的哈希在中途变过一次（都只在本机，没有推送过）：W17 的 `TurnRecoveryHandler` 提交 `cf7ecad` → `426ee4c`，
  Job 竞态修复 `0067566` → `0678628`。原因见第 3 节第 13 条。
- 这一阶段没有从命令行运行 Python，也没有起浏览器：W18 的三条评测用例只验证了断言和素材，没有用真实模型跑过。
- 回归在哪跑的：W17 里 `AgentLoop` 的各提交、Job 修复和收口提交的全量是在一个临时 worktree（detached）里跑的，其余在主工作区。
  `NativeLibraryBootstrapTest` 要拿已经打包出的 `target/minion-0.1.0.jar` 当夹具，worktree 里没有这个文件，所以 worktree 里的
  跳过数是 39、主工作区是 38（第 5 节）。

## 2. 已完成的工作包与提交

| 工作包 | 提交 | 改动范围（文件数） | 做了什么 |
| --- | --- | --- | --- |
| W16 长期记忆与召回精排 | `a9c205d`（21） | 新增 `AutoDreamExtractor`、`MemorySnapshots`；`MemoryConsolidator`、`MemoryRecall`、`ProjectMemoryStore`、`AgentLoop`、`SessionManager`、`HeadlessRunner`、`ProjectMemoryPane`、`Config` + 两个 properties、`docs/ARCHITECTURE.md`；新增 `AutoDreamExtractorTest`、`SessionManagerDreamWiringTest`、`HeadlessLlmRecallWiringTest`、`ProjectMemoryPaneLabelTest`，4 个已有测试类 | 空闲整理读近期会话提炼候选记忆（默认进待核验区）；`memory.autoApproveVerified`、`memory.llmRecall.enabled`（都默认关） |
| W17 · `AgentLoop` → `PromptAssembler` | `dd170e4`（2） | `AgentLoop`、新增 `PromptAssembler` | 每轮请求前的项目记忆召回与精排、全局档案提示、技能装载与激活提示、子 Agent 的系统提示分叉 |
| W17 · → `ChildOrchestrationFacade` | `c120265`（2） | `AgentLoop`、新增 `ChildOrchestrationFacade` | 子 Agent 的定义与派发（前台 / 后台）、后台队列、续跑与取消、协同分工、独立代码复核、回合失败收尾 |
| W17 · → `TurnRecoveryHandler` | `426ee4c`（2） | `AgentLoop`、新增 `TurnRecoveryHandler` | 模型降级链与切换、流式请求与断线续写、被打断回复的识别、重试退避与进度提示、请求观测上报、压缩结果采纳 |
| W17 · → `TurnDriver` | `63852e4`（2） | `AgentLoop`、新增 `TurnDriver` | 回合开始前的任务上下文、执行代次、各类续写入口、轮末记忆候选、完成判定依据 |
| W17 · → `ToolExecutor` | `d5e6817`（2） | `AgentLoop`、新增 `ToolExecutor` | 工具可用性回调、hook 元数据与通知、权限拒绝提示、参数清洗与校验、批次并发与上报、单个工具执行、产物采纳 |
| W17 · → `SessionLifecycle` | `e9695d1`（2） | `AgentLoop`、新增 `SessionLifecycle` | 模型与检查点设置、会话与队列落盘、问答账本、打断与补充输入、关停、会话恢复、新会话、侧问 |
| W17 · → `RuntimeLedger` | `ab4fa8f`（2） | `AgentLoop`、新增 `RuntimeLedger` | 运行任务账本、后台工作登记、从运行面板停止作业 |
| W17 · → `ContextInspector` | `166c800`（2） | `AgentLoop`、新增 `ContextInspector` | 上下文统计视图与推送、固定文件、工具输出折叠、成本报告、任务预算 |
| W17 · 去掉无人引用的转调 | `4ce084c`（7） | `AgentLoop` 与 6 个协作者 | 删掉 44 个已经没人引用的 private 转调 |
| W17 · `SessionManager` → `ToolAssembler` | `3fda0d2`（2） | `SessionManager`、新增 `ToolAssembler` | 每个会话的工具注册表、MCP 工具的注册与同步、脚本工具、技能工具、能力声明 |
| W17 · → `WorkspaceRegistry` | `f458206`（2） | `SessionManager`、新增 `WorkspaceRegistry` | 工作空间上下文的加载与恢复、切换 / 增改删移、新会话入口、会话权限模式、配置变更通知 |
| W17 · → `SessionLoader` | `d487e19`（2） | `SessionManager`、新增 `SessionLoader` | 会话的建立与加载、旧格式迁移、队列与快照持久化、回溯、分叉、导入导出 |
| W17 · → `RuntimeConfigurer` | `2d455d6`（2） | `SessionManager`、新增 `RuntimeConfigurer` | Agent 运行时装配、上下文安全上限、模型选择 / 角色路由 / 切换回退、成本价格、团队预设、定时作业 |
| W17 · → `PluginCenter` | `5a8f91e`（2） | `SessionManager`、新增 `PluginCenter` | 插件读取 / 应用 / 重载、插件 hook 附着、MCP 提示派发、审批、诊断与统计文本 |
| W17 · → `SessionDispatcher` | `152064c`（2） | `SessionManager`、新增 `SessionDispatcher` | 用户输入的发送与排队、引导的暂存 / 提升 / 丢弃、补充与回答、模式切换、上下文固定与折叠、斜杠与直通命令、IDE 桥、侧问 |
| W17 · → `SessionQueries` | `66efe2a`（2） | `SessionManager`、新增 `SessionQueries` | 会话列表 / 搜索 / 排序 / 置顶 / 查找 / 改名 / 删除 / 激活 |
| W17 · 去掉无人引用的转调 | `de4171a`（8） | `SessionManager` 与 7 个协作者 | 删掉 67 个已经没人引用的 private 转调 |
| 缺陷修复 · Job 回收竞态 | `0678628`（2） | `WindowsJobObjects`、`WindowsJobObjectsTest` | 进程刚退出就关 Job 句柄会把退出码改写成 0；`release()` 在根进程已退出时先等内核收尾 |
| W18 时间轴（内核） | `1ef77d7`（18） | 新增 `SessionTrace`、`TraceRecorder`、`TraceTimeline`、`AgentUiTee`；`AgentUi`、`PromptCacheBreakDetector`、`AgentLoop`（两处埋点）、`Config`、`FeatureFlags` + 两个 properties、`SessionLoader`、`SessionQueries`、`HeadlessRunner`；新增 `SessionTraceTest`、`AgentLoopTraceHooksTest`、`HeadlessTraceWiringTest`、`SessionManagerTraceWiringTest` | 任务执行时写结构化时间轴（`.minion/traces/<会话 id>.jsonl`），脱敏、有上限、随会话删除；`trace.enabled`（默认开） |
| W18 回放器（GUI） | `4c08daa`（3） | 新增 `TraceReplayPane`；`WorkspaceDock`；新增 `TraceReplayPaneTest` | 右侧栏第五个页签「诊断」：只读回放每轮耗时 / TTFT / KV 前缀 / 工具耗时排序 / StopGate 判定 / 子 Agent |
| W18 评测 | `b670add`（15） | `EvalEngine`；`evals/offline-bench/README.md`；新增 `office-docx-pptx-pipeline/`（2 个文件）、`browser-iframe-form/`（3）、`long-context-100k-compaction/`（6）；新增 `OfflineBenchCasesTest`，`EvalCliReportTest` | 断言 `office_contains`；离线评测集 13 → 16 条 |
| 收口补漏 · `/config` 的开关总表 | `dbd003c`（2） | `FeatureFlags`；`ConfigTest` | 开发说明第 7 节里 W1 / W8 / W10 / W13 / W16 的 8 个开关补进目录（只影响展示与来源追溯） |
| 收口补漏 · 「诊断」页的表头排序 | `7261714`（2） | `TraceReplayPane`；`TraceReplayPaneTest` | 四张表不再响应表头排序（列是格式化好的文字，按字符串排会打乱回放顺序） |
| Phase 3 收口 | 本记录所在的提交 | 本记录、README 顶部、待完善清单、`docs/ARCHITECTURE.md`（W17 / W18 两节，W16 一处的数字更正） | 文档同步 |

`docs/ARCHITECTURE.md`「内网效能升级 Phase 3」一节有逐项的行为说明。

## 3. 核对后与开发说明不一致、或说明里没有的地方

动手前逐条对着代码核对了说明里的“证据”，W16～W18 点名的证据都属实（W16：`MemoryConsolidator` 确实只重建索引、`MemoryRecall.select` 确实零调用；
W17：两个类的行数属实；W18：`SecretRedactor` 可复用、评测集按目录自动发现）。下面是实现时按实际情况改做法或补充的。

| # | 工作包 | 说明的说法 | 核实结果与处理 |
| --- | --- | --- | --- |
| 1 | W16 | “会话结束且满足空闲窗口 / 消息门槛时”异步提炼 | 没提 `MemoryConsolidator` 原有的三重门（距上次整理 ≥ 24h、上次整理之后结束的会话 ≥ 5 个、进程锁）。它们是 v2.4 就有的成本控制，去掉等于每结束一个对话发一次侧路请求，所以**留着**：默认一天最多整理一次。“消息门槛”落在每个会话上（真实用户消息 ≥ 4 条的才读） |
| 2 | W16 | 通过 `RoleRoutedLlmClient`（优先走轻量 / 审查角色） | 取对话的审查角色（`forRole(REVIEW)`）：配了轻量审查模型就走它，没配就是主模型 |
| 3 | W16 | “自动去重、合并矛盾项” | **不替用户裁决矛盾**：模型标了 `conflicts` 的另立一条待核验候选、指向原条目，新条目核验之前旧条目照常可召回。“意思相近”是保守的字面判断（只认改了一两个字的同一条），同义改写交给提示词 |
| 4 | W16 | “高置信度自动核验” | 门槛定为置信度 ≥ 0.9，且 `conflicts` 关系的永远不自动核验 |
| 5 | W16 | 激活 `MemoryRecall` 作为精排开关 | 原来的 `MemoryRecall.select` 是给 `MEMORY.md` 文件头清单选路径用的，和条目召回不是一回事，没有接它；在 `MemoryRecall` 里加了 `rerank`（候选行编号，模型只回编号）。`MemoryRecall.select` 仍然没有调用方 |
| 6 | W16 | §7 的配置键总表只有 `memory.llmRecall.enabled` | `memory.autoApproveVerified` 在说明正文里有、总表里没有；两份 properties 都写了 |
| 7 | W16 | 保留人工审查面板 | 面板的确认 / 编辑 / 删除按钮没动，补了候选的来源标记、计数和回到前台自动刷新 |
| 8 | W17 | `AgentLoop.java`（5,062 行）、`SessionManager.java`（3,337 行） | 那是基准提交 `18cd548` 的行数。Phase 0～2 和 W16 之后、W17 动手前已经是 5448 / 4425 行 |
| 9 | W17 | 抽出 `PromptAssembler`、`ChildOrchestrationFacade`、`TurnRecoveryHandler`，`AgentLoop` 压到 2,000 行以内 | 这三个都抽了，另外抽出 `TurnDriver`、`ToolExecutor`、`SessionLifecycle`、`RuntimeLedger`、`ContextInspector`。结果是 **2507 行，没有到 2,000**（下一条） |
| 10 | W17 | —— | 没到 2,000 的原因：`AgentLoopPhaseContractTest` 直接读 `AgentLoop.java` 源码，钉住 `runTurn` 和 7 个相位方法的声明、出口数和写回——这 8 个方法约 1450 行只能留在原地。要继续拆，得先把这个测试改成读新位置 |
| 11 | W17 | 抽出 `ToolAssembler` 与 `WorkspaceRegistry`，`SessionManager` 压到 1,500 行以内 | 这两个都抽了，另外抽出 `SessionLoader`、`RuntimeConfigurer`、`PluginCenter`、`SessionDispatcher`、`SessionQueries`。结果 1156 行 |
| 12 | W17 | “每抽出一个类单独提交”“现有单元测试零改动通过” | 做到：15 个抽取各一个提交，另有 2 个「去掉无人引用的转调」；W17 的 17 个提交对 `src/test` 没有任何改动 |
| 13 | W17 | “严格纯重构，零行为变化” | 重构提交本身没有行为变化。中途的全量回归撞出 W6 带进来的 Job 回收竞态，单独一个提交修（`0678628`），没有夹在重构提交里。另外重做过一次：`TurnRecoveryHandler` 第一次把 `callModelWithRetry` / `classifyStreamOutcome` 也搬走了，撞上相位契约测试；提交还没推送，重做并把后面的修复提交换了底（`cf7ecad` → `426ee4c`，`0067566` → `0678628`） |
| 14 | W17 | —— | 拆解靠 javac 符号表判定哪个引用要补回指前缀、哪个成员要放宽成包内可见；工具只在开发机上用，不进仓库 |
| 15 | W18 | §7 的配置键总表没有 W18 的键 | 新增 `trace.enabled`（默认 `true`）。时间轴会把用户输入、工具参数（清洗后）和工具返回的前 160 字落到工作目录，内网如果有“对话内容不落盘”的要求，得有办法关 |
| 16 | W18 | 在 GUI「运行 / 诊断」中提供只读回放器 | 做成右侧栏的第五个页签「诊断」（预览 / 文件 / 变更 / 运行 / 诊断），不挤在「运行」页里。经典界面（`ui.chat.mode=classic`）下右侧栏只有预览页，没有这一页 |
| 17 | W18 | `.minion/traces/<sessionId>.jsonl` | 落在**工作目录**（`Workspace.workDir()`）下的 `.minion/traces/`；无界面模式（`minion -p`）写的是同一个位置、同一份格式 |
| 18 | W18 | 复用 `SecretRedactor` 脱敏 | 自由文本都过 `SecretRedactor.redact`。它只认「键 = 值」、`Bearer …`、URL 里的口令这几种写法，所以另外做了两件事：截断（正文 400 字、工具返回 160 字预览），工具参数解析成 JSON 后按键名整项抹掉口令类字段 |
| 19 | W18 | “并纳入 `Smoke-Intranet.cmd bench`” | 脚本没改：`bench` 跑的是整套 `offline-bench`，用例按目录自动发现 |
| 20 | W18 | —— | 说明没写的保护值：单文件 8MB 上限、只留一份轮转文件（`<id>.1.jsonl`）、写失败即停写、任务之间的空闲回调不记 |
| 21 | W18 | —— | 说明没写三条用例的通过条件。每条的断言写在各自的 `case.yaml` 里，都可机器判定；`EvalEngine` 新增断言类型 `office_contains`（读 docx / pptx 正文再判断） |
| 22 | 收口 | —— | `/config` 的开关总表（`FeatureFlags`）在 12-06 这一轮只收了 `trace.enabled`：W16 的两个开关和说明第 7 节里 W1 / W8 / W10 / W13 的开关都不在里面，`/config` 里查不到来源。收口时补上（`dbd003c`），生效范围按各自的读取点标；不在那张总表里的新键（例如 Phase 1 的 `plugins.scriptTools.readOnlySkipConfirm`、`mcp.ssl.trustStorePassword`）没有动 |

## 4. A/B 对比验证记录

每一项都是“把改动关掉（或换回旧逻辑、改坏素材）→ 新用例失败；恢复 → 通过”，不是只写永远通过的断言。统计口径：
**开关** = 不同的切换点；**转红项** = 关掉之后失败的用例次数（同一用例在不同开关下各算一次）。

| 工作包 | 开关 | 转红 | 转红项 | 用例 |
| --- | --- | --- | --- | --- |
| W16 长期记忆与召回精排 | 48 | 48 | 58 | `AutoDreamExtractorTest`、`MemoryConsolidatorTest`、`MemoryIndexAndRecallTest`、`AgentMemoryRecallTest`、`SessionManagerDreamWiringTest`、`HeadlessLlmRecallWiringTest`、`ConfigTest`、`ProjectMemoryPaneLabelTest` |
| Job 回收竞态修复 | 1 | 1 | 2 | `WindowsJobObjectsTest` 新增的两项。把 `release()` 里的等待关掉：40 次里 39 次退出码被改写、`release` 耗时 0ms，两项全红；恢复 → 全绿 |
| W17 拆解 | — | — | — | 纯重构，没有可切换的行为，不适用 A/B；验证口径是「`src/test` 零改动 + 全量通过」 |
| W18 时间轴（内核） | 19 | 19 | 35 | `SessionTraceTest`、`AgentLoopTraceHooksTest`、`HeadlessTraceWiringTest`、`SessionManagerTraceWiringTest` |
| W18 回放器 | 6 | 6 | 6 | `TraceReplayPaneTest` |
| W18 评测 | 5 | 5 | 6 | `OfflineBenchCasesTest` |
| 收口补漏（`/config` 开关总表） | 2 | 2 | 2 | `ConfigTest.intranetUpgradeSwitchesAreListedInTheConfigCatalogWithShippedDefaults`：去掉目录里的一行、把默认值改错 |

合计 81 个开关，81 个转红（109 项）。开关每次跑完都核对过源码原样恢复（残留备份数 0）。

**W16 的三点说明**

- 第一轮还有第 49 个开关「同文去重」，没有转红。查下来同文去重已经并进近似判断（`nearMatch` 对同文恒真），由 15～18 四批覆盖，没有单独的代码可关，删掉了这个开关。
- 29、34 两批最初各有 1 项是以 `IndexOutOfBounds` 报错的方式红的（测试直接取 `get(-1)`）；把测试改成明确断言后重跑，仍然红。
- 汇总数字更正：提交说明和 `docs/ARCHITECTURE.md` 的 W16 小节当时写的是「56 项」，只数了断言失败、没数上面那 2 项报错；按「失败的用例次数」算是 58 项。架构文档已改，提交说明改不了，以本记录为准。

**W18 的两点说明**

- 改坏素材的三个开关（27～29）会让 A/B 工具在源码目录里留一份 `.abd-bak` 备份，Maven 原样把它拷进了 `target/classes`，构建产物里的旧文件不会被自动清掉。
  第一轮里 28、29 两批因此多红了一项（长上下文用例的「素材恰好 5 份文件」）。那一项不算数：清掉残留后复跑，两批各只有点名的那 1 项红。
  测试也改成了只数 `doc-NN.txt`，以后构建目录里有旧文件也不会误报。
- 关掉 StopGate 埋点那批（17），两条接线测试最初是以 `ArrayIndexOutOfBoundsException: -1` 报错的方式红的（找不到判定就取下标）；
  改成先断言「时间轴里要有判定」后复跑，3 项都以明确断言红。

**W16：48 个开关逐个**（`Extractor` = `AutoDreamExtractorTest`，`Consolidator` = `MemoryConsolidatorTest`，`IndexRecall` = `MemoryIndexAndRecallTest`，`DreamWiring` = `SessionManagerDreamWiringTest`）

| # | 关掉的实现 | 转红的用例 |
| --- | --- | --- |
| 1 | 去掉「真实用户消息 ≥ 4 条」的门槛 | `Extractor.onlySessionsWithEnoughRealUserMessagesAreReadAndTheTriggeringOneIsSkipped` |
| 2 | 非真实用户的消息也计入 | 同 1 |
| 3 | 摘要不过 `SecretRedactor` | `Extractor.digestsAreRedactedAndBounded` |
| 4 | 用户消息不截断（240 → 2400 字） | `Extractor.digestsAreRedactedAndBounded` |
| 5 | 不按「上次整理之后」筛会话 | 同 1 |
| 6 | 读触发整理的那个会话 | 同 1 |
| 7 | 候选类型不校验 | `Extractor.candidatesNeedAVerbatimQuoteAndAKnownType` |
| 8 | 解析时不看置信度下限（0.75） | 同 7 |
| 9 | 摘录在摘要里找不到也认 | 同 7 |
| 10 | 同一批候选不去重 | 同 7 |
| 11 | 解析条数不设上限 | `Extractor.parsingCapsTheBatchToo` |
| 12 | 落库时不看置信度下限 | `Extractor.duplicatesAreSkippedAndNearDuplicatesMergeIntoThePendingCandidate` |
| 13 | 像凭据的内容照样写 | `Extractor.sensitiveLookingCandidatesAreNeverWritten` |
| 15 | 近似判断整体关掉（同文去重也在里面） | 同 12 |
| 16 | 长句的近似阈值改成永不命中 | 同 12、`Extractor.nearDuplicateTellsMinorRewritesFromDifferentStatements` |
| 17 | 已核验 / 普通条目的近似命中不跳过 | 同 12 |
| 18 | 短句的近似阈值改成分母取较长一方 | 同 16 的后一项 |
| 19 | `refines` / `conflicts` 不写指向原条目的 `Details` | `Extractor.refinementsAndContradictionsAreLinkedToTheEntryTheyConcern` |
| 20 | 矛盾项也可以自动核验 | 同 19 |
| 21 | 自动核验门槛 0.9 → 0 | `Extractor.autoApproveOnlyVerifiesHighConfidenceNonConflictingCandidates`、同 19 |
| 22 | 自动核验的开关关着也生效 | 同 21 的前一项、`Extractor.newCandidatesLandInThePendingAreaTaggedWithTheirSourceSession`、同 19 |
| 23 | 落库条数不设上限 | `Extractor.atMostTwelveCandidatesAreWrittenPerRun` |
| 24 | 落库不标「待核验候选」 | 同 12、同 22 的中间一项 |
| 25 | 并入待核验候选时置信度不取高 | 同 12 |
| 26 | 并入时不补「另见会话 X」 | 同 12 |
| 27 | 来源不标成空闲整理（标成轮末候选） | 同 22 的中间一项 |
| 29 | 整理这一步整个不跑 | `Consolidator.theDreamDistillsCandidatesOnlyWhenAGatePassesAndAModelIsGiven`、`Consolidator.theDreamRunsOffTheCallersThreadAndOnlyOncePerProject`、`Consolidator.onlySessionsNewerThanThePreviousRunAreRead` |
| 30 | 「上次整理时间」当成 0 | `Consolidator.onlySessionsNewerThanThePreviousRunAreRead` |
| 31 | 同名项目不互斥 | `Consolidator.theDreamRunsOffTheCallersThreadAndOnlyOncePerProject` |
| 32 | 没有模型也往下走 | 同 31 |
| 33 | 整理线程改名 | 同 31 |
| 34 | 整理器不保存 | 同 29 |
| 35 | 模型一条没挑时不退回词法结果 | `IndexRecall.rerankFallsBackToTheLexicalOrderWhenTheModelDoesNotDecide` |
| 36 | 精排不设「最多 3 条」 | `IndexRecall.rerankFollowsTheModelsOrderAndCapsAtThree` |
| 38 | `AgentLoop` 里精排分支的条件取反 | `AgentMemoryRecallTest.llmRecallReranksOnlyWhenTheSwitchIsOn` |
| 39 | `AgentLoop` 的精排默认值改成开 | 同 38 |
| 40 | 给精排的候选池从 8 条改成 1 条 | 同 38 |
| 41 | 空闲点不排整理 | `DreamWiring.goingIdleSchedulesOneDreamPerWorkspace` |
| 42 | 去掉 5 分钟节流 | 同 41 |
| 43 | 不看 `memory.dream.enabled` | `DreamWiring.withoutAModelOnlyTheIndexIsRebuiltAndTheSwitchTurnsItOff` |
| 44 | 自动核验的值不传给整理 | `DreamWiring.autoApproveVerifiesHighConfidenceCandidatesWhenTurnedOn` |
| 45 | 不取对话的审查角色模型 | `DreamWiring.anIdleConversationIsDreamedWithItsOwnModelAndCandidatesStayPending`、同 44 |
| 46 | 界面会话不把精排开关传给循环 | `DreamWiring.theRerankSwitchIsReadFromTheConfigForEveryConversation` |
| 48 | 已删除的会话也拿来触发整理 | 同 41 |
| 49 | 无界面模式不把精排开关传给循环 | `HeadlessLlmRecallWiringTest.theRerankSwitchReachesTheHeadlessLoop` |
| 50 | `memory.autoApproveVerified` 默认改成 `true` | `ConfigTest.dreamAutoApproveAndLlmRecallAreOffByDefault` |
| 51 | `memory.llmRecall.enabled` 默认改成 `true` | 同 50 |
| 52 | 面板不显示候选来源 | `ProjectMemoryPaneLabelTest.pendingCandidatesShowWhereTheyCameFrom` |

**W18：30 个开关逐个**（`Trace` = `SessionTraceTest`，`Hooks` = `AgentLoopTraceHooksTest`，`Headless` = `HeadlessTraceWiringTest`，`Session` = `SessionManagerTraceWiringTest`，`Pane` = `TraceReplayPaneTest`，`Bench` = `OfflineBenchCasesTest`；1～19 内核、20～24 与 30 回放器、25～29 评测）

| # | 关掉的实现 | 转红的用例 |
| --- | --- | --- |
| 1 | `SessionLoader` 两处 `new AgentLoop` 不挂记录器 | `Session.aConversationTaskLeavesATraceAndDeletingTheConversationRemovesIt` |
| 2 | `HeadlessRunner` 不挂记录器 | `Headless.aHeadlessTaskLeavesACompleteTraceAndTheSwitchTurnsItOff` |
| 3 | `attach` 不看 `trace.enabled` | `Trace.theSwitchOrAnUnwritableWorkspaceNeverBreaksTheHost`、同 2、`Session.turningTheSwitchOffLeavesThePlainControllerAndNoTraceDirectory` |
| 4 | 删会话不删时间轴文件 | 同 1 |
| 5 | 自由文本不过 `SecretRedactor` | `Trace.everyRecordedCallbackBecomesOneRedactedLineAndReadsBackAsOneTask` |
| 6 | 工具参数不按键名清洗 | 同 5 |
| 7 | 口令类键名放宽成「含 `_token`」（会把 `max_tokens` 也抹掉） | 同 5 |
| 8 | 截断上限放大到不截断 | `Trace.freeTextIsClippedAndToolResultsKeepOnlyAHead` |
| 9 | 工具调用与返回不配对 | 同 5、同 8、`Trace.legacyCallbacksWithoutCallIdsAreStillPairedByToolName`、`Trace.parallelToolsArePairedByIdEvenWhenTheyReturnOutOfOrder` |
| 10 | 读回时不按请求切轮 | 同 5、`Trace.roundsAreSplitByRequestEventsAndEachCarriesItsOwnPrefixVerdict`、`Trace.withoutCacheBreakDetectionRoundsSaySoInsteadOfClaimingThePrefixNeverChanged`、同 2、同 1 |
| 11 | 最后一行没写完不标 `truncatedTail` | `Trace.theReaderSkipsGarbageAndAHalfWrittenLastLine` |
| 12 | 工具耗时排序改成升序 | `Pane.theTaskIsLaidOutAsRoundsToolsVerdictsAndChildren` |
| 13 | 空闲回调也开任务（幽灵任务） | `Trace.callbacksBetweenTasksDoNotOpenAPhantomTask`、同 2、同 1 |
| 14 | 8MB 上限不生效 | `Trace.writingStopsAtTheCapWithACutMarkerAndAnOversizedFileIsRotatedAway` |
| 15 | 超限文件不轮转 | 同 14 |
| 16 | `AgentUiTee` 不把统计行转给记录器 | `Trace.theTeeForwardsEveryCallbackExactlyOnceAndCoversTheWholeInterface`、同 2、同 1 |
| 17 | `AgentLoop` 不发 StopGate 判定 | `Hooks.everyStopGateVerdictReachesTheUiWithStatusAndReason`、同 2、同 1 |
| 18 | `AgentLoop` 不发 KV 前缀 | `Hooks.eachRequestReportsWhetherTheStablePrefixChanged`、同 2 |
| 19 | 没骤降但稳定前缀变了的那一支不发 | 同 18 的前一项 |
| 20 | 条形图不画子 Agent 行 | `Pane.theTaskIsLaidOutAsRoundsToolsVerdictsAndChildren` |
| 21 | 播放不推进游标 | `Pane.playingMovesTheCursorAlongTheTimelineAndStopsAtTheEnd` |
| 22 | 「等待首 token」那句说明不显示 | `Pane.replaySaysWhatIsHappeningAtTheCursor` |
| 23 | 事件筛选失效 | `Pane.theEventListFiltersAndASessionWithoutATraceSaysSo` |
| 24 | 右侧栏不接「诊断」页签 | `Pane.theDockWiresThePaneInAsAFifthTabAndClosesIt` |
| 25 | `office_contains` 恒为通过 | `Bench.officeCaseNeedsRealDocumentContentNotJustFiles` |
| 26 | `officeText` 一律返回空串 | 同 25、`Bench.officeContainsReadsDocxAndPptxTextAndNothingElseCounts` |
| 27 | 长上下文素材里删掉一个电子指纹 | `Bench.longContextFixtureIsAboutAHundredThousandTokensAndEveryNeedleIsThereOnce` |
| 28 | 浏览器素材的回执码改成取工号末三位 | `Bench.browserFixtureYieldsTheReceiptCodeOnlyFromTheIframeForm` |
| 29 | CSV 素材里的 588 改成 589 | 同 25 |
| 30 | 让「诊断」页的四张表重新响应表头排序（收口时补的） | `Pane.theTaskIsLaidOutAsRoundsToolsVerdictsAndChildren` |

**写测试时当场抓到的实现错误**（都已修）：口令类键名最初写成「含 `_token`」，测试抓到它会把 `max_tokens` 也抹掉（W18）；
回合结束后补推的上下文统计让记录器多开了一段永远「未结束」的空任务，接线测试抓到（W18）。

## 5. Maven 离线回归数据

命令（每个工作包末跑受影响的套件；阶段末跑全量）：

```
mvn -o -Dmaven.repo.local=<离线仓库> -DargLine="-Djava.io.tmpdir=<临时目录>" [-Dtest=<受影响的套件>] test
```

| 时点 | 范围 | 测试类 | tests | failures | errors | skipped |
| --- | --- | --- | --- | --- | --- | --- |
| Phase 2 末（`223e981`） | 全量 | 620 | 4576 | 0 | 0 | 38 |
| W17 第 1 个提交（`dd170e4`，含 W16 的代码） | 全量，主工作区 | — | — | — | — | — |
| W17 第 2 个（`c120265`） | 全量，worktree | 624 | 4605 | **1** | 0 | 39 |
| `426ee4c` | 全量，worktree | 624 | 4605 | 0 | 0 | 39 |
| `0678628` | 全量，worktree | 624 | 4607 | 0 | 0 | 39 |
| `63852e4`、`d5e6817`、`e9695d1`、`ab4fa8f`、`166c800`、`4ce084c` | 全量，worktree，每个提交各一遍 | 624 | 4607 | 0 | 0 | 39 |
| `3fda0d2`～`66efe2a`（7 个） | `gui.session` 包，每个提交各一遍 | 33 | 226 | 0 | 0 | — |
| `de4171a` | gui 下除 IDE 桥外的全部 | 157 | 971 | 0 | 0 | — |
| `de4171a` | 全量，worktree | 624 | 4607 | 0 | 0 | 39 |
| W18 开发中 | 受影响的套件（`core.agent`、`core.cli`、`core.eval`、`core.config`、`gui.session`，不含 IDE 桥） | 202 | 1553 | 0 | 0 | 8 |
| `b670add`（W18 三个提交之后，11 分） | 全量，主工作区 | 630 | 4639 | 0 | 0 | 38 |
| `dbd003c`（11 分） | 全量，主工作区 | 630 | 4640 | 0 | 0 | 38 |
| `7261714`（第一轮，11 分） | 全量，主工作区 | 630 | 4640 | **2** | 0 | 38 |
| **`7261714`（Phase 3 末，11 分）** | **全量，主工作区** | **630** | **4640** | **0** | **0** | **38** |

- `dd170e4` 那一轮退出码是 0，但当次的分类统计没留下来（汇总脚本解析失败），只有退出码。
- `c120265` 那一轮的 1 个失败是 `HookSystemTest.multipleHooksMergeStrictest` 偶发，查下去是 Job 回收竞态（第 8 节）；`0678628` 修掉之后，后面每个提交的全量里都没有再出现。
- `7261714` 第一轮的 2 个失败都在 `ComputerUseUiaNativeTest`：它会真的启动记事本并定位编辑区，那一刻编辑区的中心点被别的窗口挡住了，
  产品的命中检查如实拒绝定位（报的就是「控件可能被别的窗口挡住」）。这个提交只改了「诊断」页的表头排序，和 Computer Use 无关；
  该类单独重跑 5 项全过，紧接着的整轮重跑也是 0 失败。跑全量时不要在这台机器上同时操作。
- 比 Phase 2 末多 64 项（4576 → 4640）、10 个测试类（620 → 630），没有删测试。
  新增的是 W16 的 29 项、Job 修复的 2 项、W18 的 32 项、收口补漏的 1 项。
- worktree 里的 39 项跳过 = 主工作区的 38 项 + `NativeLibraryBootstrapTest`（它需要已打包的 fat jar 当夹具）。其余 38 项的构成见 Phase 2 记录第 5 节。
- 全量回归会用到桌面（`ComputerUseUiaNativeTest` 会启动记事本，只定位；`BrowserIframeAndCdpInputTest` 用本机 Chrome，无头），跑的时候没有在这台机器上同时操作。
- 测试只打本地的 Mock 进程与 MockWebServer，不往外网发请求。

## 6. 明确未做 / 待内网 Win7 实机验收

**只在单测、Mock 或本机（Windows 11 + 8u514）上验证过，需要在目标环境实测：**

| 项 | 本机验证到哪 | 实机上要看什么 |
| --- | --- | --- |
| W16 候选记忆 | MockWebServer 上的脚本化模型：门槛、摘录校验、去重与合并、落库上限 | **真实模型**提炼出的候选像不像样（用户偏好 / 项目约定 / 排障经验），摘录这道闸门会不会把真候选挡掉；三重门之后一天最多一次的节奏合不合适 |
| W16 召回精排 | 脚本化模型：按编号重排、最多 3 条、挑不出时保留词法结果；界面与无界面的接线 | 内网低延迟模型下多一次侧路请求的延迟和收益（`memory.llmRecall.enabled` 默认关） |
| W16 记忆面板 | 来源标记与计数的单测 | Win7 上的观感：`[候选·dream]` 标记、窗口回到前台自动刷新 |
| W17 拆分 | `src/test` 零改动 + 全量通过 | 没有新界面。真实长任务（多子 Agent、压缩、重试）在拆分后的版本上再跑一遍，确认和之前一致 |
| W18 时间轴 | 单测 + 本地 MockWebServer 的端到端 | 真实任务的时间轴：内网模型报不报缓存命中（不报时 KV 列是「未跟踪」）、StopGate 判定覆盖得到不到、长任务下 8MB 上限与轮转；写入开销对一轮耗时有没有可见影响（没有量过） |
| W18「诊断」页 | JavaFX 控件单测 + 本机截图目视（1120 / 620 两种宽度） | Win7 + JavaFX 8 上的观感（表格列宽、条形图、字体），回放与拖动顺不顺 |
| W18 评测三条 | 断言与素材的单测；**没有真的生成过 docx / pptx，没有起过浏览器** | `Smoke-Intranet.cmd bench` 在内网机上的通过率与耗时。前提：office 要 python 和 python-docx / python-pptx；browser 要启用浏览器插件（Chrome 109）；long-context 要模型窗口不小于约 11 万 token，窗口小的机器会压缩多次 |
| Job 回收竞态修复 | 本机探针 + 单测（把等待关掉，40 次里 39 次退出码被改写） | Win7 上 hook 返回 2（阻断）时多跑几轮，确认每次都是阻断、不再偶发放行 |

**W5 仍然没有执行**（Phase 0 的实机验收项），材料与模板见 Phase 0 记录第 9 节。

**没有做、也不在本阶段范围：**

- `AgentLoop` 没压到 2,000 行（2507）。继续拆要先改 `AgentLoopPhaseContractTest`。
- `MemoryRecall.select` 仍然没有调用方（原有的，W16 没有接它）。
- 时间轴的子 Agent 树只有一层（事件里没有父子关系）；子 Agent 的工具事件没有调用 id，读回时按工具名先后配对；StopGate 判定只在门禁真正评估时才有记录（轮末的过渡叙述走「过早收尾恢复」，到不了门禁）。
- `/config` 的开关总表只补了开发说明第 7 节里的键；更早新增、不在那张总表里的键（例如 Phase 1 的 `plugins.scriptTools.readOnlySkipConfirm`、`mcp.ssl.trustStorePassword`）仍然没有收录。
- 没有打包、没有改版本号。Phase 2 记录第 6 节「没有做」的各项仍然成立。

## 7. 默认值变化与升级影响

新增的配置键：

| 配置键 | 以前 | 现在 | 回退 | 影响 |
| --- | --- | --- | --- | --- |
| `memory.autoApproveVerified` | 无此键 | `false` | 写 `false` | 空闲整理提炼的候选要不要自动核验。开了也只核验置信度 ≥ 0.9 且不矛盾的；关掉（默认）一律进待核验区 |
| `memory.llmRecall.enabled` | 无此键 | `false` | 写 `false` | 召回项目记忆时让审查角色模型再精排一遍，每次多一个侧路请求；关着（默认）不多发任何请求 |
| `trace.enabled` | 无此键 | `true` | 写 `false` | 任务时间轴：在工作目录下写 `.minion/traces/<会话 id>.jsonl`；关掉后不写文件，「诊断」页显示「这个会话还没有时间轴」。新会话生效 |

**行为变了、要注意的地方**（升级前要知道）：

- **任务时间轴默认开着（W18）**：每次任务都会在**工作目录**下写文件，里面有用户输入、工具参数（清洗后）和工具返回的前 160 字；
  无界面模式（`minion -p`）也写。内网如果有“对话内容不落盘”的要求，升级前先设 `trace.enabled=false`。
  脱敏是启发式的（和日志同一套规则），不保证认得出所有口令写法。
- **空闲整理（W16）**：对话空闲 5 分钟后（以及每小时检查时）会试一次整理，过了原有的三重门才真的读会话、发一次侧路请求。
  不想让它跑：原有的 `memory.dream.enabled=false`。
- **Job 回收（`0678628`）**：`WindowsJobObjects.release()` 在根进程已经退出时会多等一小会儿（内核收尾完、至少 2ms）再关句柄，
  避免退出码被改写成 0；进程还活着时行为不变。没有开关。
- **右侧栏（W18）**：多了第五个页签「诊断」；经典界面（`ui.chat.mode=classic`）下右侧栏只有预览页，没有这一页。
- **`/config`（`dbd003c`）**：开关总表多了 9 个条目，`/config` 里能看到它们的默认值、来源和生效范围；不改任何开关的取值。
- **W17**：没有行为变化。

## 8. 顺带修掉的既有缺陷

都是写测试或回归时发现、不在开发说明的任务清单里：

- **`WindowsJobObjects.release()` 的回收竞态**（W6 带进来的，`0678628`）。现象是全量回归里 `HookSystemTest.multipleHooksMergeStrictest`
  偶发失败：两条 hook 都执行了，却既没 `blocked` 也没 `ask`。用探针复现：退出码在 `release()` 之前读到的是 2，之后同一个进程变成 0。
  根因：退出码一可读，JDK 的 `waitFor()` 就会返回，这时内核还在给进程收尾；W6 的 `release()` 紧接着关掉带 `KILL_ON_JOB_CLOSE` 的 Job 句柄，
  内核把刚退出的根进程又终止一次，退出码被改写成 0（关句柄杀掉的进程退出码就是 0）。按 `HookSystem` 的流程约 1% 概率；
  自旋等退出码一可读就 `release()` 时 600 次里 594 次。
  影响：`release()` 之后才读退出码的调用点会把「exit 2 = 阻断」当成放行——10 个调用点里只有 `HookSystem` 是这样，其余 9 个不受影响。
  修法：`release()` 在根进程已退出时先等内核收尾（退出时间记上了，并且至少 2ms）再关句柄；进程还活着时行为不变。
- **本阶段自己留下的两处不一致，收口时补上**：`/config` 的开关总表漏了这一轮的 8 个开关（`dbd003c`）；「诊断」页的四张表点表头会按字符串排序、
  打乱回放顺序（`7261714`）。
