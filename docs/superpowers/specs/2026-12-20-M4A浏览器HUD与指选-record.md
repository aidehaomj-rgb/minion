# 2026-12-20 M4-A 浏览器实时 HUD / 指选元素 / 弹窗与文件抽屉 / 视觉回执局部裁切 实施记录

- 任务：M4-A（task `task_39ce1f7f70dc`，dispatch `ctx_9425c380e210`）
- 分支：`zhangminjie/m2-browser-perception`
- 基线：`26786ba2 docs: M2 余项实施记录与 README/ARCHITECTURE/CLAUDE/待完善清单同步`
- 日期：2026-12-20
- 约束：JDK 8 + JavaFX 8、离线 Maven、零新增依赖、不改版本号、不 push / 不合并 / 不改既有默认行为与安全边界；core 不依赖 gui / JavaFX；未实测项如实列出。

## 1. 实现内容

### 1.1 实时视觉 HUD（透明穿透 Canvas、66ms 节流、1.5s 后淡出）

- **纯 Java 模型（`core/tools/browser`，无 JavaFX）**
  - `ActivityThrottle`：默认 `INTERVAL_MS = 66`，有界队列（默认 64 条）、队列满丢最旧；`offer` 只入队不等待；后台守护线程 `minion-browser-activity` 按 66ms 取事件，同一窗口内多条事件合并成最新一条；`pollDue()` 可注入假时钟做确定性单测；关闭 / 移除监听时停止线程并清空队列。
  - `BrowserActivity`：事件形状 `{action, targetLabel, cssRect:{x,y,width,height}, cssPoint:{x,y}}`；`targetLabel` 不进密码 / 输入的新值，统一去控制符 / 零宽 / BiDi、压空白、截断 32 字；`statusCapsuleText()` 生成如 `Agent: 正在点击「查询」`。
  - `BrowserHudModel`：纯状态与几何——显示 1.5s（`HOLD_MS = 1500`）后 0.3s（`FADE_MS = 300`）线性淡出；CSS 视口目标框 / 光标点按 ImageView `preserveRatio` 内容区（与 `BrowserInput.map` 同一套换算）映射到 Canvas 像素；脉冲相位只按时间计算，不 sleep。
- **BrowserSession 广播**：新增 `ActivityListener`、`addActivityListener` / `removeActivityListener` / `broadcastActivity` / `close()` 清理；事件进 `ActivityThrottle` 异步投递，监听者抛异常不拖垮节流线程；没有监听者时不入队、不启动线程。动作挂点覆盖 ref 路径 `accessibilityAction` / `accessibilityFormAction`、选择器路径 `BrowserReliability.act` / `formAction`、整页 `scroll`、视觉坐标动作（`xy_click` / `xy_doubleclick` / `xy_rightclick` / `xy_drag` / `xy_scroll`）；事件携带当前页签 targetId，面板按当前镜像目标过滤。
- **BrowserDockPane HUD 层**：在 `StackPane stage` 最上层叠 `Canvas`（`setMouseTransparent(true)`、`setManaged(false)`），跟 stage 尺寸变化重绘；`Timeline` 每 50ms 刷新（非阻塞），先画目标框半透明高亮 + 脉冲虚拟光标点 + 左上角深色状态胶囊，再在指选时叠蓝色框选和标签；1.8s 后清除模型、停 `Timeline`、清 Canvas；面板隐藏 / 关闭摘监听、停动画、清画面。

### 1.2 底部「操作流水」+「弹窗与文件（最多 50 条）」双 Tab 抽屉

- `BrowserActivityFeed`（纯 Java，内存有界 50 条、最新在前）：
  - 弹窗：`CdpClient.DialogListener`（`Page.javascriptDialogOpening/Closed`）在 CDP 读线程只做快速内存登记；`BrowserSession.handleDialog` / `noteHandled` 在 agent 应答前标记 `responder=agent` 与 `accept/dismiss`；用户自己关弹窗且没有 agent 应答时由 `dialogClosed` 记 `responder=user`；同一弹窗的打开 / 关闭不会重复记；来源 URL 走 `BrowserAudit.maskUrl`，内容去控制符 / 零宽 / BiDi、压缩空白、截断 200 字，不记 `promptText` 输入正文。
  - 文件：`downloadEvent`（`downloadWillBegin` / `downloadProgress`）按 CDP `guid` 合并更新开始 / 进度状态；`downloadStatus` 核验成功 / 失败 / 取消时补最终状态和文件路径；`displayText()` 列出 `[文件]` 来源、文件名、状态、路径；路径为空时不出现「打开所在目录」按钮。
  - 既有的 `BrowserAudit.tail` 操作流水保留在第一个 Tab，第二个 Tab 不写新文件、不与审计重复落盘；`BrowserDockPane.poll` 每 3 秒只读 `BrowserManager.existingSession().activityFeed()`（纯内存，不启动 Chrome）。
