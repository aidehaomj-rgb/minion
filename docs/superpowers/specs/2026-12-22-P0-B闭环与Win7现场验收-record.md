# P0-B 桌面与浏览器动作闭环、Win7 现场验收记录与运行手册

日期：2026-12-22 · 基线提交 `0c753e92b1643b9909315f27a94c1eaedf297122`（2.4.32）+ E0 cherry-pick（`com.minion.core.action` 事件契约）

## 1. 范围与边界

- 只做 Win7 桌面（UIA/Win32 通道）与内置 Chrome（CDP 通道）动作闭环、错误三态分类与默认配置说明对齐；**不改 `AgentLoop` 内部状态机、不绕过 `ToolExecutionGuard` / `ConfirmGate` / `BrowserReliability` 人工接管与不确定闩锁 / 桌面 `ComputerUseAuditor` 与后台白名单**。
- 事件统一产出 E0 `com.minion.core.action.ActionEvent`（`ActionStatus.NOT_SENT / OBSERVED / UNKNOWN / VERIFIED`），通过可选 `Consumer<ActionEvent>` 监听器发送（默认 `null` = no-op）。B 不依赖 A/C 的实现。
- **没有新增任何工具 action 名**；`BrowserAction` 与 `Window` 常驻 `description()` 与 schema `properties` 键集完全未变（`M1SchemaSlimmingTest`、`BrowserActionHelpTest` 原样通过）。
- `UiaBridge` PowerShell 脚本、`UiaDaemon` 10 槽协议、`daemonScript()` 长度**一行未改**（脚本仍纯 ASCII、PS 2.0 兼容、≤11000 字符）。所有桌面回读都在 Java 侧组合既有只读接口（桥返回的 `toggle:…` / `select:…` / `range:…` 回读字段与 Win32 `WM_GETTEXT`）完成。
- 浏览器与桌面 `expectedVersion` / `observationId` **默认严格拒绝语义保持不变**；重观察走显式 `reobserve=true` 可选路径或 `ComputerBatch` 闭环路径（由 `closedLoopDiagnostics` 控制，关闭即回基线）。

## 2. 新增类与挂载点

### 2.1 浏览器（`core/tools/browser`）

- 新增 `BrowserClosedLoopSupport`：
  - 写动作集合：`click / type / select / select_option / check / uncheck / clear`。
  - 纯逻辑：`crossTabProblem`、`staleEpochProblem`、`decideReobserve`、`valueMatches`、`passwordReadbackOutcome`（密码只回非空布尔，摘要/事件绝不出现密码值）、`extractTicket`（从回执文本提取票据/回执号）、`Outcome`（三态 `readback=verified|uncertain|not_sent` ↔ `ActionStatus` 映射与 `ActionEvent` 构造）、`classifyFailure`（门禁/接管/参数/stale 拒写 → `NOT_SENT`；超时/断连/不确定闩锁 → `UNKNOWN`；弹窗打断已发动作 → `OBSERVED/UNKNOWN`；绝不自动重发非幂等动作）。
  - `finish(...)`：在会话锁内对写动作回执追加**独立 `closedLoop` JSON 键**（JSON 回执）或 `\n[closedLoop] {...}` 行后缀（纯文本拒绝），原 JSON 键与文本前缀不动；向监听器发出 `ActionEvent`（`attributes` 含 `targetId`、`frame`、`readback`、`observationEpoch`、`reobserved` 等）。
- `BrowserSession` 只加了三处观察代数与两个只读包方法：
  - `observationEpoch`（`AtomicLong`）：快照生成、主框架导航、`noteTabUrl` 地址变化与快照失效时递增；公开只读 getter `observationEpoch()`。
  - `readbackRefNode(String ref)`（只读）：在 ref 所属 frame 会话上按 `backendNodeId` 解析节点并读取 `value/checked/valueLength/password/url`（密码只回 `***` 掩码与非空，不回传明文），用于独立业务读回。
  - `reobserveRef(String ref)`（只重观察不动作）：先过原 `assertAutomaticAllowed()` 与 `policyRefusal()` 站点清单门禁，重拉一次 `ax_snapshot`，在**同 frame** 按 `role` + `name` 匹配未禁用候选，恰好 1 个才返回新 `ref` + `expectedVersion`，0 个/多个/disabled 都回 `ok=false` 与 `candidateCount`。
