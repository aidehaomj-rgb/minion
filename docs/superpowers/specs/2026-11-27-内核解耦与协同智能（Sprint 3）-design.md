# 内核解耦与协同智能（路线图 Sprint 3）设计

日期：2026-11-27（HEAD f50ce35f，Sprint 1、Sprint 2 代码已提交，全量回归基线 **3205 项 0F/0E/40S/414 类**）
状态：**按用户 2026-11-26 的裁决实施**。原始依据：T14 不等 Win7 实机验收、Sprint 3 就做，仍按“只搬不改”分四步（A1→A2→A3a→A3b），每步与改动前逐用例对照；T15 纠偏走独立入口 `AgentControl child_steer`，不复用团队 `SendMessage`；T16 默认 OFF；T18 零外部依赖。路线图原文：`minion_roadmap_and_ui_plan.md`；本档覆盖 Sprint 3 的 T14、T15、T16、T18。T14 的相位划分与搬移清单沿用[第三批文档](2026-11-22-第三批架构模块化与内网能力增强-design.md) §4（A1–A3b），T16 沿用其 §7 的 D3/D5；本档只写差异与落地细节。前两个 Sprint 的做法与教训见 [Sprint 1 设计文档](2026-11-26-科技感界面与对话流全链路焕新-design.md) 与 [Sprint 2 设计文档](2026-11-26-结果展示与工作台外壳焕新（Sprint 2）-design.md)。

## 1. 现状核查（HEAD 实测）

- **T14**：`AgentLoop.java` 共 4299 行。`runTurn`（2000–3317）1318 行，含 40 个 `break`、28 个 `continue`、2 个 `return`、3 个 `while`、15 个 `try`。流恢复相关的 20 个方法散落在类的三处（171–198、507–529、3315–3782）。压缩围栏三件套（`compactionTicket` / `compressSnapshot` / `adoptCompaction`）在 1237–1355，`compactNow` 在 1725–1752，自动压缩决策（P3）内联在 `runTurn` 的 2170–2243。与第三批文档修订 3 的行号相比整体后移约 40 行，内容一致。
- **T15**：`SubAgentLoop.run()`（146–500）是 `while (true)`，每轮开头做停止检查（168–171），然后发请求（237）、顺序执行本轮工具（472–484），487 行回到循环头。循环内**没有任何补注入入口**；轮与轮之间（上一轮工具结果已入历史、下一次请求尚未发出）是唯一不破坏“工具调用—工具结果相邻”的安全点。主 Agent 这边 `activeChildren`（`AgentLoop:108`）登记着所有运行中的子 Agent 循环（同步、后台、协调三类都在内），`stopSubAgent` 就是靠它找到循环的。`AgentControlTool:40` 把所有 `child_*` 动作交给 `loop.controlChildren`，其中 `child_cancel` 由 `AgentLoop` 自己处理，其余转给 `ChildTaskHost.control`。
- **T16**：`LlmClient` **没有任何按次限时限 token 的入口**——`max_tokens` 与思考开关是客户端级状态，唯一的限时调用是 `DeepSeekClient.reviewStop` 内部自己做的（非流式、30 秒、1024 token）。`SideQuery.complete` 是无超时的静态工具（最多 2 次）。`config.properties` 里没有任何 `intent.*` 键，已有的 `intent.clarify.policy` / `intent.ledger.dedupe` 只存在于 `Config` 取值器与 `FeatureFlags` 目录。交互式回合入口是 `runUserTurn(input, images, forceNewTask)`（1966），新任务与否（`newTask`）要到 `runTurn` 的 2015 行才确定。
- **T16 的既有缺陷（调查中发现）**：只读守卫 `ToolExecutionGuard.readOnly` 按白名单判定，计划回合里 `Write`（**包括** `PlanModeTools` 的 Javadoc 写明“计划模式下唯一允许写入”的计划文件）、`ExitPlanMode`、`AskUserQuestion`、`EnterPlanMode` 全部被拒；系统提示里也没有告诉过模型计划文件的路径。也就是说进了计划模式后，模型写不了计划、交不了审批、也提不了问。`AgentLoopTest.planModeBlocksMutationTools` 只锁定“变更类工具被拒”，没有任何测试覆盖这条通道能否走通。
- **T18**：`CodeIndexTool`（233 行）对 java/py/js/ts 做词法的 `symbols` / `references` / `impact`，按需扫描、无缓存、全工具只读，已在只读守卫白名单里。仓库没有任何解析器库（无 javaparser / antlr / tree-sitter / sqlite-jdbc），可用的是正则 + JDK 的 zip/DOM + pdfbox 2.0.30。`DocumentTool.inspect` 对 PDF 只返回页数与是否加密，对 Office 文件与 `extract` 一样只出纯文本，**没有章节树、没有表头类型**。`XlsxPreview`（zip + DOM 解析，不依赖 JavaFX）在 `gui.artifact` 包里，core 不能反向依赖。