- `BrowserDockPane` 底部从单个 `TextArea` 改为不可关闭双 Tab `TabPane`：Tab 0「操作流水」（原 `TextArea` 与 `logLine` 逻辑不变），Tab 1「弹窗与文件（最多 50 条）」（`ListView`，空态提示，最多 50 条）。下载条目带「打开所在目录」按钮。
- `BrowserFolderOpener`：只用 `ProcessBuilder` 启动 `explorer.exe /select,<path>`，不经过 shell；拒绝空值 / 控制字符 / 双引号；路径含空格或逗号时加双引号；启动异常只返回中文提示，不抛到界面线程外。只有用户点按钮（或测试直接调方法）才触发，失败写状态行、不崩。

### 1.3 视觉回执局部裁切（ReplyCard / WorkspaceRuntimePane 折叠展示）

- `BrowserReceiptThumbnails`（纯 Java / AWT，无 JavaFX）：按目标 cssRect 四边扩 48 CSS 像素裁切（按截图 / CSS 视口比例折算），夹到图片边界；输出宽度上限 320px，保持宽高比；PNG 只在内存流 / `byte[]` 里进出，不向仓库根或工作区写临时文件；无 rect、无截图、坏图返回 `null` 安静跳过；内存 `Store` 最多 20 张、最新在前。
- `BrowserSession`：`receiptWorker` 为单线程守护线程池（有界队列 4、队满丢旧、拒绝也不影响主流程）；写动作（click / type / select / select_option / check / uncheck / clear / press_key / upload）带目标框、且当前有活动监听 / 会话已连上时，后台任务等动作释放会话锁后调 `Page.getLayoutMetrics` + `Page.captureScreenshot`（仅取截图与视口尺寸，失败静默）→ 裁切 → 入内存 Store。没有挂活动监听或没连上时直接跳过，避免无界面会话多打 CDP 截图命令 / 干扰既有测试替身。
- `BrowserReceiptStrip`（GUI 共用组件）：默认收起为「浏览器回执（N）」，点开后显示 ≤240px 宽的 `ImageView`，无回执时整条隐藏不占位。
  - `ReplyCard` 新增 `setBrowserReceipts(Supplier<List<Receipt>>)` 并在 `update()` 刷新；`FlowChatView` 经 `handle.loop.registry().get("BrowserAction")` 找工具，只走 `BrowserActionTool.existingSessionForUi()`（`manager.existingSession()` 纯内存，不 `session()`、不触发 `ChromeLauncher.detect` / 不启动 Chrome），按绑定的 targetId 过滤。
  - `WorkspaceRuntimePane` 底部同样放 `BrowserReceiptStrip`，刷新后台线程只读 `BrowserManager.existingSession().receiptThumbnails().recent()`（按当前会话页签 targetId 过滤），`Platform.runLater` 更新；没有会话不碰浏览器。

### 1.4 BrowserDockPane「指选」元素

