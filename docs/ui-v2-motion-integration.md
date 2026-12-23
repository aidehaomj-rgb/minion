# Wave 1 · W2 动效组件包集成说明（Wave 2 接线手册）

本包（分支 `zhangminjie/ui-v2-motion`）只新增独立组件类、独立测试类与本说明文档，未改动任何现有 GUI 类与 `config.properties`。全部源码兼容 **Java 8**、仅使用 **JavaFX 8 API**（Timeline / FadeTransition / Shape / ImageView / Circle clip），无 CSS `var()` / `calc()` / `@keyframes`，无网络资源、无新增依赖。保留 `BuildInfo.DEVELOPER_CREDIT`（`开发者：黄埔海关 张敏杰`）等一切现有署名与文案。

## 0. 总体原则与独立开关

- **降级总闸不变**：所有组件内部统一调用 `com.minion.gui.Motion.reduced()`（沿用 `-Dminion.animations=auto|full|reduced` 与 `MINION_ANIMATIONS`，不新增档位）。`reduced` 下装饰动画立即落位、不跑装饰循环时钟。
- **装饰层纪律**：`FlowBeamBorder` 边框绘制层 `mouseTransparent=true`、`focusTraversable=false`；不拦截点击、焦点、快捷键或 IME 中文输入；`TaskCapsule` 纯视图，收起不影响任务运行；`RadialThemeTransition` 只裁临时旧图叠层，不裁真实根节点。
- **classic / modern 样式关系**：建议由独立样式属性 `minion.uiStyle=classic|modern`（或对应 config 键）决定整体新旧布局；classic 模式下 4 个模块开关默认视为关闭（走原 `RunningIndicator`、原 `TaskStrip`、直接 `applyTheme`、静态星标与即时折叠），modern 模式下再按下列模块开关逐项启用。任一模块开关关闭只回退该模块，互不影响。

### 建议 Wave 2 使用的独立开关（config.properties，用 `MinionApp.config().get(key, default)` 读取）

| 开关 key | 建议默认 | 控制对象 | 关闭 / classic / reduced 回退行为 |
|---|---|---|---|
| `ui.beam.enabled` | modern 下 `"true"`，classic 下 `"false"` | `FlowBeamBorder`（05） | 关闭/classic：不包装输入框（或保持 `IDLE` 静态），沿用原 `RunningIndicator` 表现；reduced：组件内部强制静态细边线、不启动 Timeline |
| `ui.taskCapsule.enabled` | modern 下 `"true"`，classic 下 `"false"` | `TaskCapsule`（03）外观 | 关闭/classic：继续使用原 `TaskStrip`；reduced：胶囊仍显示任务数据但跳过展开/收起动画，直接落位 |
| `ui.radialTheme.enabled` | **`"false"`（独立试点默认关）**，classic 强制关 | `RadialThemeTransition`（08） | 关闭/classic/reduced/快照超 16MiB：直接执行原 `applyTheme(id)`（写 `ui.theme` + `Theme.applyTree(frameRoot, id)`），不拍快照或不留叠层 |
| `ui.microMotion.enabled` | modern 下 `"true"`，classic 下 `"false"`（也可拆子键 `ui.microMotion.pin.enabled`、`ui.microMotion.collapse.enabled`） | `MicroMotion`（06/04） | 关闭/classic：06 只切静态金色星标，04 走原 `CollapsibleText` 即时展开；reduced：组件内部立即复位/落位 opacity=1 |

**与 `ui.taskStrip.enabled` 的关系**：`ui.taskStrip.enabled`（`MainWindow.java:346` 现状判断）是「任务条区域是否存在」的总开关——为 `false` 时原代码根本不创建任务条节点，此时**也不创建** `TaskCapsule`（胶囊只是任务条的表现形态，不能绕开总开关另造入口，设计报告「03」原文要求）。`ui.taskStrip.enabled=true` 时：若 `ui.taskCapsule.enabled=true` 且 modern 样式则用 `TaskCapsule` 替代 `TaskStrip` 挂载在原位置；否则用原 `TaskStrip`。回滚胶囊外观时切 `ui.taskCapsule.enabled=false` 恢复 `TaskStrip`，**不要**用 `ui.taskStrip.enabled=false` 回滚（那会整条隐藏任务条）。

读取示例：

