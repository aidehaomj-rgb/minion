package com.minion.gui.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.hooks.HookSystem;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStore;
import com.minion.core.mcp.PidFakeMcpServer;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 2026-12-07 内网效能升级 W6（开发说明的 PluginContributionsIntegrationTest）：装一个带 skills/commands/agents/hooks/mcpServers
 * 的测试插件，经真实的 SessionManager 端到端走一遍——
 * 没批准时 Hook 与 MCP 被阻止并记在 Runtime.pendingTrust；批准后 /插件:命令、子 Agent 的角色提示词、Hook 拦截、
 * 托管 MCP 工具全部生效；撤销批准或停用插件后全部失效，MCP 子进程不残留。
 */
public class PluginContributionsIntegrationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SERVER = "plugin:demo:fake";
    private static final String HOOK_MARK = "blocked-by-plugin-hook";
    private static final String ROLE_MARK = "[子代理角色定义 office-worker]";

    /** 确认桩：工具确认一律放行；插件可执行能力的审批按 approvalDecision 走，弹窗正文都记下来 */
    private static final class ScriptedConfirmUi implements ConfirmUi {
        volatile Decision approvalDecision = Decision.REJECT;
        final List<String> asked = Collections.synchronizedList(new ArrayList<String>());
        @Override public Decision ask(String message) {
            asked.add(message);
            return message.startsWith("插件可执行能力批准") ? approvalDecision : Decision.APPROVE;
        }
    }

    /**
     * 根与子代理共用一个客户端：按系统提示词把请求分给各自的脚本（子代理的系统提示词最前面是角色定义），
     * 这样子代理多跑或少跑一轮都不会错位。根的请求记在 requests 里，子代理的记在 child.requests 里。
     */
    private static final class RoutingFakeLlm extends FakeLlmClient {
        final FakeLlmClient child = new FakeLlmClient();
        static boolean fromChild(List<Message> messages) {
            return !messages.isEmpty() && messages.get(0).content != null
                    && messages.get(0).content.contains(ROLE_MARK);
        }
        @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                throws LlmException {
            if (fromChild(messages)) child.streamChat(messages, tools, handler);
            else super.streamChat(messages, tools, handler);
        }
    }

    private static final class Manager extends SessionManager {
        final RoutingFakeLlm llm;
        Manager(ConfirmUi confirmUi, Config config, Path jar, WorkspaceManager ws, McpManager mcp, RoutingFakeLlm llm) {
            super(confirmUi, config, jar, ws, ModelManager.load(jar), new ArrayList<Skill>(), null, mcp);
            this.llm = llm;
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return llm; }
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 造测试插件并经本地目录市场装进 jar 目录（安装即启用） */
    private void installDemoPlugin(Path jar, Path pidFile) throws Exception {
        Path plugin = tmpFolder("market").resolve("demo");
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", "demo");
        manifest.addProperty("version", "1.0.0");
        manifest.addProperty("description", "W6 验收插件");
        JsonObject server = new JsonObject();
        server.addProperty("command", System.getProperty("java.home") + "/bin/java.exe");
        JsonArray args = new JsonArray();
        args.add("-cp");
        args.add(System.getProperty("java.class.path"));
        args.add(PidFakeMcpServer.class.getName());
        args.add(pidFile.toString());
        server.add("args", args);
        JsonObject env = new JsonObject();
        env.addProperty("NOTE", "demo");
        env.addProperty("API_TOKEN", "secret-value-xyz");
        server.add("env", env);
        JsonObject servers = new JsonObject();
        servers.add("fake", server);
        manifest.add("mcpServers", servers);
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest.toString());

        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        write(plugin.resolve("commands/deploy.md"),
                "---\ndescription: 按部署清单发布服务\nargument-hint: <环境>\n---\n\n\n"
                        + "请按部署清单把服务发布到 $ARGUMENTS，清单见 ${CLAUDE_PLUGIN_ROOT}/reference/deploy.md。\n");
        write(plugin.resolve("reference/deploy.md"), "# 部署清单\n");
        write(plugin.resolve("agents/office-worker.md"),
                "---\nname: office-worker\ndescription: 文档处理\ntools: Read\n---\n\n你是文档专员：只整理文档，不修改代码。\n");
        // Hook 引用的脚本在插件目录里：脚本内容进信任指纹（批准后改了脚本要重新批准）
        write(plugin.resolve("hooks/block-glob.cmd"),
                "@echo off\r\necho " + HOOK_MARK + " 1>&2\r\nexit /b 2\r\n");
        write(plugin.resolve("hooks/hooks.json"),
                "{\"hooks\":{\"PreToolUse\":[{\"matcher\":\"Glob\",\"hooks\":[{\"type\":\"command\","
                        + "\"command\":\"hooks\\\\block-glob.cmd\"}]}]}}");

        PluginMarketplace marketplace = new PluginMarketplace(jar);
        assertEquals("已登记市场 local（directory）", marketplace.add("local", "directory", plugin.getParent().toString()));
        String installed = new PluginInstaller(jar, marketplace).install("demo");
        assertTrue(installed, installed.startsWith("已安装 demo@1.0.0"));
    }

    private Path tmpFolder(String name) throws Exception {
        return Files.createDirectories(tmp.getRoot().toPath().resolve(name));
    }

    private static McpServer server(McpManager mcp, String name) {
        for (McpServer s : mcp.allServers()) if (s.name.equals(name)) return s;
        return null;
    }

    private static String lastSystem(SessionHandle h) {
        String found = "";
        for (EventList.Ev e : h.controller.eventList().snapshot())
            if (e.kind == EventList.Kind.SYSTEM) found = e.text;
        return found;
    }

    private static boolean await(long millis, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    /** 这些客户端记下的请求里，有没有哪条消息含这段话（根与子代理的请求都算） */
    private static boolean anyMessage(List<FakeLlmClient> clients, String needle) {
        for (FakeLlmClient client : clients)
            for (FakeLlmClient.RequestRecord r : client.requests)
                for (Message m : r.messages)
                    if (m.content != null && m.content.contains(needle)) return true;
        return false;
    }

    private static List<FakeLlmClient> both(RoutingFakeLlm llm) {
        return Arrays.asList(llm, llm.child);
    }

    private static int pidOf(Path pidFile) throws Exception {
        return Integer.parseInt(new String(Files.readAllBytes(pidFile), StandardCharsets.UTF_8).trim());
    }

    private static ToolCall call(String id, String name, String arguments) {
        ToolCall call = new ToolCall();
        call.id = id; call.name = name; call.arguments = arguments;
        return call;
    }

    @Test public void contributionsGoLiveOnlyAfterApprovalAndDieWithThePlugin() throws Exception {
        Path jar = tmpFolder("jar");
        Path work = tmpFolder("work");
        Path pidFile = work.resolve("mcp.pid");
        write(work.resolve("notes.txt"), "会议纪要\n");
        installDemoPlugin(jar, pidFile);
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("demo-ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("demo-ws"));
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        RoutingFakeLlm llm = new RoutingFakeLlm();
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp, llm);
        try {
            SessionHandle h = manager.createSession("插件验收");
            manager.activateSession(h);

            // ===== 1. 没批准：命令 / 技能 / 子代理照常，Hook 与 MCP 被阻止 =====
            assertEquals("/demo:deploy", "/" + manager.pluginCommandsSnapshot().get(0).qualified());
            assertEquals("greet", h.loop.allSkills().get(0).name);
            assertEquals("office-worker", h.loop.agentDefinitions().get(0).name);
            assertFalse("没批准的 Hook 不附着", h.loop.ccHookSystem().matches(HookSystem.PRE_TOOL_USE, "Glob"));
            assertNull("没批准的 MCP 不登记", server(mcp, SERVER));
            assertTrue("新会话里提示一次怎么批准", lastSystem(h).contains("/plugin approve <插件名>"));
            String listed = manager.pluginCommand(new String[]{"/plugin", "list"});
            assertTrue(listed, listed.contains("待批准的可执行能力"));
            assertTrue(listed, listed.contains("/plugin approve demo"));
            assertTrue(listed, listed.contains("命令 /demo:deploy"));

            // /plugin approve 先列出要执行什么；环境变量只列名字，不露值
            String asking = manager.pluginCommand(new String[]{"/plugin", "approve", "demo"});
            assertTrue(asking, asking.contains("2 项可执行能力等待批准"));
            assertTrue(asking, asking.contains("Hook PreToolUse（Glob）"));
            assertTrue(asking, asking.contains("hooks\\block-glob.cmd"));
            assertTrue(asking, asking.contains("MCP 服务 fake"));
            assertTrue(asking, asking.contains("API_TOKEN"));
            assertFalse("环境变量的值不进清单", asking.contains("secret-value-xyz"));

            // 拒绝：照旧阻止
            assertTrue("拒绝的结果回到系统行", await(15_000, () -> lastSystem(h).startsWith("没有批准")));
            assertFalse(h.loop.ccHookSystem().matches(HookSystem.PRE_TOOL_USE, "Glob"));
            assertNull(server(mcp, SERVER));

            // ===== 2. 批准：指纹落盘，Hook 附着，托管 MCP 登记并连上，工具进会话 =====
            confirmUi.approvalDecision = Decision.APPROVE;
            manager.pluginCommand(new String[]{"/plugin", "approve", "demo"});
            assertTrue("托管服务器连上并把工具注册进会话", await(60_000, () ->
                    server(mcp, SERVER) != null && server(mcp, SERVER).state == McpServer.State.CONNECTED
                            && h.loop.registry().get("fake_tool") != null));
            assertTrue(await(15_000, () -> lastSystem(h).startsWith("已批准插件 demo 的 2 项")));
            assertTrue(h.loop.ccHookSystem().matches(HookSystem.PRE_TOOL_USE, "Glob"));
            assertTrue("批准落进 jar 目录的信任库", !ProjectTrustStore.shared(jar).entries()
                    .get(com.minion.core.security.TrustedExecutable.TYPE_PLUGIN).isEmpty());
            assertFalse("MCP 是内存登记，不进 mcp.json", new String(Files.readAllBytes(jar.resolve("mcp.json")),
                    StandardCharsets.UTF_8).contains("plugin:demo"));
            int firstPid = pidOf(pidFile);
            // 批准之后新建的会话：建会话时直接从已连接的服务器注册工具，不靠连接回调
            SessionHandle late = manager.createSession("批准后新建的会话");
            assertNotNull("批准后新建的会话拿得到托管 MCP 的工具", late.loop.registry().get("fake_tool"));
            assertTrue("/mcp 清单里也有插件托管的服务器", manager.mcpStatusText().contains(SERVER));
            assertFalse("/mcp 清单不回显启动参数", manager.mcpStatusText().contains("PidFakeMcpServer"));

            // ===== 3. 端到端：/插件:命令、子 Agent 角色提示词、Hook 拦截、托管 MCP 工具 =====
            // 结束核验要有成功的工具回执，所以根与子代理各读一次文件
            llm.child.addTurnWithTools(Collections.singletonList(call("c1", "Read", "{\"path\":\"notes.txt\"}")), null);
            llm.child.addTurn("文档已整理。" + AgentLoop.TASK_COMPLETE_MARKER);
            llm.addTurnWithTools(Collections.singletonList(call("t1", "task",
                    "{\"description\":\"整理文档\",\"subagent_type\":\"office-worker\"}")), null);   // 派子代理
            llm.addTurnWithTools(Collections.singletonList(call("t2", "Glob", "{\"pattern\":\"**/*.md\"}")), null);   // 被插件 Hook 拦
            llm.addTurnWithTools(Collections.singletonList(call("t3", "Read", "{\"path\":\"notes.txt\"}")), null);
            llm.addTurnWithTools(Collections.singletonList(call("t4", "fake_tool", "{\"q\":\"hi\"}")), null);   // 托管 MCP 的工具
            llm.addTurn("都做完了。" + AgentLoop.TASK_COMPLETE_MARKER);
            int before = llm.requests.size();
            manager.dispatchCommand(h, "/demo:deploy 测试环境");
            assertTrue("这一轮要跑完", await(120_000, () -> llm.requests.size() > before && !h.running));
            // /demo:deploy 测试环境 → 正文展开后作为用户消息发进会话（send 路径会在后面接一段任务提醒；
            // 任务控制消息里也会抄一份目标，所以认开头）
            String expandedText = "";
            for (Message m : llm.requests.get(before).messages)
                if (m.content != null && m.content.startsWith("请按部署清单把服务发布到")) expandedText = m.content;
            assertTrue("展开后的插件命令要发进会话", !expandedText.isEmpty());
            assertTrue(expandedText, expandedText.contains("请按部署清单把服务发布到 测试环境，清单见 "));
            assertFalse("${CLAUDE_PLUGIN_ROOT} 换成了插件目录", expandedText.contains("${CLAUDE_PLUGIN_ROOT}"));
            assertFalse(expandedText.contains("$ARGUMENTS"));
            assertTrue(expandedText, expandedText.contains(File.separator + "demo" + File.separator + "1.0.0")
                    && expandedText.contains("/reference/deploy.md。"));
            // 子 Agent 的系统提示词最前面是定义的正文；它正常跑完把结果交回了根
            assertTrue("子代理拿到角色提示词", llm.child.requests.stream().anyMatch(r -> !r.messages.isEmpty()
                    && r.messages.get(0).content != null && r.messages.get(0).content.startsWith(ROLE_MARK)
                    && r.messages.get(0).content.contains("你是文档专员：只整理文档，不修改代码。")));
            assertTrue(anyMessage(both(llm), "子Agent ID:"));
            assertTrue("子代理成功返回", anyMessage(both(llm), "【状态】已返回"));
            // 插件 Hook 拦住了 Glob
            assertTrue("Hook 的阻断原因回到模型",
                    anyMessage(both(llm), "Hook 阻断（PreToolUse）: " + HOOK_MARK));
            // 托管 MCP 的工具调用通了
            assertTrue("托管 MCP 工具的返回到了上下文", anyMessage(both(llm), "hello \nworld"));

            // ===== 4. 撤销批准：Hook 摘掉，MCP 断开，子进程退出 =====
            String revoked = manager.pluginCommand(new String[]{"/plugin", "revoke", "demo"});
            assertTrue(revoked, revoked.startsWith("已撤销插件 demo 的 2 项批准"));
            assertFalse(h.loop.ccHookSystem().matches(HookSystem.PRE_TOOL_USE, "Glob"));
            assertNull(server(mcp, SERVER));
            assertNull("工具从会话里摘掉", h.loop.registry().get("fake_tool"));
            assertNull("后建的会话里也摘掉", late.loop.registry().get("fake_tool"));
            assertTrue("MCP 子进程退出", await(15_000, () -> !ProcessCleanup.isAlive(firstPid)));

            // ===== 5. 再批准一次，然后停用插件：全部失效且无残留进程 =====
            manager.pluginCommand(new String[]{"/plugin", "approve", "demo"});
            assertTrue(await(60_000, () -> server(mcp, SERVER) != null
                    && server(mcp, SERVER).state == McpServer.State.CONNECTED && h.loop.registry().get("fake_tool") != null));
            int secondPid = pidOf(pidFile);
            assertTrue(ProcessCleanup.isAlive(secondPid));
            String disabled = manager.pluginCommand(new String[]{"/plugin", "disable", "demo"});
            assertTrue(disabled, disabled.startsWith("已停用 demo"));
            assertFalse(h.loop.ccHookSystem().matches(HookSystem.PRE_TOOL_USE, "Glob"));
            assertNull("托管服务器注销", server(mcp, SERVER));
            assertNull("工具从会话里摘掉", h.loop.registry().get("fake_tool"));
            assertTrue(manager.pluginCommandsSnapshot().isEmpty());
            manager.dispatchCommand(h, "/demo:deploy 再来一次");
            assertTrue(lastSystem(h), lastSystem(h).startsWith("没有名为 demo 的 MCP 服务器，也不是已启用插件提供的命令（demo:deploy）"));
            assertTrue("停用后 MCP 子进程退出", await(15_000, () -> !ProcessCleanup.isAlive(secondPid)));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    /** 清单列出每个已启用插件贡献了什么；没启用的插件不能批准 */
    @Test public void pluginListShowsWhatEachEnabledPluginContributes() throws Exception {
        Path jar = tmpFolder("jar-list");
        Path work = tmpFolder("work-list");
        installDemoPlugin(jar, work.resolve("mcp.pid"));
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("ws"));
        McpManager mcp = new McpManager(McpStore.load(jar));
        Manager manager = new Manager(new ScriptedConfirmUi(), Config.load(jar), jar, workspaces, mcp, new RoutingFakeLlm());
        try {
            String listed = manager.pluginCommand(new String[]{"/plugin", "list"});
            assertTrue(listed, listed.contains("技能 1、子代理 1、命令 /demo:deploy、Hook 1、MCP 1；其中 2 项未获批准，不会执行 → /plugin approve demo"));
            String none = manager.pluginCommand(new String[]{"/plugin", "approve", "ghost"});
            assertTrue(none, none.contains("没有启用"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }
}
