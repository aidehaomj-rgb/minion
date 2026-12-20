package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;

import java.awt.Robot;
import java.awt.event.InputEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 计算机使用·窗口：按标题找窗口并激活 / 最大化 / 还原 / 最小化 / 移动 / 缩放 / 置顶 / 温和关闭。
 *  W12 起加上原生控件通道（面向没有调试端口的桌面软件）：action=ui_tree 列出窗口的 UIA 控件树并编号 @c1..@cN，
 *  click_control / ui_invoke / ui_set_value 按编号操作控件，三者都要带 ui_tree 返回的 observationId（见 ComputerUseSession：
 *  之后只要前台窗口变了或做过别的操作，这份观察就作废）。
 *  list 与 ui_tree 只读；激活低干扰；移动、缩放、置顶、关闭和三个控件操作是高危（走确认）。 */
public final class WindowTool implements Tool {
    private static final List<String> CONTROL_ACTIONS = Arrays.asList("click_control", "ui_invoke", "ui_set_value",
            "ui_toggle", "ui_select", "ui_expand", "ui_collapse", "ui_scroll");
    /** 允许 background=true 静默执行的控件动作（不切前台、不动鼠标、不回退物理点击）。 */
    private static final List<String> BACKGROUND_ACTIONS = Arrays.asList("ui_invoke", "ui_set_value",
            "ui_toggle", "ui_select", "ui_expand", "ui_collapse", "ui_scroll");
    private static final String ACTION_LIST = "list/activate/maximize/restore/minimize/move/resize/alwaysOnTop/close/ui_tree/ui_find/click_control/ui_invoke/ui_set_value/ui_toggle/ui_select/ui_expand/ui_collapse/ui_scroll";
    private static final int TREE_OUTPUT_LIMIT = 28000;
    /** 控件引用编号上限（与浏览器侧 e1–e9999 对齐）与单次最多控件数。 */
    static final int MAX_REF_NUMBER = 9999;
    static final int MAX_CONTROLS = 300;

    /** 真正的鼠标点击（坐标已换算成本进程的逻辑像素）。单测换成只记录的实现，不动真实鼠标。 */
    interface Clicker { void click(int x, int y) throws Exception; }

    /** 读写别的进程里控件文字的途径；生产环境是 WM_SETTEXT / WM_GETTEXT。 */
    interface ControlText { boolean set(Pointer hwnd, String value); String get(Pointer hwnd); }

    /** 逻辑坐标处最上层窗口是否属于 root。 */
    interface HitTest { boolean belongs(int x, int y, Pointer root); }

    private static final Clicker ROBOT_CLICKER = new Clicker() {
        @Override public void click(int x, int y) throws Exception {
            Robot robot = new Robot();
            robot.mouseMove(x, y);
            robot.delay(150);
            robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
            robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        }
    };

    private final ComputerUseSession session;
    private final UiaClient uia;
    private final Clicker clicker;
    // 把对 Win32Gui 的静态调用收成可替换的口子：生产环境就是真实实现，单测换成假窗口、假缩放
    java.util.function.Function<String, List<Win32Gui.WindowInfo>> windows = Win32Gui::findWindows;
    java.util.function.Function<Long, Win32Gui.WindowInfo> byHandle = Win32Gui::topLevelWindow;
    java.util.function.Supplier<Win32Gui.WindowInfo> foreground = Win32Gui::foregroundWindow;
    java.util.function.Function<Pointer, List<Win32Gui.MenuItem>> menu = Win32Gui::menuBar;
    java.util.function.Function<Pointer, String> windowClass = Win32Gui::windowClass;
    java.util.function.Supplier<Double> scale = Win32Gui::screenScale;
    java.util.function.BiPredicate<Win32Gui.WindowInfo, Boolean> topMost = Win32Gui::alwaysOnTop;
    java.util.function.Function<Win32Gui.WindowInfo, Win32Gui.ActivateStatus> activator = Win32Gui::activateWithStatus;
    java.util.function.Predicate<Pointer> isWindow = Win32Gui::isWindow;
    java.util.function.Predicate<Pointer> isHung = Win32Gui::isHung;
    java.util.function.Predicate<Pointer> isIconic = Win32Gui::isIconic;
    java.util.function.BiPredicate<Pointer, Pointer> belongsToRoot = Win32Gui::belongsToRoot;
    java.util.function.Supplier<String> foregroundFingerprint = Win32Gui::foregroundFingerprint;
    ControlText text = new ControlText() {
        @Override public boolean set(Pointer hwnd, String value) { return Win32Gui.setControlText(hwnd, value); }
        @Override public String get(Pointer hwnd) { return Win32Gui.controlText(hwnd); }
    };
    HitTest hitTest = new HitTest() {
        @Override public boolean belongs(int x, int y, Pointer root) { return Win32Gui.pointBelongsTo(x, y, root); }
    };
    long uiaTimeoutMs = UiaBridge.DEFAULT_TIMEOUT_MS;

    public WindowTool() { this(new ComputerUseSession(), new UiaBridge(), ROBOT_CLICKER); }
    public WindowTool(ComputerUseSession session, UiaClient uia) { this(session, uia, ROBOT_CLICKER); }
    WindowTool(ComputerUseSession session, UiaClient uia, Clicker clicker) {
        this.session = session;
        this.uia = uia;
        this.clicker = clicker;
    }

    @Override public String name() { return "Window"; }

    @Override public String description() {
        return "计算机使用-窗口管理。action=list：可见窗口清单（标题/PID/矩形/句柄）；"
                + "action=activate：按标题模糊匹配把窗口切到前台；"
                + "action=maximize / restore / minimize：最大化 / 还原 / 最小化（可逆）；"
                + "action=move：移动并缩放到 x,y,w,h；action=resize：只改大小 w,h；action=alwaysOnTop：置顶（on=true）或取消（on=false）；"
                + "action=close：温和关闭（等同点关闭按钮，未保存内容应用会弹确认）；"
                + "action=ui_tree：列出窗口的原生控件树（@c1..@cN：类型/名称/类名/屏幕矩形，深度≤6、最多 300 个，传统菜单栏一并列出），"
                + "返回 observationId；不给 title 和 hwnd 时取当前前台窗口；默认保留完整树（prune=false），传 prune=true 可剪掉无名无交互的布局容器（保留编辑框类控件）；"
                + "同窗口连续的 ui_tree / ui_find 沿用未变控件的 ref（首次、切换窗口或编号接近上限时重置；切换 prune 不重置 ref，但 diff=true 会回退完整树）；"
                + "diff=true 只显示与上一棵同窗口树不同的控件（+ 新增、~ 变化、- 消失；无变化时提示 @no_change；首次、切换窗口、前一次为 ui_find 局部查找、切换 prune 模式或 ref 重置时回退完整树并说明原因）；"
                + "action=ui_find：按关键词在控件树里直接找（value=关键字，名称 / 类名 / 自动化ID / 类型里包含就算），只列命中的控件（maxResults 默认 30），"
                + "不用读整棵树；它是局部展示，下一次 ui_tree(diff=true) 会回退完整树并说明原因；ref 和 observationId 与同一时刻的 ui_tree 一致，命中的控件可以直接 click_control / ui_invoke / ui_set_value；"
                + "action=click_control / ui_invoke / ui_set_value：按 ref 操作 ui_tree 里的控件（都要带同一个 observationId），"
                + "click_control 点控件中心，ui_invoke 走 InvokePattern，ui_set_value 填入 value；ui_toggle / ui_select / ui_expand / ui_collapse 走对应 UIA Pattern 并回读状态。"
                + "ui_scroll 走 UIA ScrollPattern（direction=up/down/left/right，amount=1-30，默认 3）并回读滚动位置。"
                + "background=true（默认 false）可在不切前台、不动鼠标的情况下后台静默操作支持 Pattern 的控件或编辑框：仅支持 ui_invoke（必须支持 InvokePattern，绝不回退点击）、ui_set_value（优先 ValuePattern，无 Pattern 时只对属于该窗口的编辑框 WM_SETTEXT）、ui_toggle / ui_select / ui_expand / ui_collapse / ui_scroll；"
                + "click_control、传统菜单项、窗口布局写动作（activate/move/resize/alwaysOnTop/close/maximize/restore/minimize）与最小化窗口不支持后台静默；执行前后前台若被目标程序自行抢占会如实提示。"
                + "title 为标题子串（忽略大小写），hwnd 为 list 给出的窗口句柄。操作后可 Screen 截图或再 ui_tree 验证。";
    }

