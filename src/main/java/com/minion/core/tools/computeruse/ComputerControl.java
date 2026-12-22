package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;

/** 桌面人工接管、核对恢复与同窗口限量授权。 */
public final class ComputerControl implements Tool {
    private final ComputerUseSession session;
    private final ConfirmGate confirmGate;

    public ComputerControl(ComputerUseSession session, ConfirmGate confirmGate) {
        this.session = session; this.confirmGate = confirmGate;
    }

    @Override public String name() { return "ComputerControl"; }
    @Override public String description() {
        return "计算机使用控制。status 查看闩锁/不确定动作/窗口授权；manual_takeover 暂停桌面写动作，value 可说明原因；"
                + "resume 需 userConfirmed=true、resumeToken、当前 inputTargetId，不确定动作另需 resolution=applied/not_applied；"
                + "authorize 经用户确认后，允许限时限次的普通点击和输入（maxActions 默认 30、seconds 默认 300）；"
                + "scope=window 保持单窗口授权，scope=application 按 exe 身份覆盖同应用子弹窗并允许普通回车；"
                + "关窗、剪贴板、危险组合键、身份不明及目标应用变化仍会确认或停止；revoke 立即撤销授权。";
    }
    @Override public JsonObject schema() {
        JsonObject schema = SchemaGenerator.objectSchema("桌面控件操作",
                new String[]{"action", "value", "userConfirmed", "resumeToken", "resolution", "inputTargetId", "maxActions", "seconds", "scope"},
                new String[]{"action"});
        JsonObject properties = schema.getAsJsonObject("properties");
        for (String key : new String[]{"maxActions", "seconds"}) {
            JsonObject number = new JsonObject(); number.addProperty("type", "integer"); properties.add(key, number);
        }
        return schema;
    }
    @Override public boolean isReadOnly(JsonObject args) { return "status".equals(action(args)); }

    public void emergencyStop() { session.stopExecution(); }

    /** 回合收尾（AgentLoop / SubAgentLoop 的 finally 调用）：幂等隐藏桌面操控边框提示。 */
    public void endTurn() { session.hideOverlay(); }

    /** 新用户回合开始（仅 AgentLoop.prepareTurn 非 automatic 调用）：复位上一轮 Esc 取消闸，允许新指令下写桌面。 */
    public void beginUserTurn() { session.resetCancelGateForNewUserTurn(); }

    DesktopOverlay overlay() { return session.overlay(); }

    public JsonObject hostFacts() {
        JsonObject out = session.state();
        out.addProperty("foreground", Win32Gui.foregroundFingerprint());
        out.addProperty("processPath", Win32Gui.foregroundProcessPath());
        return out;
    }

    /** Needs You 聚合（只读，不含原因正文 / resumeToken）：桌面是否在等人工 */
    public boolean needsYou() { return session.needsYou(); }
    public String needsYouLabel() { return session.needsYouLabel(); }

    @Override public ToolResult execute(JsonObject args) {
        String action = action(args);
        try {
            if ("status".equals(action)) return ToolResult.success(session.state().toString());
            if ("manual_takeover".equals(action)) return ToolResult.success(session.pause(ToolArguments.text(args, "value", "")).toString());
            if ("revoke".equals(action)) { session.revokeGrant(); return ToolResult.success(session.state().toString()); }
            if ("resume".equals(action)) {
                String expected = session.state().has("resumeToken") ? session.state().get("resumeToken").getAsString() : "";
                if (!ToolArguments.bool(args, "userConfirmed") || expected.isEmpty()
                        || !expected.equals(ToolArguments.text(args, "resumeToken", "")))
                    return ToolResult.errorWithoutSideEffects("需要 userConfirmed=true 和当前 resumeToken；未恢复");
                if (session.state().has("takeoverExpired") && session.state().get("takeoverExpired").getAsBoolean())
                    return ToolResult.errorWithoutSideEffects("这次接管已超过 15 分钟；请重新 manual_takeover 并观察当前窗口后再恢复");
                String uncertain = session.state().get("uncertainAction").getAsString();
                String resolution = ToolArguments.text(args, "resolution", "");
                if (!uncertain.isEmpty() && !"applied".equals(resolution) && !"not_applied".equals(resolution))
                    return ToolResult.errorWithoutSideEffects("不确定动作必须明确 resolution=applied/not_applied；不会自动重放");
                String target = session.validateInputTarget(ToolArguments.text(args, "inputTargetId", ""));
                if (target != null) return ToolResult.errorWithoutSideEffects(target);
                if (!confirm("人工核对桌面结果并恢复自动操作")) return ToolResult.errorWithoutSideEffects("用户未确认，桌面仍保持暂停");
                return ToolResult.success(session.resume(args).toString());
            }
            if ("authorize".equals(action)) {
                if (!ToolArguments.bool(args, "userConfirmed"))
                    return ToolResult.errorWithoutSideEffects("窗口连续操作授权需要 userConfirmed=true，并由用户在确认卡上同意");
                String target = session.validateInputTarget(ToolArguments.text(args, "inputTargetId", ""));
                if (target != null) return ToolResult.errorWithoutSideEffects(target);
                if (!confirm("application".equals(ToolArguments.text(args, "scope", "")) || "app".equals(ToolArguments.text(args, "scope", ""))
                        ? "授权当前应用及其子弹窗限时限次的普通点击、输入和回车；不包含关窗、剪贴板或危险组合键"
                        : "授权当前前台窗口内限时限次的普通点击和输入；不包含回车、关窗或剪贴板"))
                    return ToolResult.errorWithoutSideEffects("用户未授权窗口连续操作");
                return ToolResult.success(session.authorize(args, ToolArguments.integer(args, "maxActions", 30),
                        ToolArguments.integer(args, "seconds", 300)).toString());
            }
            return ToolResult.errorWithoutSideEffects("action 必须是 status/manual_takeover/resume/authorize/revoke");
        } catch (RuntimeException invalid) {
            return ToolResult.errorWithoutSideEffects(invalid.getMessage() == null ? invalid.toString() : invalid.getMessage());
        }
    }

    private boolean confirm(String what) {
        if (confirmGate == null) return false;
        return confirmGate.check(new Tool() {
            @Override public String name() { return "ComputerControl"; }
            @Override public String description() { return "桌面控制确认"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return true; }
            @Override public String riskDetail(JsonObject args) { return what; }
            @Override public ToolResult execute(JsonObject args) { throw new IllegalStateException("仅用于确认"); }
        }, new JsonObject());
    }

    private static String action(JsonObject args) { return ToolArguments.text(args, "action", "").trim(); }
}