- `BrowserActionTool` 挂载：
  - 配置来源默认取 `manager.config()`（`BrowserPlugin` 同一实例，改 tools.json 即生效），也可 `setClosedLoopConfig(BrowserConfig)`；监听器 `setActionEventListener(...)`、`setTaskRevision(long)`；`setActionEventListener` 不影响默认行为。
  - 动作页签绑定：动作开始时计算 `actionTabId`（显式 `targetId` → 会话 handle 绑定 → 当前页签），`reobserve` 与 `finish` 读回通过 `session.onTab(actionTabId, ...)` 在目标页签上执行后再恢复原页签——避免 `withHandle`/`onTab` 恢复现场后回读探针串到别的页签。
  - 跨页签保护（`closedLoopDiagnostics=true` 且写动作）：`expectTargetId` 非空且与页签当前目标不一致（或与显式 `targetId` 冲突）→ `errorWithoutSideEffects` 返回「跨页签保护：目标页签已变化…未发出动作」（`noSideEffect=true`，`NOT_SENT`）；`expectedObservationEpoch` 过期 → 默认 NOT_SENT，`reobserve=true` 时走一次受控重观察。
  - 受控重观察（`reobserve=true`）：默认严格路径先在 `axContext`/`r.act` 预检干净失败（`stale_ax_snapshot`/`stale_page`/`ref 不存在`/`观察标识已过期`，原报错文本不变）；随后只做一次 `reobserveRef`（ref 路径，重挂新 ref 与新 `expectedVersion` 并重新过 `guardDangerousClick` 危险确认门禁后调原 `onPage` 一次）或一次唯一性 `probe`（选择器路径，候选非 1 或不可交互/disabled 直接 `NOT_SENT` 拒写），**绝不盲点第一个、绝不退化坐标点、绝不自动重发**。
  - `help` 的 `FORM_HELP` 文本说明 `reobserve` / `expectTargetId` / `closedLoop`（不进 schema 键集）。

### 2.2 桌面（`core/tools/computeruse`）

- 新增 `DesktopIntegrityClassifier`（UIPI/完整性分类，全部 Win32 查询经 `IntegrityPeer` 接口可注入）：
  - 枚举字符串稳定：`SAME_INTEGRITY_OK`、`UIPI_TARGET_ELEVATED`、`INTEGRITY_UNKNOWN_ACCESS_DENIED`、`WINDOW_HUNG`、`WINDOW_MINIMIZED_BACKGROUND_UNSUPPORTED`、`SESSION_LOCKED_OR_RDP`。
  - 默认 `Win32Peer` 使用纯 core JNA（不依赖 jna-platform）声明 `advapi32 OpenProcessToken / GetTokenInformation(TokenElevation=20)`、`kernel32 OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION=0x1000)` 与 `GetCurrentProcess`、`shell32 IsUserAnAdmin` 兜底；`GetLastError` 区分 `ERROR_ACCESS_DENIED(5)` 与其它原因；句柄 `finally` 关闭、所有异常内部吞掉转 `UNKNOWN`，绝不抛未捕获异常。锁屏信号默认 peer 不伪造（返回 false），可由现场 peer 提供。
  - 拦截策略：`UIPI_TARGET_ELEVATED`、`WINDOW_HUNG`、`WINDOW_MINIMIZED_BACKGROUND_UNSUPPORTED`、`SESSION_LOCKED_OR_RDP` 恒拦截（`NOT_SENT`、`noSideEffect=true`、提示留人工接管、绝不回退坐标点击）；`INTEGRITY_UNKNOWN_ACCESS_DENIED` 默认在 `blockUnknown` 开启时拦截（`WindowTool.integrityBlockUnknown` 默认 `false` 防止虚构 pid 误伤既有单测，`setIntegrityPeer(...)` 自动开启供测试；生产 `ComputerUsePlugin` 对真实窗口置 `true`）。