## 2. 总体设计

### 2.1 T14 `AgentLoop` 三步解耦（只搬不改）

总原则不变：**方法体逐字、逻辑零修改、同签名委托、现有测试与调用方一行不改**；依赖方向单向（Policy/Service → Host ← AgentLoop）。四个切片各自独立提交、各自做改动前后逐用例对照。

**(a) A1 `StreamRecoveryPolicy`**（与第三批文档的两处差异）

- 文档写的是 `AgentLoop implements RecoveryHost`。实际落地改为 **`AgentLoop` 内部的匿名 `RecoveryHost`**：这样搬走的方法体里用到的私有成员仍保持私有，`AgentLoop` 的类声明与公开 API 一个字不变。`recoveryHost` 与 `streamRecovery` 两个字段插在 `lengthEscalationUsed` 之后。
- `RecoveryHost` 的成员以搬移方法体**实际用到**的协作面为准，共 14 个：`session()`、`contextManager()`、`llmClient()`、`ui()`、`appendLive`、`visionRejectionSink`、`llmDefaultMaxTokensCap`、`llmEscalatedMaxTokens`、`markLengthEscalationUsed`、`notifyCompressing`、`compressSnapshot`、`adoptCompaction`、`pushContextStats`、`discardCompactionTicket`。搬移用脚本按字节做（行号表逐块断言，改写只做接收者替换），不手抄。
- `AgentLoop` 里留同签名一行委托的有：`isImageRejection`、`historyHasImages`、`recoverFromImageRejection`、`isOverload`、`escalateMaxTokens`、`isTransientError`、`isContextOverflow`、`recoverFromContextOverflow`、`noOutputYet`、`recoverFromSilentResponses`、`compressStalledLongContext`、`hasVisibleText`、`repeatedControlAction`、`buildNoActionRecoveryHint`、`buildMalformedToolRecoveryHint`、`imageRequestError`。只有被搬走的代码自己调用的三个（`markVisionUnsupported`、`normalizedArgsDigest`、`canonicalJson`）不留委托。`static` 保持 `static`。

**(b) A2 `CompactionService`**

- 搬移：围栏三件套（`compactionTicket`、`CompactionTicket`、`compressSnapshot`、`adoptCompaction`）、`compactNow` 的方法体、`runTurn` P3 的自动压缩决策。P3 原位只剩一行 `maybeAutoCompact(...)`。
- **留在 `AgentLoop`、作为宿主钩子**：`notifyCompressing` 与 `pushContextStats`——它们改的是 `compressionStartedNanos`、`phaseTimings` 这些循环自己的计时状态。`runTurn` 与工具批里读围栏票的点经同签名委托走服务，围栏不拆散。
- PreCompact / PostCompact Hook、sessionMemory 辅助、熔断计数的**触发顺序与条件逐字不变**；`ContextManager` 本体、150K 目标、keep-window、`compressForRecovery` 语义不动。P3 里的 `continue`（票已失效则重进本轮）由返回值显式带回。

**(c) A3a `runTurn` 相位方法化** 与 **(d) A3b 完成门禁**

- 类内新增五个私有相位方法，对应路线图说的 `prepareTurnContext` / `executeModelAndTools` / `evaluateCompletionGate`：`prepareTurn`（P1）、`callLlmWithRetry`（P5）、`classifyStreamOutcome`（P6）、`dispatchToolBatch`（P8）、`evaluateCompletionGate`（P7）。`runTurn` 保留循环头（P2）、指令注入（P4）、相位编排与出口映射。
- **出口表先行**：P5/P6/P7/P8 的每个 `break` / `continue` / `return` 先编号造表（行号 → 它跳出的是哪一层 → 语义 → 对应结果对象的哪个字段），表完整了才动刀。`break` 跳主循环与跳内层重试循环在文本上长得一样，这是本项最容易出错的地方，所以用脚本按括号栈判定目标，再人工复核。
- 参数显式传入、结果用小对象带回（`LlmCallOutcome` / `StreamOutcome` / `GateOutcome`），**不引入共享可变 `TurnContext` 大对象**。切片内每个方法体逐字，只改出口形态。
- 顺序 P8 → P5 → P6（出口少的先）→ 最后 P7 单独提交。P7 是 `StopGate` 快照、directModeAnswer、no_progress、Stop Hook 时序、token 预算裁决、统一结束状态机级联所在，是风险集中点；A/B 不干净就整提交回退，门禁保留内联，不影响 A3a 成果。

