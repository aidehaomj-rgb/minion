# UI v2 会话状态合并模型、UiConfig 开关与 Wave 2 测试保护清单

基线：`e5407e6e`（本包只新增文件，不改任何现有 Java 与 `config.properties`）。适用 Wave 2 集成者：把本包的显示决策接到 `ProjectSidebarView` 会话子行、旧 `SessionListView`、`MainWindow` 页签三处，以及接入现代模式分支时保护既有测试。

## 1. 本包新增类与签名

均在 `src/main/java/com/minion/gui/` 下，严格 Java 8、纯 Java 无 JavaFX 依赖：

- `com.minion.gui.mark.SessionStatusFacts`：不可变输入快照。提供全参构造器（13 参，顺序与下表一致）与 `public static Builder builder(String sessionId)` 流式工厂（推荐测试与集成使用 builder）。
- `com.minion.gui.mark.SessionStatusDecision`：不可变输出，`new SessionStatusDecision(String kind, String accessibleText, String tooltipText)`；getter 为 `getKind()` / `getAccessibleText()` / `getTooltipText()`，已实现 `equals` / `hashCode` / `toString`，`accessibleText` 与 `tooltipText` 保证非 null（空时为 `""`）。kind 常量：`SessionStatusDecision.WAIT_CONFIRM`、`RUNNING`、`FAILED`、`PAUSED`、`COMPLETED_UNREAD`、`COMPLETED_READ`、`IDLE`（值即同名字符串）。
- `com.minion.gui.mark.SessionStatusAggregator`：纯函数 `public static SessionStatusDecision evaluate(SessionStatusFacts facts, boolean completedReadAsDim)`，`facts == null` 安全返回 `IDLE`。
- `com.minion.gui.mark.SessionStatusInputs`：只读适配器 `public static SessionStatusFacts fromSessionHandle(SessionHandle h)` 与 `fromSessionHandle(SessionHandle h, int approvalPendingCount)`。
- `com.minion.gui.config.UiConfig`：开关读取器（见第 4 节）。

### 1.1 `SessionStatusFacts` 字段与 getter

| 字段（构造器顺序） | 类型 | getter | 语义与默认值（builder） |
|---|---|---|---|
| `sessionId` | String（可空） | `getSessionId()` | 会话 id |
| `running` | boolean | `isRunning()` | 当前轮仍在运行（`h.running`） |
| `approvalPendingCount` | int | `getApprovalPendingCount()` | 本会话待审批数，`<0` 归一化为 `0` |
| `askPending` | boolean | `isAskPending()` | 明确等待用户回答问题（`h.askPending`） |
| `completedUnread` | boolean | `isCompletedUnread()` | 系统「已完成未查看」位（`h.completionUnread`） |
| `pausedUnread` | boolean | `isPausedUnread()` | 系统「暂停未读」位（`h.pauseUnread`；注意失败轮也会置它） |
| `pausedReasonKnown` | boolean | `isPausedReasonKnown()` | 是否有明确暂停原因；宽泛 paused 但原因不明为 false |
| `pausedReason` | String（可空） | `getPausedReason()` | 简短原因文本，进入 PAUSED / FAILED / 未确认 Tooltip |
| `terminalFailedTrusted` | boolean | `isTerminalFailedTrusted()` | 本轮结束且确证 FAILED（属于本轮的可信出口记录） |
| `terminalCancelled` | boolean | `isTerminalCancelled()` | 本轮被取消/中止，绝不报 FAILED |
| `toolOnlyError` | boolean | `isToolOnlyError()` | 只是某次工具调用报错；无其他失败证据时绝不报 FAILED |
| `viewedThisCompletion` | boolean | `isViewedThisCompletion()` | 本轮结束结果已被用户查看清除的显式标记（见 1.2） |
| `lastCompletedSuccessfully` | boolean | `isLastCompletedSuccessfully()` / `isEverCompletedSinceRead()` | 最近一次成功完成且尚未开始新一轮 |

builder 额外方法：
- `everCompletedSinceRead(boolean)` 是 `lastCompletedSuccessfully(boolean)` 的写入别名（同一份底层字段，避免两个布尔状态互相矛盾）；对应 getter `isEverCompletedSinceRead()` 返回同一值。
- `failureSummary(String)` 可选失败摘要（优先于 `pausedReason` 进入 FAILED Tooltip），getter `getFailureSummary()`。

### 1.2 未读 / 已读 / 完成细勾生命周期（避免两类集成事故）

关键原则：`viewedThisCompletion` **只压制未读类提示**（FAILED、PAUSED、COMPLETED_UNREAD），**不压制 5b `COMPLETED_READ`**。因此不会出现「查看后永远没有完成细勾」，也不会出现「查看后未读提示永远不消」。

推荐接法（`SessionStatusInputs.fromSessionHandle` 已按此实现）：
- `completedUnread = h.completionUnread`、`pausedUnread = h.pauseUnread`、`viewedThisCompletion = false`。查看会话时 `SessionQueries` 清掉这两个未读位，未读提示自然消退，由未读位主导。
- `lastCompletedSuccessfully`（即 `everCompletedSinceRead`）= `!h.running && "completed".equals(h.session.taskState.status)`：因为 `TaskState.finish(true)` 把 `status` 置为 `"completed"`，而下一轮 `beginTurn` 会置回 `"running"`，所以它天然满足「成功完成后、查看后仍为 true，新轮运行开始时归 false」。
- 未读位对 FAILED 的作用：若 builder 显式调用过 `completedUnread(...)` 或 `pausedUnread(...)`（`fromSessionHandle` 会调用），FAILED 未读要求 `(completedUnread || pausedUnread) && !viewedThisCompletion` 且未被 `terminalCancelled` 覆盖——未读位清掉后失败红叉一并清掉，且不会误出绿勾。若 builder 从未设置两个未读位（纯逻辑测试写法 `builder("s").terminalFailedTrusted(true).build()`），默认视为未读，由 `viewedThisCompletion(true)` 清除。