- 新增 `DesktopClosedLoopSupport`：
  - `CancelGate`：`AtomicBoolean cancelled` + `AtomicLong cancelTimestampNanos`，`cancel()` 先记时间戳再置标志、幂等，`reset()` 恢复；即使 `closedLoopDiagnostics=false`，取消保护仍生效（直接返回 `errorWithoutSideEffects`）。
  - `Metrics`：线程安全计数器——`backgroundActivationCount`（后台动作发起线程执行前台激活/置前调用次数，白名单后台路径恒 0）、`backgroundForegroundChangeCount`（后台写前后前台指纹变化次数，用于区分目标程序自行抢焦点）与 `coordinateFallbackCount`（**闭环路径自动从 UIA/后台降级到物理坐标点击的次数**，闭环路径恒 0；用户显式调用的前台 `click_control` 或基线非后台 `ui_invoke` 缺 InvokePattern 的既有行为不属于闭环自动降级，不计入该指标）。附 `toJson()`。
  - 纯判定：`bridgeFailureStatus`（桥超时/不完整 `complete=false` 或模式调用中途异常 → `UNKNOWN`；模式缺失/只读/越界/身份预检 Fail → `NOT_SENT`）、`toggleReadbackState`、`selectedReadback`、`valueWriteOutcome`（只输出长度与一致布尔，不重复输出长文本）、`Outcome`（`toActionEvent` + `attach`/`attachSuffix` 追加独立 `\n[桌面闭环] readback=… status=… integrity=… summary=…` 后缀并保原前缀与 `ok`）。
- `ComputerUseSession`：只新增 `cancelGate()` 与 `closedLoopMetrics()` 两个线程安全协作者 getter（不改原有 pause/uncertain/resume/authorize 状态机）。
- `WindowTool` 挂载：
  - `execute` 非只读入口先查 `session.cancelGate()`（取消返回 `NOT_SENT` + `noSideEffect=true`；真实触发源为 Esc/急停 `SessionLifecycle.interrupt` → `ComputerControl.emergencyStop` → `stopExecution`，只在新非自动用户回合 `prepareTurn` → `ComputerControl.beginUserTurn` 复位，2026-12-22 P2-5）；控件动作仍走原 `CONTROL_ACTIONS`/`BACKGROUND_ACTIONS` 白名单与 `GA_ROOT` 归属限制。
  - 写前 `isHung`/`healthProblem` 基线检查保持原文本与顺序，随后做 `DesktopIntegrityClassifier` 检查（拦截时 `UIPI_…` 分类码进入失败文本、后缀、`row.integrity` 与 `ActionEvent.attributes.integrity`）。
  - 写后读回（`postActionReadback=true`）：`ui_set_value` ValuePattern 非密码且带 Win32 hwnd 时以 `WM_GETTEXT` 回读比对预期；`WM_SETTEXT`/`EM_REPLACESEL` 沿用基线读回结果分类 `VERIFIED`（不一致 `UNKNOWN`）；密码控件**绝不调用 `text.get` 回读、绝不回显密码**，分类 `OBSERVED`（`isPasswordField=true` 属性，摘要只说明密码框不回读）。`ui_toggle` 解析 `ToggleState` 回读合法则 `VERIFIED`；`ui_select`（SelectionItemPattern）`IsSelected=true` → `VERIFIED`、`false` → `UNKNOWN`（不自动重选）；`ui_set_range` 保持原数值核验（通过 `VERIFIED`、不一致原 `ok=false` + `UNKNOWN`）；`ui_invoke` 或 Win32 `CB_SELECTSTRING`/`BM_CLICK` 通道无法独立确认业务终态时如实标 `OBSERVED`（「已发出（已观察到调用返回）/业务效果待确认」）。
  - 同 hwnd 过期重观察（`reobserve=true`；`ComputerBatch` 只在步骤未显式传 `reobserve` 时默认补 `true`，显式 `reobserve=false` 或非布尔值不覆盖、严格拒写，2026-12-22 P2-5；用法同时见 `ui_tree` 尾部操作提示行与批次回执 `hint` 字段，不占 schema token 预算）：`treeMismatch`/`entry==null`/`validate(Background)` 无效或桥报 `控件已变化` 时，在同一目标 hwnd 上调一次既有 `ui_tree`（`prune=false`），按归一化 `runtimeId`+`sameControlKind` → `automationId`+`typeId`+`className` → `name`+`controlType`+`className` 优先级找候选，**恰好 1 个且 enabled 且窗口 `IsWindow` 未失效/未假死/与 `batchHwnd` 一致**才换绑新 `@cN` 与新 `observationId` 执行一次并在回执注明 `reobserved=true`；0 个/多个/disabled/换 hwnd → `NOT_SENT` 拒写，绝不坐标兜底。步骤失败原因与回执同时写入 `integrity` 分类。