    @Override public JsonObject schema() {
        JsonObject schema = com.minion.core.tools.SchemaGenerator.objectSchema(description(),
                new String[]{"action", "title", "hwnd", "x", "y", "w", "h", "on", "ref", "observationId", "value", "depth", "maxControls", "prune", "diff", "maxResults", "background", "direction", "amount"},
                new String[]{"action"});
        JsonObject props = schema.getAsJsonObject("properties");
        for (String k : new String[]{"x", "y", "w", "h", "depth", "maxControls", "maxResults", "amount"}) props.getAsJsonObject(k).addProperty("type", "integer");
        JsonObject on = new JsonObject(); on.addProperty("type", "boolean"); props.add("on", on);
        JsonObject background = new JsonObject();
        background.addProperty("type", "boolean");
        background.addProperty("description", "是否后台静默执行（默认 false）：不切前台、不动鼠标；仅支持 Pattern / 编辑框类控件动作，click_control / 菜单项 / 窗口布局写动作 / 最小化窗口会被拒绝");
        props.add("background", background);
        JsonObject direction = new JsonObject();
        direction.addProperty("type", "string");
        direction.addProperty("description", "ui_scroll 的滚动方向：up / down / left / right");
        props.add("direction", direction);
        JsonObject prune = new JsonObject();
        prune.addProperty("type", "boolean");
        prune.addProperty("description", "是否剪掉无名无交互的布局容器（默认 false 保留完整树；传 true 才剪枝，保留编辑框类控件）");
        props.add("prune", prune);
        JsonObject diff = new JsonObject();
        diff.addProperty("type", "boolean");
        diff.addProperty("description", "是否只列出与上一份同窗口控件树的变化（默认 false；true 时用 + 新增、~ 变化、- 消失；首次、切换窗口、前一次为 ui_find 局部查找、切换 prune 模式或 ref 重置时回退完整树并说明原因）");
        props.add("diff", diff);
        return schema;
    }

    /** 改变窗口位置、大小、层级、关闭窗口，或在别的程序里点击/调用控件/填文字，都可能影响用户正在做的事：进确认。
     *  list / ui_tree / activate / maximize / restore / minimize 低危。 */
    @Override public boolean isHighRisk(JsonObject args) {
        String a = str(args, "action");
        return "close".equals(a) || "move".equals(a) || "resize".equals(a) || "alwaysOnTop".equals(a) || CONTROL_ACTIONS.contains(a);
    }

    /** list 与 ui_tree / ui_find 只读：计划回合和意图守卫放行（它们会跑一次 PowerShell 读控件树，但不改变任何东西）。 */
    @Override public boolean isReadOnly(JsonObject args) {
        String a = str(args, "action");
        return "list".equals(a) || "ui_tree".equals(a) || "ui_find".equals(a);
    }

    /** 确认卡上说明这次要对哪个控件做什么（ref 只有 ui_tree 之后才有意义）。 */
    @Override public String riskDetail(JsonObject args) {
        String a = str(args, "action"), ref = str(args, "ref");
        String base = null;
        if ("click_control".equals(a)) base = "点击窗口里的控件 " + ref;
        else if ("ui_invoke".equals(a)) base = "调用窗口里的控件 " + ref;
        else if ("ui_set_value".equals(a)) base = "给窗口里的控件 " + ref + " 填入文本";
        else if ("ui_toggle".equals(a)) base = "切换窗口里的控件 " + ref;
        else if ("ui_select".equals(a)) base = "选中窗口里的控件 " + ref;
        else if ("ui_expand".equals(a)) base = "展开窗口里的控件 " + ref;
        else if ("ui_collapse".equals(a)) base = "折叠窗口里的控件 " + ref;
        else if ("ui_scroll".equals(a)) base = "滚动窗口里的控件 " + ref;
        if (base == null) return null;
        Boolean background = backgroundValue(args);
        if (background == null) return "参数类型异常（background 必须是布尔标量），按高危处理：" + base;
        if (!background) return base;
        return "【后台静默】" + base + "（目标窗口：「" + targetTitle(args) + "」）";
    }

    @Override public ToolResult execute(JsonObject args) {
        String action = str(args, "action");
        if ("list".equals(action)) {
            List<Win32Gui.WindowInfo> found = Win32Gui.visibleWindows();
            StringBuilder sb = new StringBuilder("可见窗口（前台在前）：\n");
            int i = 1;
            for (Win32Gui.WindowInfo w : found) {
                if (sb.length() > 6000) { sb.append("…（已截断）"); break; }
                sb.append(i++).append(". ").append(w.title).append(" | pid=").append(w.pid)
                        .append(" | 矩形=").append(w.x).append(',').append(w.y).append(' ').append(w.w).append('x').append(w.h)
                        .append(" | hwnd=").append(hex(w.hwnd)).append('\n');
            }
            return ToolResult.success(sb.toString());
        }
        if (!Arrays.asList("activate", "maximize", "restore", "minimize", "move", "resize", "alwaysOnTop", "close",
                "ui_tree", "ui_find", "click_control", "ui_invoke", "ui_set_value", "ui_toggle", "ui_select", "ui_expand", "ui_collapse", "ui_scroll").contains(action))
            return ToolResult.error("action 必须是 " + ACTION_LIST);
        Boolean background = backgroundValue(args);
        if (background == null)
            return ToolResult.errorWithoutSideEffects("background 参数必须是布尔标量（true/false），不接受数组 / 对象；未执行");
        if (background && !"ui_tree".equals(action) && !"ui_find".equals(action) && !CONTROL_ACTIONS.contains(action))
            return ToolResult.errorWithoutSideEffects("动作 " + action + " 不支持 background=true 后台静默（窗口布局写动作会改变窗口状态）；未执行");
        if ("ui_tree".equals(action) || "ui_find".equals(action)) return uiTree(args);
        if (CONTROL_ACTIONS.contains(action)) return controlAction(action, args);
        Resolved target = resolve(str(args, "title"));
        if (target.error != null) return ToolResult.error(target.error);
        Win32Gui.WindowInfo w = target.window;
        if ("activate".equals(action)) {
            Win32Gui.ActivateStatus status = activator.apply(w);
            if (status == null) status = Win32Gui.ActivateStatus.UNAVAILABLE;
            if (status.ok()) {
                ComputerUseSession.InputTarget input = session.bindInputTarget();
                return ToolResult.success("已激活窗口：" + w.title + " inputTargetId=" + input.id
                        + "；Keyboard 输入必须携带此 ID，输入前仍会复核前台窗口");
            }
            if (status == Win32Gui.ActivateStatus.HUNG)
                return ToolResult.errorWithoutSideEffects("激活失败（目标窗口无响应/假死）：" + w.title
                        + "；已停止激活，请等待程序恢复或交由人工处理");
            if (status == Win32Gui.ActivateStatus.INVALID_WINDOW)
                return ToolResult.errorWithoutSideEffects("激活失败（窗口已关闭或句柄失效）：" + w.title);
            if (status == Win32Gui.ActivateStatus.UNAVAILABLE)
                return ToolResult.errorWithoutSideEffects("激活失败（当前环境不支持 Win32 窗口控制）：" + w.title);
            return ToolResult.error("激活失败（前台锁定或目标窗口权限更高）：" + w.title + "；可重试或先点击任务栏");
        }
        if ("maximize".equals(action)) { Win32Gui.maximize(w); return ToolResult.success("已最大化：" + w.title); }
        if ("restore".equals(action)) { Win32Gui.restore(w); return ToolResult.success("已还原：" + w.title); }
        if ("minimize".equals(action)) {
            Win32Gui.minimize(w);
            return ToolResult.success("已请求最小化：" + w.title);
        }
        if ("move".equals(action) || "resize".equals(action)) {
            boolean whole = "move".equals(action);
            int x = whole ? ToolArguments.integer(args, "x", w.x) : w.x, y = whole ? ToolArguments.integer(args, "y", w.y) : w.y;
            int width = ToolArguments.integer(args, "w", whole ? w.w : -1), height = ToolArguments.integer(args, "h", whole ? w.h : -1);
            if (width < 50 || width > 20000 || height < 50 || height > 20000)
                return ToolResult.error(whole ? "move 需要 w、h 在 50–20000 像素之间" : "resize 需要 w、h（50–20000 像素）");
            return Win32Gui.move(w, x, y, width, height)
                    ? ToolResult.success((whole ? "已移动窗口：" : "已调整大小：") + w.title + " → 矩形 " + x + ',' + y + ' ' + width + "x" + height)
                    : ToolResult.error("窗口移动 / 缩放失败：" + w.title);
        }
        if ("alwaysOnTop".equals(action)) {
            boolean on = ToolArguments.bool(args, "on", true);
            return topMost.test(w, on)
                    ? ToolResult.success((on ? "已置顶：" : "已取消置顶：") + w.title)
                    : ToolResult.error("置顶设置失败：" + w.title);
        }
        if ("close".equals(action)) {
            boolean ok = Win32Gui.close(w);
            return ok ? ToolResult.success("已发送关闭请求（WM_CLOSE）：" + w.title + "；若有未保存内容应用会弹确认")
                    : ToolResult.error("关闭请求发送失败：" + w.title);
        }
        return ToolResult.error("action 必须是 " + ACTION_LIST);   // 上面已校验过动作名，这里只为编译器
    }