- `BrowserMirror`：`pick(cssX, cssY)` 把只读请求排进有界队列（最多 8 个，不启动 Chrome / 不发页面输入）；镜像线程在既有连接上依次调 `DOM.getNodeForLocation` → `DOM.describeNode`（`depth=-1`, `pierce=true`）→ `DOM.getBoxModel`（失败不致命），结果经新增默认方法 `Listener.picked(BrowserPick, String error)` 回报；无连接 / 无元素 / 读取失败都给出中文错误。
- `BrowserPick`（纯 Java）：解析角色（显式 `role` 或标签 / input type 推断）、文本（递归收集文本节点，跳过 script/style/template/noscript，最多 4000 节点，密码框不取值，退回 aria-label / title / alt / placeholder）、选择器（安全 id → `#id`；否则 id / data-testid / name / aria-label 属性选择器或 `tag.class` / 标签名）、目标框（border quad，退回 content）；`reference()` 生成 `@page[role:"文本" selector="选择器"]`：角色只留小写字母数字 `_` / `-`，文本截 60 字、选择器截 120 字，`\` 与 `"` 转义，控制符 / 零宽 / BiDi 清掉 / 压成空格；密码值不会进入引用。
- `BrowserDockPane`：工具栏新增开关按钮 `ToggleButton「指选」`；开启后画面内鼠标按下 / 松开被拦截，只把画面坐标换算成 CSS 坐标交给 `pickSink`（默认 `BrowserMirror::pick`），**不向页面发送鼠标 / 键盘 / 滚轮输入**；结果回来后显示蓝色框选 + 底部 `pickBar`（元素标签）与「引用到对话」按钮；点击按钮把引用通过 `quoteSink` 交给输入框（没有接线时只提示引用内容，不崩）。Esc（view 按键 + 所在 Scene 事件过滤器）、隐藏面板、关闭面板、切换会话都退出指选并清框选；无镜像 / 无画面 / 元素不可读时状态行明确提示。查询/解析本身只读，不触发页面动作、不经过也不需要绕过 ConfirmGate / 风险确认，不启动 Chrome、不触发 `ChromeLauncher.detect`。
- `InputView.appendBrowserReference` / 纯函数 `withBrowserReference`：已有文本非空时用一个空格（末尾已有空白则不加）追加引用并聚焦；`WorkspaceDock.setBrowserQuoteSink` 转发；`MainWindow` 构造完 `WorkspaceDock` 后把落点接到 `inputView.appendBrowserReference`。

## 2. 文件清单

新增生产代码：

- `src/main/java/com/minion/core/tools/browser/ActivityThrottle.java`
- `src/main/java/com/minion/core/tools/browser/BrowserActivity.java`
- `src/main/java/com/minion/core/tools/browser/BrowserHudModel.java`
- `src/main/java/com/minion/core/tools/browser/BrowserActivityFeed.java`
- `src/main/java/com/minion/core/tools/browser/BrowserReceiptThumbnails.java`
- `src/main/java/com/minion/core/tools/browser/BrowserPick.java`
- `src/main/java/com/minion/gui/BrowserFolderOpener.java`
- `src/main/java/com/minion/gui/BrowserReceiptStrip.java`

修改生产代码：

- `core/tools/browser/BrowserSession.java`（活动监听 / 节流广播 / 弹窗与下载抽屉接线 / 回执后台裁切 / close 清理 / 动作活动事件）
- `core/tools/browser/BrowserReliability.java`（选择器路径动作广播）
- `core/tools/browser/BrowserActionTool.java`（scroll 广播、供 UI 的纯内存会话入口）
- `core/tools/browser/BrowserMirror.java`（指选只读队列 / CDP 调用 / `Listener.picked`）
- `gui/BrowserDockPane.java`（HUD Canvas / Timeline / 双 Tab 抽屉 / 指选交互 / 摘挂监听）
- `gui/WorkspaceDock.java`、`gui/MainWindow.java`、`gui/input/InputView.java`（引用到输入框接线与插入）
- `gui/chat/ReplyCard.java`、`gui/chat/FlowChatView.java`（回执折叠条与纯内存来源）
- `gui/WorkspaceRuntimePane.java`（回执折叠条）

新增测试：

- `core/tools/browser/ActivityThrottleTest.java`（4）
- `core/tools/browser/BrowserActivityTest.java`（5）
- `core/tools/browser/BrowserHudModelTest.java`（3）
- `core/tools/browser/BrowserActivityFeedTest.java`（5）
- `core/tools/browser/BrowserReceiptThumbnailsTest.java`（4）
- `core/tools/browser/BrowserPickTest.java`（6）
- `core/tools/browser/BrowserActivityBroadcastTest.java`（2）
- `gui/BrowserFolderOpenerTest.java`（3）
- `gui/BrowserReceiptStripFxTest.java`（1）
- `gui/chat/ReplyCardBrowserReceiptFxTest.java`（1）

