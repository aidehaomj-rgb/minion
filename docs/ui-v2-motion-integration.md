# Wave 1 · W2 动效组件包集成说明（Wave 2 接线手册）

本包（分支 `zhangminjie/ui-v2-motion`）只新增独立组件类、独立测试类与本说明文档，未改动任何现有 GUI 类与 `config.properties`。全部源码兼容 **Java 8**、仅使用 **JavaFX 8 API**（Timeline / PauseTransition / FadeTransition / Shape / ImageView / Circle clip），无 CSS `var()` / `calc()` / `@keyframes`，无网络资源、无新增依赖。

## 0. 总体原则与开关

- **降级总闸不变**：所有组件内部统一调用 `com.minion.gui.Motion.reduced()`（沿用 `-Dminion.animations=auto|full|reduced` 与 `MINION_ANIMATIONS`，不新增档位）。`reduced` 下所有装饰动画立即落位、不跑装饰循环时钟。
- **装饰层纪律**：`FlowBeamBorder` 的边框绘制层 `mouseTransparent=true`、`focusTraversable=false`；不拦截点击、焦点、快捷键或 IME 中文输入；`TaskCapsule` 纯视图，收起不影响任务运行；`RadialThemeTransition` 只裁临时旧图叠层，不裁真实根节点。
- **署名保留**：集成层不得改动 `BuildInfo.DEVELOPER_CREDIT`（`开发者：黄埔海关 张敏杰`）及关于页/标题栏等任何现有署名与文案。

### 建议 Wave 2 使用的独立开关（config.properties / `MinionApp.config().get(key, default)`）

| 开关 key | 建议默认 | 控制对象 | 关闭后的回退行为 |
|---|---|---|---|
| `ui.beam.enabled` | modern 样式下 `"true"`（classic 下 `"false"`） | `FlowBeamBorder`（05） | 不包装输入框（或保持 `IDLE`），沿用原 `RunningIndicator` 表现 |
| `ui.taskCapsule.enabled` | modern 样式下 `"true"` | `TaskCapsule`（03） | 继续用原 `TaskStrip`（注意：不要用 `ui.taskStrip.enabled` 当胶囊回滚开关，那个开关会隐藏整条任务条） |
| `ui.radialTheme.enabled` | **`"false"`（独立试点默认关）** | `RadialThemeTransition`（08） | 直接执行原 `applyTheme(id)`（写 `ui.theme` + `Theme.applyTree(frameRoot, id)`） |
| `ui.microMotion.enabled` | modern 样式下 `"true"`（也可拆成 `ui.microMotion.pin.enabled` 与 `ui.microMotion.collapse.enabled` 两个子项） | `MicroMotion`（06/04） | 06 直接切金色静态星标；04 走原 `CollapsibleText` 即时展开/收起 |

与样式总模式的关系（设计报告「动效仲裁和独立回退」第 5 条）：可另配 `-Dminion.uiStyle=classic|modern`（或对应 config 键）决定整体新旧布局；上述 4 个模块开关在总模式之上再做单模块独立关停，未启用模块完全走旧节点、旧规则。读取示例：

```java
boolean beamEnabled = Boolean.parseBoolean(MinionApp.config().get("ui.beam.enabled", modernUi ? "true" : "false"));
boolean radialEnabled = Boolean.parseBoolean(MinionApp.config().get("ui.radialTheme.enabled", "false"));
```

---

## 1. `com.minion.gui.motion.MotionArbiter`（动效仲裁器）

- 包/类：`com.minion.gui.motion.MotionArbiter`（普通类，非 Node，线程安全）
- 枚举：`MotionArbiter.MotionOwner { NONE, APPROVAL, BROWSER, BEAM, CAPSULE }`
- 接口：`MotionArbiter.ArbiterListener`，方法 `void onArbiterChanged(MotionOwner winner, boolean beamAllowed, boolean capsuleDecorativeMotionAllowed)`

### 构造与公开方法