    // ---- 原生控件通道（W12）----

    /** 控件树里的一项：UIA 控件，或菜单栏里直读出来的菜单项。矩形已换算成本进程的逻辑像素。 */
    static final class Entry {
        final String ref;
        final int depth;
        final UiaBridge.Control control;   // null = 菜单栏直读的项
        final Win32Gui.MenuItem item;
        final int[] rect;                  // x,y,w,h

        Entry(String ref, int depth, UiaBridge.Control control, Win32Gui.MenuItem item, int[] rect) {
            this.ref = ref;
            this.depth = depth;
            this.control = control;
            this.item = item;
            this.rect = rect;
        }

        String name() { return control != null ? control.name : (item == null ? "" : item.text); }
        String type() { return control != null ? control.controlType : "MenuItem"; }
        boolean enabled() { return control != null ? control.enabled : (item != null && item.enabled); }
    }

    /** 最近一次 ui_tree 的结果，和它产出的观察绑在一起：观察作废，这份树也就不能再用。 */
    static final class Tree {
        final String observationId;
        final String title;
        final int pid;
        final Pointer hwnd;
        final long handle;
        final List<Entry> entries;
        final int uiaCount;
        final boolean truncated;
        final int menuCount;
        /** 物理像素 / 逻辑像素 */
        final double factor;
        /** UIA 的窗口宽度与本进程看到的是否对得上；对不上时 UIA 控件的坐标不可信，不能按坐标点击 */
        final boolean coordsTrusted;
        /** 本次是否启用了 prune 过滤 */
        final boolean pruned;
        /** 本次是否沿用了上一棵同窗口树的 ref */
        final boolean refsCarried;
        /** 本次已使用的最大编号，供下一轮顺延 */
        final int maxRef;
        /** 未剪枝全量节点（控制 + 菜单项）的身份键 → Entry，仅用于下一轮稳 ref */
        final Map<String, Entry> allByKey;
        /** 本次实际展示给模型的 entries 的身份键 → Entry，用于下一轮 diff 精确比对 */
        final Map<String, Entry> visibleByKey;
        /** 本次是否只是 ui_find 的局部展示（不能作为下一次 ui_tree(diff=true) 的模型已见基线） */
        final boolean partialView;
        /** 读取控件树时目标窗口是否不在前台（不在前台时提示可用 background=true 静默操作） */
        final boolean backgroundWindow;

        Tree(String observationId, String title, int pid, Pointer hwnd, List<Entry> entries, int uiaCount, boolean truncated,
                int menuCount, double factor, boolean coordsTrusted, boolean pruned, boolean refsCarried, int maxRef,
                Map<String, Entry> allByKey, Map<String, Entry> visibleByKey, boolean partialView) {
            this(observationId, title, pid, hwnd, entries, uiaCount, truncated, menuCount, factor, coordsTrusted, pruned,
                    refsCarried, maxRef, allByKey, visibleByKey, partialView, false);
        }

        Tree(String observationId, String title, int pid, Pointer hwnd, List<Entry> entries, int uiaCount, boolean truncated,
                int menuCount, double factor, boolean coordsTrusted, boolean pruned, boolean refsCarried, int maxRef,
                Map<String, Entry> allByKey, Map<String, Entry> visibleByKey, boolean partialView, boolean backgroundWindow) {
            this.observationId = observationId;
            this.title = title;
            this.pid = pid;
            this.hwnd = hwnd;
            this.handle = hwnd == null ? 0 : Pointer.nativeValue(hwnd);
            this.entries = entries;
            this.uiaCount = uiaCount;
            this.truncated = truncated;
            this.menuCount = menuCount;
            this.factor = factor;
            this.coordsTrusted = coordsTrusted;
            this.pruned = pruned;
            this.refsCarried = refsCarried;
            this.maxRef = maxRef;
            this.allByKey = allByKey;
            this.visibleByKey = visibleByKey;
            this.partialView = partialView;
            this.backgroundWindow = backgroundWindow;
        }

        Entry find(String ref) {
            for (Entry e : entries) if (e.ref.equals(ref)) return e;
            return null;
        }
    }

    private volatile Tree tree;

    /** 最近一次 ui_tree 的结果（单测用）；还没有则返回 null。 */
    Tree tree() { return tree; }

    /** 后台静默审计用：这个 observationId 对应的控件树是否属于当前目标窗口（观察仍有效时返回句柄，否则 0 fail-closed）。 */
    long targetHandleFor(String observationId) {
        Tree current = tree;
        String id = observationId == null ? "" : observationId.trim();
        if (current == null || id.isEmpty() || !current.observationId.equals(id)) return 0;
        ComputerUseSession.Observation observation = session.observation(id);
        return observation != null && observation.targetHandle == current.handle ? current.handle : 0;
    }

    private static final class Resolved {
        final Win32Gui.WindowInfo window;
        final String error;

        Resolved(Win32Gui.WindowInfo window, String error) {
            this.window = window;
            this.error = error;
        }
    }

    private Resolved resolve(String title) {
        if (title.isEmpty()) return new Resolved(null, "除 list 外的动作都需要 title（标题子串）");
        return resolveByTitle(title);
    }

