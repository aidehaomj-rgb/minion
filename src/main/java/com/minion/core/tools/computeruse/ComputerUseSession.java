package com.minion.core.tools.computeruse;

import java.awt.Rectangle;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One computer-use session: screenshot observations and the action budget are
 * deliberately not shared by other sessions created from the same global config.
 */
public final class ComputerUseSession {
    static final long TAKEOVER_TTL_MS = 15 * 60 * 1000L;
    static final long OBSERVATION_REUSE_MS = 10000;
    static final long STEP_SETTLE_MS = 100;
    interface Sleeper { void sleep(long millis) throws InterruptedException; }
    private final java.util.function.LongSupplier clock;
    private final java.util.function.Supplier<String> appIdentity;
    private volatile java.util.function.Supplier<String> foreground = Win32Gui::foregroundFingerprint;
    private final ThreadLocal<Integer> batchDepth = new ThreadLocal<Integer>();
    public ComputerUseSession() { this(System::currentTimeMillis, Win32Gui::foregroundProcessPath); }
    ComputerUseSession(java.util.function.LongSupplier clock) { this(clock, Win32Gui::foregroundProcessPath); }
    ComputerUseSession(java.util.function.LongSupplier clock, java.util.function.Supplier<String> appIdentity) {
        this.clock = clock; this.appIdentity = appIdentity;
    }
    private final AtomicInteger actions = new AtomicInteger();
    private final AtomicLong revisions = new AtomicLong();
    private volatile Observation latest;
    private final java.util.Map<String, Observation> observations = new java.util.LinkedHashMap<String, Observation>();
    private volatile InputTarget inputTarget;
    private String pauseReason = "", resumeToken = "", uncertainAction = "";
    private long takeoverExpiresAt;
    private Grant grant;
    private final DesktopClosedLoopSupport.CancelGate cancelGate = new DesktopClosedLoopSupport.CancelGate();
    private final DesktopClosedLoopSupport.Metrics closedLoopMetrics = new DesktopClosedLoopSupport.Metrics();
    /** 取消闸：真实 Esc/急停（stopExecution）置位；仅在新用户回合开始复位，同一回合内跨批次持续有效。 */
    public DesktopClosedLoopSupport.CancelGate cancelGate() { return cancelGate; }
    void resetCancelGateForNewUserTurn() { cancelGate.reset(); }
    public DesktopClosedLoopSupport.Metrics closedLoopMetrics() { return closedLoopMetrics; }
    private volatile long settleAt;
    private volatile Sleeper settleSleeper = new Sleeper() {
        @Override public void sleep(long millis) throws InterruptedException { Thread.sleep(millis); }
    };
    private volatile DesktopOverlay overlay = DesktopOverlay.NOOP;
    private volatile java.util.function.Supplier<Win32Gui.WindowInfo> overlayForeground = Win32Gui::foregroundWindow;
    private volatile java.util.function.LongFunction<Rectangle> overlayBounds = new java.util.function.LongFunction<Rectangle>() {
        @Override public Rectangle apply(long hwnd) {
            Win32Gui.WindowInfo w = Win32Gui.topLevelWindow(hwnd);
            return w == null ? null : new Rectangle(w.x, w.y, w.w, w.h);
        }
    };

    private static final class Grant {
        final String id, foreground, appPath, scope;
        final long expiresAt;
        int remaining;
        Grant(String id, String foreground, String appPath, String scope, int remaining, long expiresAt) {
            this.id = id; this.foreground = foreground; this.appPath = appPath; this.scope = scope;
            this.remaining = remaining; this.expiresAt = expiresAt;
        }
        boolean application() { return "application".equals(scope); }
    }

    /** 键盘输入绑定的是前台窗口，而不是已经消费的截图；同一窗口内可连续输入，前台变化立即失效。 */
    public static final class InputTarget {
        public final String id;
        private final String foreground;
        private InputTarget(String id, String foreground) { this.id = id; this.foreground = foreground == null ? "" : foreground; }
    }

    public static final class Observation {
        public final String id;
        public final Rectangle region;
        public final double scale;
        public final int imageWidth, imageHeight;
        /** 目标窗口绑定（后台静默观察用；Screen 截图 / 多区域观察没有目标窗口则为 0/0/空串）。 */
        public final long targetHandle;
        public final int targetPid;
        public final String targetTitle;
        private final String foreground;
        private final long createdAt;

