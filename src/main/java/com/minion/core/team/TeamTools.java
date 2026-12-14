package com.minion.core.team;

import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 团队工具（v2.4 §3.5/§8.3，team.enabled 默认 false）：TeamCreate/TeamDelete/SendMessage
 * ——文件邮箱 {@link TeamMailbox} 的工具面。teammate 线程模型（独立 AgentLoop 线程）随 §8.2
 * 协调器模式切片接入；本切片先落邮箱工具与消息收发。
 */
public final class TeamTools {

    /** 工具注册身份：只有根会话可见 lead 管理工具；普通结构化子 Agent 没有团队身份。 */
    public enum RegistrationRole { LEAD, NONE }

    public static void register(ToolRegistry registry, String workDir, Runnable wake, RegistrationRole role) {
        if (registry == null) throw new IllegalArgumentException("registry is required");
        if (role == RegistrationRole.LEAD) {
            registry.register(new TeamCreateTool(workDir, true));
            registry.register(new TeamDeleteTool(workDir, true));
            registry.register(new SendMessageTool(workDir, wake, "lead"));
        } else {
            // 保留工具面但明确拒绝，避免普通子 Agent 默认继承 lead 身份。
            registry.register(new SendMessageTool(workDir, wake, null));
        }
    }

    /** 邮箱根：{workDir}/.minion/teams */
    public static Path teamsRoot(String workDir) {
        return java.nio.file.Paths.get(workDir, ".minion", "teams");
    }

    private static String membersList(TeamMailbox mailbox) throws IOException {
        return String.join(", ", mailbox.members());
    }

    /** TeamCreate：建团队（成员 inbox 初始化，幂等）。只有主会话（root/lead）能调用；teammate 注册时传 root=false（2026-12-03 §4.3） */
    public static final class TeamCreateTool implements Tool {
        private final String workDir;
        private final boolean root;
        public TeamCreateTool(String workDir) { this(workDir, true); }
        public TeamCreateTool(String workDir, boolean root) { this.workDir = workDir; this.root = root; }

        @Override public String name() { return "TeamCreate"; }
        @Override public String description() { return "创建团队文件邮箱（成员含 lead；幂等）"; }
        @Override public JsonObject schema() {
            return SchemaGenerator.objectSchema("创建团队",
                    new String[]{"team", "members"}, new String[]{"team", "members"});
        }
        @Override public boolean isHighRisk(JsonObject args) { return true; }

        @Override public ToolResult execute(JsonObject args) throws Exception {
            if (!root) return ToolResult.errorWithoutSideEffects("只有主 Agent（lead）能创建团队");
            String team = args.has("team") ? args.get("team").getAsString().trim() : "";
            List<String> members = new ArrayList<String>();
            if (args.has("members") && args.get("members").isJsonArray())
                for (com.google.gson.JsonElement e : args.getAsJsonArray("members"))
                    if (!e.isJsonNull()) members.add(e.getAsString().trim());
            if (!members.contains("lead")) members.add(0, "lead");
            try {
                TeamMailbox mailbox = new TeamMailbox(teamsRoot(workDir), team);
                mailbox.create(members);
                return ToolResult.success("团队已建立: " + team + "（成员: " + membersList(mailbox) + "）");
            } catch (IllegalArgumentException invalid) {
                return ToolResult.errorWithoutSideEffects("团队/成员名非法: " + invalid.getMessage());
            }
        }
    }

    /** TeamDelete：删除团队邮箱目录（不可逆，高危）。只有主会话（root/lead）能调用 */
    public static final class TeamDeleteTool implements Tool {
        private final String workDir;
        private final boolean root;
        public TeamDeleteTool(String workDir) { this(workDir, true); }
        public TeamDeleteTool(String workDir, boolean root) { this.workDir = workDir; this.root = root; }

        @Override public String name() { return "TeamDelete"; }
        @Override public String description() { return "删除团队邮箱目录（不可逆）"; }
        @Override public JsonObject schema() {
            return SchemaGenerator.objectSchema("删除团队", new String[]{"team"}, new String[]{"team"});
        }
        @Override public boolean isHighRisk(JsonObject args) { return true; }

        @Override public ToolResult execute(JsonObject args) throws Exception {
            if (!root) return ToolResult.errorWithoutSideEffects("只有主 Agent（lead）能删除团队");
            String team = args.has("team") ? args.get("team").getAsString().trim() : "";
            new TeamMailbox(teamsRoot(workDir), team).deleteTeam();
            return ToolResult.success("团队邮箱已删除: " + team);
        }
    }

    /** 消息类型白名单（与 {@link TeamMailbox.Message#type} 一致） */
    static final List<String> MESSAGE_TYPES = java.util.Arrays.asList(
            "text", "shutdown_request", "plan_approval_request", "plan_approval_response");