    private Resolved resolveByTitle(String title) {
        List<Win32Gui.WindowInfo> matches = windows.apply(title);
        if (matches.isEmpty()) return new Resolved(null, "未找到标题包含「" + title + "」的可见窗口；可用 action=list 查看当前窗口");
        if (matches.size() > 1) {
            StringBuilder ambiguous = new StringBuilder("标题匹配到 ").append(matches.size())
                    .append(" 个窗口，拒绝猜测。请提供更完整标题：");
            for (Win32Gui.WindowInfo candidate : matches)
                ambiguous.append("\n- ").append(candidate.title).append(" | pid=").append(candidate.pid)
                        .append(" | hwnd=").append(hex(candidate.hwnd));
            return new Resolved(null, ambiguous.toString());
        }
        return new Resolved(matches.get(0), null);
    }

    private ToolResult uiTree(JsonObject args) {
        String title = str(args, "title"), handle = str(args, "hwnd");
        boolean find = "ui_find".equals(str(args, "action"));
        String needle = str(args, "value");
        int maxResults = ToolArguments.intInRange(args, "maxResults", 30, 1, 300);
        if (find && needle.isEmpty()) return ToolResult.error("ui_find 需要 value（要找的文字：控件的名称 / 类名 / 自动化ID / 类型里包含就算）");
        Win32Gui.WindowInfo w;
        if (!handle.isEmpty()) {
            Long parsed = parseHandle(handle);
            if (parsed == null) return ToolResult.error("hwnd 要是 list 给出的窗口句柄（十进制或 0x 开头的十六进制）");
            w = byHandle.apply(parsed);
            if (w == null) return ToolResult.error("句柄 " + handle + " 不是顶层窗口的句柄（窗口可能已关闭）；可用 action=list 查看当前窗口");
        } else if (!title.isEmpty()) {
            Resolved target = resolveByTitle(title);
            if (target.error != null) return ToolResult.error(target.error);
            w = target.window;
        } else {
            w = foreground.get();
            if (w == null) return ToolResult.error("当前没有前台窗口；请用 title 或 hwnd 指定窗口，或先 action=list 查看");
        }
        if (w.hwnd == null) return ToolResult.error("拿不到这个窗口的句柄，读不了控件树");
        int depth = ToolArguments.intInRange(args, "depth", 6, 1, 12);
        int maxControls = ToolArguments.intInRange(args, "maxControls", 300, 1, 300);
        boolean prune = ToolArguments.bool(args, "prune");
        boolean diffRequested = ToolArguments.bool(args, "diff");
        long handleValue = Pointer.nativeValue(w.hwnd);
        UiaBridge.Result result = uia.run(UiaBridge.Request.tree(handleValue, depth, maxControls), uiaTimeoutMs);
        String failure = failure(result);
        if (failure != null) return ToolResult.error(failure);

        double factor = scale.get();
        // 用同一个窗口的两份宽度交叉校验：UIA 给的是物理像素，本进程 GetWindowRect 给的是逻辑像素
        DpiMapper.Calibration calibration = result.controls.isEmpty() ? DpiMapper.Calibration.UNKNOWN
                : DpiMapper.calibration(result.controls.get(0).w, w.w, factor);
        boolean uiaHasMenu = false;
        for (UiaBridge.Control c : result.controls)
            if ("MenuItem".equals(c.controlType) || "MenuBar".equals(c.controlType) || "Menu".equals(c.controlType)) uiaHasMenu = true;
        List<Win32Gui.MenuItem> menuItems = uiaHasMenu ? java.util.Collections.<Win32Gui.MenuItem>emptyList() : menu.apply(w.hwnd);

        // 先在未剪枝的完整控件集合 + 菜单项上分配 ref，再按 prune 过滤展示列表：
        // 切换 prune 或 ui_find 时同一控件的 @cN 仍保持一致。
        List<Entry> candidates = new ArrayList<Entry>();
        for (UiaBridge.Control c : result.controls)
            candidates.add(new Entry("", c.depth, c, null, DpiMapper.rectToLogical(c.x, c.y, c.w, c.h, factor)));
        for (Win32Gui.MenuItem item : menuItems)
            candidates.add(new Entry("", 1, null, item, new int[] {item.x, item.y, item.w, item.h}));
        Tree previous = tree;
        boolean carried = previous != null && previous.handle == handleValue
                && previous.maxRef + candidates.size() <= MAX_REF_NUMBER;
        Map<String, Integer> seen = new HashMap<String, Integer>();
        Set<String> used = new HashSet<String>();
        Map<String, Entry> allByKey = new LinkedHashMap<String, Entry>();
        List<Entry> assigned = new ArrayList<Entry>(candidates.size());
        List<String> assignedKeys = new ArrayList<String>(candidates.size());
        int nextRef = carried ? previous.maxRef + 1 : 1;
        for (Entry candidate : candidates) {
            String key = identityKey(candidate, seen);
            Entry old = carried ? previous.allByKey.get(key) : null;
            String ref;
            if (old != null && sameControlKind(old, candidate) && !used.contains(old.ref)) ref = old.ref;
            else ref = "@c" + (nextRef++);
            used.add(ref);
            Entry entry = new Entry(ref, candidate.depth, candidate.control, candidate.item, candidate.rect);
            assigned.add(entry);
            assignedKeys.add(key);
            allByKey.put(key, entry);
        }
        int maxRef = 0;
        for (Entry entry : assigned) {
            if (!entry.ref.startsWith("@c")) continue;
            try { maxRef = Math.max(maxRef, Integer.parseInt(entry.ref.substring(2))); }
            catch (NumberFormatException notANumber) { /* 只会是脚本生成的 @c数字 */ }
        }
        if (carried) maxRef = Math.max(maxRef, previous.maxRef);
        List<Entry> entries = new ArrayList<Entry>();
        Map<String, Entry> visibleByKey = new LinkedHashMap<String, Entry>();
        for (int i = 0; i < assigned.size(); i++) {
            Entry entry = assigned.get(i);
            if (prune && entry.control != null && !interesting(entry.control)) continue;
            entries.add(entry);
            visibleByKey.put(assignedKeys.get(i), entry);
        }

        Win32Gui.WindowInfo foregroundNow = null;
        try { foregroundNow = foreground.get(); } catch (Throwable unavailable) { foregroundNow = null; }
        boolean backgroundWindow = foregroundNow == null || foregroundNow.hwnd == null || !foregroundNow.hwnd.equals(w.hwnd);
        // 观察的范围取整个主屏、比例 1：之后 Mouse 带这个 observationId 时，坐标就是屏幕坐标。
        // 同时绑定目标窗口（句柄/PID/标题）：background=true 的静默动作按目标窗口核验，不要求前台指纹一致。
        ComputerUseSession.Observation observation = session.observeWindow(ScreenArea.bounds(false), 1.0, handleValue, w.pid, w.title);
        Tree built = new Tree(observation.id, w.title, w.pid, w.hwnd, entries, result.controls.size(), result.truncated,
                menuItems.size(), factor, calibration == DpiMapper.Calibration.CONSISTENT, prune, carried, maxRef,
                allByKey, visibleByKey, find, backgroundWindow);
        tree = built;
        if (find) return findResult(built, needle, result, menuItems, calibration, maxResults);
        if (!diffRequested) return ToolResult.success(render(built, result, menuItems, calibration));
        String unavailable = diffUnavailableReason(previous, built);
        if (unavailable != null)
            return ToolResult.success(render(built, result, menuItems, calibration) + "\nUIA Diff 不可用" + unavailable);
        return ToolResult.success(renderDiff(previous, built, result, menuItems, calibration));
    }

    static boolean interesting(UiaBridge.Control control) {
        if (control == null) return false;
        if (control.name != null && !control.name.trim().isEmpty()) return true;
        if (control.supports("Invoke") || control.supports("Value") || control.supports("Toggle")
                || control.supports("Select") || control.supports("Expand")) return true;
        if (Win32Gui.isEditLike(control.className)) return true;
        return !Arrays.asList("Pane", "Group", "Custom", "Image", "Text").contains(control.controlType);
    }