既有测试补充：`BrowserDockPaneFxTest` +4（26）、`BrowserMirrorTest` +2（23）、`InputViewButtonTest` +2（13）。共新增 42 项测试。

文档：`README.md`、`docs/ARCHITECTURE.md`、`CLAUDE.md`、`docs/superpowers/plans/2026-12-03-后续待完善清单.md` 同步 M4-A；本记录新建。

## 3. 拍板 / 偏离点（如实列出）

1. **回执截图只在有活动监听且会话已连上时截**：BrowserDockPane 可见时挂 `ActivityListener`，此时写动作带目标框才排后台裁切；面板从未打开过 / 无界面 / 测试替身时不多打 `Page.captureScreenshot`，避免拖慢无界面流程和破坏既有假 CDP 用例。结果是：如果浏览器面板始终没显示，`ReplyCard` / `WorkspaceRuntimePane` 这轮不会出现缩略图（有界面正常打开浏览器页时会截）。这是有意的行为收窄，若要求「面板不可见也必须截」需另定触发时机与成本。
2. **HUD 事件形状严格四键**：`BrowserActivity.toJson()` 只输出 `action` / `targetLabel` / `cssRect` / `cssPoint`；`targetId` 是 Java 对象字段，供面板过滤，不写入事件 JSON。
3. **节流语义为合并最新**：同一 66ms 窗口内只保留最新一条（不补播历史），队列满丢最旧；`dropped()` 同时统计溢出与窗口合并丢弃。这是为 HUD「现在在做什么」定的；如需完整流水应看审计 / 抽屉。
4. **HUD 框坐标来源**：选择器路径用探针 `getBoundingClientRect`（视口 CSS 坐标）；ref click / hover 用 `DOM.getBoxModel` 内容区 + frame 偏移；ref type / upload / 表单动作 / scroll_into_view 退回快照里的 `rect`（DOMSnapshot 布局边界）；整页滚动 / 视觉坐标动作没有目标框，只显示胶囊 / 光标点；iframe 内目标按现有 frame 偏移近似。**真实 Chrome 上是否像素级对齐未实测。**
5. **指选只读且不执行选择器**：`DOM.getNodeForLocation` / `describeNode` / `getBoxModel` 只读；选择器是按常见属性拼出的可读定位串（不保证页面唯一），只是插入输入框的引用文字，不拿它执行任何动作；`describeNode` 用 `depth=-1`，解析限制 4000 节点 / 400 文本字符（超出截断）；无元素 / 不可读 / 无镜像都明确提示。
6. **抽屉脱敏口径**：弹窗来源沿用 `BrowserAudit.maskUrl`（敏感查询参数打码），内容截 200 字并去控制符；不记 `promptText` 输入；自动策略（`dialogPolicy=accept/dismiss`）和工具应答都归 `agent`，只有用户自己关掉且未被 agent 应答的弹窗归 `user`；`dialogClosed` 事件晚于 agent 应答时不覆盖记录。下载路径来自 `downloadProgress.filePath` 或 `download_status` 核验的文件路径；两者都没有时不显示「打开所在目录」按钮。
7. **打开所在目录**：`BrowserFolderOpener` 验证路径只用 `ProcessBuilder` 启动 `explorer.exe`，路径含空格 / 逗号时加双引号；不含 shell 解释，拒绝空 / 控制符 / 双引号路径。测试只注入记录型 launcher，不真的弹资源管理器；**真实 `explorer.exe /select` 在开发机 / Win7 上的行为未实测**。
8. **回执缩略图尺寸**：扩边 48 CSS 像素、输出宽 ≤320px（同时按比例缩高）；内存 Store 最多 20 张；测试数据用 `BufferedImage` 生成，**未用真实 Chrome 截图 / 真窗口 / 多屏 / 高 DPI 验证观感**。
9. **ReplyCard / WorkspaceRuntimePane 过滤口径**：有绑定页签时只显示 targetId 匹配（或空 targetId）的回执；没有绑定页签时显示会话最近的回执。`BrowserSession` 是进程内共享的，多会话并发时未绑定页签的卡片可能看到其他会话最近回执；已有 targetId 过滤尽量收窄。
10. **没有新增配置键 / 开关 / 依赖 / 版本变化 / 默认行为变化**；M4-A 的 UI 只在面板可见时启用 HUD 监听，既有工具输出、确认门禁、风险确认、站点锁、人工接管、审计格式不变。