        private Observation(String id, Rectangle region, double scale, int imageWidth, int imageHeight, String foreground,
                            long targetHandle, int targetPid, String targetTitle, long createdAt) {
            this.id = id;
            this.region = new Rectangle(region);
            this.scale = scale;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
            this.targetHandle = targetHandle;
            this.targetPid = targetPid;
            this.targetTitle = targetTitle == null ? "" : targetTitle;
            this.foreground = foreground == null ? "" : foreground;
            this.createdAt = createdAt;
        }
    }

    public AtomicInteger actionCounter() { return actions; }

    // ---- M3 单步写操作轻量静置：写后只记下 100ms 截止时刻，下次观察前补足剩余时间 ----
    void setStepSettleSleeper(Sleeper sleeper) {
        this.settleSleeper = sleeper == null ? new Sleeper() {
            @Override public void sleep(long millis) throws InterruptedException { Thread.sleep(millis); }
        } : sleeper;
    }
    void markWriteAction() {
        long due = clock.getAsLong() + STEP_SETTLE_MS;
        if (due > settleAt) settleAt = due;
    }

    void ensureSettled() {
        for (int guard = 0; guard < 10; guard++) {
            long remaining = settleAt - clock.getAsLong();
            if (remaining <= 0) { settleAt = 0; return; }
            if (Thread.currentThread().isInterrupted()) return;
            try {
                settleSleeper.sleep(Math.min(remaining, 250));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ---- P2-2 桌面操控边框提示（生命周期与截屏排除） ----
    public void setOverlay(DesktopOverlay value) { this.overlay = value == null ? DesktopOverlay.NOOP : value; }
    DesktopOverlay overlay() { return overlay; }
    void setOverlayForeground(java.util.function.Supplier<Win32Gui.WindowInfo> supplier) {
        this.overlayForeground = supplier == null ? Win32Gui::foregroundWindow : supplier;
    }
    void setOverlayBounds(java.util.function.LongFunction<Rectangle> lookup) {
        this.overlayBounds = lookup;
    }

    void showForegroundOverlay() {
        DesktopOverlay target = overlay;
        if (target == null || target == DesktopOverlay.NOOP) return;
        try {
            Win32Gui.WindowInfo window = overlayForeground == null ? null : overlayForeground.get();
            if (window == null || window.hwnd == null) return;
            target.show(com.sun.jna.Pointer.nativeValue(window.hwnd),
                    new java.awt.Rectangle(window.x, window.y, window.w, window.h), false);
        } catch (Throwable ignored) { }
    }

    void showBackgroundOverlay(long hwnd) {
        DesktopOverlay target = overlay;
        if (target == null || target == DesktopOverlay.NOOP || hwnd <= 0) return;
        try {
            java.awt.Rectangle bounds;
            try { bounds = overlayBounds == null ? null : overlayBounds.apply(hwnd); }
            catch (RuntimeException unreadable) { bounds = null; }
            target.show(hwnd, bounds, true);
        } catch (Throwable ignored) { }
    }

    void hideOverlay() {
        DesktopOverlay target = overlay;
        if (target == null || target == DesktopOverlay.NOOP) return;
        try { target.hide(); } catch (Throwable ignored) { }
    }

    java.io.Closeable suspendOverlayForCapture() {
        DesktopOverlay target = overlay;
        if (target == null || target == DesktopOverlay.NOOP) return DesktopOverlay.NOOP_CLOSE;
        try {
            java.io.Closeable suspended = target.suspendForCapture();
            return suspended == null ? DesktopOverlay.NOOP_CLOSE : suspended;
        } catch (Throwable ignored) {
            return DesktopOverlay.NOOP_CLOSE;
        }
    }

    /** 单测注入前台指纹（默认就是 Win32Gui.foregroundFingerprint）；后台静默不依赖它，前台校验用它。 */
    void setForegroundFingerprint(java.util.function.Supplier<String> supplier) {
        this.foreground = supplier == null ? Win32Gui::foregroundFingerprint : supplier;
    }

    private String currentForeground() {
        try { return foreground == null ? "" : foreground.get(); }
        catch (RuntimeException unavailable) { return ""; }
    }

    Observation observe(Rectangle region, double scale) {
        int width = Math.max(1, (int) Math.round(region.width / scale));
        int height = Math.max(1, (int) Math.round(region.height / scale));
        return observe(region, scale, width, height);
    }

    synchronized Observation observe(Rectangle region, double scale, int imageWidth, int imageHeight) {
        Observation observation = new Observation("obs-" + revisions.incrementAndGet(), region, scale,
                imageWidth, imageHeight, currentForeground(), 0, 0, "", clock.getAsLong());
        latest = observation;
        observations.clear(); observations.put(observation.id, observation);
        inputTarget = new InputTarget("input-" + revisions.incrementAndGet(), observation.foreground);
        return observation;
    }

    /** 绑定目标窗口的观察（Window ui_tree / ui_find）：之后 background=true 的控件动作按 targetHandle 核验，不要求前台指纹一致。 */
    synchronized Observation observeWindow(Rectangle region, double scale, int imageWidth, int imageHeight,
                                           long targetHandle, int targetPid, String targetTitle) {
        Observation observation = new Observation("obs-" + revisions.incrementAndGet(), region, scale,
                imageWidth, imageHeight, currentForeground(), targetHandle, targetPid, targetTitle, clock.getAsLong());
        latest = observation;
        observations.clear(); observations.put(observation.id, observation);
        inputTarget = new InputTarget("input-" + revisions.incrementAndGet(), observation.foreground);
        return observation;
    }

    Observation observeWindow(Rectangle region, double scale, long targetHandle, int targetPid, String targetTitle) {
        int width = Math.max(1, (int) Math.round(region.width / scale));
        int height = Math.max(1, (int) Math.round(region.height / scale));
        return observeWindow(region, scale, width, height, targetHandle, targetPid, targetTitle);
    }

    synchronized Observation[] observeBatch(Rectangle[] regions, double[] scales, int[] widths, int[] heights) {
        if (regions == null || scales == null || widths == null || heights == null || regions.length == 0
                || regions.length != scales.length || regions.length != widths.length || regions.length != heights.length)
            throw new IllegalArgumentException("多区域观察参数不一致");
        String foreground = currentForeground();
        Observation[] created = new Observation[regions.length];
        observations.clear();
        for (int i = 0; i < regions.length; i++) {
            created[i] = new Observation("obs-" + revisions.incrementAndGet(), regions[i], scales[i], widths[i], heights[i],
                    foreground, 0, 0, "", clock.getAsLong());
            observations.put(created[i].id, created[i]);
        }
        latest = created[created.length - 1];
        inputTarget = new InputTarget("input-" + revisions.incrementAndGet(), foreground);
        return created;
    }

    InputTarget inputTarget() { return inputTarget; }
    synchronized String latestObservationId() { Observation current = latest; return current == null ? "" : current.id; }
    String currentInputTargetId() { InputTarget current = inputTarget; return current == null ? "" : current.id; }

    InputTarget bindInputTarget() {
        InputTarget target = new InputTarget("input-" + revisions.incrementAndGet(), currentForeground());
        inputTarget = target;
        return target;
    }

    String validateInputTarget(String id) {
        InputTarget target = inputTarget;
        if (target == null || id == null || !target.id.equals(id.trim()))
            return "缺少有效的 inputTargetId，或它已被新的观察取代；请先 Screen 截图、Mouse 点击或 Window activate 取得当前目标";
        String current = currentForeground();
        if (target.foreground.isEmpty() || !target.foreground.equals(current))
            return "键盘目标窗口已变化或当前没有可核验的前台窗口；输入未执行，请重新观察并取得 inputTargetId";
        return null;
    }

    synchronized Observation observation(String id) {
        return id == null ? null : observations.get(id.trim());
    }

    /** Null means valid; otherwise the returned message explains why no action may be taken. */
    synchronized String validate(Observation observation) {
        if (observation == null)
            return "缺少有效的 observationId，或该截图已被后续操作作废；请先重新调用 Screen(action=screenshot)";
        if (observations.get(observation.id) != observation)
            return "截图观察已过期；请先重新截图，不能复用旧坐标";
        String current = currentForeground();
        if (!observation.foreground.equals(current))
            return "截图后的前台窗口已变化，拒绝按旧坐标操作；请先重新截图";
        return null;
    }

    /** 后台静默观察核验：观察必须有效未过期未消费，且绑定的是同一个目标窗口句柄；不要求前台指纹一致。 */
    synchronized String validateBackground(Observation observation, long expectedHandle) {
        if (observation == null)
            return "缺少有效的 observationId，或该观察已被后续操作作废；请先重新调用 Window(action=ui_tree)";
        if (observations.get(observation.id) != observation)
            return "控件树观察已过期；请先重新 Window(action=ui_tree)，不能复用旧观察";
        if (expectedHandle <= 0 || observation.targetHandle <= 0)
            return "目标窗口句柄缺失，无法核验后台静默观察；请重新 Window(action=ui_tree, hwnd=...)";
        if (observation.targetHandle != expectedHandle)
            return "观察绑定的目标窗口句柄（0x" + Long.toHexString(observation.targetHandle)
                    + "）与本次目标窗口（0x" + Long.toHexString(expectedHandle) + "）不一致；请重新 ui_tree";
        return null;
    }

    void beginBatch() { batchDepth.set(batchDepth.get() == null ? 1 : batchDepth.get() + 1); }
    void endBatch() {
        Integer depth = batchDepth.get();
        if (depth == null || depth <= 1) { batchDepth.remove(); invalidate(); }
        else batchDepth.set(depth - 1);
    }

    private boolean reusable(Observation observation) {
        Integer depth = batchDepth.get();
        return depth != null && depth > 0 && observation != null && latest == observation
                && clock.getAsLong() - observation.createdAt <= OBSERVATION_REUSE_MS;
    }

    boolean keepObservation(String tool, String action, ToolResult result) {
        if (result == null || !result.ok) return false;
        if ("Screen".equals(tool) || "Window".equals(tool) && ("ui_tree".equals(action) || "ui_find".equals(action)
                || "wait_text".equals(action) || "wait_enabled".equals(action) || "wait_window".equals(action))) return true;
        if (!reusable(latest)) return false;
        if ("Mouse".equals(tool)) return java.util.Arrays.asList("click", "doubleclick", "rightclick", "drag", "scroll").contains(action);
        return "Keyboard".equals(tool) && ("type".equals(action) || "pressKey".equals(action));
    }

    synchronized void consume(Observation observation) {
        if (reusable(observation)) return;
        if (observation != null && observations.get(observation.id) == observation) {
            latest = null; observations.clear();
            revisions.incrementAndGet();
        }
    }

    synchronized void invalidate() {
        latest = null; observations.clear();
        revisions.incrementAndGet();
    }

    synchronized JsonObject pause(String reason) {
        if (uncertainAction.isEmpty())
            pauseReason = reason == null || reason.trim().isEmpty() ? "用户正在接管桌面" : reason.trim();
        if (resumeToken.isEmpty()) resumeToken = UUID.randomUUID().toString();
        takeoverExpiresAt = clock.getAsLong() + TAKEOVER_TTL_MS;
        grant = null;
        hideOverlay();
        return state();
    }

    synchronized void markUncertain(String action) {
        uncertainAction = action == null ? "unknown" : action;
        takeoverExpiresAt = 0;
        pauseReason = "桌面动作已经尝试执行，但结果不确定；禁止自动重放，请人工核对后 ComputerControl resume";
        if (resumeToken.isEmpty()) resumeToken = UUID.randomUUID().toString();
        grant = null;
        hideOverlay();
    }

    synchronized String automationProblem() {
        return pauseReason.isEmpty() ? null : "waiting_user: " + pauseReason
                + (uncertainAction.isEmpty() ? "" : "；不确定动作=" + uncertainAction)
                + "；只读 Screen/Window ui_tree 仍可使用，写动作须人工核对后恢复";
    }

    /** Needs You 聚合用：是否正在等人工（接管 / 不确定动作）。不暴露 resumeToken 与原因正文。 */
    public synchronized boolean needsYou() {
        return !pauseReason.isEmpty();
    }

    /** Needs You 聚合用的安全标签；null = 不需要人工。不返回用户给的 reason / 不确定动作名。 */
    public synchronized String needsYouLabel() {
        if (pauseReason.isEmpty()) return null;
        return uncertainAction.isEmpty() ? "桌面等待人工接管" : "桌面动作结果不确定，等待人工核对";
    }

    synchronized JsonObject state() {
        JsonObject out = new JsonObject();
        out.addProperty("status", pauseReason.isEmpty() ? "ready" : "waiting_user");
        out.addProperty("reason", pauseReason); out.addProperty("uncertainAction", uncertainAction);
        if (!resumeToken.isEmpty()) out.addProperty("resumeToken", resumeToken);
        if (!pauseReason.isEmpty() && uncertainAction.isEmpty()) {
            out.addProperty("takeoverExpiresAt", takeoverExpiresAt);
            out.addProperty("takeoverExpired", takeoverExpiresAt > 0 && takeoverExpiresAt < clock.getAsLong());
        }
        Grant current = activeGrant();
        if (current != null) {
            JsonObject scoped = new JsonObject(); scoped.addProperty("id", current.id);
            scoped.addProperty("scope", current.scope); scoped.addProperty("appPath", current.appPath);
            scoped.addProperty("remainingActions", current.remaining); scoped.addProperty("expiresAt", current.expiresAt);
            out.add("windowGrant", scoped);
        }
        InputTarget target = inputTarget;
        if (target != null) out.addProperty("inputTargetId", target.id);
        return out;
    }

    synchronized JsonObject resume(JsonObject args) {
        boolean confirmed = args != null && args.has("userConfirmed") && args.get("userConfirmed").getAsBoolean();
        String token = args == null ? "" : text(args, "resumeToken");
        if (!confirmed || resumeToken.isEmpty() || !resumeToken.equals(token))
            throw new IllegalArgumentException("需要 userConfirmed=true 和当前 resumeToken；未恢复");
        if (uncertainAction.isEmpty() && takeoverExpiresAt > 0 && takeoverExpiresAt < clock.getAsLong())
            throw new IllegalArgumentException("这次接管已超过 15 分钟，旧恢复授权已过期；请重新 manual_takeover 并观察当前窗口后再恢复");
        if (!uncertainAction.isEmpty()) {
            String resolution = text(args, "resolution");
            if (!"applied".equals(resolution) && !"not_applied".equals(resolution))
                throw new IllegalArgumentException("不确定动作必须明确 resolution=applied/not_applied；不会自动重放");
        }
        String target = validateInputTarget(text(args, "inputTargetId"));
        if (target != null) throw new IllegalArgumentException(target);
        pauseReason = ""; resumeToken = ""; uncertainAction = ""; takeoverExpiresAt = 0; grant = null;
        return state();
    }

    synchronized JsonObject authorize(JsonObject args, int actions, int seconds) {
        if (automationProblem() != null) throw new IllegalArgumentException(automationProblem());
        String problem = validateInputTarget(text(args, "inputTargetId"));
        if (problem != null) throw new IllegalArgumentException(problem);
        int count = Math.max(1, Math.min(actions, 200));
        int duration = Math.max(10, Math.min(seconds, 3600));
        String scope = text(args, "scope");
        if ("app".equals(scope)) scope = "application";
        if (scope.isEmpty()) scope = "window";
        if (!"window".equals(scope) && !"application".equals(scope))
            throw new IllegalArgumentException("scope 只支持 window/application");
        String appPath = "";
        if ("application".equals(scope)) {
            appPath = ComputerAppPolicy.normalize(appIdentity.get());
            if (appPath.isEmpty()) throw new IllegalArgumentException("当前应用 exe 身份无法核验，不能授予应用级连续操作");
        }
        InputTarget target = inputTarget;
        grant = new Grant("grant-" + UUID.randomUUID().toString(), target.foreground, appPath, scope, count,
                clock.getAsLong() + duration * 1000L);
        return state();
    }

    synchronized void revokeGrant() { grant = null; }

    synchronized void stopExecution() {
        // P2-5：Esc / emergencyStop 置位桌面取消闸，跨工具线程立即禁发后续 Window/ComputerBatch 写动作。
        // 不在 endBatch 或新批次开头盲目复位；只在新用户回合开始（AgentLoop.prepareTurn 非 automatic）复位。
        cancelGate.cancel();
        grant = null; invalidate();
        if (!resumeToken.isEmpty()) resumeToken = UUID.randomUUID().toString();
        takeoverExpiresAt = 0;
        hideOverlay();
    }

    /** 只覆盖同一窗口里的普通点击、文本输入和导航键；提交、关窗、剪贴板和危险组合键不在授权内。 */
    synchronized boolean grantCovers(String tool, JsonObject args) {
        Grant current = activeGrant();
        if (current == null) return false;
        String action = text(args, "action");
        if ("Mouse".equals(tool))
            return "click".equals(action) || "doubleclick".equals(action) || "rightclick".equals(action) || "drag".equals(action);
        if (!"Keyboard".equals(tool)) return false;
        // 带换行的文本会按出回车（可能提交表单）：和 pressKey enter 一样，窗口级授权不覆盖，要单独确认。
        // 这里取原始值：text() 会 trim，结尾的换行就被吃掉了，而 Keyboard 真正输入的是没 trim 的那一段
        if ("type".equals(action)) return !pressesEnter(raw(args, "text"));
        if (!"pressKey".equals(action)) return false;
        String key = text(args, "key").toLowerCase(java.util.Locale.ROOT).replace(" ", "");
        if ((key.contains("enter") || key.contains("return")) && !current.application()) return false;
        if (key.contains("alt+f4") || key.contains("win")
                || key.contains("meta") || key.contains("ctrl+s") || key.contains("ctrl+p") || key.contains("ctrl+alt+del")) return false;
        if (current.application() && (key.contains("enter") || key.contains("return"))) return true;
        return java.util.Arrays.asList("tab", "esc", "escape", "up", "down", "left", "right", "home", "end",
                "pageup", "pagedown", "backspace", "delete", "del", "ctrl+a", "shift+tab").contains(key);
    }

    synchronized void consumeGrant() {
        Grant current = activeGrant();
        if (current != null && --current.remaining <= 0) grant = null;
    }

    /** 参数里的字符串原样取出（不 trim、不改），没有或不是字符串 = 空串 */
    private static String raw(JsonObject args, String key) {
        try {
            return args != null && args.has(key) && !args.get(key).isJsonNull() && args.get(key).isJsonPrimitive()
                    ? args.get(key).getAsString() : "";
        } catch (RuntimeException notText) { return ""; }
    }

    /** 要输入的文本里有没有换行：Win32UnicodeWriter 遇到 \r\n / \n / \r 会按出真实的回车 */
    static boolean pressesEnter(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n' || text.charAt(i) == '\r') return true;
        return false;
    }

    private Grant activeGrant() {
        if (grant == null) return null;
        if (grant.remaining <= 0 || grant.expiresAt < clock.getAsLong()) { grant = null; return null; }
        if (grant.application()) {
            String current = ComputerAppPolicy.normalize(appIdentity.get());
            if (current.isEmpty() || !current.equals(grant.appPath)) { grant = null; return null; }
        } else if (!grant.foreground.equals(currentForeground())) {
            grant = null; return null;
        }
        return grant;
    }

    private static String text(JsonObject args, String key) {
        return args != null && args.has(key) && args.get(key).isJsonPrimitive() ? args.get(key).getAsString().trim() : "";
    }

    /** 标量布尔 background 参数：缺失 / JsonNull = false；数组 / 对象返回 null 让调用方 fail-closed。 */
    static Boolean backgroundFlag(JsonObject args) {
        if (args == null || !args.has("background")) return Boolean.FALSE;
        com.google.gson.JsonElement value = args.get("background");
        if (value == null || value.isJsonNull()) return Boolean.FALSE;
        if (!value.isJsonPrimitive()) return null;
        return Boolean.valueOf(com.minion.core.tools.ToolArguments.bool(args, "background", false));
    }

    /** 物理输入工具（Mouse / Keyboard / LaunchApp）禁止后台静默：返回拒绝原因，放行返回 null。 */
    static String backgroundRejection(String toolName, JsonObject args) {
        Boolean flag = backgroundFlag(args);
        if (flag == null) return "background 参数必须是布尔标量（true/false），不接受数组 / 对象；未执行";
        if (!flag) return null;
        return toolName + " 不支持 background=true 后台静默（需要物理输入或依赖前台焦点）；请在前台确认后执行";
    }
}
