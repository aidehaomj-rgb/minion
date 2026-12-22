package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.tools.ToolResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 桌面动作闭环纯逻辑与线程安全指标（P0-B B2）。
 * 提供：CancelGate（取消后禁发新写动作原子闸）、Metrics（后台抢焦点/激活调用与自动坐标降级计数）、
 * UIA 写后读回判定、三态到 E0 ActionEvent 的映射与只追加不改前缀的回执后缀。绝不回退物理坐标点击，绝不自动重发。
 */
public final class DesktopClosedLoopSupport {
    public static final String READBACK_VERIFIED = "verified";
    public static final String READBACK_UNCERTAIN = "uncertain";
    public static final String READBACK_NOT_SENT = "not_sent";

    private DesktopClosedLoopSupport() { }

    /** 轻量取消闸：cancel() 一次置位后，后续写动作入口立即返回 NOT_SENT，直到显式 reset()。 */
    public static final class CancelGate {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicLong cancelTimestampNanos = new AtomicLong(0L);

        public void cancel() {
            cancelTimestampNanos.compareAndSet(0L, System.nanoTime());
            cancelled.set(true);
        }

        public void reset() {
            cancelled.set(false);
            cancelTimestampNanos.set(0L);
        }

        public boolean isCancelled() { return cancelled.get(); }
        public long cancelTimestampNanos() { return cancelTimestampNanos.get(); }

        public String rejectionReason() {
            return "桌面写动作已取消（Esc/取消闸门已触发），未派发任何输入（NOT_SENT）";
        }
    }

    /** 纯内存线程安全计数器。后台白名单路径的激活/置前调用与自动坐标降级设计为恒 0。 */
    public static final class Metrics {
        private final AtomicLong backgroundActivationCount = new AtomicLong();
        private final AtomicLong backgroundForegroundChangeCount = new AtomicLong();
        private final AtomicLong coordinateFallbackCount = new AtomicLong();

        public long backgroundActivationCount() { return backgroundActivationCount.get(); }
        public long backgroundFocusStealCount() { return backgroundActivationCount.get(); }
        public long backgroundForegroundChangeCount() { return backgroundForegroundChangeCount.get(); }
        public long coordinateFallbackCount() { return coordinateFallbackCount.get(); }