## 2. `evaluate` 优先级与各分支输出

| 优先级 | 命中条件 | kind | accessibleText | tooltipText 要点 |
|---|---|---|---|---|
| 1a | `approvalPendingCount > 0`（不论 running/askPending） | `WAIT_CONFIRM` | `待确认（N）`（全角括号） | `待确认，请先处理审批（N 项待审批）`，若同时 `askPending` 追加 `；另有提问待回答` |
| 1b | 无审批且 `askPending == true`（即使 `running == true`） | `WAIT_CONFIRM` | `待回答` | `待确认，请先处理提问：智能体正在等待你的回答` |
| 2 | `running == true` 且无 1 | `RUNNING` | `运行中` | `智能体正在执行`（不写「正在生成」） |
| 3 | 非 running、`terminalFailedTrusted`、`!terminalCancelled`、失败未读仍在 | `FAILED` | `失败` | 有摘要/原因：`本轮执行失败：<摘要>`；无：`本轮执行失败` |
| 4a | 非 running、`pausedUnread && !viewedThisCompletion`、`pausedReasonKnown` | `PAUSED` | `已暂停` | `已暂停：<pausedReason>`（原因为空则 `已暂停`） |
| 4b | 非 running、`pausedUnread && !viewedThisCompletion`、`!pausedReasonKnown` 且无 `completedUnread` | `IDLE` | `状态未确认` | `状态未确认`（有 `pausedReason` 时 `状态未确认：<原因>`），不伪装成功也不误报失败 |
| 5 | 非 running、`completedUnread && !viewedThisCompletion`（且无 4a） | `COMPLETED_UNREAD` | `已完成，未查看` | `已完成，未查看` |
| 6a | 非 running、无上述未读、 `lastCompletedSuccessfully` 为真且 `completedReadAsDim=true` | `COMPLETED_READ` | `已完成` | `已完成` |
| 6b | 同 6a 但 `completedReadAsDim=false`（配置 `hide`） | `IDLE` | `""` | `已完成`（图形隐藏，悬停仍可读已完成） |
| 7 | 其余（纯空闲 / 从未运行 / 本轮无结论） | `IDLE` | `""` | `""`（纯空闲文案刻意留空避免噪音；非 null） |

## 3. 现有代码取数映射与 Wave 2 接线位置

### 3.1 真实字段与行号（以本工作树源码核实）

- `SessionHandle`（`src/main/java/com/minion/gui/session/SessionHandle.java`）：
  - `id`（public final String，:24）、`running`（public volatile boolean，:84）
  - `completionUnread`（:103）、`pauseUnread`（:105）：未读位是内存态不落盘；`activityState()`（:110–114）只返回四态 `NONE/RUNNING/COMPLETED_UNREAD/PAUSED_UNREAD`（`com.minion.gui.session.SessionHandle.ActivityState`），**不含失败/审批/提问/已读完成**，所以现代分支不能只靠四态。
  - `askPending`（public volatile boolean，:118）、`askQuestion`（:120）。
  - `session`（`public volatile Session session`，:27）→ `Session.taskState`（`src/main/java/com/minion/core/agent/Session.java:192`，`public TaskState taskState`）。
- 未读位写入与清除：
  - 写入：`src/main/java/com/minion/gui/session/SessionManager.java:523–527` `notifyRunningChanged`：`!running` 时按 `h.session.taskState.status` 写 `completionUnread = "completed"`、`pauseUnread = "paused"`。注意 `TaskState.finish`（`src/main/java/com/minion/core/agent/TaskState.java:458–465`）把非成功一律收成 `status="paused"`，所以**本轮 FAILED 也会落在 `pauseUnread=true` 上**。
  - 清除：`src/main/java/com/minion/gui/session/SessionQueries.java:240–251` `activateSession(h, forceNotify)`：在 :246–247 无条件清 `h.completionUnread=false; h.pauseUnread=false`。
    - 若清之前未读（`wasUnread`）且 `manager.currentSession == h`（重复点击当前会话），:249 回调 `onSessionViewed(h)`。
    - 若从别的会话切过来（`currentSession != h`），未读位同样在 :246–247 被清掉，但走的是后续 `notifyActivated(h)`（:259，`onSessionActivated`），**不会**发 `onSessionViewed`。Wave 2 必须同时在激活/切换会话后刷新该会话标记（`MainWindow` 现有 `onSessionViewed` 在 :542–547、`onSessionActivated` 在 :618 起都会刷 tab/sidebar，沿用即可）。
