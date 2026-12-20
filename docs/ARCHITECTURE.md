# minion 架构 — 功能类路径

> 后续开发的类路径与扩展点指引。开发规约见 [CONVENTIONS.md](CONVENTIONS.md)，用户使用见 [README.md](../README.md)。
> 若本文与代码不一致，以代码为准并更新本文。

## 1. 包结构总览

```
com.minion
├── Boot                    自举启动器（shade 打包入口）：PRISM/控制台/JDK8 探测与重启，--relaunched 防循环；重启时转发启动脚本的 JVM 选项并补资源兜底默认值
├── CrashDiagnostics        崩溃可诊断性：stdout/stderr 落盘、未捕获异常写 logs/uncaught-*.log、堆转储目录；GUI 启动路径安装，CLI 不装
├── Main                    入口：装配配置/技能/可插拔工具/MCP/GUI，启动 JavaFX 主窗口（GUI 默认；CLI/SDK 经 Boot 分流为附加入口）
├── gui/                    JavaFX 界面：主窗口、侧栏、聊天渲染、输入、弹窗、确认、图标、会话管理、plugin/（工具页与配置弹窗）
└── core/
    ├── agent/              AgentLoop（主循环）、SubAgentLoop（子 agent）、Session、TodoList、SystemPromptBuilder、TitleGenerator、RetryPolicy（指数退避+抖动长重试策略，尊重 Retry-After）、RetryProgress（重试进度值对象）
    ├── llm/                DeepSeekClient（SSE 流式，内置 deepseek/qwen 思考参数适配）、Message、ImagePart（图片内容块，content 数组化）、ToolCall、Usage、UsageTracker
    ├── tools/              Tool 接口、ToolRegistry（带插件 gate）、13 个内置工具、db/（只读数据库）、plugin/（可插拔工具）、browser/、mcp/（McpProxyTool）、PathsGuard
    ├── mcp/                MCP 客户端：McpManager（状态机/惰性连接/路由/退避重连/熔断）、AjMcpClient（aj-mcp-client 包装 + 协议协商/Roots/list_changed/elicitation）、McpStdioTransport / McpStreamableHttpTransport / McpLegacySseTransport（2026-12-07 W10 自有传输）、McpSsl（企业根证书）、McpCommands、McpJson、McpStore（mcp.json）、McpServer
    ├── skills/             SkillManager（scanTree 递归扫描）、SkillSet（内置+项目合并快照）、Skill（YAML frontmatter 解析）
    ├── context/            ContextManager、TokenCounter
    ├── storage/            SessionStore
    └── config/             Config、WorkspaceManager、ModelManager（workspace.json / model.json）、WorkspacePaths（相对路径按项目路径解析）
```

## 2. 各包职责与关键类

### com.minion（根）

- `Boot`：shade 打包入口（自举启动器：PRISM/控制台/JDK8 探测与重启，--relaunched 防循环），直启或子进程调用 `Main` 进入正常装配。从 jar 启动时经 `JdkResolver` 重启子进程：转发父进程的 `-X/-XX/-D/javaagent` 选项（唯一排除 `file.encoding`——隐藏控制台路径下它从来没生效过，应用一直按平台默认编码运行），再按 jar 同目录 `config.properties` 的 `boot.*` 补默认值（`boot.heap.minMB=512`、`boot.heap.maxMB=1536`、`boot.metaspace.maxMB=256`、`boot.oom.heapDump=true`、`boot.oom.exit=true`，0 = 不设；堆上限只压不抬）。这些键由 Boot 直接读，不走 `Config` / `FeatureFlags`。更新包只换 jar，兜底必须由 jar 自己给；命令行 `doctor` 子命令也会打印崩溃现场清单
- `CrashDiagnostics`：`startGui` 里先安装再进 `Main`。`System.out/err` 经 tee 落到 `<jarDir>/logs/minion-stdout.log`、`minion-stderr.log`（UTF-8，单份 20MB 滚动留 2 份；默认文件名被别的进程占用时带 pid），未捕获异常写 `logs/uncaught-<时间>.log`（留 20 份），日志目录可用 `-Dminion.log.dir` 指定；`-Dminion.crashtest=oom|uncaught` 是自测开关。`describe(Path)` 供界面 `/doctor` 与命令行 `doctor` 共用，只读列出目录、文件大小与时间、最近一份异常的头 4KB，不创建目录、不展开 stdout/stderr 正文。注意它与 `DiagnosticLog` 的 `.minion/logs/minion.log` 是两处日志
- `Main`：程序入口。装配 Config / WorkspaceManager / ModelManager / SkillManager（技能扫描）/ McpManager（MCP，惰性连接）/ ChromeLauncher+CdpClient+BrowserSession（浏览器，`browser.path` 未配置则不创建，CDP 工具不加载）/ GuiConfirmUi，构造 `SessionManager` 后 `MinionApp.start` 启动 JavaFX。退出钩子统一收口：manager.shutdown（会话+LLM+MCP 子进程）→ chrome.stop。`Config.jarDir()` 为 jar 所在目录（配置文件与会话目录基准）。

### gui/

| 类 | 职责 |
|---|---|
| MinionApp | JavaFX 启动（Application），静态注入 Config/WorkspaceManager/ModelManager/SessionManager |
| MainWindow | 主窗口：无边框自绘标题栏（TitleBar）+ GridPane 25%/75% 固定比例（无分隔线、不可拖拽，左侧会话/工作空间，右侧页签栏+消息区+输入区（外包 StackPane 承载 ConfirmSheet））；关闭确认 confirmClose 由关闭按钮与系统关闭共用；右侧顶部页签栏（tabs-bar，空页签整行隐藏）selectedItem 监听激活会话（启动/切空间用 suppressingTabSelect 补齐页签防误激活，关页签自动激活邻接会话）；消息区贴底自动滚动经 AutoScrollPolicy |
| TitleBar | 自绘标题栏（拖动移动/双击最大化，最小化/最大化/关闭按钮，设置入口齿轮图标） |
| ResizeHelper | 无边框窗口边缘/四角拖拽缩放（8 个透明区域） |
| sidebar/SessionListView、WorkspaceListView | 会话/工作空间列表（新建、切换；会话项悬停重命名/删除、工作空间项悬停修改/删除（重命名并入修改弹窗）；当前工作空间名称右侧主色圆点标记（SVG）；名称用 cell-text 样式类显式上色；会话时间 60 秒周期刷新，isHoverButton 防按钮点击误切换；工作空间可拖拽排序；会话项非悬停显示最近消息时间；会话项长标题/摘要省略号截断（无横向滚动条）） |
| sidebar/TimeFormatter | 消息时间格式化：ts 与 now 的相对距离（<1min→"1m"、<1h→"Nm"、<24h→"Nh"、≥24h→"Nd"），ts<=0（旧数据）返回 null 不显示 |
| chat/ChatView（控制台输出流：每条消息 HBox = 彩色加粗标签 Label + 白色正文 MessageTextArea，段间无缝；正文高度自适应无内部滚动条）、MarkdownRenderer、BlockNodeFactory | 每会话一个 ChatView 绑定其 EventList（重建 + bind 重放存量）；Markdown 渲染（BlockNodeFactory 对段落/列表/表格内 Text 显式 setFill，保证深色主题下可读）；AskUserQuestion 提问渲染委托 core `AskUserQuestionTool.normalize`（键名写错/数组退化成字符串/参数标记吞正文皆可救回，永不产出空白），摘要行带 header，提问段无视 500 字折叠阈值恒展开（超 4000 才折叠），`toolResultBody(name,data)` 对 AskUserQuestion 成功态抑制正文（回答已由【输入】段渲染，失败态仍显示） |
| input/InputView | 输入区 0.618 黄金比例宽居中大框（占正文面板宽 61.8%，上=块行+输入框、下=底部操作行：上传按钮左+发送按钮右，LCD 抗锯齿）：Ctrl+Enter 发送、Enter 换行、Esc 关闭补全弹层/终止运行；键盘经 capture 过滤器处理（弹层 ↑↓/Enter/Tab 选择优先于 TextArea 默认行为）；按钮状态机（提问挂起空输入=变淡回答箭头），发送/补充/回答/终止统一 btn-danger 红底；回形针上传按钮（FileChooser 选图→5MB/3 张校验→base64 建 IMAGE 块），带图消息跳过斜杠命令直发 send，回答模式带图拦截提示；发送走 SessionManager.dispatchCommand（斜杠命令本地分发） |
| input/SuggestionPopup、CompletionParser、Slash/FileSuggester | 补全弹层（Popup+ListView 锚定大框上方同宽；↑↓/Enter/Tab/Esc/鼠标 cell 级确认）+ 触发解析（/、@ 词首、/skill 前一词三模式）+ 数据提供（5 内置命令+技能条目、工作空间全量文件遍历：跳过点目录与 .gitignore 忽略、字典序、每工作空间独立 5 分钟缓存，会话绑定预热/过期先用旧缓存异步刷新）+ 过滤排序（前缀优先→短路径→字典序） |
| input/InputChip | 输入块模型与纯逻辑（compose 组装发送文本、粘贴 >1000 字符变块阈值、粘贴块光标处占位符原位展开、弹层模式→块类型映射） |
| command/CommandDispatcher | 斜杠命令本地分发（/help /skills /skill /compact /tokens）：结果经 SYSTEM 事件渲染，永不发给 LLM；/compact 提交会话工作线程执行 |
| dialog/SettingsDialog、ConfirmSheet | 设置窗（左列 ListView 导航：基础设置/模型/MCP/关于 + StackPane 内容切换；导航列 minWidth 120 防 HBox 空间不足时被 HGrow 内容压塌；基础设置 HBox 行布局标签固定 160 宽（去 ScrollPane——裁剪内灰阶 AA 致发虚），skills.dir 可浏览选取）；MCP 页：服务器列表（状态点（SVG 圆点）绿/橙/红/灰 + 传输 + 工具数/失败原因 + 启用开关）+ 新建/编辑/删除/重连，表单支持 stdio 命令/参数/环境变量与 sse URL/请求头（传输切换联动禁用）；模型页已激活模型名称右侧主色圆点标记（SVG）；连接线程回调经 Platform.runLater 刷新列表；高危操作确认底部卡片（右侧底部两行紧凑小卡滑入，距底 1 行（24px），遮罩仅右侧，Esc 拒绝/Enter 同意，并发串行排队）；基础页按钮栏「应用」（保存不关窗）与 browser.path 文件浏览 |
| theme/Theme | 弹窗深色样式挂载（Dialog 不继承 Scene 样式表） |
| icon/IconFactory | SVG 图标工厂：21 个 Material Symbols Outlined 24×24 path 常量 + 工厂方法（每图标带 .icon-* 样式类）+ size() 等比缩放；全部界面图标集中于此，颜色/尺寸由 theme.css 控制，不依赖系统字体（Win7 缺字形环境不再显示方块）；RunningIndicator 齿轮亦经此迁移（IconFactory.gear + .running-indicator-gear） |
| confirm/GuiConfirmUi | 确认交互实现：工具线程 ask → Platform.runLater 投递 ConfirmSheet → take() 无限阻塞等待点击（不阻塞 FX 线程；无 GUI 环境防御性 REJECT） |
| session/SessionManager | 会话外壳与装配中枢（见 §3） |
| session/SessionHandle | 会话句柄（状态/id/title/running + 专属线程池 + loop/controller） |
| session/SessionController | 会话侧事件源，输出到该会话 EventList；onAskUserDone 把 AskUserQuestion 回答投递为 USER_SUPPLEMENT 事件（【输入】段，与提问成对显示）；replayHistory(List\<Message\>) 把历史消息转 Ev 灌入事件流（USER→USER_MESSAGE、ASSISTANT 非空 content→CONTENT、AskUserQuestion 的 TOOL 消息先重演回答再成功标记（内容以 `AskUserQuestionTool.INVALID_PREFIX` 开头的失败输出不重演为回答，避免伪装成用户发言）、跳过 SYSTEM/空消息），restoreSessions 恢复后调用 |
| session/EventList | 事件缓冲：工作线程写、FX 线程读（`bind(true)` 全量重放） |
| session/AutoScrollPolicy | 消息区自动滚动贴底策略（纯逻辑，无 JavaFX 依赖，归一化语义）：sync(vvalue,eps) 滚动位置变化重算贴底（动态半屏容差 eps=0.5×视口高/可滚动行程，随内容变长收窄；eps>=1 恒贴底），forceFollow() 用户发消息强制贴底；MainWindow 监听 vvalue + 内容节点 layoutBounds 高度变化驱动置底（vmax 恒 1.0 不可用，无 onVmaxChanged） |
| WheelScrollAccelerator | 正文消息区滚轮加速：ScrollEvent 过滤器把滚轮增量换算为固定像素（每格 100px，Windows WHEEL_DELTA=40 基准，平滑滚轮小数增量连续换算），setVvalue + consume 阻止皮肤默认比例滚动；Ctrl/Shift 修饰或无滚动行程放行皮肤；MainWindow 构造 chatScroll 后 attach 一次（换 content 无需重挂） |
| plugin/ToolsPane、DataSourceDialog、BrowserConfigDialog、PluginUi | 设置窗「插件与工具」页上半屏的内置工具插件区块（每行=显示名+状态文案+启用开关+配置入口；开关/下拉改动即落 tools.json）+ 数据源管理弹窗（新建/修改/删除/测试连接）+ 浏览器配置弹窗（保存即重建 Chrome）+ 表单共用件（row/errorLabel/alert/parsePositiveInt） |
| plugin/PluginManagerPane、PluginPackagesPane、PluginBridge、PluginMarketDialog、PluginDialogs、PluginTasks | 设置窗「插件与工具」页（2026-12-07 W9）：下半屏「扩展插件包」区块（启停 / 安装离线包 / 回退 / 卸载 / 重载 / 首次启用的审批弹窗）+ 离线市场源管理弹窗（登记 / 更新 / 移除 / 从市场安装）；界面经 `PluginBridge`（`SessionManager` 实现）碰安装器与 `PluginControl`，读盘一律在后台线程 |

### core/agent/

| 类 | 职责 |
|---|---|
| AgentLoop | 主循环：追加消息 → 估算/压缩 → 流式请求 → 工具执行 → 落盘；轮数上限 DEFAULT_ROUND_LIMIT=1000；TaskTool 在此注册；每轮结束经 ui.onStatsLine 发射统计行（StatsLine 格式化，正常/错误/中断路径均发射） |
| SubAgentLoop | 子 agent：独立 system prompt + 消息数组 + 完整工具集，但不注册 task 工具（防无限递归）；独立刹车：轮数上限（`agent.child.roundLimit` 默认 100）、执行时限（默认 10 分钟）、连续空转上限（`agent.child.maxEmptyRounds` 默认 2 → output_limit）、单次运行 token 上限（`agent.child.maxTokensPerRun` 默认 0 = 不限）、连续工具失败 / 权限拒绝熔断；撞单次输出上限时按 §1.4 升档续写 |
| Session | 会话状态：消息列表、统计（pendingSupplements 运行中补充队列 + pendingSupplementImages 补充图片队列，随会话落盘） |
| TodoList | 任务清单（TodoWrite / TodoRead 工具的后端）。WP20 起是版本化清单：稳定 id、`pending / in_progress / completed` 三态、优先级、`activeForm`、绑定的任务与修订、清单版本 `listVersion`、对账状态（`current / pending_guidance / required`）。写入一律经 `TodoList.write`：校验（不合法整条拒绝）→ 改内存 → 记写前日志（失败恢复到修改前）→ 发事件。用户引导把任务修订推进后，旧清单转「待重规划」：旧项进历史、未结的标 `superseded`，不再算欠账 |
| TerminalDecision | 根回合每一次退出的统一出口记录（WP21）。`terminalState`（`completed / waiting_user / paused_budget / paused_no_progress / blocked / review_unknown / failed / cancelled / unknown`，只有 completed 算成功）、`reasonCode`（退出码再细分一层，比如等用户是缺资料、缺权限还是要用户选择）、`resumePolicy`（`none / automatic / manual / user_required`）、`nextAction`、`decisionSource`、证据与阻断引用、续接原因摘要与进展版本、Hook 续跑次数、剩余额度、落盘时刻。`resolve(End)` 只看一轮结束时的原始事实做分类，不改任何状态；`lastTurnSucceeded` 由它的 `completed()` 推导。记录挂在 `TaskState.terminalDecision` 上随任务状态落盘；旧会话没有时 `legacy(state)` 按旧的 `status / pauseCode / pauseReason` 现推一份。任务面板、会话结束语、SDK `result` 帧、Hook 负载、自动化账本的说明都从这一份投影；子 Agent（`SubAgentLoop`）不出这份记录 |
| HookContinuationBudget | before_complete 与 Stop Hook 共用的续接预算（WP21）：同一份证据上两层合计最多 3 次，before_complete 自己那层仍最多 2 次；证据版本前进（真实新证据）才重新起算，同一个输出、同一个理由重复出现不刷新。挂在 `StopGate.Progress` 上，和无进展计数看同一个证据版本 |
| DeliverableContract | 完成合同里「用户点名要的交付物」（开发说明 §10.3 第 4–6 步，2026-12-17 审计修复第三批）：从目标和补充里认出动作词后面的文件名、明确要的测试、说了数量的文件和分几部分的回答（带否定 / 取消意思的句子里点名的文件取消；用户换了范围就重算；问做法的目标不认文件）。挂进核验器输入的 `completionContract.deliverables`（逐项的 `accounted`、`testsEvidenced`、数量），提示词只核对这几项、不扩大范围。程序只在不经核验的三条快路径上卡（`StopGate.Snapshot#deliverablesSatisfied`）：本轮有成功变更证据直接交付、本地强证据复用、核验器故障时纯回答按本地回答完成；核验器说完成，程序不按字面改判（目标里的文件名常是随口说的） |
| ProgressFact | 每一次「继续」的事实依据（WP21）：`Ledger.record` 把门禁的一次续接归到最具体的一个原因（`user_context` > `new_evidence` > `reviewer_recovery` > `hook_context` > `child_progress` > `candidate_changed` > `none`），回合结束归进出口记录的 `continueReasons`（「新证据 1、无新事实 3」）和 `progressVersion`。只登记和分类，不改裁决 |
| AutomationRun | 一次自动化运行的记录（WP14），和任务定义存在同一份 `jobs.json` 的同一次原子写里：`runId`（任务 + 计划时刻 + 触发方式，重试沿用、只把 `attempt` 加一）、`definitionVersion`、`trigger`（`schedule / manual`）、`ownerEpoch`、`claimedAt / heartbeatAt / startedAt / finishedAt`、`dispatchState`（`claimed / admitted / retry_wait / completed / failed / cancelled / skipped / unknown`）、`executionState`（`not_started / running / succeeded / failed / cancelled / unknown`）、`failureKind`（`transient_dispatch / permanent_definition / execution_failed / cancelled / abandoned / unconfirmed / misfire`）、一句摘要（≤300 字）和结果引用（出口记录的 `terminalState/reasonCode`）。不记提示词正文、模型输出、秘密和堆栈 |
| AutomationRetry | 瞬时派发故障的退避（WP14）：30 秒起每次翻倍、15 分钟封顶、最多 5 次（`automation.retry.*`）；只有 `transient_dispatch` 重试，别的一律不自动重放 |
| AutomationScheduler | 每个会话一个（WP14）。到点先让 `LocalJobs` 认领落盘，再把运行交给宿主（`Dispatcher`：界面上是会话自己的串行队列）；宿主回执（接受 / 开始 / 结束）显式结算回账本。同一会话同时只有一条运行，宿主（用户正在用这个对话）忙时不认领；到点 5 分钟没派出去记「已跳过」不补跑；等重试、下一次触发由闹钟唤醒，`requestTick()` 不阻塞、同一时刻只有一拍；单一所有者靠账本目录里的文件锁 `scheduler.lock`（别的进程只能旁观，锁的持有者退出后接手并重新读盘）；账本被别的进程改过时（一次性命令行用 `Cron` 工具、手改文件）`LocalJobs` 每个改动入口先采用盘上的、写之前再核对一次，核对不过不写并报 `LocalJobs.CONFLICT`，不后写覆盖（2026-12-17 审计修复第四批；文件不在不算被改过）；走 `LocalJobs` 的写入方（界面、一次性命令行的 `Cron` 工具、调度器）连同读盘对账（构造、`reload()`）整段在账本目录里的互斥锁 `jobs.json.lock` 里（`LedgerLock`：同进程内可重入锁、进程间文件锁，先拿锁再进实例监视器；等不到上限 5 秒按 `LedgerLock.BUSY` 报错、这次修改不保存；不复用 `scheduler.lock`；手改文件不经过这把锁，仍靠核对——2026-12-17 审计修复第五批）；退出时释放没交给执行的认领，跑着的不伪报 |
| AutomationText | 自动化任务和运行记录给人看的几句话（WP14）：状态、下一次触发、当前运行、最近运行。「自动化」窗口和 `Cron` 工具的 `status / history` 共用，所有运行面同一套说法。只读 |
| SystemPromptBuilder | system prompt 组装：内置提示词 → 项目主说明文件（未配置则整段不注入）→ 技能列表 → 已加载技能 |
| StatsLine | 统计行格式化：耗时 · in/out/thinking（UsageTracker 会话累计）· ctx 上下文占比（"⏱ " 前缀由 GUI 渲染层剥离为计时器图标）；formatTokens 缩写（<1000 原样/整千 "900k"/≥10 万整 k/其余 "7.8k"） |

### core/llm/

| 类 | 职责 |
|---|---|
| LlmClient / DeepSeekClient | SSE 流式请求（内置 deepseek/qwen 思考参数适配）；HTTP 连接 30s / 读取 300s（写死常量）；非 2xx 与 HTTP 200 `error` / `event: error` 统一进入 `LlmException` / `LlmRecovery`，主请求、结束核验和短问答同口径 |
| Message | 消息模型（role/content/reasoningContent/toolCalls/toolCallId/name/summary/ts/images）；ts 为创建时间戳（毫秒，四个工厂方法打点，随会话 JSON 落盘，旧数据 ts==0 向后兼容）；assistant 的 reasoningContent 必须原样回传（DeepSeek 硬性要求）；user 带图时 toApiJson 输出 content 数组（text + image_url，OpenAI 兼容视觉协议） |
| UntrustedContent | 仅 API 请求投影：工具证据与历史检索使用带稳定事件 ID 的资料边界并转义伪闭合标签；`TaskState` 动态文本中和伪 `minion_` 控制标签。持久原文与真实用户消息不改写，包装不替代权限裁决 |
| ImagePart | 图片内容块（mime/base64/name；MAX_FILE_BYTES=5MB、MAX_IMAGES=3、IMAGE_TOKENS=500 粗估；displayText 拼「图片：<名>」占位） |
| ToolCall / Usage / UsageTracker | 工具调用增量解析；按轮+会话累计 input/output/thinking |

### core/tools/

- `Tool` 接口（name/description/schema/execute/isHighRisk）→ 13 个实现：ReadTool、WriteTool、EditTool、GlobTool、GrepTool、BashTool、WebFetchTool、TaskTool、TodoWriteTool、BrowserTool、BrowserEvalTool、BrowserScreenshotTool、BrowserDebugTool
- `ToolRegistry`：注册表（name 小写索引）；`schemas()` 生成 OpenAI function calling 格式
- `SchemaGenerator`：Java 结构 → JSON Schema
- `ConfirmGate`：高危确认（Write 覆盖已有文件 / Edit 始终 / Bash 命中危险命令表）；确认交互经 `ConfirmUi` 接口注入（GUI 下为 GuiConfirmUi）
- `ConfirmGate` / `ConfirmUi` 位于 `core/tools/confirm/` 子包
- `PathsGuard`：文件工具路径限制（工作路径 + 额外放行目录 + 技能目录 + 会话临时目录；技能目录可配置为工作路径外的绝对路径）。`Workspace.extraAllowedDirs()`（volatile 替换语义）放行项目级技能目录——`SessionManager.buildCtx` 按当前空间配置热更新，文件工具据此可读取项目技能源文件（Read 按绝对路径读）
- `TextFiles`：文本编码辅助——UTF-8 严格解码优先，失败自动降级 GBK（Windows 记事本 ANSI 保存的常见编码）；ReadTool/GrepTool/EditTool 统一复用，EditTool 按实际编码写回不破坏文件
- `OutputDump`：工具输出超限落盘公共类——Bash/Grep 输出超上限时完整结果写会话临时目录 `<jarDir>/.session/tmp/<sessionId>/`（`write(Path tmpDir, ...)` 失败返回 null 降级），`cleanup(Path, long)` 启动时扫所有会话子目录清理修改超 3 天（`RETENTION_MS`）的旧文件，`tail` 供截断显示读取
- `ReadTool`：UTF-8 严格解码优先；失败（如 GBK 文件）自动降级重读，输出首行标注「[GBK 编码文件，已自动转码显示]」，标注不占行号与 offset/limit 计数
- `core/tools/browser/` 子包：ChromeLauncher(Chrome 进程管理、附着模式、Chrome 路径与版本探测)、CdpClient(CDP WebSocket 协议，支持扁平化多会话)、BrowserSession(页签状态、跨 iframe 快照、原生输入与事件缓冲)、BrowserReliability / AccessibilitySnapshot / BrowserTabHandle(闩锁与语义定位、AX 快照投影、会话级页签绑定)、BrowserDom / BrowserContentExtraction / BrowserReadAll(M2 余项：开放 Shadow DOM 穿透 helper、正文 Markdown 提取、批量结构化记录与快照 ref 映射)，Browser/BrowserEval/BrowserScreenshot/BrowserDebug/BrowserAction 五个工具（详见下文「W11」）
- `core/tools/mcp/` 子包：`McpProxyTool`（MCP 工具适配器——元数据透传 + 调用委托 McpManager 路由，失败映射 ToolResult.error 给模型自调；MCP 工具一律按高危过确认门，`mcp.confirm.skip=true` 才跳过）
- `core/tools/db/` 子包：**只读数据库**（mysql/postgresql/oracle）。`SqlGuard` SQL 白名单（去前导注释、拒多语句/INTO OUTFILE/FOR UPDATE/LOCK IN SHARE MODE）；`DbExecutor`（新建连接即用即关、setReadOnly(true)、maxRows=100 探测截断、queryTimeout=300s、Oracle 表清单限定 getUserName()）；`DbTool` 三个工具实例（动态 description 带当前数据源与按类型的 action 能力提示）；`DataSourceConfig`/`DataSourceValidator`（标识名唯一、URL 须 `jdbc:` 前缀）；`DbType` 枚举（MySQL 8.0.33 / PostgreSQL 42.7.4 / Oracle 21 OJDBC 驱动，双保险显式 Class.forName）
- `core/tools/plugin/` 子包：**可插拔工具**。`ToolPlugin` 接口（id/displayName/statusText/enabled/setEnabled/createTools/onConfigChanged）；`ToolContext`（workspace/skillsDir/tmpDir/confirmGate，不含 manager——避免循环引用）；`BrowserPlugin`（6 个浏览器工具 `Browser` / `BrowserAction` / `BrowserEval` / `BrowserScreenshot` / `BrowserDebug` / `BrowserBatch` + 配置变更重建 Chrome；`BrowserManager` 持有会话，各项能力见下面 W11 各条）、`DbPlugin`（数据源 CRUD/当前切换/测试连接，改动即落盘）；`ToolPluginManager`（装配 6 插件：browser / mysql / postgresql / oracle / ssh / computeruse + 实现 `ToolRegistry.PluginGate`：启用判定唯一来源，null/未知 id 保守放行；全局单例，Main 装配，SessionManager 与设置窗共用，监听只用于 GUI 刷新，不参与生效链路）；`ToolStore`（tools.json 原子写，key=browser/mysql/postgresql/oracle/ssh/computerUse，仿 McpStore 的 .bak 损坏备份）；`BrowserConfig`（浏览器插件段：enabled、路径 / 端口 / 用户数据目录 / 无头 / 附着，以及内网浏览器方案加的弹窗策略、站点清单、危险动作、审计、站点并发锁、下载目录、实时画面、批量上限——出厂值见 README「浏览器工具」）/`DbConfig`（enabled + 数据源列表/当前）。**生效链路（拉模式）**：`SessionManager.newRegistry` 无条件把插件工具注册进每会话 registry 并打 pluginId 标签 + `registry.setGate(manager)`；`schemas()/get()/all()` 取用时按 gate 过滤——改开关后已运行会话的下一轮 AgentLoop 请求自然只取到已启用的工具，无需遍历会话、无竞态
- `example/ExampleTool`：新工具模板示例（未注册）

### core/mcp/（MCP 客户端核心，基于 aj-mcp-client 1.5 标准实现，JDK8）

- `McpManager`：状态机（DISCONNECTED/CONNECTING/CONNECTED/FAILED）+ 惰性连接（幂等去重）+ 全局工具表 + call 路由（未连接先同步重连 ≤10s，连接层异常当场断开并按退避重连）；断连回调 / 心跳探测 / 调用撞上连接层错误都走 `connectionLost`；`save()` + shutdown；`addListener` 连接线程回调（GUI 层 Platform.runLater 刷新）
- `AjMcpClient`：包装库客户端——握手 / 版本协商 / JSON-RPC 帧交给库，传输是自有的；协商在 `connect()` 里做（先报 2025-06-18，不成换一条新传输降一级：2025-03-26 → 2024-11-05）；`tools/list`（游标分页）与 `tools/call` 走同一 transport 的原始请求取 JsonNode 转 gson（inputSchema 零损耗）；断连回调、tools/list_changed、elicitation 一律挪到自己的线程上，不占传输的读线程；传输失败抛 `McpConnectionException`（区别于工具业务错误）
- 传输（2026-12-07 W10 起都是自有的，见 `McpManager.transportOf`）：`McpStdioTransport`（进程一起来就挂进 Windows Job，UTF-8 JSON Lines，进程退出当场回调）、`McpStreamableHttpTransport`（`Mcp-Session-Id` / `MCP-Protocol-Version` 头 + 自定义请求头 + GET 事件流）、`McpLegacySseTransport`（旧版 endpoint 事件握手 + 自定义请求头）；后两个共用基类 `McpHttpTransport`，SSE 帧由 `McpSse` 解；三者都实现 `McpOwnTransport`（断连回调带原因、服务端请求预处理、直接回报文）
- `McpSsl`：企业根证书（`mcp.ssl.trustStore`），叠加在 JVM 默认信任之上，只给 MCP 的 HTTP 传输用
- `McpElicitation` / `McpToolResult`：elicitation 的 schema 解析与答案校验 / tools/call 的结构化结果（文本 + 图片 + structuredContent）
- `McpCommands`：stdio 命令组装（Windows `.cmd/.bat` 自动 `cmd /c` 包装，PATH 探测 npx→npx.cmd）
- `McpJson`：Jackson JsonNode → gson 转换（仅转换不解析）
- `McpStore`：jarDir/mcp.json 单文件多服务器（原子写，损坏备份 .bak）
- `McpServer`：配置字段（name/transport(stdio|sse|streamable)/command/args/env/url/headers/enabled）+ transient 状态
- `McpToolInfo` / `McpException` / `McpConnectionException`：工具元数据 / 业务异常 / 连接层异常

### core/skills/ · core/context/ · core/storage/ · core/config/

- `SkillManager`：扫描 `skills/<名>/SKILL.md`（superpowers 格式）或 `skills/<名>.skill.md`，YAML frontmatter 解析；`scanTree(root, maxDepth, maxCount)` 递归扫描任意目录树（跳过 .git/node_modules/target 等噪声目录，深度/数量触顶截断并回告警，不抛异常），产出带 `[项目]` 来源标注的技能
- `SkillSet`：内置技能 + 项目级技能合并器——`resolve(projectDir)` 每次实扫（SkillSet 自身无缓存；调用方 `SessionManager` 按空间缓存扫描结果、配置变更时失效），同名（忽略大小写）项目级覆盖内置，产出**不可变快照**；`[项目]` 技能排在内置之前
- `ContextManager` / `TokenCounter`：上下文压缩（触发线按模型配置：填了「自动压缩点」= min(所填, 窗口 − 输出余量)；留空 = min(150K, 窗口 × compressThreshold)，窗口含会话手动上限与服务端学到的安全窗口；按完整回合链压缩；保留区按 token 占比动态缩小、下限 12 条；压缩失败时按 token 均衡分段递归降级，部分成功自动应用、全部失败原样返回）
- `SessionStore`：会话 JSON 落盘（原子写；每次 API 请求完成后写盘），目录 `session/<workSpaceName>/`
- `Config`：config.properties（classpath 默认值 + jar 同目录外部覆盖，首次运行自动生成）
- `WorkspaceManager` / `ModelManager`：workspace.json / model.json（jar 同目录，单文件多条目；缺失自动生成，损坏备份后重建）；workspace.json 数组顺序即侧栏显示顺序，`WorkspaceManager.move(name, newIndex)` 拖拽排序持久化（越界返回 false 不改列表；SessionManager.moveWorkspace 转发但不发通知，避免拖拽时清空聊天区）

## 3. 会话管理与线程模型（gui/session/SessionManager）

```
用户输入 → InputView → SessionManager.dispatchCommand(handle, text)
  → 斜杠命令命中 → 本地执行 + USER_MESSAGE 回显 + SYSTEM 结果事件（不入 LLM 历史）
  → 非命令 → send：该会话专属工作线程（SessionHandle.pool）执行：
      titlePending 时先摘要生成标题 → AgentLoop.runUserTurn(text)
  → AgentLoop 每步（thinking/正文/工具调用/完成）写到 SessionController → 会话 EventList
  → FX 线程 ChatView.bind(true) 重放渲染；onSessionRunningChanged 刷新页签/输入区
```

- **每会话一个 AgentLoop + 独占工作线程**（真并行，切换工作空间/会话不打断后台运行）
- **每工作空间一套上下文**（WorkspaceCtx：Workspace/SessionStore/ConfirmGate 空间级共享），恢复/新建会话时经 `SessionManager.newRegistry` 注册工具——**每会话独立 ToolRegistry**（TaskTool 绑定本会话 loop，防 task 事件串流）
- **会话级技能快照**：`Main` 启动扫内置技能 → `SessionManager` 建/恢复会话时 `SkillSet.resolve(项目级技能目录)`（项目覆盖同名内置，`WorkspacePaths` 按各空间 workDir 解析相对路径；结果按空间缓存，配置变更时失效）→ **不可变快照**塞进 `AgentLoop.setAllSkills` → `SystemPromptBuilder` 每轮渲染快照（`[项目]/[内置]` 标注 + 目录行）。快照随会话固化，切换工作空间/改配置互不串台、只对新会话生效；`/skills` 与 `@`/`/` 补全读 `SessionManager.currentSkills()`（激活会话快照；无会话时按当前空间缓存结果实算）
- **MCP 接线**：newRegistry 对每个启用服务器触发 `ensureConnectedAsync`（首次建会话即后台预连接，不阻塞界面）；连接完成（McpManager.Listener）补注册该服务器工具进所有存活会话的 registry（AgentLoop 每轮动态 `registry.schemas()`，下一轮即可被模型调用）；与内置工具/其它服务器重名的工具改用 `mcp__<server>__<tool>` 注册（连前缀名也被占才跳过并计数 skippedTools，2026-12-07 W10）——重连/兜底重复注册时本服务器已注册工具幂等跳过不计跳过数（否则设置页「N 工具」误显示 0）；服务器推来 tools/list_changed 时重新取清单并补注册/摘除（不重连）；新建/恢复会话另有兜底补注册（覆盖连接完成于会话注册前毫秒级竞态）
- **事件缓冲**：工作线程只写 EventList，FX 线程读取渲染（UI 不被工具执行阻塞）
- **确认交互**：GuiConfirmUi 经 Platform.runLater 投递 ConfirmSheet，工具线程 take() 无限等点击（不阻塞 FX 线程；点击结果即决策，无超时竞态）；无 GUI 环境防御性 REJECT
- 会话落盘：`loop.setSessionStore(store)` 每轮/退出兜底落盘；关闭窗口 `shutdown()` 终止全部运行中会话（有运行中会话先弹确认）
- **资源生命周期**：每会话一个 DeepSeekClient（`LlmClient.close()` 取消 in-flight + `dispatcher().executorService().shutdown()` + `connectionPool().evictAll()`，幂等）；会话删除/工作空间删除/`shutdown()` 三处释放，退出钩子统一收口（`manager.shutdown()` + `chrome.stop()`）——否则 okhttp 连接池非 daemon 清理线程把 JVM 拖住约 5 分钟
- **模型变更**：经 `SessionManager.applyModelChanged()` 全量 propagate（换 LlmClient + ContextManager.update，旧客户端延迟回收）

## 4. 核心数据流

```
用户输入 → InputView → SessionManager.dispatchCommand（命令本地/消息 send）→ 会话工作线程 → AgentLoop
  1. 追加 user 消息；TokenCounter 估算达阈值 → 自动压缩
  2. 流式请求（thinking / 正文 / tool_calls 增量 → EventList → UI 渲染；ChatView 流式缓冲在轮次边界——用户消息/补充/工具调用——重置，防多轮回复文本跨轮累积拼接）
  3. finish_reason==tool_calls → 执行工具（同回合并行；Bash 超时 120s；高危经 ConfirmGate→GuiConfirmUi 弹窗）→ tool 消息回传 → 下一轮
  4. 无工具调用 → 本轮完成 → 落盘
```

细节时序见 `docs/superpowers/specs/2026-08-08-minion-design.md` §7。

## 5. 依赖方向

- `gui` 可依赖 `core` 任意包；`core` 不依赖 `gui`（确认交互经 `ConfirmUi` 接口注入，实现 `GuiConfirmUi` 在 gui 侧）
- `core` 内包之间经接口 + 构造注入协作；唯一反向依赖：`TaskTool`（tools）→ `AgentLoop`（agent），经构造注入实现
- 新增工具/技能走 §6 扩展点，不改变依赖方向

## 6. 扩展点

### 新增工具

1. 实现 `Tool` 接口（name/description/schema/execute + 默认 isHighRisk=false）
2. 涉及路径限制的用 `PathsGuard` 校验；高危操作实现 `isHighRisk`（走 ConfirmGate）
3. 在 `SessionManager.newRegistry` 注册 `registry.register(new XxxTool(...))`（每会话 registry；TaskTool 由 AgentLoop 注册）
4. 附测试 `src/test/java/com/minion/core/tools/XxxToolTest.java`（JDK8 语法、JUnit4）

### 新增技能

- 无需代码：`skills/<名>/SKILL.md` + YAML frontmatter（name/description/metadata），SkillManager 自动发现

### 新增 GUI 功能

- 视图放 `gui/` 对应子包（主窗口组装在 MainWindow.show）；会话事件经 SessionController 写入 EventList，视图用 `bind` 重放
- 新增弹窗放 `gui/dialog/`；静态注入经 `MinionApp` 传递，不在视图内直接 new 核心对象

### 新增可插拔工具（设置 → 插件与工具 可见、可启停）

1. 实现 `ToolPlugin`（id 唯一 → tools.json 段名 = registry 插件标签；enable 落盘用注入的 saver）
2. `ToolPluginManager` 里装配：`store.<id>Config()` 新配置键 + 构造插件实例 + 加进 `plugins()` 列表
3. 设置页加一行：`ToolsPane.layout` 给该插件一个（可选的）配置入口按钮
4. 附 `XxxPluginTest`（状态文案/CRUD 落盘/gate 联动；工具本身照 §新增工具 全测）

## 7. 关键写死常量

| 常量 | 值 | 位置 |
|---|---|---|
| 主循环工具轮数上限 DEFAULT_ROUND_LIMIT | 1000 | AgentLoop.java |
| Bash 默认超时（timeoutSeconds 可覆盖） | 120s | BashTool.DEFAULT_TIMEOUT |
| Bash 输出截断（内存保留上限 TOTAL_MAX，头 18k+尾 12k） | 30k 字符 | BashTool.HEAD_MAX/TAIL_MAX/TOTAL_MAX |
| Bash/Grep 超限落盘目录 | `<jarDir>/.session/tmp/<sessionId>/`（返回绝对路径） | OutputDump |
| 落盘文件保留期 RETENTION_MS | 3 天（启动清理） | OutputDump |
| Grep 单行截断 LINE_MAX | 1000 字符 | GrepTool |
| Grep 结果条数 MAX_RESULTS / 显示层 DISPLAY_CHARS | 250 条 / 30k 字符 | GrepTool |
| HTTP 连接超时 CONNECT_TIMEOUT | 30s | DeepSeekClient.java |
| HTTP 读取超时 READ_TIMEOUT | 300s | DeepSeekClient.java |
| CdpClient 连接超时 | 10000ms | Main.java |
| 数据库连接超时 LOGIN_TIMEOUT_SECONDS | 10s | DbExecutor |
| 数据库查询超时 QUERY_TIMEOUT_SECONDS | 300s | DbExecutor |
| 数据库结果行数上限 MAX_ROWS（探测截断 101） | 100 行 | DbExecutor |
| 数据库结果字符预算 DB_CHARS_BUDGET / 单格截断 CELL_MAX | 30000 / 120 | DbExecutor |
| DB 工具结果超限落盘 tmpDir | `<jarDir>/.session/tmp/<sessionId>/db-*.md` | OutputDump |

> 改动以上常量须在设计阶段说明理由，不随手改。

## 多子 Agent 长任务可靠性（2026-12-03）

- 消息、执行、结果三链分离：`TeamDeliveryLedger` 以 messageId/attemptId 去重，结果先落 outbox，投递成功才 ack；崩溃在 ack 前只进入人工复核，不自动重放有副作用的执行。
- `OutputMerge` 对隔离写任务使用 base/ours/theirs 行级三方合并；冲突或不确定编码不写主目标，合并后仍必须有新的联合验证回执。
- 子 Agent 转录使用 `<id>.jsonl + <id>.json` 快照；大正文外置 blob，恢复流式读快照和事件尾部，半行、seq 缺口、未知版本或哈希不符会隔离备份并停止自动恢复。已持久化的消息被原地修改、或事件日志归档之后，下一次保存会重写整份快照；外置 blob 按内容 SHA-256 命名，事件和快照引用同一个文件。恢复时按恢复出来的内容登记指纹，之后的原地修改才比得出来；没有事件日志的记录，事件序号接着快照走。写租约 `<id>.transcript.owner.json`：过期后可被接管，同一台机器上原写入进程已退出的立即接管（查不清的一律不接管）。
- 工具参数校验（2026-12-05）：纯参数校验失败一律 `ToolResult.errorWithoutSideEffects`，不能从工具里抛异常——task 这类“有副作用的工具”抛异常或返回 `ToolResult.error`，步骤会被记成“结果不确定”，要人工 `verify_step` 才能解除。历史参数压缩占位（`_minion_compacted` / `_do_not_copy` 标记键，按“键是否存在”识别）由执行闸门统一拒绝，任何工具都不执行；数值 / 布尔 / 文本取值用 `ToolArguments`。
- 同一 `team + worker` 持有持久 Session、AgentLoop、LlmClient 和 ToolRegistry；每条消息继续同一上下文，模型变化只重建目标成员。
- `AgentRunBudget` 由根任务持有并传给 DAG/team 子 Agent，累计 token、模型请求、子 Agent、墙钟和手工重试；0 表示不限制。墙钟 / token / 模型请求数达到上限时整轮进入 `paused_budget`；子 Agent 数和手工重试数是准入上限，只拒绝新的派发或重试，已拿到名额的执行照常跑完。随包默认值（2026-12-05，8GB 内网机器的兜底）：`agent.childConcurrency=2`（同时运行的子 Agent 数，也是运行期 `AgentControl child_capacity` 的上限）、`agent.child.maxTokensPerRun=3000000`、`agent.run.maxChildren=24`、`maxTokens=30000000`、`maxWallMillis=7200000`、`maxRequests=400`、`maxManualRetries=6`。token 是累计口径（每次请求的输入也算，主 Agent 与全部子 Agent 共用）；墙钟从收到用户消息起算，不含等用户确认 / 回答的时间；等待来源是 `ConfirmGate` 的实际弹卡与 `AskUserQuestion` 的执行。`ConfirmGate` 在整个工作区共享，因此监听按工具执行线程隔离，不能暂停其它会话的预算；根任务预算由主 Agent 与全部子 Agent 共享，等待期间它们的墙钟同样不走；**每来一条用户消息重新计数**（新任务或「继续」都算；WP21 起计划任务回合接着同一个没做完的任务跑时**不**重新计数，它开的是新任务才重新计数；自动续接、通知合批、SDK 控制消息本来就不走这条路径）。任一项（墙钟 / 请求 / token）用到 80% 时每个根任务提示一次（`AgentRunBudget.nearingLimit`，面板上显示越线的项），额度用尽的出口记录带 `budgetRemaining`。`ResourceGuardDefaultsTest` 钉住这些值与它们之间的数量关系。
- **后台 Python 执行口径**：`PythonTool` 的交互 `run_code` 始终确认；非交互子 Agent 默认也按高危拒绝，不再只靠 8 类危险子串放行任意代码。`agent.child.pythonRunCode=true` 是用户显式恢复旧分析通道的开关，危险子串检查仍保留；`run_file` 始终高危。
- **子 Agent 控制面（2026-12-06）**：`AgentControl child_continue(childId,note)` 只续跑普通/后台的已返回或已复核记录，复用 childId、模型、工具策略和转录，仍消耗子 Agent 准入但不消耗手工重试；协调记录继续由 scope/attempt 与 `child_retry` 管理。用户修订时，后台 queued 与 worker 停止，已运行的 explore 可完成并走原回执；显式停止、切模型和关闭会话仍取消全部。协调器 `queueTimeoutMillis` 与 `timeoutMillis` 分别从 submittedAt/startedAt 计时，缺省相同；`child_status` 暴露剩余时间和 20% 预警，不改变物理退出前保留名额/写租约的规则。
- `ModelRequestAdmission` 只保证进程内同端点公平准入；等待超时返回可重试限流失败，不再超时后直接发请求。
- **独立代码审查**：`AgentLoop.reviewChanges` 读取真实 Git 快照，`IndependentReviewBatches` 将大 diff 按文件分批交给独立只读子 Agent，保留每批 scope 与 diffHash。单文件内容被截断／省略时失败关闭；`inventoryComplete=false` 表示文件清单本身不完整，即使已知文件为空也不能宣称完成审查。
- 上述隔离仍是协作式资源边界，不是 OS 沙箱；多个 Minion 进程之间也没有共享限流。

## Win7 内网适配（2026-12-05 / 12-06）

开发文档：`superpowers/plans/2026-12-05-Win7内网适配与缺陷修复开发文档.md`；逐项记录：`superpowers/specs/2026-12-06-Win7内网适配与缺陷修复轮-record.md`。

- **崩溃可诊断性**：见 §2 `Boot` / `CrashDiagnostics`。启动脚本（`offline-package/启动Minion.cmd`、`排障启动-显示控制台.cmd`）与 `boot.*` 默认值是同一组数；`tools/win7-updater/Smoke-Intranet.cmd` 是内网冒烟入口。
- **资源兜底默认值**：见上一节 `AgentRunBudget`。`Config.childConcurrency()` 对写错 / 缺键的回落值也是 2。
- **交付文件扩展名只有一处**：`core/agent/DeliverableFormats`（紧凑写法一份，展开 24 种，含 OFD / 书生 GD）。`AgentLoop.userFacingDelivery`、`GeneratedArtifactCollector`（回执正则与 stdout 兜底）、`DeliverableScanner` 都引用它；不要再建第四份列表。
- **回复里的裸路径**：`core/agent/BarePaths` 纯字符串识别、零 IO（Windows 绝对路径、`file:///`、带分隔符且以交付扩展名结尾的相对路径、引号包起来的路径；不认 URL / 域名 / 时间 / 代码块）。`MarkdownRenderer` 在“路径:行号”切剩的空隙里找并链接化，`GeneratedArtifactCollector.references` 复用同一识别登记成果；存在性校验留给点击时的 `LocalFileLinks`。
- **文件链接菜单**：`gui/artifact/LocalFileLinks`——目录能打开文件夹、能定位；文件多了“用其他程序打开…”（选一个程序，以该文件为参数启动）；可执行 / 脚本文件的菜单把能做的放到最前面，末尾保留禁用的说明项，不从聊天链接自动运行。
- **回复大纲**：`gui/chat/ReplyOutline` + `ReplyCard` 头部的“大纲”按钮。只对已定稿并切成排版视图的回复生成，标题少于 3 个不出。
- **无界面模式（`core/cli`）的请求级观测**：`AgentUi.onModelRequest / onChildModelRequest / onToolBatch` 是默认空实现的记录回调，`HeadlessUi` 把它们写成 stream-json 的 `request` / `tool_batch` / `child` / `compaction` / `retry` 事件（带 `ts`）。`request` 以 `session_id + task_id + agent=root/child:<id>` 关联同一根任务的主/子模型调用；`task_id` 是可选观测字段，不参与权限或完成判定。子 Agent 的请求观测**不能**走 `onChildEvent`：`SessionController` 用 `EventList.Kind.valueOf` 解析事件类型，新类型会抛异常。观测只含关联 ID、计数与耗时，不含正文、参数、地址或凭据。
- **无界面 SDK 模式下子 Agent 返回时的空闲续接**（`SdkDuplex`，配置 `agent.resumeOnChildReturn`，opt-in）：后台子 Agent 返回时核心问提交方能不能续接；有回合在跑就接不下（通知留在台账里），所以 SDK 在**用户回合和续接回合**两种回合的收尾转空闲之后，都在轮次队列上补问一次（`recheckAfterTurn()` → `engine.retryParentResumeAfterIdle()`；2026-12-17 审计修复第一批补「接下了才记代际」并加用户回合的补问，第五批复核补续接回合的补问——少了它，第二个续接回合结束后才返回的子 Agent 通知会留在台账里、不再开下一轮）。续接排在同一个串行队列上：宿主看到 running → result → idle 一轮接一轮，不并发重入；续接次数受核心上限（每个任务 3 次）约束，超出的通知留在台账里等用户下一句。单次运行（`-p`）不装配续接，有没返回的后台子 Agent 时明说一帧 `capability_limit`。
- **任务清单事件（WP20）**：`AgentUi.onTaskBoardChanged(TaskBoardEvent)` 是默认空实现的记录回调，清单提交成功之后由 `TaskBoardEventBus` 发出（`TaskBoardEventBus` 只做通知，不触发模型轮；板面版本 `boardVersion` 在整个进程内递增不回退，迟到的旧事件据此丢弃）。界面：`SessionController` → `SessionManager.Listener.onTaskBoardChanged` → 任务条 / 任务面板在 FX 线程合并重绘（`gui/TaskBoardRefresh`；重绘读会话里的权威快照，事件只是「该重画了」的提示；1 秒轮询保留作兜底）。无界面：`HeadlessUi` 写成 stream-json 的 **`todo_updated`** 事件，字段：`session_id`、`task_id`、`revision`、`list_version`、`board_version`、`kind`（`todo_updated` = 清单内容变了；`reconciliation` = 只是对账状态变了）、`reconciliation_state`、`update_reason`、`summary`、`change_set`（一行一条的变更描述）、`snapshot`（与 TodoRead 同一份结构的快照：`schemaVersion` 2、`items[]`、`previousRevisionItems[]`、`completed` / `total` 等）、`ts`；`protocolVersion` 仍是 1（新增事件类型，向后兼容）。TodoWrite 的结果文本末尾另有一行 `{"todo_update":{"ok","changed","listVersion","reconciliationState","changeSet"}}`，宿主读它，不用解析 `[x]`。时间轴里记成 `todo`（只记摘要，见 W18）。
- **统一出口记录（WP21）**：`AgentUi.onTerminalDecision(TerminalDecision)` 是默认空实现的记录回调，每个回合收尾发一次（包括输入被 UserPromptSubmit Hook 拦下、没能记入日志而没发请求的回合）。顺序是：定出退出码 → 任务状态写 `completed / paused` 与 `pauseCode` → 归出记录并推导 `lastTurnSucceeded` → 写执行记录 → **落盘** → 通知：completed 且已落盘才发 `TaskCompleted`，其余所有出口发 `StopFailure`；收尾落盘失败不发 `TaskCompleted` 并告警（重启后任务并不是 completed，发了就是假通知）。各处的投影：界面是任务面板状态卡（「已暂停：等待用户」这类，`DashboardModel.pausedStatus`）、出口说明行（`DashboardModel.exitLine`：「已暂停：原因 · 怎么继续：…」「正在继续：…（第 n 次）」「额度提示：…」）和会话结束语（`SessionManager.finishedAs`）；stream-json 的 `result` 帧在原有字段之外多 `terminal_state`、`reason_code`、`resume_policy`、`decision_source`、`reason`、`next_action`、`revision`、`no_progress`、`task_id`（没有出口记录的运行——空 prompt、轮次抛异常——只有原有字段；`SdkDuplex` 经 `TurnEngine.terminalDecision()` 取记录，默认 null；退出码仍是 0 / 1）；`TaskCompleted` / `StopFailure` 的负载在 `task_id / exit_code / reason` 之外多 `terminal_state / reason_code / resume_policy / decision_source / snapshot_version / continue_reasons / no_progress / hook_continuation_count / budget_remaining / next_action`；时间轴每轮一行 `stop_decision`（见 W18）；自动化账本的说明文字（`TurnDriver.unfinishedAutomationDetail`，账本状态不变）。核验器故障时只有纯回答（没跑工具或只跑过成功的只读工具）才按本地回答完成（`local_answer_fallback`），动过工具的保持 `review_unknown`。没有新增配置键。
- **压缩交接与项目指令回退**：`TaskState.compactionHandoff` 在压缩后首请求显式携带运行/排队子 Agent、转录路径、`taskId/latestUserEventId` 和 `Memory.read_task/read_history` 检索提示，已结束任务不冒充 running。`InstructionLoader` 的项目层按 `MINION.md → AGENTS.md → CLAUDE.md` 选择，父目录/子目录发现、realpath 去重、rules、本地覆盖和导入规则不变。
- **无界面模式取哪个模型**：`core/config/HeadlessModelConfig`——`--model` 命中 `model.json` → `config.properties` 有非空 `model.key` → `model.json` 的默认模型 → `config.properties`；`--config model.*` 叠加其上。`ModelManager.loadReadOnly` 只读（不生成、不备份、不迁移、不写盘）。`HeadlessRunner` 与界面读同一份模型能力档案（工作区 `.minion/model-capabilities`），这是只读工具批量试用的前提。
- **`--config key=value`**：`core/config/ConfigOverrides` → `Config.setTransient`（只驻留内存）。不能走 `Config.set`，它会写回 jar 同目录的 `config.properties`。覆盖项也可以经环境变量 `MINION_CONFIG` 交给进程（一行一条 `key=value`；两边都写了的，命令行的赢）：`minion eval --run` 起的每个子进程走的就是这条通道，密钥不进命令行（2026-12-09 审计 P1 #20）。
- **无界面续跑**：`-c / --continue`、`-r / --resume <会话 ID>`（`0099422a`，2026-12-06）。`-p`、stream-json、SDK 双向模式从当前工作区自己的会话库 `<工作区>/.minion/headless-sessions/` 恢复（`core/cli/HeadlessSessions`，与界面的会话互不相干）：`-c` 取本工作区最近的一次，`-r` 按精确 ID；新会话和续跑的会话都会落盘，进程重启后还能接着续。选会话发生在解析模型和发请求之前——没有可续的会话、ID 不对、会话属于别的工作区（拷来的）都直接报「会话续跑失败」并退出 1，一个模型请求都不发；续跑没带 `--model` 时沿用原会话的连接配置和实际模型名。界面模式只解析这两个参数，行为不变。（这一条以前写的是「直接报错并退出 1……真正的无界面会话续跑没有实现」——那是 `91c97b51` 当天的边界，实现合入后没有改文档；2026-12-17 能力补齐 WP10 更正。）
- **诊断行**：`DiagnosticLog.mirrorToStderr(true)` 在 `-p` 模式下把诊断行写到 stderr（原先无界面模式全部丢弃）；`HeadlessUi` 的警告 / 错误也打到 stderr。SDK 双向模式保持安静。
- **Windows 进程树治理**：`ProcessCleanup` / `WindowsJobObjects` 用 Job Object 的 `KILL_ON_JOB_CLOSE` 管理 Bash、Process 和 Eval 子进程；正常退出、取消与超时都释放 Job，原生孙进程不再只依赖 MSYS 进程表。宿主禁止嵌套 Job 时保留 taskkill／进程组降级路径；这不是 OS 安全沙箱。当前 Windows 开发机原生测试已通过，Win7 实机仍须单独验收。
- **Job 挂入之前出生的子孙进程（2026-12-07）**：根进程是启动之后才被挂进 Job 的，挂入之前它已经拉起的子孙进程不在 Job 里。JVM 里第一次 `track()` 要加载 JNA（实测约 295ms），cmd 几毫秒就把 `start /b` 的子进程生出来，所以每个 JVM 第一条被跟踪的命令必然漏；之后只是碰巧赢了窗口。现在 `track()` 挂入根进程后，会把当时已存在的子孙进程一并收养进 Job（Toolhelp 快照找后代，逐个 `AssignProcessToJobObject`，多轮直到没有新增）；每一级都要求子进程的创建时间不早于父进程，父 PID 被系统复用时不会误收无关进程。之后出生的子进程按继承自动在 Job 里。`WindowsJobObjectsTest.trackingAdoptsDescendantsSpawnedBeforeAssignment` 是这条的确定性回归。
- **评测**：`core/eval/EvalCli`——`eval --suite <目录|包内套件名> --run [--probe] [--repeat 1..20] [--config k=v] [--baseline results.json]`。逐用例起子进程跑真实模型，报告含请求数、finish_reason、token、首字耗时、重试、工具批是否验证通过、最宽并行波、子 Agent 峰值、压缩次数，失败用例附 stderr 末尾。`--repeat N` 将整套用例跑 N 轮，原始报告放在 `run-N/`，汇总每例通过率、首次通过率、p50／p95 耗时、平均请求和 token；缺报告计失败，全部轮次通过才叫“稳定通过”。`eval skill <技能名|all>`（2026-12-07 W10）把 `skills/<技能名>/golden.json` 的金样例转成用例（见下文「W10 技能金样例评测（之二）」），聊天里的等价命令是 `/skill-eval`。套件在 `evals/`（随包打进 jar）：`intranet-smoke`（内网冒烟 5 条）、`offline-bench`（离线评测 13 条，含四路真实并行）。新断言与基线对比的口径见 `2026-12-06-内网真实模型冒烟-record.md`。
  能力补齐 WP7（2026-12-14）加了两套上下文策略套件：`context-ab`（5 条：大 grep、长日志、失败堆栈、多轮读写对照、长压缩）和 `context-c`（1 条：闲置后 microcompact）。**套件不带策略**，由命令行 `--config` 给（A 是出厂配置；B 加 `--config context.preservePrefixCache=false --config toolResults.budget.enabled=true`），同一套件跑两遍，再 `--trace-a <A 的 traces> --trace-b <B 的 traces> --out <目录>` 出对比报告。报告多一节「上下文策略对比（A/B）」，把**压缩收益 / 缓存损失 / 任务质量**三组分开写；每臂的策略名取自各用例子进程 init 帧报的实际值，`--run` 时还和「jar 目录配置 + 命令行覆盖 + 用例配置」核对，对不上、子进程没报、或者这一臂是假开启，都在报告开头点名（`--config` 的键写错时不会把跑错的当成另一种策略）。断言可以标 `keyError: true`，单独计「关键错误保留」，照旧决定用例过不过。度量多四项：接口报的缓存命中 / 未命中 token（只累计 `cache_reported=true` 的请求，不报时写「未报」）、峰值输入 token、模型耗时、microcompact 清理条数。评测的子进程在 `<out>/fixtures/<用例>` 那份夹具拷贝里跑，会话是新的。跑法见 `evals/context-ab/README.md`；真实模型上没有跑过。

## 内网效能升级 Phase 0（2026-12-07）

开发文档：`superpowers/plans/2026-12-06-内网效能升级与统一插件平台开发说明.md`；逐项记录：`superpowers/specs/2026-12-07-内网效能升级与统一插件平台-Phase0-record.md`。W1 的 TTFT 收益、W2 的 `rg.exe` 搜索耗时都要在内网真实模型 / Win7 实机上才量得到（W5），当前只有离线单测与请求体逐字节比对。

### W1 模型提速

- **请求前缀保持（`context.preservePrefixCache=true`）**：推理服务的前缀缓存只认逐字节相同，所以请求布局固定为 `[system][稳定项目上下文][历史投影…][尾部动态控制]`，会变的东西一律放最后一条消息里。开启时 `ContextManager.prepareForRequest` 走 `preserveProjection`：不改写已发出去的历史（不做重复工具输出去重、不删中部的 AgentControl、不重贴任务标签、不重渲染摘要），只按当前额度截断超长的单条消息（工具结果、思考、助手正文）；`system` 不再拼记忆索引，索引改随尾部动态控制块走。关掉即回旧投影（原地改写）。子 Agent（`SubAgentLoop`、`SkillTool` 的 fork）继承主循环的开关。正式的历史压缩仍由 `CompactionService` 负责，与这里无关。
- **两种上下文策略实际差在哪（能力补齐 WP7 逐行核对的结论，2026-12-14；投影逻辑没有改）**：A = `context.preservePrefixCache=true`（出厂），逐条只看消息自己的内容——成功的工具输出超过 12000 字符截成头 8000 + 尾 4000，失败的整条留，和它排在第几条无关，预算函数不调用。B = `preservePrefixCache=false` + `toolResults.budget.enabled=true`：保护窗（最近 12 条）里的内容和 A 相同（被截短的另附一行来源引用），离开保护窗之后超过预算字符数（`toolResults.budget.chars`，默认 2000）的结果在**请求副本**里折叠——成功的只留开头 500 字符，失败的只留结尾 1500 字符。所以单轮任务里两者几乎一样，差别出在消息离开保护窗之后。一个例外：每个请求的最后一条消息带着尾部动态控制块，每轮会变，前缀缓存每轮损失这一条。
- **假开启的报告（`core/config/ContextStrategy`，WP7）**：预算开着而前缀缓存也开着时预算**不生效**（`replica-offline.properties` 自己就是这个状态，预设没有动）。`/config` 第一行、命令行 `doctor`、界面 `/doctor`、无界面 init 帧的 `context_strategy`（`name`、`preserve_prefix_cache`、`budget_enabled`、`budget_effective`、`budget_chars`、`microcompact`、`microcompact_idle_minutes`）用的是同一份判定，报的是按当前配置实际生效的策略（`A 前缀稳定` / `B 有界历史` / `旧投影（不按预算折叠）`）；假开启报 `[警告]` 并写出路，microcompact 开着报 `[提示]`（它会改持久会话）。只报告，不替用户切换，也不写配置。
- **microcompact 与缓存观测（WP7）**：microcompact（`microcompact.enabled`，出厂关，闲置阈值默认 60 分钟）改的是**会话内存**；`persistSession()` 只追加一条不带正文的 `state` 事件，带全文的快照每 20 次状态保存才重写一次——占位符要到下一次全量快照才进快照文件，在那之前重启读回原文；关掉开关不会还原已经落盘的占位符。每次清理发一帧 stream-json `microcompact`（`session_id`、`cleaned`，只有条数）和一条时间轴 `microcompact` 事件。请求观测（`request`）多带 `cache_hit_tokens` / `cache_miss_tokens` / `cache_reported`：接口没报缓存字段时是 `false`，两个数是 0，不是「命中率 0」。
- **工具 schema 路由（`tools.schemaRouter.enabled=false`）**：路由开着时 `ToolSchemaRouter` 按任务关键词增删重型工具，任务文本一变 `tools` 数组就变、缓存从头算；内网默认关掉，每次请求带全量已启用工具，`DiscoverTools` 两种设置下都能用。2026-12-20 第二批补齐：`BROWSER` 6 个工具（含 `browserbatch`）、新增 `COMPUTER_USE` 8 个工具（`Screen` / `Mouse` / `Keyboard` / `Clipboard` / `Window` / `ComputerControl` / `ComputerBatch` / `LaunchApp`）；六组关键词全部改为预编译 `Pattern` + `.find()`，英文短词带 `(?<![a-z0-9])…(?![a-z0-9])` 边界（防 `load` / `download` / `webhook` 误命中 `oa` / `web` / `url`），浏览器关键词补 `url` / `http(s)://` / `网址` / `页签` / `oa` / `门户` / `表单` / `dom` / `cdp` / `cookie` 等，桌面关键词补 `桌面` / `截图` / `窗口` / `键鼠` / `剪贴板` / `UIA` / `政务微信` / `关信` 等但不含裸 `程序` / `应用` / `按钮`；`refresh` 单次序列化并缓存 `cachedBeforeTokens` 与 `StopGate.digest`，缓存命中不重复 `TokenCounter.estimate`；`enabled=null` 按空列表、畸形 schema（缺 `function` / `name`）跳过不崩；`remember` 先 `trim` + 转小写并忽略空串；`discover` 220 字符截断遇到高代理回退 1 位，不拆代理对。默认值四处仍为 `false`，未新增配置键。
- **Qwen 并行工具调用（`llm.qwen.parallelToolCalls=auto`）**：以前对 Qwen 固定发 `parallel_tool_calls=false`，和提示词里的批量协议自相矛盾。`false` = 旧行为；`true` = 只在 `requireAction` 恢复轮发 `false`；`auto` = 输出上限不足 4096 token、或关思考、或 `requireAction` 的恢复轮才发 `false`。非 Qwen 服务商不发这个字段。
- **单轮投影缓存**：同一轮里 `estimate` / `shouldCompress` / 建请求 / `requestOverhead` 对同一份历史只投影一次（按消息列表身份 + 每条消息的字段指纹命中，任务、技能、请求档位、预算变化时失效）。界面状态行的两次估算对应两个不同的历史状态（assistant 入历史后、工具结果入历史后），各算一次，`AgentHttpCachePrefixTest` 钉住这个数。
- **小文件读取缓存（`core/tools/CachedTextFile`）**：`project.md` 与项目指令每轮请求都要读，现在按（真实路径, mtime, 大小）缓存，没改过不再读盘解码。文件时间戳的刻度比墙钟粗（FAT32 是 2 秒），同一刻度内连续两次写入可能 mtime 与大小都不变，所以**修改后 4 秒内的文件不进缓存**，每次实读。`MEMORY.md` 的索引原本就按 mtime/大小缓存，未改。`registry.schemas()` 没有加缓存（与说明的方案 3 有出入）：它每轮在内存里重建 JSON、不读盘；插件开关是拉模式生效（每次 `schemas()` 现查 `PluginGate`），加缓存要另做失效；默认开启的缓存打破检测（`cacheBreakDetectEnabled`）还会把 system + 全量 schema 序列化后算一次 SHA-256，开发机实测约 1.3ms/次（合成 90 个工具、约 9.5 万字符），相对模型请求耗时可忽略，不值得为它引入 schema 变陈旧的风险。
- 三个开关都在 `config.properties`；全部设回旧值（`false / true / false`）即恢复 W1 之前的请求行为。无界面模式（`HeadlessRunner`）与界面（`SessionManager`）读同一份配置。

### W2 GrepTool 全面走随包 rg.exe

- **结果整形只有一份**：`GrepTool` 里的 `GrepSink` 负责 `content / files_with_matches / count`、`offset / head_limit`、落盘和截断提示。rg 路径和 Java 回退路径只是两个不同的“命中生产者”，喂进同样的命中就得到同样的输出（`GrepToolRipgrepEnhancedTest` 用 8 组参数逐行比对两条路径）。以前只要带了 `glob / type / output_mode / context / head_limit / offset` 任一参数就跳过 rg，退回逐文件全量读入内存的 Java 遍历；现在这些参数全部原生映射给 rg：`glob` → `-g`，`type` → 查表成 `-g *.<扩展名>`（不依赖 rg 的 `--type` 定义），`files_with_matches` → `-l`，`count` → `-c`，`context` → `-C`，`multiline` → `-U --multiline-dotall`。`content` 模式逐行流式处理，不把结果攒在内存里。
- **rg 输出用 `-0` 解析**：`路径\0行号:正文`（匹配行）/ `路径\0行号-正文`（上下文行）/ `路径\0计数`。以前用正则猜 `路径:行号:内容` 的边界，正文里出现 `12:30:45` 这种片段就会认错路径。`--json` 不能和 `-c` 同用，所以没用它。
- **两条路径的口径**：上下文行沿用既有格式 `文件:行号- 内容`，按文件顺序、相邻的分组并成一段、同一行只出一次，落在别人上下文里的命中行仍按 `:` 输出；Java 回退照此实现。带目录的 glob（`sub/**`）两条路径都按“相对搜索根的路径”匹配（旧回退只比文件名和绝对路径，永远匹配不到）。`!` 开头的 glob 在两条路径里都是排除。`head_limit / offset` 在 `content` 模式按输出行计（含上下文行），在 `files_with_matches / count` 按 offset 跳过前几个文件（沿用切片 29 的写法）。显示层没装下全部时附注 `共 N 条（已跳过前 M 条）` 与全量结果的落盘路径。
- **`type` 的取值**：按空白 / 逗号 / 点切开，登记过的类型名按 `GrepTool.TYPE_EXTENSIONS` 展开（如 `js` 含 `jsx / mjs / cjs`、`yml` 含 `yaml`），其余取值当扩展名本身。
- **仍然走 Java 回退的情形**：没有 rg；rg 退出码 >1（如环视、反向引用这类 Rust 正则不支持的语法）；正则含非 ASCII 字符或 `\b\w\d\s` 这类转义（rg 按 UTF-8 搜索，GBK 文件里的中文会漏配，Java 遍历有 GBK 回退）；搜索根是单个文件。`multiline=true` 只在 rg 路径可用，回退时明确报错，不悄悄按行匹配。
- **rg 进程挂进 Job**：`RipgrepSidecar.Guard` 启动时 `ProcessCleanup.track`，`close()` 时释放（Grep / Glob / 项目搜索对话框共用）。rg 是控制台程序，启动时会带一个 `conhost.exe`，`track()` 的收养逻辑把它一并挂进 Job，关闭时一起收掉、不留孤儿。JVM 里第一次 `track()` 要先加载 JNA（约 300ms），瞬间就结束的进程可能来不及挂入——`track()` 返回 false、不跟踪，不影响结果。

### W3 技能发现、斜杠技能、frontmatter 与 MonitorTool

- **嵌套技能发现**：`SessionManager.applySkillEnhancements` 现在**总是**创建 `SkillPathActivation`（没有条件技能也建）；以前条件技能为空就置 `null`，`AgentLoop.notifySkillActivation` 见 `null` 直接返回，子目录里的 `.minion/skills` 永远发现不了。向上发现以工作区根为上界（`AgentLoop` 每次传 `workspace.workDir()` 的当前值，根目录可热更新、会话可能切进 worktree），越不出工作区。是否“不可见”自顶向下判断：目录自己或任一祖先在固定名单（`.git`、`node_modules`、`target`、`build`、`dist`）里，或被 `.gitignore` 忽略（`GitignoreFilter.isIgnoredDirectory`，祖先被忽略即整棵子树），那里的技能不生效；`.minion/` 自己被忽略不算（项目常把它写进 `.gitignore`，技能照样可用）。会话快照里已有的同名技能不再重复提示。嵌套技能目录有扫描缓存：指纹只取技能文件的（路径, mtime, 大小），目录时间戳不进指纹（NTFS 上目录的修改时间在新建之后还会再变一次，刚建好就比对必然失配）。无界面模式（`HeadlessRunner`）没有接这条装配，行为不变。静态 `SkillPathActivation.discoverNested(Path)` 保留旧行为（不设上界），只为既有调用方。
- **`disable-model-invocation`**：这类技能不向模型暴露——`SystemPromptBuilder` 的技能清单滤掉它，路径激活也不提示；仍然收进会话技能清单，用户 `/skill` 可以调用。（2026-12-17 能力补齐 WP10：与此并列的 `DynamicContextBuilder` 已删除——它在主代码里没有调用方，是条带缺陷的重复提示链。）
- **斜杠技能走同一条链路**：`/skill <名> [参数]` 和 `/<技能名>` 都经 `AgentLoop.loadSkillByUser` → `SkillTool.executeUserInvoked`，正文展开（`$ARGUMENTS`、`${SKILL_DIR}`、命名参数、内联 shell 三道检查）、`context: fork`、24000 字符常驻限额全部生效。以前 `CommandDispatcher` 直接 `offerSkillLoad(原文)`，这些全被绕过。会不会阻塞由 `SkillTool.mayBlock` 判断（fork 子代理 / 内联 shell）：会阻塞的单独起线程跑、结果回到系统行，不占会话工作线程池；其余同步返回。“是不是用户调用”是 `executeUserInvoked` 这个入口自带的内部标志，`SkillTool.execute`（模型调用）**不再读参数 JSON 里的 `userGesture`**——那个字段出自模型，以前模型自己写上就能绕过 `disable-model-invocation`。
- **`SkillAdminTool`**：`update` 只换 `name` 与 `description`（没传 `description` 沿用原来的），其余 frontmatter 键（`when_to_use`、`paths`、`context`、`allowed-tools`、`argument-hint`、`arguments`、`model`、`version`、`agent`、`disable-model-invocation`，连同注释和未知键）逐字保留；以前整个 frontmatter 被重写成只剩 `name` 和 `description`。`create` / `capture` / `import` / `rollback` / `enable` / `disable` 成功后回调装配方，`SessionManager` 用它清空间级技能快照缓存（`skillCache`，已换成并发容器）——此前新建会话还会拿到改动前的缓存。改动仍然在新建会话时生效，已开着的会话不变。
- **后台线程不写 `session.messages`**：`Session.controlNoticeSink` 由 `AgentLoop` 构造时绑到它的 `pendingControlNotices`（线程安全队列），循环关闭时解绑；后台工具一律 `session.postControlNotice(...)`，只入队。`AgentLoop` 在轮边界排空（工具结果全部落完、下一轮请求前；循环空闲时入队的等下一轮开始）。`MonitorTool` 以前由监听线程直接 `session.messages.add`：遍历历史的线程会抛 `ConcurrentModificationException`，还可能把消息插进 `assistant(tool_calls)` 与 `tool` 结果之间（OpenAI 兼容网关 400）。`ControlNoticeBoundaryTest` 钉住这两点。

### W4 回退选择器、工具页、死命令与凭据收口

- **回退选择器**（`RewindSelector`）：回退点行的解析只有一份（`parseRewindEntries`），初始化与回退后的刷新共用。以前刷新时另写了一套“`e` 开头才算”的过滤，而 `eventId` 是随机 UUID，只有约 1/16 以 `e` 开头——回退一次后约 94% 的回退点从界面消失。回退本身挪到后台线程（`minion-rewind`，daemon）：要恢复的文件多时不再卡住 FX 线程；期间「回退」「关闭」禁用，关窗请求被拦下（恢复做到一半退出，代码会和对话对不上）；结果与刷新后的列表经 `Platform.runLater` 回 FX 线程。选择器对主窗口 `WINDOW_MODAL`（开着时不能发新一轮）。窗口只装配不显示的入口是 `RewindSelector.build`，单测走它。
- **设置窗「插件与工具」页**（`ToolsPane`）：每行的配置入口按插件 id 显式区分（`configEntry`）——数据库 → 数据源管理，ssh → 连接管理，`browser` → 浏览器配置，`computerUse` → 只读说明（`ComputerUseInfoDialog`：当前生效的截图上限、点击间隔、剪贴板恢复延迟、动作上限、多显示器，以及“改 `tools.json` 的 `computerUse` 段、重启生效”和安全提示），不认识的插件不给配置入口。以前除数据库和 ssh 外的行全走 else 打开浏览器配置框。弹窗入口收成一个 `Dialogs` 接口，单测传记录器、不开真窗口。
- **斜杠命令**：`/plugins` 并进 `/plugin` 分支，等价 `/plugin list`（以前落在一段永远到不了的死分支后面，回“本版本无 CLI 插件命令”的过时提示）；`/mcp [list]` 经 `CommandDispatcher.mcpStatus` 取 `McpStatusReport.render(mcp.servers())`——每个服务器一行：名称、传输与端点、连接状态、工具数（含因重名跳过的数量）、未启用标记、失败原因（以前去调全库不存在的 `"MCP"` 工具，回“MCP 功能尚未注册”）。清单不回显启动参数、env、headers（里面常带令牌）：stdio 只给程序名，地址去掉查询串与用户信息，路径里超过 24 个字符的段打码。两条命令都进了 `/help` 与 Ctrl+K 面板。
- **凭据不再明文落盘**（`SecretRef` + `CredentialProtector`，接到 `ToolStore` 与 `McpStore` 上）：
  - 范围：`tools.json` 里三种数据库的数据源密码、ssh 连接的密码与私钥口令；`mcp.json` 里 `Authorization` 头和名字含 `token / secret / key / password` 的 headers / env（不分大小写，`SecretRef.isSecretKey`）。其它字段原样留在文件里。
  - 形态：磁盘上写 `secret:<密钥名>`，值在 `.minion/secrets.json`（`SecretStore`，主密钥由 DPAPI 按当前 Windows 用户保护）；**内存对象里始终是明文**，连接、弹窗、脱敏这些读取方都没改。密钥名是 `cred.tools.<段>.<条目名片段>-<哈希>.<字段>` / `cred.mcp.<服务器>.h|e.<键>`，由条目名决定：改名即换名，旧名下的条目在文件写成功后回收（`retain`，只在本存储的前缀下、且文件里确实有引用时才动）。
  - 迁移：启动读入时，文件里还是旧明文的格先转存密钥库，再把文件上那一格改成引用并原子写回（`.tmp` + move）。之后每次保存，内存里的明文转存密钥库后只落引用。解不开的引用（密钥库条目丢了）在内存里是空串，落盘时占位原样保留——密钥库恢复后还能解开，用户重新填写则写回同一个密钥名下。
  - 回退：密钥库不可用（DPAPI 不可用又没设主密码）时读写自动退回明文，不丢配置；配置键 `credentials.protect=false` 关掉整套收口（回旧行为），此时读到的引用会被还原成明文写回文件。没接密钥库的单参 `ToolStore.load / McpStore.load` 仍是明文。
  - 装配：`SecretStore.shared(jarDir, v2)` 按 jar 目录共用一个实例，`Main` / `HeadlessRunner` / `SessionManager` 里的密钥库是同一个。`DiagnosticLog` 在 `Main` 里提前到配置读入之前初始化，迁移与回退的告警不再丢。
  - 可见性：`/doctor` 多了「凭据引用」一行——解不开的引用（点名 `tools.json` / `mcp.json` 与条数）、密钥库退回明文的原因、或回退开关关着的状态。`Secrets` 工具不列 `cred.` 条目、也拒绝经它改删（改了会被下一次保存覆盖，删了会让对应密码变空）。另有一行「明文备份」（2026-12-17 审计）：`model.json.pre-secrets.bak` 还在就提醒确认后手动删除，不自动删，命令行 `doctor` 有同一句。启动参数里认凭据的名单和写法在 `ArgSecrets` 一处（名单里的选项——等号 / 冒号 / 下一个参数三种写法，凭据类的头，`--auth` 后面的凭据，带凭据的地址和 `键=值` 连接串），`McpStore` 找敏感格、这一行的计数、旧 `trust.json` 里 MCP 记录的 preview 清理都走它。
  - 升级影响：首次启动会把现有明文就地迁移。`.minion/master.key` 与 `secrets.json` 绑定当前 Windows 用户与电脑——把整个安装目录拷到别的机器或别的用户名下，凭据解不开，要重新填写（`Import-Old-Settings.ps1` 为此补上 `master.key` 的拷贝）。要把 `tools.json` 连同密码分发到多台机器时，先设 `credentials.protect=false`。MCP stdio 的启动参数、`model.json` 的 apiKey 不在本次范围内，仍是明文。

## 内网效能升级 Phase 1（2026-12-07）

开发文档同上。W6 没有新增配置键：信任复核的开关就是既有的 `trust.store.v2`。W7 新增一个键：`plugins.scriptTools.readOnlySkipConfirm`（默认 false）。W8 新增一个键：`plugins.requireSignature`（默认 false）。

### W6 外部包插件的贡献点

- **插件能贡献什么**（`PluginLoader.Runtime`）：skills / commands / agents 是资料级能力，照常装载；`hooks/hooks.json` 与清单里的 `mcpServers` 是可执行能力，**每条各有一份信任规格**（`TrustedExecutable`，类型 `plugin`、编号 `plugin:<插件>:hook:<短哈希>` / `plugin:<插件>:mcp:<服务>`、作用域 `user`），指纹里有插件目录、命令、参数、env、请求头、引用脚本的真实路径与内容。指纹已在信任库里的才进 `Runtime.hooks` / `Runtime.mcpServers`；没批准的不执行、不连接，逐条记入 `Runtime.pendingTrust`，等 `/plugin approve <插件名>`。`lspServers` / `statusLine` 没有执行接线——能力补齐 WP17 起声明了它们的包在包校验里按不支持明确拒绝（`[plugin.unsupported]`：装不上、不装载，见下面「插件 API 契约」）；装载时列进 `unsupportedCapabilities` 的那一句只留作防线（校验被绕过时也不会执行）。WP16 起，声明了 `userConfig` 而必填项没填齐（或配置读不出来）的插件整包不装载，连技能一起（见下面「插件的用户配置」）。
- **单条畸形声明只跳过它自己**：`mcpServers` 的键不合规、缺 `command` / `url`、`args` 不是字符串数组、`env` / `headers` 的值不是字符串 → 这一条跳过并记入 `loadIssues`，技能、命令、别的服务器照常；`hooks/hooks.json` 无效 → 这个插件的 hook 一条都不接并说明原因。以前读 `command` 时拿到的是整个 JSON 对象，一条畸形就让整个装载抛异常，所有插件的技能一起消失。
- **信任复核的开关**：复核开关就是 `trust.store.v2`。关掉 = 应急排障口径：可执行能力不经复核即启用，但在 `Runtime.trustNotices` 里逐条写明「未经复核即启用」，执行前、连接前的复核也一并跳过。没有信任库可用（装配方传 null）= 一律记为待批准，不冒充已复核。
- **批准落在哪**：jar 目录的用户级信任库（`<jarDir>/.minion/trust.json`），与 MCP 闸门、IDE 桥接同一个文件。`/plugin approve <名>` 列出待批准项（命令与参数、环境变量 / 请求头的**名字**、引用脚本；值不显示）→ 确认后写库 → 重新装载；`/plugin revoke <名>` 撤销该插件的全部批准。脚本内容变了、插件升级换了缓存目录 → 指纹对不上，这一条重新变成待批准；脚本改回原样则旧批准继续有效。装载结果的系统行与下一个新建会话各提示一次哪个插件有几项在等，`/plugin list` 的每个插件行后面也标。
- **插件 hook**（`HookSystem`）：结构与项目的 `cc-hooks.json` 相同，`${CLAUDE_PLUGIN_ROOT}` 换成插件目录；在插件目录里运行（命令里的相对脚本路径找得到）。附到每个会话的 `HookSystem` 上（`attachPluginHooks`），与项目 hook 共用事件点；重载时当场附到已打开的会话上，摘掉即全部摘除。执行前按它自己的信任规格再核一次（`Hook.pluginTrust`），指纹变了就跳过这一条。hook 进程现在 `ProcessCleanup.track` 挂进 Job：它留在后台的子孙进程随它一起结束，超时 / 中断时整棵树回收。项目 hook 的指纹口径逐字段没变，W6 之前的批准继续有效。`Outcome.executed` 现在是真正起了进程的条数（被复核跳过的不计，以前按匹配数报）。
- **托管 MCP**（`McpManager.registerManaged`）：名字固定 `plugin:<插件>:<服务>`，只在内存里、不进 `mcp.json`（用户的服务器表照旧）；连接、调用、工具注册与用户配置的服务器走同一条路（`doConnect`），`.cmd` / `.bat` 入口同样由 `McpCommands` 包 `cmd /c`。stdio 启动前按登记时的规格再核一次：批准后被改过或被撤销 → 不起子进程，状态 FAILED、原因写明去哪里重新批准。WP16：`env` / `headers` 里写的 `${userConfig.<键>}` 以引用的身份进规格与指纹，真值在复核通过之后才加到启动快照上（`LaunchOverlay`）。注销即断开、子进程退出、工具从所有会话摘掉。远程传输（`sse` / `http` / `streamable` + `url` + `headers`）没有本地子进程，但地址与请求头同样纳入批准。
- **整次连接按同一份启动命令**（2026-12-14 修复，`McpServer.launchSnapshot`）：握手对三个协议版本逐个重试、每次重试各建一条新传输。以前每建一条都现读服务器对象上的命令 / 参数 / env，而信任复核只在整次连接的最前面做一次；复核之后设置窗口改了这个服务器（设置窗口原地改的就是管理器手里那个对象），后面的重试就按改过的命令启动子进程，不再复核。现在 `doConnect` 开头把启动配置复制一份冻结起来，复核用的和建传输用的都是它；用户配置的服务器和托管服务器走同一条路（`McpManagerLaunchSnapshotTest`）。没有配置键。
- **信任库在进程内只对应一个实例**（`ProjectTrustStore.shared(jarDir)`）：以前装配方各 `load` 一份，每个实例把整份条目读进内存、批准时整份写回，后批准的实例会把它加载之后别人批准的条目覆盖掉。`Main`（MCP 闸门）、`SessionManager`（插件、IDE 桥接）现在都取共享实例；只读一次、不写库的场合仍可直接 `load`。
- **子代理定义**（`AgentDefinitions`）：Markdown 正文就是该子代理的角色提示词（以前 frontmatter 之后直接丢掉），放在系统提示词最前面，通用工具规则跟在后面；换行统一成 `\n`，超过 16384 字符截断（不留下半个代理对）。`modelTier`（或老写法 `model` 恰好是层级名）→ 调用方没指定层级时按定义的；写清单以外的值由派发处明确拒绝，不悄悄换成主模型。项目里的同名定义优先于插件里的。技能 frontmatter 的 `agent` 指向一个定义时，fork 子代理沿用它的角色提示词。`/agents` 列出内置三个 + 项目 + 已启用插件的定义，标明来源、工具面、模型层级、角色提示词长度。
- **插件命令**（`commands/<名>.md` → `/<插件>:<命令>`）：frontmatter 的 `description` / `argument-hint`，正文是提示模板（`${CLAUDE_PLUGIN_ROOT}` → 插件目录，`$ARGUMENTS` → 参数原文，不折叠空白；正文没有 `$ARGUMENTS` 却带了参数时参数跟在后面）。只写 `/命令` 时要在已启用的插件里独一无二，重名时列出带斜杠的候选。只有 frontmatter 的空命令不发。命令每次分发时取，重载后对所有会话立即生效；内置命令与技能别名排在它前面（插件起了个 `/help` 同名的命令也抢不走 `/help`）。进了 `/help`、Ctrl+K 面板与 `/` 弹层（标 `[插件:<名>]`）；技能来源标签分项目 / 内置 / 插件三种（以前插件技能被标成内置）。
- **生效时机**：命令、hook、托管 MCP、脚本工具重载后立即对所有会话生效；技能与子代理定义原先是会话级快照（新会话生效），W8 起已打开的会话在下一轮开始前自动跟上（见下面 W8 的「热生效」）。停用 / 卸载 / 撤销批准后，托管 MCP 的子进程随即退出。
- 回归：`PluginContributionsIntegrationTest`（真实 `SessionManager` + 伪 MCP 服务器，从「未批准 → 批准 → 撤销 → 再批准 → 停用」走完整条链）、`PluginLoaderTest`、`HookSystemPluginTest`、`McpManagerManagedTest`、`SubAgentDefinitionDispatchTest`、`ProjectTrustStoreTest`。代码与离线单测通过，待内网实机验收。

### W7 声明式脚本工具

- **声明**：包目录里的 `tools/<名>.json`。包是已启用的插件（包根的 `tools/` 与它每个技能目录下的 `tools/` 都算，归属仍是插件）或项目 / 内置的技能目录。内网团队不改 Java、不重打 fat jar 就能加工具：写一个脚本、配一份 JSON Schema。字段：`name`（字母开头，只含字母 / 数字 / 下划线，不超过 40 个字符）、`description`（给模型看的用途说明）、`runtime`（`python` / `cmd` / `powershell` / `bash`）、`entry`（入口脚本，相对包目录，须在包目录内、各级都不是符号链接、扩展名与运行时匹配）、`parameters`（JSON Schema，`type: object` 且带 `properties`）、`readOnly`（默认 false）、`highRisk`（默认 false）、`timeoutSeconds`（1..600，默认 60）、`env`（WP15：要从宿主环境读取的变量，变量名 → `required` / `optional`，见下面「环境变量」）、`userConfig`（WP16：环境变量名 → 插件 `userConfig` 里的配置项名，运行时把值放进子进程的环境变量，见下面「插件的用户配置」）。一个包最多声明 16 个；单条不合规矩只跳过它自己并记入 `loadIssues`，同包的技能、Hook、别的工具照常。
- **模型看到的工具名**：`plugin_<插件>_<名>` / `skill_<技能>_<名>`（插件 / 技能名里不是 ASCII 字母数字下划线的字符换成 `_`），不超过 64 个字符；与内置 / MCP 工具重名时不覆盖、记日志。
- **调用协议**（`ScriptToolRunner`）：校验后的参数写进一个临时 UTF-8 JSON 文件，路径经环境变量 `MINION_INPUT_JSON` 和第 1 个命令行参数交给脚本（Win7 的 GBK 命令行放不下也不该放中文和长参数）；另给只读上下文 `MINION_ENTRY`（入口脚本）、`MINION_PLUGIN_DIR`（包目录）、`MINION_WORKSPACE`（工作区根）。工作目录是工作区当前目录，而且一定在批准的工作区里：当前目录在工作区外时退回工作区根目录（2026-12-17 审计修复第四批，WP15 第 4 条——执行器这一层能强制的唯一一条路径约束；脚本以当前用户的全部权限运行，读写别的路径、联网没有 OS 沙箱拦）。子进程的环境从零搭（WP15，见下面「环境变量」）。标准输出可以是纯文本，也可以是一个约定 JSON 回执 `{"ok":true,"output":"..","error":"..","artifacts":["路径", {"path":"..","title":".."}]}`。python 用 `-X utf8 -u` 起（解释器沿用 `python.path` 的解析与环境）；bash 走 Git Bash；powershell 走 `-NoProfile -NonInteractive -ExecutionPolicy Bypass` 加一段固定的包装命令（输出统一 UTF-8；`.ps1` 要带 UTF-8 BOM，否则 Win7 的 PowerShell 2.0 会把中文读坏）；cmd 入口是 `.exe` 就直接起，`.cmd` / `.bat` 经一层固定的 ASCII 包装脚本 `cmd /d /c` 调用——路径只经环境变量传，带空格、中文的路径不会被 cmd 的引号规则拆碎（批处理文件本身保持 ASCII）。输出编码：开头 8KiB 按严格 UTF-8 解得通就是 UTF-8，否则按 GBK 解。
- **闸门一：装载与批准**。声明进 `PluginLoader.Runtime.tools`（`Approval.KIND_TOOL`），指纹口径与 hook / MCP 相同——运行时、脚本路径、脚本内容**连同脚本所在目录（含子目录）下的其余文件**（`__pycache__` / `.pyc` 不算，上限 64 个文件；入口就在包根上时只算它自己）。改说明、改参数 schema 不用重新批准；换脚本、改脚本内容、插件升级换了缓存目录都要。执行前每次重新枚举脚本目录（`spec()` 现算，不在解析时定死）：批准之后目录里多出一个模块、脚本被改过、或批准被撤销 → 不起进程，提示 `/plugin approve <名>` 重新批准；脚本目录里出现符号链接 → 这份声明不认。
- **闸门二：参数**。按声明的 schema 校验（必填、`type`、`enum`；写了 `additionalProperties: false` 才拒绝未声明的参数），在权限确认**之前**执行（`AgentLoop.invalidInput`）——参数不对的调用不弹确认卡；PreToolUse hook 改过参数后再校验一次。`Tool.validateInput` 这个接口此前没有调用方，现在调度侧对所有工具都调（现有工具都没覆写，行为不变）。
- **闸门三：确认**。`ScriptPluginTool.isHighRisk` 默认恒为 true：每次调用都要用户确认，确认卡上写明是哪个包的哪个脚本。只有「声明了 `readOnly: true` + 确实经过批准（复核没关、指纹仍然对得上）+ 配置 `plugins.scriptTools.readOnlySkipConfirm=true`（默认 false）」才免确认；声明了 `highRisk: true` 的永远确认。确认之后仍可以用权限规则（「总是允许」）放行，口径与 MCP 工具相同。
- **闸门四：资源锁**。工具不自述只读（`isReadOnly` 恒 false）：脚本什么都能碰，调度侧按「未知代码」给它工作区写锁，计划 / 只读回合里不执行。
- **进程治理**：子进程 `ProcessCleanup.track` 挂进 Windows Job；超过 `timeoutSeconds` 整棵树强杀；脚本正常退出后关掉它的 Job，留在后台的子孙进程一并结束（要长跑走后台任务，不要在脚本工具里起）。stdout 走 `TruncatedOutput`（内存头尾 + 超限落盘），stderr 内存截断到 16000 字符。这不是 OS 沙箱：脚本以当前用户的全部权限运行，靠的是批准前的信任复核与每次调用的确认。
- **环境变量（WP15，`ScriptToolEnvironment`）**：子进程的环境从零搭，只带两类——系统基础项（`SAFE`：`SystemRoot / Windir / SystemDrive / ComSpec / PATH / PATHEXT / TEMP / TMP / OS`、处理器信息、`ProgramData / ProgramFiles / CommonProgramFiles` 一族、`USERPROFILE / HOME / HOMEDrive / HomePath / APPDATA / LOCALAPPDATA`、`LANG / LC_ALL / LC_CTYPE / TZ / TERM`）和这份声明里写明的变量（`env`）。变量名不分大小写比对（本机 Zulu 8 的 `ProcessBuilder` 环境表按大小写查，所以不依赖它），带给脚本时保留宿主里的写法。`JAVA_HOME`、`MAVEN_HOME`、代理、各种 token、`MINION_*` 默认到不了脚本——以前子进程原样继承宿主环境，`MINION_MODEL_KEY` 这类密钥脚本读得到。声明的变量名进信任指纹（值一律留空：增减变量要重新批准，宿主里换了值不用）和批准材料 / 确认卡（「从宿主环境读取（值不显示）: 名字（必填 / 可选）」）。缺必填值：已安装的插件健康检查不通过（按既有口径整个插件不装载，报告里点名）、`--plugin-dir` 目录和技能目录只跳过那一个工具。`MINION_` 开头的变量不能声明；运行时自己设置的变量（`PYTHONIOENCODING`、Conda 的 DLL 目录、4 个 `MINION_*` 协议变量）在收窄之后再加。脚本失败且没声明任何变量时结果里提示一句。退出键 `plugins.scriptTools.fullHostEnv`（出厂 `false`，新会话生效）：`true` 退回继承宿主的全部环境；界面（`ToolAssembler.scriptRunner`）和无界面（`HeadlessPlugins`）读同一个键。插件托管的 MCP stdio 子进程不在这一条里（仍继承宿主环境）。Win7 上的表现未实测。
- **批准落在哪**：插件脚本工具随插件批准（`/plugin approve <插件名>`，信任库编号 `plugin:<插件>:tool:<名>`）；技能目录里的写作 `/plugin approve skill:<技能名>`（编号 `skill:<技能>:tool:<名>`，`/plugin revoke skill:<技能名>` 撤销）。批准一律落 jar 目录的用户级信任库，不落项目目录——仓库里带一份 `trust.json` 不能预先批准代码。没批准的不注册；技能是会话级快照，所以建会话时装一次，批准之后补进所有已打开的会话、撤销之后从所有会话摘掉（`syncScriptTools` / `registerSkillToolsToAllSessions` / `removeSkillToolsFromAllSessions`）。建会话时有没批准的，系统行提示怎么批准；信任复核关掉（`trust.store.v2=false`）时照常注册，但系统行同样明示「没有经过信任复核」（每次调用仍要确认）；`/plugin list` 列出当前空间技能目录里的脚本工具和批准状态。
- **成果文件**：回执里的 `artifacts` 进 `ToolResult.artifacts`，由 `GeneratedArtifactCollector` 按与别的工具报告的路径相同的规则收集。
- **与开发文档的差异**：§7.2 没有列 `plugins.scriptTools.readOnlySkipConfirm` 这个键（新增，默认 false；回退 = 配置里删掉这一行）；技能的脚本工具没有单独做成一个 `SkillScriptTool` 工具，而是技能目录下的 `tools/<名>.json`，走与插件同一条批准链。
- **已知限制 / 待实机**：开发机上是 Python 3.14 跑的测试，内网目标是 3.7.6（测试脚本避开了 3.8+ 的语法）；cmd 脚本里的中文输出按 GBK 解，脚本文件本身保持 ASCII。WP15 收窄子进程环境之后，Win7 的 PowerShell 2.0 / Git Bash 只带系统基础项时是否正常没有实机验证。无界面模式装载插件见下面 W8。
- 回归：`ScriptPluginToolTest`（四种运行时实跑、篡改后拒绝执行、超时杀整棵树、后台子孙进程回收、编码探测、坏声明跳过）、`ScriptToolSessionIntegrationTest`（真实 `SessionManager`：未批准不注册 → 批准 → 已打开和新建的会话里都有 → 参数校验先于确认 → 撤销后各会话摘掉 → 技能前缀）、`PluginLoaderTest.scriptToolsAreReviewedLikeOtherExecutables`、`GeneratedArtifactCollectorTest`。代码与离线单测通过，待内网实机验收。

### W8 离线分发、验签、权限声明、依赖锁定与热生效

- **单包离线导入**（`PluginInstaller.installArchive`）：`/plugin install <包.zip>`，不依赖任何市场。解到缓存根下的暂存目录，包名、版本、integrity、签名、依赖全部通过后才原子换成正式版本目录（来源登记为 `zip`）。压缩包里要么只有一个插件目录（右键压缩一个文件夹），要么 `.minion-plugin/plugin.json` 就在压缩包的根上；必须带 plugin.json。安全解压：只建普通文件和目录（不建链接），拒绝路径穿越、绝对路径、反斜杠、冒号、Windows 不允许的字符、重复条目与大小写重名、文件 / 目录同路径冲突；条目数不超过 4096、单文件不超过 64 MiB、解压后不超过 256 MiB。条目名先按 UTF-8 解，解不出（Win7 资源管理器压的包用系统代码页）按系统代码页重来一遍。
- **完整性收紧**（`PluginPackageVerifier`）：`integrity` 清单一旦提供就必须覆盖包里的每一个文件，清单外的文件按篡改处理（只有 plugin.json 自己、`signature.sig`、`__pycache__` 与 `.pyc` / `.pyo` 除外）。没提供清单的包照旧只做结构检查。integrity 的格式沿用现有的 `{ "<相对路径>": "<sha256>" }`。
- **验签**（`PluginSignature`）：只用 JDK 自带的 `SHA256withRSA` / `SHA256withECDSA`。签的是 `.minion-plugin/plugin.json` 的原始字节，签名放 `.minion-plugin/signature.sig`（DER、Base64 文本或 PEM 都行）；公钥放 `<jarDir>/.minion/trusted-keys/*.pub` / `*.pem`（X.509，DER 或 PEM），任意一把验得过就通过。三条口径：带了签名却验不过的包，无论是否强制验签都拒；`plugins.requireSignature=true` 时没有签名的包一律拒（装、回退、健康检查、装载同一口径）；带签名的包必须同时带 integrity 清单（签名只盖住 plugin.json，其余文件靠清单盖住）。内网用 openssl 签发与导出公钥，私钥不出内网。**没有签名、只有 integrity 清单的包挡不住蓄意篡改**（清单自己就能被整份换掉），那种情况靠的是每条可执行能力的信任复核。
- **权限声明**（`PluginPermissions`）：`plugin.json` 可选的 `permissions: { fsRead: [], fsWrite: [], exec, network: [], mcp }`。本机没有 OS 沙箱，fsRead / fsWrite / network 拦不住脚本，所以效力在三处：进批准材料（批准弹窗第一项、`/plugin list` 每个插件行）；进指纹（声明本身是一条信任记录 `plugin:<插件>:permissions`——没批准或声明无效时插件的所有可执行能力一律搁置，声明一变全部变回待批准，脚本工具每次执行前、MCP 每次连接前把这条记录与各自的指纹一起复核）；可机械核对的一致性（`exec:false` 却带 Hook / 脚本工具 / stdio MCP、`mcp:false` 却声明 MCP、`fsWrite:[]` 却有不声明只读的脚本工具、`network:[]` 却有远程 MCP，这些互相矛盾的条目直接跳过）。声明写错按无效处理；没写的键算未表态；没声明 permissions 的插件行为不变。
- **传递依赖与锁文件**（`PluginDependencies` / `PluginLock`）：装一个插件时从它出发做深度优先的传递解析，只看已安装的与本地市场里的，不联网。缺的依赖按「被依赖的在前」自动装；循环依赖、缺依赖、版本不满足在动任何文件之前报清楚；版本冲突写明是谁要求了什么，包括与别的已安装插件的要求冲突（升级公共依赖不能把别的插件弄坏）。已安装且满足的依赖直接沿用，被停用过的自动启用并说明。安装是事务（`installPlan`）：多插件按序落位，任何一步失败，之前的全部撤销，安装记录与启用状态恢复到事务开始之前。`.minion/plugins/plugins-lock.json` 每次装 / 卸 / 回退成功后原子重写，记录版本、来源、包级 SHA-256（每个文件的「相对路径 + 内容摘要」再摘要，不含 `__pycache__` / `.pyc`）与对各依赖的版本约束；健康检查发现包内容与锁文件摘要不一致即报——没带 integrity 清单的包装好之后被改过也能发现。
- **健康检查**（`PluginInstaller.health`）：依赖只校验「已安装、已启用、版本满足」，原市场源移除后不再误报。卸载时说明谁依赖它。
- **统一门面**（`PluginControl`）：内置工具插件与包插件的 `listAll` / `enable` / `disable` / `install` / `uninstall` / `rollback` / `health` / `reload` 只此一套；装配方用 `onReload` 接上「状态一变就重载」。界面的 `/plugin` 各子命令都经它走。
- **热生效**（`PluginRuntimeSnapshot`）：`SessionManager` 在 `AtomicReference<PluginRuntimeSnapshot>` 里维护当前快照（插件技能 + 子代理定义，带版本号），每次重载版本号加一；每个会话的 `AgentLoop` 在**每轮开始前**比对版本号，变了就让装配方把这个会话的技能与子代理定义换成当前快照（按原来的装配口径重装一遍：paths 条件技能拆分、项目级同名优先）。所以停用 / 启用插件：命令、Hook、托管 MCP、脚本工具当场对所有会话生效，技能与子代理定义从各会话的下一轮起生效，不用新建会话。内置工具插件的启停本来就是下一轮工具请求生效（注册表的 gate 拉模式）。
- **无界面模式装载插件**（`HeadlessPlugins`）：`minion -p` 与 SDK 双向模式和界面看到同一份插件——内置工具插件按 tools.json 的启用状态进注册表（受 `--allowedTools` 约束，子代理的注册表共用同一个 `ToolPluginManager`）；默认已启用的已安装插件照常装载；`--plugin-dir <目录>`（可重复）不经安装器直接装载，目录本身是一个插件包、或它的每个子目录是（`PluginLoader.loadDir`：不查安装记录与锁文件，包结构 / integrity / 签名的口径与安装的一样）。没有审批界面：Hook / MCP / 脚本工具只续用界面上批准过的，没批准的记在 `pendingTrust` 里（`-p` 模式写到 stderr）。`reload_plugins` 经 `HeadlessPlugins` 重新装载并写回活跃的 `AgentLoop`（技能、子代理定义、脚本工具、Hook、托管 MCP），回报里 `applied: true`；插件命令在无界面模式下没有分发入口，不装载；`-p` 单次模式没有 McpManager，托管 MCP 只在 SDK 双向模式下登记。
- **与开发文档的差异**：文档写「按 PluginVersion 做 BFS」，实现为深度优先的后序遍历（同样的约束检查，直接得到拓扑序）；「运行时对照已批准权限执行最小权限检查」实现为上面权限声明那一条的三处效力（不假装能拦文件与网络）；文档引用的停用文案「下一轮起完全失效」在现有代码里已不存在。
- 回归：`PluginPlatformLifecycleTest`（14 项：离线导入、清单外文件、RSA / ECDSA 验签与篡改、强制验签、ZipSlip / 重名 / 上限、系统代码页条目名、传递依赖与锁文件、循环与冲突、共享依赖升级、移除市场后的健康检查、锁文件摘要、事务中途失败回滚）、`PluginLoaderTest`（权限声明 4 项）、`ScriptToolSessionIntegrationTest.disablingAPluginTakesEffectOnTheNextTurnOfTheSameSession`、`HeadlessPluginsTest`（`-p` 端到端 + `reload_plugins` 写回）、`McpManagerManagedTest`、`PluginPermissionListingTest`。验签与 `--plugin-dir` 只在本机单测里验证过，内网的密钥管理与签发流程待实机验收。

**插件的用户配置：`userConfig`、秘密引用与按声明注入（能力补齐 WP16，2026-12-14；没有新增配置键、没有改任何默认值。只有声明了 `userConfig` 的插件才有下面的行为，没声明的行为不变）**

- **声明**（`PluginUserConfig`）：`plugin.json` 里可选的 `userConfig` 对象——配置项名字 → 每一项的声明。名字须字母开头、只含字母 / 数字 / 下划线、不超过 40 个字符，一个插件最多 32 项。每项认这些键：`type`（`string` / `integer` / `number` / `boolean`，必写）、`title`（不写 = 名字，不超过 80 个字符）、`description`（不超过 500 个字符）、`required`、`default`、`enum`（只有字符串能写，最多 32 个取值）、`sensitive`（只有字符串能声明成敏感；值只进密钥库，任何地方都不显示）、`pattern`（与 JSON Schema 同一个口径：值里找得到就算符合，要整体匹配自己写 `^` `$`；只有字符串能写）、`minLength` / `maxLength`、`minimum` / `maximum`、`scope`（现在只认 `user`）。出现不认识的键、类型不对、默认值和自己的声明对不上、必填项或敏感项带 `default`、`scope` 写了别的值——整个声明无效：包装不上（`PluginPackageVerifier`），已经装上的健康检查不通过、不装载。敏感项不能带默认值：密钥不写进插件包。
- **值存在哪**（`PluginConfigStore`）：`<jarDir>/.minion/plugins/config/<插件>.json`，内容是 `{"v":1,"plugin":"<名>","values":{…非敏感项的值…},"secrets":{"<配置项>":"secret:cred.plugin.<插件>.<配置项>"}}`。敏感项的值只在密钥库（`SecretStore`，名字 `cred.plugin.<插件>.<配置项>`，是受管密钥，`SecretsTool` 读写不到），配置文件里只有引用。写的时候先写密钥再写引用，清除的时候先删引用再删密钥：中途断电最多留下一条没人引用的密钥，或者一个解不开的引用（后者报「重新填写」），不会出现「引用在、密钥没了」却被当成没有配置。文件版本不认识、读不出来 → 按「配置不可用」处理而不是「没有配置」，插件不装载并说明原因。读出来的值按**当前**的声明再核一遍（升级后声明收紧、文件被手改过都会被发现）；文件里有、声明里没有的键留着不动、不参与解析（升级 / 回退不丢值）。配置按清单里的插件名存：`--plugin-dir` 装载的同名插件与已安装的同名插件读同一份。
- **缺必填项 = 整个插件不装载**：技能、命令、子代理定义、Hook、MCP、脚本工具一起不出现，不做「部分加载」。原因写进装载结果（`Runtime.loadIssues` / `Runtime.unconfiguredPlugins`）、`Health.configProblem`、`/plugin list` 的插件行和 `/plugin reload` 的汇总，各带一句怎么补（设置页「插件与工具」里这个插件的「配置…」、`/plugin config set`，或先 `/plugin disable`）。没有接入配置存储的场合（装配方没给 `PluginConfigStore`）声明了 `userConfig` 的插件同样不装载，不带着空值运行。`PluginInstaller` 的两参 / 三参构造就是这种——它不替调用方打开密钥库（`secret.store.v2=false` 是应急回退，按 v2 打开会把旧条目迁走）；主代码里正式装配的 5 处都显式按 `config.secretStoreV2()` 传模式。
- **按声明注入，不整包灌**：值要在每条可执行声明里写明读哪几项，没写明的项运行时拿不到。
  - 脚本工具：`tools/<名>.json` 里的 `"userConfig": {"<环境变量名>": "<配置项>"}`（只有插件的脚本工具能写；技能目录里的写了，这一个工具跳过）。运行时（`ScriptToolRunner.launch`）把这些值放进子进程的环境变量；变量名不能以 `MINION_` 开头、不分大小写不重复，配置项必须是这个插件声明的。信任指纹与批准材料里只有「哪个环境变量读哪个配置项」（指纹里写的是 `${userConfig.<键>}` 这个引用），**值不进指纹**：轮换密钥不用重新批准，换成读别的配置项要。`plugins.scriptTools.fullHostEnv=true` 时声明的配置照样注入。
  - 托管 MCP：`mcpServers.<服务>.env` / `.headers` 的值可以**整个**是一个 `${userConfig.<键>}`——只有这一种写法支持。写在启动命令、参数、地址里，或和别的文字拼在一起，或指向没声明的键：这一条声明跳过并写明原因（命令与参数会出现在进程列表和日志里）。服务器的 `env` / `headers` 与信任规格里保留的是引用本身，真值只在启动那一刻（`McpManager.LaunchOverlay`，信任复核**之后**）加到启动快照上：不写进 `mcp.json`、不进指纹、不出现在 `/plugin list` 与批准材料里。重载时按值比较：密钥轮换之后 `/plugin reload` 会断开并用新值重连这台服务器（MCP 进程只在启动时取值，改了配置不重载不生效）。
  - Hook 读不到用户配置；技能正文、命令模板、子代理定义里不做替换。
- **填在哪**：界面是设置页「插件与工具」里这个插件行的「配置…」——只有声明了 `userConfig` 的插件才有这个按钮（`PluginConfigDialog` / `PluginConfigForm`）：敏感项是密码框、不回填、留空 = 保持不变，另有「清除已保存的值」；枚举是下拉框、布尔是勾选框；界面线程上校验、后台线程上保存，保存后自动重载。对话里：`/plugin config <插件名>` 只列元数据与现状（敏感项只说有没有设置），`/plugin config set <插件名> <配置项> <值>` 只接受非敏感项（敏感项拒绝并指向设置页——值会留在对话记录里），另有 `unset`、`purge`（删配置文件和这个插件自己的 `cred.plugin.<插件>.*` 密钥，别的插件的不动）。命令行：`minion plugin config <插件名>` / `set <插件名> <配置项> <值>` / `set <插件名> <配置项>`（敏感项的值只从标准输入读第一行；写在命令行上会被拒绝——会留在 shell 历史和进程列表里）/ `unset <插件名> <配置项>` / `purge <插件名>`；任何错误、或清单里有缺的必填项，退出码都是 1。
- **三个运行面的口径**：界面——装载时缺必填项就整包不装载，怎么补的提示进系统行。`minion -p`——快速失败：发任何模型请求之前退出码 1，stderr 一行 `[minion] 已启用的插件没有装载，本次运行没有发起模型请求: …`。SDK 双向模式——发 `system` 通知（子类型 `plugin_config_missing`）之后**继续**运行（不替调用方决定要不要停），`reload_plugins` 的结果里列出这些插件（它的 `health` 按同一份配置存储报健康与否）。三个运行面读同一份文件与密钥库。
- **生命周期**：安装、升级、重载、启停都不动用户配置；卸载保留配置文件与密钥（卸载的说明里指向 `/plugin config purge`），重装同名插件可以恢复；停用不清除。升级后声明多出一个必填项 → 升级后的插件不装载并说明；回退后文件里多出来的键留着、不影响。`PluginConfigStore` 的写是进程内互斥 + 临时文件替换，但**没有跨进程锁**：界面和命令行同时改同一个插件的配置是「后写的赢」，和 `secrets.json` 本身同一个口径。
- **没做的**：作用域只有 `user`（项目级配置没做，写别的值直接拒绝）；Win7 上的 DPAPI、真实使用 `userConfig` 的内网插件包都没有实测。开发说明 WP16 第 5 条（与版本缓存分离的插件数据根、容量与升级迁移规则）12-16 另做了一包，见下面「持久数据目录」。
- 回归：`PluginUserConfigTest`（声明的解析与拒绝）、`PluginConfigStoreTest`（引用、必填、轮换、清除、写序、文件损坏与版本、不安全的插件名）、`PluginUserConfigLifecycleTest`（装 → 缺必填 → 整包不装载 → 补齐 → 装载 → 轮换 → 升级 / 回退 → 卸载保留 → purge → 真实密钥值不出现在 jar 目录的任何文件里）、`PluginUserConfigInjectionTest`（脚本工具子进程的真实环境变量、MCP 子进程的真实环境变量、指纹只含引用、命令 / 参数 / 地址里的占位符被跳过、轮换后重连）、`PluginCliTest`、`PluginUserConfigHeadlessTest`、`PluginUserConfigCommandTest`、`PluginConfigDialogFxTest` 与 `PluginManagerPaneFxTest`。只在本机单测里验证过，Win7 实机待验收。
- **持久数据目录**（`PluginDataStore`，能力补齐 WP16 第 5 条，2026-12-16）：与只读的版本缓存分开，`<jarDir>/.minion/plugins/data/<插件名>/`，按插件名隔离、所有版本共用；**插件在 `plugin.json` 里写 `"pluginData": true` 才发放**（没有一次性默认开启），装载时建目录并写一份标记 `.minion-plugin-data.json`（`plugin` / `format`（布局格式，现在是 1）/ `created` / `versions`（用过的插件版本，最近的在前，最多 20 个））。目录经环境变量 `MINION_PLUGIN_DATA` 交给插件的脚本工具、Hook、stdio MCP 服务（远程 MCP 没有本地进程，不给）；路径不进声明和信任指纹，批准材料里有一句说明。宿主不替插件迁移数据、不改插件的文件；回退到比记过的最高版本老的版本时，`/plugin rollback` 和健康检查里提醒。
- **数据目录的防护与容量**：插件名须是安全的目录段（同 `PluginInstaller.safeSegment` 的写法）；数据根的上一级、数据根、插件目录三层拒收符号链接和重解析点——**JDK 8 在 Windows 上不把 junction 当符号链接**（`isSymbolicLink` = false、`isDirectory` = true），只有 `BasicFileAttributes.isOther()` 认得出，`walkFileTree` 会跟着走进去，所以用量统计跳过重解析点目录、清除只删链接本身、清单不列这种条目；标记是符号链接、超过 64 KB、不是合法的 JSON 对象、属于别的插件、格式比宿主新 → 不发放。容量：超过 100 MiB 照发、健康检查里提醒（`Health.notes`，`text()` 末尾「；提醒：…」）；超过 500 MiB 或文件多到 10 万个统计不完 → 不发放。**不发放 = 整个插件不装载**（`Health` 不健康，装载结果里说清是哪一条、怎么恢复）。卸载保留数据目录；`/plugin data [show|purge]`、`minion plugin data [list|show|purge]` 与界面共用一份文案。没有配置键（容量是常量）。**现有插件包校验、脚本工具指纹、安装器的删除仍只查符号链接、不识别 junction**——这一包没有动它们，记在后续待完善清单 §4。
- 回归（数据目录）：`PluginDataStoreTest`（数据根本身，容量用注入的小限值；指到别处的目录那几项用 `mklink /J` 建的 junction）、`PluginDataWiringTest`（只用改动之前的接口：脚本工具 / Hook / stdio MCP 子进程真实拿到 `MINION_PLUGIN_DATA`、升级与回退、不可用时整包不装载、批准材料、卸载保留；没声明的插件不变）、`PluginDataLifecycleTest`、`PluginDataCliTest`、`PluginDataCommandTest`（经真实 `SessionManager`）、`PluginManagerPaneFxTest` 的卸载确认文字。只在本机单测里验证过；标记文件的符号链接拒绝在开发机上跳过（没有建符号链接的权限）；Win7 实机、真实插件包待验收。
- **插件 API 契约**（`PluginApiContract`，能力补齐 WP17，2026-12-16；没有配置键、没有开关，不写新字段的插件行为不变）：`plugin.json` 两个可选字段——`minionVersion`（要的宿主版本：版本号或 `PluginVersion` 认识的约束，如 `^2.4.0`、`>=2.4.25 <3`、`2.4.x`；预发布按语义化版本比先后；写法先按「`PluginVersion` 算得出来」核对，写错的报 `plugin.manifest` 而不是「宿主版本不够」）和 `apiVersion`（插件按哪一代插件 API 写的，这个 minion 实现的是 `1`；`"1"` / `"1.0"` / `"1.0.0"` 是同一代；不写 = 旧包）。**在包校验里统一核对**（`PluginPackageVerifier.verify` 末尾），所以安装、离线包导入、回退（回退前重新校验旧版本）、`loadDir`、健康检查（`inspect`）走的是同一道；不兼容 = 明确拒绝、整包不装载（`loadEnabled` 对不健康的插件整包跳过，技能、命令也不给），升级被拒时旧版本留着。错误码写在每句原因最前面：`plugin.host-version`（跟一句建议：这个宿主太旧 / 太新 / 约束本身没有哪个版本满足）、`plugin.api-version`（两代都点名）、`plugin.unknown-field`（只对声明了 `apiVersion` 的包是错误；旧包的不认识字段进 `Health.notes` 只提醒）、`plugin.unsupported`、`plugin.manifest`。`PluginManifest.raw` 存着解析出来的 manifest 对象，契约只看它、不另读文件；`PluginApiContract.problems` 不抛异常（宿主报的版本不成样子也报成一条原因）。
- **没有执行接线的扩展点明确拒绝**：`lspServers` / `statusLine` 声明了就是 `plugin.unsupported`——装不上、不装载、健康检查报。以前是装上是健康的、装载了、只在 `Runtime.unsupportedCapabilities` 里列一句（那一处留着当防线：校验被绕过时也不会执行）。`PluginInstaller.setEnabled` 启用一个装着但不健康的包时，结果里接上健康报告（`已启用 X；X@版本 [启用] 异常：[plugin.…] …`）。三个运行面报的是同一句：界面 `/plugin install` / `health` / `enable`、`minion -p` 的 stderr（不兼容的已启用插件：报一句、不带它照常跑完；只有缺必填的用户配置才退出码 1）、SDK `reload_plugins` 的 `loadIssues` 与 `health[].issues`。
- 回归（契约）：`PluginApiContractRulesTest`（规则本身：约束写法、预发布先后、建议分太旧 / 太新、`apiVersion` 同代与别的代、不认识的字段、`lspServers` / `statusLine`、没有 manifest、错误码）、`PluginApiContractTest`（安装 / 升级被拒保留旧版 / 离线包 / 启用 / 回退后配置与数据可读；只用旧接口，能拿到旧代码上跑）、`PluginApiContractCompatTest`（宿主太新、依赖不兼容、不部分加载、回退后秘密引用与配置值可读、升级多出必填项）、`PluginApiContractHeadlessTest`（`minion -p`、SDK `reload_plugins`、`--plugin-dir`）、`PluginApiContractCommandTest`（经真实 `SessionManager` 的 `/plugin install` / `health` / `reload` / `enable`）；`PluginLoaderTest`、`PluginSystemTest` 里原来断言「列为不支持」的两个用例改成断言「拒绝」。只在本机单测里验证过；真实插件包、Win7 实机待验收。
- **作者用的包体检**（`PluginValidator`，能力补齐 WP18，2026-12-17；没有配置键、没有开关，不运行它运行行为不变）：`minion plugin validate <目录|.zip>`（`PluginCli.validate`；SDK 宿主可直接调 `PluginValidator.validate(installer, secretStoreV2, target)`）。不安装、不执行脚本、不连接服务，回答三件事：① 装不装得上——同一道包校验 `PluginPackageVerifier.verify`（包校验没过时装载器只是复述同一批问题，报告里只留包校验的那一份）；离线包走 `PluginInstaller.extract`（和安装同一个解压例程：路径穿越、重名、大小上限一个口径）。依赖：`dependencyProblems`（名字是安全目录段、版本要求是 `PluginVersion.satisfies` 认得的写法）+ `resolveDependencies`（用安装器同一个 `PluginDependencies.resolve`，对着这个程序目录的已安装插件和登记的市场解一遍；`PluginInstaller.sources()` / `safeSegment` 为此改成包内可见；只读，不安装；解不出来是不合格，和「强制验签时没签名」同一个口径）。② 合不合打包脚本的规矩——`authorProblems` 逐条对照 `plugins/build_offline_plugins.py` 的 `validate_plugin`（目录名 = `name`、严格 `X.Y.Z`、`tools/` 最多 16 个声明及其 name / runtime / entry / parameters / required、非只读工具必须 `highRisk`、技能 / 命令 / 子代理的 frontmatter），外加「命令正文的参数占位符是 `$ARGUMENTS`，不是 `${ARGUMENTS}`」；改脚本要同步改这里。③ 装上去之后会怎样——临时目录里：带进去受信公钥、空的信任库、`PluginConfigStore.create(sandbox)`（必填又没默认值的配置用占位值代填，`placeholders`：枚举取第一个、字符串试几种写法、数字取下限、布尔取 true）、`PluginDataStore.create(sandbox)`，再用真实的 `PluginLoader(dry, 空信任库, true).loadDir`；`loadIssues` 进不合格、`pendingTrust` 列成「装上去之后要先批准」；`finally` 里删掉整个临时目录。`Report`（`name` / `version` / `errors` / `notices` / `facts` / `loaded` / `lines`）：第一行结论，然后不合格、提醒、概要。输出里不出现敏感值：用户配置只列名字、类型、必填 / 敏感，`env` / `headers` 只列名字。退出码：通过 0，不通过 1，路径找不到 / 不成样子 1。签名与发布手册在 `docs/PLUGIN-AUTHORING-AND-SIGNING.md`（四条 openssl 命令由 `PluginSigningHandbookTest` 照原文执行：生成私钥、导出公钥、签 `plugin.json`、验签；轮换和撤销的效果用 minion 自己的 `PluginSignature` 核）。
- golden 包 `src/test/resources/plugin-golden/golden-demo/`（入库的作者模板：技能、命令、子代理、脚本工具、Hook、数据目录声明各一样；不入清单——入库文本检出时换行符会变，测试用 `GoldenPlugin` 拷出来再封 integrity、打 zip）。回归：`PluginValidatorTest`（13 项：golden 通过并说清它声明了什么、依赖声明的写法与对着这台机器的解析（不安装、不动安装记录）、离线包与目录同一结论、路径穿越、打包脚本规则逐条、装载器会跳过的、`${ARGUMENTS}`、签名与强制验签、敏感值不进报告、猜不出必填值时空跑停、不留临时目录、目标找不到 / 坏掉 / 空压缩包）、`PluginValidateCliTest`（5 项：只用旧接口 + 测试基础设施，能拿到旧代码上跑）、`PluginSigningHandbookTest`（2 项）、`PluginGoldenPackageTest`（经真实 `SessionManager` 的端到端：体检 → 目录市场安装 → 批准前技能 / 命令 / 子代理在、脚本工具和 Hook 不生效 → 批准 → SessionStart Hook 在新会话第一条输入时跑 → 脚本工具错误参数在确认前被拒 / 合法调用经确认执行、数据目录里有痕迹 → 插件命令展开 → 技能说明与正文 → 重载不丢 → 升级到 2.0.0 后重新弹确认、再批准才是新脚本 → 子代理的角色提示词与工具白名单）。只在本机单测里验证过；真实内网包、企业签发流程、Win7 实机、真实模型待验收。
- 三个内网插件包的验收（能力补齐 WP19，2026-12-17；产品代码只多一行：体检报告里的包级 SHA-256 = `PluginLock.packageSha256(root)`，验收报告和机器之间核对用）：`IntranetPackagesTest`（3 项：体检合格 + 清单逐文件核对 + 包级摘要；离线包隔离导入 + 锁文件摘要；临时密钥的签发演练——下发公钥 + 强制验签的机器上签过的装得上，没签的 / 被改过的 / 签完又改 plugin.json 的装不上，没下发公钥的机器上签过的也装不上）、`IntranetPackagesSessionTest`（1 项 8 步，经真实 `SessionManager`：导入 → 清单 → 批准材料 → 批准 → health → reload → 只读脚本在普通目录 / Git 仓库 / 中文加空格路径上的行为：不是 Git 仓库、没有 pom.xml 退出码 1、PATH 上没有 java / mvn 时 `runtime_check` 退出码 1、假凭据文件只报路径）。三个包在 `plugins/` 下（没入库的用户文件），这两个类只在它存在的机器上跑、干净检出上跳过；只读原包，签名 / 篡改 / 打包都在临时副本上做。验收报告 `docs/superpowers/specs/2026-12-13-内网插件包验收报告.md`：Win7 + 8u222、真实内网模型、企业签发、Maven 离线构建未实测，三个包保留预发布、没有签名。

### W9 设置页「插件与工具」

- **入口**：`SettingsDialog` 左列导航的「工具」改名为「插件与工具」，内容换成 `PluginManagerPane`：上半屏是原「工具」页的 6 行（`ToolsPane` 原样保留），下半屏是「扩展插件包」区块（`PluginPackagesPane`），整页可滚动。各处提示文案里的「设置 → 工具 → …」统一改成「设置 → 插件与工具 → …」。
- **扩展插件包区块**：每个已安装的包插件一行 = 启用开关 + 名字与版本 + 来源（ZIP / 本地目录 / 内网 Git）+ 健康检查 + 贡献能力（技能 / 子代理 / 命令 / 脚本工具 / Hook / MCP 各几个，只看目录与清单，与启没启用无关）+ 权限声明摘要；行上的操作是「查看权限与详情」「回退上一版本」（没有更早版本时置灰）「卸载」（先确认；WP16 起说明里写明用户配置与密钥保留、怎么彻底清除），有未获批准的能力时多一个「N 项未获批准…」，声明了 `userConfig` 的插件多一个「配置…」（WP16，见上面）。操作栏：安装离线包（.zip）/ 管理市场源 / 从市场安装 / 重载全部。
- **桥**（`PluginBridge`）：界面不直接碰安装器。`SessionManager.pluginBridge()` 给出实现：启停、装卸、回退都经 `PluginControl`（与 `/plugin` 命令同一个门面），市场操作经 `PluginMarketplace`，批准把指纹写进 jar 目录的用户级信任库。安装记录里存的市场名是市场目录的名字（缓存子目录用它），不一定是登记时的名字，来源一栏按「登记名 → 目录名最后一段」对。
- **线程**：读盘的方法（列插件 + 健康检查要算整包摘要、安装、卸载、回退、市场、克隆）一律在后台线程上调（`PluginTasks`），回到界面线程才动控件；`SessionManager.loadPlugins()` 拆成 `readPlugins()`（纯扫盘，后台线程）与 `applyPlugins()`（对各会话生效，界面线程）两步；`PluginBridge.reload(done)` 在哪个线程上调都可以（界面线程上调会自己挪到后台线程），生效与回调在界面线程。一轮动作里在飞的后台步骤数归零之前按钮全部置灰，一次只跑一个。
- **首次启用的审批**：启用（或刚装上）一个带脚本工具 / Hook / MCP 的插件 → 重载生效 → 列表刷新完 → 还有没批准的就弹审批（归设置窗所有的模态框，逐项列出要执行什么；「暂不批准」是默认按钮，回车不会误批）→ 批准后再重载一次。拒绝的话行上继续提示，可以从那里再批。聊天区 `/plugin enable` 那条路径的行为不变（另起线程弹聊天区的确认卡）。
- **与开发文档的差异**：文档的操作栏写「安装本地包（目录 / .zip）」。.zip 走 `installArchive`；「目录」没有做成「直接选一个插件目录就装」（安装器的口径是从市场里装），而是放进「管理市场源」：登记一个本地目录市场，再从里面挑插件安装。
- 回归：`PluginManagerPaneFxTest`（6 项：同屏展示、启停经 PluginControl 落盘并对已打开的会话生效 + 首次启用弹审批、拒绝审批、回退 / 卸载后列表刷新、详情逐项列出批准状态、市场源登记 / 从市场安装 / 移除），用的是真的装配方与安装器，桥外面裹一层线程哨兵——「读盘方法在界面线程上调」与「界面线程抛异常」都有断言。只在本机单测里验证过，Win7 实机上的弹窗、滚动与克隆待验收。

### W10 MCP 协议加固与生命周期（之一）

- **三种传输都换成自有实现**（基于 aj-mcp 的 `McpTransport` 基类 + okhttp 4.12，不引新依赖）：`McpStdioTransport`、`McpStreamableHttpTransport`、`McpLegacySseTransport`（后两个共用基类 `McpHttpTransport`，SSE 帧由 `McpSse` 解）。库里的那三个传输做不到四件事：子进程在启动那一刻挂进 Windows Job、SSE / Streamable 带自定义请求头、换一个带企业根证书的 OkHttpClient、连接断了给回调。
- **stdio**：进程一起来就 `ProcessCleanup.track`（孙进程一出生就在 Job 里），关闭时整棵树回收；JSON Lines 一律 UTF-8（库用平台代码页，中文会乱）；进程退出在读线程上当场判在途请求失败并回调管理器（不用等下一次心跳），退出码与 stderr 末尾几行写进状态里的原因。不是 JSON 的行（启动横幅）跳过。
- **Streamable HTTP**：握手响应里的 `Mcp-Session-Id` 之后每个请求都带；`MCP-Protocol-Version` 握手时写我们请求的版本、协商完写协商到的版本；每个请求都带用户配置的请求头（内网网关要的 Authorization / 网关头）；响应是整段 JSON 或一段 SSE 都认；第一个正式请求时另开一条 GET 事件流（服务器回 405 很常见，忽略）——服务端主动的通知与服务端请求从这里来，也可能夹在 POST 的 SSE 响应里。
- **老版 HTTP+SSE**：GET 事件流带请求头，`endpoint` 事件给出消息端点，请求 POST 过去（回 202），响应与通知从事件流回来；事件流断了就算连接断开。
- **协议协商**（`AjMcpClient.connect`）：先报 `2025-06-18`，握手不了（服务端回错、HTTP 400、或选了我们不支持的版本）就用一条新传输降一级重试：`2025-03-26` → `2024-11-05`。握手失败的那条传输立即关掉（stdio = 子进程回收），不等到熔断。
- **Roots**：握手前 `setRoots`（服务端问 `roots/list` 按它答，并向服务端声明 `roots.listChanged`）；`McpManager.setRoots` 改根目录时连着的服务器当场收到 `notifications/roots/list_changed`。
- **tools/list_changed**：登记回调 → `McpManager.refreshTools` 重新取清单、通知监听器，各会话的注册表随之增删，不用重连。
- **elicitation（2025-06-18 才有）**：只在报到这个版本的那次握手里向服务端声明。服务端请求在传输层被预处理器接走（`McpOwnTransport.intercept`），另起线程调界面入口（`ElicitationDialog.await` 回界面线程弹表单，最多等 10 分钟），答案写回服务端。只认标准的 `requestedSchema`：字符串（`format: password` / `writeOnly` 按密码）、数字、整数、布尔、枚举五种；嵌套对象、数组这类看不懂的整份回 cancel（标准要求客户端拒绝它不理解的 schema）。限制：字段 ≤8、标签 ≤60、单值 ≤500、枚举候选 ≤32。界面给的答案按 schema 再核一遍才发出；没接界面（无界面运行）回 decline，不让服务端干等。
- **读线程不被占住**：断连回调、tools/list_changed、elicitation 一律不在传输的读线程上执行。stdio 下在读线程上同步发 `tools/list` 会自己等自己到 120 秒超时（推送等于失效）；表单开着的时候同一条连接上的其它响应也会停住（队头阻塞）。
- **结构化结果**（`McpToolResult`）：`tools/call` 的 image 内容块单独带回去给视觉模型（`McpProxyTool` 写进 `ToolResult.images`），不再把一大串 base64 当正文；最多 3 张、单张 ≤5 MiB，超出的不带并在文本里说明；`structuredContent` 原样保留，只有图片时它作为文本一并给模型。
- **重名工具**：与内置工具或别的服务器重名的 MCP 工具不再丢弃，改用 `mcp__<server>__<tool>` 注册（`McpProxyTool.prefixedName`，名字里不是字母、数字、下划线、短横的字符换成下划线），调用时仍用远端原名；连前缀名也被占才跳过。`/mcp` 清单与设置页分别写出「改用前缀」与「跳过」各几个。
- **生命周期**（`McpManager`）：连接意外断开当场切 DISCONNECTED，原因里带着发生了什么（子进程退出码 + stderr 末尾 / HTTP 状态 / 事件流断开 / 探测超时），之后按退避自动重连 5 秒 → 15 秒 → 45 秒；连续失败 5 次熔断（不再自动重连，设置页点「重连」、开关一次、改配置、`mcp_set_servers` 都能恢复，恢复后计数从头来）；活满 60 秒的连接断了不算失败；用户手动点的「断开」不是故障，不自动重连。心跳由「一个线程串行探测、每次用 120 秒的调用超时」改成线程池并行、每个探测最多 5 秒：一台挂死的服务器只拖它自己那一次探测，不再堵住排在后面的；连着两次探测失败才断开（网络抖一下不重连）。SDK 的 `mcp_set_servers` 换清单前先把旧连接断开（以前直接 clear，旧的子进程没人管）。
- **企业根证书**（`McpSsl`）：`mcp.ssl.trustStore`（JKS / PKCS12 密钥库，或 PEM / DER 编码的 .pem / .crt / .cer 证书文件）+ `mcp.ssl.trustStorePassword`（默认 `changeit`）。**叠加**在 JVM 默认信任之上而不是替换——公网证书照常能用；只给 MCP 的 HTTP 传输用，不影响模型 API 等其它连接；只用 JDK 自带的加密库。读不了不致命：`sslWarning()` 记一句，HTTPS 连接失败的原因后面带着它，明文 HTTP 不受影响。握手失败的原因里保留异常链上的类型名（SSLHandshakeException / ValidatorException），一眼看得出是证书的事。
- **与开发文档的差异**：文档只列了 `mcp.ssl.trustStore` 一个键，另加了 `mcp.ssl.trustStorePassword`（密钥库多数有口令）；文档写「协商 2025-06-18 / 2025-03-26 / 2024-11-05」，库自己只发一次 initialize、不重试，所以协商在 `AjMcpClient` 里做；elicitation 的 decline 不再带 `reason`（标准里 decline 只有 action）。
- 回归：`McpLifecycleResilienceTest`（14 项：子进程崩溃当场发现并退避自愈、两台挂死 + 一台健康的心跳互不阻塞、list_changed 推送、Roots 上报与变更通知、elicitation 到界面入口与三种答复、表单开着时连接照常、关连接回收孙进程、退避 → 熔断 → 手动重连、手动断开不重试、稳过的连接重试次数给满、协商逐级下降且不泄漏子进程、老版本一次握手成功、`mcp_set_servers` 断开旧的、图片与 structuredContent 分开带）、`McpHttpTransportTest`（9 项：请求头 / 会话头 / 版本头、握手被拒后降级、三个版本都被拒、事件流上的 list_changed、POST 的 SSE 响应、事件流上的 elicitation 且不占读线程、老版 SSE 的请求头与断流即断连、企业根证书、信任库路径写错），TLS 用例用 keytool 现场生成自签证书。只在本机单测里验证过，内网网关的请求头与企业根证书、Win7 上的 Job 回收待实机验收。

### W10 技能金样例评测（之二）

- **`minion eval skill <技能名|all>`**（`SkillGoldenEval`，挂在 `EvalCli` 下）：读 `skills/<技能名>/golden.json`（`SkillAdminTool` 的 golden 子命令写出的格式，校验口径相同：1–100 例，name / input / expectedContains 必填且非空，不重名，requiredTools ≤50），每个金样例现搭成一个评测用例（临时套件目录，用完即删）：输入就是 prompt，断言依次是 `skill_hit`、每个 `requiredTools` 一条 `required_tool`、每个 `expectedContains` 一条 `final_contains`；用例的 fixture 里原样带一份技能目录（`skills/<目录名>/`），所以 `--run` 起的无界面子进程在自己的工作区里看得到这个技能。其余（`--run` / `--trace-a` / `--baseline` / `--repeat` / `--config` / 报告）与 `minion eval` 同一套。`--skills-root <目录>` 指定技能根（`<根>/<技能名>/` 或 `<根>/skills/<技能名>/`，再往深处找 4 层）；不写 = 当前目录与 jar 同目录的 `skills/`。`all` = 各根目录下所有带 golden.json 的技能（没带的不评也不报错）。
- **三条新断言**（`EvalEngine`）：`skill_hit`（模型调了 `Skill` 工具、名字指向这个技能、而且那次调用成功——只调没成不算；输入自己就是显式调用的 `/技能名 …` 或 `/skill 技能名 …` 也算，不要求模型再加载一次）、`required_tool`、`final_contains`（空白不敏感：原样包含，或把连续空白压成一个空格后包含）。`EvalTrace.toolUses()` 按 call id 把 `tool_call` / `tool_progress` / 落盘消息里的工具调用并成一份，带着调用结果。
- **报告**：与 `eval` 同格式，多出技能命中率——控制台每个技能一行「技能 X 命中 M/N（命中率 P%）」，`summary.md` 每个技能一行，`results.json` 每个用例多 `skill` / `skillHit`、顶层多 `skills: [{name, cases, hit, hitRate}]`；suite 标签是 `skill:<目标>`。用例行按路径字符串排序（与普通套件一致），所以 `invoice-demo-2` 排在 `invoice-demo` 前面。
- **无界面会话装载项目技能**（`HeadlessPlugins.mergedSkills`）：以前 `minion -p` / SDK 只带插件技能，工作区里的 `skills/` 在无界面模式下看不到；现在与界面同一个口径——项目技能在前、插件技能并上且同名不覆盖。内置技能仍然不带（它们是照着界面的工具面写的），`--bare` 不变。
- **斜杠命令 `/skill-eval <技能名|all>`**（`CommandDispatcher` → `SessionManager.skillEvalCommand`）：等价于 `minion eval skill <名> --run`，在后台线程上跑（命令立刻回一句「正在评测…」，不占会话的工作线程），完成后把通过 / 未通过与每个技能的命中数回在系统行，报告在工作区的 `eval-report/skill-<名>/`。评测跑的是**这个会话当前的模型**：地址、密钥、名称、供应方、思考开关（以及设了的推理强度 / 输出上限 / 上下文窗口 / 压缩阈值）以 `--config` 交给评测（评测就在界面进程里跑，输出打在它自己的流上，不去换全局的 `System.out` / `System.err`），评测再经环境变量 `MINION_CONFIG` 把覆盖项交给每个子进程（子进程的命令行上不带），子进程不去读它自己的 model.json / config.properties（报告里「模型」一栏因此也是会话的模型）。技能根取工作区自己指定的技能目录，没指定就是工作目录下的 `skills/`。目标名只收单段目录名；当前模型没有接口地址时直接拒绝（否则子进程会按它自己的默认配置去连公网模型）。
- **与开发文档的差异**：文档写「输出与 `eval` 同格式的 summary.md 和 results.json」——原有字段不变，另多了上面那几项技能字段；`--skills-root` 是文档没写的选项（项目把技能放在别的目录时要用）；设了 `disable-model-invocation` 的技能直接报错不评（模型不能自己加载它，命中率无从谈起）；`/skill-eval` 的密钥不再经子进程命令行传递（2026-12-09 审计 P1 #20：评测父进程把覆盖项经环境变量 `MINION_CONFIG` 交给子进程；手工敲 `minion eval --config model.key=…` 时密钥仍在评测父进程自己的命令行上，要避开就改用 `MINION_CONFIG`）。
- 回归：`SkillGoldenEvalTest`（7 项：真实 `--run` 的三个子进程打在 MockWebServer 的脚本化模型上——通过、没命中技能、用错工具三种用例各一，核对报告与命中率；只评估手写轨迹（含「调了但加载失败不算命中」）；显式调用算命中；golden.json 写坏的六种说法、找不到技能、没有 golden.json、缺目标、不跑也不给轨迹、`--help`；`all`；用例 id 安全且不重名；会话模型 → `--config` 的映射与目标名校验）、`SkillEvalCommandTest`（3 项：命令进 /help 与补全并路由到处理器、后台跑完把结果回系统行且报告里是会话的模型、坏目标名与没有接口地址的模型被拒且不起后台线程）。测试用的模型都是 MockWebServer，工作区与 jar 目录都在临时目录里，不连真实网络、不往仓库里写东西。真实模型上的命中率要内网实机跑。

## 内网效能升级 Phase 2（2026-12-07）

开发文档：`superpowers/plans/2026-12-06-内网效能升级与统一插件平台开发说明.md`；逐项记录：`superpowers/specs/2026-12-08-内网效能升级与统一插件平台-Phase2-record.md`。W11 的附着模式与内网 OA 系统要在 Win7 + Chrome 109 实机上验收；当前只有本机真实 Chrome 上的离线用例，和不依赖 Chrome 的模拟调试端点用例。

### W11 浏览器：跨 iframe、CDP 原生输入、附着已有 Chrome

- **两种连接形态（`BrowserSession`）**。「直连」连单个页面的调试端点，整条连接只服务一个页签（测试替身，以及拿不到浏览器级端点时的回退）。「扁平化附着」连 `ChromeLauncher.browserEndpoint()`（`/json/version` 的 `webSocketDebuggerUrl`），一条连接上用 `Target.attachToTarget(flatten=true)` 挂多个页签，每个页签有自己的 `sessionId`、域启用状态、辅助函数注入状态和 AX 快照，切页签不断线。启动模式和附着模式现在都走扁平化（原来启动模式是直连第一个页面）。
- **`CdpClient` 的会话**：`command(sessionId, method, params)`——`null` 用当前默认会话，`BROWSER`（空串）表示浏览器级命令（不带 `sessionId`），其余是 `attachToTarget` 返回的 id；没有任何会话时等同原来的两参数 `command`，所以既有测试替身不用改。`events()` / `eventsSince()` 只返回**当前默认会话**的事件（`setDefaultSession` 随页签切换），下载事件是浏览器级的、不带 `sessionId`，走不分会话的 `allEvents` / `allEventsSince`。事件环形缓冲（500 条）仍是整条连接共用，所以多个页签同时开着网络域时更容易触发「事件缓冲已截断」的保守拒绝。`SessionListener` 把 `Target.attachedToTarget` / `detachedFromTarget` 回调给会话（回调在 OkHttp 的读线程上，只碰并发表，不拿会话的监视器——否则会和自己等的那条响应死锁）。
- **页签与绑定**：`BrowserSession` 里每个页签是一个 `Tab{targetId, sessionId, …}`。`BrowserPlugin.createTools` 每次建工具注册表时新建一个 `BrowserTabHandle`，同一 minion 会话的 5 个浏览器工具共用；`withHandle` 在它第一次调用时绑定当时的默认页签，之后别的会话 `switch_tab` 不会把它带走。显式改绑只有三种途径：本会话自己 `switch_tab`、动作带 `targetId`、`new_tab` 带 `switch=true`。绑定的页签被关掉时报「标签页不存在」并自动解绑，下一次调用回到默认页签。`switch_tab` 同时也移动会话的默认页签（没有绑定的调用方用它）。暂停 / 不确定这些状态按页签记（`reliabilityByTab`，键是 targetId；`automationState()` 里带 `tab`）：一个页签里等登录不锁别的页签、别的会话；`status` / `manual_takeover` / `resume` 也走页签绑定，查的是自己页签的状态和页面。动作带 `targetId` 时先确认那个页签还在才改绑（`withHandle(handle, targetId, call)`），不存在时报「标签页不存在」、原来的绑定不动。
- **跨 iframe 的 `ax_snapshot`**：`Page.getFrameTree` 只有进程内的 frame，跨进程 iframe（OOPIF）不在里面——它们由页签会话上的 `Target.setAutoAttach` 自动挂上来，各自的 `Page.getFrameTree` 根节点带 `parentId`。`collectFrames` 把两边拼成一棵树，深度优先编号：主框架的引用仍是 `e1..eN`，子 frame 的引用写成 `f1:e12`（编号全页连续）。每个 frame 的 AX 树要单独取：主框架的 `getFullAXTree` 里子 frame 只有一个 `Iframe` 节点；进程内 frame 用 `frameId` 在页签会话上取，OOPIF 在它自己的会话上取。快照里多出 `frames`（子 frame 个数）、`[frame f1 <地址>]` 段落头；超过 30 个 frame 的部分不算进来并标 `framesTruncated`，400 个引用的上限是全页共享的。跨进程 iframe 里再嵌的进程内 iframe 跟它共用会话但不是这个会话的根（`Frame.sessionRoot=false`），取树必须带 `frameId`，不带取到的是外层根文档的整棵树；页签那次的 `setAutoAttach` 不会传到跨进程 iframe 里面，`collectFrames` 在每个跨进程 iframe 自己的会话上再请求一次（一个会话只请求一次，最多等 400ms），三层嵌套才都在快照里。
- **ref 动作在哪条会话上解析**：`Ref` 记着自己的 `frameId` 和（OOPIF 的）`sessionId`。`backendNodeId` 只在拿到它的那个进程里有意义——把 OOPIF 的节点号放到页签会话上解析会得到另一个节点（探针里实际解析成了别的 iframe 元素），所以解析、盒模型、`DOM.setFileInputFiles` 一律跟节点自己的会话走。
- **CDP 原生输入**（`accessibilityAction` → `planRef` / `executeRef`）：节点状态与所在 frame 的版本、滚动或聚焦、盒模型、命中测试都发生在动作发出之前，任何一项不满足都是「明确未执行」（不留不确定状态）；之后才上不确定闩锁并发送。`click` 发 `mouseMoved → mousePressed → mouseReleased`，`hover` 发 `mouseMoved`，一律发在**页签会话**上，浏览器按坐标把事件路由到进程内或跨进程的 frame——事件的 `isTrusted` 是 true。`type` 对输入框 / 文本域先 `focus()` + `select()`，再 `Input.insertText`（替换选中的旧值，`input` 事件同样 `isTrusted=true`），随后补一个脚本 `change` 事件（与原脚本路径一致；之后失焦时浏览器还会再发一个原生的）；取值没变就是「明确未执行：value_unchanged」。退回脚本路径的情形：没有可见盒模型（`display:contents`、零尺寸的自绘控件、取不到位置）、`type` 聚焦不了（contenteditable 仍走原来的 `execCommand` / 赋值）、`select` 与 `scroll_into_view` 本来就是脚本。目标在子 frame 里时还有两步：滚动进视野之后先等它画到新位置（`awaitPaint`：目标 frame 与主文档各走出两帧动画帧，最多 400ms）再取坐标；发点击之前确认鼠标事件进得了那个 frame（`awaitInputRouting`：先发一次鼠标移动，目标 frame 的窗口收到 `mousemove` 才算通，最多 2 秒），进不去就明确未执行（`frame_not_ready`）——跨进程 iframe 刚被滚回视口时浏览器还没把它算进鼠标的落点，紧跟着发的点击会落到主文档的同一个坐标上。回执里的 `input` 字段写明 `native` 还是 `js`，`frame` 写明目标所在的 frame。
- **坐标换算（`frameGeometry`）**：`DOM.getBoxModel` 在页签会话上取到的盒模型，对**所有进程内 frame**（含嵌套的）都已经是主视口坐标，不能再加偏移；OOPIF 会话上取到的是相对它自己视口的坐标，要用父 frame 里的 iframe 元素（`DOM.getFrameOwner` + 盒模型）逐级把偏移加回来。命中测试查两层：目标所在 frame 内（`getBoundingClientRect` 的中心点上最上面的元素得是目标或它的子孙）和主文档（该点上必须正是最外层那个 iframe 元素）；中间层 frame 里的遮挡不查。
- **frame 版本**：取快照时对每个有引用的子 frame 记下它文档的版本（与 `BrowserReliability` 的 `version()` 同一套：首次挂 `MutationObserver`，在节点自己的执行环境里求值，所以进程内的跨域 frame 也覆盖到了），动作前在预检里重新取一次，对不上就是 `stale_page`。只比对目标所在的 frame 和顶层文档，别的 frame 变化不影响。
- **回执到哪个文档里核对**：`frameSelector`（顶层文档里某个同源 iframe 元素的选择器，原有语义）或新增的 `receiptFrame`（本次快照里的 frame 编号，如 `f2`）；两个都给报错，都不给就是顶层文档。`receiptFrame` 指向 OOPIF 的根时在它的会话里求值，指向进程内 frame 时借那个 iframe 元素对象（`this.contentDocument` 是 frame 当前的文档，frame 导航后也跟得上），跨域进不去就报错；跨进程 iframe 里面的进程内 frame 也走后一条路，只是查 iframe 元素要用它所在的那个会话。`upload` 的回执同样支持。
- **上传**：`action=upload` 除了 `selector`（现在可以配 `frameSelector`，控件在同源 frame 里时用远程对象 id 直接交给 `DOM.setFileInputFiles`），还可以用 `ref`——按 ref 所在 frame 的会话设置文件，跨进程 iframe 也能传；它是副作用动作，同样要 `expectedVersion`，同样过登录 / 页面版本 / frame 版本的检查。上传之后回执没等到（超时，或者核对时脚本报错）挂上暂停并给人工一个 `resumeToken`，不让模型当成「没传」再来一遍——按 ref 上传时 `accessibilityAction` 选完文件就解开了它自己的不确定闩锁，这一段要在这里补上。
- **附着模式（`BrowserConfig.attach`，tools.json）**：`ChromeLauncher(…, attachOnly=true)` 只连接端口上已经运行的 Chrome，绝不启动新进程；端口上没有实例时报错，并附上给用户看的启动命令（`attachCommand`：`--remote-debugging-port=<端口> --user-data-dir=<绝对路径>`）。`BrowserManager.session()` 在附着模式下允许路径为空，`BrowserPlugin.canEnable()` 同理。附着模式下 minion 第一次使用时自己开一个页签（`about:blank`）作为默认页签，不导航、不关闭用户已经打开的页签；要用某个现成的页签就 `tabs` + `switch_tab`。`reconfigure` / `shutdown` 现在会主动断开旧会话的调试连接（附着模式下没有进程可关，不断就是泄漏）。
- **配置弹窗（`BrowserConfigDialog`）**：多一个「附着到已运行的 Chrome」勾选和一块手工启动指引（命令随路径 / 端口 / 用户数据目录变，用户数据目录给绝对路径）、「复制启动命令」、「测试连接」（探测在后台线程，结果经 `Platform.runLater` 回界面；探测用的是附着模式的 launcher，不会替用户启动）。校验规则、提示文案、命令拼装是不依赖 JavaFX 的静态方法。
- **计划任务里的浏览器（内网浏览器方案 BR18，2026-12-16）**：没有新工具、没有新命令、没有新配置键，都在原有的几处上加。**`AutomationGrants`**（`core/agent`，W14 的扩展授权）多两种：`browser.read`（「浏览器只读」）和 `browser.write`（「浏览器操作」；要先有只读——`problem` 里查）。范围是两张动作清单：`BROWSER_READ_ACTIONS`（授权「只读」覆盖的 `BrowserAction` 动作：`open` / `back` / `refresh` / `status` / `snapshot` / `ax_snapshot` / `table` / `table_export` / `links` / 等待类 / 下载类 / `tabs` / `new_tab` / `switch_tab` / `scroll` / `scroll_into_view` / `text` / `site_list` / `site_get` / `flow_list` / `flow_get` / `ensure_login` / `manual_takeover`；`Browser` 工具的四个动作和 `BrowserScreenshot` 一律算「看」）、`BROWSER_WRITE_ACTIONS`（在只读之上多出的：`click` / `ax_click` / `type` / `select` / `select_option` / `check` / `uncheck` / `clear` / `press_key` / `upload` / `hover` / `paginate` / `close_tab` / `dialog_accept` / `dialog_dismiss` / `flow_run`）；`covers` 对 `Browser` / `BrowserAction` / `BrowserScreenshot` 三个工具名回答（动作名去空白、转小写再比）。**不在任何清单里的永远不因为授权放行**：`site_save` / `flow_save` / `resume` / `form`、`BrowserEval` / `BrowserDebug` / `BrowserBatch`、不带 `action` 的调用（危险点击的确认卡就是工具名 `BrowserAction` + 空参数）；以后新加的动作默认不放行。`flow_run` 两种授权都能跑——流程里写动作的那一步由执行器逐步再判（同一次授权、同一个 `covers`）。**授权就是放开浏览器工具的那一个开关**：浏览器工具不在「允许的工具」清单里（`LocalJobs.validTools` 照旧只收只读工具），执行守卫的 `scheduledGrant` 和确认门的 `setScheduledGrant` 都问 `covers`。**和执行守卫里那份按名字的只读清单（计划模式在用）口径不完全一样**（那份把 `paginate` 也算只读）：计划任务的浏览器工具只认授权这一份，计划模式的口径没有动。`label` 的名字里故意不带「导出 / 下载」——授权的名字跟着任务提示词交给模型（`RuntimeConfigurer.scheduledPrompt`），而 `CompletionContract` 按指令里的字样判断这一轮要不要改东西。`cardText` 在创建期的确认卡上说明无人值守意味着什么（不替你启动 Chrome、登录 / 结果不确定会停下来等你、危险点击没有你点头不执行、导出和下载的文件会写进工作区）；`toolOf` / `probeArgs`：只读拿 `Browser`（`open`）、操作拿 `BrowserAction`（`click`）去查你的允许 / 拒绝规则。**`BrowserUnattended`**（`core/tools/browser`，新增）：线程上的「这一次浏览器工具调用在无人值守的计划任务回合里」——`ToolExecutor` 用 `around(agentLoop.scheduledBrowser, …)` 包住每一次执行（不带浏览器授权的计划任务回合和普通回合不加这一层）；`BrowserDanger.guard` 在这个标记里换成计划任务版的话，并且把确认门的那一问放进 `ConfirmGate.nonInteractive`：规则本来就放行的（会话处在「自动批准 / 完全授权」）照过，要问用户的不弹卡、不执行；`blockerOf(output)` 从一次没做成的结果里认出「没有人就做不到」的几类（浏览器起不来 / 没配置、停下来等人、危险点击没人点头、翻页按钮命中危险字样）→「类别：原话」（原话压成一行、截到 300 字；流程的报告里带着失败那一步的原话，所以 `flow_run` 的结果也认得出来）。**`AgentLoop`** 多两个只在回合内存活的字段 `scheduledBrowser` / `scheduledBrowserBlocker`（最早的那一个原因）和只读方法 `scheduledTurnBlocked()` / `scheduledTurnBlocker()`；**`TurnDriver.runScheduledTurn`** 在回合前后设置前者，`finally` 里先看执行器记下的原因、再看浏览器此刻是不是停在「等人」上（`BrowserActionTool.latchProblem()`：只看内存里的闩锁状态，不连浏览器；模型只调了 `status` 就回话说做完了也算），`finishAutomation` 把被挡住的回合按 FAILED 结算并写原因；**`SessionDispatcher` → `RuntimeConfigurer.settleScheduled`** 把它算作没完成：运行记录写「浏览器要人工处理——…」，`manager.notifyError` 在主窗口说一声（任务定义照 W14 的规矩转成暂停）。别的失败（元素没找到之类）照旧：账本记「回合结束」，成没达成看会话记录。`CronTool` 的拒绝话和「自动化」窗口（`AutomationCenter.BROWSER_NOTE`：编辑框里多一段说明）跟着改。计划任务派 browser 子 Agent 的那条路没有做。
- **批量作业（内网浏览器方案 BR17，2026-12-16）**：都在 `core/tools/browser`。**`BrowserBatchInput`**（读输入表：`TableFacts.read`——UTF-8 CSV（≤ 10 MB、带引号）或 XLSX（ZipFile + DOM，不执行公式、不碰宏）；第一行是列名、每一行一组参数；列名去空白、不能空、不能重复；流程声明的参数必须有同名的列（对不上的列原样留着，结果表里带回去）；整行空白的不是一组参数；格子超过 2000 字、行数超过上限、只有列名没有数据都整份不收；`digest` 是文件字节的 SHA-256——续跑时核对「还是同一份」；值都当文字，XLSX 里的日期是序列数、不换算）。**`BrowserBatchState`**（断点：`<程序目录>/.minion/browser/batches/<批次id>.state.json`（`defaultDir()`，测试可以换目录）；批次状态 `running` / `completed`（跑完了，有的行可能失败）/ `failed`（批次自己出了问题）/ `cancelled` / `waiting`（浏览器要人工处理）/ `interrupted`（文件上写着在跑、其实没有）；每行 `pending` / `running` / `completed` / `failed` / `timeout` / `aborted`（做到一半被停或崩了）；单写者、每次整份原子覆盖写（`AtomicFiles`）；只存摘要（原因截到 300 字、失败截图的位置、流程交出来的输出），不存页面内容和步骤参数；`load(dir, id)` 把崩的时候留下的 `running` 行按 `aborted` 记（做过一部分的行不能当成没跑过），`load(dir, id, live=true)` 是给「批次还在跑」的时候看的；`resumeProblem` 核对同一个流程（内容的指纹，不含 `updatedAt`）、同一份输入（指纹）、还有没跑过的行；最多留 100 份）。**`BrowserBatchRunner`**（执行：按行跑 `BrowserFlowRunner`，**只跑 `pending` 的行**——失败 / 超时 / 中断的行续跑时原样留着、不自动重做；每一行在自己的线程 `browser-batch-row` 上跑，批量线程每 100 ms 看一眼要不要停、单行时限到了没有，到点 `interrupt` 之后最多再等 10 秒，还不停 = 卡住了：这一行按失败记、整批停下（不让两行同时动浏览器）；每跑完一行落断点、重写结果表、回调 `Watch.progressed`；被停的那一行记 `aborted`；`haltWhen(Callable<String>)`——每行之前问一句「浏览器要不要人」，要就停在下一行之前、状态 `waiting`，怎么续跑写在断点那句话的最前面；`steps(StepCall)` 换「一步怎么执行」、`outParent(Path)` 换每一行输出目录的上一层）。**`BrowserBatchTool`**（公开，工具名 `BrowserBatch`；`JOB_KIND = "browser:batch"`；`Limits`：`maxRows` / `rowTimeoutMs` / `retries`）：`start` = 读输入表 → 找流程 → 没有 `userConfirmed=true` 就把这一批的概况回给模型、让它先去说明 → `ConfirmGate.check`（卡片是 `BrowserBatch`、高风险，上面写流程、行数、站点、输入表、结果表、危险点击现在会怎样——默认不放行，会话处在「自动批准 / 完全授权」时直接执行）→ 占结果表的名字和批次文件夹 → `BrowserBatches.begin` → 登记账本（`BackgroundWorkLedger.started`）→ 起 `browser-batch` 线程、立刻返回；`status` / `stop` / `list`；`resume=<批次id>` 走同一条路（再确认一次，卡片上写还剩几行、做完 / 失败 / 超时 / 中断各几行）；`bindBackgroundLedger`（`ToolExecutor` 见到这个工具时接上会话的账本）；静态 `stop(batchId)`（`RuntimeLedger.stopRuntimeJob` 按 `JOB_KIND` 分发过来，排在 `browser:` 前缀那一支前面；账本记录不提前标成已取消，批次结束时自己报终态——`completed` / `failed` / `cancelled`，`waiting` 记成 `waiting_external`）。批量的每一步：`ConfirmGate.nonInteractive` 里 → 批量自己的 `ToolExecutionGuard(workspace, false)`（**只有浏览器锁和工作区边界**：不挂会话的生命周期钩子、不进会话的运行台账；别的会话占着浏览器时守卫回「本次未执行」，批量这一层用 `BrowserBatchTool.whenBrowserFree` 每 300 ms 重试、一步最多等 2 分钟——只认「本次未执行」且话是「占用」的结果，别的不重试）→ 工具；每一步之前还过一道 `BrowserFlowStepGate`（`gate.check(工具, 参数)`：deny 拒、ask 也拒、allow 才过）；每一行跑在 `BrowserBatchScope.within(批次id, …)` 里（`BrowserDanger.guard` 据此把拒绝话换成批量版：不逐行弹卡、默认不放行）。**`BrowserBatches`**（整个 JVM 同一时间只跑一个批次的登记处：`begin` / `end` / `get` / `stop`）。**`BrowserBatchScope`**（线程上的「正在替哪个批次跑」）。**`BrowserFlowRunner`** 多两个注入口：`steps(StepCall)`（默认直接调工具）和 `outParent(Path)`（默认 `<工作区>/browser-flows`）。**`BrowserActionTool.sessionOf()`**（批量每行之前看闩锁用；`BrowserSession.latchState()` 的 `waiting_user` = 要人）。**配置**：tools.json 的 `browser.batchMaxRows`（500）/ `batchRowTimeoutMs`（600000，0 = 不限）/ `batchRetries`（0），`copy` / `copyFrom` 带着走，`ToolStore.normalize()` 补默认值；`BrowserPlugin.createTools` 多建一个 `BrowserBatchTool`（流程里的步骤用的就是本会话那一个 `BrowserActionTool`、同一个页签句柄——所以批次在跑的时候不要在同一个会话里手动操作浏览器）。**`/batch`**（`CommandDispatcher.dispatchBatch`，别名 `/批量`；不带参数给用法 + 已有的流程（经 `flowStore` 的接线）；`/help` 里有一行所以命令面板带得上；带参数展开成 `batchInstruction(args)` 经 `pluginPromptSender` 走正常发送路径，由主 Agent 调 `BrowserBatch`——确认卡不替用户点）。
- **可复用流程（内网浏览器方案 BR16，2026-12-16）**：**`BrowserJsonStore<T>`**（`core/tools/browser`，公开抽象类；从 `BrowserSiteStore` 挪出来的「一个 id 一个 JSON 文件」目录看管：`ID` 正则、`dir` / `fileOf` / `list` / `problems` / `get` / `save` / `remove` / `toJson`，钩子 `idOf` / `validate` / `normalize` / `parse` / `touch` / `loadProblems`；每次 `list()` 先比目录指纹（文件名 + 大小 + 修改时间），变了才重读——手改、别的窗口存了都不用重启；**「还没读过」的记号是 null 而不是空串**（空目录的指纹也是空串：BR15 拿空串当记号，删掉最后一份之后列表不刷新）；**这一回没读出来的文件不记住**（下回 `list()` 再读，内容上的问题才缓存）；只读的方法不建目录；写用 `AtomicFiles`；文件超过上限（站点 64 KB、流程 128 KB）、不是 JSON、是 `null`、id 和文件名对不上、内容不合规的都跳过，`problems()` 里按文件名说原因）——`BrowserSiteStore` 和 **`BrowserFlowStore`** 都建在它上面（后者多两样：`save` 时核对 `site` 指向的档案存在，读文件时**不**核对——档案被删了流程照样列得出来；`touch` 盖 `updatedAt`）。**`BrowserFlow`**（纯数据 + 校验 `problems` + 规范化 `normalized`，不碰文件）：`id`（和档案同一条正则）/ `name`（≤ 80）/ `site` / `notes`（≤ 2000）/ `inputs`（≤ 20：`name` 是变量名、`required`、`description`）/ `steps`（1–60；每项是一次工具调用的参数对象，可带 `name`）/ `outputs`（名字 → 带 `${变量}` 的文字，≤ 20）/ `updatedAt`；`tool` 不写时 `open` / `refresh` / `back` 算 `Browser`、其余算 `BrowserAction`（规范化时把 `tool: "Browser"` 写明）；`Browser` 这一步只能 open / refresh / back（open 要带 url）、`BrowserDebug` 只能 network / console / page、`BrowserScreenshot` 要带 `path`；`flow_*` / `site_*` / `manual_takeover` / `resume` 不能写进流程；`click` 必须带 `expectedVersion`（ref 动作得是 `${名字.snapshotVersion}`，写成 `pageVersion` 存的时候就报）和 `receiptSelector`；步骤名是变量名（字母 / 下划线开头，不和输入参数、`site` / `out`、前面的步骤重名），`${…}` 只能引用前面定义的根（输入参数、前面带 `name` 的步骤、`site`、`out`），`${` 没写完、路径写法不对都报；校验判的是去掉首尾空白之后的样子。**`BrowserFlowTemplates`**：`fill` 把 JSON 里的 `${a.b.c}` 换成值（对象原样、数组包成 `items`、基本值包成 `result`），`resolve` 顺着路径取（路径走过基本值就报），`ref` 从 `ax_snapshot` 的 tree 行里按角色 + 名字取 `[e12]` 这样的引用，`siteJson` 把站点档案摊成 `origin` / `entryUrl` / `paths` / `selectors` / `notes`。**`BrowserFlowRunner`**（`BrowserActionTool` + 站点档案 + `Workspace`）：`run(flow, inputs)` → 报告 `{status, flow, name, site, steps[{index, tool, action, name, ok, ms, alreadySatisfied}], step, failedStep, error, interrupted, screenshot, out, outputs, elapsedMs}`；每一步先过门禁、再调 `BrowserActionTool` 上**绑定的原工具**（`bindFlowTools(browser, screenshot, debug)`：`BrowserPlugin.createTools` 建完三个工具后交给它；没绑的就在那一步报清）——所以回执、闩锁、危险确认、登录暂停、审计都是原来的；**每一步（含失败截图）执行之前还先问执行器给的门禁**（`BrowserFlowStepGate.current()`：门禁记在执行外层调用的那条线程上，`ToolExecutor` / `SubAgentLoop` 在执行点用 `BrowserFlowStepGate.around` 包一层；主 Agent 那边是 `ToolExecutor.gateNestedToolCall` = 输入校验 → `preToolUseGate` → 待澄清闸 → `permissionGate`，后两个是从 `runOneToolInScope` 里抽出来的、直接调用照旧走；子 Agent 那边是工具权限 + 确认门（`SubAgentLoop.gateNestedToolCall`）；拦下的那一步就是那一步的结果、没有副作用；不再进一层 `ToolExecutionGuard`——它的检查点分组是单层的，嵌套会把外层的分组顶掉）；传给步骤工具的参数不带 `tool` / `name`；第一步失败就停，不重试；失败时截一张图 `browser-flows/<id>-<时间>/失败-第N步-<动作>.png`（被停止打断的不截、没绑截图工具的写 `screenshotProblem`）；`${out}` = `<工作区>/browser-flows/<id>-<yyyyMMdd-HHmmss>`，同一秒两次用 `-2` 区分，只在用到 `${out}` 或要截失败图时才建；正在跑的一步在页签句柄上记成「flow_run > <动作>」（`BrowserTabHandle.Step` 可以嵌套，里层结束后回到外层）。**`BrowserFlowActions`**（四个动作，包内静态方法；`BrowserActionTool.run` 最前面分发，list / get / save 不碰页面、不看暂停状态；`flow_run` 里每一步照旧受暂停状态管）：`flow_list` / `flow_get` / `flow_save`（合并补丁 → `BrowserFlow.normalized` → `store.validate` → **一律** `userConfirmed=true` + `ConfirmGate.check(BrowserDanger.card(…))` → `store.save`；不认识的字段回在 `ignored` 里；确认卡上的字按存下去之后的样子写）/ `flow_run`（只跑存进去的流程；先查必填参数；`completed` 才算成功）。**`BrowserManager.flows()` / `setFlows()`**（默认 `BrowserFlowStore.shared()`）；**`BROWSER_PROMPT` 多一条**（反复要做的存成流程、先 `flow_list`）；**`/flow`**（`CommandDispatcher.flowText`，别名 `/流程`；经 `flowStore(Supplier<BrowserFlowStore>)` 接线，`SessionManager` 每次分发时取 `plugins.browserManager().flows()`；`list` / `show` / `remove` / `edit`，**不跑流程**；结果只回给用户）。没有新配置键。
- **站点档案（内网浏览器方案 BR15，2026-12-16）**：**`BrowserSite`**（纯数据 + 校验 + 规范化，不碰文件）和 **`BrowserSiteStore`**（`<程序目录>/.minion/browser/sites/<id>.json`，一个站点一个文件，全局、跨项目；`BrowserSiteStore.shared()` 是整个 minion 共用的那一份）都在 `core/tools/browser`。字段：`id`（小写字母 / 数字 / `_` / `-`，最长 40）、`name`、`origins`（至少一个 `scheme://host[:port]`）、`entryUrl`（源必须在 origins 里）、`notes`（≤ 4000 字）、`paths` / `selectors`（名字 → 站内路径 / CSS 选择器，各 ≤ 50 项）、`denyClickText`（≤ 50 项、每项 ≤ 40 字）、`login`（`mode` / `urlPatterns` / `successHints`，**只存不用**——登录检测仍按 BR9 自己的规则）、`updatedAt`。`BrowserSite.problems` 判的是**去掉各项首尾空白之后**的样子（手写档案多一个空格不算错），`normalized` 出去空白、源规范化去重、字样转小写去重之后的拷贝。存放处每次 `list()` 先看目录有没有变（文件名 + 大小 + 修改时间），变了才重读——手改、别的窗口存了都不用重启；只读的方法不建目录；写用 `AtomicFiles`。读不出来的文件（不是 JSON、超过 64 KB、内容不合规、id 和文件名对不上）跳过并在 `problems()` 里说清是哪个、为什么；`fileOf(id)` 对不合法的 id 给 null（拼不出安全文件名）。**会话**（`BrowserSession.setSites`，`BrowserManager` 建会话时交给它、默认 `BrowserSiteStore.shared()`）：`currentSite()` 按当前页面的源比档案的 `origins`；`siteSummary()`（`id` / `name` / `notes` 截到 600 字 / `denyClickText`）进 `BrowserAction status` 和 `ax_snapshot` 的结果、`pageInfo()` 多两行；**`dangerPolicy()` = `policy.plusDangerTexts(当前站点的 denyClickText)`**，两条点击路径的探测（`dangerProbeSelector` / `dangerProbeRef`）和 `guardPaginateNext` 都用它——所以档案里的字样和 `browser.dangerousPatterns` 走同一道确认，`BrowserDanger.sourceOf(hit, site)` 说清命中的是哪一份清单（字样在档案里就算档案的，选择器命中的一律算配置的），卡片上写明；站点清单（允许 / 拒绝）不受影响，每次现算、换了页面就换。**工具**（做成 `BrowserAction` 的三个动作，没有另开一个工具）：`site_list` / `site_get` / `site_save`——不走 `withHandle`（那个会去连浏览器、甚至把它起来，档案不需要），不看暂停状态。`site_save`：`siteId` 指向已有档案 = 修改（`site` 里带了的字段整项替换、没带的保持原值；`site` 里的 id 和 `siteId` 不一致直接拒绝），新站点缺的 `id` / `name` / `origins` 按当前页面取（`hostLabel`：主机名第一段，点分十进制地址整个算、点换成连字符，IPv6 不推；页面标题；当前源——没绑页签就是会话当前的页签，绑了就只在会话正落在那个页签上时才算）；先 `BrowserSite.problems` 校验（有问题不问用户、逐条报），再**一律** `userConfirmed=true` + `ConfirmGate.check`（卡片是 `BrowserDanger.card`），再 `store.save`。**子 Agent 的提示词**：`ChildOrchestrationFacade.rolePrompt` 对 `browser` 这个定义多接一段 `BrowserActionTool.currentSiteNotice()`（站点、备注、不要点、常用路径 / 选择器；只读内存、不连浏览器；`currentSite()` 的页签口径和 `site_save` 的默认值一致——别的会话把会话当前页签切走了就不拿它当这个会话的）；子 Agent 的系统提示词在 `childSystemPrompt` 里只算一次。`BROWSER_PROMPT` 多一条（有档案先按档案走、没有档案的摸清了在 `next` 里提议存、对不上以页面为准）。**`/sites`**（`CommandDispatcher.sitesText`，别名 `/站点`，中文子命令也认）：`list` / `show` / `remove` / `edit`（给出文件位置）；档案目录经 `siteStore(Supplier<BrowserSiteStore>)` 接线——`SessionManager` 每次分发时取 `plugins.browserManager().sites()`，没装配插件 = 「没有接线」；结果只回给用户。没有新配置键。
- **浏览器步骤与运行 / 任务面板集成（内网浏览器方案 BR14，2026-12-16）**：**步骤记在会话的页签句柄上**——`BrowserTabHandle` 多一个「正在跑的一步」（`Step`：动作名 + 开始时刻，volatile）和最近 20 步的环形记录；5 个浏览器工具的 `execute` 都经 `BrowserTabHandle.around(handle, label, Callable)` 进出（拿到会话之后才进：没配置浏览器、参数缺失、截图路径越界被拦这些不算一步），进来记一步、出去不管成败都 `finally` 结束它；没有句柄的旧构造原样调、什么都不记。动作名经 `safeLabel`（只留小写字母 / 数字 / 下划线，最长 24 个字符，扔空了叫 `other`）：`Browser` 用 action、`BrowserAction` 用 action、`BrowserEval` 是 `eval`、`BrowserScreenshot` 是 `screenshot`、`BrowserDebug` 是 `debug_<action>`。每步一行「动作 ✓ 用时」/「动作 ✗ 用时」，线程带着中断标志结束的（被「停止」打断的）写「✗ 已中断」；**不带参数值，只在内存里**。主 Agent 和它派出的 browser 子 Agent 共用同一个句柄（子 Agent 的工具表就是主 Agent 这份过白名单），所以两边的步骤记在同一份上。`BrowserManager.inFlightBrowserAction(sessionId)` / `recentBrowserSteps(sessionId)` 按会话 id 回答（只读字段和一份拷贝，不拿锁）；`SessionManager.browserInFlight(h)` 经插件管理器转一手给任务条。**运行页（`WorkspaceRuntimePane`）**：`Row.child(child, inFlight, steps)`——`subagentType=="browser"` 的子 Agent 行写「[浏览器子Agent …]」、正在跑且此刻有一步时行尾多「· 正在 <动作>」，详情多「浏览器：正在 <动作>（N 秒）」/「空闲（最近一步：…）」/「还没有动过页面」和「最近步骤：」两段；别的子 Agent 的行和详情逐字不变。浏览器管理器默认从 `manager.plugins().browserManager()` 拿（包内的三参构造可以换成测试自己的）。**「停止所选」没有新做**：还是 `manager.controlSubAgent(h, id, "stop")` → `AgentLoop.stopSubAgent` → 中断子 Agent 线程 + 账本记成已取消；浏览器那边的等待（`CdpClient.send` 的 `p.wait`、`poll` 里的 `pause`、`waitForPage` 的 `sleep`）被中断时都以 IOException 结束，子循环随即按「已中断」退出；有副作用的动作被打断时走原来的 `failedUncertain`，不确定闩锁留着。**任务条（`TaskStrip`）**：`refresh()` 多问一句 `browserAction(h)`（`SessionManager.browserInFlight`），`summaryText(rows, state, browserAction)` 在摘要后面加「· 浏览器操作中：<动作>」；动作名进重绘签名（清单没变、只换了一步也换字）；**清单是空的照旧整条不显示**（可见性规则没动）。
- **右侧「浏览器」面板 + 实时镜像（内网浏览器方案 BR13，2026-12-16）**：**`BrowserMirror`**（`core/tools/browser`，无 JavaFX）是一条独立的只读调试连接：`Source`（`browserEndpoint()` / `targetId()` / `screencastEnabled()`，都在镜像线程上调）→ 连浏览器级端点 → `Target.attachToTarget{flatten:true}` → `Page.enable` → `Page.startScreencast{jpeg, 60, 1100×700, everyNthFrame 2}`；帧从 `CdpClient.FrameListener` 来（`Page.screencastFrame` 只交给监听者，**不进 `events` 环形缓冲、不占事件序号**；没设监听者的连接行为不变；监听者抛异常不拖垮读线程），每一帧用 `CdpClient.notify`（只发不等，读线程上等同一连接的响应会把自己堵死）回 `screencastFrameAck`；`maxFps`（`browser.screencast.fps`）到得太密的帧照样回执、只是不交给监听者；2 秒没有推流帧（最小化 / 遮挡 / 109 上的差异）每 1.5 秒 `Page.captureScreenshot`（jpeg、50）兜底；每 1.5 秒（或被 `poke()`）回头看端点和目标页签，换了就整个换连接（旧页签的推流随连接一起失效，不发 `stopScreencast`）；Chrome 没在监听只报「未启动」，**`ChromeLauncher.browserEndpointIfRunning()` 只查 `/json/version`、绝不启动**；同一句状态去重后再报；`stop()` 先断连接再叫停线程，不等。**`BrowserDockPane`**（`gui`，`WorkspaceDock` 的第六个页签，`fullDock=false` 不建）：`panelShown()` / `panelHidden()` 控制镜像的起停（切页签、右侧栏收起都接到）；两条线程——帧解码一条（不等任何锁；最新一帧覆盖旧的，不排队；`SwingFXUtils.toFXImage` 在界面线程上贴图）、面板发起的会话调用一条（按钮、页签清单、每 3 秒一次的状态轮询，都要拿会话的锁，串行）；状态行三个来源按优先级：按钮的结果（8 秒内）→ 轮询到的「等待用户」（`BrowserManager.latchState(sessionId)`：`waiting_user` 时说原因，用户在接管时说「你正在接管」）→ 镜像的连接状态（连上时带 `BrowserManager.mirrorVersion()`）；页签下拉里用户挑一个就 `BrowserTabHandle.bind`（程序改选中项不算）；底部是 `BrowserAudit.tail(20)` 压成一行一条。**会话绑定**：`ToolContext` 多一个 `sessionId`（`ToolAssembler` 建 `ToolContext` 时带上），`BrowserPlugin.createTools` 把这一份工具的 `BrowserTabHandle` 按会话 id 登记到 `BrowserManager.bindTabHandle`（每次建工具注册表都换一个新的，后建的覆盖）；`BrowserManager.mirrorTargetId(sessionId)` = 这个会话绑过页签就用它，没绑过用会话当前的页签。**用户亲手点的按钮**：`runInSession` / `screenshot` 经 `BrowserSession.asUser(Callable)`（线程上记一个标记）调会话原来的方法——`refuseDuringUserTakeover()` 对它放行，站点策略和页签自己的暂停 / 不确定照旧；「后退 / 前进 / 刷新 / 截图」先看 `currentTabId()`，没有打开着的页面只说一声（`withHandle` 拿到没绑页签的句柄会去 `ensureConnected()`，面板不走这条）；`BrowserSession.forward()` 是 `back()` 的镜像。**用户接管是整个浏览器范围的闸门**：`BrowserSession.userTakeover`（volatile，不落盘），`pauseForUserTakeover()` 置位、`resumeFromUserTakeover()` 核对当前页（`BrowserReliability.userTakeoverFinished()`：正在跳转有上限地再探、登录页 / 可见登录验证码控件拒绝；回执 `user_takeover` 记在这个页签的 `interactionReceipts` 里）后清掉；三个闸口 `assertAutomaticAllowed()`、`checkLatch()`、`assertAutomaticAllowedOn(latchTab)` 都先过 `refuseDuringUserTakeover()`，所以模型的页面动作、导航、新开 / 切换 / 关闭页签落到哪个页签上都停；`BrowserReliability.resume`（模型的 resume）在接管期间明确拒绝——只能用户点「继续」；这个页签原来的登录暂停 / 不确定闩锁不动。`BrowserManager.pauseForUserTakeover(sessionId)` / `resumeFromUserTakeover(sessionId)` / `latchState(sessionId)`：句柄绑过页签就 `withHandle` 落在那个页签上（回执记在模型自己看得见的页签上），没绑过用当前页签、**不替它去绑**（没配置时是一句 IOException，不是异常）。`latchState()` = 页签自己的状态 + 接管时 `status=waiting_user`、`reason`（页签没有自己的原因时是 `TAKEOVER_REASON`）、`userTakeover=true`；`BrowserAction status` 和导出记录里的 `automationState()` 用它。配置：tools.json 的 `browser.screencast`（默认 true，`copy` / `copyFrom` 带着走，配置弹窗 → 高级配置 → 「实时画面」，算进 `advancedIsDefault`）；`config.properties` 的 `browser.screencast.fps`（默认 2，`Config.browserScreencastFps()` 夹 1..30，开关目录有一行，`SessionManager.browserScreencastFps()` 转给右侧栏）。
- **浏览器专用子 Agent（内网浏览器方案 BR12，2026-12-15）**：task 工具多一个内置类型 `browser`。定义在代码里（`AgentDefinitions.browser()`：`BROWSER_TOOLS` = `Browser,BrowserAction,BrowserEval,BrowserScreenshot,BrowserDebug,Read`，`BROWSER_PROMPT` 是它的角色提示词，模型层级不写 = inherit，来源标签 `builtin`，没有对应文件），**不在任何文件里，也不进 `agentDefinitions()` 那份清单**；`ChildOrchestrationFacade.findAgentDefinition` 在项目定义、插件定义都找不到之后才轮到它（项目 / 插件里的同名定义优先），而且要 `browserSubagentAvailable()`——这个会话的工具表里拿得到 `BrowserAction`（插件停用后拉模式的 gate 让它拿不到，不用重建会话）。派发走的还是 §7.3 那一套：`launchChild` 合并 tools 白名单、`child.subagentType="browser"`、`childSystemPrompt` 把角色提示词放在最前面；固定按 `mode=worker` 跑（浏览器工具不在 `AgentToolPolicy` 的只读白名单里，会话默认的子 Agent 模式是只读时也一样；显式给 explore / plan 直接拒绝）；插件没启用时派发报「未知 subagent_type: browser…；browser 子 Agent 要先启用浏览器插件」。**结构化分工（`stepId/scope`）和协调器入口不支持 `subagent_type=browser`**：协调队列的 `Assignment` 不认识子代理定义（不合并白名单、不带角色提示词），带上去会被 `TaskTool` 明确拒绝而不是悄悄变成一个带全部工具的普通子任务。**主 Agent 的派发规则**：`AgentLoop.dispatchesBrowserSubagents()` = `browser.subagent.auto` 开着 且 工具表里有 `BrowserAction` 和 `task`；为真时主循环把 `PromptTemplates.browserDispatchSection()`（「=== 浏览器任务 ===」：网页 / 内网站点上的多步操作默认派 browser 子 Agent，只看一页可以直接用工具）接在系统提示词稳定段后面（条件不变时字节稳定；`buildSystemPrompt()` 和子 Agent 的提示词里没有这一段）。`browser.subagent.auto`（`Config.browserSubagentAuto()`，出厂 true，开关目录里有一行）经 `RuntimeFeatureSettings.browserSubagentAuto` 写到会话上，界面和无界面同一份。**`/browser <任务>`**（别名 `/浏览器`，`CommandDispatcher.dispatchBrowser`）：不带任务给用法；插件没启用不发送；启用后 `browserTaskInstruction(task)` 展开成一条「用 browser 子 Agent 完成、不要自己直接调浏览器工具、主对话只收结论」的指令，经 `pluginPromptSender` 走正常发送路径（和插件命令 / 技能同一个口，没有另开派发通道）；在 `/help` 清单里，所以命令面板带得上、任务运行中输入也按命令立即处理（排在该会话的串行队列上）。`/agents` 在插件启用时多一行 `[内置] browser — …（tools: …；/browser <任务> 直接交给它）`。`task` 工具的说明和 `subagent_type` 的参数说明、`browser-automation` 技能的第一句都讲了派发规则。
- **零配置启用与配置面板重做（内网浏览器方案 BR11，2026-12-15）**：**「启用」时自动探测**——`BrowserPlugin.fillPathByDetection(detector)`：路径空着、也不是附着模式时调探测函数（正式版 `ChromeLauncher::detect`，测试注入），探到就把 `config.path` 填上（不保存，启用时才落盘），探不到只记 `detectionFailed`、`statusText()` 变成「没探测到 Chrome，请点「配置」选择浏览器」（路径被填上后恢复）；探测自己出错按没探到处理；`ChromeLauncher.Detection.NONE` 是「什么都没探到」的那个返回值。`canEnable()` 的语义没变。`ToolsPane`：浏览器行（`ConfigEntry.BROWSER_CONFIG`）的「启用」不再因为没路径置灰，点了先 `enableBrowserAfterDetection`（后台线程 `minion-browser-enable-detect` 探测 → `Platform.runLater` 里 `plugins.setEnabled(id, true)` + 自己 `refresh()` 一次——面板不在场景里时落盘监听器会自己注销，不能只靠它）；探测函数经 `ToolsPane.build(plugins, owner, dialogs, detector)` 注入。**配置弹窗**：页面弹窗 / 允许站点 / 拒绝站点 / 危险动作 / 审计 / 站点并发锁 / 下载目录收进可折叠的「高级配置」（`advancedIsDefault(cfg)`：全是默认值就默认收着；保存时错在高级配置里会先展开）；顶上多一行「端口上有没有 Chrome 在监听」（`probeListening`：后台线程用附着模式的启动器只探测、`listeningText` / `notListeningText`）。**`browser.downloadDir`**（tools.json 的 `browser` 段，默认空）：`BrowserManager.session()` 建会话时 `setDefaultDownloadDir`，`BrowserSession.defaultDownloadDir()`（空白 = `BrowserSession.DEFAULT_DOWNLOAD_DIR` = `browser-downloads`）；`BrowserActionTool.downloadPath` 在调用不带 `path` 时用它，和 `path` 一样只能在工作区内（弹窗保存前拒 `..`）。`enabled` 默认仍是 false。
- **站点并发锁（内网浏览器方案 BR10，2026-12-15）**：**它现在管什么**——同一个 minion 进程里所有会话的浏览器工具共用一个 `BrowserSession`（一个 `BrowserPlugin` 一个 `BrowserManager`，各会话只是各用自己的 `BrowserTabHandle`），`BrowserActionTool.execute` 整个调用都在 `synchronized(session)` 里，别的工具也都落在 `synchronized` 的会话方法上，所以工具调用本来就在这一个对象上排成一队、站点之间也互相等；站点锁是按方案把「按站点排队」这一层单独做出来，给 BR17（批量作业：整段作业拿着站点的锁，子 Agent 的写动作排队）和 P4-3（不同站点并行，那一步要把这把全局的会话锁收窄）用。tools.json 的 `browser` 段多一个键 `siteLockTimeoutMs`（**默认 0 = 不加锁**；设成正整数才开，方案建议 30000；负数按 0）。**`SiteLockManager`**（纯逻辑）：按站点（`scheme://host[:port]`，主机小写、默认端口不写、用户名密码不算；地址里带没转义的中文 / 空格也认得出主机——和站点策略 `BrowserPolicy.origin` 的严格解析是两套）给每个站点一把公平 `ReentrantLock`，`run(site, timeoutMs, locked)` 在锁里跑一段：`timeoutMs <= 0` 或站点取不出来（空白页、file:、chrome://）直接跑；`tryLock` 等到上限还没拿到抛 IOException（`busyMessage`：哪个站点、等了多久、未执行、稍后重试或先看 status、不要绕），排队时被中断也抛 IOException 并留着中断标记；出了异常一定放锁；同一个线程可以重复拿同一个站点（翻页里面点击）。`isWrite(action)`：click / type / select / upload / paginate / select_option / check / uncheck / clear / press_key。整个 JVM 共用一份（`SiteLockManager.shared()`）；`BrowserManager.session()` 建会话时 `setSiteLock(shared, config.siteLockTimeoutMs)`，所以各会话（各管理器）挂在同一份上。**接入点**只有一处：`BrowserActionTool` 页面动作那一支，过了 `assertAutomaticAllowed()` 之后，写动作走 `BrowserSession.onSiteLock(call)`（按当前页签跟着导航事件记下来的地址算站点），读动作直接 `onPage`（不走站点锁；和所有工具调用一样仍排在会话锁后面）；`BrowserTool` 的 open / refresh / back、`BrowserEval`、页签管理、弹窗处理、`status` / `ensure_login` / `resume` 不拿锁。`BrowserAction status` 多一个 `siteLock{timeoutMs[, site, heldByAnother, queued]}`（没开时只有 `timeoutMs`）。配置弹窗多一个「站点并发锁(ms)」输入框（`siteLockProblem`：0 或正整数）。锁按站点记、用完留着（一个进程里用到的站点个数有限）。模型侧的说明：`BrowserAction` 的说明多一段「并发：…」，`browser-automation` 技能多一句。
- **登录态与人工接管（内网浏览器方案 BR9，2026-12-15）**：**登录页按地址认**（`BrowserLogin`，纯逻辑）：路径里有一段是 login / logon / signin / sign-in / sso / cas（后面可以跟数字或扩展名，如 login.html、login2.do），或者主机名的第一段是 sso / cas / passport / idp / login / logon / signin；故意收得紧（`login-log`、`loginlog`、`castle`、`case` 不算），站点自己的规则等 P3 的站点档案。**闸口**：`BrowserSession.assertAutomaticAllowed()` 在站点策略之后多一步 `checkLoginPage(tabUrl(current))`——只看跟着导航事件记下来的页签地址，不再问浏览器（老的假浏览器用例里每一步的应答是排好的，多一次探测会错位）；是登录页就 `pause("需要登录：…")` 并抛状态 JSON（含 `resumeToken`）。所以页面动作、`BrowserEval`（`evaluate` 也走这个闸口）、`refresh` 在登录页上一律停下；已经暂停 / 不确定的先按原来的话说，不再压一条新的暂停原因。`open` 落地之后也判一次，打开来就是登录页（登录过期被跳到 SSO）时这次 `open` 的结果就是暂停状态；`back` / `refresh` 落地之后不判（那一刻页面脚本可能还在往登录页跳），下一个动作会停。**动作之后落到登录页**：两条点击路径的回执等待（`BrowserReliability.waitReceipt`、`BrowserSession.awaitClickReceipt`）每一轮除了看 `authRequired`，还用 `BrowserLogin.landedOnLoginPage(probe)` 按探测到的地址认登录页——认出来就不等回执超时，直接报「动作后页面跳到了登录页（…），需要登录」；动作结果照旧按「不确定」处理（`failedUncertain` / `pause`），不判做没做成、不自动重做。弹窗打断之后续做的那条回执等待（`awaitReceipt`）没有加这一步。不受影响：`status`（多带 `loginRequired` / `loginProblem`，从本来就有的那次页面探测里算）、`pageInfo`（登录页上多一行）、`ensure_login`、`resume`、`manual_takeover`、页签管理、弹窗处理。**`ensure_login`**（`BrowserSession.ensureLogin(anchor, frame)`）：带了锚点按锚点算——可见 = 已登录；锚点可见但探测到的地址仍是登录页的也不算登录完成。不带锚点按通用规则：探一次页面（`authRequired`）加地址，探不出来（导航途中、页面停在弹窗上）只按地址。没登录：`pause(reason, anchor)` 并回 `loggedIn=false` + `loginProblem` + `resumeToken` + `manualTakeover`；还没打开任何页面时只报「先 open」，不暂停。**`resume`**（`BrowserReliability`）：`loginAnchor` 记下这次的登录锚点，不带 `selector` 就用它；锚点可见、没有可见登录控件之后再看探测到的地址——仍在登录页的拒绝。**`ChromeLauncher.launchAttach()`**：有界面、`--remote-debugging-port` + `--user-data-dir` + `--no-first-run` + `--no-default-browser-check`（`attachCommand(chrome)`），端口上已经有实例回 false 不启动，等到 `/json/version` 就绪回 true；进程输出由守护线程读掉（不落盘），马上退出 / 一直不就绪 / 找不到 Chrome 各有一句明确的话。只由配置弹窗的「启动浏览器」按钮调（`BrowserConfigDialog.launchBrowser`：后台线程，结果经 `Platform.runLater` 回界面；`launcherFor` 是不依赖 JavaFX 的工厂；`launchStartText` / `launchFinished` 是进行中标记——上一次的启动线程还没回来时再点只显示「请稍等」，不起第二个实例）——附着模式下 minion 自己仍然永不启动浏览器；启动出来的实例是用户自己的，不记在任何地方、minion 退出时也不关。没有配置键、没有开关。
- **站点策略 / 危险动作确认 / 审计（内网浏览器方案 BR8，2026-12-15）**：tools.json 的 `browser` 段多四个键——`allowedOrigins` / `deniedOrigins`（每一项是一个源 `scheme://host[:port]`；逗号 / 分号 / 换行分隔或 JSON 数组；都空 = 不限制，允许清单非空 = 只放行列出来的，两边都列的按拒绝；写错不算没配：站点清单按全部拒绝、危险清单只挡点击，配置弹窗保存前校验）、`dangerousPatterns`（`css=` 开头是 CSS 选择器，其余是可见文字里的字样；空 = 不额外确认）、`auditEnabled`（默认 true）。**策略**（`BrowserPolicy`，纯逻辑；`BrowserManager.session()` 建会话时装到 `BrowserSession.policy`）：`BrowserSession` 的每个页签记着主框架的地址 `Tab.url`——附着时从 `/json` / `Target.getTargets` 取，之后由 `CdpClient.NavigationListener`（只报各会话自己的根文档的 `Page.frameNavigated`，子框架不报，事件照旧进缓冲）和 `Target.targetInfoChanged` 更新（读线程上只写 volatile 字段，页签表另有一份并发副本 `tabsById`）。闸口是 `BrowserSession.assertAutomaticAllowed()`（暂停 / 不确定闩锁之外多查一次站点策略），所以页面动作都受它管；`open` 看的是要去的地方（`BrowserTool` 在连接浏览器之前就拒），`back` / `refresh` / `switch_tab` 还看落地 / 切换后的地址（`checkLanded`；`open` / `back` 期间 `leaving=true`，当前页面在不在拒绝清单里不关这次导航的事），刚连上 / 刚切过来的页签在 `enableDomains` 里补判一次。重定向到清单之外的：页面会打开，但之后的动作一律被拒；`about:blank` 不算站点。不受策略限制的：`status`（多带 `policy{allowed, reason, problem}`）、`pageInfo`（末尾多一行原因）、`tabs`（被拒的页签带「站点策略拒绝」）、`switch_tab` / `close_tab`、`dialog_*`。**危险动作**：点击发出去之前先探目标（只读）——选择器路径 `BrowserSession.dangerProbeSelector`（探针脚本的 body 里跑 `BrowserPolicy.DANGER_ON_NODE`），引用路径 `dangerProbeRef`（`DOM.resolveNode` + `callOn`）；看的「控件」是元素自己或往上最近的按钮类控件，文字类字样只看显示着的控件的 `innerText` / `input` 的 value / `aria-label` / `title`，选择器不看显示不显示。判定和确认在 `BrowserDanger`（工具层，因为确认门 `ToolContext.confirmGate` 是按会话的，不能挂到各会话共用的会话对象上）：没带 `userConfirmed=true` 不弹卡直接拒绝并说明怎么做；带了就 `ConfirmGate.check` 问一件「只用于确认的工具」（`riskDetail` 写清在哪个站点点什么、命中哪个字样），用户不点头 / 没有确认门 / 后台非交互作用域一律拒绝。`paginate` 的翻页按钮命中就在动页面之前拒绝（不做确认）。富表单动作、上传、`BrowserEval` 的脚本点击不在把关范围里。**审计**（`BrowserAudit`）：五个浏览器工具每次 `execute` 之后由 `BrowserAudit.note` 往 `BrowserManager` 挂着的审计文件追加一行（`BrowserPlugin.createTools` 挂到 `<程序目录>/.minion/browser/audit.jsonl`；不是插件建出来的工具什么都不写）；一行一条 JSON：时间、会话 id（确认门的）、源、工具、动作、成没成、参数摘要——数值 / 布尔原样，少数几个键（`action` / `ref` / `targetId` / `key` / `state` / `resolution` / `format`……）原样，选择器只记形状（引号里的内容换成 `…`），`open` 的 `url` 和 `new_tab` 的 `value` 打码后原样记（参数名带敏感字样的值换成 `***`，`#` 后面不记），路径原样，其余字符串（输入的文字、脚本、回执、令牌）只记长度。超过 2 MB 改名成 `audit.jsonl.1` 留一份；写不进去不抛（回 false、记一行诊断）。`auditEnabled` 每次记的时候现看；`BrowserDebug audit`（`limit` 条，最多 100）看记录不受开关影响，看审计自己不留记录。不走 `Config` / `FeatureFlags`。
- **下载与导出（内网浏览器方案 BR7，2026-12-15）**：`BrowserAction` 多了 `download_wait`（`BrowserSession.downloadWait`）：每 100 ms 看一眼配置下载目录之后的下载事件，`guid` 为空就取最近开始的那个（`latestDownload`：以最后一次 `downloadWillBegin` 为准、同名 guid 又报了一次开始就以最新的为准）；浏览器报 completed 就把剩下的超时交给原来 `downloadStatus` 的核验（文件路径优先用事件里的 `filePath`，没有就按建议的文件名在下载目录里找；稳定、大小、旧文件、SHA-256），报 canceled 回 failed，等到超时还没有终态（或没看到下载开始）回 unknown 并说明浏览器报的状态。和 `download_status` 一样不看暂停状态，目录必须是 `download_setup` 配置过的那个。`download_setup` / `download_status` / `download_wait` 不带 `path` 时的目录是 `BrowserActionTool.DEFAULT_DOWNLOAD_DIR`（`browser-downloads`，方案要求；换目录用 `path`，仍受工作区边界的限制）。`paginate` 带 `format=csv`（或 `outputPath` 以 `.csv` 结尾）时：抓取脚本每页多带回表头（`tr th`）、每行多带回格子（`th,td`）；`PaginationEvidence.add` 把这一页的表头挂到每条记录上；`PaginationEvidence.csvTable` 把记录按表头的文字对齐成一张二维表（列按第一次出现的顺序，前面几页没有的列留空），交给 `tableCsv`（公式注入转义）写成 CSV，JSON 证据写同名 `.json`（`saveCsv` / `writeNew`：临时文件 + 原子改名，不覆盖已有的）。碰到重复主键还是原来的规矩：那一页不算新增覆盖、停下；已收下的不重复记录照样进 CSV，证据判 failed。证据文件已经在的话，在翻页之前就拒绝（不动页面）。
- **等待类动作（内网浏览器方案 BR6，2026-12-15）**：`BrowserAction` 多了 `wait_text`（等页面渲染出来的文字出现，`gone=true` 等它消失）、`wait_url`（等地址包含一段文字或匹配正则，`gone=true` 等它不再匹配）、`wait_gone`（等 selector 从页面上消失：不在文档里了，或者不占位置 / 不可见 / 完全透明；只是滚出视口不算，匹配到多个要全部消失）；`wait` / `wait_selector` 认 `state=visible|enabled|gone`（和 `interactive` 互斥；不带 `state` 还是走原来的 `waitFor`，回执不变）。不碰浏览器的部分在 `BrowserWait`：参数检查、地址匹配（正则限长 300、按「找得到」算命中）、哪些 CDP 报错算「还在导航」、三段页面脚本（`URL_BODY` / `textBody` / `GONE_BODY`：只回地址、标题、页面版本、有没有登录控件、文档状态，加上「找到没」「还剩几个」，不带页面文字）。轮询在 `BrowserReliability.poll`：每 100 ms 探一次，等到就回这一轮的探测结果（加 `action` / `status` / `elapsedMs`），超时是普通失败（报错带「等的是什么 + 现在是什么样 + 当前地址」，不暂停），导航中途的报错不当失败。登录控件：等出现的动作（`wait_text`、`state=visible|enabled`）在条件还没成立时看到可见的登录 / 验证码控件就暂停会话（先判条件），暂停记在会话当前页签的那一份 `BrowserReliability` 上；等消失的动作和 `wait_url` 不暂停。老的 `waitFor` 和 click 之后等回执的 `waitReceipt` 改走 `probeAcrossNavigation`：整页跳转途中（执行上下文换了、旧的节点对象找不到了）回 null、接着等到超时，别的报错照旧立刻抛；分页点「下一页」之后那段轮询没有改。`pageVersion` 本来就带 `location.href`（核实过：只 `pushState` 也会变），SPA 路由变化不用另加判据。
- **富表单动作（内网浏览器方案 BR5，2026-12-15）**：`BrowserAction` 多了 `select_option` / `check` / `uncheck` / `clear` / `press_key`（`BrowserSession.FORM_ACTIONS`），ref 路径和选择器路径都支持；`press_key` 不带目标时按键发给当前聚焦的元素。两条路径共用三样东西：`BrowserForm.FN`（页面里的一段函数，按 `what` 分步：`kind` 是什么控件、`tag` 展开前给看得见的 `li` / `dd` 打记号、`options` 找候选项、`clickAt` / `element` 取第 n 项、`face` 回读显示文字、`toggle` 复选框状态、`focus`、`active`、`nativeOptions` / `nativeSet`、`clear`、`typeFinish`；选择器路径用 `BrowserForm.script` 拼进探针脚本，ref 路径用 `callOn` 在节点对象上跑同一个函数）、Java 侧的 `BrowserForm.pick`（先比值、再比文字、不分大小写、`index` 从 1 起；找不到把有的选项列出来）和 `BrowserKeys`（按键名 → `Input.dispatchKeyEvent` 的 keyDown / keyUp：具名键、F1–F12、单个 ASCII 字符；带 Ctrl / Alt / Meta 时不带文本）。**ref 路径**（`BrowserSession.accessibilityFormAction`）：前置检查和 click / type 共用 `axContext`（弹窗、闩锁、引用解析、`expectedVersion`、登录检测、页面版本、frame 版本）；原生 select 在上锁之前就匹配好选项（找不到 = 什么都还没发出去）；自定义下拉：`aria-expanded=true` 是已经开着就不点，否则 `tag` + 用 click 同一套定位（`planRef` / `executeRef`：能原生鼠标就原生，拿不到位置就脚本 click）点开，有上限地等选项（最多 3 秒），`callOnObject` 拿到选项的对象句柄、`DOM.describeNode` 取节点号、合成一个 `Ref` 再走一遍 `planRef` 去点它，最后 `face` 回读。**选择器路径**（`BrowserReliability.formAction`）：`act` 在 `waitFor` 之后把表单动作转过来；主文档里拿得到位置、命中测试过得去就用 `clickAt`（原生鼠标），否则脚本 `e.click()`（子 frame 的坐标要换算，不发原生鼠标）。**结果明确**的失败走 `BrowserSession.FormFailure`（选项不存在、点了没变、值没写进去、聚焦不了）：解开不确定闩锁、直接报错，**不暂停、不重试**；只有命令本身出错（超时、协议错误）才按「结果不确定」暂停。复选框 / 单选框：`toggle` 先看现在的状态，已经是对的返回 `already_satisfied`（不占闩锁），单选框 `uncheck` 明确拒绝；点击后回读，对不上报错。`clear`：ref 路径聚焦 + 全选 + `Input.insertText("")`，选择器路径原生 setter + `input` / `change`，都回读。`press_key`：ref 路径先 `focus`（聚焦不了就不发），按键发在页签会话上，`active` 回读焦点元素（密码框只回 `***`）。**type 的两处修正**：contenteditable 以前在选择器路径上只挂了一个 `value` 展示属性、页面文字没变（本机实测），现在两条路径都是先全选内容、再用原生 `Input.insertText` 整段替换（ref 路径的脚本兜底是全选 + `execCommand('insertText')`），写完回读、空了报 `value_not_inserted`；日期 / 时间框（`input` 的 type 是 date / month / week / time / datetime-local，或者它在浏览器内部字段里——`getRootNode().host` 就是那个 input）键盘打不进去，按原生 setter 写，发出去之前先在 Java 里按类型校验格式（不对的值浏览器会静默清空），写完核对浏览器是不是接受了。探针脚本 `BrowserReliability.core` 的 `info` 多了 `tag` / `role` / `inputType` / `value`（密码框 `***`，contenteditable 回文字）/ `checked` / `contentEditable` / `rect`；`AccessibilitySnapshot` 把日期框自己的角色（Chrome 159 报 `Date`，按小写比对一组可能的写法）也算进可引用的节点。选项怎么找：先找页面上看得见、带 `role=option` 的元素（触发元素用 `aria-owns` / `aria-controls` 指了容器就只在容器里找；`menubar` / `menu` / `tablist` / `tree` 里面的不算），一个都没有才认「展开之后才出现的 `li` / `dd`」；页面上一向看得见的 `role=option`（菜单里的）不会被打成下拉的选项。级联、树选择、多选标签不在这里硬编码。
- **回车确认收窄（M0 余项第二批，2026-12-20）**：按主人拍板 D1–D5 实施（`type(submit=true)` 始终高危、`role="searchbox"` 不免确认、无 `ref` 在 `!focusStale` + 唯一安全多行 `focusedNode()` 下放行并强制阶段二复核、补齐 `Win32GuiActivateTest.Fake` 2 行夹具、补 `riskDetail` 文案）。`BrowserKeys.isEnterKey`（覆盖 `Enter` / `Return` / `NumpadEnter` / `kp_enter` / `cr` / `lf` / 含 `\r` `\n` 及所有大小写）是回车别名唯一口径，`hasSubmitModifier` 把 `ctrl` / `alt` / `meta` / 非法修饰键判为提交类（只有无修饰或仅 `shift` 可参与白名单）。阶段一 `BrowserActionTool.isHighRisk` 纯内存只读：`upload`、`type(submit=true)`、`selector` 路径、无 `existingSession()` / 无快照 / 跨页导航（`navigatedSinceSnapshot` 或 `snapshot.url != tab.url`）/ `ref` 缺配 `expectedVersion` / 无 `ref` 时 `focusStale` 或 `focusOutside` 或 `focusedNode()==null` / 非 `role=textbox` 或 `multiline!=true` / `disabled` / `readonly` / 名称命中 `dangerPolicy`（配置的 `dangerousPatterns`、站点 `denyClickText`、无法离线确认的 `css=` 选择器）或内置提交危险词（发送 / 提交 / 确认 / 删除 / 作废 / 审批 / 支付 / 付款 / 转账 / 登录 / 密码 / 验证码 / send / submit / delete / pay / approve / login / password），全部 fail-closed 返回高危；唯一白名单放行时向 `ThreadLocal` 写入一次性令牌（绑定 `args` 对象）。阶段二 `BrowserActionTool.execute` 消费令牌并在 `finally` 清理；ref 路径（`BrowserSession.accessibilityFormAction`）与无目标路径（`BrowserReliability.formAction`）都在 `dispatchKey` 之前用 `BrowserForm` `active` 探针（补 `role` / `multiline` / `disabled` / `readOnly` / `inForm` 字段）复核实时焦点：必须是 `TEXTAREA` 或 `contentEditable && multiline`、非 `INPUT`/`BUTTON`/`A`/`SELECT`/`OPTION`、未禁用未只读、非危险名，否则抛 `EnterReviewFailure`（`FormFailure` 子类，不挂不确定闩锁），工具返回 `noSideEffect` 错误且 `Input.dispatchKeyEvent` 为 0。`BrowserManager.existingSession()` 只读内存，绝不触发 `ChromeLauncher.detect()` / `reg.exe`。`BrowserSession.Tab.accessibilitySnapshot` 改 `volatile`，新增 `navigatedSinceSnapshot` / `focusStale`（`noteNavigation`、`noteTabUrl`、`invalidateAccessibilitySnapshot`、`evaluate`、点击 / 视觉动作 / 表单动作 / 弹窗处理后置位；新快照复位；`enterContext` 提供纯内存只读状态）。`AccessibilitySnapshot.Ref` 解析 `multiline` / `readonly`（只作内部字段，不改行渲染格式），新增 `url()` / `focusOutside()` / `focusedNode()`（唯一焦点，多焦点返回 null）；`BrowserForm` `active` 探针纯增字段。`BrowserActionTool.riskDetail` 为 `upload`、`type(submit=true)`、`press_key` 回车返回中文确认卡说明；`FORM_HELP` 同步口径。`BrowserAction(batch)`、`flow_run`、`BrowserBatch` 均经 `BrowserFlowRunner` → `BrowserFlowStepGate` 逐步复核，天然覆盖；桌面侧 `KeyboardTool`（恒高危）与 `ComputerUseSession.pressesEnter` 本批不放宽。2026-12-20 审查返工：`BrowserAction` 的关键标量参数（`action` / `key` / `submit` / `modifiers` / `selector` / `ref` / `expectedVersion` / `targetId`）若存在且非 `JsonNull`、非 `JsonPrimitive`（含 Gson 会静默解包的单元素 `JsonArray`），`validateInput` / `isHighRisk` / `execute` 三层全部 fail-closed；执行层只经 `BrowserReliability.text` / `bool`、`BrowserSession.value` 与 `ToolArguments.bool` 读参数（非基本类型返回空 / false），`submits` 改走 `ToolArguments.bool`；阶段二 `active` 探针与 `verifyLiveEnter` 的 `IOException` / `RuntimeException` 统一转 `EnterReviewFailure`（提示「实时焦点复核探针失败，已阻止免确认回车：…」），严格 `noSideEffect=true`，无 `ref` 路径的 `uncertain` 置位下移到真正 `dispatchKey` 紧前且未发键不残留；`BrowserForm` 活 DOM 探针要求 `isContentEditable` 或 `contenteditable` 属性值不为 `"false"`，`label` 解析 `aria-labelledby` / `x.labels`；`BrowserSession.dangerPolicyForUrl(url)` 无锁按目标页签 URL 取站点 `denyClickText`，`isHighRisk` 用 `EnterContext.dangerPolicy` 不再调 `synchronized dangerPolicy()`；空快照 URL 严格 fail-closed；`paginate` 翻页点击后置 `markFocusStale()`；`Win32Gui` 对 `targetThread == thisThread` 不重复 `AttachThreadInput`。
- **M2 余项：Shadow DOM 兼容 + `extract_content` + `read_all`（2026-12-20）**：新增 `BrowserDom.DEEP_JS`（纯 ES5：`deepParent` / `deepContains` / `deepQueryAll` / `deepQuery` / `deepById` / `deepActive` / `deepHit` / `deepText` / `deepShadowText`），按文档顺序遍历光 DOM 与每个元素的开放 `shadowRoot`、按对象去重、null 与没有 `children` 的旧测试替身都有兜底；`BrowserReliability.documentScript` / `core`（frame 选择器、元素查找、登录控件、可见性与命中）、`BrowserForm.FN`（选项 / 标签 / 焦点 / active）、`BrowserWait`（`wait_text` 文本与 `wait_gone` 可见性）、`BrowserSession`（`page_text` / `uploadUnchecked` / `SCROLLABLES` / 预检、聚焦、命中与脚本兜底 / `dangerProbeAt`）、`BrowserPolicy.DANGER_ON_NODE` 的父链以及 `BrowserActionTool` 的 `links` / `table` / `paginate` 都改走这些 helper；封闭 shadowRoot 读出来是 null，自然查不到、不报错。`BrowserAction extract_content`（`BrowserContentExtraction`）：`within` 认快照 ref（校验快照存在与页面版本）或唯一 CSS 选择器（可带 `frameSelector`），也接受 `ref` / `selector`；页面脚本移除 script / style / nav / aside / footer / 隐藏节点等噪音，标题 / 段落 / 列表 / 表格转紧凑 Markdown（转义反斜杠与 `` ` * _ [ ] < > ``、行首 `# > - +` 与 `n.`、表格单元格里的 `|`），开放 shadowRoot 内容与 `<slot>` 分配节点按顺序收集；`maxChars` 默认 12000、1–50000，页面侧先按 `maxChars+1` 封顶，Java 侧 `clipSafe` 截断并检查高代理项避免拆 UTF-16 代理对；结果 JSON `title` / `url` / `markdown` / `chars` / `maxChars` / `truncated` / `empty` / `within` / `withinKind` 与截断或空正文提示。`BrowserAction read_all`（`BrowserReadAll`）：`selector` 非空，`fields` 非空对象（字段名 → `{selector, attr}`，`attr` 仅 `text`（默认）/ `href` / `value`，最多 50 个字段、单字段值截到 1000 字符），`limit` 默认 50、1–200；缺字段返回空串，空列表 `count=0` 并带提示，匹配数超过 `limit` 时 `truncated=true` 与 `matched`；无快照 / `frameSelector` / 页面地址不一致不带 ref 并给提示；有快照且主文档 URL 一致时，用对象组把每条记录的行元素和行内首个 `a[href]` / 按钮句柄 `DOM.describeNode` 成 backendNodeId，按快照主框架 ref 映射（优先操作元素、退回行本身），结果带 `refsAttached`、`snapshotVersion` 与 `recordsWithoutRef`（部分缺 ref 时），`finally` 释放对象组。两个动作在 `BrowserActionTool` 的 `onPage` 直连、`description`（`CONTENT_HELP`）与 schema（`within` / `limit` / `fields` 及 `maxChars` 说明）、`ToolExecutionGuard.readOnly("BrowserAction")` 与 `AutomationGrants.BROWSER_READ_ACTIONS` 都登记为只读（不拿站点写锁、不走确认、`isHighRisk` 语义不变）；`SCALAR_ARGS` 补 `within` / `maxChars` / `limit`，`hasNonScalarArgs` 递归检查 `read_all.fields` 里的非标量（含单元素数组），`validateInput` / `execute` 在连浏览器之前用 `errorWithoutSideEffects` 拒绝非法参数。测试：`BrowserShadowDomTest`、`BrowserContentExtractionTest`、`BrowserReadAllTest` 与 `BrowserDomTestSupport` 模拟 DOM；既有受脚本字符串变化影响的测试夹具同步更新。未实测：真实 Chrome 109 + 新版 Vue3 / WebComponents 门户、真实模型端到端。回归见 `superpowers/specs/2026-12-20-M2余项-record.md`。
- **新窗口 / popup 跟踪（内网浏览器方案 BR4，2026-12-15）**：连着浏览器级端点时 `BrowserSession` 发一条 `Target.setDiscoverTargets`，之后页面 target 的开、变、关由 `CdpClient.TargetListener` 交给会话（读线程上，只碰并发表 `pages`：targetId → `SeenPage{info, born, closed}`，只记 `type=page`——发现事件里还有 service worker、地址栏下拉之类；关了的记录留一分钟、最多 20 个）。这三种事件不进 `CdpClient.events` 环形缓冲、也不占事件序号，否则会把网络 / 下载事件挤出去、让「事件缓冲已截断」误报。点击（ref 路径在 `accessibilityAction`、选择器路径在 `BrowserReliability.act`）发出去之前 `beforeClick`：记时间，并在页面的顶层文档里装 `window.open` 观察器（幂等，不改返回值，只记「调过、开没开成」）；回执核对完 `notePopups`：这个页签打开的、这次点击之后才出现的页签挂成 `newTab`（带 `openerId` 的是确定的；没带但窗口里只新开了这一个也算，标 `inferred`；已经关了的标 `closed`），最多再等 80 ms（等地址补上），更晚才开的留给 `status` 的 `newTabs`（`pendingPopups`，只报一次）；观察器里「没开成」的 `window.open` 挂成 `popupBlocked`，提示语分原生点击（一次手势只放行一个）和脚本点击（选择器 click 没有用户手势，改用 ax_click）两种。选择器 `click` 是脚本点击（`e.click()`），带不动 `target=_blank` 的链接（本机 Chrome 159 实测，点了没有反应）：`newWindowTarget` 在动作发出去之前认出这种链接 / 表单，明确报错。工具层：`click` 带 `follow=true` 且开了新页签 → `switchTab` 过去并把本会话的绑定改过去（新页签已经不在就 `followed:false` + `followError`，点击本身仍算成功）；`switch_tab` 的参数经 `resolveTabRef` 解析（`targetId` / `opener` / `index`）；`tabs` 的行尾对有 opener 的页签追加 `opener=<id>`；`status` 带 `tab`。跨进程 iframe 里的 `window.open` 观察器装不到（只装在顶层文档），但新页签的事件照常认得出来。
- **页面弹窗（内网浏览器方案 BR3，2026-12-15）**：页面弹出 alert / confirm / prompt 时，发到那个页面的 CDP 命令（鼠标、键盘、求值、取节点）都要等弹窗关掉才回来——实测点下会弹 alert 的按钮，`Input.dispatchMouseEvent` 一直等到命令超时，随后清理用的 `Runtime.releaseObjectGroup` 再各卡一次。现在的做法：`CdpClient` 在读线程上把 `Page.javascriptDialogOpening` / `Page.javascriptDialogClosed` 按会话记进 `openDialogs`；`BrowserSession` 给每个页签会话（和跨进程 iframe 的会话）登记 `DialogWatch`，策略来自 tools.json 的 `browser.dialogPolicy`（`ask` 默认 / `accept` / `dismiss`，不认识的值按 `ask`）。登记了策略的会话上，`CdpClient.send` 等结果时每 50 ms 看一眼弹窗：`ask` → 抛 `DialogInterrupted`（命令留在 `pending` 里，弹窗处理完它自己回来），`accept` / `dismiss` → 发 `Page.handleJavaScriptDialog` 后接着等；超时的时候弹窗正开着，报的也是弹窗而不是一句干巴巴的超时。会话层三件事：① `cmd` / `cmdInFrame` 发送前先查弹窗，开着就抛 `DialogPending`（处理弹窗的那一条不经这里）；② 被 `DialogInterrupted` 打断的 click / type / select（ref 路径和选择器路径都一样）记成页签上的 `Interrupted`——不确定闩锁留着、远程对象组先不释放，动作返回 `{status: waiting_user, dialog, interruptedAction}`；③ `dialog_accept`（prompt 可带 `promptText`，结果里只回长度）/ `dialog_dismiss` 发处理命令、等到关闭事件，再把被打断的动作接着做完：等那条命令回来（`awaitInterrupted`）、释放对象组、核对回执、解开闩锁；回执对不上就转成暂停并给 `resumeToken`。工具层：页面停在弹窗上时，除了 `status` / `tabs` / `dialog_*`，别的动作直接带回弹窗；`status` 带 `dialog`、不探页面；`waiting_user` 一律按失败结果返回，不算成功。跨进程 iframe 里弹出的对话框在它自己的会话上报事件，`dialog_accept` 会找到那个会话。`beforeunload`（离开确认）走同一套事件，但它挡的是导航命令（`Page.navigate` 等），没有回执可续：`BrowserTool` 的 open / back / refresh 在弹窗挂着时不发出去（先于不确定闩锁检查），被 `DialogInterrupted` / `DialogPending` 打断时同样返回 `{status: waiting_user, dialog, interruptedAction: open}`，提示语换成「处理之后导航自己继续或留在原页，用 status 看当前地址」；`BrowserSession.pageInfo()`（`Browser` 的 `status`）在弹窗开着时末尾多一行 type / message。本机 Chrome 159 无头实例上实测：挂了 `beforeunload` 的页面导航时弹出 `beforeunload` 类型的弹窗，`dialog_accept` 之后导航继续到新页面，`dialog_dismiss` 之后留在原页。弹窗不是 minion 关的（用户自己在浏览器窗口里点了确定 / 取消）时，被打断的记录没有人续做：`BrowserSession.forgetSettledInterrupted`（处理别的弹窗之前、`status` 里、`assertAutomaticAllowed()` 里各过一遍）按对象认出「它等的那个弹窗已经不在了」，放掉引用、记录作废，并转成带 `resumeToken` 的暂停（人工核对后走原来的 `resume`）——不转的话模型拿不到令牌、`resume` 走不通；不作废的话下次处理别的弹窗会把它当成刚被打断的动作去续做。`CdpClient` 里 `pendingDialog()` 给外面的是副本，`DialogPending` / `Interrupted` 带的是登记着的对象本身（`rawPendingDialog`），这样才能按对象认。
- **Chrome 探测与版本（`ChromeLauncher.detect()`，内网浏览器方案 BR1，2026-12-15）**：`findChrome()` 现在就是 `detect().path`。路径依次看：系统属性 `minion.browser.chrome`（文件不在就当没设，只用于让测试指向别的 Chrome，比如 109 便携版）→ `HKCU` 的 `App Paths\chrome.exe` → `%LOCALAPPDATA%` 下的用户级安装 → `HKLM` 的 `App Paths`（64 位与 `WOW6432Node` 32 位视图）→ Program Files 与 (x86)。注册表里的记录必须是还在的文件（旧机器上卸载后的残留不认）。版本依次看：注册表 `BLBeacon\version` → chrome.exe 旁边的版本文件夹（取最大的）；连上之后以 `/json/version` 里 Chrome 自己报的为准（`ChromeLauncher.reportedVersion()` → `BrowserManager.reportedVersion()` → 工具页状态「端口 9222（Chrome 109.0.5414.120）」）。内网基线是 **109**：比它老的只在提示里警告（`Detection.outdated()`），版本未知的不乱警告；不自动下载、不升级。没找到 Chrome 时只提一句本机有没有 Edge（Chromium 内核、同一套 CDP），不替用户选。`reg.exe` 的输出按控制台代码页解、值名认 `(默认)` 与 `(Default)` 两种；配置弹窗顶上那行探测结果由后台线程探测后经 `Platform.runLater` 填（路径栏空着时顺带填上）。探测要问文件系统和注册表，不要在界面线程上调；`DiagnosticLog` 的 `browser` 类别只在结果变化时记一行。没有配置键、没有开关。
- **在真实 Chrome 上探明、设计与用例都据此而定的事实**：主框架的 AX 树不含进程内子 frame 的内容，`AXNode.frameId` 只出现在 `RootWebArea` 上；`Page.getFrameTree` 不含远程 frame；进程内 frame 的盒模型是主视口坐标，OOPIF 的是自己视口的坐标；`Input.dispatchMouseEvent` 与 `Input.insertText` 发在页签会话上即可到达两类 frame，`isTrusted=true`；`focus()` + `select()` 后 `insertText` 会替换旧值；`DOM.setFileInputFiles` 对进程内 frame 在页签会话上传 `backendNodeId`、对 OOPIF 在它的会话上传；`DOMSnapshot.captureSnapshot` 缺必填的 `computedStyles` 会报 `Invalid parameters`，补上之后本机这版也不返回布局数据，OOPIF 会话上则直接拒绝；这个会话没取过 `DOM.getDocument` 时 `DOM.requestNode` 返回的 `nodeId` 是 0；跨进程 iframe 被主页面滚到视口上方之后再点它里面的按钮，`scrollIntoView` 会把主页面滚回来、坐标也算对，但紧跟着发的鼠标事件进不了它（本机 Chrome 158 实测十次里七次左右，隔一会儿再发同样的事件就能点上）；鼠标位置不变时再发鼠标移动仍会产生 `mousemove`。
- **已知限制**：`in-viewport` 标记只对主框架的节点有意义（子 frame 的边界是它自己视口里的，一律不标；而真实 Chrome 上原本就拿不到布局边界，原代码的 `DOMSnapshot` 调用一直在被 best-effort 吞掉，这次没有改）；广告 iframe 也会进快照、占引用名额；minion 自己启动的 Chrome 没有挂进 Job Object（Win7 不支持嵌套 Job，可能影响它自己给子进程建 Job），`stop()` 仍只结束主进程；`setAutoAttach` 顺带挂上来的 worker 一律忽略、不断开。
- **没有回退键**：开发说明没有为 W11 定义 `config.properties` 键，原生输入与扁平化附着也就没有开关；需要旧行为时只能改代码（`planRef` 末尾的 `plan.nativeInput`、`ensureConnected` 里优先取浏览器级端点的那两行）。新增的只有 tools.json 里的 `browser.attach`，默认 `false`。
- 回归：见 Phase 2 记录里的 W11 一节（`BrowserIframeAndCdpInputTest` 本机真实 Chrome 7 项、`BrowserFlattenSessionTest` 模拟调试端点 5 项，另有 `CdpClientTest` / `AccessibilitySnapshotTest` / `ChromeLauncherTest` / `BrowserManagerTest` / `BrowserConfigDialogTest` 的新增用例）。
- **测试夹具（内网浏览器方案 BR2，2026-12-15）**：`src/test/resources/browser-fixtures/` 下的离线静态页（`plain` / `dialog` / `form-controls` / `popup`，不引用外网），由测试辅助类 `BrowserFixtureServer`（JDK 自带 `HttpServer`，本机回环随机端口）发出去：只发夹具目录下一层、名字合规的文件，页面把发生的事 POST 回 `/__report/<名字>` 给测试断言；换主机名（`localhost`）再起一个就是另一个源，跨进程 iframe 的夹具用。要真实浏览器的用例用测试辅助类 `RealChrome`：每个用例类一个无头实例（空闲端口、临时用户目录、关闭后台联网），用完结束进程并删目录，不碰用户正在用的 Chrome 和 profile；没装 Chrome 的机器整类跳过。`-Dminion.browser.chrome` 可以让它指向别的 Chrome（比如 109 便携版）。在本机 Chrome 159 上探明：新版无头模式在 `/json/version` 里报的是 `Chrome/…`；`contenteditable` 的 div 没有角色、不进 AX 快照。

### W12 Computer Use：原生 UIA 控件树、DPI 坐标换算、Screen 只读

- **通道（`UiaBridge`）**。用系统自带的 Windows PowerShell + .NET 的 `UIAutomationClient`，零第三方依赖、不落盘。脚本内嵌在 Java 常量里（纯 ASCII，只用 PowerShell 2.0 就有的语法），以 `-EncodedCommand` 传入；请求走 `MINION_UIA_*` 环境变量；输出是制表符分隔的 UTF-8 行。脚本只通过自建的 `StreamWriter` 写标准输出：javaw 起的子进程没有控制台，`[Console]::OutputEncoding` 会抛异常，PowerShell 自己的输出编码是 OEM 代码页。子进程挂进 Job Object，默认 30 秒超时后整棵树收掉。
- **动作与控件树（`WindowTool`）**。`ui_tree` 按 `title` / `hwnd` 读控件树（都不给就取前台窗口；深度默认 6、最多 300 个），编号 `@c1..@cN`，并产出一个新的 observationId。默认保留完整树（`prune=false`）；`prune=true` 剪掉无名无交互的布局容器，但保留 `Win32Gui.isEditLike` 的编辑框类控件（`Pane` + `Edit` 的老 Win32 / WinForms 无名编辑区），发生过滤时头部写明显示 / 总数 / 已剪枝数量，未发生过滤时保持原格式。`ui_find` 按关键词（名称 / 类名 / 自动化 ID / 类型，不分大小写，`maxResults` 默认 30）只列命中控件，`ref` 和 `observationId` 与同一时刻 `ui_tree` 一致。同一窗口连续的 `ui_tree` / `ui_find` 统一启用跨快照稳定 `ref`：先在未剪枝的完整控件集合 + 菜单项上分配，再按 `prune` 过滤展示列表；身份键按有效 `runtimeId`（`UiaBridge.normalizeRuntimeId` 只保留点分整数格式，兼容负整数段；同树重复加 `#k`）、无有效 `runtimeId` 的复合兜底键（类型 + 类型名 + 自动化 ID + 类名 + 名称 + 深度 + 同树序号）、传统菜单项（index + 文字 + 同树序号）；按 `rid` 命中时还要 `sameControlKind` 复核 typeId / className / automationId，跨类型复用不复用旧 ref。ref 在首次、切换窗口或编号接近上限（`previous.maxRef + 本轮全量控件与菜单项数 > MAX_REF_NUMBER=9999`）时重置；切换 `prune` 模式不重置 ref（同一控件编号保持一致），只影响 `diff=true` 是否回退完整树。`diff=true` 对照上一份可见控件树（`visibleByKey`）输出 `+` 新增 / `~` 变化 / `-` 消失、统计行与 `@no_change`；变化签名覆盖 typeId / 类型 / 名称 / 类名 / 自动化 ID / 启用 / 离屏 / Pattern / 逻辑矩形（`rect` 变动必须感知，点击依赖屏幕坐标）；不可用（首次 / 切换窗口 / 前一次为 `ui_find` 局部查找 / 切换 `prune` 模式 / ref 重置）时回退完整树并说明原因；保留观察元数据与 28000 截断上限。`click_control` 点控件中心；`ui_invoke` 走 `InvokePattern`，不支持改点中心；`ui_set_value` 走 `ValuePattern`，不支持而控件是编辑框类时直接 `WM_SETTEXT`（不需要焦点，不发按键）；`ui_toggle` / `ui_select` / `ui_expand` / `ui_collapse` 走对应 UIA Pattern 并回读状态。控件操作都要带同一棵树的 observationId 与 ref，都是高危；`list`、`ui_tree`、`ui_find` 只读。走桥前先要求归一化后的 `runtimeId` 非空，为空直接拒绝（不启动桥、不触发误匹配）；`WM_SETTEXT` 兜底仍只依赖 `hwnd` 与窗口类名核对。
- **`Win32Gui.activate` 结构化状态与假死拦截（M0 余项第二批，2026-12-20）**：新增 `Win32Gui.ActivateStatus`（`OK` / `ALREADY_FOREGROUND` / `HUNG` / `INVALID_WINDOW` / `UNAVAILABLE` / `FOREGROUND_LOCKED`，`ok()` 只认前两个）、`activateWithStatus(WindowInfo)` 与安全包装 `isHung(Pointer)`，旧 `activate(WindowInfo)` 委托 `.ok()` 保持兼容；`User32Lib` 新增 `IsWindow` / `IsHungAppWindow` / `BringWindowToTop`（纯 `user32.dll`，Win7 / JDK 8 可用）。调用序：空库 `UNAVAILABLE` → 空窗口 / 空句柄 / `IsWindow==false` 为 `INVALID_WINDOW` → `IsHungAppWindow(w.hwnd)` 为 `HUNG`（在「已在前台」早退、`AttachThreadInput`、`ShowWindow` 之前，避免对假死窗口同步调 `ShowWindow` 或对假死目标/前台 `AttachThreadInput` 拖死工作线程）→ 已在前台且可见未最小化 `ALREADY_FOREGROUND` → `try` 内仅当前台 `fg` 不假死时取线程号，跳过同线程自绑定后 `AttachThreadInput`；最小化 `SW_RESTORE`、隐藏 `SW_SHOW`、普通/最大化不动状态；`BringWindowToTop` 非致命且不替代 `SetForegroundWindow` 判定（后者成功才 `OK`，否则 `FOREGROUND_LOCKED`）；`finally` 两条解绑各自 `try/catch` 互不阻断。`WindowTool.activator` 与 `ScreenTool.byHandle` / `activator` 为包内注入钩子：`WindowTool` 对 `HUNG` / `INVALID_WINDOW` / `UNAVAILABLE` 返回 `errorWithoutSideEffects` 且不签发 `inputTargetId`，`FOREGROUND_LOCKED` 给可重试/点任务栏提示；`ScreenTool` 的 `activate` 改走 `ToolArguments.bool(args, "activate", false)`，`HUNG` / `INVALID_WINDOW` 明确报错且不延迟不截图。
- **动手前的四道核对**。一是 observationId 必须属于最新一棵树，且 `ComputerUseSession` 的观察没有被之后的截图或操作作废。二是脚本按 `ui_tree` 时记下的 RuntimeId、类型、自动化 ID、类名重新找到控件并核对，对不上就报「控件已变化」。三是点坐标之前做命中检查：UIA 的 `FromPoint(中心)` 必须是目标自己或它的子孙控件，换算后的点还必须落在它自己的窗口里（`WindowFromPoint` + `GetAncestor`）。四是点之前再核对一次前台窗口指纹。菜单栏的项走 Win32 直读：点之前重读菜单，文字或位置变了就拒绝。
- **DPI 换算（`DpiMapper`、`Win32Gui.screenScale`）**。minion 的 JVM 是 DPI 不感知的，系统把桌面虚拟化之后才给它看：截图、Robot 点击、`GetWindowRect`、菜单矩形都在同一套逻辑坐标里，本来就一致；只有 UIA 给的是物理像素。`screenScale()` 用 `GetDeviceCaps` 的 `DESKTOPHORZRES / HORZRES` 取真实缩放——原来的 `dpiScale()` 读 `LOGPIXELSX`，对不感知进程恒为 96，所以在任何缩放下都报 1.0。每次 `ui_tree` 还拿同一个窗口的两份宽度做交叉校验：UIA 的窗口宽 ÷ 本进程看到的宽必须等于 `screenScale`，对不上就判定坐标不可信，拒绝一切按坐标的点击（按 Pattern 的操作不受影响）。没有调 `SetProcessDPIAware`：它会改变整个 JavaFX 界面和截图的坐标系，而且必须在建任何窗口之前调。
- **菜单栏**。UIA 在 Win11 + .NET 4.8 的托管客户端里不暴露传统程序的菜单栏，所以 `ui_tree` 发现 UIA 树里没有菜单项时，用 JNA 直读窗口菜单栏（`GetMenu` / `GetMenuItemRect`，给的就是逻辑坐标）补上；UIA 自己列了菜单就不重复补。
- **审计与只读**。`ScreenTool.isReadOnly` 返回 true：以前它没声明，守卫把截图当成写操作，计划回合和意图守卫会拦，截图还会去拿主目录的写锁。`ComputerUseAuditor` 对成功的 `ui_tree` 不再作废观察（它自己产出新的观察），失败时照旧作废。插件把共享的 `ComputerUseSession` 交给 `WindowTool`，`Mouse` 带上 `ui_tree` 的 observationId 时坐标就是屏幕坐标。
- **在开发机（Win11，200% 缩放）上实测得到的事实**：`IsProcessDPIAware=false`、`LOGPIXELSX=96`、`HORZRES=1440`、`DESKTOPHORZRES=2880`；记事本（DPI 感知）在本进程里 `GetWindowRect` 是 `123,123 1080x629`，UIA 给的是 `245,245 2160x1257`；传统 Win32 控件（含 WinForms）在这套客户端下不暴露任何 Pattern，类型全是 `Pane`；JDK 8 的 `ProcessImpl_md.c` 默认带 `CREATE_NO_WINDOW`，javaw 起子进程不会闪控制台窗口；JNA 的 `char[]` 参数没有结尾符，字符串参数要用 `WString`；`GetMenuState` 的高位有未公开的标志，不能拿 0x800 判断分隔线；Java 设成空串的环境变量在 PowerShell 里读出来是 `$null`，控件自己的自动化 ID 也可能是 `$null` 或空串，所以比较前两边都转成字符串（防御性的：本机上两边本来都是 `$null`，去掉转换也不出错）。
- **已知限制 / 待实机**：Win7 + PowerShell 2.0 + 125% / 150% 的实际表现要内网实机验收（本机只验证了 Win11 / 200%）；原生测试只做定位，不真的移动鼠标；`InvokePattern` / `ValuePattern` 在这台机器上找不到可用的控件，正向路径只有假桥单测；混合 DPI 的多显示器（Win8.1 起的每显示器 DPI）下换算不保证；下拉出来的弹出菜单不在 `ui_tree` 里；每次 `ui_tree` 要起一个 PowerShell，约一秒。
- **没有回退键**：开发说明没有为 W12 定义 `config.properties` 键；新动作不用就不会触发。顺带的可见变化只有两处——OCR 输出里的 `dpiScale` 现在是真实缩放（仅作说明），`WindowTool` 的 `list` 每行多了 `hwnd=`。

### W13 多 Agent：权限冒泡、技能复用、角色化团队、统一账本、复核分块、AIMD

**权限冒泡（`agent.child.permissionBubble`，默认开）**

- **要解决的问题**。子 Agent 整个运行包在 `ConfirmGate.nonInteractiveWithin(…)` 里，命中需要用户确认的操作时确认门直接拒绝；用户明明坐在界面前，也只能看着子任务连续 3 次被拒后结束，再让主 Agent 回前台重做。
- **确认门这一层**（`ConfirmGate`）。新增冒泡作用域 `bubblingFrom(source, body)`（ThreadLocal，和 `nonInteractive` 一样可以嵌套、异常后不残留）：非交互作用域里需要用户决定的询问，处在冒泡作用域且界面声明支持（`ConfirmUi.supportsBubble`）时，不再拒绝，而是连同来源标记交给界面（`askBubbled`）并挂起等待。界面不支持、或不在冒泡作用域里，逐字保持「后台问 = 拒」。规则拒绝、对话级自动审批的优先级都不变——自动审批开着时不弹卡，规则拒绝不会冒到用户那里。
- **界面这一层**（`GuiConfirmUi`、`ConfirmSheet`、`IdeConfirmUi`）。用的就是主界面那张确认卡，多一行警示色的来源（`子Agent:<子任务编号>/<角色>`，角色取派发时的定义名，没有就是模式）。纯文本提示（越界读、hook 要求确认）出纯文本卡，v2 引擎的结构化解释出富卡片。`ConfirmSheet` 的排队从 `Runnable` 改成带回调的记录，等待方被取消时把卡撤掉：还在排队的出队，正在展示的按拒绝收尾——撤卡与投卡都排在界面线程上，先后有保证，不会留下一张点了也没人接收的卡。`GuiConfirmUi.supportsBubble` 要求界面工具包已启动且主窗口已注册确认卡宿主；命令行（`HeadlessConfirmUi`）、无界面、测试替身一律不支持，自动退回原行为。
- **子 Agent 这一层**（`SubAgentLoop`）。只有开关打开且界面支持时才走冒泡；来源里的角色取 `TaskState.Child.subagentType`，没有就取 `mode`，没有任务状态（技能 fork）时用实例号。用户在卡上拒绝：同批排在后面的工具不再执行（工具结果照样配对），随即以「子Agent未完成【用户拒绝】：…」结束，原因里带上被拒绝的是什么——这既不是可重试的工具失败，也不计入权限熔断。规则拒绝（没有问到用户）仍走原来的 `refused` 说明，子 Agent 继续。等待方被取消时按中断交回，不说成用户拒绝。不在非交互作用域里的子 Agent（技能 fork 跑在主会话线程上）保持原样：确认走前台卡，拒绝只是一次工具失败。
- **等用户不扣时限**。子 Agent 的执行时限看门狗每 250ms 重读时限；等待开始时先登记「正在等待」，看门狗看到标记就不再按时限中断，结束时把等待前剩下的时限原样接回去（不是重新给一份）。根任务墙钟预算同样不含这段等待。排队等前一张确认卡的时间也算等用户：`checkV2` 先登记等待、再排询问队列，所以排在后面的子 Agent 不会在队伍里把自己的时限耗光。结束后刷新进展心跳，`child_status` 的 `idleSeconds` 不把等待算成卡住。
- **询问的串行化**。`askLock` 从对象监视器换成公平的 `ReentrantLock`，用 `lockInterruptibly`：排队中被停止（线程中断）的线程立即按拒绝返回、不再弹卡；带着中断标志进来的线程同样拿不到锁。嵌套等待（冒泡询问套在「排队等锁」的等待里）只由最外层通知监听器。子 Agent 自己安装的等待监听器会把通知接给外层已有的监听器——技能 fork 跑在主会话线程上时，外层是主循环的预算计时，不能被子 Agent 的监听器顶掉。
- **实测得到的事实**：surefire 的 `-Dtest=a,b,c` 里如果某个值本身以 `-Dtest=` 开头，这一个类会被悄悄跳过而不报错（A/B 脚本因此改成自动剥掉这个前缀，并在每批之后打印本次实际运行的类和项数）；`askInTurn` 里「线程已中断则不弹卡」的显式检查是冗余的——A/B 去掉它没有用例转红，因为可中断的锁本身就拦住了，这行已删掉。
- **回退**：`agent.child.permissionBubble=false`，恢复「后台问 = 拒」。界面不支持时无需配置，自动退回。
- 回归：`ConfirmGateBubbleTest`（13，确认门这一层，含排队与中断）、`SubAgentPermissionBubbleTest`（13，子 Agent 这一层，含时限与根预算、取消、技能 fork 的交互作用域）、`GuiConfirmUiBubbleFxTest`（5，真实 JavaFX 控件：来源行、按钮决定回到等待线程、撤卡）。A/B：26 个开关，25 个转红（55 项），1 个揭示冗余代码后删除（阶段收口时补上了「角色优先用定义名」这个先前两轮都没编译过的开关，见 Phase 2 记录）。代码与离线单测通过，待内网实机验收（Win7 上确认卡的观感与操作）。

**子 Agent 只读加载技能**

- 原先 `SubAgentLoop` 在工具表里剔除 `Skill`、调用时按禁用回错——因为主会话的 `SkillTool` 是把技能正文「注入主会话队列」，子 Agent 一加载就污染编排者的上下文。
- 现在子 Agent 眼里的 `Skill` 是它自己的一个只读工具（`SubAgentLoop.localSkillTool`）：参数与主会话一致（`name` / `args` / `namedArgs`），正文经变量替换后作为**本次工具结果**回到子 Agent 自己的上下文（`SkillTool.loadForSubAgent`）。不注入主会话、不另起 fork 子代理（`context: fork` 的技能明确拒绝）、不执行内联 shell（含 `!`cmd`` 的技能明确拒绝，不展开也不把带命令的正文交出去）；`disable-model-invocation` 照旧只许用户显式调用。
- 加载器由 `AgentLoop.executeChild` 注入（`SkillTool.subAgentLoader`，按调用时的技能表解析，动态技能也跟得上）。没有加载器的入口——直接构造的子 Agent、技能 fork 里嵌套的子 Agent——保持原来的禁用。`AgentToolPolicy` 不再把 `skill` 列进禁用集，只读探查和隔离输出目录下的子 Agent 都能加载；分工给了显式白名单时仍以白名单为准。
- **请求投影**：根控制面过滤会把内部控制工具（含 `Skill`）的调用与结果从模型请求里藏掉。子 Agent 的技能正文就是工具结果本身，所以注入了加载器时把 `skill` 加进子 Agent 的保留名单（`childControls`），两种投影模式下调用与结果都成对留在请求里。
- **上限**：正文（含参数）超过 12000 字符拒绝加载并提示按范围 `Read`——与当前窗口内工具输出的请求上限一致，再长也会在请求里被压缩掉后半截。技能结果离开当前窗口后，和其它旧工具输出一样被压缩到 4000 字符并附来源引用，需要时模型应重新加载。
- 回归：`SubAgentSkillLoadTest`（13，含两种投影模式下的成对保留、fork / 内联 shell / 用户专用的拒绝、白名单、加载器接线）。A/B 见 Phase 2 记录。没有新的配置键，也没有回退键——不需要时让分工的白名单不含 `Skill` 即可。

**并发窗口（AIMD，`ModelRequestAdmission`）**

- 原来按端点共用的限流准入只有「关闭—等待」：某一路撞 429/529 后其余路排队等端点开放，几路同时恢复时又是一起冲上去。
- 现在每个端点另有一个并发窗口：同端点同时在途的**子 Agent** 模型请求数不超过窗口（`acquireSlot` / `releaseSlot` 成对包在 `SubAgentLoop.streamChat` 外面；成功、失败、被中断都归还名额）。撞 429/529 时窗口减半、下限 1、连续成功数清零；连续 5 次成功窗口 +1，最多到配置上限（`agent.childConcurrency`，运行期 `child_capacity` 改了它也跟着变）；上限调低时窗口跟着收，调回去不自动放开；其它失败打断连续成功数。主 Agent 自己的请求不占名额。
- 名额等不到（60 秒）就照发，由各自的限流重试兜底——不让任何请求死在队伍里；等待可被取消（CANCELLED）。窗口是进程内、按端点的，重启后从上限重新开始。
- 没有新的配置键，也没有回退键（开发说明未定义）：上限就是 `agent.childConcurrency`。
- 回归：`ModelRequestAdmissionTest` 新增 6 项（减半到 1、五连升、失败打断、名额与唤醒、可取消、上限升降），`SubAgentAdmissionWindowTest` 4 项（两个子 Agent 的在途峰值不超过窗口、失败与过载都归还名额）。A/B 见 Phase 2 记录。

**独立复核：单文件按 hunk 切分与生成物跳过（`IndependentReviewBatches`）**

- 「实际 Git 差异 → 同模型只读子 Agent」原来的分块规则：整体放不下按文件分批；单个文件自己就超过 60000 字符时整次拒绝。于是一个大文件就能让整次复核做不了。
- 现在单文件过大、且拿得到完整内容时按份切：带 `@@` 行头的差异按 hunk 切（单个 hunk 超过一份预算时正文按行再切，续块重复它自己的 `@@` 行头）；没有 hunk 的原样内容（未跟踪文件）按约 8000 字符的行块切，从不把一行劈开。每份都带原来的文件头（节标题 + `diff --git … +++` 行），`diffHash` 按每份正文重算，`files[0].hunks` / `lines` 是这一份里的条数，另带 `split{path, by, part, parts}` 和提醒「结论须结合同文件的其它份」的 `guidance`。
- 仍然整次拒绝（fail-closed）的情形没变：快照 `truncated`、文件 `omitted`、文件清单不完整，以及切到一行仍放不下（单个 hunk / 单行过长）。
- 整体放不下时生成物默认不送审：`.min.js` / `.min.css` / `*.js.map` / `*.css.map` / `*.lock` / `*-lock.json` / `*-lock.yaml` / `*.lockb` / `go.sum`（`isGenerated`）。只在整体放不下时才跳过，全部放得下时锁文件照常送审。调用方用 `paths` 点了名的生成物（点名它本身或它所在的目录；`.`、空这类「整个仓库」不算点名）也不跳——明确要审锁文件就照常审，放不下照样按份切。跳过的文件进 `Plan.skipped`；`AgentLoop.reviewChanges` 在结果里输出 `skipped:[{path, reason}]`，`result` 文本开头列「## 未送审（已跳过）」并写明「以下结论不覆盖这些文件。」，`coverage` 为 `textual_changes_only_with_skipped_generated_files`。范围内只有生成物时不起子 Agent，直接说明「所选范围只有未送审的生成物；没有审阅任何代码差异，未运行测试」。
- 没有新的配置键，也没有回退键（开发说明未定义）：跳过名单是代码里的固定后缀，不会送审的内容一律在结果里点名，要审就在 `paths` 里点名。
- 回归：`IndependentReviewBatchesTest` 14 项（hunk 切分 16 万字符不抛异常且各份拼回原文、单个巨型 hunk 按行切、未跟踪长文按行块切、超长单行仍拒绝、生成物只在放不下时跳过、点名 `paths` 的生成物不跳、截断 / 省略仍拒绝），`IndependentReviewPolicyTest` 8 项（真实 git 仓库里锁文件被跳过并在结果里点名、只有生成物时不起子 Agent、点名锁文件后按份送审且拼回全文、12 万字符以上单文件走完整流程按 hunk 分批、空范围照旧提示没有差异）。A/B 见 Phase 2 记录。

**统一作业账本（子任务 / 自动化回合 / 浏览器下载 → `RuntimeJobRegistry`）**

- 原来运行任务账本里只有 `ProcessTool` 和 JDBC 的作业；右侧「运行」面板把 TaskState 的子 Agent 行和账本行拼在一起列，自动化回合和浏览器下载则完全看不到、停不了。
- 新增中性接口 `core.tools.BackgroundWorkLedger`（`started(kind, description, externalId, resultPath, status, detail)` / `update(ticket, status, resultPath, detail)`）；`AgentLoop.backgroundWorkLedger()` 把它接到会话自己的账本（`<工作区>/.minion/runtime-jobs/<sessionId>.json`）。工具层不认识 `RuntimeJobRegistry`。账本只是「看得到、停得下」的登记处：登记 / 更新失败（账本没开、写失败、满了）只 `onWarning` 一句，返回 null 票据，**从不拦工作本身**；`waitForCompletion=false`，所以不进前台等待、不影响停止裁定。
- 三类登记（`kind` 即停止时的分发键）：
  - `child`：协调子任务（`executeCoordinatedChild`，登记在 `bindChild` 之后，归属协调器的任务 / 修订；返回 = `completed`，没能返回 / 起不来 = `failed`，被取消 = `cancelled`）和后台子任务（`task` 的 `run_in_background`，接手执行时登记，归属它自己的任务 / 修订——它可能比所属任务活得久）。`completed` 只表示子 Agent 返回了，详情里写明仍需主 Agent 复核。
  - `automation`：`SessionManager.send` 把计划任务 id / 名称交给 `AgentLoop.runScheduledTurn(…, String[]{id, title})`，在该回合真正开始的任务之下登记；回合成功 = `completed`，被用户停 = `cancelled`，其它 = `failed`。不带计划任务引用的调用（3 参数重载）不登记。
  - `browser:download`：`BrowserAction.download_status` 把账本传给 `BrowserSession.downloadStatus`，每次轮询把看到的每个下载登记 / 更新。浏览器报 `inProgress` → `waiting_external`（带已接收 / 总字节），报 `completed` 但还没核验 → `verifying`（**不记完成**；模型不核验就一直停着，重启后转 `unknown`），`canceled` → `cancelled`；核验通过才记 `completed` 并带上文件路径，核验不过记 `failed`。重新配置下载目录时，上一轮没记终态的记成 `unknown`。
- 一键停止（`AgentLoop.stopRuntimeJob` 按种类分发）：`child` → `stopSubAgent`（同时把它的账本记录标成已取消，与面板上 TaskState 行的停止入口口径一致）；`automation` → 账本记取消 + `interrupt()`；WP14 起会话线程在回合结束时把这次运行记成「已取消」（出口记录是被用户停止的），计划任务本身**不**暂停——停当前运行和停用计划任务是两件事（WP14 之前是转为暂停）；`browser:*` → 经 `BrowserActionTool.requestDownloadCancel` 发 `Browser.cancelDownload`（不占会话锁，面板线程可直接调）+ 账本记取消，回复里写明浏览器回报 `canceled` 之前不视为已停止；浏览器没连上时如实说明请求没送达。其它种类走原来的通用取消。
- 写账本的线程可能带着中断标志（协调器取消子任务时会中断子 Agent 线程，而账本落盘走可中断通道）：`finishBackgroundWork` 先 `Thread.interrupted()` 摘掉标志、写完原样恢复。
- 面板（`WorkspaceRuntimePane`）：账本行按种类标成「子任务 / 自动化 / 浏览器下载」；同一个子 Agent 已有 TaskState 行（信息更全、能 resume）时不再重复列账本行。
- 核对开发说明时的出入：子任务本来就能在该面板看到和停止（来自 TaskState），这次补的是账本登记（可审计的历史 / 取消记录）、与其它作业一致的停止入口，以及后台子任务这类原先不在账本里的工作。`WorkspaceRuntimePane.refresh` 里那行去重没有离线单测（需要 JavaFX 和 `SessionManager`），其余都有。
- 没有新的配置键，也没有回退键（开发说明未定义）：账本不可用时工作照常，只是面板里看不到。
- 回归：`UnifiedJobLedgerTest` 11 项（协调子任务登记 / 完成 / 从账本行停止 / 主任务停止、起不来的记失败、自动化回合登记 / 不带引用不登记 / 从账本行停止 / 自身失败记失败、浏览器与未知种类的停止、账本坏了不拦工作、带中断标志的线程写得进账本且不丢标志），`BackgroundChildAgentTest` 新增 3 项，`BrowserDownloadLedgerTest` 8 项（本地 MockWebServer 回放 CDP），`BrowserDownloadLedgerWiringTest` 2 项，`WorkspaceRuntimePaneRowsTest` 3 项。A/B 见 Phase 2 记录。代码与离线单测通过，面板观感待内网实机验收。

**团队成员：角色化工具集、worktree 隔离、权限冒泡（`TeammateRunner` / `TeamRole` / `TeamRoleTools`）**

- 原来所有团队成员（`dev-review` 的 coder、`doc-audit` 的 drafter 等）都只有 Read / Glob / Grep 和发消息：coder 没法改代码，drafter 没法产出文档。现在按成员名推断角色（`TeamRole.of`）：预设里的名字优先（coder → coder；drafter / formatter → office；reviewer / verifier / fact-checker / lead → reviewer），其余按名字里的**整词**匹配（coder / developer / dev / programmer / implementer / engineer → coder；doc / writer / author / report / excel / pdf 等 → office），认不出来一律按只读。
- `reviewer`：照旧只读。`coder`：Read / Glob / Grep + Write / Edit / MultiEdit / ApplyPatch + Git（只读）+ Bash + Build，全部包在 `TeamRoleTools.Gated` 里，口径沿用代码子任务的 `AgentToolPolicy(…, isolatedOutput=worktree, worktreeCommands=true)` + `WorktreeCommandPolicy`（联网 / 装包 / 改系统 / 后台进程 / git 写操作一律不行；Bash 不能带着回到主目录的路径）。`office`：Read / Glob / Grep + Write / Edit + Document + Excel，产物只能写进自己的输出目录 `.minion/teams/<team>/workers/<name>/out`。
- worktree 隔离：每个 coder 一个 `.minion/teams/<team>/worktrees/<name>`，从主仓库当前 HEAD 游离检出，已存在就沿用（成员换模型、运行时重建时也是沿用这一份；lead 合入之前它一直在，不会自动清理）。主目录不是 git 仓库 / 还没有提交 / 检出失败时 coder **退回只读**并在提示里说明原因和出路——后台成员不隔离就直接改主目录，出了事没人拦。检出失败会清掉半成品。coder 的回执里列出改动文件（绝对路径）和实际跑过的验证，由 lead 决定怎么合入（不自动合并）。
- 角色口径在**权限门禁之前**生效：`Gated.validateInput` 对口径外的调用返回带说明的失败（主循环的门禁前输入校验，不弹确认），执行层再兜一次底。过了 worktree 口径的 Bash 不再按“非只读”逐条确认（与子 Agent 同口径）。
- 权限冒泡：团队成员是整条 `AgentLoop`，工具在**线程池**里执行，子 Agent 那套线程上的非交互 / 冒泡作用域传不到工具线程（离线测试抓到的）。所以给 `ConfirmGate` 加了门上的标记 `setUnattended(来源, 可信根)`：这条循环无人值守，需要用户决定的操作（Build 的 test / build、高危插件工具、越界读写）带着 `团队成员:<team>/<name>/<role>` 冒泡到主界面（`SessionManager` 把主会话同一套 `IdeConfirmUi` 交给 `TeammateRunner`），没人能回答时问即拒。可信根是 worktree（coder）或项目目录（其余），它之下的读写不按敏感路径逐次询问。
- 与开发说明的出入：`coder` 的 Git 是只读（沿用现有 worktree 口径：提交会让逐文件合并验收对不上）；“权限冒泡”对 coder 实际触发的是 Build / 高危工具和越界访问，Bash 仍由 `WorktreeCommandPolicy` 先拦。
- 没有新的配置键，也没有回退键（开发说明未定义）。worktree 检出超时沿用 `agent.worktree.timeoutMs`。
- 回归：`TeammateRolesTest` 11 项（角色推断、coder 在隔离 worktree 里改文件并以相对路径读回、`git diff` 验证且主目录不动、reviewer 只读、coder 写主目录 / 提交 / 推送 / 联网 / 装包全被拒、office 只写输出目录、非 git 仓库时只读并说明、高危操作冒泡到主界面并带来源 / 被拒 / 无界面时照旧拒绝、worktree 跨消息复用、换模型重建运行时时沿用已有 worktree），`TeamRoleToolsTest` 4 项，`ConfirmGateBubbleTest` 新增 5 项（门上的无人值守标记）。A/B 见 Phase 2 记录。`SessionManager` 里那行界面接线没有离线单测；确认卡在主界面上的观感、真实模型按提示使用 worktree 的情况待内网实机验收。

**团队与协调器的边界（能力补齐 WP8，2026-12-14；出厂两个开关都是关的，这一包没有改任何默认值、没有新增配置键）**

- 注册面：`team.enabled`（出厂 `false`，离线预设里是 `true`）在主代码里只读一处——界面的 `ToolAssembler`，开着才给根会话注册 `TeamCreate` / `TeamDelete` / `SendMessage`（lead 身份）。无界面（`-p` / SDK）不注册团队工具。`agent.coordinatorMode`（出厂 `false`，离线预设里也是 `false`）只往尾部动态控制里加一段协调器分工提示；只认 `true`，没有「auto」——按文件数或子目标数自动协调的规则没有做，也不该被别的写法悄悄打开（`ConfigTest.coordinatorModeAcceptsOnlyTrue_ThereIsNoAuto`）。
- 结构化子 Agent 没有团队身份：给它装配工具表时角色是 `NONE`，只留一个 `SendMessage`，描述里就写明「当前执行上下文没有团队身份，这个工具在这里不能用」（以前和 lead 的描述一字不差，调用才报错），调用照样被拒；发件人来自运行时身份，不来自模型参数（`TeamBoundaryWiringTest`，真实的 `SessionManager.createSession` 装配）。
- 协调器分工段的最后一句跟着实际注册的工具面走：有 `SendMessage` 才写「用 SendMessage 带错误上下文续用同一 worker」，没有（出厂、无界面）就写「走 AgentControl：协调队列里的子任务（stepId）失败后，先核对副作用再 child_retry(stepId, attempt, sideEffectsChecked=true, note …)；已返回的普通子 Agent 用 child_continue(childId, note) 续跑；方向性错误先 child_cancel 取消，再重新派发」。以前不分场合一律写前一句（`CoordinatorPromptSurfaceTest`，真实的 `AgentLoop`；其中一项盯着提示词里点名的子任务动作必须真的在 `AgentControl` 的动作清单里）。
- 技能 fork 不拿团队邮箱工具（和 `skill` / `task` / `agentcontrol` 同一类）：fork 里拿到的是主 Agent 的 lead 身份，白名单里写了它就能以主 Agent 的名义发团队邮件（`SkillForkBoundaryTest`）。
- 评测报告多一列「子Agent token占比」（没有子 Agent 请求的用例写短横），「并行证据」一行末尾多一段子 Agent 的 token 合计与占比；`results.json` 的 `metrics` 多 `childRequests` / `childInputTokens` / `childOutputTokens` / `childTokenPercent`。用来观察小任务有没有被拆得过细；真实模型上的数要在内网跑（`EvalChildTokenReportTest`、`EvalObservabilityTest`）。

### W14 代码变更评审、会话级权限隔离、Bash 分析器、自动化任务

**会话级权限隔离（`ConfirmGate.forSession` / `RuleStore.sessionView` / `SessionManager.WorkspaceCtx.gateFor`）**

- 原来一个项目只有一扇 `ConfirmGate`，同项目的所有对话共用它的会话模式（`sessionModeOverride` / `sessionBypass` / 自动审批）、临时允许规则和切入的 worktree：在对话 A 里切 `/auto`、`/full`，对话 B 立刻也不再弹确认（开发说明点名的 W14 验收项）。
- 现在一扇门分两层。**项目门**（`new ConfirmGate(config, ui)`）持有全项目共享的东西：落盘规则库、工作区根、设置文件、确认界面、询问队列（同一时刻仍然只排一张确认卡）。**会话视图**（`forSession(sessionId)`）只带自己的运行时状态：会话模式、自动审批、临时允许规则、切入的 worktree。`SessionManager` 每个对话取一扇（`WorkspaceCtx.gateFor`，按会话号记住），工具登记表、`AgentLoop`、worktree 入口、内联 shell 检查、`!` 直执用的都是这一扇；子 Agent 沿用主循环那扇。对话删除时一并丢掉。
- 规则库同样分两层（`RuleStore.sessionView()`）：视图自己的表只放本会话的临时规则（“本会话允许”、宿主 `permissionUpdates`），查询先看自己再落到项目规则库；“允许并写规则”落盘后重建的是项目规则库，全项目（包括之后新建的对话）马上看得到，视图用 `follow` 跟着换上级。`managedOnly` 声明视图沿用上级——策略只认自己时，临时规则同样失效。**企业策略文件在、却读不了时规则库进入受限模式**（`RuleStore.restricted()`，2026-12-17 审计；以前按空来源处理，企业写下的 deny 就这样没了）：这一份整份不生效、别的来源的规则不认、会落到「询问」的一律拒绝、`bypass` / `acceptEdits` 不起作用，只读工具照旧；修好策略文件即恢复。用户 / 项目 / 本地的 settings.json 损坏时仍按空来源处理（少掉的放行规则只会让人多确认一次）。
- 对话权限的记忆方式随之变化（**行为变化**）：`/auto` `/full` `/default` 只改当前对话，这个选择记在会话上（`Session.conversationPermission`，随会话落盘；旧快照为 null = 还没有自己的记录，按项目默认值）。workspace.json 里的项目级选择仍然保存，含义变成“之后在本项目新建对话的起点”。反馈文案已改。
- 单独构造、不建视图的门（无界面模式、团队成员、原有测试）两层合一，行为与以前一致。
- 没有新的配置键，也没有回退键（开发说明未定义）。
- 回归：`ConfirmGateSessionIsolationTest` 10 项（并发下会话 A `/full` / `/auto` 不影响 B 弹确认、本会话允许不外泄、宿主会话规则不外泄、落盘规则全项目共享、切入的 worktree 不外泄、确认卡仍一次一张、工作区根共享、视图与会话号），`RuleStoreSessionViewTest` 5 项，`SessionManagerCommandControlsTest` 新增 3 项（同项目两个对话各改各的、重启后各回各的级别、走真实回合的端到端：切了 `/full` 的对话高危命令与越界读放行，默认级别的对话被拦）。A/B 见 Phase 2 记录。主界面权限下拉在不同对话间切换时的显示待内网实机验收。

**Bash 分析器纠偏（`BashCommandAnalyzer.GitDiffValidator` / `AwkValidator`）**

- git：以前只看第 2 个 token，`git -C sub status`、`git --no-pager diff`、`git --literal-pathspecs diff -- a.txt` 都因为“-C 不是只读子命令”被判成写操作，白白弹确认（开发说明点名的 W14 验收项）。现在 `GitDiffValidator.subcommandStart` 先跳过全局选项再定位子命令：`-C <dir>`（可紧贴）、`--git-dir` / `--work-tree`（带值，可用 = 或空格）、`--no-pager` / `-P`、`--literal-pathspecs`、`--no-optional-locks`、`--no-replace-objects`。其余全局选项一律不跳——`-c` 能注入配置（`git -c alias.status='!…' status` 会执行任意命令）、`--exec-path` 能改写程序查找路径、`-p` 会起分页器——后面跟着 status 也按写操作处理。联网类子命令的理由现在说的是真正的子命令（`git -C sub push` → “git 联网子命令: push”）。顺带：`git diff -- a.txt` 的路径分隔符 `--` 以前被当成未知 flag，现在放行。
- worktree 子任务的自测口径（`WorktreeCommandPolicy`）比分析器更严：它自己还有一层 git 解析，`--git-dir` / `--work-tree` 分析器放行、它不放行（子任务不能换仓库），`-C` 的目录爬回主目录的由路径检查拦。W14 起 `git -C . status` 在子任务里也能用了。
- awk：以前只要首词是 awk 就算只读，`awk -f evil.awk file`（程序来自文件、内容没看过）零确认。新增 `AwkValidator`：拦程序来自文件（`-f` / `--file`、`-E` / `--exec`、`-i` / `--include`）、程序里执行命令或读管道（`system`、`getline`）、程序里的输出重定向和管道（只盯 `print` / `printf` 语句，到 `;` 或 `}` 为止，里面的 `>`、`|`、`/` 都拦——`/` 可能是正则字面量、能藏住分号；换行不结束 print 语句）、gawk 的 `@`（`@include` / `@load` / 间接调用函数），以及不在白名单里的选项（fail-closed；选项按 gawk 的 GNU getopt 口径，程序后面长得像选项的也按选项对待）。`print` 语句之外的 `>` 是比较运算（`NR > 1`），`||` 是逻辑或，照常放行。注意分析器原有的保守口径不变：命令里只要出现 `>`（引号里的也算）、`$`、`{ }` 就不是只读——所以真正能算只读的 awk 只有 `awk 'NR==2' f` 这一类；验证器是加在它下面的又一道闸。
- 与开发说明的出入：没有。没有新的配置键，也没有回退键。
- 回归：新增 `BashCommandAnalyzerTest` 14 项（全局选项后的只读 git 放行、写操作与联网子命令照样拦、能注入配置的选项不放行、理由说的是真子命令、`awk -f` 家族拦截并核对理由、普通过滤放行、白名单外的选项拦截、验证器只看程序不看数据文件、写文件 / 管道 / 执行命令的识别、print 语句带不带空格都认得、换行续行的 print 重定向、参数拆分的引号规则）。`WorktreeCommandPolicyTest` 随新口径更新了两条断言，并修正了一条 W13 遗留的旧断言（`Skill` 自 W13 起对隔离子任务可见，当时没有同步更新这条测试，也没被回归过滤到）。A/B 见 Phase 2 记录。

**自动化任务实用化（`CronExpr` / `LocalJobs` / `AutomationGrants` / `AutomationCenter` / `CronTool`）**

- 标准 Cron：新增 `CronExpr`，5 字段「分 时 日 月 周」，支持 `*` `,` `-` `/`、月份与星期的英文缩写、跨零点的区间（`22-2`）、星期 0 和 7 都是周日；日 和 周都写了按标准口径「任意一个命中就触发」；L / W / `#` / `?` 写了一律报错，不猜。`LocalJobs.Job` 多一种 `kind=cron`（`cron` 字段存时间表），到点才触发，程序关着时错过的不补。`CronTool` 的 `add` 可以带 `cron`，照样默认停用、要用户在工作台启用；等不到触发日期的时间表（如 `0 0 30 2 *`）直接拒绝。
- 顺带修掉一个调度缺陷（`LocalJobs.firstFire`）：启用任务或程序启动的那一刻如果正好落在触发的那一分钟里（9 点整启用 `0 9 * * *`），以前把「下一次」算到了明天，当天这一次白等。现在落在触发分钟里的算这一分钟，迟到一个 tick 照样跑；过了那一分钟才来的照旧不补。
- 递归监听：`kind=file` 多了 `watchDepth`（1–10；默认 1 = 只看第一层，与原行为一致）。各层加起来最多 2000 个文件，超了不让存（每 10 秒要扫一遍，不能让一个大目录拖慢时钟）；符号链接一律当越界。防抖（稳定 30 秒）不变。
- 扩展授权（`AutomationGrants`，三类：`db.readonly` / `intranet.search` / `deliver.docs`）：
  - 来路只有一条：用户在「自动化」窗口里逐项勾选，并在确认卡上点过“允许”。账本层只认带确认标记的保存（`saveJob(…, grantsConfirmed=true)`）；模型经 `CronTool` 建任务时带不了 `grants` / `deliverDir`（明确报错），整表导入也拒收。
  - 创建期一张清单卡（`confirmWith`）：先拿每类授权对应的真实工具（`Database` / `SiteSearch` / `Document`）把权限策略过一遍，只看不弹卡——只读 / 计划模式的对话、deny 规则、敏感路径直接把授权挡回去；没被拒绝的才出一张卡，把授了什么、交付目录在哪、允许之后意味着什么列清楚。卡在确认门里的工具名是 `AutomationGrant`，所以在卡上点“允许并写规则”只影响以后的授权卡，不会顺手放行交互对话里的 `Document` / `Database`。整项目 / 本对话已是免确认模式的，照确认门的口径不出卡。
  - 运行期两道闸各认一次，只对「比只读多出来的那几类调用」放行：执行守卫（`scheduledGrant`）决定计划回合里能不能执行，确认门（`setScheduledGrant`）决定要不要问用户；deny 规则仍然压过授权。授权只在代表这项任务执行的那一回合里有效，回合结束两边都清掉，开下一回合不会跟过来。
  - 范围严格限定：“只读数据库查询”只认 `Database` 的 drivers / status / schema / query（`execute` 改数据、`export` 往工作区落文件，都不在内）；“内网站点检索”只认 `SiteSearch` 的 search / status（`refresh` 要出去抓站，不在内）；“写交付目录”只认 `Document` / `Excel` / `OfflineDraft` 里**带产出路径且落在交付目录里**的调用（`outputPath` / `exportPath`，相对路径按项目根解析，`..` 绕出去的不算）。别的工具（`Write`、`Edit`、`Bash`……）不因为授权放行。
  - 交付目录必须已经存在、在项目之内（`Document` 工具本来也拒绝写工作区之外）。启用后目录被删了，任务暂停等人处理，不派发。
- 顺带修掉一个老问题（`AgentLoop` 里计划回合的工具调用）：以前确认门排在执行守卫前面，计划回合里模型调用一个反正会被只读限制拦下的动作时，会先弹确认卡——批了也不执行，无人值守时整个回合挂在卡上。现在先用守卫判一次，反正会被拦的直接把拦截原因告诉模型，让它换成授权范围内的做法。
- 「自动化」窗口：触发方式多一项「按 Cron 时间表」（输入框下面实时显示下一次触发时间或哪里写错了）；监听多一项深度；多一组扩展授权勾选与交付目录。带扩展授权的任务保存时流程是：编辑框先关掉校验通过的内容 → 自动化窗口收起来（确认卡在主窗口里，而本窗口永远盖在主窗口上面）→ 主窗口出一张确认卡 → 用户点了，窗口回来并保存（或说明没保存）。只改提示词、授权和交付目录没动的，不再确认第二遍。启用前的确认文案会列出授了什么。项目下拉里默认工作空间显示为「默认项目」（与侧栏一致），选项里存的仍是内部名。
- 与开发说明的出入：① 开发说明写“输出到指定交付目录”，没有限定位置；这里限定为项目之内（理由见上）。② “只读数据库查询”不含 `export`。③ 监听深度上限 10、文件数上限 2000 是开发说明没写的保护值。
- 没有新的配置键，也没有回退键（开发说明 §7 的两个新键都不在这里）。
- 回归：`CronExprTest` 7 项，`LocalJobsTest` 13 项（标准 Cron 到点触发 / 不补跑 / 不重复 / 不重叠、启用落在触发分钟里、等不到的时间表暂停、坏时间表拒存、授权必须经用户确认、授权随账本落盘、递归监听与防抖、深度上下限、文件数上限、交付目录消失后暂停、**授权交付目录写日报的端到端**：走真实计划回合，交付目录里的写成了、目录外的那次没执行且不弹卡、回合结束后授权失效；符号链接那条在本机没有建链接的权限时跳过），`AutomationGrantsTest` 9 项，`ScheduledGrantTest` 3 项，`AutomationCenterTest` 6 项，`CronToolTest` 新增 3 项。A/B 见 Phase 2 记录。「自动化」窗口编辑框与确认卡收起 / 回来的过程、真实托盘上的点击、真实模型按授权写日报的效果，待内网实机验收。

**自动化调度状态机与运行台账（WP14：`AutomationRun` / `AutomationRetry` / `AutomationScheduler` / `AutomationText`）**

- `LocalJobs` 同时是运行台账：`Job` 多了 `definitionVersion / nextFireAt / retryAt / activeRunId / timeZone / runs`，和定义存在同一份 `jobs.json` 的同一次原子写里（没有两个文件的事务问题）。文件仍是顶层数组、新字段都是加出来的，旧版本照样读得进来；旧格式的文件在第一次被改写之前原样留一份 `jobs.json.pre-automation.bak`，留不下来就不改写。校验不过的文件照旧抛错、不覆盖。
- 状态机：`claimDue`（原子比对「已启用 + 没有进行中的运行 + 到点」→ 写 claimed 和运行记录 → 才把任务交给宿主）→ `dispatchAccepted`（宿主接下了）→ `runStarted`（真正开始执行）→ `onRunFinished`（显式结算：completed / failed / cancelled / unknown）；`dispatchRejected` 按分类处理：`transient_dispatch` 进 `retry_wait`（`retryDue` 到点重新认领、`attempt` 加一，重试期间时间表绕不过去），`permanent_definition` 立刻失败并停用；`cancel(runId, ownerEpoch)` 只取消那一条运行；`claimManual` 是用户的「立即运行」，有自己的 runId、不动 `lastRun` 和下一次触发。回执幂等：重复的、别的实例（`ownerEpoch` 对不上）的、任务已删除的回执不认也不写盘；已经取消的不会被迟到的完成盖掉。
- 单一所有者：账本上有 `ownership(BooleanSupplier)`，调度器用账本目录里的文件锁驱动它；锁不在自己手里时账本只读（不认领、不改，回执和心跳也不写），旁观者每 10 秒把磁盘上的变化读进来（`refresh`，不改盘、不对账）给界面看；刚拿到锁的进程先 `reload()` 再调度。
- 时间：间隔任务以第一次排程那一刻为锚点按整数倍往后数（不随运行耗时漂移；和以前一样不跨重启）；Cron 可以带 `timeZone`（空 = 系统时区，不进授权封条）；到点之后 `automation.misfireGraceSeconds`（默认 300 秒）内没派出去照常派，超过记一次 `skipped`（原因 `misfire`）并推进到下一个整数倍，不补跑、不连发。内存里的排程（`next`）和盘上的 `nextFireAt` 在同一次落盘里一起改，写不成盘就一起退回原处——下一次照常到点，不因为一次写盘失败漏掉。
- 崩溃对账（打开账本时）：没交给执行的运行记 `skipped`、定义不动；跑着的记 `unknown`、定义暂停等人工检查（不自动重放，只读任务也一样）；属于旧定义版本的只进历史。心跳由每 10 秒的兜底轮询写，最多 30 秒落一次盘；没有「认领超时回收」，长任务不会被误收回。
- 结算口径：完成的回到等待触发；执行失败暂停（「上次运行未完成，需人工处理」）；用户停止（自动化窗口的「停止当前运行」、对话自己的停止按钮、运行面板的停止入口）都记 `cancelled`，定义不停用；停用定义时还没派出去的重试一并取消。
- 界面：「自动化」窗口的详情多了下一次触发 / 当前运行 / 最近运行，多三个按钮（立即运行 / 停止当前运行 / 查看结果）；新建、编辑、启用、暂停、删除之后唤醒调度器，不等下一拍。`Cron` 工具多了 `status` / `history` / `cancel`（高风险），`runNow` 一律回 `run_now_user_only`，没装配调度器的运行面回 `scheduler_unavailable`。无界面两个运行面没有 `Cron`、不装配调度器（工具面没变）。
- 配置：`automation.misfireGraceSeconds`（300）、`automation.retry.baseSeconds`（30）、`automation.retry.maxSeconds`（900）、`automation.retry.maxAttempts`（5）、`automation.historyPerJob`（20），都是数值、不是开关。
- 没有做的（见实施记录第十七节「不一致」）：带 `schemaVersion` 的独立状态文件、`anchorAt` 落盘、`maxRuns / recurring`、SDK keep_alive 和 CLI `-p` 的调度、两个进程同时改同一份账本的乐观并发校验。

**通知点击聚焦（`Notifier.Sender.send(…, onClick)` / `SessionManager.focusFromNotification`）**

- 发送通道接口加了一个带点击动作的 `send(title, message, onClick)`（默认实现忽略点击，老的发送器与声音通道不用改）。托盘通道把点击动作记下来，Windows 上点气泡触发的 `TrayIcon` 动作转到 JavaFX 线程上执行它；通道不可用降级为声音时，点击动作不会落到别的通道上去执行。
- 任务结束的通知带上“回到这个对话”的动作：`SessionManager.focusFromNotification` 打开发通知的那个对话（跨项目也行），再回调 `Listener.onNotificationClicked`；主窗口收到后把自己还原并提到前面。对话已经删了的晚到通知什么都不做。
- 没有新的配置键，也没有回退键。
- 回归：`NotifierTest` 新增 3 项（点击动作原样交给发送通道、发的时候不执行、老的发送器照常发送、降级为声音不执行点击），`SessionManagerNotificationFocusTest` 4 项（点了通知切到那个对话再通知界面、已删除对话的晚到通知、真接线：任务结束通知带着点击动作、带授权的任务提示词里写明授了什么）。真实托盘上的点击与主窗口提前待内网实机验收。

**Diff 审阅升级（`LineDiff.Hunk` / `HunkRevert` / `UnifiedDiffView` / `WorkspaceChangesPane` / `BlockNodeFactory`）**

- 右侧栏「Git 变更」页（`WorkspaceChangesPane`）的下半截以前是一个只读文本框，装着 `git diff` 的原始输出：没有颜色，长了只能在文字里翻。现在换成 `UnifiedDiffView`（T08 的统一对照视图）：旧行号 / 新行号 / 标记 / 文本，删除行红底、新增行绿底、行内变化提亮，长的未改动段落默认折叠、一键展开；视图撑满可用高度（`fillHeight`），行数再多在视图内部滚动。二进制文件、超过 2 MB 的文件、读不了的文件只显示一句说明；与提交没有文本差异时也说明一句（改动只在暂存区，或只是换行符 / 权限变了）。
- 文件列表多了两种筛选：关键字（路径里包含，不分大小写）和分类下拉（全部 / 未暂存改动 / 已暂存 / 未跟踪 / 删除或重命名）。为了分得清「已暂存」和「未暂存」，状态码现在原样保留两位（`Change.raw`：第一列是暂存区、第二列是工作区，如 `MM`、`R `、`??`）；以前存的是去掉空格后的一个字母。工具条多了「复制差异」（`toPlainText`：标记、旧 / 新行号、内容，折叠行写成「… 省略 N 行未改动 …」）。
- 对照的两侧改成直接读两份文件：工作区这一份，和最近一次提交里的那一份（`git --literal-pathspecs show HEAD:<路径>`）。以前取的是 `git diff` 的输出（工作区对暂存区），已经 `git add` 的那部分改动看不到。内容一律按 UTF-8 解码（严格校验，失败退到 GBK；`TextFiles.decode`），不跟随平台字符集。未跟踪的新文件没有已提交版本（`head=null`），对照显示为整篇新增。
- 块级回滚（开发说明点名的 W14 验收项）：对照里每个**完整列出**的变更块，第一行末尾有一个「回滚此块」的小链接（`UnifiedDiffView.setHunkAction`）。被 3000 行对照上限截断的那一段只看到块的一部分，不给操作。点了先弹确认（写明换回几行），然后在后台线程里：
  - `LineDiff.of` 顺带给出变更块列表（`Result.hunks`：每块在旧 / 新两侧的起点与行数，0 起、半开区间）；
  - `HunkRevert.revert(现文件, 已提交版本, 块)` 按字节把已提交版本里对应的那几行放回去，替换现文件里对应的那几行，文件里其它改动不动；换回的行跟随现文件的换行符（LF / CRLF），块的位置与文件对不上就报错不写；
  - 动手前后各核对一次：现文件与已提交版本都要与对照时读到的一致（`workingSeen` / `headSeen`），中间被别的程序改过就拒绝并提示刷新；留底之后、写入之前再读一遍，又变了也不写。留底与写入沿用整文件还原的那套（`.minion/restore-backup`、`AtomicFiles`）；
  - 只有提交里有、工作区里也是普通文件、状态码里没有 `?` 的才给块操作——未跟踪的新文件没有可回滚的版本，删掉的文件没有行可点；
  - 回滚成功后重新读文件列表并选回同一个文件（文件可能与提交一致了，条目要消失）。
- 整文件还原（「还原所选」）不变：`git --literal-pathspecs checkout HEAD -- <路径>`，先留底。
- 代码卡行号栏（`BlockNodeFactory`）：聊天里的代码块卡片头部多了「行号」开关；点了正文变成一行一个容器、左侧带行号，开关变成「隐藏行号」。选择只记在这次程序运行期间（不落盘），之后新建的卡跟着走。**默认不带行号**（开发说明写的是“可选”）。超过 2000 行的卡排不了行号（一行一个容器太慢），开关置灰并说明原因；带行号时语法高亮保留，空行用一个空格占位。
- 与开发说明的出入：① 开发说明写“块级回滚（`git apply -R` 思路）”；这里没有起 `git apply`，而是按字节在内存里反向套用——不依赖索引状态、不产生 `.rej`、CRLF 文件不会混出一半 LF。② 换回的行跟随文件换行符、2 MB 对照上限、3000 行对照上限、2000 行行号上限是开发说明没写的保护值。③ 没有新的配置键，也没有回退键。
- 回归：`LineDiffHunksTest` 6 项，`HunkRevertTest` 7 项，`UnifiedDiffViewFxTest` 新增 4 项，`WorkspaceChangesPaneTest` 新增 8 项（关键字与分类筛选、原始状态码、对照的是提交而不是暂存区、真实 Git 仓库上回滚一块而其余改动保留、对照之后文件变过则拒绝、CRLF 文件、内容按 UTF-8 解码、未跟踪 / 二进制 / 超大文件），`BlockNodeFactoryTest` 新增 2 项。A/B 见 Phase 2 记录。面板在右侧栏里的实际观感、块链接在真实主题下的样子、确认框的流程，待内网实机验收。

### W15 代码库检索增强与 `LspTool` 协议缺陷修复

**`CodeIndexTool`：编码探测、目录校验继承、单文件符号缓存（连同 `RepoMap`）**

- 开发说明的证据核实属实：`CodeIndexTool` 确实写死 `new String(data, UTF_8)`；每个条目（目录和文件）都走一遍 `allowed()`，里面是 `PathsGuard.inside` 的两次 `toRealPath`。
- 编码：源文件不再一律按 UTF-8 解。带 BOM 的 UTF-16（LE / BE）就地认出来；其余交给 `TextFiles.decode`（UTF-8 严格解码，失败退到 GBK——Windows 记事本 ANSI 保存的内网老代码）。两种编码都解不了的（Latin-1 存的源码之类）按以前的办法硬解（`TextFiles` 在这种字节上会抛异常，一个文件就能把整次扫描带崩）。带 NUL 字节的仍当二进制跳过（UTF-16 里的 NUL 不算），UTF-16 写坏了的也不进。行号、列号、片段按解码后的文字算，`sha256` 仍按文件的原始字节算。同一工具的 `map` 动作（`RepoMap`）原来另有一步写死的 UTF-8，一并换成同一个 `CodeIndexTool.decode`。
- 与开发说明的出入：说明写“复用 `TextFiles` 编码自动探测（UTF-8 / GBK / UTF-16）”，`TextFiles` 实际只探测 UTF-8 / GBK。UTF-16（带 BOM）是在 `CodeIndexTool` 里补的，没有改 `TextFiles`——它被 Read / Edit / Write 共用，改它等于改这些工具的读写口径。不带 BOM 的 UTF-16 认不出来（按二进制跳过）。
- 目录级路径校验：一次扫描里每个目录只在进入时（`preVisitDirectory`）完整校验一次——真实路径在工作区内、不是符号链接、从锚点到它没有一段在跳过名单里；目录下的文件继承这个结论，自己只看是不是普通文件、是不是符号链接、名字在不在跳过名单里。`walkFileTree` 不跟符号链接，父目录校验过之后子条目的真实路径跑不出工作区。单独选中的文件（扫描起点就是它）没有父目录可继承，照旧走完整校验。**目录的结论不跨调用记**：一次扫描里每个目录本来只进一次，要省的是每个文件那两次 `toRealPath`；而目录在两次调用之间被换成符号链接的风险不值得冒。`RepoMap` 原来就是这个做法，现在两边一致。
- 单文件符号缓存（内存 LRU，不落盘；每个工具实例一份，最多 256 个文件、400 万字符）：缓存的是“分析结果”——原文、摘要、掩码后认出来的全部标识符以及哪些是定义。每次调用照样把文件读完（字节预算、二进制判断、摘要都要它），路径 + mtime + size + **内容摘要**都对得上才复用，省掉的只是掩码和几遍正则。符号过滤、结果条数上限、取消仍按每次调用的参数做，`symbols` / `references` / `impact` 共用同一份分析。
- 与开发说明的出入：说明写“基于 mtime+size”；这里在 mtime + size 之外还比内容摘要。只看 mtime + size，“同尺寸同 mtime 的改写”会拿到旧结果，而“不拿到旧结果”是类注释和现有单测（`noStaleCacheEvenSameSizeAndMtimeThenDelete`）明确保证的性质。
- `RepoMap` 榜单的口径没动：只收被引用过的名字，符号榜另要求 3 个字符以上——两个字的中文标识符（订单、用户）进不了符号榜，文件的 `top` 里可以有。已记入待完善清单。

**`LspTool`：按 LSP 3.17 修协议（`lsp.enabled` 仍默认 `false`）**

- 开发说明的证据核实属实：`textDocument` 传成了字符串；注释写着 `didOpen`，代码里从来没发过；`incomingCalls` 把文件 uri 当 `item` 直接发第二段；响应循环不认 `id`，来一个带 `result` 的就算数。
- 请求结构：`textDocument` 是 `{"uri": …}`；行 / 列由 1-based 换成 0-based；`workspace/symbol` 只带 `query`；相对路径的 `filePath` 按工作区解析（以前按进程的当前目录，界面里那不是工作区）。
- 文档同步：查一个文件之前先 `textDocument/didOpen`（带 `languageId`、版本、全文——LSP 规定打开的文档以客户端发来的全文为准，服务端不去读磁盘）；同一会话里同一文件只打开一次；之后磁盘上的内容变了就发 `textDocument/didChange`（全文同步，版本号加一），没变什么都不发。全文按 `TextFiles` 的探测解码。`workspace/symbol` 不需要打开文档。
- 调用层级：两段协议。先 `textDocument/prepareCallHierarchy` 在这个位置上取符号条目，再拿条目去问 `callHierarchy/incomingCalls` 或 `callHierarchy/outgoingCalls`。返回 `{"symbols": [...], "calls": [...]}`；一个位置上有多个条目（重载）时最多逐个查 8 个；位置上没有符号时直接说明，不发第二段。
- 响应匹配：按 `id` 精确匹配。上一回超时之后才到的迟到答复、根本没发过的编号，一律丢掉。`result: null` 是合法答复（这个位置上没有定义），以前被当成超时。输出统一包成 `{"result": …}`，值为 null 的成员照样打印（Gson 默认会把它丢掉）。服务端反过来发的请求（带 `id` 又带 `method`）按 JSON-RPC 必须答：`workspace/configuration` 按它的 items 逐项答 null，进度条创建答 null，别的一律答“方法不支持”——以前当通知丢掉，服务端会卡在那里等。
- 能力：记下 `initialize` 应答里的 `capabilities`，没声明的能力不发对应请求（LSP：缺省就是不支持），直接说明缺哪一项，server 不受影响。`initialize` 多带 `clientInfo`、`workspaceFolders` 和真实的父进程号（以前写 0；服务端拿它盯着父进程，父进程没了自己退出）。握手本身也是带编号的请求。
- 失败的分级（**行为变化**）：服务端对某一次请求回错误对象，只是这一次请求失败，server 接着用——以前任何异常都把 server 在本会话里禁用。输出断了（进程没了）报“关闭了输出”，不再报成“超时”，并且本会话里不再重新拉起（以前下一次调用又拉起一个，起来就死的话每次白等一轮超时）；握手失败时把已经起来的进程收掉（以前留在那儿）。
- 启动命令：按空白拆，双引号里的算一个（`"C:\Program Files\…\jdtls.bat" -data "D:\ws data" --stdio`）；引号里只有 `\"` 是一个双引号，反斜线是路径的一部分。不带引号的命令拆法与以前一样，已批准的信任指纹不变；带引号的配置以前根本起不来，现在能用了（指纹按拆开后的程序和参数算）。
- 收尾：`shutdown()` 按 LSP 的顺序——`shutdown` 请求 → `exit` 通知，服务端自己退出；两段等待各限 1 秒，不配合就强杀。`shutdown()` 已接线到会话关闭（`SessionLifecycle`，2026-12-10 审计 P1 #30：以前全库没人调它，每装载一个会话就多留一个 server 进程）；进程另挂在 Job Object 里，Minion 被杀掉时整棵树跟着收。
- 默认关：`Config.lspEnabled()` 缺省 `false`，离线预设 `replica-offline.properties` 里写明 `lsp.enabled=false`，`ToolAssembler` 只在开关打开且配了 server 时才登记这个工具。没有新的配置键，也没有回退键。
- 回归：`CodeIndexToolTest` 新增 7 项（GBK 的 Java / Python 文件、带 BOM 的 UTF-16、两种编码都解不了的文件不打断扫描、没变的文件复用而变了的重新分析、缓存的文件数与字符数上限、淘汰的是最久没用的、目录只校验一次而文件继承），`RepoMapTest` 新增 2 项；新增 `LspToolProtocolTest` 14 项，配一个只用 JDK 的本地 Mock stdio server（`MockLspServer`，子进程）：它把收到的每一帧记进 trace 文件，答复每个请求之前先插乱序通知、一条编号对不上的响应、别的文件的诊断；用例对着 trace 核对 `initialize → initialized → didOpen → definition / references / callHierarchy` 的报文，以及空结果、错误答复、服务端反向请求、`didChange`、服务端中途死掉、收尾顺序、相对路径、带引号的命令、默认关。A/B 见 Phase 2 记录。`jdtls` / `pyright` 在内网 Win7 上的真实往返待实机验收。

**`LspTool` 在真实语言服务器上的核对（能力补齐 WP9，2026-12-14；`lsp.enabled` 仍默认 `false`，没有新增配置键）**

- 实跑的是哪一种：开发机（Win11 + Zulu 8u514）上 VS Code 1.148.0 自带的 CSS / HTML 语言服务器（`vscode-languageserver-node` 一系，node v24.9.0 启动，本机、不联网），中间夹一个只记帧的 stdio 代理。**`jdtls` / Pyright 没有跑过，内网 Win7 没有测**；怎么做见《2026-12-14-LSP真实服务器验收.md》。
- 走通的：握手 → `didOpen` → hover / 定义 / 引用 / 文档符号；磁盘改过之后的 `didChange` 全文同步（新加的符号出现在下一次结果里）；收尾（`exit` 之后 40 毫秒左右进程自己结束，没有残留）。路径和内容都带中文。首次调用含启动进程（CSS 约 0.4 秒、HTML 约 0.8–1 秒），之后 2–9 毫秒。这两个服务器不反过来发请求、通知很少；不支持的能力（工作区符号、实现、调用层级）按 capabilities 直接报「没有提供」。
- 对着真实服务器改掉的四样（都只在 `lsp.enabled=true` 时生效）：
  1. 文档 URI 按 RFC 3986 编码。JDK 8 在 Windows 上 `Path.toUri()` 不转义非 ASCII 字符，中文路径原样留在 URI 里发出去（这两个服务器能容忍，严格的实现不保证）；现在自己编一遍，ASCII 路径编出来和 `toUri()` 一样。`rootUri`、`workspaceFolders` 同。
  2. 给模型看的结果里，位置换成和入参一致的 1-based。以前入参是 1-based、结果里却是服务端原样的 0-based，模型拿着行号去读文件会差一行。文件 URI 旁边加一份解码后的 `path`（非文件的 URI，如 `jdt://`，不加）；结构其余原样。
  3. 请求超时放弃之后发 `$/cancelRequest`（`shutdown` 例外，LSP 规定它不受取消影响）。守规矩的服务端对被取消的请求回的错误答复，按编号当迟到的旧答复丢掉。
  4. 启动失败（命令起不来、握手超时）记下原因，本会话里不再重试，以后每次调用都说「启动失败，本会话里不再重试: 原因」。以前只对「中途断掉」是这样，握手失败的每一次调用都重新拉起一个、白等一轮握手超时。stderr 的那一段仍然只进诊断日志，不进模型上下文。
- 没有做的：自动诊断（LSP 的 `publishDiagnostics` 仍只进被动缓存、没有消费方；编辑后自动给模型的是离线的 `SyntaxDiagnostics`，不是 LSP）、`typeDefinition` / `rename` / 格式化、插件声明的 LSP server（登记为不支持）、读帧队列的上限（无界；真实服务器上通知很少，内网实测如果发现两次查询之间狂发通知再加）。
- 测试：新增 `LspToolRealServerFindingsTest` 8 项（Mock 子进程加一个不起进程的纯函数用例；`MockLspServer` 多了 `silent-init` / `late-answer` / `echo-uri` 三种模式、「收到 `$/cancelRequest` 后回 RequestCancelled」的应答和「每起一个进程记一行」的启动计数），既有 4 个测试类没有改。

## 内网效能升级 Phase 3（2026-12-08）

开发文档同上；逐项记录：`superpowers/specs/2026-12-08-内网效能升级与统一插件平台-Phase3-record.md`。这一阶段的三项都只在本机做过：真实模型提炼出来的候选记忆质量、回放器在内网机器上的观感，待内网实机验收。收口时另补了两处：`/config` 的开关总表收进这一轮开发说明第 7 节的 9 个开关（`dbd003c`，只影响展示与来源追溯）；「诊断」页的四张表不再响应表头排序（`7261714`）。

### W16 AutoDream 长期记忆与 `MemoryRecall` 精排

**读近期会话、提炼候选记忆（`AutoDreamExtractor`，接在 `MemoryConsolidator` 的三重门之后）**

- 开发说明的证据核实属实：`MemoryConsolidator.consolidate()` 只重算 `MEMORY.md`，会话快照只在「会话门」里按修改时间数了个数，内容从来没读过；`MemoryRecall.select` 在主代码里零调用（一直没有调用方，2026-12-17 能力补齐 WP10 已删除；见下面「精排」一段）。
- 触发：对话停下来 5 分钟后试一次（`SessionManager.notifyRunningChanged` 的空闲点 → `scheduleDream`，同一个工作空间 5 分钟内只排一次）；每小时那次检查也走同一条路。**原有的三重门原样保留**——距上次整理 ≥ `memory.dream.minHours`（默认 24h）、上次整理之后结束的会话 ≥ 5 个、进程锁——所以默认配置下一天最多整理一次，挑第一个空闲点做，不是每个对话结束都整理。
- 与开发说明的出入：说明写「会话结束且满足空闲窗口 / 消息门槛时」异步提炼，没提这三道门。它们是 v2.4 就有的成本控制，去掉等于每结束一个对话就发一次侧路请求，所以留着；「消息门槛」落在每个会话上（真实用户消息 ≥ 4 条的才读）。
- 线程：带模型的整理在单独的守护线程上跑（`MemoryConsolidator.dreamAsync`，同名项目同时只跑一个）。`SessionManager` 的调度器是单线程的，每 10 秒还要在上面跑定时任务，读会话加模型调用可能要几分钟，不能占它。没有可用模型时仍走原来的同步入口，只重建索引。
- 模型：取对话的审查角色（`LlmClient.forRole(RoleRoutedLlmClient.REVIEW)`，配了轻量审查模型就走它，没配就是主模型）；每次检查取任意一个还活着的对话的。走 `SideQuery`，失败、被中断都不抛异常，这一次什么都不写。
- 读什么：上次整理之后有新内容的会话快照，按最近修改取前 6 个，**不读触发整理的那个对话**。每个会话压成一段有界的摘要（压缩摘要 ≤ 700 字、最近 8 条用户消息每条 ≤ 240 字、最后一条回复 ≤ 300 字），先过 `SecretRedactor`。只读快照，不写会话。
- 候选要过硬校验才落库：类型在项目记忆允许的范围里、6–400 字、置信度 ≥ 0.75，并且**必须带一段能在摘要里原样找到的摘录**（去掉标点和空白后比对）。摘录找不到的不认——这是防模型凭空编的闸门，也顺带定了来源：摘录在哪个会话里找到，来源就标那个会话。摘录在哪一段找到，还记下它出自谁（用户说的 `real_user` / 最后的回复 `assistant`，`Candidate.evidenceOrigin`；能力补齐 WP5 之前是把这几段拼成一个字符串再找的，只分得出会话、分不出是谁说的）。
- 去重与合并（落库前对照已有条目）：同文或意思相近的，已有条目核验过或是普通条目就不重复写；已有的是待核验候选就并进去（置信度取高者、来源里补上「另见会话 X」）。模型标了 `refines` / `conflicts` 的，另立一条待核验候选，用 `Details.supersedes` / `Details.conflicts` 指向它针对的那条——**不替用户裁决矛盾**：新的那条没核验之前，旧条目照常可召回；核验之后才按仓库原有的替代 / 冲突规则处理。像凭据的内容（密码 / 口令 / 密钥 / 令牌 / 连接串）一律不写。
- 与开发说明的出入一：「意思相近」是个保守的字面判断（长句按相邻两字的重合度 ≥ 0.8，短句按字面重合 ≥ 0.85），只认改了一两个字的同一条；换了说法的同义改写交给模型——提示词里带着已有条目的编号，要求意思相同的不重复提。宁可漏并，不可错并。
- 与开发说明的出入二：`memory.autoApproveVerified=true` 时自动核验的门槛，这一轮先定为「置信度 ≥ 0.9 且 `conflicts` 关系的不自动核验」（说明只写了「高置信度」）；能力补齐 WP5（2026-12-14）把它收窄成下面「有限自动核验」那一段的规则。默认一直是 `false`：一律进待核验区。
- 一次整理最多读 6 个会话、落库 12 条。提示词里的已有条目最多带 40 条。

**有限自动核验与影子评估（能力补齐 WP5，2026-12-14；默认值没动）**

- **只有一类候选够得上自动核验**（`AutoDreamExtractor.eligibility`，开关 `memory.autoApproveVerified=true` 时才生效）：用户偏好或纠正（`user` / `feedback`）、不针对任何旧条目（`relation=new`，也没点名旧条目）、没带路径范围（看的是实际存在的两个字段 `Details.sourcePaths` 和 `Details.conditions.pathPrefix`；没有 `Details.paths` 这种字段，也没有另加「范围可判定」的判断）、不敏感、置信度 ≥ 0.9、证据一字不改出自真实用户说的话、不是一次性的说法、没有超出原文的概括。项目事实 / 决定 / 参考（`project` / `decision` / `reference`）、细化和矛盾（`refines` / `conflicts`）、证据出自助手回复的、不知道证据出处的（不是从会话摘要里解析出来的候选），一律留给人工。理由：项目事实和决定要对着代码、文档核对，替代和矛盾要人来裁决，助手说过的话不等于用户确认过。
- 「一次状态」和「过度概括」两条只认字面：候选里带时间词（今天、现在、这次、本周……）的算一次状态；候选里有绝对化的量词（总是、所有、每次……）而原文里没有，或者原文里有条件 / 暂缓 / 时间上的限定（如果、除非、只有、先不、这次……）而候选里没了，算超出原文。词表在 `AutoDreamExtractor.TRANSIENT / ABSOLUTE / HEDGES`，是我定的；改写得干净的一次状态和错误概括认不出来。所以开关默认关着，开之前要看影子评估在真实候选上的结果。
- **影子评估**：开关关着（默认）时每条候选也照样按同一套规则判一遍，结论连同规则版本记在条目上（`Entry.shadowEligible` / `shadowReason` / `shadowRule`，另记 `evidenceOrigin`），`memory explain` 看得到。整理日志那一行多一段统计（`Report.summary()`）：自动核验几条、留给人工几条，按原因 / 类型 / 关系 / 证据来源 / 置信度的分布，敏感未写入的按原因数；只有条数、原因代码和规则版本，没有内容。`Report.approvalSkipped` 是留给人工的条数（新落库的 + 并入已有候选的），`shadowEligible` 是其中按规则够格的条数——开关关着时它等于「打开后会自动核验的条数」。
- **自动核验的记录与撤销**（`ProjectMemoryStore.AutoVerification`）：自动核验过的条目带着这次核验自己的编号、时间、规则版本（`AutoDreamExtractor.AUTO_APPROVE_RULE`）、置信度、证据来源、被它替代的旧条目（`replacedIds`，即条目的 `supersedes`；按上面的规则空闲整理不会产生带替代的自动核验）。它和人工核验分得清：`memory list` 标「自动核验=<编号>」，`explain` 里有一行。撤销用 `memory unverify`（把它降回待核验；面板上没有单独的「取消核验」按钮，那里是「编辑（降为待核验）」和删除）：记录上盖撤销时间，条目不再召回；之后同一条再被提炼出来算重复，不会再核验一次。改内容、改条件、关闭也都盖撤销时间（只盖第一次的）。
- **`minion eval memory-shadow`**（`MemoryCandidateShadowEval`）：不带参数离线跑内置的 8 类标注用例（正确、错误概括、一次状态、助手自述、冲突、细化、敏感、重复，22 条，脚本化的模型输出，不调模型），标注和规则的实际判定对不上时退出码 1；`--project <目录>` 读一个项目里空闲整理落库的真实候选，把落库时的影子结论和后来的人工决定列成一张表（只读；已删除的候选不计；只统计按当前规则版本落的结论，规则改了以后旧版本的和新版本的不能混在一起算）。用例集是手写的样例，不是从真实会话里摘的——真实质量看 `--project`。真实模型没有接进这条命令。

**人工审查面板（`ProjectMemoryPane`，功能不变、信息更全）**

- 确认、编辑、删除、切换启用的按钮都没动。列表行里待核验候选带来源标记：`[候选·dream]` 是空闲整理提炼的，`[候选]` 是轮末的确定性候选；上方那句待确认的计数拆出「其中空闲整理提炼的 N 条」。选中一条的说明里照旧有来源会话、触发方式、置信度、原文摘录、替代 / 冲突的是哪条。
- 窗口重新拿到焦点时自动读一遍：整理可能在这个面板开着的时候写入新候选。状态栏那句「候选始终待人工确认」改成了如实描述（默认待确认；开了自动核验时也只有用户原话为据、不敏感、置信度 ≥ 0.9 的偏好和纠正类会自动核验，其余仍等人工确认——能力补齐 WP5 的口径）。

**召回精排（`memory.llmRecall.enabled`，默认 `false`；下面是能力补齐 WP6，2026-12-14 之后的形态）**

- `PromptAssembler.recallForRequest` 里词法召回（`ProjectMemoryStore.recall`，底层是 `LocalMemoryIndex`）之后，开了开关才多一步，交给 `MemoryRecallReranker`（每个会话一个）。**候选池**：词法先取 8 条排在最前，再从「现在真正能注入的已核验条目」里按新的在前补齐到 20 条（`ProjectMemoryStore.verifiedPool`，和词法召回过同一套 Scope / 核验 / 冲突 / 退休 / 来源过滤；新对话开头已经列进「已核验记忆索引」的条目不进池），审查角色的模型按相关度挑，最多留 3 条。所以词法零命中（记忆是英文、问题是中文，或者只是换了说法）也能形成候选；池子是空的、或者只有一条本来就是词法结果的，不发请求。关着（默认）还是原来的 3 条，**不多发任何请求**。
- **那次请求是一次预算化短调用**（`LlmClient.quickComplete`：非流式、整次墙钟超时、小 `max_tokens`），不走 `SideQuery`。WP6 之前它走侧路通道：没有整次超时，遇限流会按 `sidequery.rateLimitBudgetMs`（默认 180 秒）等待；现在到点就放弃，429 / 529 直接返回。候选行编上号，模型只回编号数组（`[2,1]`）——轻量模型照抄长行容易走样，回编号稳。重复、越界、不是整数的编号忽略。
- **降级**：没拿到可用的结论（超时、限流、网络错误、认证错误、回的不是编号数组）时，有词法结果就保留词法结果的前 3 条（和开关关着时一样；WP6 之前是全部 8 条），没有就返回空，不阻断主对话。模型回空数组算「一条都不相关」的结论，同样保留词法结果。
- **不反复等**：任务级缓存——同一个任务、同一版要求、同一路径条件、同一个问题、同一批候选，沿用上一次挑出的条目，不再问模型（按会话、最多 32 组、只记条目编号；同一个任务里连续的自动回合用的是同一句要求，靠它不重复请求）。会话失败退避——连续没拿到结论时下一次先不问（1 分钟起、逐次翻倍、封顶 10 分钟），期间直接用词法结果；成功一次复位；被用户中断不算失败。
- 与开发说明的出入：说明写「激活 `MemoryRecall` 作为精排开关」。原来的 `MemoryRecall.select` 是给 `MEMORY.md` 的文件头清单选路径用的（要模型照抄整行原文），和条目召回不是一回事，所以没有接它。W16 先在 `MemoryRecall` 里加了 `rerank`，WP6 把它换成了 `MemoryRecallReranker`，旧的 `rerank` 已删除；`MemoryRecall.select` 从头到尾没有调用方，2026-12-17（能力补齐 WP10）一并删除，`MemoryRecall` 里只留 `RERANK_POOL` / `RERANK_KEEP` 两个数。
- 一个要知道的限制：新对话的第一轮会把最近 6 条已核验记忆列在「已核验记忆索引」里，这些条目不进候选池、也不再重复出现在「项目记忆」提示里。所以精排只在两种情况下看得出来——已核验的超过 6 条、词法命中的不在最近 6 条里，或者第二轮之后的对话。
- 接线：`SessionManager` 建对话时和 `HeadlessRunner`（`minion -p`）都经 `RuntimeFeatureSettings` 读这个开关和两个预算键（`AgentLoop.configureLlmRecall`）。无界面模式下没有空闲整理（那里没有 `SessionManager`，整理从来没有接过）。
- 诊断日志每个回合一行（`MemoryRecallReranker.Outcome.summary()`）：词法几条、候选池几条、注入几条、来源（模型 / 缓存 / 词法）和原因代码、耗时；没有记忆正文。

**配置与回退**

| 键 | 出厂默认 | 含义 | 关掉的办法 |
| --- | --- | --- | --- |
| `memory.autoApproveVerified` | `false`（新增；离线预设也写 `false`；能力补齐 WP5 没有动） | 空闲整理提炼的候选要不要自动核验（开了也只有「有限自动核验」那一段的一类够格） | 设回 `false`；已经自动核验的条目用 `memory unverify` 撤销（面板里选中后「编辑（降为待核验）」也行），记录上盖撤销时间 |
| `memory.llmRecall.enabled` | `false`（新增；离线预设也写 `false`） | 召回项目记忆时让模型再精排一遍，每个用户回合多一次短调用（开关关着时不发请求） | 设回 `false`，词法路径原样不变 |
| `memory.llmRecall.timeoutMs` | `5000`（能力补齐 WP6 新增的数值键，夹 500–30000；不是开关） | 精排那一次请求的整次墙钟超时（毫秒），到点放弃、保留词法结果 | 只在 `memory.llmRecall.enabled=true` 时起作用 |
| `memory.llmRecall.maxTokens` | `256`（同上，夹 64–1024；不是开关） | 精排那一次请求的输出上限（token） | 只在 `memory.llmRecall.enabled=true` 时起作用 |

原有的 `memory.dream.enabled` / `memory.dream.minHours` 没动：关掉空闲整理仍然是 `memory.dream.enabled=false`。

**回归**

- 新增 `AutoDreamExtractorTest` 13 项（只读够门槛的会话且不读触发整理的那个、摘要脱敏且有界、候选要原文摘录和合规类型、答不上来时什么都不产出、默认只进待核验区并标来源会话、去重与并入待核验候选、细化 / 矛盾指向原条目且矛盾永不自动核验、自动核验只认 ≥ 0.9 且不矛盾的、像凭据的不写、落库与解析各有上限、近似判断、精排头行），`SessionManagerDreamWiringTest` 5 项（空闲后用对话自己的模型整理、自动核验接线、没有模型只重建索引、开关关着不做、空闲点排期与节流），`HeadlessLlmRecallWiringTest` 1 项（本地 MockWebServer：`minion -p` 下默认不发精排请求，开了只发一次且命中顺序按模型给的来），`ProjectMemoryPaneLabelTest` 1 项；`MemoryConsolidatorTest` 新增 4 项（三重门过了才读会话、只读上次整理之后的、没给模型只重建索引、整理在单独线程上且同名项目不并发），`MemoryIndexAndRecallTest` 新增 2 项（精排按编号顺序取且最多 3 条、各种挑不出来的情况保留词法结果），`AgentMemoryRecallTest` 新增 1 项，`ConfigTest` 新增 2 项。
- A/B：48 个开关全部转红（58 项），逐个开关见 Phase 3 记录。
- 能力补齐 WP6（2026-12-14）：新增 `MemoryRecallRerankerTest` 18 项（候选池的组成与上限、补齐的候选过同一套过滤、空池 / 只有一条 / 没有模型时不请求、编号回答的各种情形、空数组、重复和越界的编号、整次墙钟超时、限流不等待、真实客户端的非流式短调用、请求的样子与预算、任务文本截断不切断字符、诊断摘要、任务级缓存、缓存有界、退避、挑中的条目后来失效）；`AgentMemoryRecallTest` 加 3 项（跨语言靠精排注入、超时后保留默认顺序、会话上的预算就是请求用的）；`MemoryIndexAndRecallTest` 的两条精排用例迁到新接口；A/B 63 个开关，见实施记录第二十节。
- 能力补齐 WP7（2026-12-14）：新增 `ContextStrategyTest` 8 项（四种组合、假开启、告警与提示、从配置读、JSON）、`SessionManagerDoctorContextStrategyTest` 4 项（界面 `/doctor` 的真实输出）、`DiagnosticsToolContextStrategyTest` 3 项（命令行 `doctor`）、
  `ContextStrategyProjectionTest` 6 项（既有投影行为：A 按内容截、投影不随消息变多而变；B 保护窗内同 A、窗外的成功输出折到 500 字符、失败输出只留 1500 字符；预算不低于 500 字符的下限）、`MicrocompactPersistenceTest` 4 项（占位符何时进快照、重启、关掉开关不还原、开关关着不删）、
  `HeadlessContextStrategyTest` 3 项（请求观测的缓存字段、`microcompact` 帧）、`ModelRequestObservationCacheTest` 2 项、`ContextStrategyEvalTest` 9 项（两套套件、`keyError`、对比报告、配置核对、真实子进程 `--run`、真实无界面入口上 A / B 两臂）；
  `FeatureFlagsTest` 加 2 项、`ToolResultBudgetTest` 加 1 项、`RuntimeFeatureSettingsTest` 加 1 项、`RuntimeSurfaceParityTest` 加 2 项、`EvalObservabilityTest` 加 2 项；A/B 61 个开关全部转红，见实施记录第二十一节。
- 代码与离线单测通过；真实模型提炼出的候选质量、内网低延迟模型下精排值不值得多一次请求，待内网实机验收。

### W17 核心巨石类渐进拆解（`AgentLoop` / `SessionManager`）

严格纯重构，不改行为；现有单元测试零改动（W17 的提交对 `src/test` 没有任何改动）。做法是机械搬移：方法体原样搬到同包的协作者类，原类上每个方法留一行转调；状态仍归原类，协作者经一个回指字段（`agentLoop` / `manager`）读写。哪个引用要补回指前缀、哪个成员要放宽成包内可见，全由 javac 符号表判定（工具只在开发机上用，不进仓库）。

**`AgentLoop`：5448 → 2507 行，8 个协作者**

| 协作者 | 行数 | 管什么 |
| --- | --- | --- |
| `PromptAssembler` | 392 | 每轮请求前的项目记忆召回与精排、全局档案提示、请求侧控制说明、技能装载与激活提示、给子 Agent 的系统提示分叉 |
| `ChildOrchestrationFacade` | 1179 | 子 Agent 的定义与模型层级解析、派发（前台 / 后台）、后台子任务队列、续跑与取消、协同分工、独立代码复核、回合失败收尾 |
| `TurnRecoveryHandler` | 215 | 模型降级链与切换器、流式请求与断线续写、被打断回复的识别、重试退避与进度提示、请求观测上报、压缩结果采纳 |
| `TurnDriver` | 377 | 回合开始前的任务上下文配置、执行代次推进、用户 / 定时 / 自动化 / 预算续写入口、轮末记忆候选、完成判定依据 |
| `ToolExecutor` | 564 | 工具可用性回调与画像、hook 元数据与通知、权限拒绝提示、控制面通告、参数清洗与校验、批次并发与上报、单个工具执行、产物采纳 |
| `SessionLifecycle` | 536 | 模型与检查点设置、会话与队列落盘、问答账本、打断与补充输入、关停、会话恢复、新会话、侧问 |
| `RuntimeLedger` | 202 | 运行任务账本、后台工作登记、从运行面板停止作业 |
| `ContextInspector` | 242 | 上下文统计视图与推送、固定文件、工具输出折叠、成本报告、任务预算 |

最后去掉 44 个已经没人引用的 private 转调（协作者直接找实现）。

**`SessionManager`：4425 → 1156 行，7 个协作者**（开发说明点名的 `ToolAssembler`、`WorkspaceRegistry` 在内）

| 协作者 | 行数 | 管什么 |
| --- | --- | --- |
| `ToolAssembler` | 736 | 每个会话的工具注册表、MCP 工具的注册与同步、脚本工具、技能工具、技能增强与激活提示、能力声明 |
| `WorkspaceRegistry` | 561 | 工作空间上下文的加载与恢复、会话恢复、切换 / 增改删移、新会话入口、会话权限模式、配置变更通知 |
| `SessionLoader` | 486 | 会话的建立与加载、旧格式迁移、队列与快照持久化、回溯、分叉、导入导出 |
| `RuntimeConfigurer` | 697 | Agent 运行时装配、上下文安全上限、模型选择 / 角色路由 / 切换回退、成本价格、团队预设、定时作业 |
| `PluginCenter` | 773 | 插件读取 / 应用 / 重载、插件 hook 附着、MCP 提示派发、审批、插件贡献、诊断与统计文本 |
| `SessionDispatcher` | 789 | 用户输入的发送与排队、引导的暂存 / 提升 / 丢弃、补充与回答、模式切换、上下文固定与折叠、斜杠与直通命令、IDE 桥、侧问 |
| `SessionQueries` | 288 | 会话列表 / 搜索 / 排序 / 置顶 / 查找 / 改名 / 删除 / 激活 |

最后去掉 67 个无人引用的 private 转调。留在 `SessionManager` 的是构造器、监听分发（`notifyXxx`）、关停、`newLlm`（测试子类要覆写它）和几个嵌套类。

**几处必须知道的约束（都是现有测试定的，没有改测试）**

- `AgentLoop` 没压到 2000 行。`AgentLoopPhaseContractTest` 直接读 `AgentLoop.java` 源码，核对 `runTurn` 和相位方法（`prepareTurn` / `admitUserInput` / `callModelWithRetry` / `classifyStreamOutcome` / `evaluateCompletionGate` / `dispatchToolBatch` / `finishTurn`）的声明是 `private`、出口数和写回——这 8 个方法约 1450 行只能留在原地。搬走的代码要调 `runTurn` 的，经新增的包内可见转调 `runTurnForCollaborator` 进入。要让 `AgentLoop` 再小，得先把这个测试改成读新位置。
- `StreamRecoveryPolicyTest` 按名字、静态性和可见性钉住 `AgentLoop` 上 16 个转给 `StreamRecoveryPolicy` 的转调。搬走的代码不再经它们绕一圈，改成直接调 `agentLoop.streamRecovery.xxx`（工具逐个核对过转调体就是原样转调），这 16 个转调的可见性不变。
- 测试用反射按名字取的方法（`AgentLoop` 的 `runOneTool` / `launchChild` / `streamChat` / `compressSnapshot` / `adoptCompaction` / `childRuntime` / `childSkillLoader`，`SessionManager` 的 `registerMcpTools` / `notifyRunningChanged`），转调都留着。
- `SessionManager` 被约 20 个测试类继承，子类构造器里常有 `workspaces` / `confirmUi` 这样的同名局部变量：字段一旦放宽成包内可见就会遮住它们，测试编译不过。所以这几个字段保持 `private`，协作者经 `workspacesForCollaborator()` 这类入口读取。
- `synchronized` 方法的转调留着：搬走的代码经它进入，锁还在原对象上。

**回归时顺带查出的一个缺陷（已修，`0678628`）**

`c120265` 的全量回归里 `HookSystemTest` 偶发失败。查下去是 W6 的 `WindowsJobObjects.release()` 有竞态：退出码一可读，JDK 的 `waitFor()` 就会返回，这时内核还在给进程收尾；紧接着关掉带 `KILL_ON_JOB_CLOSE` 的 Job 句柄，内核把刚退出的根进程又终止一次，退出码被改写成 0——hook 的「exit 2 = 阻断」就成了放行。按 `HookSystem` 的流程约 1% 概率；自旋等退出码一可读就 `release()` 时 600 次里 594 次。修法：`release()` 在根进程已退出时先等内核收尾（退出时间记上了，并且至少 2ms）再关句柄，10 个调用点共用这一处；进程还活着时行为不变。其余 9 个调用点都是先读退出码再 `release()`，或只拿它做清理，不受影响。新增 2 项单测（`WindowsJobObjectsTest`）；把等待关掉后 40 次里 39 次退出码被改写。

**回归**

- 每抽出一个协作者单独提交。`AgentLoop` 的每个提交都跑全量；`SessionManager` 的 7 个提交各跑 `gui.session` 包 33 类 226 项，收口提交跑 gui 下除 IDE 桥外的全部 157 类 971 项，全量在收口提交上再跑一遍。数字见 Phase 3 记录。
- 纯重构没有可切换的行为，不适用 A/B；验证口径是「测试零改动 + 全量通过」。
- 重做过一次：`TurnRecoveryHandler` 第一次把 `callModelWithRetry` / `classifyStreamOutcome` 也搬走了，撞上相位契约测试。提交还没推送，重做并把后面的修复提交换了底，哈希变了（`cf7ecad` → `426ee4c`，`0067566` → `0678628`）。

### W18 任务时间轴与只读回放器

一次任务里每一轮花了多久、首 token 等了多久、KV 前缀有没有变、哪个工具最慢、StopGate 为什么判完成、子 Agent 各做了什么，以前只能翻 `.minion/logs/minion.log` 里的零散行。W18 把这些在任务执行时写成一份结构化时间轴，右侧栏多一个「诊断」页按时间回放。整条链路只做记录：记录器里的异常自己吞掉，文件写不进去就停写，任务照常跑。

**文件**：`<工作目录>/.minion/traces/<会话 id>.jsonl`，一行一个 JSON：`{"v":1,"t":距任务开始的毫秒,"e":事件类型,…}`。事件名和字段名沿用无界面模式 stream-json 的叫法，两边同一套口径。

- 一次任务（run）从 `start` 到 `end`。用户发消息开一段（`origin=user`）；没有打开着的任务时来了活动事件（请求、工具……），按 `origin=auto` 补一段——无人值守的任务没有用户输入那一行。
- `end` 就是每轮结束发给界面的统计行（`onStatsLine`，正常、出错、被打断都会发）。任务之间的空闲回调（回合结束后补推的上下文统计、后台任务收尾）直接丢，不然回放里会多出一段永远「未结束」的空任务。
- 每条事件都是「打开—追加—关闭」，不长期占着文件句柄；会话没跑过任务就不建 `traces` 目录。
- 单文件上限 8MB：本次超过就补一条 `cut` 停写；下次打开会话时旧文件让位给 `<id>.1.jsonl`（只留一份）。删会话时连同 `.1` 一起删。
- 脱敏：自由文本一律先过 `SecretRedactor.redact`（和日志同一套规则）再截断（正文 400 字、工具返回只留 160 字预览）；工具参数解析成 JSON 后按键名整项抹掉口令类字段（`token` / `key` 只认结尾，`max_tokens` 这种计数不抹），`Secrets` 工具的 `value` 也抹，解析不了的按自由文本处理。

| 事件 | 记什么 |
| --- | --- |
| `start` / `end` | 任务序号、墙钟时间、来源、模型；结束时的统计行 |
| `user` / `supplement` | 用户消息、运行中的补充输入 |
| `request` | 一次模型请求，主 Agent 和子 Agent 的都记（子 Agent 的带 `child_id`）：耗时、首 token、`finish_reason`、是否成功、token 用量（是否估算）、工具调用数 |
| `kv` | 这一轮请求之后 KV 前缀的情况：`change`（骤降的归因 / 「客户端变更（稳定前缀变化）」/ 空 = 没变）、前后命中、缓存命中 token（-1 = 模型没报） |
| `tool_call` / `tool_result` | 工具调用（`tool_use_id`、`tool_name`、清洗后的 `args`）与返回（成败、字数、预览） |
| `tool_batch` | 并发批的汇总：调用数、最宽一波、是否全成功、并行读的上限 |
| `child` | 子 Agent 的文本和工具事件（`child_id`、`kind`、工具名、参数、成败） |
| `compaction` / `context` / `phase` | 上下文压缩开始 / 结束、上下文占用、阶段切换 |
| `retry` / `retry_end` | 重试（第几次、HTTP 码、标签、返回体预览）与结束 |
| `notice` / `ask` / `artifact` | 告警与错误、向用户提问的开始 / 结束、产物登记 |
| `todo` | 任务清单提交或对账状态变化（WP20）：`kind`、`list_version`、`revision`、`reconciliation`、进度一句话 `summary`、变更条目 `changes`。只记摘要，不记整份清单 |
| `stop` | StopGate 的一次判定：状态、类型、依据来源、理由、下一步、是否有效、是否无进展、复核失败是否可恢复、证据条数、任务 id；WP21 起另有 `continue_reason`（这次判「继续」靠的是什么新事实，不是续接时为空）、`evidence_version`、`snapshot_version`（前 16 位，和出口行同一个截法） |
| `stop_decision` | 每轮出口一行（WP21）：`terminal_state`、`reason_code`、`resume_policy`、`decision_source`、`revision`、`exit_code`（即任务状态里最终的 `pauseCode`，正常完成时没有）、`snapshot_version`、`progress_version`、`continue_reasons`、`no_progress`、`hook_continuation_count`、`budget_remaining`、`evidence_refs` / `blocking_refs`（条数）。只有摘要和计数，不带正文。输入被拦下、没能开始的回合在轨迹里单独成一段，不留一段永远「进行中」的空任务 |
| `completion` / `cut` | 任务完成耗时；超过上限，后面没有记录 |

不记的：逐 token 的思考与正文增量、工具的流式输出、子 Agent 的正文增量、旧的 `onSubAgentStart/Delta/Done`、引导消息的接收、意图守卫。

**代码**

| 类 | 管什么 |
| --- | --- |
| `SessionTrace` | 文件位置（会话 id 里的非法字符替换成 `_`）、删除、轮转、脱敏与截断；`Writer`（追加、上限、任务边界，全部方法同步——任务线程 / 工具线程 / 子 Agent 线程都会调） |
| `TraceRecorder` | 实现 `AgentUi`，把回调翻译成事件。`attach(delegate, workspace, session, config)` 在开关关着、参数缺失或文件打不开时原样返回 `delegate` |
| `AgentUiTee` | 把 `AgentUi` 的 35 个回调原样转给两个接收方（界面控制器 + 记录器），谁为空就跳过谁 |
| `TraceTimeline` | 读回并建模：任务 → 轮次 / 工具调用 / 子 Agent / 判定 / 事件；坏行跳过，最后一行没写完标 `truncatedTail` |
| `TraceReplayPane` | 「诊断」页（JavaFX，只读） |

**`AgentLoop` 上的埋点**：

- `evaluateCompletionGate` 里门禁给出判定之后：`ui.onStopDecision(decision)`。WP21 起判「继续」的那一条要等记下续接依据（`continueReason` / `evidenceVersion`）之后再记，所以是「不判继续的立刻记，判继续的补完再记」，共 4 处调用。
- 回合收尾：`ui.onTerminalDecision(terminal)`（WP21，每个回合一次，没能开始的回合也有）。
- 请求观测上报之后：`ui.onCachePrefix(change, prevHit, hit, cacheHit)`。有骤降按归因发；没有骤降但稳定前缀变过，按 `PromptCacheBreakDetector.PREFIX_CHANGED_CAUSE` 发（`consumePrefixChange()` 取走粘性标记）；都没变也发一条 `change` 为空的——「没变」和「没跟踪」是两回事。

`AgentUi` 相应多了三个 default 方法（`onStopDecision` / `onCachePrefix` / `onTerminalDecision`），现有实现不用改。

**接线**：`SessionLoader` 两处 `new AgentLoop` 的 `ui` 参数都从 `controller` 换成 `traced(controller, …)`；无界面模式 `HeadlessRunner` 同样挂（`minion -p` 跑单次任务也落时间轴，格式相同）；`SessionQueries.deleteSession` 删会话时一并删时间轴文件。

**开关**：`trace.enabled`，默认 `true`（`config.properties` / `replica-offline.properties` / `FeatureFlags` 目录三处都有；新会话生效）。关掉后不写文件，「诊断」页显示「这个会话还没有时间轴」。回退就是把它设成 `false`。

**「诊断」页**（右侧栏第五个页签，顺序：预览 / 文件 / 变更 / 运行 / 诊断；经典界面 `ui.chat.mode=classic` 下右侧栏只有预览页，没有这一页）：

- 顶部选任务（一个会话多次任务各一段）、刷新；下面是条形图，一轮一行、子 Agent 各一行，条内依次是首 token 等待 / 模型生成 / 工具 / 其余，行首一道紫 = 这一轮 KV 前缀变过，竖线 = 上下文压缩开始。点图或拖滑块移动游标，1× / 4× / 16× / 60× 播放；游标处正在发生什么用一句话说明（「第 2 轮：工具 [Bash]」「子 Agent 运行中：[c-1]」「StopGate completed：文件已核对」……）。
- 五张子页：轮次（开始、耗时、模型、TTFT、工具跨度 / 合计、调用数、输入 / 输出、finish、KV 前缀）、工具耗时（按总耗时降序：次数 / 失败 / 总 / 平均 / 最长 / 占比）、StopGate 判定（时间、status、来源、类型、理由、下一步、有效、备注）、子 Agent（树：主 Agent → 各子 Agent，点开看明细）、事件（时间 / 类型 / 主体 / 摘要，可按关键字筛选，游标处的事件自动选中）。
- 只读：自始至终不改时间轴文件。文件在后台线程读，回 FX 线程渲染；任务运行中每 3 秒看一眼文件大小和修改时间，变了才重读，并跟着走到末端（手动拖过游标就不跟）。关右侧栏时停定时器和读取线程。
- 表格列宽按首选宽度等比放大、不缩小（JavaFX 8 自带的 constrained-resize 会把宽的 KV 列压扁）；四张表不响应表头排序——列是格式化好的文字，按字符串排会打乱回放的顺序。

**读回来的模型里要知道的**

- 一轮 = 主 Agent 的一次请求到下一次请求开始之前。`kv` 事件在它所属的 `request` 之后写入，读回时挂到最近一轮。
- 工具调用与返回按 `tool_use_id` 配对；不带 id 的旧回调和子 Agent 的工具事件按工具名先后配对。
- StopGate 判定只在门禁真正评估时才有：轮末的过渡叙述走的是「过早收尾恢复」，到不了门禁，时间轴里就没有对应的 `stop`。
- 子 Agent 树只有一层：事件里没有父子关系，嵌套的子 Agent 事件并入它上面那一层。
- `cost.cachebreak.detect` 关着或请求失败时，KV 列显示「未跟踪」。
- 脱敏是启发式的（和日志同一套规则），结构化的键名清洗只对能解析成 JSON 的工具参数做。

**离线评测集跟着补的三条**（`evals/offline-bench/`，13 → 16 条；`Smoke-Intranet.cmd bench` 跑的是整套套件，按目录自动发现，脚本不用改）

- `EvalEngine` 新增断言 `office_contains`（`path` + `contains`）：用 `Document` 工具自己的文本抽取读 docx / pptx 的正文再判断。只看「文件生成了」的话，空文档也能过。
- `office-docx-pptx-pipeline`（office）：只许用 `Document` 工具（禁 Bash），读 `data/quarter.csv` 出 Word 报告和带柱状图的 PPT，核对正文里的产品名和一个具体数字。
- `browser-iframe-form`（browser）：登记表单在 iframe 里，外层有一组同名干扰输入框；回执码由部门代码和工号末四位拼成，填错位置或填错一项都对不上。打开的是工作目录里的 `site/form.html`（file://，不联网）。
- `long-context-100k-compaction`（context）：5 份制度文件合计约 10.3 万 token，每份都超过 Read 单次返回的上限，必须分页读完（禁 Grep / Bash）；通过条件既有「压缩确实发生过」，也有「压缩之后每份文件的文号（开头）和电子指纹（文末）都还在」。

**测试**（新增 32 项）

- `SessionTraceTest` 15 项：每个回调一行且读回是一个任务、并行工具按 id 配对（乱序返回）、按请求切轮且每轮带自己的前缀结论、没开缓存打破检测时显示「未跟踪」、空闲回调不开幽灵任务、多次任务追加到同一文件且被打断的任务保持未结束、开关在两份属性文件里都是 true 且进了 `/config` 目录、开关关着或目录只读不影响宿主、到上限停写并带 `cut` 且超限文件被轮转、自由文本截断且工具返回只留开头、读的时候跳过坏行和没写完的最后一行、不带 id 的旧回调按工具名配对、每个 `AgentUi` 回调要么记要么在不记清单上、`AgentUiTee` 把每个回调恰好转一次且覆盖整个接口、宿主抛异常照抛而记录器自己从不抛。
- `AgentLoopTraceHooksTest` 3 项（门禁判定带状态和理由到达界面、每次请求上报稳定前缀是否变过、检测器的粘性标记跨重试保留到被取走）；`HeadlessTraceWiringTest` 1 项（本地 MockWebServer：无界面任务留下完整时间轴，开关关着不留目录）；`SessionManagerTraceWiringTest` 2 项（会话任务留下时间轴且删会话时删掉；开关关着只剩界面控制器）；`TraceReplayPaneTest` 5 项（版面、游标处的说明、播放、事件筛选与没有时间轴时的提示、右侧栏的接线）；`OfflineBenchCasesTest` 6 项（三条用例能加载且通过条件可机器判定、office 用例要的是文档正文而不只是文件、`office_contains` 读 docx / pptx 且别的格式不算、浏览器素材只有从 iframe 表单提交才对得上回执码、长上下文素材约 10 万 token 且每个「针」只出现一次、评测用的 trace 夹具和真实运行同口径）；`EvalCliReportTest` 的已知断言类型加上 `office_contains`。
- A/B：30 个开关全部转红（47 项），逐个开关见 Phase 3 记录。
- 办公文档那条用例（`docx_report` / `pptx_report` 要 python 和 python-docx / python-pptx）在本机没有真的生成过文档：开发时没有从命令行运行 Python，只验证了断言逻辑和素材。
- 代码与离线单测通过；待内网实机验收的见 Phase 3 记录。

## 附：v2.4 复刻新增包（切片 26-40）

```
core/
├── security/              §10.9 持续信任：TrustedExecutable（指纹值对象）、ProjectTrustStore（trust.json 持久+损坏 fail-closed）、TrustGate（子进程启动前复核）
│   └── permission/        PermissionEngine/RuleStore/PermissionContext（13 步裁决）+ RuleWriter（§10.3 作用域落盘）
├── plugins/               §7.2 离线插件：PluginManifest/PluginMarketplace（本地市场）/PluginInstaller（版本缓存+回退）/PluginLoader（装载+信任门控）
│   └── ScriptTool*        2026-12-07 W7 声明式脚本工具：ScriptToolDeclaration（tools/<名>.json 解析+指纹）/ScriptToolRunner（调用协议+进程治理）/ScriptPluginTool（工具层闸门）/ScriptToolEnvironment（子进程环境的取舍，WP15）
│       （W8：PluginSignature 离线验签、PluginPermissions 权限声明、PluginDependencies 传递依赖、PluginLock 锁文件、PluginControl 统一门面）
│       （能力补齐 WP16：PluginUserConfig（plugin.json 的 userConfig 声明）/PluginConfigStore（配置文件 + 密钥引用，<jarDir>/.minion/plugins/config/<插件>.json）；cli/PluginCli（minion plugin config …）；gui/plugin/PluginConfigDialog + PluginConfigForm（设置页的「配置…」））
│       （能力补齐 WP16 第 5 条：PluginDataStore（插件数据目录，<jarDir>/.minion/plugins/data/<插件>；manifest 写 "pluginData": true 才发放，经 MINION_PLUGIN_DATA 交给插件））
│       （能力补齐 WP17：PluginApiContract（插件 API 契约：plugin.json 的 minionVersion / apiVersion、不认识的字段、没有执行接线的 lspServers / statusLine 按不支持拒绝；包校验里统一核对，错误码在原因最前面））
│       （能力补齐 WP18：PluginValidator（作者用的包体检：包校验 + 打包脚本规则 + 临时目录空跑；命令行 minion plugin validate <目录|.zip>）；测试 GoldenPlugin / PluginValidatorTest / PluginSigningHandbookTest、cli/PluginValidateCliTest、gui/session/PluginGoldenPackageTest；测试资源 plugin-golden/golden-demo）
│       （能力补齐 WP19：测试 IntranetPackagesTest（三个内网插件包：体检 / SHA-256 / 隔离导入 / 锁文件摘要 / 签发演练）、gui/session/IntranetPackagesSessionTest（经会话的导入 / 清单 / 批准 / health / reload / 只读脚本）；docs/superpowers/specs/2026-12-13-内网插件包验收报告.md）
├── notify/                §10.8 通知：Notifier（Notification hook 先行→tray/sound/disabled）
├── cli/                   §11.1/§12.2：MinionCli/HeadlessRunner/StreamJsonProtocol + SdkFrameIo/SdkDuplex/SdkHostBridge（双向 NDJSON）/SdkControlHandlers（二期十请求）；--config 临时覆盖、请求级观测事件见「Win7 内网适配」
├── eval/                  EvalCli（--run 跑真实模型 / --probe 能力探测 / --baseline 基线对比）、EvalRepeat（多轮稳定性汇总）、EvalCase/EvalTrace/EvalEngine、SkillGoldenEval（eval skill：技能的金样例评测，2026-12-07 W10）；套件在仓库 evals/
├── ui/
│   ├── outputstyles/      §10.5 输出样式（built-in<user<project）
│   ├── statusline/        §10.4 自定义 statusLine（§10.9 信任+首行+超时）
│   ├── keybindings/       §10.1 快捷键注册表（keybindings.json 覆盖）
│   └── vim/               §10.1 Vim 状态机（默认关）
├── agent/
│   ├── PromptTemplates    附录 D.4-D.11 原创模板
│   ├── TaskBoardModel     §10.6/10.7 任务面板共用可视化模型
│   └── ReplicaPromptTemplate  附录 D.2/D.5 replica 四段
└── tools/
    ├── mcp/McpResourceTools  §3.7 二期 ListMcpResources/ReadMcpResource
    ├── skills/SkillExpansion+SkillPathActivation  §7.1 变量展开/paths 条件激活
    ├── confirm/PermissionExplainer  §10.3 判定解释
    ├── BriefTool          §D.9 进展摘要
    └── GrepTool 增强       §3.1 glob/type/output_mode/context/head_limit/offset
```

安全例外（7 项默认开）与迁移：[SECURITY-EXCEPTIONS.md](SECURITY-EXCEPTIONS.md)；
Win7 实机 POC：[win7-poc/README.md](win7-poc/README.md)；IDE 桥豁免备档：[ide-bridge-exception.md](ide-bridge-exception.md)。
