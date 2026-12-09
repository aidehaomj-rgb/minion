package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.PermissionCheck;
import com.minion.core.tools.Tool;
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
        this.delegate = delegate;
        this.config = config;
        this.actionCounter = actionCounter;
        this.session = session;
    }

    @Override public String name() { return delegate.name(); }
    @Override public String description() { return delegate.description(); }
    @Override public JsonObject schema() { return delegate.schema(); }
    @Override public boolean isHighRisk(JsonObject args) { return delegate.isHighRisk(args); }
    @Override public boolean isReadOnly(JsonObject args) { return delegate.isReadOnly(args); }
    @Override public boolean isConcurrencySafe(JsonObject args) { return delegate.isConcurrencySafe(args); }
    @Override public boolean isDestructive(JsonObject args) { return delegate.isDestructive(args); }
    @Override public boolean isEnabled() { return delegate.isEnabled(); }
    @Override public ValidationResult validateInput(JsonObject args) { return delegate.validateInput(args); }
    @Override public PermissionCheck checkPermissions(JsonObject args,
            com.minion.core.security.permission.PermissionContext ctx) { return delegate.checkPermissions(args, ctx); }
    @Override public int maxResultSizeChars() { return delegate.maxResultSizeChars(); }
    /** 高危确认卡上的具体理由（比如哪一步动了什么）也要原样带过去，否则界面只剩笼统的「高危操作」 */
    @Override public String riskDetail(JsonObject args) { return delegate.riskDetail(args); }

    @Override public ToolResult execute(JsonObject args) throws Exception {
        String action = args != null && args.has("action") && args.get("action").isJsonPrimitive()
                ? args.get("action").getAsString() : "";
        int max = config.maxActionsPerSessionSafe();
        if (max > 0 && actionCounter.incrementAndGet() > max) {
            DiagnosticLog.tool(name(), 0, false, "action=" + action + " | rejected=action_limit(" + max + ")");
            return ToolResult.error("computeruse 动作已达上限（maxActionsPerSession=" + max
                    + "）：本会话累计已执行 " + max + " 次计算机使用动作，本次未执行。"
                    + "如需继续，请在 tools.json 调大 computeruse.maxActionsPerSession 或新建会话");
        }
        long start = System.currentTimeMillis();
        ToolResult result = null;
        try {
            result = delegate.execute(args);
            DiagnosticLog.tool(name(), System.currentTimeMillis() - start, result.ok,
                    "action=" + action + " | args=" + argsSummary(args) + " | 前台=" + Win32Gui.foregroundTitle());
            return result;
        } catch (Exception e) {
            DiagnosticLog.tool(name(), System.currentTimeMillis() - start, false,
                    "action=" + action + " | exception=" + e.getClass().getSimpleName() + ": " + e.getMessage()
                            + " | 前台=" + Win32Gui.foregroundTitle());
            throw e;
        } finally {
            // Any non-screen action may have changed the UI even when its result is an error.
            // Conservatively invalidate the old observation instead of permitting a stale click.
            // ui_tree 例外：它只读，而且自己产出一份新的观察（之后的 click_control 靠它核对前台窗口）。
            if (session != null && !keepsObservation(name(), action, result)) session.invalidate();
        }
    }

    private static boolean keepsObservation(String tool, String action, ToolResult result) {
        if (result == null || !result.ok) return false;   // 没产出新观察的调用照旧作废旧观察
        // Screen 自己产出一份新的观察（之后的 Mouse 点击 / 拖拽靠它核对前台窗口），成功时不能作废。
        // W12 改写这里时把 Screen 漏了，Screen → Mouse 整条链路都报「截图已被作废」
        if ("Screen".equals(tool)) return true;
        // ui_tree 例外：它只读，而且自己产出一份新的观察（之后的 click_control 靠它核对前台窗口）
        return "Window".equals(tool) && "ui_tree".equals(action);
    }

    /** 审计保留安全的动作和数值参数；任意其他字符串（尤其 text）只记长度，绝不记正文。 */
    private static String argsSummary(JsonObject args) {
        if (args == null) return "{}";
        JsonObject safe = new JsonObject();
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> entry : args.entrySet()) {
            String key = entry.getKey();
            com.google.gson.JsonElement value = entry.getValue();
            if (value != null && value.isJsonPrimitive()) {
                com.google.gson.JsonPrimitive primitive = value.getAsJsonPrimitive();
                if (primitive.isNumber() || primitive.isBoolean()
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