- `TaskState` / `TerminalDecision` 与失败判据（`src/main/java/com/minion/core/agent/`）：
  - 字段（`TaskState.java`）：`status`（:18）、`lastFinishedAt` / `turnStartedAt`（:22，`finish` 会把 `turnStartedAt` 清 0）、`pauseReason`（:25）、`pauseCode`（:27）、`terminalDecision`（:31，public 字段）。
  - `TaskState.terminalDecision()` 方法（:235–237）：字段非空用字段，字段为空走 `TerminalDecision.legacy(this)` 现推。`TerminalDecision.legacy`（`TerminalDecision.java:227–242`）对 `running` 返回 null，对旧会话按 `pauseCode` 现推；缺 `exitCode` 时按 `"unclassified"` 归到 `UNKNOWN`（:136、:219），只有显式失败码才归 FAILED。
  - `AgentLoop.finishTurn`（`AgentLoop.java:2787–2802`）：先在 :2787 调 `turnEnd`（`turnId` 取当时的 `turnStartedAt`，:2873），:2797 `taskState.finish`（清零 `turnStartedAt` 并写 `status`/`lastFinishedAt`），:2801 `TerminalDecision.resolve(end)` 生成带 `createdAt` 的出口记录，:2802 写入 `session.taskState.terminalDecision` 字段。
  - `TerminalDecision` 常量与判断：`FAILED = "failed"`、`COMPLETED = "completed"`、`CANCELLED = "cancelled"` 等（:30–32）；`interrupted`（:64，用户停止标记）；`completed()`（:284）、`paused()`（:287–291：含 waiting_user / paused_budget / paused_no_progress / review_unknown / blocked，**不含 failed/cancelled/completed**）；`label(String)`（:308 中文标签）。
  - **为什么不直接拿 `ts.terminalDecision().terminalState` 当可信失败**：运行中它是上一轮记录，且旧会话字段为 null 时它是现推值。`SessionStatusInputs` 的保守口径：
    - 只在 `!h.running && !"running".equals(ts.status)` 且 **`ts.terminalDecision` 字段非 null**（本进程 WP21 写入或已落盘读取的真实出口记录，而非 legacy 现推）且 `terminalState == "failed"` 且 `!recorded.interrupted` 时置 `terminalFailedTrusted = true`。
    - 取消判据：`"interrupted".equals(ts.pauseCode)` 或记录为 `CANCELLED` / `interrupted` → `terminalCancelled = true`。
    - `pausedReasonKnown`：优先 `recorded.paused()`（预算/无进展/等用户/核验未知等明确出口），无 WP21 字段记录时仅对旧 `pauseCode` 为 `round_limit` / `task_budget` 且非取消的给 true 并给默认预算原因；取消不标 `pausedReasonKnown`，交回中性处理。
    - `toolOnlyError`：单次工具报错不会把 `TaskState.status` 置失败，适配器默认 false；`terminalFailedTrusted=false` 时本来就不报 FAILED。若 Wave 2 另外有工具级瞬态信号，只在会话级未判失败时作为 `toolOnlyError(true)` 传入兜底。
- 待审批与提问统计：
  - `ConfirmWaitRegistry.pendingFor(String sessionId)` 返回 **int 数量**（`src/main/java/com/minion/core/tools/confirm/ConfirmWaitRegistry.java:55–60`，无等待返回 0），另有 `snapshot()`（:63–65，`Map<String,Integer>` 只读副本）、`addListener/removeListener`（:67–73，参数 `ConfirmWaitRegistry.Listener.changed()`）。它只统计真正进入界面确认等待的次数，自动批准/非交互拒绝不计。
  - `NeedsYouCollector`（`src/main/java/com/minion/gui/NeedsYouCollector.java:45–47` 与 :69–73）：审批按 `pendingConfirms() = ConfirmWaitRegistry.pendingFor(h.id)` 生成一条 `Kind.CONFIRM` 信号（数量为 count，>0 才生成）；提问按 `h.askPending` 生成一条 `Kind.QUESTION` 信号（数量恒为 1）。也就是说审批数从 `ConfirmWaitRegistry.pendingFor(h.id)` 取，**不要**用 `NeedsYouModel.Signal` 的条数当审批条数（每会话每类型最多一条 Signal）。

### 3.2 三处入口的接法

三处共用 `SessionStatusDecision d = SessionStatusAggregator.evaluate(SessionStatusInputs.fromSessionHandle(h), UiConfig.completedReadAsDim())`，classic 分支保持原样不动：

1. **`ProjectSidebarView` 会话子行**（`src/main/java/com/minion/gui/sidebar/ProjectSidebarView.java`）
   - 现状：`RowCell.updateItem`（:319–352）:320 `StatusDot.stopPulseIn(getGraphic())`，:344 `line.getChildren().addAll(StatusDot.create(h.activityState()), name, time)`，:349–350 设置 Tooltip（含 `row.workspace`、路径、名称）。
   - modern 接法：保留 classic 的 `StatusDot` 分支；modern 分支换成自绘 12×12 槽矢量节点（使用 `-wb-mark-*` 颜色 token，无 dropshadow、无呼吸 Timeline；`kind == IDLE` 时放空占位或不显示图形但保留 12×12 间距且 `setFocusTraversable(false)`）。:349 Tooltip 在原项目路径/标题后追加 `d.getTooltipText()`（非空时），`ListCell` 或行的 `accessibleText` 合成标题与 `d.getAccessibleText()`。若仍调用 `StatusDot.create` 旧的呼吸点，复用前必须先 `StatusDot.stopPulseIn`（现有 :320 已做，保留）。
2. **旧 `SessionListView`**（`src/main/java/com/minion/gui/sidebar/SessionListView.java`）
   - 现状：`SessionCell.updateItem`（:81–157）：:84 `stopPulseIn`，:95 `Circle dot = StatusDot.create(h.activityState());`，:156–157 `HBox box` 第一个子节点是 `dot`。
   - modern 接法：modern 图形不再是 `Circle`，把局部变量声明改为 `Node mark`（classic 分支赋原 `StatusDot.create(...)` 的 Circle），`box.getChildren().addAll(mark, name, spacer, ...)` 位置与顺序保持不变； Tooltip/accessibleText 同侧栏规则。
3. **`MainWindow` 会话页签**（`src/main/java/com/minion/gui/MainWindow.java`）
   - 现状：`updateTab`（:2025–2035，:2030 设 Tooltip `workspace + " / " + title`，:2031 `updateTabStatus(t, h.activityState())`）、`addTab`（:2038–2043 同样调 `updateTabStatus`）、包级静态 `static void updateTabStatus(Tab tab, SessionHandle.ActivityState state)`（:2095–2100，内部先 `StatusDot.stopPulseIn` 再 `tab.setGraphic(StatusDot.create(state))`）。关闭/移除页签路径 :2064、:2079 也会 `stopPulseIn`。
   - modern 接法：**保留现有 `(Tab, ActivityState)` 方法原签名与 classic 行为**（`MainWindowTabStatusTest` 直接调用并强转 `Circle`），另加包级重载 `updateTabStatus(Tab, SessionStatusDecision)` 或 `updateTabMark(Tab, SessionHandle)` 供 modern 调用点选择；modern 分支先 `StatusDot.stopPulseIn(tab.getGraphic())` 换旧节点，再设置新矢量标记。页签 Tooltip 保留 `h.workspaceName + " / " + title` 前缀，追加状态说明；`tab.setAccessibleText(...)` 或 graphic 容器提供 `d.getAccessibleText()`。