## 4. 验证结果（真实命令与数字）

环境：JDK 8（`...\.tools\jdk8`）+ 离线 Maven（`...\.tools\maven\bin\mvn.cmd`，`-Dmaven.repo.local=...\.tools\m2\repository`）。

- `mvn -o test-compile`：通过。
- 定向（新增 10 个测试类 + 受影响 `BrowserDockPaneFxTest` / `BrowserMirrorTest` / `InputViewButtonTest` / `WorkspaceRuntimePane*` / `TaskStripBrowserFxTest`）：相关用例全绿，详见下两项包级回归。
- **浏览器测试包** `-Dminion.nativeTests=false -Dtest='com.minion.core.tools.browser.*Test'`：664 项，0 失败，1 错误（既有环境问题：`ChromeLauncherLaunchRealTest` 本机 Chrome 退出码 `-36863`），20 跳过。
- **GUI 测试包** `-Dminion.nativeTests=false -Dtest='com.minion.gui.**.*Test'`：1188 项，3 失败（均为既有 Git Bash 命名对象 `0xC0000022` 环境问题：`IntranetPackagesSessionTest`、`SessionManagerCommandControlsTest`、`SessionManagerDirectBashTest`），0 错误，3 跳过；本批 M4-A 相关用例全部通过。
- **定向**（新增 10 类 + 受影响的 `BrowserMirrorTest` / `BrowserDockPaneFxTest` / `InputViewButtonTest` / `JdkResolverBuildCommandTest`；在最后一次 `BrowserPick.nodeForLocationParams` 改为 CDP integer 取整之后复跑）：102 项，0 失败，0 错误。
- **全量** `mvn -o test`：6466 项，37 失败、3 错误、63 跳过（20 分 36 秒）。与 M2 基线（6424 项 / 36 失败 / 3 错误 / 63 跳过）相比新增的正好是本批 42 项；失败集中在 14 个既有环境类（Bash / Git Bash 命名对象 `0xC0000022`、Chrome 启动 `-36863`、`ChildTranscriptTest`、`PluginSystemTest` 等），另有 `JdkResolverBuildCommandTest` 在整轮里失败 1 项、单独复跑 6/6 通过（整轮环境 / 顺序问题，与 M4-A 无关）。**本批 M4-A 的全部浏览器、GUI、新增用例在全量里均通过**（`BrowserDockPaneFxTest` 26、`BrowserMirrorTest` 23、新增 10 类 34 项、`InputViewButtonTest` 13、`ReplyCardBrowserReceiptFxTest` 1 等；浏览器包和 GUI 包单独回归结果见上）。全量跑完后对 `BrowserPick.nodeForLocationParams` 做了 CDP integer 取整加固，已复跑定向 102 项全绿并重新打包。
- **打包** `mvn -o package -DskipTests`：BUILD SUCCESS（22.4 秒，含 shade 打包）。
- `git diff --check`：无输出（通过）；结束前清理根目录测试产物（`.minion/`、`debug.log`、shade 生成且被忽略的 `dependency-reduced-pom.xml`）并把工作树提交干净。

### 4.1 A/B 反向开关（全部实际跑过，红均为断言失败 `Failures>=1, Errors=0`）