```java
public MotionArbiter()
public static synchronized MotionArbiter getInstance()

public void setApprovalBlocking(boolean active)
public boolean isApprovalBlocking()
public void setQuestionBlocking(boolean active)      // 附加：提问阻断与审批分开记账，任一存在即 APPROVAL 阻断
public void setBrowserActionActive(boolean active)
public boolean isBrowserActionActive()

public MotionOwner currentWinner()
public boolean isBeamAllowed()
public boolean isCapsuleDecorativeMotionAllowed()

public void addListener(ArbiterListener listener)    // 注册时立即以当前状态回调一次
public void removeListener(ArbiterListener listener) // 窗口关闭/组件销毁时必须移除，防泄漏
```

### 仲裁语义表

| 状态条件 | `winner` | `beamAllowed` | `capsuleDecorativeMotionAllowed` | 效果 |
|---|---|---|---|---|
| `approvalBlocking=true` 或 `questionBlocking=true`（与 browser 叠加也一样） | `APPROVAL` | `false` | `false` | 05 静止只留细线；03 立即落位不播装饰展开；审批/提问控件本身立即可操作 |
| 无审批/提问，`browserActionActive=true` | `BROWSER` | `false` | `true` | 05 静止留细线；03 需要展开显示任务信息时允许展开，更新文字不带动装饰争视觉 |
| 两者都 `false` | `BEAM` | `true` | `true` | 允许 05 流光与 03 手动展开（是否正在运行由 05 自身 state 决定） |

### 集成信号源（Wave 2 接线位置）

1. **审批信号**：`MainWindow.java:492` 已有 `ConfirmSheet.setVisibilityListener(showing -> ...)`（当前只 `runningIndicator.suspend()/resume()`）。在回调里追加：
   `MotionArbiter.getInstance().setApprovalBlocking(showing);`（切到 FX 线程执行，原回调已用 `Platform.runLater` 包裹）。
2. **提问信号（可选与审批分开）**：`InputView.java:1026–1028` 的 `askCard.show(...)` / `askCard.hide()` 处（或 `InputView` 刷新 `askPending` / `h.loop.pendingAskUserId()` 的位置，`InputView.java:870–871, 1015–1016`）调 `MotionArbiter.getInstance().setQuestionBlocking(askCard.isShowingCard())`。若 Wave 2 只调 `setApprovalBlocking`，建议由 `MainWindow` 汇总 `confirmShowing || askShowing` 后统一写入，**不要**在 `askCard.hide` 里单独把审批已置的阻断清成 false（本类的 `setQuestionBlocking` 已做双账本隔离，优先用它）。
3. **浏览器光标动作信号**（`BrowserDockPane` / `cursor/` 只读来源）：
   - 来源 A（现成事件流）：`BrowserCursorBridge.java:265` 订阅的 `BrowserAgentActionEvent`（`BrowserCursorBridge.java:300 onAgentAction(...)`），或 `AgentCursorOverlay` / `BrowserCursorBridge.Sink` 的 `aim` / `press` / `scrollHint`（`BrowserCursorBridge.java:36–40`）回调。Wave 2 可在 `BrowserCursorBridge` 增一个只读监听回调（或外部监听器）转发到 `MotionArbiter.setBrowserActionActive(true)`。
   - 来源 B（轮询/状态兜底）：`SessionManager.browserInFlight(SessionHandle)`（`SessionManager.java:505`）非空，即 `TaskStrip.browserAction(h)` 已在用的信号。缺细粒度回调时按设计报告保守处理：浏览器可见且 `cursorSwitchOn()`（`BrowserDockPane.java:470`）为 true 且有 `browserInFlight` 时判 active。
   - **400ms 稳定延时由集成层触发**：`MotionArbiter` 本身不内置延时器。集成层在收到动作结束（`release` / 最后一条 `BrowserAgentActionEvent`）时启动一个 `PauseTransition(Duration.millis(400))`（或单线程 ScheduledExecutor 延时任务 post 到 FX 线程），每次新动作到达先 `stop()` 旧延时并重新计时，只有连续 400ms 无新动作才调 `setBrowserActionActive(false)`。人工接管（`BrowserDockPane` 的 `takeOver` / `BrowserCursorBridge` takeover）立即取消延时并调 `setBrowserActionActive(false)`（人工接管立即让路）。