### 2.2 T15 子 Agent 运行期纠偏

- **`SubAgentLoop`**：新增线程安全的补充指令队列（有界 32 条，每条截到 4000 字）与 `offerSteering(text, fromUser)`。`run()` 在**每轮开头的停止检查之后、发请求之前**把队列里的指令依次追加进历史，位置在上一轮工具结果之后——这是唯一不把用户消息插进“工具调用—工具结果”中间的安全点。工具批次执行中到达的指令要等本批跑完才生效（不在两个工具之间插）。没有指令入队时，请求序列与改动前逐字节相同。
- **来源如实标记**：用户在卡片里发的，是 `userAuthored=true` / `REAL_USER` 的补充消息；主 Agent 经工具发的，是 `userAuthored=false` 的补充消息，正文带「[协调补充]」前缀。两者都是 USER 角色的 `supplement` 消息。
- **主 Agent 侧**：`AgentLoop.steerSubAgent(id, text)` 到 `activeChildren` 里找运行中的循环并入队；子 Agent 不在运行（未启动、已返回、已取消）时如实返回“未送达”，不假装成功、也不排到重试里。送达的指令同时记到 `TaskState.Child` 的新增字段 `steers`（只增不改，上限 20 条），卡片与 `child_status` 据此显示“已补充 N 条”。
- **工具入口**：`AgentControl` 新增 `child_steer(childId, note)`，在 `AgentLoop.controlChildren` 里先于 `ChildTaskHost.control` 分流（与 `child_cancel` 同一位置），沿用 schema 里已有的 `childId`、`note`。参数缺失、子 Agent 不在运行、队列已满都返回无副作用的错误并说明下一步。同一指令重复发送会被现有的控制循环指纹判为重复动作。
- **用户入口**：子 Agent 卡片的详情弹窗增加一行「补充指令」输入框 + 发送（回车等同），仅在该子 Agent 运行中可用；结果以系统行回到弹窗。
- **不做**：“Team 看板接线”。仓库没有 Team 看板界面，纠偏也不经 `SendMessage`，可见性由子 Agent 卡片承担（条数 + 弹窗里的送达记录）。

### 2.3 T16 意图守卫与计划建议（默认 OFF）

**(a) 配置**：`intent.guard.mode`（`OFF` / `HINT` / `GATE`，默认 `OFF`，非法值回落 `OFF`）与 `intent.guard.timeoutMs`（默认 3000，夹在 500–3000 之间——“硬超时 ≤3s”是设计约束，不做放宽）。两个键写进 `config.properties` 与 `FeatureFlags` 目录（否则 `/doctor` 会报未知键）。

**(b) 预算化的模型调用**：`LlmClient` 新增 `quickComplete(messages, systemPrompt, maxTokens, timeoutMillis)`。默认实现把 `completeChat` 放到独立线程限时等待，超时即取消并抛 `LlmException(TIMEOUT)`——它不保证 token 上限与思考关闭，只保证不超时。`DeepSeekClient` 覆写为真正的非流式短调用：思考关闭、`max_tokens` 取传入值、`call.timeout()` 取传入值、请求体上限 64K，并登记到客户端的在途调用表以便 `cancel()` 能一并取消。做法与 `reviewStop` 一致，不改既有任何调用路径。

**(c) `IntentGuard`**（core/agent，包内可见）：