```java
boolean modernUi = "modern".equalsIgnoreCase(System.getProperty("minion.uiStyle", "modern"));
boolean beamEnabled = modernUi && Boolean.parseBoolean(MinionApp.config().get("ui.beam.enabled", "true"));
boolean capsuleEnabled = Boolean.parseBoolean(MinionApp.config().get("ui.taskStrip.enabled", "true"))
        && modernUi && Boolean.parseBoolean(MinionApp.config().get("ui.taskCapsule.enabled", "true"));
boolean radialEnabled = modernUi && Boolean.parseBoolean(MinionApp.config().get("ui.radialTheme.enabled", "false"));
boolean microMotionEnabled = modernUi && Boolean.parseBoolean(MinionApp.config().get("ui.microMotion.enabled", "true"));
```

---

## 1. `com.minion.gui.motion.MotionArbiter`（动效仲裁器）

- 完整类名：`com.minion.gui.motion.MotionArbiter`（普通类，非 Node，方法加锁/线程安全；监听器回调在调用方线程同步触发，组件内部已自切 FX 线程）
- 枚举 `MotionArbiter.MotionOwner` 全部值：`NONE`、`APPROVAL`、`BROWSER`、`BEAM`、`CAPSULE`
- 监听器接口 `MotionArbiter.ArbiterListener`：`void onArbiterChanged(MotionOwner winner, boolean beamAllowed, boolean capsuleDecorativeMotionAllowed)`

### 构造器与全部公开方法签名

```java
public MotionArbiter()
public static synchronized MotionArbiter getInstance()

public void setApprovalBlocking(boolean active)
public boolean isApprovalBlocking()              // approvalBlocking || questionBlocking 任一为 true 即返回 true
public void setQuestionBlocking(boolean active)  // 提问阻断独立记账：审批与提问分开，两者都解除才恢复
public void setBrowserActionActive(boolean active)
public boolean isBrowserActionActive()
public MotionOwner currentWinner()
public boolean isBeamAllowed()
public boolean isCapsuleDecorativeMotionAllowed()

public void addListener(ArbiterListener listener)    // 注册时立即以当前状态回调一次
public void removeListener(ArbiterListener listener) // 窗口关闭/组件销毁时移除，防内存泄漏
```

### 仲裁语义表

| 状态条件 | `winner` | `beamAllowed` | `capsuleDecorativeMotionAllowed` | 效果 |
|---|---|---|---|---|
| `approvalBlocking=true` 或 `questionBlocking=true`（与 browser 叠加也一样） | `APPROVAL` | `false` | `false` | 05 静止只留细线；03 跳过装饰展开动画直接落位到目标状态；审批/提问控件本身立即可操作 |
| 无审批/提问，`browserActionActive=true` | `BROWSER` | `false` | `true` | 05 静止留细线；03 允许展开显示任务信息但不与光束争视觉 |
| 两者都 `false` | `BEAM` | `true` | `true` | 允许 05 流光与 03 装饰展开（05 是否真正亮束由自身 BeamState 决定） |

### Wave 2 信号源对接点

1. **审批阻断（直接复用 `ConfirmWaitRegistry` 与 `MainWindow` 已注册的 `confirmWaitListener`）**：
   - 数据源 `com.minion.core.tools.confirm.ConfirmWaitRegistry`（`src/main/java/com/minion/core/tools/confirm/ConfirmWaitRegistry.java`）：只在真正交给界面等待用户确认时按会话计数（`SessionHandle.id` 为会话标识），自动批准/非交互拒绝不计，结束在 finally 注销。公开 API：`static void addListener(ConfirmWaitRegistry.Listener)`（`Listener` 方法为 `void changed()`）、`static void removeListener(ConfirmWaitRegistry.Listener)`、`static int pendingFor(String sessionId)`、`static Map<String,Integer> snapshot()`。
   - 精确接入点：`MainWindow.java:150–155` **已有** `confirmWaitListener`（内部调 `requestNeedsYouRefresh()`），且已在 `MainWindow.java:1430` `ConfirmWaitRegistry.addListener(confirmWaitListener)`、1449 `removeListener(confirmWaitListener)` 完成生命周期管理——无需再注册新监听器，只需在该 `changed()` 里追加：
     `Platform.runLater(() -> { SessionHandle cur = manager.currentSession(); MotionArbiter.getInstance().setApprovalBlocking(cur != null && ConfirmWaitRegistry.pendingFor(cur.id) > 0); });`
     另外在 `needsYouSessionListener`（约 `MainWindow.java:1432` 起，会话激活回调）切会话时同样重算一次上面这行 `setApprovalBlocking`：这样切走会话立即解除旧会话审批阻断，切回仍在审批的会话能恢复正确阻断。`changed()` 从后台确认线程触发，必须先切 FX 线程。
   - 可见回调兜底与提问阻断：`MainWindow.java:492` 已有 `ConfirmSheet.setVisibilityListener(showing -> Platform.runLater(...))`（当前只 suspend/resume `runningIndicator`），也可在此同步 `setApprovalBlocking(showing)`；输入框提问卡 `InputView.java:1026–1028` 的 `askCard.show(...)` / `askCard.hide()`（或 `askCard.isShowingCard()`，行 870–871、1015–1016）调 `arbiter.setQuestionBlocking(showing)`（`MainWindow` 也可按 `manager.currentSession().loop.pendingAskUserId() != null` 汇总后调用）。`setApprovalBlocking` 与 `setQuestionBlocking` 双账本隔离，提问解除不会误清审批阻断。