    /** SendMessage：向成员或广播（to=* 除自己）发消息；type 支持 text/shutdown_request 等。
     *  发件人来自运行时身份（2026-12-03 开发说明 §4.3）：主会话是 lead；teammate 是自己的成员名；没有身份的子 Agent 不能用。
     *  模型传的 from 只在与身份不一致时提示，不作为发件人依据。 */
    public static final class SendMessageTool implements Tool {
        private final String workDir;
        private final Runnable wake;
        /** 运行时身份：lead / 成员名；null = 没有团队身份 */
        private final String identity;
        public SendMessageTool(String workDir) { this(workDir, null, "lead"); }
        public SendMessageTool(String workDir, Runnable wake) { this(workDir, wake, "lead"); }
        public SendMessageTool(String workDir, Runnable wake, String identity) {
            this.workDir = workDir; this.wake = wake; this.identity = identity == null ? null : identity.trim();
        }

        /** 没有团队身份的注册面（NONE）用的说明：工具面留着，但在这里不能用——写在描述里，模型不用试了才知道（能力补齐 WP8） */
        public static final String NO_IDENTITY_DESCRIPTION = "团队邮箱发消息——当前执行上下文没有团队身份（结构化子 Agent 不是团队成员），"
                + "这个工具在这里不能用；要转告主 Agent 的内容写进你自己的回复。";

        @Override public String name() { return "SendMessage"; }
        @Override public String description() {
            return hasIdentity() ? "团队邮箱发消息（to=成员名或 * 广播；type: text/shutdown_request/plan_approval_request/plan_approval_response）"
                    : NO_IDENTITY_DESCRIPTION;
        }

        /** 有没有团队身份（和 execute 的判法同一个：null 或空白都算没有） */
        private boolean hasIdentity() { return identity != null && !identity.isEmpty(); }
        @Override public JsonObject schema() {
            // from 不必填：发件人由运行时身份决定，模型传了也不作数
            return SchemaGenerator.objectSchema("发送团队消息",
                    new String[]{"team", "from", "to", "text"}, new String[]{"team", "to", "text"});
        }

        /** shutdown_request 会让一个成员当场停掉（正在跑的那一轮作废）：按高危工具走确认（2026-12-01 审查） */
        @Override public boolean isHighRisk(JsonObject args) {
            return "shutdown_request".equals(typeOf(args));
        }

        @Override public ToolResult execute(JsonObject args) throws Exception {
            String team = args.has("team") ? args.get("team").getAsString().trim() : "";
            String claimed = args.has("from") ? args.get("from").getAsString().trim() : "";
            String to = args.has("to") ? args.get("to").getAsString().trim() : "";
            String type = typeOf(args);
            String text = args.has("text") ? args.get("text").getAsString() : "";
            if (to.isEmpty() || text.trim().isEmpty())
                return ToolResult.errorWithoutSideEffects("缺少 to/text 参数");
            if (identity == null || identity.isEmpty())
                return ToolResult.errorWithoutSideEffects("当前执行上下文没有团队身份，不能发送团队消息（不会默认补成 lead）");
            if ("lead".equalsIgnoreCase(identity)) {
                // 主会话：from 写错直接提示（模型抄错成员名时能立刻改正）；以前 from 可写成别的成员名，看板上的发件人就乱了
                if (!claimed.isEmpty() && !"lead".equalsIgnoreCase(claimed))
                    return ToolResult.errorWithoutSideEffects("from 只能是 lead（本工具以主 Agent 身份发信，不能以成员名义发信）；发给成员请用 to");
            }
            // 成员身份：模型传的 from 不作数，一律以运行时身份发（开发说明 §4.3：身份来自运行时，不来自模型参数）
            // 跨成员控制动作只有 lead 能发：成员之间只能发普通消息 / 审批类消息
            if (!"lead".equalsIgnoreCase(identity) && "shutdown_request".equals(type))
                return ToolResult.errorWithoutSideEffects("shutdown_request 只有主 Agent（lead）能发");
            String from = identity;
            // 类型写错（shutdown / stop / Shutdown_Request）以前照常投递：成员把它当普通消息跑一轮，并不会停
            if (!MESSAGE_TYPES.contains(type))
                return ToolResult.errorWithoutSideEffects("type 不支持: " + type
                        + "（可用: " + String.join("/", MESSAGE_TYPES) + "）");
            try {
                TeamMailbox mailbox = new TeamMailbox(teamsRoot(workDir), team);
                if (!mailbox.members().contains(from))
                    return ToolResult.errorWithoutSideEffects("发件人不是团队 " + team + " 的成员: " + from);
                int delivered = mailbox.send(from, to, type, text);
                if (wake != null) wake.run();
                return ToolResult.success("已投递 " + delivered + " 个邮箱（" + from + " → " + to + "）");
            } catch (IllegalArgumentException invalid) {
                return ToolResult.errorWithoutSideEffects("参数非法: " + invalid.getMessage());
            } catch (IOException failed) {
                return ToolResult.errorWithoutSideEffects("投递失败: " + failed.getMessage());
            }
        }

        /** type 参数：缺省/空白按 text；大小写不敏感；非字符串按原样报错 */
        private static String typeOf(JsonObject args) {
            if (!args.has("type") || args.get("type").isJsonNull()) return "text";
            String raw = args.get("type").isJsonPrimitive() ? args.get("type").getAsString().trim() : "";
            return raw.isEmpty() ? "text" : raw.toLowerCase(java.util.Locale.ROOT);
        }
    }

    private TeamTools() { }
}