### 3.3 刷新触发点（不补会漏掉「非 running 翻转」的审批/提问变化）

- 已有运行与查看刷新：`MainWindow` 的 `SessionManager.Listener`（:526–547）在 `onSessionRunningChanged` 与 `onSessionViewed` 已调 `updateTab(h)` + `refreshSidebar()`（:1952），只要 `updateTab` 里走 modern 决策即可覆盖轮次结束与查看清除。
- **缺口 1：审批开始/结束**（`SessionManager` 的 running 不变）：`MainWindow` 已有 `ConfirmWaitRegistry.Listener confirmWaitListener`（:150–155，注册于 :1430，注销于 :1449 `removeListener`），但 `changed()` 目前只调 `requestNeedsYouRefresh()` 刷徽标。**modern 分支需在 `changed()` 里额外 `Platform.runLater` 刷新页签标记与侧栏可见行标记**（如遍历 `tabs.getTabs()` 对其 userData `SessionHandle` 重算标记 + `refreshSidebar()`），保证审批数 `N` 变化和清零即时反映。
- **缺口 2：提问挂起/解除**：`MainWindow.java:607–617` 的 `onSessionAskChanged` 只刷 `inputView` 与 `runningIndicator`，**没刷 tab / 侧栏**；而 :609–610 注释明确说明提问期间 `running` 仍为 true。modern 分支必须在此回调里同样 `Platform.runLater` 触发 `updateTab(h)` 与侧栏对应行刷新。事件源头是 `SessionManager.notifyAskChanged`（`SessionManager.java:598–600`）。
- 后台/其他工作空间会话：审批与提问变化时刷新所有已打开页签最稳妥（`sessionId` 与 `h.id` 对应），列表行按当前可见 `updateItem` 自然重算；不需要新增持久化或定时器（现有 `needsYou` 1s 周期在 :1443 已存在，但标记本身应由上述事件即时驱动）。

## 4. `UiConfig` 开关汇总（`com.minion.gui.config.UiConfig`）

读取顺序：非空系统属性 → `MinionApp.config().get(cfgKey, ...)`（若 `MinionApp.config()` 为 null 或读取抛异常则跳过，不调用 `Config.load()`、不生成/触碰真实 `config.properties`）→ 代码内默认值。`clearCache()` 为无操作（方法实时读取，无缓存），测试改完系统属性可放心调用。

| 方法 | 系统属性 | 配置键 | 默认值与解析 |
|---|---|---|---|
| `styleMode()` | `minion.uiStyle` | `ui.style` | 默认 `modern`；trim + 忽略大小写等于 `classic` → `"classic"`，否则 `"modern"`。与 W1 `UiStyle.isModern()` 读同一键 |
| `completedReadAsDim()` | `minion.ui.sessionMark.completedRead` | `ui.sessionMark.completedRead` | 默认 `dim` → true；`hide`（忽略大小写）→ false；`dim` → true；其他非法值回默认 true |
| `beamEnabled()` | `minion.ui.beam.enabled` | `ui.beam.enabled` | 默认 true |
| `taskCapsuleEnabled()` | `minion.ui.taskCapsule.enabled` | `ui.taskCapsule.enabled` | 默认 true |
| `radialThemeEnabled()` | `minion.ui.radialTheme.enabled` | `ui.radialTheme.enabled` | 默认 true |
| `microMotionEnabled()` | `minion.ui.microMotion.enabled` | `ui.microMotion.enabled` | 默认 true |

布尔解析（`public static boolean parseBoolean(String raw, boolean defaultValue)`）：trim + 忽略大小写，`false`/`0`/`no`/`off` → false，`true`/`1`/`yes`/`on` → true，缺失或非法回 `defaultValue`（五个开关默认均为 true）。系统属性若为纯空白视为未设置，继续查配置。

## 5. Wave 2 现有测试保护矩阵（只读源码扫描结果）

说明：
- 「classic 固定」首选做法是让旧入口/旧方法保持 classic 行为（零改动通过），而不是去改测试；若 Wave 2 把同一个方法改成按 `ui.style` 分流，则在该测试 `@Before` 加 `System.setProperty("minion.uiStyle", "classic")`、`@After` 恢复/清除（或还原旧值），并**新增独立的 modern 测试类**，不要删改原断言来迁就新 UI。系统属性覆盖无需改 pom 或加 JVM 参数；若用 `-Dminion.uiStyle=classic` 跑定向门禁可通过 `-ExtraArgs` 传（注意 TestGate 对 `-ExtraArgs` 的安全闸与白名单限制，优先在测试 setup 里设属性）。
- 下表行号均对应本工作树基线。

### 5.1 任务点名必查的 7 个类