- **廉价预筛**（命中任一即跳过，零模型开销）：带明确文件路径 / 盘符 / UNC；命令样文本；问候、致谢、12 字以内的短句；只有只读动词（看 / 读 / 列出 / 搜索 / 查）而没有写动词；非交互式回合（定时、子 Agent、自动续接）。只有“写动词（实现 / 修改 / 优化 / 重构 / 迁移 / 新增 / 开发 / 编写 / 改造 / 删除 / 重建 / 升级 / 接入）且没有具体路径”的请求才进模型分类。
- **分类**：一次 `quickComplete`，`max_tokens=128`、思考关闭、硬超时 3 秒。要求模型只输出一个 JSON：`ambiguous`（存在会导致返工的歧义）、`complex`（跨多文件改造或多阶段报告）、`missing[]`、`questions[]`（可直接向用户提的选择题，最多 3 条）、`reason`。解析失败、超时、异常一律返回 `null`，视同“无歧义”照常执行。
- **触发**：仅交互式新任务，每任务一次。因为“是不是新任务”要到 `runTurn` 里才确定，做法是：在 `runUserTurn` 入口（`UserPromptSubmit` Hook 通过之后）**异步**发起分类，`runTurn` 里确定 `newTask && !automatic` 后才在剩余预算内等它的结果；不是新任务就把结果丢弃。默认 `OFF` 时这段代码根本不执行。

**(d) 两档行为**：

- `HINT`：有歧义时，经现有的请求内提示通道（与 `lengthContinuationHint` 同一位置）给模型加一句提示——“意图检查发现可能缺失：…；如确属关键，先用 AskUserQuestion 确认（每次一问、选择题优先），否则采用合理默认并简短说明”。**只提示不拦截**，工具不受任何影响；提示在本任务内持续到用户回答过提问或下一个新任务开始。
- `GATE`：软武装。有歧义时给本任务立一个“待澄清”标记；此后每次**有副作用的工具调用**在 `runOneTool` 的前置检查处返回可操作的错误（列出缺失项与建议问题，让模型改用 `AskUserQuestion`）。位置在 PreToolUse Hook 之后、ConfirmGate 之前——用户不该先被要求确认一个随后会被拒的操作。**不改 ConfirmGate 的任何分类**，是叠加的前置检查。
- 解除条件（任一）：`AskUserQuestion` 得到答复；用户明示“直接做”（输入或补充里出现“直接做 / 直接执行 / 直接开始 / 直接动手 / 不用确认 / 无需确认”）；武装之后用户在同一任务里又发了任何补充或新消息；新任务开始。有副作用的判定复用 `ToolExecutionGuard.readOnly` 取反，`AskUserQuestion` 本身永远放行。

**(e) 计划模式通道修复**（上面 §1 的既有缺陷，窄改动）：

- `ToolExecutionGuard`：`AskUserQuestion`、`EnterPlanMode`、`ExitPlanMode` 归为只读；`Write` / `Edit` 的目标**恰好是本会话计划文件**时放行（守卫新增一个可选的计划文件路径，由 `AgentLoop` 构造时设置；路径仍走原有的路径检查与写确认）。其他文件在计划回合里照旧被拒。
- 系统提示在计划模式下给出计划文件路径与“写好后调用 `ExitPlanMode` 交付审批”的说明。
- 这项修复独立于开关：即使用户从不开意图守卫，`/plan` 也因此能真正走通。

**(f) 非阻塞建议条**（D5）：`ambiguous` 或 `complex` 为真且是交互式新任务时，输入舱上方出现一条建议——“这个任务涉及多文件改造 / 多个阶段，建议先以只读规划模式对齐步骤”，两个按钮：

- 「停止并进入计划模式」：中断当前回合、`/plan` 武装计划模式、把原请求原样重新发一次（计划回合只读）。按钮文字明说会停止，不替用户做决定。
- 「继续执行」：收起建议条；`GATE` 模式下等同用户明示“直接做”。

建议条本身**绝不自动切换 `ExecutionMode`**。通知链路是新增的 `AgentUi` / `SessionManager.Listener` 缺省方法，旧实现不受影响。`proactive` 澄清策略下的提示词第 2 条追加一句“大型或歧义任务可先 EnterPlanMode……审批后再动手”（`conservative` 默认文案不变）。

### 2.4 T18 RepoMap 与 DocSchemaIndex

**(a) RepoMap = `CodeIndex` 新增 `action=map`**（不新建工具）：