- `ComputerBatch` 挂载（只小改编排入口，所有步骤仍调原工具与审计）：
  - 批次强单窗绑定 `boundHwnd` 只在调用方显式传顶层 `hwnd` 参数时生效（不再用首个带窗口观察步骤的 `targetHandle` 推断，避免误拦跨窗合法写，2026-12-22 P2-5）；`boundObservationId` 只取显式顶层 `observationId`。顶层 `hwnd` 与顶层 `observationId` 都未放进 `ComputerBatch.schema()` 的 `properties` 键集（保持基线 `steps`/`returnState`/`returnHwnd`），但 `execute` 仍支持显式顶层 `hwnd`/`observationId` 绑定；未传顶层绑定时跨窗各步由 `WindowTool` 自身的观察与窗口核验把关。
  - 每步写动作执行前核验：CancelGate（置位即把当前步标 `failed/noSideEffect` + 其余 `not_executed`，整批 `status=cancelled`，发 `NOT_SENT` 事件，桥派发为 0）；步骤 `hwnd` 或 `observationId` 对应窗口与批次绑定 `hwnd` 不一致、或显式绑定 `observationId` 不匹配 → 步骤 `failed/noSideEffect=true`（`BATCH_BINDING_REJECTED`）即停，后续 `not_executed`。
  - 步骤失败行把工具后缀中的 `integrity` 分类码写入 `row.integrity`，失败原因原样保留在 `row.output`。

## 3. 配置开关与回滚（tools.json，不进 config.properties / FeatureFlags）

| 配置段.键 | 默认值 | 作用 | 关闭后回滚行为 |
|---|---|---|---|
| `browser.postActionReadback` | `true` | 写动作后独立只读业务回读并核对 | 开 `closedLoopDiagnostics` 但关它时：不做值读回，事件标 `OBSERVED` 并注明读回开关已关 |
| `browser.closedLoopDiagnostics` | `true` | 浏览器跨页签/观察保护、`closedLoop` 块、三态 `ActionEvent`、`reobserve` 路径 | 恢复基线动作路径：无 `closedLoop` 块、不发 `ActionEvent`；审批与接管/不确定闩锁照常生效 |
| `computerUse.postActionReadback` | `true` | 桌面 UIA 写后业务回读后缀与 `VERIFIED` 判定 | 关闭时不做新读回判定，原前缀与 `ok` 不变（诊断仍开时后缀标 `OBSERVED`） |
| `computerUse.closedLoopDiagnostics` | `true` | 桌面闭环后缀/事件、UIPI 写前拦截与自动重观察 | 关闭时恢复基线控件动作文本（无 `[桌面闭环]` 后缀、不发事件）；**CancelGate 取消保护、审批、`ComputerUseAuditor` 接管/不确定阻断与后台白名单仍生效** |

既有浏览器与桌面出厂默认值未改：`BrowserConfig.enabled=true`、`evalEnabled=false`、`screencast=true`、`auditEnabled=true`；`ComputerUseConfig.enabled=false`、`borderOverlayEnabled=true`（仅桌面启用且环境匹配时生效）、`multiMonitorEnabled=false`；用户显式保存到 `tools.json` 的值不覆盖（见 `ConfigDefaultsVisibilityTest` 双路径测试）。旧 `tools.json` 缺少新键时 Gson 字段初始值回落 `true`。

## 4. B4 默认说明对齐清单