    /** 三类节点身份键：有效 runtimeId 的 UIA 控件 rid:…、无有效 runtimeId 的 UIA 控件复合兜底 fb:…#ordinal、菜单项 menu:…#ordinal。 */
    static String identityKey(Entry entry, Map<String, Integer> seen) {
        if (entry == null) return "null";
        if (entry.control != null) {
            UiaBridge.Control c = entry.control;
            String rid = UiaBridge.normalizeRuntimeId(c.runtimeId);
            if (!rid.isEmpty()) {
                String base = "rid:" + rid;
                int ordinal = seen.containsKey(base) ? seen.get(base) : 0;
                seen.put(base, ordinal + 1);
                return ordinal == 0 ? base : base + "#" + ordinal;
            }
            String base = "fb:" + c.typeId + '\0' + safe(c.controlType) + '\0' + safe(c.automationId) + '\0'
                    + safe(c.className) + '\0' + safe(c.name) + '\0' + c.depth;
            int ordinal = seen.containsKey(base) ? seen.get(base) : 0;
            seen.put(base, ordinal + 1);
            return base + "#" + ordinal;
        }
        Win32Gui.MenuItem item = entry.item;
        int index = item == null ? -1 : item.index;
        String base = "menu:" + index + '\0' + (item == null ? "" : safe(item.text));
        int ordinal = seen.containsKey(base) ? seen.get(base) : 0;
        seen.put(base, ordinal + 1);
        return base + "#" + ordinal;
    }

    /** 按 rid 命中旧节点后复核是不是同一种控件（类型 / 类名 / 自动化 ID）：不一致就不继承旧 ref。 */
    static boolean sameControlKind(Entry before, Entry after) {
        if (before == null || after == null) return false;
        if (before.control == null || after.control == null)
            return before.control == null && after.control == null;
        UiaBridge.Control a = before.control, b = after.control;
        return a.typeId == b.typeId
                && safe(a.className).equals(safe(b.className))
                && safe(a.automationId).equals(safe(b.automationId));
    }

    private static String diffUnavailableReason(Tree previous, Tree built) {
        if (previous == null) return "（首次读取该窗口控件树，已返回完整树）";
        if (previous.handle != built.handle) return "（目标窗口已切换，已返回完整树）";
        if (previous.partialView) return "（前一次为 ui_find 局部查找，已返回完整树）";
        if (previous.pruned != built.pruned) return "（prune 过滤模式已变化，已返回完整树）";
        if (!built.refsCarried) return "（控件引用编号已重置，已返回完整树）";
        return null;
    }

    /** 变化签名覆盖可见与交互状态（带 null 保护；菜单项安全处理）。 */
    static String signature(Entry entry) {
        if (entry == null) return "";
        String rect = entry.rect == null ? "[]" : Arrays.toString(entry.rect);
        if (entry.control == null) {
            Win32Gui.MenuItem item = entry.item;
            return "menu" + '\0' + (item == null ? -1 : item.index) + '\0' + safe(entry.type()) + '\0'
                    + safe(entry.name()) + '\0' + entry.enabled() + '\0' + rect;
        }
        UiaBridge.Control c = entry.control;
        return c.typeId + '\0' + safe(entry.type()) + '\0' + safe(entry.name()) + '\0' + safe(c.className) + '\0'
                + safe(c.automationId) + '\0' + entry.enabled() + '\0' + c.offscreen + '\0' + safe(c.patterns)
                + '\0' + rect;
    }

    private static String safe(String text) {
        return text == null ? "" : text;
    }