4. **仲裁结果分发**（在 `MainWindow` 构造时注册一次，窗口 `WINDOW_HIDDEN`（`MainWindow.java:406`）或销毁时 `removeListener`）：

```java
MotionArbiter.ArbiterListener arbiterListener = (winner, beamAllowed, capsuleAllowed) ->
        Platform.runLater(() -> {
            if (flowBeam != null) flowBeam.setBeamAllowed(beamAllowed && beamSwitchEnabled);
            if (taskCapsule != null) taskCapsule.setDecorativeMotionAllowed(capsuleAllowed);
        });
MotionArbiter.getInstance().addListener(arbiterListener);
```

> 组件的 `setBeamAllowed` / `setState` / `setDecorativeMotionAllowed` 内部已做 FX 线程自切分，直接调用亦安全；监听器回调发生在 `MotionArbiter` 的调用线程上。切会话、切页、窗口隐藏或审批弹窗打开时同时把对应原因置/清，避免残留阻断。

---

## 2. `com.minion.gui.input.FlowBeamBorder`（05 双束流光边框）

- 包/类：`com.minion.gui.input.FlowBeamBorder extends javafx.scene.layout.StackPane`
- 枚举：`FlowBeamBorder.BeamState { IDLE, THINKING, BROWSER, WAITING, FAILED, DONE }`
- 结构：外部把输入节点作为 `content` 放入，本类在 `StackPane` 内叠一层 `mouseTransparent` 的边框层，自身不消费鼠标/键盘事件。

### 构造与公开方法

```java
public FlowBeamBorder(Node content)
public FlowBeamBorder(Node content, double startDelayMs, double periodSeconds) // 测试可调短延迟

public void setContent(Node node)
public Node getContent()
public BeamState getState()
public void setState(BeamState newState)
public void setBeamAllowed(boolean allowed)
public boolean isBeamAllowed()
public boolean isAnimating()              // 旋转光束是否正在转；IDLE/WAITING/FAILED/BROWSER/reduced/启动延迟期均为 false
public boolean isStartDelayPending()      // 300ms 延迟是否还在计时
public double getPeriodSeconds()
public void setPeriodSeconds(double periodSeconds)   // 默认 3.6 秒/圈
public long getStartDelayMillis()         // 默认 300ms
public void setStartDelayMillis(long startDelayMs)
public double getArcRadius()              // 默认 R12（arcWidth/arcHeight = 24）
public void setArcRadius(double arcRadius)
public void setBeamColors(Color colorA, Color colorB) // 默认 #67DFD4（蓝青）与 #C6ADFF（紫粉）
public void dispose()                     // 幂等；停全部 Timeline、移除尺寸/可见性监听；保留 content 子节点
```

### 状态规则

- `IDLE`：无流光，静态细边框（`#3A4656`），所有时钟 `stop()` 且引用置空，`isAnimating()==false`。
- `THINKING`：先静态蓝紫细边（`#7C9BFF`），持续 `startDelayMs`（默认 300ms）后启动双束转动（相隔 180° 顺时针、每 40ms 一步、尾长 12%、光头亮尾渐隐）；`Motion.reduced()` 或 `beamAllowed=false` 时不转，只显示静态边线。
- `BROWSER`：停止旋转，仅保留静态细边线（`#4A5568`）。
- `WAITING`：静态琥珀色边框 `#FFD080`，无旋转。
- `FAILED`：静态红色边框 `#FF9FAD`，无旋转。
- `DONE`：立即停止光束转动，120ms 边框透明度过渡回 `IDLE` 静态色，结束后所有 Timeline 停止。
- `Motion.reduced()`：任何状态都不启动装饰 Timeline，只落对应静态边框色。

### 与 InputView 的非侵入式挂法

现状 `InputView` 层级（`src/main/java/com/minion/gui/input/InputView.java`）：
- `composerShell`（`VBox`，行 107）在行 337 加入 `frame`（行 269 创建的 `VBox`，内含输入区），行 349 把 `askCard` 插在 `composerShell` 索引 0，行 358 `setStatusNode` 把状态节点插在索引 0（状态行/提问卡在 `frame` 外侧）。

