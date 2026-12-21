package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.PermissionCheck;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;

/** 三批 C5：computeruse 审计包装器。每次执行记 DiagnosticLog 结构化条目
 *  （tool/action/参数摘要/前台窗口标题）；maxActionsPerSession>0 时超限拒绝（默认 0=不限）。
 *  全部分类/校验/权限元数据原样委托——ConfirmGate 与权限引擎看到的仍是原工具，零收紧。 */
public final class ComputerUseAuditor implements Tool {
    private final Tool delegate;
    private final ComputerUseConfig config;
    private final java.util.concurrent.atomic.AtomicInteger actionCounter;
    private final ComputerUseSession session;
    private final ComputerAppPolicy appPolicy;

    public ComputerUseAuditor(Tool delegate, ComputerUseConfig config) {
        this(delegate, config, config.actionCounter(), null);
    }

    public ComputerUseAuditor(Tool delegate, ComputerUseConfig config,
            java.util.concurrent.atomic.AtomicInteger actionCounter) {
        this(delegate, config, actionCounter, null);
    }

    public ComputerUseAuditor(Tool delegate, ComputerUseConfig config, ComputerUseSession session) {
        this(delegate, config, session.actionCounter(), session);
    }

    private ComputerUseAuditor(Tool delegate, ComputerUseConfig config,
            java.util.concurrent.atomic.AtomicInteger actionCounter, ComputerUseSession session) {
        this(delegate, config, actionCounter, session, new ComputerAppPolicy(config));
    }

    ComputerUseAuditor(Tool delegate, ComputerUseConfig config, ComputerUseSession session, ComputerAppPolicy appPolicy) {
        this(delegate, config, session == null ? config.actionCounter() : session.actionCounter(), session, appPolicy);
    }

    private ComputerUseAuditor(Tool delegate, ComputerUseConfig config,
            java.util.concurrent.atomic.AtomicInteger actionCounter, ComputerUseSession session, ComputerAppPolicy appPolicy) {
        this.delegate = delegate;
        this.config = config;
        this.actionCounter = actionCounter;
        this.session = session;
        this.appPolicy = appPolicy == null ? new ComputerAppPolicy(config) : appPolicy;
    }

    @Override public String name() { return delegate.name(); }
    @Override public String description() { return delegate.description(); }
    @Override public JsonObject schema() { return delegate.schema(); }
    @Override public boolean isHighRisk(JsonObject args) {
        return session != null && session.grantCovers(name(), args) ? false : delegate.isHighRisk(args);
    }
    @Override public boolean isReadOnly(JsonObject args) { return delegate.isReadOnly(args); }
    @Override public boolean isConcurrencySafe(JsonObject args) { return delegate.isConcurrencySafe(args); }
    @Override public boolean isDestructive(JsonObject args) { return delegate.isDestructive(args); }
    @Override public boolean isEnabled() { return delegate.isEnabled(); }
    @Override public ValidationResult validateInput(JsonObject args) { return delegate.validateInput(args); }
    @Override public PermissionCheck checkPermissions(JsonObject args,
            com.minion.core.security.permission.PermissionContext ctx) {
        String blocked = blocked(args);
        if (blocked != null) return PermissionCheck.deny(blocked);
        return delegate.checkPermissions(args, ctx);
    }
    @Override public int maxResultSizeChars() { return delegate.maxResultSizeChars(); }
    /** 高危确认卡上的具体理由（比如哪一步动了什么）也要原样带过去，否则界面只剩笼统的「高危操作」 */
    @Override public String riskDetail(JsonObject args) { return delegate.riskDetail(args); }

    @Override public ToolResult execute(JsonObject args) throws Exception {
        String blocked = blocked(args);
        if (blocked != null) return ToolResult.errorWithoutSideEffects(blocked);
        boolean covered = session != null && session.grantCovers(name(), args);
        String action = args != null && args.has("action") && args.get("action").isJsonPrimitive()
                ? args.get("action").getAsString() : "";
        int max = config.maxActionsPerSessionSafe();
        if (max > 0 && actionCounter.incrementAndGet() > max) {
            DiagnosticLog.tool(name(), 0, false, "action=" + action + " | rejected=action_limit(" + max + ")"
                    + backgroundAuditSuffix(args));
            return ToolResult.error("computeruse 动作已达上限（maxActionsPerSession=" + max
                    + "）：本会话累计已执行 " + max + " 次计算机使用动作，本次未执行。"
                    + "如需继续，请在 tools.json 调大 computeruse.maxActionsPerSession 或新建会话");
        }
        long start = System.currentTimeMillis();
        ToolResult result = null;
        try {
            if (session != null && !delegate.isReadOnly(args)) showOverlay(args);
            result = delegate.execute(args);
            DiagnosticLog.tool(name(), System.currentTimeMillis() - start, result.ok,
                    "action=" + action + " | args=" + argsSummary(args) + " | 前台=" + Win32Gui.foregroundTitle()
                            + backgroundAuditSuffix(args));
            return result;
        } catch (Exception e) {
            DiagnosticLog.tool(name(), System.currentTimeMillis() - start, false,
                    "action=" + action + " | exception=" + e.getClass().getSimpleName() + ": " + e.getMessage()
                            + " | 前台=" + Win32Gui.foregroundTitle() + backgroundAuditSuffix(args));
            throw e;
        } finally {
            // 默认作废旧观察；只有 ComputerBatch 内同前台且 10 秒内的普通动作可复用。
            // ui_tree 例外：它只读，而且自己产出一份新的观察（之后的 click_control 靠它核对前台窗口）。
            if (session != null && !session.keepObservation(name(), action, result)) session.invalidate();
            if (covered) session.consumeGrant();
        }
    }