    private static String entryText(Entry entry) {
        StringBuilder sb = new StringBuilder();
        entryLine(sb, entry);
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    /** 完整树与 diff 共用的头部：窗口、计数（含 prune 剪枝数量）、observationId / inputTargetId、DPI 与 Mouse 说明。 */
    private void appendTreeHeader(StringBuilder sb, Tree t, UiaBridge.Result result, List<Win32Gui.MenuItem> menuItems,
                                  DpiMapper.Calibration calibration) {
        sb.append("控件树：窗口「").append(t.title).append("」 pid=").append(t.pid).append(" hwnd=").append(hex(t.hwnd))
                .append(" | UIA 控件 ").append(result.controls.size()).append(" 个").append(result.truncated ? "（已截断）" : "");
        if (t.pruned) {
            int shown = 0;
            for (Entry e : t.entries) if (e.control != null) shown++;
            int pruned = result.controls.size() - shown;
            if (pruned > 0) sb.append("（prune=true 显示 ").append(shown).append(" / 共 ").append(result.controls.size())
                    .append(" 个，已剪枝 ").append(pruned).append(" 个，传 prune=false 看完整树）");
        }
        if (!menuItems.isEmpty()) sb.append(" | 菜单栏 ").append(menuItems.size()).append(" 项");
        sb.append(" | observationId=").append(t.observationId)
                .append(" | inputTargetId=").append(session.inputTarget().id);
        if (t.backgroundWindow)
            sb.append(" | 状态=后台窗口（可用 background=true 静默操作支持 Pattern/Edit 的控件）");
        sb.append('\n');
        sb.append("矩形=屏幕坐标（本机逻辑像素，左上角为原点）。");
        if (calibration == DpiMapper.Calibration.CONSISTENT) {
            sb.append("UIA 给的物理像素已按 dpiScale=").append(String.format(Locale.ROOT, "%.2f", t.factor)).append(" 换算。");
        } else if (calibration == DpiMapper.Calibration.UNKNOWN) {
            sb.append("窗口太小或已最小化，坐标没有经过校准（按 dpiScale=").append(String.format(Locale.ROOT, "%.2f", t.factor)).append(" 换算）。");
        } else {
            sb.append("UIA 报告的窗口宽度与本进程看到的对不上（dpiScale=").append(String.format(Locale.ROOT, "%.2f", t.factor))
                    .append("），坐标不可信：不要按坐标点击，ui_set_value 不受影响。");
        }
        sb.append("Mouse 可直接用这些坐标并带上本 observationId。\n");
    }

    private String render(Tree t, UiaBridge.Result result, List<Win32Gui.MenuItem> menuItems, DpiMapper.Calibration calibration) {
        StringBuilder sb = new StringBuilder();
        appendTreeHeader(sb, t, result, menuItems, calibration);
        for (Entry e : t.entries) {
            if (sb.length() > TREE_OUTPUT_LIMIT) { sb.append("…（控件太多，已截断；可减小 depth 或 maxControls）\n"); break; }
            entryLine(sb, e);
        }
        return sb.append("操作：click_control 点控件中心，ui_invoke 调用控件，ui_set_value 填入 value；都带上本 observationId 与 ref。")
                .toString();
    }

    /** 增量输出：相对上一份同窗口同 prune 模式的可见控件树，只列新增（+）、变化（~）、消失（-），保留观察元数据与截断上限。 */
    private String renderDiff(Tree previous, Tree built, UiaBridge.Result result, List<Win32Gui.MenuItem> menuItems,
                              DpiMapper.Calibration calibration) {
        StringBuilder sb = new StringBuilder();
        sb.append("UIA Diff：只列出与前一次同窗口控件树不同的控件（+ 新增、~ 变化、- 消失；ref 与上一份相同，未变控件不列出）。\n");
        appendTreeHeader(sb, built, result, menuItems, calibration);

        Map<String, Entry> old = new LinkedHashMap<String, Entry>(previous.visibleByKey);
        int added = 0, changed = 0, unchanged = 0;
        List<String> deltaLines = new ArrayList<String>();
        for (Map.Entry<String, Entry> current : built.visibleByKey.entrySet()) {
            String key = current.getKey();
            Entry entry = current.getValue();
            Entry prior = old.get(key);
            if (prior != null && sameControlKind(prior, entry)) {
                old.remove(key);
                if (!signature(prior).equals(signature(entry))) {
                    changed++;
                    deltaLines.add("~ " + entryText(entry));
                } else unchanged++;
            } else {
                added++;
                deltaLines.add("+ " + entryText(entry));
            }
        }
        int removed = 0;
        List<String> goneLines = new ArrayList<String>();
        for (Entry prior : old.values()) {
            removed++;
            goneLines.add("- " + entryText(prior));
        }
        StringBuilder body = new StringBuilder();
        boolean truncated = false;
        for (String line : deltaLines) {
            if (body.length() > TREE_OUTPUT_LIMIT) { truncated = true; break; }
            body.append(line).append('\n');
        }
        if (!truncated) {
            for (String line : goneLines) {
                if (body.length() > TREE_OUTPUT_LIMIT) { truncated = true; break; }
                body.append(line).append('\n');
            }
        }
        if (truncated) body.append("…（控件太多，已截断；可减小 depth 或 maxControls）\n");
        sb.append(body);
        if (added + changed + removed == 0) sb.append("@no_change 与前一次同窗口控件树相比没有变化\n");
        sb.append("UIA Diff：新增 ").append(added).append("、变化 ").append(changed).append("、消失 ").append(removed)
                .append("、未变 ").append(unchanged)
                .append("（未变控件的 ref 与上一份相同，照常可用；带 - 的已消失，不能再操作；要看完整树请不带 diff）。");
        return sb.toString();
    }

    /** 控件树里的一行：缩进、ref、类型、名称、类名 / 自动化ID、矩形、能做什么、状态 */
    private static void entryLine(StringBuilder sb, Entry e) {
        for (int i = 0; i < Math.min(e.depth, 12); i++) sb.append("  ");
        sb.append(e.ref).append(' ').append(e.type()).append(" 「").append(shorten(e.name(), 60)).append("」");
        if (e.control == null) sb.append(" 菜单栏");
        else if (!e.control.className.isEmpty()) sb.append(" 类=").append(shorten(e.control.className, 60));
        if (e.control != null && !e.control.automationId.isEmpty()) sb.append(" 自动化ID=").append(shorten(e.control.automationId, 40));
        sb.append(" 矩形=").append(e.rect[0]).append(',').append(e.rect[1]).append(' ').append(e.rect[2]).append('x').append(e.rect[3]);
        if (e.control != null && e.control.supports("Invoke")) sb.append(" 可调用");
        if (e.control != null && e.control.supports("Value")) sb.append(" 可填值");
        if (e.control != null && e.control.supports("Toggle")) sb.append(" 可切换");
        if (e.control != null && e.control.supports("Select")) sb.append(" 可选择");
        if (e.control != null && e.control.supports("Expand")) sb.append(" 可展开折叠");
        if (!e.enabled()) sb.append(" 禁用");
        if (e.control != null && e.control.offscreen) sb.append(" 离屏");
        sb.append('\n');
    }

    /** ui_find：只列命中关键词的控件。ref、observationId 和同一时刻的 ui_tree 完全一样，所以命中的控件可以直接操作 */
    private ToolResult findResult(Tree t, String needle, UiaBridge.Result result, List<Win32Gui.MenuItem> menuItems,
                                  DpiMapper.Calibration calibration, int maxResults) {
        String wanted = needle.toLowerCase(Locale.ROOT);
        List<Entry> hits = new ArrayList<Entry>();
        for (Entry e : t.entries) if (matches(e, wanted) && hits.size() < maxResults) hits.add(e);
        StringBuilder sb = new StringBuilder();
        sb.append("控件直查：窗口「").append(t.title).append("」 pid=").append(t.pid).append(" hwnd=").append(hex(t.hwnd))
                .append(" | 关键词「").append(shorten(needle, 60)).append("」命中 ").append(hits.size()).append(" 个")
                .append(hits.size() >= maxResults ? "（只列前 " + maxResults + " 个，可调大 maxResults）" : "")
                .append("，窗口里一共 ").append(t.entries.size()).append(" 个控件").append(t.truncated ? "（控件树已截断）" : "").append('\n');
        if (calibration == DpiMapper.Calibration.CONSISTENT)
            sb.append("坐标已按 dpiScale=").append(String.format(Locale.ROOT, "%.2f", t.factor)).append(" 换算，是屏幕坐标（本机逻辑像素）。");
        else if (calibration != DpiMapper.Calibration.UNKNOWN)
            sb.append("UIA 报告的窗口宽度与本进程看到的对不上，坐标不可信：不要按坐标点击，ui_set_value 不受影响。");
        sb.append("ref 和同一时刻的 ui_tree 一致：命中的控件直接 click_control / ui_invoke / ui_set_value，带上本 observationId 与 ref。")
                .append(" | observationId=").append(t.observationId).append(" | inputTargetId=").append(session.inputTarget().id);
        if (t.backgroundWindow) sb.append(" | 状态=后台窗口（可用 background=true 静默操作支持 Pattern/Edit 的控件）");
        sb.append('\n');
        if (hits.isEmpty())
            return ToolResult.success(sb.append("没有命中：换个关键词（控件显示的文字、类名的一部分），或者用 ui_tree 看整棵树。").toString());
        for (Entry e : hits) entryLine(sb, e);
        return ToolResult.success(sb.toString());
    }

    /** 名称 / 类型 / 类名 / 自动化ID 里包含关键词（不分大小写） */
    static boolean matches(Entry e, String wantedLower) {
        String name = e.name() == null ? "" : e.name(), type = e.type() == null ? "" : e.type();
        if (name.toLowerCase(Locale.ROOT).contains(wantedLower) || type.toLowerCase(Locale.ROOT).contains(wantedLower)) return true;
        if (e.control == null) return false;
        return e.control.className.toLowerCase(Locale.ROOT).contains(wantedLower)
                || e.control.automationId.toLowerCase(Locale.ROOT).contains(wantedLower);
    }

    private ToolResult controlAction(String action, JsonObject args) {
        Boolean background = backgroundValue(args);
        if (background == null)
            return ToolResult.errorWithoutSideEffects("background 参数必须是布尔标量（true/false），不接受数组 / 对象；未执行");
        boolean bg = background;
        String observationId = str(args, "observationId");
        String ref = normalizeRef(str(args, "ref"));
        if (observationId.isEmpty())
            return ToolResult.error("需要 observationId：先 Window(action=ui_tree) 读控件树，再用它返回的 observationId");
        if (ref.isEmpty()) return ToolResult.error("需要 ref（ui_tree 里的 @c1、@c2…）");
        Tree t = tree;
        if (t == null || !t.observationId.equals(observationId))
            return ToolResult.error("这个 observationId 没有对应的控件树（已被之后的截图或操作取代）：请重新 Window(action=ui_tree)");
        Entry entry = t.find(ref);
        if (entry == null) return ToolResult.error("ref " + ref + " 不在这次控件树里（当前树共 " + t.entries.size()
                + " 个控件；编号跨快照稳定、不保证连续，请从最近一次 ui_tree / ui_find 结果选取 ref）");
        if (bg) {
            if ("click_control".equals(action))
                return ToolResult.errorWithoutSideEffects("click_control 需要移动鼠标并依赖前台焦点，不支持 background=true 后台静默；请改用 ui_invoke / Pattern 动作或在前台执行");
            if (entry.control == null)
                return ToolResult.errorWithoutSideEffects(label(entry) + " 是传统菜单项，不支持 background=true 后台静默（菜单展开与点击依赖前台坐标）；请改用前台 click_control");
            if (!BACKGROUND_ACTIONS.contains(action))
                return ToolResult.errorWithoutSideEffects("动作 " + action + " 不支持 background=true 后台静默；后台仅允许 " + BACKGROUND_ACTIONS);
        }
        ComputerUseSession.Observation observation = session.observation(observationId);
        String invalid = remedy(bg ? session.validateBackground(observation, t.handle) : session.validate(observation));
        if (invalid != null) return bg ? ToolResult.errorWithoutSideEffects(invalid) : ToolResult.error(invalid);
        if (!entry.enabled()) return ToolResult.error(label(entry) + " 当前是禁用的，未操作");
        if (bg) {
            String health = healthProblem(t.hwnd);
            if (health != null) return ToolResult.errorWithoutSideEffects(health);
        }
        String before = bg ? fingerprint() : "";
        ToolResult result;
        if ("ui_set_value".equals(action)) result = setValue(t, entry, args, bg);
        else if (Arrays.asList("ui_toggle", "ui_select", "ui_expand", "ui_collapse", "ui_scroll").contains(action))
            result = patternAction(t, entry, action, args, bg);
        else if ("ui_invoke".equals(action)) {
            if (entry.control != null && entry.control.supports("Invoke")) result = invoke(t, entry, bg);
            else if (bg) result = ToolResult.errorWithoutSideEffects(label(entry)
                    + " 不支持 InvokePattern，后台静默模式绝不回退物理点击；请在前台用 click_control 或换用支持 Pattern 的控件");
            else result = clickControl(t, entry, observation, action);
        } else result = clickControl(t, entry, observation, action);
        if (bg) result = appendForegroundHint(result, before, fingerprint());
        return result;
    }

    private static String normalizeRef(String raw) {
        String ref = raw == null ? "" : raw.trim();
        if (ref.startsWith("@")) ref = ref.substring(1);
        return ref.isEmpty() ? "" : "@" + ref;
    }

    /** background 参数必须是布尔标量；数组 / 对象一律返回 null 让调用方 fail-closed，JsonNull 按缺省 false。 */
    private static Boolean backgroundValue(JsonObject args) {
        if (args == null || !args.has("background")) return Boolean.FALSE;
        JsonElement value = args.get("background");
        if (value == null || value.isJsonNull()) return Boolean.FALSE;
        if (!value.isJsonPrimitive()) return null;
        return Boolean.valueOf(ToolArguments.bool(args, "background", false));
    }

    private String healthProblem(Pointer hwnd) {
        if (hwnd == null || !isWindow.test(hwnd))
            return "目标窗口已关闭或句柄失效（IsWindow=false），后台静默操作未执行；请刷新窗口列表并重新 ui_tree";
        if (isHung.test(hwnd))
            return "目标窗口无响应/假死（IsHungAppWindow=true），已拒绝后台静默操作；请等待程序恢复或交由人工处理";
        if (isIconic.test(hwnd))
            return "目标窗口已最小化（IsIconic=true），后台静默操作拒绝自动还原窗口；请先人工恢复窗口再重新 ui_tree";
        return null;
    }

    private String fingerprint() {
        try { return foregroundFingerprint == null ? "" : foregroundFingerprint.get(); }
        catch (Throwable unavailable) { return ""; }
    }

    private static ToolResult appendForegroundHint(ToolResult result, String before, String after) {
        if (result == null || before == null || before.isEmpty() || before.equals(after)) return result;
        String hint = "提示：后台静默执行前后前台窗口发生了变化（" + before + " → " + after + "），目标程序可能自行激活了窗口；请复核焦点与后续输入目标。";
        if (result.output != null && result.output.contains(hint)) return result;
        String output = result.output == null || result.output.isEmpty() ? hint : result.output + "\n" + hint;
        ToolResult out = result.ok ? ToolResult.success(output)
                : result.noSideEffect ? ToolResult.errorWithoutSideEffects(output) : ToolResult.error(output);
        out.images = result.images;
        out.artifacts = result.artifacts;
        return out;
    }

    private String targetTitle(JsonObject args) {
        Tree current = tree;
        String obs = str(args, "observationId");
        if (current != null && current.observationId.equals(obs) && current.title != null && !current.title.isEmpty())
            return current.title;
        String title = str(args, "title");
        return title.isEmpty() ? "未指定" : title;
    }

    /** ComputerUseSession 的提示是按截图写的；这里的观察来自 ui_tree，把补救办法换成对应的动作。 */
    private static String remedy(String message) {
        if (message == null) return null;
        return message.replace("Screen(action=screenshot)", "Window(action=ui_tree)").replace("重新截图", "重新 ui_tree");
    }

    /** 桥调用失败时给出模型看得懂的原因；成功返回 null。 */
    private String failure(UiaBridge.Result result) {
        if (result == null) return "UIA 桥没有返回";
        if (!result.complete)
            return (result.error == null ? "UIA 桥没有正常返回" : result.error)
                    + "。UIA 桥依赖系统自带的 Windows PowerShell（.NET UIAutomationClient）";
        if (result.error == null) return null;
        String e = result.error;
        if (e.startsWith("control not found") || e.startsWith("control changed"))
            return "控件已变化（" + e + "）：窗口内容和 ui_tree 时不一样了，请重新 Window(action=ui_tree)";
        if (e.startsWith("window not found")) return "窗口已不存在：" + e + "；可用 action=list 查看当前窗口";
        return "UIA 桥报错：" + e;
    }

    private static String label(Entry e) {
        return e.ref + "「" + shorten(e.name(), 40) + "」";
    }

    private static boolean missingRuntimeId(Entry entry) {
        return entry == null || entry.control == null
                || UiaBridge.normalizeRuntimeId(entry.control.runtimeId).isEmpty();
    }

    private static String missingRuntimeIdMessage(Entry entry) {
        return label(entry) + " 缺少有效的 UIA RuntimeId，无法安全复核控件身份；请改用 Screen 截图坐标或换用其它控件";
    }

    private ToolResult setValue(Tree t, Entry entry, JsonObject args, boolean background) {
        String label = label(entry);
        if (entry.control == null) return ToolResult.error(label + " 是菜单项，不能设置值");
        String value = ToolArguments.text(args, "value", null);
        if (value == null) return ToolResult.error("需要 value（要填入的文本）");
        if (value.length() > UiaBridge.VALUE_LIMIT) return ToolResult.error("value 太长（最多 " + UiaBridge.VALUE_LIMIT + " 字符）");
        if (value.indexOf('\0') >= 0) return ToolResult.error("value 不能包含空字符");
        UiaBridge.Control c = entry.control;
        if (c.supports("Value")) {
            if (missingRuntimeId(entry)) return ToolResult.errorWithoutSideEffects(missingRuntimeIdMessage(entry));
            UiaBridge.Result result = uia.run(UiaBridge.Request.act("setValue", t.handle, c, value), uiaTimeoutMs);
            String failure = failure(result);
            if (failure != null) {
                if (result == null || !result.complete) session.markUncertain("ui_set_value");
                return ToolResult.error(failure);
            }
            session.invalidate();
            return ToolResult.success("已通过 ValuePattern 给 " + label + "（" + c.controlType + "）填入 " + value.length()
                    + " 个字符。请用 ui_tree 或 Screen 截图验证。");
        }
        if (c.hwnd == 0 || !Win32Gui.isEditLike(c.className))
            return ToolResult.error(label + (background
                    ? " 既不支持 ValuePattern，也不是编辑框：后台静默模式不接受物理点击 + 键盘回退；请在前台操作"
                    : " 既不支持 ValuePattern，也不是编辑框：请 click_control 定位后用 Keyboard 输入"));
        Pointer hwnd = new Pointer(c.hwnd);
        if (!c.className.equals(windowClass.apply(hwnd))) return ToolResult.error(label + " 已变化（窗口类名不同）：请重新 ui_tree");
        if (!belongsToRoot.test(hwnd, t.hwnd))
            return ToolResult.errorWithoutSideEffects(label + " 不属于目标窗口（GA_ROOT 归属核验失败），拒绝通过 WM_SETTEXT 写入");
        if (!text.set(hwnd, value))
            return ToolResult.error("写入 " + label + " 失败：目标没有响应（可能已关闭、权限更高或不是编辑框）");
        session.invalidate();
        String now = text.get(hwnd);
        return ToolResult.success("已直接写入 " + label + "（" + c.className + "），当前值=「" + shorten(now, 200) + "」"
                + (value.equals(now) ? "。" : "（与要填的内容不完全一致，请复核）。"));
    }

    private ToolResult patternAction(Tree t, Entry entry, String action, JsonObject args, boolean background) {
        if (entry.control == null) return ToolResult.errorWithoutSideEffects(label(entry) + " 是传统菜单项，不支持这个 UIA Pattern");
        if (missingRuntimeId(entry)) return ToolResult.errorWithoutSideEffects(missingRuntimeIdMessage(entry));
        String op = action.substring(3);
        String value = null;
        if ("ui_scroll".equals(action)) {
            String direction = str(args, "direction").toLowerCase(Locale.ROOT);
            if (!Arrays.asList("up", "down", "left", "right").contains(direction))
                return ToolResult.errorWithoutSideEffects("ui_scroll 需要 direction=up/down/left/right；未执行");
            int amount = ToolArguments.intInRange(args, "amount", 3, 1, 30);
            value = direction + ":" + amount;
        }
        UiaBridge.Result result = uia.run(UiaBridge.Request.act(op, t.handle, entry.control, value), uiaTimeoutMs);
        String failure = failure(result);
        if (failure != null) {
            if (result == null || !result.complete) session.markUncertain(action);
            return ToolResult.error(failure + (session.automationProblem() == null ? "" : "；" + session.automationProblem()));
        }
        session.invalidate();
        return ToolResult.success("已通过 UIA " + op + (background ? "（后台静默）" : "") + " 操作 " + label(entry) + "；回读="
                + (result.action == null || result.action.isEmpty() ? "已返回" : result.action) + "。请用 ui_tree 或 Screen 复核业务结果。");
    }

    private ToolResult invoke(Tree t, Entry entry, boolean background) {
        if (missingRuntimeId(entry)) return ToolResult.errorWithoutSideEffects(missingRuntimeIdMessage(entry));
        UiaBridge.Result result = uia.run(UiaBridge.Request.act("invoke", t.handle, entry.control, null), uiaTimeoutMs);
        String failure = failure(result);
        if (failure != null) {
            if (result == null || !result.complete) session.markUncertain("ui_invoke");
            return ToolResult.error(failure);
        }
        session.invalidate();
        if (background)
            return ToolResult.success("已通过 InvokePattern 调用 " + label(entry)
                    + "（后台静默，未切换前台、未移动鼠标）。请用 ui_tree 复核业务结果。");
        return ToolResult.success("已通过 InvokePattern 调用 " + label(entry) + "。窗口在后台时有些传统控件不响应："
                + "请用 ui_tree 或 Screen 截图验证，没有反应就改用 click_control。");
    }

    private ToolResult clickControl(Tree t, Entry entry, ComputerUseSession.Observation observation, String action) {
        String label = label(entry);
        int x, y;
        int[] rect;
        if (entry.control != null) {
            if (!t.coordsTrusted)
                return ToolResult.error(label + " 的坐标没有通过校准（UIA 报告的窗口宽度与本进程看到的不一致）：不能按坐标点击；"
                        + "ui_set_value 不受影响");
            if (missingRuntimeId(entry)) return ToolResult.errorWithoutSideEffects(missingRuntimeIdMessage(entry));
            UiaBridge.Result r = uia.run(UiaBridge.Request.act("locate", t.handle, entry.control, null), uiaTimeoutMs);
            String failure = failure(r);
            if (failure != null) return ToolResult.error(failure);
            if (r.target == null) return ToolResult.error("UIA 桥没有返回 " + label + " 的位置");
            rect = DpiMapper.rectToLogical(r.target.x, r.target.y, r.target.w, r.target.h, t.factor);
            x = DpiMapper.toLogical(r.centerX, t.factor);
            y = DpiMapper.toLogical(r.centerY, t.factor);
            if (!r.inside)
                return ToolResult.error(label + " 的中心点现在点不到它" + hitDescription(r)
                        + "：控件可能被别的窗口挡住、滚出了屏幕或已经变化。先把窗口切到前台（action=activate）再重新 ui_tree");
            if (!hitTest.belongs(x, y, t.hwnd))
                return ToolResult.error(label + " 换算后的点击位置 (" + x + "," + y + ") 不在它所在的窗口里（缩放换算可疑），已拒绝点击");
        } else {
            Win32Gui.MenuItem fresh = null;
            for (Win32Gui.MenuItem item : menu.apply(t.hwnd))
                if (item.index == entry.item.index && item.text.equals(entry.item.text)) fresh = item;
            if (fresh == null) return ToolResult.error("菜单项已变化（" + label + " 不在原来的位置了）：请重新 Window(action=ui_tree)");
            rect = new int[] {fresh.x, fresh.y, fresh.w, fresh.h};
            x = fresh.x + fresh.w / 2;
            y = fresh.y + fresh.h / 2;
            if (!hitTest.belongs(x, y, t.hwnd))
                return ToolResult.error(label + " 被别的窗口挡住（" + x + "," + y + " 处不是它所在的窗口）：先把窗口切到前台（action=activate）再重新 ui_tree");
        }
        if (!ScreenArea.bounds(false).contains(x, y)) return ToolResult.error(label + " 的中心点 (" + x + "," + y + ") 不在主屏幕内，无法点击");
        // 定位花了几秒：点之前再核对一次前台窗口
        String invalid = remedy(session.validate(observation));
        if (invalid != null) return ToolResult.error(invalid);
        try {
            clicker.click(x, y);
        } catch (Exception e) {
            session.invalidate();
            session.markUncertain(action);
            return ToolResult.error("点击 " + label + " 结果不确定：" + e.getMessage() + "；" + session.automationProblem());
        }
        session.invalidate();
        return ToolResult.success(("ui_invoke".equals(action) ? "该控件不支持 InvokePattern，改为点击中心：已点击 " : "已点击 ") + label
                + " 屏幕坐标 " + x + "," + y + "（控件矩形 " + rect[0] + "," + rect[1] + " " + rect[2] + "x" + rect[3] + "）。"
                + "请用 ui_tree 或 Screen 截图验证。");
    }

    private static String hitDescription(UiaBridge.Result r) {
        if ("offscreen".equals(r.hitType)) return "（控件不在屏幕上）";
        if ("nothing".equals(r.hitType)) return "（那个位置上没有控件）";
        String type = r.hitType.startsWith("ControlType.") ? r.hitType.substring(12) : r.hitType;
        return "（那里现在是「" + shorten(r.hitName, 40) + "」" + (type.isEmpty() ? "" : " " + type) + "）";
    }

    private static Long parseHandle(String text) {
        String s = text.trim();
        try {
            if (s.regionMatches(true, 0, "0x", 0, 2)) return Long.parseUnsignedLong(s.substring(2), 16);
            return Long.parseLong(s);
        } catch (NumberFormatException notAHandle) {
            return null;
        }
    }

    private static String hex(Pointer hwnd) {
        return hwnd == null ? "-" : "0x" + Long.toHexString(Pointer.nativeValue(hwnd));
    }

    private static String shorten(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static String str(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim() : "";
    }
}
