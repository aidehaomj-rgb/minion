package com.minion.core.team;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentToolPolicy;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;

/**
 * 给团队成员的工具加一道角色口径：口径外的调用在进权限门禁之前就拒绝（走门禁前的输入校验），
 * 并说明这个角色能做什么；口径内的原样交给原工具——它后面还有权限门禁和向主界面的冒泡。
 */
final class TeamRoleTools {
    private TeamRoleTools() { }

    static final class Gated implements Tool {
        private final Tool tool;
        private final AgentToolPolicy policy;
        private final String role;

        Gated(Tool tool, AgentToolPolicy policy, String role) {
            this.tool = tool; this.policy = policy; this.role = role;
        }

        @Override public String name() { return tool.name(); }
        @Override public String description() { return tool.description(); }
        @Override public JsonObject schema() { return tool.schema(); }

        /** 门禁之前的输入校验：原工具自己的校验在前，角色口径在后——口径外的调用不弹确认、直接说明原因 */
        @Override public ValidationResult validateInput(JsonObject args) {
            ValidationResult own = tool.validateInput(args);
            if (own != null && !own.ok) return own;
            if (!policy.permits(name(), args)) return ValidationResult.invalid(refusal(name(), args), "role_policy");
            return ValidationResult.ok();
        }

        /** 兜底：校验被别的入口绕过时，执行前再看一次口径 */
        @Override public ToolResult execute(JsonObject args) throws Exception {
            if (!policy.permits(name(), args)) return ToolResult.errorWithoutSideEffects(refusal(name(), args));
            return tool.execute(args);
        }

        @Override public boolean isHighRisk(JsonObject args) {
            // 与子 Agent 同口径：过了 worktree 自测口径的 Bash 不再按“非只读”逐条确认
            //（子 Agent 的线程上带着非交互作用域，BashTool 自己会放宽；团队成员的工具跑在线程池里，这里替它放宽）
            // 例外：现场喂给解释器的代码（python -c "…"、node -e、heredoc 进 python）。命令分析器只看命令行，看不到里面
            // 做了什么——联网 / 装包 / 提交 / 不碰主目录这些口径对它都不生效，不能跟着零确认；按原工具的判定走确认
            //（2026-12-10 审计 P1 #25）。
            if ("Bash".equalsIgnoreCase(name()) && policy.worktreeCommands() && policy.permits(name(), args)
                    && !com.minion.core.agent.WorktreeCommandPolicy.inlineCode(command(args))) return false;
            return tool.isHighRisk(args);
        }

        private static String command(JsonObject args) {
            try {
                return args != null && args.has("command") && !args.get("command").isJsonNull() ? args.get("command").getAsString() : "";
            } catch (RuntimeException notText) { return ""; }
        }

        /** 拒绝时说清楚拒绝的是哪一次调用，以及这个角色可以做什么 */
        private String refusal(String name, JsonObject args) {
            String what = name;
            try {
                if (args != null && args.has("command") && !args.get("command").isJsonNull()) what = name + " " + args.get("command").getAsString();
                else if (args != null && args.has("path") && !args.get("path").isJsonNull()) what = name + " " + args.get("path").getAsString();
                else if (args != null && args.has("action") && !args.get("action").isJsonNull()) what = name + "." + args.get("action").getAsString();
            } catch (RuntimeException ignored) { }
            if (what.length() > 200) what = what.substring(0, 200) + "…";
            return "团队成员角色「" + role + "」不允许这次操作，未执行：" + what + "\n可做的范围：" + TeamRole.brief(role);
        }

        @Override public boolean isReadOnly(JsonObject args) { return tool.isReadOnly(args); }
        @Override public boolean isConcurrencySafe(JsonObject args) { return tool.isConcurrencySafe(args); }
        @Override public boolean isDestructive(JsonObject args) { return tool.isDestructive(args); }
        @Override public boolean isEnabled() { return tool.isEnabled(); }
        @Override public int maxResultSizeChars() { return tool.maxResultSizeChars(); }
        @Override public String riskDetail(JsonObject args) { return tool.riskDetail(args); }
    }
}