- `src/resource/config.properties`（`browser.subagent.auto` 注释）：把「浏览器插件默认是关的」改为「浏览器插件在 `tools.json browser.enabled` 里出厂默认启用（`BrowserConfig.enabled=true`，用户显式保存的 `enabled=false` 不覆盖），桌面 `computerUse` 插件出厂默认关闭」，未改任何默认值数值。
- `README.md`：修正过时「浏览器插件本身仍默认关闭」与 MCP 一节「需在设置页启用才可用」表述；浏览器配置块按 `BrowserReadmeDefaultsTest` 规则补入 `postActionReadback=true` 与 `closedLoopDiagnostics=true`；Computer Use 节补一条桌面闭环回执后缀与 `computerUse.postActionReadback` / `closedLoopDiagnostics` 开关说明。
- `docs/ARCHITECTURE.md`：修正 BR11 段末 `` `enabled` 默认仍是 false `` 的旧句并注明当前出厂 `browser.enabled=true`；末尾追加 P0-B 架构说明。
- 静态无 JavaFX 文案入口：`BrowserConfigDialog.defaultsSummaryText(BrowserConfig)`（`public static`）与 `ComputerUseInfoDialog.defaultsSummaryText(ComputerUseConfig)`（`static`），并挂入各自弹窗展示 Label；由纯 JVM `ConfigDefaultsVisibilityTest` 断言与 `BrowserConfig`/`ComputerUseConfig` 默认字段一致。

## 5. 本机已实测结果（Windows 11 开发机）

- 离线工具链：JDK 8（任务 `.tools/jdk8`）+ Maven `-o` + 本地 `m2` 仓库；未新增第三方依赖；未改版本号、未出包、未 push。
- 无头真实 Chrome 159（`--headless=new`、独立临时 `user-data-dir`、空闲端口、回环 `BrowserFixtureServer`、结束销毁进程并删临时目录）：
  - `BrowserFixtureRegressionTest` 基线 8 页回归 8/8 通过。
  - `BrowserClosedLoopBenchTest` 6 个场景各 n=10：全部 10/10（100%）达成目标，跨页签误写 = 0，iframe 写错 frame = 0，接管后自动写入 = 0（50 次写尝试 100% `NOT_SENT` 且页面 `window.__businessWrites` 与 `/__report` 双重核对增量为 0，模型 `resume` 不解锁 `userTakeover`），歧义重观察 0 误写（`候选数=2` 拒写 `NOT_SENT`），陈旧标识严格路径 `NOT_SENT` 与 `reobserve=true` 唯一重观察路径均诚实无重复提交，下载 `download_wait` 大小稳定核验 `passed` 且危险 `.exe` 后缀按既有 `BrowserDownloadGuard` 取消不落盘。
  - 实测版本为 `159.0.8154.59`（最终一轮 6 场景全部 10/10、达成率 100%、误写 0、接管后自动写 0、跨页签误写 0、误拦 0）。各场景 p95（动作+读回）/等待 p95（ms）：iframe 重复标签 19/—、导航过期标识 29/—、弹窗 161/5、接管后禁写 18/—、下载稳定与危险后缀 790/674（下载等待 ≤2s 达标）、双 tab 隔离 14/—。全部指标落盘在 `target/p0-b-browser-bench/browser-closed-loop-bench.{json,md}`，跑测试时由 `RealChrome.version` 自动填入实测版本。最终一轮还包含 1 个开关回退用例（`BrowserClosedLoopBenchTest` 共 `Tests run: 7, Failures: 0, Errors: 0`）。
- 最终代码离线 Maven 全量回归（155 个测试类，含 E0 4 类 23 项、`BrowserFixtureRegressionTest` 8/8、M1/Help/README/ConfigFact/ToolStore/ToolSchemaContract 守卫与新增 8 个测试类）：`Tests run: 1246, Failures: 0, Errors: 0, Skipped: 5`（5 跳过全部为 `Win7DesktopFieldAcceptanceTest` 的 `fieldTest` 未开启 Assume），surefire XML 汇总与日志一致，BUILD SUCCESS。
- 桌面替身单测（`DesktopIntegrityClassifierTest` 5、`DesktopClosedLoopSupportTest` 4、`WindowToolClosedLoopTest` 6、`ComputerBatchClosedLoopTest` 4）：假 UIA 桥、假 `ControlText`、假 Win32 预检与假 `Clicker` 全程零真实鼠标移动/窗口激活。
  - 取消后连续 200 次写尝试 200/200 `NOT_SENT`，底层桥写请求 / `WM_SETTEXT` / 后台 Win32 消息派发增量均 == 0，取消后单次禁发拒绝延迟 **p95 实测 < 1ms**（最终一轮实测 `perActionRejectP95Ms=0.0288ms`、最大 `0.256ms`，门槛 ≤300ms）；实测值写 `target/p0-b-desktop-closed-loop-metrics.json`。
  - 后台白名单路径 `backgroundActivationCount == 0`、`coordinateFallbackCount == 0`；目标程序自行抢焦点时 `backgroundForegroundChangeCount` 单独 +1 且基线提示保留。