2. **浏览器动作信号（接 `BrowserDockPane`）**：
   - `BrowserDockPane.java:200, 253–255` 持有 `BrowserCursorBridge cursorBridge` 与 `AgentCursorOverlay agentCursor`（指针叠层，`AgentCursorOverlay.aim/press/release/scrollHint`）；`BrowserCursorBridge.java:265, 300` 订阅 `BrowserAgentActionEvent`（`onAgentAction`）。另有兜底查询 `SessionManager.browserInFlight(SessionHandle h)`（`SessionManager.java:505`，`TaskStrip` 行 353 已用它显示「浏览器操作中」）。
   - Wave 2 在 `BrowserDockPane` 增加只读动作回调/监听器（或把 `BrowserCursorBridge` 收到的 aim/press/scrollHint/release 转发出来）给 `MainWindow`：动作发生时调 `arbiter.setBrowserActionActive(true)`；动作结束（`release` / 动作事件流停息）时由**集成层**启动/重置 400ms 稳定延时（如 `PauseTransition(Duration.millis(400))` 或切 FX 线程的延时任务），每次新动作先 `stop()` 旧延时，只有连续 400ms 无新动作才调 `arbiter.setBrowserActionActive(false)`。人工接管（`BrowserDockPane` `takeOver`，行 293/297）立即取消延时并 `setBrowserActionActive(false)`。缺细粒度信号时按设计报告保守处理：`BrowserDockPane` 可见且 `cursorSwitchOn()`（行 470）为 true 且 `browserInFlight(h) != null` 视为动作中。若信号来自后台线程，切 FX 线程调 Arbiter。
3. **仲裁结果分发到 05 与 03**（`MainWindow` 构造时注册一次，销毁时 `removeListener`）：

```java
MotionArbiter.ArbiterListener arbiterListener = (winner, beamAllowed, capsuleAllowed) ->
        Platform.runLater(() -> {
            if (flowBeam != null) flowBeam.setBeamAllowed(beamAllowed && beamSwitchEnabled);
            if (taskCapsule != null) taskCapsule.setDecorativeMotionAllowed(capsuleAllowed);
        });
MotionArbiter.getInstance().addListener(arbiterListener);
```

---

## 2. `com.minion.gui.input.FlowBeamBorder`（05 双束流光边框）

- 完整类名：`com.minion.gui.input.FlowBeamBorder extends javafx.scene.layout.StackPane`
- 枚举 `FlowBeamBorder.BeamState` 全部值：`IDLE`、`THINKING`、`BROWSER`、`WAITING`、`FAILED`、`DONE`

### 构造器、常量与全部公开方法签名

```java
public static final double DEFAULT_PERIOD_SECONDS = 3.6;
public static final long DEFAULT_START_DELAY_MS = 300;
public static final double DEFAULT_ARC_RADIUS = 12;
public static final double DEFAULT_DONE_FADE_MS = 120;

public FlowBeamBorder(Node content)
public FlowBeamBorder(Node content, double startDelayMs, double periodSeconds)

public void setContent(Node node)
public Node getContent()
public BeamState getState()
public void setState(BeamState newState)
public void setBeamAllowed(boolean allowed)
public boolean isBeamAllowed()
public boolean isAnimating()
public boolean isStartDelayPending()
public double getPeriodSeconds()
public void setPeriodSeconds(double periodSeconds)
public long getStartDelayMillis()
public void setStartDelayMillis(long startDelayMs)
public double getArcRadius()
public void setArcRadius(double arcRadius)
public void setBeamColors(Color colorA, Color colorB)
public void dispose()
```