推荐包装方式（保持 `frame` 本身及其内部 `TextArea` 引用不变，避免破坏现有测试与 IME 绑定）：

```java
// InputView 构造完 frame 并已加入 composerShell 之后（ui.beam.enabled=true 时）：
int idx = composerShell.getChildren().indexOf(frame);
composerShell.getChildren().remove(frame); // 节点不能同时有两个父容器，先从原父容器摘下
FlowBeamBorder beam = new FlowBeamBorder(frame);
beam.setArcRadius(12); // 与 workbench.css 输入框圆角对齐，必要时按主题调 R13
composerShell.getChildren().add(idx, beam);
```

`FlowBeamBorder` 会填满父容器分配的宽高，光束和静态边线跟随 `beam` 的真实 `width/height` 变化，不遮文字。建议给 `FlowBeamBorder` 在 `composerShell` 里设置 `VBox.setMargin(beam, ...)` 留出 1–2px 外扩空间，避免与原输入框自身 focus 边线叠成双线；关闭 `ui.beam.enabled` 时把 `frame` 从 `beam` 摘下放回 `composerShell` 原索引并调 `beam.dispose()` 即可完全还原。

### 与现有运行/等待状态的信号映射（Wave 2）

`MainWindow` 目前驱动 `RunningIndicator` 的位置（`MainWindow.java:526–574, 608–615, 648–652`）和 `InputView` 刷新处（`InputView.java:986–1028`）同步映射到 `beam.setState(...)`：
- 回合开始 / 模型推理输出且非外部等待、非压缩、非重试：`THINKING`（不要按每个 token delta 重启，只在状态迁移时调 `setState`）。
- 等待用户审批或提问：`setApprovalBlocking` 已由 Arbiter 切断光束；同时可设 `WAITING`（审批结束后若还在运行回到 `THINKING`）。注意 `WAITING` 琥珀色专用于「等待外部作业 / 等待确认」提示，避免把普通生成误读为等待。
- 外部作业等待、重试退避：设计报告要求「重试、外部等待、压缩仅文字，不按片段重启光束」，建议此时切 `IDLE` 或 `BROWSER`（静态细线）并保留 `RunningIndicator` 的计时与状态文字（05 替代的是原 40ms `lineGlow` 与齿轮旋转，**保留** `clockLabel` 秒表与状态文案）。
- 浏览器动作中：由 Arbiter `setBeamAllowed(false)` 自动静止；也可显式 `setState(BROWSER)`，两者都保证 `isAnimating()==false`。
- 正常完成：`DONE`（120ms 淡回 `IDLE`）；异常终止：`FAILED`（静态红框，下一次运行或切会话时恢复）；空闲/清空/换会话：`IDLE`。
- 窗口关闭或包装层永久移除：`beam.dispose()`；窗口临时隐藏：本类 `visibleProperty` 监听已自动停表，恢复可见时按当前 `state` 恢复（受 `beamAllowed` 与 `Motion.reduced()` 约束）。

---

## 3. `com.minion.gui.task.TaskCapsule`（03 任务摘要胶囊）

- 包/类：`com.minion.gui.task.TaskCapsule extends javafx.scene.layout.StackPane`
- 样式类：`v2-task-capsule`；自带内联默认配色（深底 `#232B36`、圆角 16、细边 `#394454`），未挂 modern.css 也可读。
- 内部模型：`TaskCapsule.Step`，公开字段 `public String title; public String status;`（`"done"` 绿勾 Path、`"running"` 蓝圆点 Circle、`"pending"` 空心灰环 Circle、`"failed"` 红叉 Path；不用 emoji，全部由 Shape/Path 绘制）。

### 构造与公开方法