- 对 `path`（目录或文件，默认工作区）做一次受限扫描（沿用 `CodeIndex` 现有的遍历、`.gitignore` 过滤与各类上限），收集各语言的顶层符号定义：java / py / js / ts 复用现有定义正则，**新增 SQL**（`CREATE TABLE / VIEW / INDEX / FUNCTION / PROCEDURE / SEQUENCE / TRIGGER`，引用为 `FROM / JOIN / INTO / UPDATE / REFERENCES`）。
- **引用热度** = 每个符号名在全部已扫描文件里作为整词出现的次数（入度）。输出按入度排序的热点文件与热点符号（文件 → 入度 → 主要符号），外加入度为 0 的孤儿符号。格式与 `CodeIndex` 其他动作一致（JSON），条数受 `max_entries` 限制。
- **缓存**：进程内 LRU，键是“根路径 + 已扫描文件的内容哈希清单”。每次调用都要读文件算哈希，省的是解析与统计；文件内容变了键就变，不存在“大小与修改时间都没变但内容变了”的陈旧问题（现有 `CodeIndexToolTest` 对这一点有明确要求）。不落盘。
- `CodeIndex` 已在只读守卫白名单里；新增动作只需补工具描述，以及核实各处按动作列出的清单。纯进程内正则，没有外部子进程、没有插件，不涉及 TrustGate。

**(b) DocSchemaIndex**：

- core 侧新类（`core/tools/data/DocSchemaIndex`），零新依赖：
  - `.docx`：章节树（按样式的 `outlineLvl` 识别，带层级编号，上限 400 条）+ 段落 / 表格 / 图片数量。
  - `.pptx`：页数与各页标题（上限 60 页）。
  - `.xlsx / .xlsm`：每个工作表的表头行、各行数、每列的类型推断（整数 / 小数 / 日期 / 文本 / 空，取前 200 行）与样例值。
  - `.pdf`：页数、是否加密、有无文字层、书签大纲（pdfbox，深度 4、上限 200 条）。
- **模型入口**：`Document` 新增只读动作 `schema`。`path` 是文件 → 该文件的完整结构；`path` 是目录 → 目录下文档（上限 200 份、忽略 `.minion`）的结构摘要。路径检查与现有读动作相同。
- **缓存与后台预热**：结果缓存在 `<工作区>/.minion/cache/docschema/`（键为路径 + 大小 + 修改时间的哈希，临时文件 + 原子替换写入，单目录最多 64 个条目）。工作区面板打开一个根目录时（`WorkspaceFilesPane.showRoot`），在守护线程里对根目录下的文档做一次预热（总预算 30 秒、单文档 5 秒、超过 50MB 的跳过），同一根目录不重复预热，失败只记诊断日志。没有预热到时工具按需提取并回填缓存。
- `.xlsx` 的解析在 core 里另写一份最小的（zip + DOM，只读到表头与前 200 行），不去动 `gui.artifact.XlsxPreview`：那个类有界面测试锁着，跨包搬移的收益抵不上风险。

## 3. 测试与验收