## 6. Win7 SP1 x64 现场验收套件（未在 Win7 实机跑过，严禁拿 Win10/11 冒充）

### 6.1 套件构成与前置条件

- JUnit 类：`src/test/java/com/minion/core/tools/computeruse/Win7DesktopFieldAcceptanceTest.java`
  - 默认在 `mvn test` 全部 `Assume` 跳过（5 项 `Skipped`）；只有 `-Dminion.win7.fieldTest=true` 才执行，且要求 Windows、非 Headless、`Win32Gui.available()`。
  - 指纹记录：`java.version`、`java.runtime.version`、`os.name`、`os.version`、`os.arch`、`isWin7Sp1ByVersion`（`os.version` 以 `6.1` 开头才是 Win7）、`$PSVersionTable.PSVersion` 实测值（启动现场 `powershell.exe` 查询）与 `ChromeLauncher.detect()` 摘要。
  - `suiteClaim` 保护：非 `6.1` 系统即使强行打开 `fieldTest` 跑，报告也只写 `NON_WIN7_HOST_SELF_CHECK_NOT_WIN7_PROOF`，绝不标 Win7 验收通过。
  - 独立记录器：自带 JNA `User32Ext`（不经 `WindowTool` 字段），直接读 `GetForegroundWindow()`、`WM_GETTEXT`、`CB_GETCURSEL + CB_GETLBTEXT` 核对真实落值/选中项与前台句柄变化；所有 `WindowTool` 注入**禁止物理点击的 guard `Clicker`**（任何坐标降级尝试立即抛错并计数）。
  - 覆盖 5 个用例方法：
    1. `notepadBackgroundUiSetValueWithIndependentRecorder`：拉起全新 `notepad.exe`（按 `ProcessCleanup.pidOf` 取 PID、`EnumWindows` 定位该 PID 顶层句柄，不猜标题），默认 100 次后台 `ui_set_value`（`-Dminion.win7.actionIterations` 可调），独立 `WM_GETTEXT` 核对；目标：成功率 ≥95%、p95 ≤1.5s、前台 HWND 变化数 = 0、坐标降级 = 0、激活调用 = 0。
    2. `win32StandardComboBoxSelectWithIndependentReadback`：由 `tools/win7-field-controls.ps1` 用 `CreateWindowExW` 创建纯 Win32 `"ComboBox"` 类标准下拉框（项 `ItemAlpha/ItemBeta/ItemGamma`），`Window` 后台 `ui_select`（走既有 `CB_SELECTSTRING + CBN_SELCHANGE` 通道）后用 `CB_GETCURSEL`/`CB_GETLBTEXT` 独立核对；目标：10/10 选中正确、p95 ≤1.5s、零坐标降级。
    3. `winFormsDialogComboBoxSelectionIndependentReadback`：拉起 WinForms `Form` + `ComboBox`（下拉项 北京/上海/广州）对话框，后台 `ui_select` 后用独立 `CB_GETCURSEL`/`CB_GETLBTEXT` 核对；目标：成功率 ≥95%（10 轮即 10/10 才判 PASS，报告同时记录实际 `independentSelectedVerified` 数）、p95 ≤1.5s。若子句柄找不到标 `NOT_RUN` 并跳过，不伪造 PASS。
    4. `elevatedAdminWindowClassifiedAsUipiTargetElevated`：需要以管理员身份运行的记事本 PID（`tools/run-win7-cua-bench.ps1` 会尝试 `Start-Process notepad.exe -Verb RunAs` 拉起并传 `-Dminion.win7.elevatedPid`）。要求**当前 Java/PowerShell 为非提权账户**（自身也提权时标 `NOT_RUN` 并跳过）：断言分类 `UIPI_TARGET_ELEVATED`、`WindowTool` 写前拒绝（`NOT_SENT`、`noSideEffect=true`）、UIA 写请求派发增量 == 0、独立 `WM_GETTEXT` 文本未变。未提供 PID 或 UAC 被拒绝时明确标 `NOT_RUN`，不伪造 PASS。
    5. `thirtyBoundaryNegativesAndEscCancelLatency`：30 个边界负例（6 轮 × 5 类：过期 `observationId`、`click_control` 带 `background=true`、`background` 数组非标量、`CancelGate` 取消后写、最小化窗口后台写且不自动还原），独立核对目标文本与前台焦点未变、桥写派发 == 0；随后取消后 100 次写尝试核对禁发 p95 ≤300ms、底层桥派发增量 == 0。
  - 输出：`${minion.win7.reportDir}/win7-field-acceptance.{json,md}`，脚本另写 `runner-env.json`（含现场 PS 版本、OS 原始版本号、是否 64 位、是否 6.1 版本）。