### 状态规则

- `IDLE`：无流光，仅静态细边框（`#3A4656`），所有 Timeline `stop()` 且引用置空，`isAnimating()==false`（空闲零循环）。
- `THINKING`：先静态蓝紫细边（`#7C9BFF`），持续 `startDelayMs`（默认 300ms）后启动蓝青 `#67DFD4` + 紫粉 `#C6ADFF` 双束（相隔 180° 顺时针、3.6s/圈、每 40ms 一步、尾长 12% 渐隐）；300ms 内切回 `IDLE`/`DONE` 不亮光束。`Motion.reduced()` 或 `beamAllowed=false` 时不转，只保留静态边线。
- `BROWSER`：停止旋转，仅静态细边线（`#4A5568`）。
- `WAITING`：静态琥珀色 `#FFD080` 提示边框，无旋转。
- `FAILED`：静态红色 `#FF9FAD` 边框，无旋转。
- `DONE`：立即停旋转，120ms 内淡出回 `IDLE` 静态边框，结束后时钟完全停止。
- `Motion.reduced()`：任何状态都不启动装饰 Timeline，只显示对应静态边框色（THINKING 蓝紫、WAITING 琥珀、FAILED 红等）。

### InputView 非侵入式包装与信号映射

现状层级（`src/main/java/com/minion/gui/input/InputView.java`）：`composerShell`（`VBox`，行 107）行 337 加入 `frame`（行 269 创建的 `VBox` 输入大框），行 349 把 `askCard` 插在 `composerShell` 索引 0，行 358 `setStatusNode` 把状态行插在索引 0（提问卡与状态行在 `frame` 外侧，不进光束包装框）。

```java
// InputView 构造完 frame 并已加入 composerShell 之后（ui.beam.enabled=true 时）：
int idx = composerShell.getChildren().indexOf(frame);
composerShell.getChildren().remove(frame); // 同一 Node 不能同时有两个 parent
FlowBeamBorder beam = new FlowBeamBorder(frame);
beam.setArcRadius(12); // workbench.css 圆角 13px 时也可设 13
composerShell.getChildren().add(idx, beam);
```

光束层跟随 `beam` 真实宽高和圆角绘制，不遮文字、不吃鼠标键盘；可给 `beam` 设 `VBox.setMargin(beam, new Insets(1))` 避免与原输入框 focus 线叠双线。关闭 `ui.beam.enabled` 时把 `frame` 从 `beam` 摘下放回 `composerShell` 原索引并调 `beam.dispose()`。`beam.setState` / `setBeamAllowed` 非 FX 线程调用会自动 post 到 FX 线程。

`MainWindow` 现有驱动 `RunningIndicator` 的位置（`MainWindow.java:526–574, 608–615, 648–652`）与 `InputView` 状态刷新处（`InputView.java:986–1028`）映射：
- 模型推理/正常生成中（非外部等待、非重试退避、非压缩）：`THINKING`（只在状态迁移时调，不要按每个 token delta 重设）。05 替代原 `RunningIndicator` 的 40ms `lineGlow` 与旋转齿轮，**保留**秒表 `clockLabel` 与状态文字。
- 外部作业等待（`setExternalWait`）/ 重试 / 压缩：仅保留文字，`beam` 切 `IDLE`（或静态细线），不切旋转流光。
- 审批/提问阻断：Arbiter `beamAllowed=false` 自动静止；也可显式 `WAITING`（静态琥珀框表示等待确认/等待外部输入）。
- 浏览器动作中：Arbiter 自动置 `beamAllowed=false`，或显式 `BROWSER`。
- 正常结束：`DONE`；失败结束：`FAILED`（下次运行或切会话恢复 `IDLE`/`THINKING`）；切会话/清空：`IDLE`。
- 窗口隐藏：本类 `visibleProperty` 监听已自动停表，恢复可见按当前状态与 `beamAllowed`/`reduced` 重启；窗口关闭/永久移除时调 `beam.dispose()`（幂等，保留 `content` 子节点）。