| 测试类与位置 | 具体断言的节点 / 样式类 / 文本 / 方法行为 | Wave 2 modern 保护策略 |
|---|---|---|
| `com.minion.gui.MainWindowTabStatusTest`（`src/test/java/com/minion/gui/MainWindowTabStatusTest.java:15–34`） | 直接调包级静态 `MainWindow.updateTabStatus(Tab, ActivityState)`；把 `tab.getGraphic()` **强转为 `Circle`**：`COMPLETED_UNREAD` 时 `isVisible()` 且含样式类 `status-dot-completed`；随后 `ActivityState.NONE` 的 graphic 仍强转 `Circle` 且 `!isVisible() && !isManaged()`（即 graphic 必须是非 null 的隐藏 Circle，不能为 null，也不能换成非 Circle）；`PAUSED_UNREAD` 同时含 `status-dot-paused` 与 `status-dot-completed` 且可见 | **首选保留方法不动**：保持 `(Tab, ActivityState)` 重载固定走 classic `StatusDot`（图形始终为 Circle，NONE 也返回不可见未管理的 Circle），modern 另设重载/入口，此测试零改动。**若必须让该方法分流 modern**：该测试属 classic 分支行为验证，setup 显式设 `minion.uiStyle=classic` 并清理，另写 modern 页签测试断言 12×12 非 Circle 矢量标记、5a/5b dim/hide、IDLE 12×12 空槽 |
| `com.minion.gui.theme.ThemeTokensTest`（`src/test/java/com/minion/gui/theme/ThemeTokensTest.java:25–80`） | 读 `Theme.WORKBENCH` 资源文本，用正则 `\.minion-workbench(\.theme-([a-z]+))?\s*\{([^}]*)\}` 抓块内所有 `-wb-[a-z0-9-]+:` 令牌：基础块令牌数 `>=40`，每个非空主题块令牌集合与基础块**完全相等**（漏令牌或多令牌都 fail）；`Theme.Variant.values()` 的 id 与样式表主题块一一对应（`graphite` 对应基础块）；首枚举为 `OBSIDIAN` label `深夜黑`，`CYBER` 为 `深空电光青`，`Theme.variant` 忽略 trim/大小写、未知/null 回 `OBSIDIAN` | **纯 CSS 令牌集合约束（与 classic/modern 无关）**：新增 `-wb-mark-running`、`-wb-mark-wait`、`-wb-mark-failed`、`-wb-mark-paused`、`-wb-mark-completed`、`-wb-mark-completed-read` 等令牌时，**必须同时写进基础 `.minion-workbench { ... }` 块和全部 `.minion-workbench.theme-* { ... }` 块**（浅主题若在独立选择器块声明而非 `.minion-workbench.theme-light` 同块，注意正则只认该精确模式）；不要在单个主题块里放其他块没有的 `-wb-*` 令牌，也不要写进已有主题块之外的 `.minion-workbench` 变体规则造成额外键。勿改 `Theme.Variant` 顺序/label。新旧模式都适用 |
| `com.minion.gui.MotionTest`（`src/test/java/com/minion/gui/MotionTest.java:12–27`） | 纯静态 `Motion.reduced(String, boolean software)`：`full` 在软件管线也 false；`reduced`、`reduced-motion`、`" REDUCED "` 在硬件管线也 true；null/`auto`/未知/`""` 按软件管线布尔返回 | **纯函数，不涉样式分支**：不要改 `Motion.reduced` 语义。现代小标记按方案在普通与 reduced 下图形完全一致，不依赖 reduced 切换形状，故测试原样通过 |
| `com.minion.gui.input.InputViewKeyTest`（`src/test/java/com/minion/gui/input/InputViewKeyTest.java:10–65`） | 静态 `InputView.keyboardMode(...)`、`buttonMode(...)` 返回 `BtnMode` 枚举 `SEND/SEND_DIM/STOP/SUPPLEMENT/ANSWER/ANSWER_DIM`；`InputView.isSendKey(KeyCode, 5个boolean)` 区分 Ctrl+Enter / Enter 模式与 Shift 修饰；`InputView.sendKeyLabel(boolean)` 精确等于 `"Ctrl+Enter"` / `"Enter"` | **纯静态方法保护**：保持方法签名、`BtnMode` 枚举值与文案不变。modern 输入舱光束（beam）是纯装饰层，不应改动键盘/按钮模式判定；无需 classic 属性 |
| `com.minion.gui.dialog.ConfirmSheetKeysTest`（`src/test/java/com/minion/gui/dialog/ConfirmSheetKeysTest.java:10–19`） | 静态 `ConfirmSheet.blocksKey(KeyCode, boolean insideCard)`：卡内 `A/DIGIT1/BACK_SPACE/DELETE/LEFT/SPACE/SHIFT/UNDEFINED` 均 false；卡外 `A` 为 true，`ESCAPE/TAB/ENTER` 为 false | **纯静态方法保护**：modern 改造确认卡外观/容器时保留 `blocksKey` 原签名与逻辑，快捷键路由继续委托它；无需 classic 属性 |
| `com.minion.gui.dialog.SettingsDialogModelFormFxTest`（`src/test/java/com/minion/gui/dialog/SettingsDialogModelFormFxTest.java:23–101`） | JFXPanel 启动 FX，反射私有静态 `SettingsDialog.modelForm(ModelConfig)` 拿 `Dialog<ModelConfig>` 并 `applyCss()`：节点 id `#model-stable-context`、`#model-context-window`、`#model-compression-preview` 存在（TextField/Label），**`#model-compression-percent` 必须不存在（`assertNull` :43）**；预览文本精确包含 `"150,000"`/`"留空"`、`"104,857"`、`"122,880"` + `"你填的 128000"`、`"窗口 × 56%"`、`"整数"`、`"8192"`，不含 `"超过"`；`getResultConverter().call(ButtonType.OK)` 写出 `stableContextTokens`/`compressThreshold`（`0.56`、`0.8`）/`maxContextTokens`；非法输入点 OK 按钮后 `dialog.getResult()` 为 null；`SettingsDialog.percentText(double)` 输出整数百分比与 `"89.5"` | **现代若只改弹窗 CSS/外框**：CSS 选择器兼容即可，勿改 `modelForm` 反射签名与上述节点 id/预览文案。**现代若重写模型表单结构或结果转换**：原测试仅验证 classic 表单 → setup 设 `minion.uiStyle=classic` 并在 `@After` 恢复（注意 `@BeforeClass` JFXPanel 在属性设置之后不影响）；同时新增 modern 模型表单测试覆盖 modern 下同样的保存契约与 id 或新 id |
| `com.minion.gui.dialog.AboutOfflineTest`（`src/test/java/com/minion/gui/dialog/AboutOfflineTest.java:7–25`） | `SettingsDialog.aboutText()` 返回恰好 3 行：第 0 行 `"Minion · 离线桌面工作台"`，第 1 行 `"应用版本：" + BuildInfo.VERSION + " · Java 8 + JavaFX"`，第 2 行 `"开发者：黄埔海关 张敏杰"`（等于 `BuildInfo.DEVELOPER_CREDIT` 且在全文只出现一次）；不含 `"V57开发版"`、`"@"`、`"联系方式"`、`"作者："` | **纯文本契约**：让 modern 关于弹窗继续复用 `SettingsDialog.aboutText()` 的 3 行文案（UI 排版可变，文案源不改），此测试无需 classic 属性即可通过 |