```java
public TaskCapsule()
public static class Step { public Step(); public Step(String title, String status); }

public void setTaskData(String summaryTitle, int doneCount, int totalCount,
                        long elapsedSeconds, java.util.List<Step> steps)
public void setHasActiveTask(boolean hasActiveTask)
public boolean isExpanded()
public void setExpanded(boolean expand)
public void setAnimated(boolean animated)
public boolean isAnimated()
public void setDecorativeMotionAllowed(boolean allowed)
public boolean isDecorativeMotionAllowed()
public void setExpandedWidth(double width)          // 默认 308（收起最小宽 180，收起高约 32）
public double getExpandedWidth()
public void setOnOpenDetail(Runnable onOpenDetail)  // 「详情」按钮回调（ActionEvent consume）
public void setOnStop(Runnable onStop)              // 「停止」按钮回调（ActionEvent consume）
public void dispose()                               // 停展开/收起 Timeline 与秒表 Timeline
public boolean isClockRunning()
public static String formatElapsed(long seconds)    // mm:ss（如 65 -> "01:05"）
```

### 行为要点

- **收起态**：单行胶囊（高约 32，最小宽 180，宽度随标题内容自适应），含状态图形、摘要标题（超长省略号 + Tooltip）、`done/total` 进度、等宽 Consolas 固定宽 46px 计时文本（`mm:ss`，不抖动推移右侧按钮）、箭头。点击标题行（`headerRow`）切换展开/收起。
- **展开态**：默认宽 308，高度随内容自适应；显示 `ProgressBar`、最多前 5 步步骤列表、底部「详情」「停止」两个按钮。点击胶囊内部空白消费事件不外溢、不触发收起；按钮回调精确各执行一次。
- **动画**：展开先宽后高（宽立即起、80ms 后高跟上，总 200ms，末段轻微过冲回弹）；收起 140ms。`setAnimated(false)`、`setDecorativeMotionAllowed(false)` 或 `Motion.reduced()` 时同步即时落位。
- **刷新与隐藏**：`setTaskData` 只更新文本/进度/步骤，不触发展开动画、不翻转 `isExpanded()`。`totalCount<=0` 且 `steps` 为空时自动 `setVisible(false); setManaged(false)`（或 `setHasActiveTask(false)` 强制隐藏）；有任务时自动恢复显示与每秒计时刷新（`isClockRunning()` 仅在有任务且可见时为 true）。

### 与现有 `TaskStrip` 的数据/动作对接

- **数据源**：`TaskStrip.refresh()`（`TaskStrip.java:137–138`）现有取数公式：
  `List<TaskBoardModel.BoardRow> rows = (h == null || h.deleted || !h.isLoaded()) ? emptyList : TaskBoardModel.currentSnapshot(h.session, manager.backgroundRegistryOf(h.id));`
  以及 `TaskBoardModel.reconciliation(h.session)` 与 `manager.browserInFlight(h)`。
- **摘要标题**：复用 `TaskStrip.summaryText(rows, state, browser)`（`TaskStrip.java:338/344/363`），或 `TaskStrip.currentTitle(rows)`（行 327）+ 待确认状态提示。
- **进度计数**：`int[] c = TaskStrip.counts(rows);`（`TaskStrip.java:304`，返回 `[done, total]`，只统计当前工作集清单项与子任务，排除后台进程与已被取代旧项）。不要改用顶栏「运行子任务数」（那是 `TaskDashboard` 口径，`MainWindow.java:461–465`），保持任务条口径不变。
- **耗时**：会话/本轮起始时间差（秒），`setTaskData` 传入 `elapsedSeconds` 后胶囊内部按秒自走，数据刷新对齐基准值即可。
- **步骤映射**：把 `rows`（过滤 `TaskStrip.inWorkingSet(r)` 同口径）映射为 `Step`：
  - `TaskStrip.isDone(r)` -> `"done"`
  - `TaskStrip.isFailed(r)` -> `"failed"`
  - `TaskStrip.isActive(r)` -> `"running"`
  - 其余（pending/waiting 等） -> `"pending"`（待确认文字优先可拼进 `title`）
  `title` 用 `TaskStrip.clip(r.title, ...)` 控制长度。
- **「详情」回调**：直接复用 `MainWindow.java:347–350` 给 `TaskStrip` 的 `openDashboard` 回调：
  `SessionHandle h = manager.currentSession(); if (h != null) new TaskDashboard(stage, manager, h).show();`
  若 Wave 2 保留原行级打开方式，也可改为打开对应任务详情视图。