        public void recordBackgroundActivation() { backgroundActivationCount.incrementAndGet(); }
        public void recordBackgroundForegroundChange() { backgroundForegroundChangeCount.incrementAndGet(); }
        public void recordCoordinateFallback() { coordinateFallbackCount.incrementAndGet(); }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("backgroundActivationCount", backgroundActivationCount());
            o.addProperty("backgroundFocusStealCount", backgroundFocusStealCount());
            o.addProperty("backgroundForegroundChangeCount", backgroundForegroundChangeCount());
            o.addProperty("coordinateFallbackCount", coordinateFallbackCount());
            return o;
        }
    }

    /** 桥失败分类：complete=false（超时/被杀/桥断开）或模式调用异常 → UNKNOWN；明确的预检 Fail（模式不支持/只读/越界/身份不符）→ NOT_SENT。 */
    public static ActionStatus bridgeFailureStatus(boolean complete, String error) {
        if (!complete) return ActionStatus.UNKNOWN;
        String e = error == null ? "" : error.toLowerCase(java.util.Locale.ROOT);
        if (e.contains("no valuepattern") || e.contains("no togglepattern") || e.contains("no selectionitempattern")
                || e.contains("no invokepattern") || e.contains("no rangevaluepattern") || e.contains("read-only")
                || e.contains("out of range") || e.contains("not on step") || e.contains("runtimeid")
                || e.contains("automationid") || e.contains("not found") || e.contains("identity")
                || e.contains("disabled") || e.contains("已变化") || e.contains("不可交互")) {
            return ActionStatus.NOT_SENT;
        }
        return ActionStatus.UNKNOWN;
    }

    /** ui_toggle 桥回读 `toggle:<ToggleState>`：ToggleState 合法（On/Off/Indeterminate）即确认 TogglePattern 状态已回读。 */
    public static String toggleReadbackState(String bridgeAction) {
        if (bridgeAction == null) return null;
        String s = bridgeAction.trim();
        if (!s.regionMatches(true, 0, "toggle:", 0, 7)) return null;
        String state = s.substring(7).trim();
        if ("On".equalsIgnoreCase(state) || "Off".equalsIgnoreCase(state) || "Indeterminate".equalsIgnoreCase(state))
            return state;
        return null;
    }

    /** ui_select 桥回读 `select:True/False`：解析 IsSelected；认不出返回 null。 */
    public static Boolean selectedReadback(String bridgeAction) {
        if (bridgeAction == null) return null;
        String s = bridgeAction.trim();
        if (!s.regionMatches(true, 0, "select:", 0, 7)) return null;
        String state = s.substring(7).trim();
        if ("true".equalsIgnoreCase(state)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(state)) return Boolean.FALSE;
        return null;
    }

    /**
     * ui_set_value 非密码值回读判定：只回布尔与长度摘要，调用方传入的值仅在非密码路径使用。
     * 密码路径绝不传明文 value（调用方在 password=true 时根本不执行读值比对）。
     */
    public static Outcome valueWriteOutcome(String channel, String expected, String actual, boolean readAvailable) {
        if (!readAvailable)
            return new Outcome(READBACK_UNCERTAIN, ActionStatus.OBSERVED,
                    channel + " 写入调用已返回，但目标无可用只读文本回读，业务值待确认", null);
        boolean match = expected == null ? actual == null || actual.isEmpty() : expected.equals(actual);
        String detail = "回读值长度=" + (actual == null ? 0 : actual.length()) + "、期望长度=" + (expected == null ? 0 : expected.length())
                + "，一致=" + match;
        if (match) return new Outcome(READBACK_VERIFIED, ActionStatus.VERIFIED, channel + " 写入后业务回读一致（" + detail + "）", null);
        return new Outcome(READBACK_UNCERTAIN, ActionStatus.UNKNOWN, channel + " 已发出但回读不一致（" + detail + "；未自动重发）", null);
    }

    public static final class Outcome {
        public final String readback;
        public final ActionStatus status;
        public final String summary;
        public final String integrity;

        public Outcome(String readback, ActionStatus status, String summary, String integrity) {
            this.readback = readback;
            this.status = status == null ? ActionStatus.UNKNOWN : status;
            this.summary = summary == null ? "" : summary;
            this.integrity = integrity == null ? "" : integrity;
        }

        public static Outcome notSent(String summary, String integrity) {
            return new Outcome(READBACK_NOT_SENT, ActionStatus.NOT_SENT, summary, integrity);
        }

        public Outcome withIntegrity(String newIntegrity) {
            return new Outcome(readback, status, summary, newIntegrity == null ? integrity : newIntegrity);
        }

        public ActionEvent toActionEvent(String actionId, long taskRevision, String toolName, String target,
                                         String targetHwnd, boolean background, String passwordFlag, Map<String, String> extra) {
            Map<String, String> attributes = new LinkedHashMap<String, String>();
            attributes.put("readback", readback);
            attributes.put("actionStatus", status.wire());
            if (targetHwnd != null) attributes.put("hwnd", targetHwnd);
            if (background) attributes.put("background", "true");
            if (passwordFlag != null) attributes.put("isPasswordField", passwordFlag);
            if (!integrity.isEmpty()) attributes.put("integrity", integrity);
            if (extra != null) attributes.putAll(extra);
            StringBuilder text = new StringBuilder(summary);
            if (!integrity.isEmpty()) text.append(" [完整性分类=").append(integrity).append(']');
            return ActionEvent.builder(actionId == null || actionId.trim().isEmpty() ? UUID.randomUUID().toString() : actionId)
                    .taskRevision(taskRevision)
                    .toolName(toolName == null ? "Window" : toolName)
                    .target(target == null ? "" : target)
                    .status(status)
                    .summary(text.toString())
                    .attributes(attributes)
                    .build();
        }

        /** 在原 ToolResult 后追加独立后缀块（不动原前缀文本与 ok）；NOT_SENT 预检拒绝的 noSideEffect=true。 */
        public ToolResult attach(ToolResult base, String actionId, long taskRevision, String toolName, String target,
                                 String targetHwnd, boolean background, String passwordFlag, java.util.function.Consumer<ActionEvent> listener) {
            ToolResult out = attachSuffix(base, this);
            if (listener != null) {
                try { listener.accept(toActionEvent(actionId, taskRevision, toolName, target, targetHwnd, background, passwordFlag, null)); }
                catch (RuntimeException ignored) { }
            }
            return out;
        }

    }

    public static ToolResult attachSuffix(ToolResult base, Outcome outcome) {
        boolean noSideEffect = outcome.status == ActionStatus.NOT_SENT ? true : (base != null && base.noSideEffect);
        String line = "\n[桌面闭环] readback=" + outcome.readback + " status=" + outcome.status.wire()
                + (outcome.integrity.isEmpty() ? "" : " integrity=" + outcome.integrity)
                + " summary=" + outcome.summary.replace('\n', ' ').replace('\r', ' ');
        String output = (base == null || base.output == null ? "" : base.output) + line;
        ToolResult out;
        if (base != null && base.ok) out = ToolResult.success(output);
        else if (noSideEffect) out = ToolResult.errorWithoutSideEffects(output);
        else out = ToolResult.error(output);
        if (base != null) { out.images = base.images; out.artifacts = base.artifacts; }
        return out;
    }
}