| # | 反向开关（临时改坏） | 执行的测试 | 结果 |
|---|---|---|---|
| 1 | 节流合并最新 → 最旧 | `ActivityThrottleTest` | Tests 4, Failures 3, Errors 0 |
| 2 | HUD 保持 1500ms → 0 | `BrowserHudModelTest` | Tests 3, Failures 1, Errors 0 |
| 3 | HUD 胶囊丢掉目标标签 | `BrowserActivityTest` | Tests 5, Failures 3, Errors 0 |
| 4 | 抽屉停止对 URL 脱敏 | `BrowserActivityFeedTest` | Tests 5, Failures 2, Errors 0 |
| 5 | 回执扩边 48px → 0 | `BrowserReceiptThumbnailsTest` | Tests 4, Failures 2, Errors 0 |
| 6 | 引用不转义引号 | `BrowserPickTest` | Tests 6, Failures 2, Errors 0 |
| 7 | HUD 几何 min scale → max scale | `BrowserHudModelTest` | Tests 3, Failures 1, Errors 0 |
| 8 | 指选改用错误 CDP 命令 | `BrowserMirrorTest#pickingAnElementIsReadOnlyAndUsesTheMirrorConnection` | Tests 1, Failures 1, Errors 0 |
| 9 | HUD Canvas 不再穿透鼠标 | `BrowserDockPaneFxTest#activityBroadcastDrivesHudAndStopsWhenPaneHidden` | Tests 1, Failures 1, Errors 0 |
| 10 | 指选鼠标拦截失效（点击漏到页面） | `BrowserDockPaneFxTest#pickModeOnlyReadsAndQuotesIntoInputThenEscExits` | Tests 1, Failures 1, Errors 0 |
| 11 | 抽屉下载行不显示路径 | `BrowserDockPaneFxTest#drawerShowsDialogsAndDownloadsAndFolderOpenFailureDoesNotCrash` | Tests 1, Failures 1, Errors 0 |
| 12 | explorer 命令去掉路径引用 | `BrowserFolderOpenerTest` | Tests 3, Failures 1, Errors 0 |
| 13 | 输入框插入引用不加分隔空格 | `InputViewButtonTest` | Tests 13, Failures 1, Errors 0 |
| 14 | 回复卡不读取回执 | `ReplyCardBrowserReceiptFxTest` | Tests 1, Failures 1, Errors 0 |
| 15 | 回执折叠条永不可见 | `BrowserReceiptStripFxTest` | Tests 1, Failures 1, Errors 0 |
| 16 | MainWindow 引用接线删除 | `BrowserDockPaneFxTest#m4aWiringUsesMemoryOnlyBrowserAccessors` | Tests 1, Failures 1, Errors 0 |

> 说明：第 14 个开关首次尝试把断言放在 `FutureTask`（FX 线程 lambda）里，失败被包成 `ExecutionException` 报成 Errors=1；已把这两个 FX 测试的断言移到 FX 线程外（先取回值再在测试线程断言），调整后的反向开关重跑为 `Failures=1, Errors=0`，正常路径仍全绿。

## 5. 尚未实测 / 遗留 / 待确认

- **未实测**：真实 Chrome 109 / Win7 / 内网门户上的 HUD 坐标与淡出观感、真实 JavaFX 窗口 / 多屏 / 高 DPI、真实 `DOM.getNodeForLocation` / `describeNode` / `getBoxModel` 对复杂页面 / 开放 Shadow DOM / iframe 的解析结果、真实 `Page.captureScreenshot` 的裁切、真实弹窗与下载事件到 `BrowserDialogFlowTest` / 真实 Chrome 的端到端抽屉显示、真实资源管理器 `/select`、真实模型端到端。
- **遗留 / 待确认**：
  - 回执截图仅在面板挂过监听（可见）且已连上时生成（见 §3.1）；若希望后台不可见也保留缩略图，需要定一个低成本触发方式。
  - 多会话共享 `BrowserSession` 时，回执 / 抽屉 / HUD 按 targetId 过滤；未绑定页签的 ReplyCard 可能展示最近回执（见 §3.9）。
  - 选择器是启发式生成，不保证唯一 / 不执行；`DOM.describeNode(depth=-1)` 对超大子树有上限保护，极端页面文本可能被截断。
  - 整页滚动 / 视觉坐标动作没有目标框；`type` / `upload` / 表单动作若快照 `rect` 与视口坐标不一致，HUD 框可能偏移（click / hover 已用盒模型精确计算）。
  - 没有在真实 Chrome 109 / 内网 Win7 上跑 M4-A 验收清单，也未做真实模型端到端。

## 6. 提交与清理

- 功能 + 测试：`0a0a8c7a feat(browser): 浏览器面板实时 HUD、指选元素、弹窗与文件抽屉与视觉回执缩略图`（32 个文件）；文档：紧随其后的 `docs: M4-A 实施记录与 README/ARCHITECTURE/CLAUDE/待完善清单同步`。两笔均为本地提交（不 push、不合并、不改版本号、零新增依赖）。
- 结束前检查：无临时产物 / 残留进程，工作树干净（`git status -sb`）。