---

## 3. `com.minion.gui.task.TaskCapsule`（03 任务摘要胶囊）

- 完整类名：`com.minion.gui.task.TaskCapsule extends javafx.scene.layout.StackPane`
- 样式类：`v2-task-capsule`；自带默认内联样式（背景 `#232B36`、圆角 16、边 `#394454`），不挂 modern.css 也可读。
- 数据模型静态类 `TaskCapsule.Step`：公开字段 `public String title; public String status;`，构造器 `public Step()` 与 `public Step(String title, String status)`；`status` 支持 `"done"`（绿勾 Path）、`"running"`（蓝圆点 Circle）、`"pending"`（空心灰环 Circle）、`"failed"`（红叉 Path），其他字符串按 pending 图形展示，**不用 emoji**。

### 构造器、常量与全部公开方法签名

```java
public static final double DEFAULT_MIN_WIDTH = 180;
public static final double DEFAULT_EXPANDED_WIDTH = 308;
public static final double COLLAPSED_HEIGHT = 32;
public static final long EXPAND_DURATION_MS = 200;
public static final long EXPAND_HEIGHT_DELAY_MS = 80;
public static final long COLLAPSE_DURATION_MS = 140;
public static final int MAX_VISIBLE_STEPS = 5;

public TaskCapsule()

public void setTaskData(String summaryTitle, int doneCount, int totalCount,
                        long elapsedSeconds, java.util.List<Step> steps)
public void setHasActiveTask(boolean hasActiveTask)
public boolean isExpanded()
public void setExpanded(boolean expand)
public void setAnimated(boolean animated)
public boolean isAnimated()
public void setDecorativeMotionAllowed(boolean allowed)
public boolean isDecorativeMotionAllowed()
public void setExpandedWidth(double width)
public double getExpandedWidth()
public void setOnOpenDetail(Runnable onOpenDetail)
public void setOnStop(Runnable onStop)
public void dispose()
public boolean isClockRunning()
public static String formatElapsed(long seconds)
```

### 行为与数据刷新规则

- 收起态：高约 32、最小宽 180 单行胶囊：状态图形、摘要标题（超长省略 + Tooltip）、`done/total` 进度、等宽 Consolas 固定宽 46px 计时 `mm:ss`（不抖动推移右侧按钮）、箭头。点击标题行切换展开/收起。
- 展开态：宽默认 308、高随内容；含 `ProgressBar`、最多前 5 步步骤列表、底部「详情」「停止」按钮。按钮点击 `consume()` 且回调精确一次；点胶囊内部空白消费事件不外溢、不触发收起。外层由集成层居中或固定占位时，展开/收起不会逐帧挤动输入框。
- 动画：展开先横向变宽、80ms 后高度跟上，总 200ms 带轻微回弹；收起 140ms。`setAnimated(false)`、`setDecorativeMotionAllowed(false)` 或 `Motion.reduced()` 直接落位不播过渡。
- `setTaskData` 只更新文本/进度/步骤，不重新触发展开动画、不翻转 `isExpanded()`；每次调用对齐计时基准并自走秒表（`isClockRunning()` 仅在有任务可见且未 dispose 时为 true）。
- 隐藏规则：`totalCount<=0` 且 `steps` 为空时自动 `setVisible(false); setManaged(false)`；`setHasActiveTask(false)` 强制隐藏，`setHasActiveTask(true)` 恢复；非空 `setTaskData` 自动恢复显示。收起只改展示，任务照常运行，只有点「停止」才回调 `onStop`。`dispose()` 停全部动画与秒表（幂等）。

### 与现有 TaskStrip 的数据 / 详情 / 停止动作对接

- **数据源**（与 `TaskStrip.refresh()` `TaskStrip.java:136–138` 完全同源）：
  `List<TaskBoardModel.BoardRow> rows = (h == null || h.deleted || !h.isLoaded()) ? new ArrayList<>() : TaskBoardModel.currentSnapshot(h.session, manager.backgroundRegistryOf(h.id));`
  对账状态 `String state = TaskBoardModel.reconciliation(h.session)`，浏览器动作摘要 `manager.browserInFlight(h)`。