- **「停止」回调**：与输入框停止键完全同口径（`InputView.java:264, 1261` 调 `manager.stop(current)`）：
  `SessionHandle current = manager.currentSession(); if (current != null) manager.stop(current);`
  不要在收起胶囊或点空白处调用 stop。
- **挂载位置**：`MainWindow.java:345–355` 现在把 `taskStrip` 放在 `conversationColumn = new VBox(chatFindBar, chatHost, taskStrip, inputView)` 中（位于聊天区与输入区之间，`ui.taskStrip.enabled` 控制是否创建）。Wave 2 在 `ui.taskCapsule.enabled=true` 时用 `taskCapsule` 替换该位置的 `taskStrip`（或放在 `TaskStrip` 内收起态容器里，保持外层宽度与占位稳定——设计报告建议「外层一次确定终态布局，避免逐帧挤动聊天和输入」，若外层 `HBox` 居中固定占位 `taskCapsule`，展开/收起动画只在本组件内部尺寸发生，输入框位置不会逐帧跳动）。展开胶囊期间可同时调 `flowBeam.setBeamAllowed(false)` 让 05 暂停，收起后再交回 Arbiter 决定。
- **展开偏好持久化**：如需保留 `ui.taskStrip.expanded`，可在用户点击切换后由集成层监听并写 `config.set("ui.taskStrip.expanded", ...)`，初始用 `setExpanded(saved && !Motion.reduced())` 落位（首帧建议临时 `setAnimated(false)` 初始化后再恢复 true）。
- **清理**：窗口关闭（`MainWindow.java:406` `WINDOW_HIDDEN` 附近）调 `taskCapsule.dispose()`。

---

## 4. `com.minion.gui.theme.RadialThemeTransition`（08 径向主题切换）

- 包/类：`com.minion.gui.theme.RadialThemeTransition`（`final` 静态工具类，私有构造器）
- 常量：`DEFAULT_MAX_BYTES = 16 MiB`（`16L * 1024 * 1024`）、`DEFAULT_DURATION_MS = 320`

### 公开方法

```java
public static void run(Node root, double sceneX, double sceneY, double durationMs, Runnable applyTheme)
public static void run(Node root, double sceneX, double sceneY, Runnable applyTheme) // 默认 320ms
public static double requiredRadius(double w, double h, double x, double y)            // 纯函数：到四角最大距离
public static boolean shouldSkip(long imageWidth, long imageHeight,
                                 boolean reducedMotion, long maxBytes)                 // 纯函数：reduced 或 w*h*4 > maxBytes
public static void cancelActive(Node root)                                             // 取消未完成动画并清旧叠层（不改主题）
```

### 行为与跳过条件

- `Motion.reduced()` 为 true、或 `root == null`：同步立即执行 `applyTheme.run()` 恰好一次，不拍快照、不残留叠层。
- 拍快照（`root.snapshot(SnapshotParameters)`）异常或返回 null，或物理像素 `w*h*4 > 16 MiB`：立即执行 `applyTheme.run()` 返回，不留叠层。
- 正常路径：先拍旧主题快照 -> 执行 `applyTheme.run()` -> 若 `root` 不在 `isShowing()==true` 的 Window 中，或父容器不是 `Pane`，直接返回（不挂叠层）。否则把旧图 `ImageView` 作为 `managed=false`、`mouseTransparent=true` 的临时子节点挂进 `root.getParent()`（原位置原尺寸，`Circle` clip 以点击点局部坐标从 0 扩到 `requiredRadius`）。
- 结束/中断清理：`setOnFinished` 移除叠层并释放 `Image`/`Circle` 引用；`root.sceneProperty()` 变 null 立即清理；同一 `root` 再次调用 `run` 先取消并移除上一次未完成叠层，绝不叠多个残影。所有异常兜底不抛出、不影响已应用的新主题。

### 替换主题菜单点击处

- **替换点**：`MainWindow.java:1175–1178` 的 `private void applyTheme(String id)`（内部现在做 `MinionApp.config().set("ui.theme", id); Theme.applyTree(frameRoot, id);`）。
  调用来源：`MainWindow.java:924–926` 主题菜单项（`Theme.Variant` 菜单回调 `() -> applyTheme(variant.id)`，以及命令面板入口，见设计报告「08」指出的 `MainWindow.java:763–777, 924–926`）。