- **T14**：每步改动前先跑特征化套件留证，改动后重跑，逐用例比对 `类#方法 状态`（A1 已留证：11 个套件 191 项）。A1 的套件：AgentActionRecoveryV27Test、AgentHttpActionRecoveryV27Test、LengthEscalationBudgetTest、ModelFallbackTest、AgentContinuationV26Test、ImageContextLoopTest、ReliabilityFeaturesTest、UnifiedEndStateMachineTest、AgentLoopTest、TurnSemanticsTest、UnifiedStopLoopTest。A2：AgentLoopCompactTest、AgentLoopCompactionFenceTest、AutocompactAndRestoreTest、SessionMemoryCompactTest、TaskScopedCompactionTest、MicrocompactTest、ContextManagerTest。A3a/A3b：第三批文档列的 19 个套件（含 StopGateTest、StopAdjudicatorCharacterizationTest、UnifiedEndStateMachineTest、UnifiedStopLoopTest、ControlLoopGuardTest、BackgroundChildAgentTest）。新增 `StreamRecoveryPolicyTest`（假宿主独立单测 + 委托等价）、`CompactionServiceFenceTest`；A3a/A3b 以“现有套件未经修改全绿 + A/B 一致”为判据，另加出口表的单元断言（每个结果对象的出口字段取值）。
- **T15**：新增 `SubAgentLoopSteeringTest`（第二轮请求里指令出现在工具结果之后；无指令时请求序列不变；队列上限与截断；来源标记）、`ChildSteerToolTest`（主模型对运行中的后台子 Agent 发 `child_steer` → 子 Agent 下一轮收到；子 Agent 不在运行 / 参数缺失 → 无副作用错误；`steers` 记录）、卡片测试补“运行中才可输入”。受影响旧套件未经修改必须全绿：SubAgentLoopTest、BackgroundChildAgentTest、CoordinatedChildHostTest、ChildTaskCoordinatorFTest、ControlLoopGuardTest、ChildConcurrencyConfigTest、AgentsCardTest。
- **T16**：新增 `IntentGuardTest`（预筛各分支零调用；歧义 / 明确 / 复杂分类；超时与异常返回 null；解析失败容错）、`IntentGuardWiringTest`（`OFF` 时零行为变化——特征化；`HINT` 注入且工具不受拦；`GATE` 先问后写放行 / 先写被拒 / 明示直接做放行 / 补充后放行；定时与续接回合不触发；非新任务丢弃结果）、`QuickCompleteTest`（默认实现超时取消；`DeepSeekClient` 覆写的请求体与非流式参数）、计划通道修复的用例（计划回合里计划文件可写、其他文件仍被拒、`AskUserQuestion` / `ExitPlanMode` 可用）、建议条的触发 / 不触发 / 模式未被自动切换。受影响旧套件未经修改必须全绿：SideQueryTest、ClarifyPolicyContractTest、ExecutionModeTest、SubAgentPlanModeTest、HookSemanticsTest、QaLedgerTest、AgentLoopSteeringTest、InputView*Test、AskQuestionCardTest。
- **T18**：新增 `RepoMapTest`（各语言符号定义与入度、SQL、孤儿符号、上限与截断、内容变了缓存失效、非法路径）、`DocSchemaIndexTest`（docx 章节树、xlsx 表头与类型、pdf 大纲、缓存命中与失效、损坏文件不抛异常）。受影响旧套件未经修改必须全绿：CodeIndexToolTest、DataToolsTest、PdfWorkflowTest、DocumentPreviewLoaderTest、WorkbookPreviewViewTest。
- **全量回归**：每个提交在独立工作树里对提交后的代码跑 `mvn -o clean test`，门禁 ≥3205 项、0F/0E、跳过数不新增。回归期间主工作树不跑任何测试、`taskkill`、`sleep`。
- **人工验收（用户）**：开发机截图 + 办公机 Win7。T14 是纯重构，无界面变化，以回归为准；T15 子 Agent 卡片的补充指令；T16 开到 `HINT` / `GATE` 后的建议条与拦截（内网小模型往返延迟 P95 大于 3 秒时不建议开启）；T18 在一个真实项目与一个多表 Excel 的工作区上看 `map` 与 `schema` 的输出是否有用。

## 4. 实施顺序

每项独立提交（中文 conventional commit）：设计 → T14-A1 → T14-A2 → T14-A3a → T14-A3b → T15 → T16 计划通道修复 → T16 `IntentGuard` 核心（默认 OFF）→ T16 建议条与提示词 → T18 RepoMap → T18 DocSchemaIndex → README 与本档同步。T14 任一步 A/B 不一致，先回退排查，不带病推进；A3b 回退不影响 A3a。

## 5. do-not-touch

`StopGate` / 统一结束状态机语义与裁决顺序、控制循环指纹、子 Agent 派发与后台等待 / 复核证据语义、`ConfirmGate` 13 步裁决与 H2 权限优先级、`AskUserQuestion` 的挂起与回答链路（修复的只是它在计划回合里能否被调用）、`EventList` 的分页 / 裁剪 / 引导回执索引、`MessageTextArea` 的高度与焦点治理、classic 模式下的 `ChatView` / `TitleBar` / `tabsBar` / 输入框宽度规则、`keybindings.json` 覆盖机制、`ContextManager` 本体与 150K 压缩目标、`CheckpointStore.restore / restoreGroup` 语义、`SubAgentLoop` 现有的轮次与停止语义（只加“轮开头消费队列”一处）、既有 7 套主题 + cyber 的令牌取值。参考源码 `D:\qoder\项目开发\claude-code-main\src` 只读，不复制、不打包。

## 6. 实施记录（2026-11-28 补）

### 6.1 提交与全量回归

每个提交都在独立工作树里对该提交跑 `mvn -o clean test`，门禁为项数不少于上一个提交、0 失败 0 错误、跳过数不新增（始终 40 项环境跳过）。起点基线 3205 项 / 414 类。