- **summaryTitle**：用 `TaskStrip.summaryText(rows, state, browser)`（`TaskStrip.java:344`）或 `TaskStrip.currentTitle(rows)`（行 327）。
- **doneCount / totalCount**：`int[] c = TaskStrip.counts(rows);`（`TaskStrip.java:304`，`c[0]` 完成数、`c[1]` 总数，只统计当前工作集清单项与子任务，不含后台进程与已被取代旧项）。**不要**改用顶栏任务按钮的运行子任务数（`MainWindow.java:461–465` 口径不同）。也可把 `int percent = Math.round(TaskStrip.progress(rows)*100)` 仅作内部校验（组件自绘 `ProgressBar`）。
- **elapsedSeconds**：本轮任务/会话已运行秒数（`System.currentTimeMillis()` 减本轮开始时间，或 `SessionHandle` 已有回合计时基准）。
- **steps（最多前 5 个显示）**：把 `rows` 映射为 `new TaskCapsule.Step(TaskStrip.clip(r.title, ...), status)`：
  `TaskStrip.isDone(r)` -> `"done"`；`TaskStrip.isFailed(r)` -> `"failed"`；`TaskStrip.isActive(r)` -> `"running"`；其余 -> `"pending"`。步骤 1–5 之外由收起态 `done/total` 汇总表达。
- **「详情」动作 `setOnOpenDetail`**：复用 `MainWindow.java:347–350` 给 `TaskStrip` 的 `openDashboard`：
  `SessionHandle h = manager.currentSession(); if (h != null) new TaskDashboard(stage, manager, h).show();`（也可改为选中步骤对应的详情入口）。
- **「停止」动作 `setOnStop`**：与输入框停止键完全同口径（`InputView.java:264, 1261` 调用 `manager.stop(current)`）：
  `SessionHandle current = manager.currentSession(); if (current != null) manager.stop(current);`（或调用 `TaskStrip` 所属 `SessionManager` 的 `stop(SessionHandle)`）。只有用户点击「停止」才触发，收起胶囊不触发。
- **挂载位置与更新频率**：在 `MainWindow.java:345–355` 创建 `taskStrip` 的位置，若 `ui.taskStrip.enabled=true && ui.taskCapsule.enabled=true && modernUi` 则创建 `taskCapsule` 放到 `conversationColumn` 原索引（`chatHost` 与 `inputView` 之间，保留原 margin 或居中容器），同时不创建或隐藏 `taskStrip`；外部监听/定时刷新（可复用原 `TaskStrip` 的刷新节拍或 `TaskBoard` 变更回调）调 `setTaskData` 即可。窗口 `WINDOW_HIDDEN`（`MainWindow.java:406`）调 `taskCapsule.dispose()`，并 `arbiter.removeListener(...)`。
- **展开偏好与 Arbiter 联动**：展开偏好可沿用 `ui.taskStrip.expanded`（初始 `setExpanded` 前临时 `setAnimated(false)` 落位后再恢复 true）；需要打开详情时也可在回调里同时把 `isExpanded` 收起或保持用户当前偏好。Arbiter `capsuleDecorativeMotionAllowed=false` 时调 `taskCapsule.setDecorativeMotionAllowed(false)`（审批下立即落位）；浏览器动作时 Arbiter 保持 `capsuleAllowed=true`，仅胶囊手动展开播动画、数据刷新不播动画。

---

## 4. `com.minion.gui.theme.RadialThemeTransition`（08 径向主题切换）

- 完整类名：`com.minion.gui.theme.RadialThemeTransition`（`final` 静态工具类，私有构造器）

### 常量与全部公开方法签名

```java
public static final long DEFAULT_MAX_BYTES = 16L * 1024L * 1024L; // 16 MiB
public static final double DEFAULT_DURATION_MS = 320;

public static void run(Node root, double sceneX, double sceneY, double durationMs, Runnable applyTheme)
public static void run(Node root, double sceneX, double sceneY, Runnable applyTheme)
public static double requiredRadius(double w, double h, double x, double y)
public static boolean shouldSkip(long imageWidth, long imageHeight,
                                 boolean reducedMotion, long maxBytes)
public static void cancelActive(Node root)
```

### 行为与安全回退