- **建议接法**：
  1. 若目标主题与当前 `Theme.activeId()` 相同，直接跳过（不播扩散，也不重复写配置）。
  2. 记录触发坐标：鼠标菜单点击时用 `event.getScreenX()/getScreenY()` 作为 `sceneX/sceneY`（`run` 内部会通过 `root.sceneToLocal` 转成 `frameRoot` 局部坐标）；键盘触发或命令面板快捷键无鼠标坐标时传 `Double.NaN, Double.NaN`（本类自动回退到节点中心）或显式传窗口中心场景坐标。
  3. 在 `applyTheme` 内调用：

  ```java
  private void applyTheme(String id) { applyTheme(id, Double.NaN, Double.NaN); }

  private void applyTheme(String id, double sceneX, double sceneY) {
      if (id != null && id.equals(Theme.activeId())) return;
      Runnable apply = () -> {
          MinionApp.config().set("ui.theme", id);
          Theme.applyTree(frameRoot, id);
      };
      if (radialSwitchEnabled) {
          RadialThemeTransition.run(frameRoot, sceneX, sceneY, 320, apply);
      } else {
          apply.run();
      }
  }
  ```

  菜单项需要改从 `MenuItem` 的 `setOnAction(e -> ...)` 取坐标（`ActionEvent` 本身不带场景坐标，可在菜单弹出/项 `onMouseEntered` 记录光标场景坐标，或键盘统一传 `NaN` 走窗口中心）。审批中、浏览器动作中、输入/缩放或连续快速换肤可由集成层直接走 `else` 分支 `apply.run()`（`run` 自身的连续触发也已保证不叠残影）。
  注意 `frameRoot` 若直接就是 `Scene.getRoot()`，则 `frameRoot.getParent() == null`，本类会安全降级为无动画立即换肤；要启用 08，请把根节点外包一层 `StackPane` 作 Scene root，把 `frameRoot` 放在其中（`frameRoot.getParent()` 即为该 `Pane`）。`applyTree` 内部已对 `Parent` 调 `applyCss()`（`Theme.java:73`），符合新画面立即渲染的要求。

---

## 5. `com.minion.gui.effect.MicroMotion`（06 星标微弹 + 04 轻折叠）

- 包/类：`com.minion.gui.effect.MicroMotion`（静态工具类，私有构造器）
- 常量：`PIN_BOUNCE_DURATION_MS = 180`、`EXPAND_FADE_DURATION_MS = 140`、`PIN_GOLD = #E5B545`

### 公开方法

```java
public static void playPinBounce(Node starNode)
public static void stopPinBounce(Node starNode)
public static void applyPinnedGold(javafx.scene.shape.Shape shape, boolean pinned)
public static void playExpandFade(Node contentNode, boolean expanding)
public static void stopExpandFade(Node contentNode)
public static double interpolate(double from, double to, double progress)
```

### 行为

- `playPinBounce`：只动传入的单个图标节点，不动整行容器。先停旧动画并复位（`translateY=0`、`scaleX/scaleY=1`），再播 `scaleY` 压至 0.88（`scaleX` 0.94）-> 上移 3px（`-3.0`）-> 回落过冲 1px（`+1.0`）-> 归位 0，总 180ms。结束后复位并自动从节点 `properties` 移除 Timeline 引用。`Motion.reduced()` 下立即复位不播。
- `applyPinnedGold`（可选辅助）：`pinned=true` 记录原 `fill` 到节点 `properties` 并设为金色；`pinned=false` 恢复原 `fill`（重复调用幂等，不覆盖已保存的原色）。若现有星标不是 `Shape`（如 `Label("★")` 文本或 `SVGPath`），`SVGPath` 本身是 `Shape` 可直接用；文本标签则由集成层直接改 `-fx-text-fill` 金色，无需调此方法。
- `playExpandFade`：`expanding=true` 且非 reduced 时做 140ms `FadeTransition`（0.35 -> 1.0），不计算文字像素高度、不改 `clip`，因此不会裁断 `CollapsibleText` 正文；`expanding=false` 或 `Motion.reduced()` 立即 `setOpacity(1.0)`。连续触发先停旧 FadeTransition。所有 FX 修改内部自动切到 FX 线程。