| 切片 | 提交 | 全量回归（项 / 类） |
|---|---|---|
| T14-A1 `StreamRecoveryPolicy` | `673b5796` | 3227 / 415 |
| T14-A2 `CompactionService` | `e0d7a824` | 3244 / 416 |
| T14-A3a `runTurn` 相位方法 | `b06e7366` | 3244 / 416 |
| T14-A3b 完成门禁 | `98701d28` | 3248 / 417 |
| T14 收尾 `finishTurn` | `f44a491b` | 3249 / 417 |
| T15 `child_steer` | `56ed8224` | 3263 / 419 |
| T16 计划模式通道修复 | `90964eae` | 3267 / 420 |
| T16 `IntentGuard`（默认 OFF） | `689563c8` | 3287 / 423 |
| T16 建议条与提示词 | `691ca571` | 3293 / 425 |
| T18 RepoMap | `cbc68a87` | 3302 / 426 |
| 审查修复①（T14 收尾、T15） | `8bd1bd54` | 3305 / 426 |
| 审查修复②（T16 内核与界面） | `581acd30` | 3316 / 427 |
| 审查修复③（RepoMap） | `17f2d9ae` | 3320 / 427 |
| T18 DocSchemaIndex（含审查修复④） | `d5f59c64` | 3332 / 428 |

### 6.2 与前文设计的差异

**T14**
- `RecoveryHost` 是 `AgentLoop` 内部的匿名类（14 个成员），不是 `AgentLoop implements RecoveryHost`——搬走的方法体里用到的私有成员保持私有，类的声明与公开 API 一字未动。
- 结果对象实际叫 `ModelResponse` / `StreamOutcome` / `GateOutcome`（不是 `LlmCallOutcome`），调模型的相位叫 `callModelWithRetry`。相位方法里赋值的循环变量由 `runTurn` 在 `finally` 里写回，相位抛异常也不丢。
- P1 拆成 `prepareTurn` 与 `admitUserInput`（11 个回合级声明夹在中间）；P5 拆成 p1 + p1b。A3b 之后又提取了 `finishTurn`，`runTurn` 从 1318 行降到 215 行（约定不超过 250 行），`AgentLoop` 从 4299 行降到 4126 行。
- 新增 `AgentLoopPhaseContractTest`：出口计数（每个相位的结束 / 重进 / 内层出口数）、`runTurn` 对每个相位的两种出口都有映射、相位赋值的字段集合与写回逐一对上。搬移用脚本按行做，并另写一套独立实现的还原校验逐字节比对（脚本自己记录的“改了什么”不能当校验——它抓到过两个真错误）。

**T15**
- “已送达”改为“已排入”：补充只在子 Agent 的下一个轮间安全点才生效；子 Agent 已返回后不再接收；结束时没轮到处理的指令如实提示“未生效”，不悄悄丢掉。`steerSubAgent` 可能在界面线程上被调用，不做整份会话落盘。明细弹窗换对象或关闭时清掉没发出去的草稿。

**T16**
- 实施后做了一轮代码审查，查出三处真问题并修掉（`581acd30`）：① 提问若走了问题台账缓存（`intent.ledger.dedupe` 默认开启）没经 `answerAskUser`，闸门不解除——现在澄清类工具（`AskUserQuestion` / `EnterPlanMode` / `ExitPlanMode`）成功即视为用户已表态，闸门也永远不拦它们；② “停止并进入计划模式”重发的请求会被再判一次并武装闸门，连写计划文件、`ExitPlanMode` 都过不去，建议条还会再弹一次——计划回合现在只把提示给模型，不武装、不通知界面；③ 预筛认不出紧贴中文的文件名（“把报告.docx改一下”）、把网址当成相对路径。
- 闸门武装期间用户的下一句话一律当作澄清、不再送检（否则会被这条回答重新武装）；沿用到原任务的续接（“继续”）不花这次小调用；定时回合与自动续接不触发。
- 检查用会话自己的模型客户端（原先每次新建一整套客户端并泄漏一条登记）。`max_tokens` 从 128 提到 256 并收紧各字段额度，`quickComplete` 核对 `finish_reason`，截断的半截 JSON 按“没有结论”处理。
- 接线（9 个字段、8 个方法）收进 `core/agent/IntentGate`，`AgentLoop` 只在几个安全点各调一行；中断、关闭、换档时取消挂起的检查并清掉提示与闸门。
- 计划文件的相对路径按写工具实际使用的 `cwd` 解析（`cd` 之后不能把写到别处的同名文件当成计划文件放行）。
- 建议条按钮用样式表里真实存在的 `btn-guide-now`；回合已结束就不再显示建议条，`restartInPlanMode` 也不做任何事。