- 跳过条件：`Motion.reduced()`、`root == null`、快照失败/为 null、`w*h*4 > 16 MiB`（`shouldSkip` 判据为 `reducedMotion || w*h*4 > maxBytes`）。跳过条件成立时立即同步执行 `applyTheme.run()` 恰好一次，不残留任何叠层。
- 正常路径（在 FX 线程执行，非 FX 线程调用自动 post）：先拍 `root.snapshot(SnapshotParameters)` -> 执行 `applyTheme.run()` -> 若 `root` 不在 `isShowing()==true` 的 Window 中，或 `root.getParent()` 不是 `Pane`，直接返回（不留叠层）。否则把旧图 `ImageView`（`managed=false`、`mouseTransparent=true`、原位置原尺寸）挂入该父 `Pane`，用 `Circle` clip 从 `(sceneX, sceneY)` 对应的局部坐标半径 0 扩到 `requiredRadius(w,h,x,y)`（点到四角的 max 距离），默认 320ms 可传 `durationMs`。
- 清理：`setOnFinished` 移除叠层并释放 `Image`/clip 引用；`root.sceneProperty()` 变 null 立即清理；同 root 再次 `run` 先取消上次未完成动画并移除旧叠层；`cancelActive(root)` 供外部主动取消。绝不叠多个残影，绝不抛异常影响换肤。

### 替换主题切换方法与入口

- **替换方法**：`MainWindow.java:1175–1178` 的 `private void applyTheme(String id)`（现内容：`MinionApp.config().set("ui.theme", id); Theme.applyTree(frameRoot, id);`）。
- **主题菜单/命令面板入口**：`MainWindow.java:924–926` 主题菜单项 `() -> applyTheme(variant.id)`（及命令面板主题回调）。菜单项无点击坐标时传 `Double.NaN, Double.NaN`（自动回退窗口/节点中心），鼠标点击可从菜单弹出位置或光标屏幕坐标传入场景坐标。
- **父容器前提**：`RadialThemeTransition` 把遮片加在 `root.getParent()` 的 `Pane` 上。若 `frameRoot` 直接是 `Scene.getRoot()`（无父节点），会自动安全降级立即换肤；要让 08 出效果，在 Scene 里给 `frameRoot` 外包一层 `StackPane` 宿主，传 `frameRoot` 进 `run` 即可。

```java
private void applyTheme(String id) { applyTheme(id, Double.NaN, Double.NaN); }

private void applyTheme(String id, double sceneX, double sceneY) {
    if (id != null && id.equals(Theme.activeId())) return; // 相同主题直接跳过
    Runnable apply = () -> {
        MinionApp.config().set("ui.theme", id);
        Theme.applyTree(frameRoot, id);
    };
    if (radialEnabled && !MotionArbiter.getInstance().isApprovalBlocking()
            && !MotionArbiter.getInstance().isBrowserActionActive()) {
        RadialThemeTransition.run(frameRoot, sceneX, sceneY, 320, apply);
    } else {
        apply.run(); // classic / 开关关 / reduced（run 内部也查）/ 审批或浏览器动作中：即时切
    }
}
```

`Theme.applyTree` 内部已对 `Parent` 调 `applyCss()`（`Theme.java:73`），保证新画面立即渲染。

---

## 5. `com.minion.gui.effect.MicroMotion`（06 置顶星标微弹 + 04 轻折叠）

- 完整类名：`com.minion.gui.effect.MicroMotion`（`final` 静态工具类，私有构造器）

### 常量与全部公开方法签名

```java
public static final long PIN_BOUNCE_DURATION_MS = 180;
public static final long EXPAND_FADE_DURATION_MS = 140;
public static final Color PIN_GOLD = Color.web("#E5B545");

public static void playPinBounce(Node starNode)
public static void stopPinBounce(Node starNode)
public static void applyPinnedGold(javafx.scene.shape.Shape shape, boolean pinned)
public static void playExpandFade(Node contentNode, boolean expanding)
public static void stopExpandFade(Node contentNode)
public static double interpolate(double from, double to, double progress)
```

### 行为说明