### 5.2 grep 引用旧状态点 / 指示器 / 任务条 / 图标 / 侧栏 / 输入框结构的其它测试

| 测试类与位置 | 具体断言的节点 / 样式类 / 文本 / 方法行为 | Wave 2 modern 保护策略 |
|---|---|---|
| `com.minion.gui.session.SessionManagerTest`（`src/test/java/com/minion/gui/session/SessionManagerTest.java:311–312, 640–674`） | `h.activityState()` 在初始/`running=true`/`completionUnread=true`/`activateSession(h)` 后分别为 `NONE/RUNNING/COMPLETED_UNREAD/NONE`；失败任务后 `PAUSED_UNREAD` 且 `completionUnread=false`；重复激活当前会话清 `completionUnread` 并只发 1 次 `onSessionViewed` | **业务层不变量**：Wave 2 不改 `SessionHandle.activityState()`、`SessionManager` 未读位语义即可原样通过；modern 显示决策另算 `evaluate`，不要篡改四态枚举或复用 `activityState` 表示已读细勾 |
| `com.minion.gui.icon.IconFactoryTest`（`src/test/java/com/minion/gui/icon/IconFactoryTest.java:11–57`） | 24 个工厂方法（`settings/gear/remove/cropSquare/filterNone/close/edit/delete/dot/help/success/error/play/check/build/chevronDown/chevronRight/timer/send/stop/attachFile/folder/fileDoc` 共 22 个图标方法加其余工厂入口，逐项见 :20–43）均返回非空 `SVGPath`、`content` 非空、含各自指定样式类（如 `icon-settings`、`running-indicator-gear`、`icon-check`、`icon-success`、`icon-error`）；`IconFactory.size(icon, 12)` 缩放为 `12.0/24.0`；`CHEVRON_DOWN_PATH != CHEVRON_RIGHT_PATH` | **API 兼容即可**：不要改既有工厂方法的样式类与路径常量；modern 会话标记建议新增专用方法（或独立矢量 `Shape` 构建器）带 `-wb-mark-*` 类，不复用/篡改 `icon-check` 等旧类语义，旧测试零改动 |
| `com.minion.gui.WorkbenchChromeFontFxTest`（`src/test/java/com/minion/gui/WorkbenchChromeFontFxTest.java:46–121`） | 手工按现有类名搭节点树（`.project-sidebar`、`.sidebar-nav`、`.project-heading`、`.project-row`、`.conversation-row`、`.sidebar-row-label`、`.sidebar-count`、`.cell-time`、`.sidebar-more`、`.topbar`、`.unified-topbar`、`.topbar-crumb`、`.topbar-worktree`、`.palette-trigger-hint`、`.palette-trigger-key`、`.workspace-top-action`、`.conversation-tabs`），挂 `Theme.STYLESHEET` + `Theme.WORKBENCH` 在 `.minion-workbench.theme-obsidian` 下断言：正文 `.log-body` 与上述 chrome 标签及 `.tab-label` 字号均为 19px；对照 `.topbar-title` 18px、非统一顶栏 `.conversation-tabs .tab-label` 15px、独立 `.workspace-top-action` 14px 不变；统一顶栏高 44px 且子节点不超高，页签高度放得下标题 | **纯 CSS 选择器兼容**：modern 修改 `workbench.css` 时保留上述选择器字号与 44px 顶栏高度规则（或把 modern 字号覆盖限定在新增容器类下，不要全局改 `.conversation-tabs .tab-label` 或 `.workspace-top-action`）；测试自建节点不依赖真实列表 cell，行内增加状态标记节点不影响它 |
| `com.minion.gui.sidebar.ProjectSidebarViewNewConversationFxTest`（`src/test/java/com/minion/gui/sidebar/ProjectSidebarViewNewConversationFxTest.java:35–133`） | 构造真实 `ProjectSidebarView`：`lookup("#sidebar-new-conversation")` 找按钮；单项目点击直接建项目不弹菜单；多项目弹菜单项文本精确为 `["✓  默认项目", "科室材料", "财务报表", "-", "新建项目…"]`；使用包级字段 `view.menuPopup`、`view.newConversationMenu(...)`、`view.refresh()` 和包级静态 `ProjectSidebarView.selectFirstItemOnEnterAtRoot(menu, root)` 键盘回车/空格/方向键行为 | **保留节点 id 与包级接缝**：不要移除/改名 `#sidebar-new-conversation`、`menuPopup` 字段、`newConversationMenu` / `selectFirstItemOnEnterAtRoot` 签名；会话行内 `StatusDot` 换成 modern 标记不影响本测试，无需 classic 属性 |
| `com.minion.gui.RunningIndicatorTest`（`src/test/java/com/minion/gui/RunningIndicatorTest.java:17–125`） | 纯静态逻辑：`ROTATING_TEXTS` 长度 2 且依次为 `"正在加载中..."`、`"可随时补充信息..."`；`COMPRESSING_TEXT` 为 `"上下文压缩中..."`；`displayText`、`pickText`、`retryText`（429/500/502/503/超时格式、body 截断 200 字）、`codeLabel`、`stripNetworkPrefix`、`bodyPart` 精确字符串 | **纯静态保护**：05 流光可替代齿轮与视觉流光，但保留 `RunningIndicator` 这些静态常量与方法及原文案；重试/压缩/外部等待文字优先逻辑不删，无需 classic 属性 |
| `com.minion.gui.RunningIndicatorTelemetryTest`（`src/test/java/com/minion/gui/RunningIndicatorTelemetryTest.java:25–151`） | JFXPanel 实例化 `RunningIndicator`：调 `setRunning/setActivity/setPhase/setCompressing/setExternalWait/setRetryProgress` 后 `textLabel().getText()` 优先级精确为：重试 > 外部等待（`EXTERNAL_WAIT_TEXT`）> 压缩（`HudState.COMPRESSING`）> 相位（`HudState.VERIFYING`）> 活动（`tool:Bash`→`执行命令中…`、`children:3`→`并行调度 3 个子Agent…`）> 默认轮换；`clockLabel()` 秒表在已运行会话上续走（`01:35`）、空闲归零且 `rateLabel()` 清空；输出速率在停止输出后消失；`setRunning(false)` 或隐藏后 `animating()` 为 false（定时器停止） | **结构与方法保护（重要）**：若 modern 直接改 `RunningIndicator` 内部 Label 结构，须保留 `textLabel()`/`clockLabel()`/`rateLabel()` 方法与上述 setter 行为；若 modern 彻底换组件树导致结构测试不适用，则原测试在 setup 设 `minion.uiStyle=classic` 跑旧 `RunningIndicator`，并新增 modern 指示器测试验证同样的状态优先级与停表 |
| `com.minion.gui.RunningIndicatorExternalWaitTest`（`src/test/java/com/minion/gui/RunningIndicatorExternalWaitTest.java:10–26`） | 实例化 `RunningIndicator`，直接强转 **`(Label) indicator.getChildren().get(1)`** 断言文本为 `EXTERNAL_WAIT_TEXT`；`setCompressing(false)` 后仍是外部等待文案；`setRunning(false)` 后 `!indicator.isVisible()`；再次 `setRunning(true)` 后文本不再等于外部等待文案 | **子节点索引敏感**：`getChildren().get(1)` 必须是主文案 `Label`！modern 若向 `RunningIndicator` 根节点插入光束节点，**插到 index >= 2 或外层叠加层**，不要插到 index 0/1；若改变子节点顺序则 setup 设 `minion.uiStyle=classic` 并补 modern 测试 |
| `com.minion.gui.TaskStripBrowserFxTest`（`src/test/java/com/minion/gui/TaskStripBrowserFxTest.java:44–205`） | 构造真实 `TaskStrip(m, Config, cb)`，反射私有方法 `refresh`、私有字段 **`summary`（强转 `Label`）** 取文本与 Tooltip：浏览器步骤在跑时摘要变为 `"任务清单 0/1 完成  当前：甲 · 浏览器操作中：click"`，Tooltip 以 `"浏览器操作中：click　（清单版本 1）"`（全角空格）结尾，步骤结束恢复；空清单时任务条始终 `!isVisible()` 且 summary 为 `""` | **字段名与摘要契约**：03 任务胶囊 modern 化保留 `TaskStrip` 的 `summary` 字段（Label）与 `refresh()` 私有方法名（反射用），或若新胶囊换成独立类则保持 classic `TaskStrip` 可选回退并在 classic 属性下测旧条，另测新胶囊；`ui.taskCapsuleEnabled` 默认 true 时注意它不要改变 `TaskStrip` 类本身的字段契约，只控制外层胶囊形态 |
| `com.minion.gui.TaskBoardEventFxTest`（`src/test/java/com/minion/gui/TaskBoardEventFxTest.java:93–217`） | 真实 `TaskStrip` + `TaskDashboard`：反射字段 `summary`（Label）与 dashboard `board`（TextArea）；空清单 `strip.isVisible()` false；提交清单下一 FX pulse 可见且 summary 精确为 `"任务清单 2/3 完成  当前：丙"`（有待确认前缀时 `"待确认 · ..."`），board 文本含 `"清单版本 1"`、`"☑ 甲"`、`"☐ 丙"`；切会话立即重画，后台会话事件不改屏 | **字段名保护**：保留 `TaskStrip` 的 `summary` 字段与可见性语义（胶囊收起态不能用隐藏 `summary`  Label 的方式实现，否则反射读到的文本虽然还在但若替换成非 Label 字段会 ClassCastException） |
| `com.minion.gui.TaskDashboardStatusStyleTest`（`src/test/java/com/minion/gui/TaskDashboardStatusStyleTest.java:22–51`） | 纯静态：`TaskDashboard.statusClass` 映射 `agent-status-running/agent-status-done/agent-status-failed/agent-status-other`；`TaskDashboard.runningFirst` 运行置顶且同 rank 稳定、不改原列表；`TaskStrip.zhStatus("running"/"returned_needs_review"/"failed_or_interrupted")` 为 `"运行中"/"待复核"/"失败/中断"` | **纯函数，CSS 类兼容**：`agent-status-*` 类名是断言值，modern CSS 若要换色请继续给这些类上色，不要改 `statusClass` 返回值；`zhStatus` 文案保留 |
| `com.minion.core.agent.TaskStripModelTest`（`src/test/java/com/minion/core/agent/TaskStripModelTest.java:41–226`） | 纯静态模型：`TaskStrip.counts/currentTitle/summaryText/clip/runningTasks/isDone/isFailed/icon/iconClass/chipText/rowLabel/progress/signature` 等，摘要精确如 `"✓ 任务清单 2/2 已完成"`、`"任务清单 1/2 完成  当前：进行中"`，图标 `"✓"`、`"✗"`、`"◐"`、`"▶"`、`"◔"` 等 | **纯函数不涉 UI 分支**：全部保留静态签名与文案，新胶囊直接复用这些方法即可，无需 classic 属性 |
| `com.minion.core.agent.TodoSurfaceParityTest`（`src/test/java/com/minion/core/agent/TodoSurfaceParityTest.java:93–126`） | 集成验证 TodoRead / SDK 事件 / StopGate 同一 listVersion；其中 :119–120 调 `TaskStrip.summaryText(...)` 断言精确等于 `"任务清单 1/3 完成 · 1 进行中  当前：正在核对乙"` | **纯静态方法**：不要改 `TaskStrip.summaryText` 的格式，无需 classic 属性 |
| `com.minion.gui.session.SessionManagerNewConversationTest`（`src/test/java/com/minion/gui/session/SessionManagerNewConversationTest.java:22`） | 仅在类注释中提到 `ProjectSidebarViewNewConversationFxTest`，正文测 `/new` 建会话业务逻辑，不触碰侧栏节点 | 无 UI 耦合，原样通过 |