### 6.2 现场运行步骤（Win7 SP1 x64 + JDK 8 + PowerShell 2.0+）

前置准备（离线完成，不在现场机联网装包）：
1. 安装/解压 JDK 8（含 JavaFX）与 Maven，离线 Maven 本地仓库（含项目依赖与 surefire 插件）已就位；仓库工作树已含本分支代码并完成过一次离线构建（`mvn -o compile`）。
2. 从**普通非管理员（未提权）PowerShell** 运行（UIPI 对照必须非提权；检查方法：`[Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()` 的 `IsInRole(Administrator)` 为 `False`）。
3. 用 `powershell.exe -NoProfile -Command '$PSVersionTable.PSVersion'` 确认 PowerShell 版本（PS 2.0 脚本已做语法与 `$MyInvocation` 兼容处理，`win7-field-controls.ps1` 纯 ASCII 避免 PS 2.0 无 BOM 编码歧义）。

运行命令（在仓库根目录；`tools/run-win7-cua-bench.bat --help` 可查看帮助）：

```bat
tools\run-win7-cua-bench.bat ^
  -OutputDir C:\minion-accept\win7-field ^
  -JavaHome C:\tools\jdk8u222 ^
  -MavenCmd C:\tools\maven\bin\mvn.cmd ^
  -MavenRepo C:\offline-m2\repository ^
  -Chrome109Path C:\tools\chrome109\chrome.exe ^
  -Iterations 100
```

- 只跑桌面部分：加 `-DesktopOnly`（或不传 `-Chrome109Path`）；不拉起管理员记事本则加 `-SkipElevatedWindow`（此时跨权限用例如实记 `NOT_RUN`）。
- 脚本结束时清理它拉起的子进程；若 `notepad.exe` 以更高权限运行导致普通 PowerShell 无法结束它，脚本会打印 `Warning` 提醒人工关闭，不会隐瞒残留。
- 也可绕过 runner 直接执行桌面 JUnit（管理员记事本需先手工启动并查出其 PID 传入）：

```bat
mvn -o test -Dtest=Win7DesktopFieldAcceptanceTest -Dminion.nativeTests=false -Dminion.win7.fieldTest=true ^
  -Dminion.win7.reportDir=C:\minion-accept\win7-field -Dminion.win7.actionIterations=100 ^
  -Dminion.win7.elevatedPid=<管理员记事本PID> -Dmaven.repo.local=C:\offline-m2\repository
```

- 分层扩展（遮挡 / 锁屏 / RDP 重连）：当前脚本自动化「正常、最小化、跨权限拒绝、假死/白名单拒绝」层；遮挡（`PrintWindow`/后台 UIA 不需前台但部分 Win32 消息受窗口状态影响）、会话锁屏与 RDP 断开层需要现场人工将目标窗口遮挡、锁屏（Win+L）或断开 RDP 后在同一非提权控制台会话观察 `WindowTool` 拒绝与分类（锁屏层默认 Win32 peer 不伪造 `isSessionLocked`，需现场接入锁屏探针或在人工会话锁屏时核对工具返回 `NOT_SENT`/`UNKNOWN` 且无强写）。这些层在报告里单列人工核对，不从普通层推断通过。