**T18 RepoMap**
- 只认“对外可见的骨架”：Java = 类型声明 + 带修饰符的成员（任何嵌套层级）+ 顶层类型里不带修饰符的成员与构造函数（按花括号深度与方法体里的局部变量区分），不认局部变量与参数；构造函数与类型同名时不重复计一个定义。真实仓库冒烟后加了泛用名过滤（同名成员定义在超过 3 个文件里就是泛用名，类型名放宽到 12 个）。
- 热点榜只列入度大于 0 的名字，0 入度的记在 `orphans`；同名类型在多个文件里都有定义时（`TeamMailbox` 里嵌套的 `Message`），入度只记给“文件名 = 类型名”的那个文件。
- 审查修复（`17f2d9ae`）：SQL 改用 SQL 方言掩码（原先行注释里的撇号会吞掉后面的建表语句、块注释里的表名被算成入度）；`CREATE TABLE dbo.t_order` 只取最后一段；成员声明正则在“注释块被掩码成的大片空行”上退化成平方级；真实路径校验改为只对目录做、文件继承所在目录的结果；缓存命中时只读文件算哈希、不再解码；总字节上限 64MB、单文件 2MB。
- 实测：minion 自己的仓库 972 个文件 / 8.2MB，首次约 4.5 秒，缓存命中约 0.2 秒。

**T18 DocSchemaIndex**
- 缓存目录是 `<工作区>/.minion/cache/doc-schema/`，上限 256 个条目（设计写的是 64——小于单次摘要的 200 份上限，大目录每轮都会把上一轮挤出去，命中率恒为 0）；文件带版本行与结束行，写到一半的视同未命中；按最近使用淘汰。
- 预热入口改在输入舱绑定会话处（`InputView.bindSession`，即“打开工作区”）：设计里写的 `WorkspaceFilesPane.showRoot` 在生产环境里没有调用方。固定两个工作线程（解析库不理会中断，卡住的文档最多占住两个线程），同一根目录 10 分钟内不重复。
- Excel 的工作表与共享字符串按 StAX 流读取（设计写的是 zip + DOM）：只解析表头与其后 200 行，其余行只计数，不再把几十 MB 的部件建成 DOM；没有 `r` 属性的单元格接着上一个排；注音文字不算单元格内容；一张表或一页坏了不拖垮整份文档。
- PPT 按 `presentation.xml` 的页序；Word 样式沿 `basedOn` 继承标题级别；数字格式里的 `[Red]` 不再被当成日期，补上东亚本地化的内置日期格式号；PDF 折叠的书签也能读出子项。目录摘要 20 秒预算，到点后剩下的只列文件名。工作区之外经批准才读的文件不写缓存。
- “Team 看板接线”未做（仓库没有 Team 看板界面，可见性由子 Agent 卡片承担）。

### 6.3 待人工验收（办公室 Win7 实机）

- T15：子 Agent 卡片详情弹窗里的“补充指令”输入行（只在运行中显示），补充在下一轮生效，系统行的“已排入 / 未排入”文案。
- T16：`intent.guard.mode=HINT` / `GATE` 下的建议条与拦截。内网小模型往返 P95 大于 3 秒时不建议开 `GATE`（超时一律按“没有结论”放行，闸门等于不开）。
- T18：在一个真实项目上执行 `CodeIndex action=map`、在一个多表 Excel 工作区上执行 `Document action=schema`，看输出是否有用；打开含大量文档的工作区时预热对老机器的影响。

### 6.4 已知边界与后续

- 词法近似的固有局限：RepoMap 同名即合并、不区分 import 别名与重载；`NOISE` 名单会滤掉恰好叫 `read` / `build` / `execute` 的真实入口。
- 审查中记下、本轮未动的既有性能点：每轮对整份历史重新 `estimate`、每轮重建工具 schema 并算 SHA-256、每轮在 `recallForRequest` / `globalProfileHint` 里读盘、完成门禁里正则重复编译；`CodeIndexTool` 的 symbols/references/impact 仍对每个条目做真实路径校验。
- `DocSchemaReader` 与 `gui.artifact.XlsxPreview` 各有一份 OOXML 的共享字符串 / 关系 / 安全 XML 解析（跨包搬移的收益抵不上风险，暂不合并）。
- 时间敏感的用例在并行负载下偶发失败（`AgentLoopTest.rateLimit_exhausted_stopsWithSummary`、`CoordinatedChildHostTest.scopedWorkerCannotWriteAnotherWorkersFile`）：同一提交静默重跑即全绿。回归期间主工作树不编译。
- T08 的回滚确认方式仍待用户表态（见 Sprint 2 设计文档）。