### 5.3 输入框结构相关测试（接入 05 光束 / 改 InputView 容器时必看）

虽然这些类不一定都 import `InputView` 类型名于关键字检索首位，但用 Grep 搜 `InputView` 与 `field("` 发现它们直接约束输入舱内部字段、节点 id 与源码字面量：

| 测试类与位置 | 具体断言 | 保护策略 |
|---|---|---|
| `com.minion.gui.input.PlanSuggestBarTest`（`src/test/java/com/minion/gui/input/PlanSuggestBarTest.java:75–82`） | **源码字面量断言**：读取 `src/main/java/com/minion/gui/input/InputView.java` 文件文本，断言同时包含 `"frame.getChildren().addAll(planSuggestBar, "` 和 `"pendingGuideRow, composer, bottomRow);"`（对应现有 `InputView.java:307`） | **高危源码检查**：05 光束叠层**不要改写这句 `frame.getChildren().addAll(...)` 调用格式**（例如拆成多行每行一个子节点或改掉顺序变量名），光束用独立 StackPane 叠层放在 `frame` 外部或在该 `addAll` 之后再 `add`；保持这两个子串原样存在即可原样通过，无需 classic 属性 |
| `com.minion.gui.input.InputViewButtonTest`（`src/test/java/com/minion/gui/input/InputViewButtonTest.java:24–77`） | `buttonMode`/`BtnMode` 与 `buttonStyleClass` 精确字符串：`SEND`→`btn-send-full`，`SEND_DIM/SUPPLEMENT/STOP/ANSWER_DIM`→`btn-send-empty`，`ANSWER`→`btn-send-full` | modern 按钮换色请保留 `buttonStyleClass` 返回值或在 CSS 同时给 `btn-send-full`/`btn-send-empty` 上 modern 色；不要改枚举/类名返回值，无需 classic 属性 |
| `com.minion.gui.input.InputViewDockStatusTest`（`src/test/java/com/minion/gui/input/InputViewDockStatusTest.java:40–84`） | 反射字段：`dockStatusLabel`（Label，样式类含 `dock-status`）、`bottomRow`（HBox）、`sendButton`（行内最后一个子节点）、`filePool`；断言 `bottomRow` 子节点相对位置：`sendButton` 在最后，`dockStatusLabel` 在 `row.size() - 5`（下拉框左边） | modern 光束层放在 `frame` 或输入框外围，**不要往 `bottomRow` 里插子节点**改变 `size-5` 相对位置；保留上述私有字段名（或 classic 属性跑旧布局测试） |
| `com.minion.gui.input.InputViewDraftFxTest` / `InputViewNewConversationFxTest` / `InputViewRunningCommandFxTest` / `InputViewPrefillPromptFxTest`（均在 `src/test/java/com/minion/gui/input/`） | 反射私有字段 `input`（TextArea）、`filePool`（ExecutorService）、`chips`、`chipRow`、`contextRing`、`current`、`pasteSeq`、`droppedPastes`，以及私有方法 `bindSession`、`onAction`（无参）验证草稿按会话隔离、预填、新建/运行命令等 | modern 改造输入框视觉时不要删改/重命名这些字段与方法（可在原 `input` TextArea 外套装饰层，保持字段仍指向原 `TextArea` 实例）；无需 classic 属性 |

## 6. Wave 2 建议新增的现代断言方向（供后续批次参考，本包不代写）

- modern 标记图形互不相同：审批橙空心环（外径 10/线 2）、运行蓝实心圆（直径 8）、失败红叉（10×10/线 2）、暂停双竖线（各 2×10 间距 3）、完成柔绿勾（宽约 11/线 2），统一 12×12 槽、无 `-fx-effect` dropshadow、无 Timeline 呼吸。
- 优先级与未读生命周期用本包 `evaluate` 已覆盖；接 UI 后补测：未读绿勾 → `activateSession` 查看后（未读位清）`dim` 给细勾 / `hide` 给隐藏且 Tooltip 为 `已完成` → 新轮 `running` 变 true 后 `COMPLETED_READ` 不再残留 → 失败轮（`pauseUnread`）在查看后清红叉且不出现完成勾。
- 审批与提问事件（不翻转 `running`）触发页签与侧栏重算：`ConfirmWaitRegistry.begin/end(h.id)` 后审批数变化、`askPending` 与 `running=true` 并存时显示 `待回答` 而非运行圆点。