    private String blocked(JsonObject args) {
        if (session == null) return null;
        String action = args != null && args.has("action") && args.get("action").isJsonPrimitive()
                ? args.get("action").getAsString() : "";
        if ("Screen".equals(name()) && (args == null || !args.has("activate") || !ToolArguments.bool(args, "activate", false))
                || "Window".equals(name()) && ("list".equals(action) || "ui_tree".equals(action) || "ui_find".equals(action)
                || "wait_text".equals(action) || "wait_enabled".equals(action) || "wait_window".equals(action))) return null;
        String paused = session.automationProblem();
        if (paused != null) return paused;
        if ("LaunchApp".equals(name())) return null;
        if (backgroundWindowAction(args)) {
            long handle = targetHandle(args);
            if (handle <= 0)
                return "后台静默观察已失效或缺少目标窗口绑定（可能被急停 / 新观察作废）；写动作未执行，请重新 Window(action=ui_tree)";
            return appPolicy.problemForWindow(handle);
        }
        return appPolicy.problem();
    }

    private boolean backgroundWindowAction(JsonObject args) {
        if (!"Window".equals(name())) return false;
        Boolean background = ComputerUseSession.backgroundFlag(args);
        if (background == null || !background) return false;
        String action = args != null && args.has("action") && args.get("action").isJsonPrimitive()
                ? args.get("action").getAsString() : "";
        return java.util.Arrays.asList("ui_invoke", "ui_set_value", "ui_toggle", "ui_select",
                "ui_expand", "ui_collapse", "ui_scroll", "ui_set_range").contains(action);
    }

    private long targetHandle(JsonObject args) {
        String observationId = args != null && args.has("observationId") && args.get("observationId").isJsonPrimitive()
                ? args.get("observationId").getAsString().trim() : "";
        if (delegate instanceof WindowTool) {
            long handle = ((WindowTool) delegate).targetHandleFor(observationId);
            if (handle > 0) return handle;
        }
        if (session != null && !observationId.isEmpty()) {
            ComputerUseSession.Observation observation = session.observation(observationId);
            if (observation != null) return observation.targetHandle;
        }
        return 0;
    }

    private String backgroundAuditSuffix(JsonObject args) {
        Boolean background = ComputerUseSession.backgroundFlag(args);
        if (background == null || !background) return "";
        StringBuilder out = new StringBuilder(" | background=true");
        if ("Window".equals(name())) {
            long handle = targetHandle(args);
            if (handle > 0) out.append(" | targetHwnd=0x").append(Long.toHexString(handle));
        }
        return out.toString();
    }

    /** P2-2：前台物理操控显示琥珀橙边框，后台静默控件操作显示青蓝边框；只读动作不显示。 */
    private void showOverlay(JsonObject args) {
        if (session == null) return;
        try {
            if (backgroundWindowAction(args)) {
                long handle = targetHandle(args);
                if (handle > 0) session.showBackgroundOverlay(handle);
            } else {
                session.showForegroundOverlay();
            }
        } catch (Throwable ignored) { }
    }

    /** 审计保留安全的动作和数值参数；任意其他字符串（尤其 text）只记长度，绝不记正文。 */
    private static String argsSummary(JsonObject args) {
        if (args == null) return "{}";
        JsonObject safe = new JsonObject();
        String action = args.has("action") && args.get("action") != null && args.get("action").isJsonPrimitive()
                ? args.get("action").getAsString() : "";
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> entry : args.entrySet()) {
            String key = entry.getKey();
            com.google.gson.JsonElement value = entry.getValue();
            if (value != null && value.isJsonPrimitive()) {
                com.google.gson.JsonPrimitive primitive = value.getAsJsonPrimitive();
                boolean sensitive = "text".equals(key) || ("value".equals(key) && !"ui_set_range".equals(action));
                if (sensitive) {
                    safe.addProperty(key, "<redacted:" + primitive.getAsString().length() + ">");
                } else if (primitive.isNumber() || primitive.isBoolean()
                        || "action".equals(key) || "direction".equals(key)
                        || "observationId".equals(key) || "key".equals(key)) {
                    safe.add(key, primitive);
                } else {
                    safe.addProperty(key, "<redacted:" + primitive.getAsString().length() + ">");
                }
            } else {
                safe.addProperty(key, "<complex>");
            }
        }
        String s = safe.toString().replaceAll("\\s+", " ");
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}