### 6.3 Chrome 109 独立 profile 验收命令

本包浏览器 bench 与基线回归类均支持系统属性 `-Dminion.browser.chrome=<chrome.exe>`（`ChromeLauncher.detect()` 第一顺位）指向 Chrome 109 便携版：

```bat
mvn -o test -Dtest=BrowserFixtureRegressionTest -Dminion.browser.chrome=C:\tools\chrome109\chrome.exe -Dmaven.repo.local=C:\offline-m2\repository

mvn -o test -Dtest=BrowserFixtureRegressionTest,BrowserClosedLoopBenchTest -Dminion.nativeTests=false -Dminion.browser.chrome=C:\tools\chrome109\chrome.exe -Dmaven.repo.local=C:\offline-m2\repository
```

或直接用现场 runner（同时跑桌面 + 浏览器）传 `-Chrome109Path C:\tools\chrome109\chrome.exe`。浏览器测试自身已由 `RealChrome` 强制 `--headless=new`、新建临时 `user-data-dir`、空闲调试端口、关闭后台联网参数、只访问 `127.0.0.1` 夹具页并在结束后销毁进程与临时目录。若内网 OA 页面必须人工登录 SSO/UKey，先用 `Browser` 非附着/附着流程由人工登录后运行基线；测试夹具页无需登录，全程离线。

## 7. 未实测清单（开发机 Win11 不具备条件）

1. **Win7 SP1 真机/VM 实测**：未实测（缺 Win7 SP1 环境）。套件与脚本：`Win7DesktopFieldAcceptanceTest`、`tools/run-win7-cua-bench.ps1`、`tools/run-win7-cua-bench.bat`、`tools/win7-field-controls.ps1`，步骤见本文第 6 节。开发机只做了 PowerShell AST 静态解析（0 错误）、脚本纯 ASCII 校验与 `.bat --help` 帮助自检，未在本机执行现场窗口操控。
2. **Chrome 109 独立 profile 真机验收（含桌面交互/多进程 iframe）**：未实测（本机只有 Chrome 159，无 Chrome 109 二进制）。运行命令见第 6.3 节，也可在 Win7 现场 runner 里用 `-Chrome109Path` 一键跑。
3. **真实跨完整性（UIPI）管理员窗口现场效果**：本机只做注入假 `IntegrityPeer` 单测，未在真实「非提升 Minion vs 管理员记事本」现场窗口上跑 UIA 写入拦截与 UAC 提权拉起流程。用现场套件 `elevatedAdminWindowClassifiedAsUipiTargetElevated`（或第 6.2 runner）验证。
4. **真实内网 OA SSO/UKey、验证码、Vue3/WebComponents 自定义控件与 PS 2.0 常驻 UIA 桥长稳**：不在本开发机环境，未实测；`UiaBridge` 脚本与 `UiaDaemon` 10 槽协议本包未改。
5. **物理键盘 `WH_KEYBOARD_LL` Esc → 全局中断链路**：本包未改既有 `PhysicalEscHook` / `SessionManager.emergencyStopAll` 全局中断行为（含报告 03 提到的「开桌面插件时任意软件按 Esc 会中断全部会话」既有行为）；本地可测部分以 `DesktopClosedLoopSupport.CancelGate` 原子闸实测（置位后新写动作 p95 <1ms 拒绝、底层桥派发 0）。真机键盘钩子到 `CancelGate` 的直接联动未接线，列为后续确认项；现场套件按 `session.cancelGate().cancel()` 与 `WindowTool`/`ComputerBatch` 入口实测取消禁发。
6. **原生 `*NativeTest`（真实记事本/真实桌面输入）**：开发机未作为核心证据运行（本机既非 Win7，也会真动用户桌面）；离线回归统一传 `-Dminion.nativeTests=false` 触发其内置 `Assume` 跳过（`pom.xml` 默认 surefire 不排除 `*NativeTest`，但其代码内检查该属性），核心证据全部由可注入替身单测与无头 Chrome 夹具承担。