### 集成位置与信号

1. **06 星标微弹**：
   - 旧侧栏 `SessionListView.java:115–121`：`pinBtn` 的 graphic 是 `SVGPath pinIcon = IconFactory.pin()`（本身就是 `Shape`），在 `pinBtn.setOnAction`（行 121）中，仅当执行的是「置顶」且任务/列表刷新后仍显示同一 `h.session` 时，对 `pinIcon` 调 `MicroMotion.playPinBounce(pinIcon); MicroMotion.applyPinnedGold(pinIcon, true);`（取消置顶调 `stopPinBounce` + `applyPinnedGold(pinIcon, false)`）。
   - 新侧栏 `ProjectSidebarView.java:224–226`（右键菜单 `pin.setOnAction(...)` 调 `manager.setPinned(h, ...)`）与行 341（标题前缀 `"★ "` 字符串）：设计报告建议「标题原为字符串，需拆出图标避免整行弹跳」。Wave 2 在列表 cell 行节点里把 `"★ "` 拆成独立 `SVGPath`/星形 `Shape` 图标节点（普通星标节点作为 cell 子节点），置顶成功后**核对 cell 绑定的 session 仍是原会话**（刷新后同一 session、节点可见）再 `playPinBounce(starNode)`；取消置顶、cell 复用（`updateItem` 换绑数据）、滚出可视区时立即 `MicroMotion.stopPinBounce(starNode)` 复位，防止复用串动画。金色按当前主题微调对比色即可（默认 `PIN_GOLD` 深浅底均可读）。
2. **04 轻折叠**：
   - `CollapsibleText.java:54–56` 摘要行 `toggle.setOnMouseClicked` -> `setExpanded(!expanded)`；`setExpanded` 在行 77–83 执行 `textPane.setText(v ? text : "", false); update();`，高度展开/收起由现有 `CollapsibleText` 布局完成。
   - 集成方式：只在**用户手点摘要行**且 `expanding=true` 的路径（区分于 `finalizeLength()`、`setStreamText`、流式定稿和自动折叠）里，在 `setExpanded` 完成后调 `MicroMotion.playExpandFade(textPane, true)`；收起、连点反向落位、回放、流式刷新、自动折叠、切页时调 `MicroMotion.stopExpandFade(textPane)`（或 `playExpandFade(textPane, false)` 立即恢复 opacity 1）。箭头旋转沿用现有 `chevron` SVG 切换（若改旋转过渡需限 90° 手点触发，不在本包范围内）。

---

## 6. 测试与验收命令

本包新增测试类（均位于 `src/test/java`）：
- `com.minion.gui.motion.MotionArbiterTest`（纯逻辑，含并发与组合优先级）
- `com.minion.gui.input.FlowBeamBorderTest`（FX，JFXPanel 初始化，验证延迟启动、状态停表、reduced、幂等 dispose）
- `com.minion.gui.task.TaskCapsuleTest`（FX，显隐/落位/刷新不重演/回调与冒泡隔离）
- `com.minion.gui.theme.RadialThemeTransitionTest`（纯计算 + FX，16MiB 边界、跳过路径、真实 Stage 叠层不叠加与清理）
- `com.minion.gui.effect.MicroMotionTest`（插值纯函数 + FX reduced/非 reduced 落位）

门禁命令（工作树根目录，排队等机器锁，不加 `-SkipLock`）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools/test-gate/Invoke-TestGate.ps1 -Level L0 -TestClasses MotionArbiterTest,FlowBeamBorderTest,TaskCapsuleTest,RadialThemeTransitionTest,MicroMotionTest,MotionTest -LockTimeoutMinutes 60
```

FX 测试统一用 `@BeforeClass` 中 `new JFXPanel(); Platform.setImplicitExit(false);` 初始化 toolkit，与仓库现有 `ContextRingItemsFxTest` 一致。涉及 `Motion.reduced()` 的测试显式设置并恢复 `System.setProperty("minion.animations", ...)`，不受测试机软件/硬件管线差异影响。