- `playPinBounce`：只对传入的这个图标节点做动画（不动整行容器）：纵向缩至 0.88（`scaleX` 0.94）、上移 3px（`-3.0`）、回落过冲 1px（`+1.0`）再归位 0，总 180ms。连续触发先停旧 Timeline 并复位再播一次；结束自动复位并从节点 `properties` 移除 Timeline 引用；`Motion.reduced()` 立即复位不播。`stopPinBounce` 供取消置顶/cell 复用/滚出可视区立即停并复位。
- `applyPinnedGold`（可选辅助）：`pinned=true` 保存原 fill 并切金色 `PIN_GOLD`；`pinned=false` 恢复原 fill（幂等）。金色变色若由集成层自己切图标填充色亦可，不必调用。
- `playExpandFade`：`expanding=true` 且非 reduced 时对 `contentNode` 做 140ms `FadeTransition`（opacity 0.35 -> 1.0），不硬算文字像素高、不改 `clip`，不会裁断文字；`expanding=false` 或 `Motion.reduced()` 立即 `setOpacity(1.0)` 不播动画。`stopExpandFade` 停当前淡入（由 `setOpacity(1.0)` 或集成层收尾）。`interpolate(from, to, progress)` 是纯线性插值函数。所有 FX 操作自动切 FX 线程。

### Wave 2 对接位置（受 `ui.microMotion.enabled` 与 `Motion.reduced()` 控制）

1. **06 置顶星标**：旧侧栏 `SessionListView.java:115–121` 的 `pinIcon = IconFactory.pin()`（`SVGPath` 是 `Shape`）在 `pinBtn.setOnAction` 置顶成功后（核对仍是同一 `h.session`）调 `playPinBounce(pinIcon)` 与 `applyPinnedGold(pinIcon, true)`，取消置顶调 `stopPinBounce` + `applyPinnedGold(pinIcon, false)`。新侧栏 `ProjectSidebarView.java:224–226`（右键菜单 `pin` 调 `manager.setPinned(h, ...)`）与行 341（标题字符串前缀 `"★ "`）：Wave 2 若把 `"★ "` 拆成独立 `SVGPath`/星形 `Shape` 图标节点（推荐，避免整行弹跳），在列表刷新后**核对 cell 绑定会话未变且图标可见**再 `playPinBounce(starNode)`；cell 复用（`updateItem`）、取消置顶、滚出可视区立即 `stopPinBounce(starNode)`。开关关闭/classic/reduced 只切金色静态图形不播位移。
2. **04 轻折叠**：`CollapsibleText.java:54–56` 摘要行 `toggle.setOnMouseClicked` 调 `setExpanded(!expanded)`（行 77–83 `textPane.setText(v ? text : "", false); update();`），`ChatView.java:666–676` 构建折叠段。集成只在**用户手点摘要且 `expanding=true`** 路径下、`setExpanded` 完成后对正文容器（如 `CollapsibleText` 的 `textPane` 或其公开 `contentArea()` 外层，避免改 TextArea 内部 opacity 与选区状态冲突时优先传 `textPane`）调 `MicroMotion.playExpandFade(textPane, true)`；收起、连点反向、回放、流式刷新（`setStreamText`）、自动折叠（`finalizeLength`）直接 `playExpandFade(textPane, false)` 落位 opacity=1。箭头 90° 旋转沿用原 chevron 逻辑，不在本辅助层硬算高度。

---

## 6. 测试与门禁凭证

新增测试（`src/test/java`，FX 测试以 `new JFXPanel(); Platform.setImplicitExit(false);` 初始化 toolkit）：
- `com.minion.gui.motion.MotionArbiterTest`（8 用例）
- `com.minion.gui.input.FlowBeamBorderTest`（4 用例）
- `com.minion.gui.task.TaskCapsuleTest`（7 用例）
- `com.minion.gui.theme.RadialThemeTransitionTest`（5 用例）
- `com.minion.gui.effect.MicroMotionTest`（3 用例）
- 连同已有 `com.minion.gui.MotionTest`（2 用例）共 6 类 29 用例。

L0 门禁命令（未加 `-SkipLock`，带 `-LockTimeoutMinutes 60` 排队机器锁）：
`powershell -NoProfile -ExecutionPolicy Bypass -File tools/test-gate/Invoke-TestGate.ps1 -Level L0 -TestClasses MotionArbiterTest,FlowBeamBorderTest,TaskCapsuleTest,RadialThemeTransitionTest,MicroMotionTest,MotionTest -LockTimeoutMinutes 60`

已通过结果：Maven 退出码 0，`receipt.json` `passed=true`，`tests=29, failures=0, errors=0, skipped=0`（回执目录 `target/test-gate-receipts/20261223-172341-019-L0/`）。
