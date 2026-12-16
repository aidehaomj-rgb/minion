package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentDefinitions;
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
import com.minion.core.mcp.McpStore;
import com.minion.core.plugins.GoldenPlugin;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.plugins.PluginValidator;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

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
 * 能力补齐 WP18（开发说明 WP18 第 5 条）：入库的 golden 包（{@code src/test/resources/plugin-golden/golden-demo}）
 * 经真实 SessionManager 端到端——体检合格、从目录市场装上；技能、命令、子代理不用批准就在，脚本工具、Hook 和
 * 权限声明批准之前不生效；批准之后脚本工具经会话调用（参数不合声明的在确认之前就拒绝、不起进程）、
 * SessionStart Hook 在新会话的第一条输入时真的跑、数据目录发给它们；插件命令和子代理（工具白名单）端到端；
 * 重载不丢；升级到新版本之后批准要重来一遍，批准的才是新版本的脚本。
 * 模型是脚本桩：这里验的是结构和接线。技能、子代理的说明写得好不好（触发质量）要真实材料、真实模型另测。
 */
public class PluginGoldenPackageTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PLUGIN = GoldenPlugin.NAME, TOOL = "plugin_golden_demo_stamp";
    private static final String ROLE_MARK = "[子代理角色定义 reviewer]";
    /** golden 里写给模型看的三段原文（技能说明、技能正文、子代理角色） */
    private static final String SKILL_DESCRIPTION = "打个招呼（golden 包里的示例技能", SKILL_BODY = "用一句话和用户打招呼。",
            ROLE = "你是复核员：只读不写，逐条指出问题。";
    /** 升级到 2.0.0 时换掉的脚本：回执不一样（.cmd 里只放 ASCII：cmd 按 GBK 读批处理） */
    private static final String STAMP_V2 = "@echo off\r\nsetlocal\r\n"
            + "if not defined MINION_PLUGIN_DATA (\r\n  echo {\"ok\":false,\"error\":\"MINION_PLUGIN_DATA is not set\"}\r\n  exit /b 1\r\n)\r\n"
            + "echo ran>> \"%MINION_PLUGIN_DATA%\\ran.log\"\r\necho {\"ok\":true,\"output\":\"stamp v2 done\"}\r\nendlocal\r\n";

    /** 确认桩：工具调用的确认一律放行并记下正文；可执行能力的审批按开关走 */
    private static final class ScriptedConfirmUi implements ConfirmUi {
        volatile Decision pluginDecision = Decision.REJECT;
        final List<String> asked = Collections.synchronizedList(new ArrayList<String>());
        @Override public Decision ask(String message) {
            asked.add(message);
            return message.startsWith("插件可执行能力批准") ? pluginDecision : Decision.APPROVE;
        }
        boolean anyAsking(String needle) {
            synchronized (asked) { for (String message : asked) if (message.contains(needle)) return true; }
            return false;
        }
    }

    /** 根与子代理共用一个客户端：按系统提示词把请求分给各自的脚本（子代理的系统提示词最前面是角色定义） */
    private static final class RoutingFakeLlm extends FakeLlmClient {
        final FakeLlmClient child = new FakeLlmClient();
        static boolean fromChild(List<Message> messages) {
            return !messages.isEmpty() && messages.get(0).content != null && messages.get(0).content.contains(ROLE_MARK);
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
            super(confirmUi, config, jar, ws, ModelManager.load(jar), new ArrayList<com.minion.core.skills.Skill>(), null, mcp);
            this.llm = llm;
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return llm; }
    }

    private Path tmpFolder(String name) throws Exception {
        return Files.createDirectories(tmp.getRoot().toPath().resolve(name));
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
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

    private static int lines(Path file) throws Exception {
        if (!Files.exists(file)) return 0;
        int nonEmpty = 0;
        for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1))
            if (!line.trim().isEmpty()) nonEmpty++;
        return nonEmpty;
    }

    private static ToolCall call(String id, String name, String arguments) {
        ToolCall call = new ToolCall();
        call.id = id; call.name = name; call.arguments = arguments;
        return call;
    }

    /** 这些请求里，有没有哪条消息含这段话 */
    private static boolean anyMessage(List<FakeLlmClient.RequestRecord> requests, String needle) {
        for (FakeLlmClient.RequestRecord r : requests)
            for (Message m : r.messages)
                if (m.content != null && m.content.contains(needle)) return true;
        return false;
    }

    /**
     * 某个工具调用（按 id）的回执正文（第一行）：在最后一条请求里找带这个 id 的 assistant 消息，取紧随其后的那条
     * （找不到 = null）。回执后面可能接一段系统附注，所以只比第一行
     */
    private static String resultOfCall(List<FakeLlmClient.RequestRecord> requests, String callId) {
        if (requests.isEmpty()) return null;
        List<Message> messages = requests.get(requests.size() - 1).messages;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).toolCalls == null) continue;
            for (ToolCall made : messages.get(i).toolCalls) {
                if (!callId.equals(made.id) || i + 1 >= messages.size()) continue;
                String content = messages.get(i + 1).content;
                if (content == null) return null;
                int newline = content.indexOf('\n');
                return newline < 0 ? content : content.substring(0, newline);
            }
        }
        return null;
    }

    /** 这些请求里的对话（每条消息截一段）：断言失败时带上，看得到工具到底回了什么 */
    private static String conversation(List<FakeLlmClient.RequestRecord> requests) {
        StringBuilder dump = new StringBuilder();
        for (FakeLlmClient.RequestRecord r : requests)
            for (Message m : r.messages) {
                String content = m.content == null ? "" : m.content;
                dump.append("\n    [").append(m.role).append("] ")
                        .append(content.substring(0, Math.min(300, content.length())).replace("\n", "⏎"));
            }
        return dump.toString();
    }

    /** 这一轮要跑完：有新的请求，且会话空闲 */
    private static boolean finished(RoutingFakeLlm llm, SessionHandle session, int from) throws Exception {
        return await(120_000, () -> llm.requests.size() > from && !session.running);
    }

    /** 这一轮要跑完，并且 Hook 的标记文件出现了 */
    private static boolean hookTurn(RoutingFakeLlm llm, SessionHandle session, int from, Path marker) throws Exception {
        return await(120_000, () -> Files.exists(marker) && !session.running && llm.requests.size() > from);
    }

    /** 一次请求带给模型的工具名（工具清单是 OpenAI 兼容格式：{type:"function", function:{name,…}}） */
    private static List<String> toolNames(List<JsonObject> tools) {
        List<String> names = new ArrayList<String>();
        for (JsonObject tool : tools) {
            JsonObject function = tool.getAsJsonObject("function");
            names.add(function != null && function.has("name") ? function.get("name").getAsString() : tool.toString());
        }
        return names;
    }

    @Test public void theGoldenPackagePassesValidationThenInstallsLoadsAndBehaves() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar"), work = tmpFolder("work"), marketDir = tmpFolder("market");
        write(work.resolve("notes.txt"), "会议纪要\n");
        Path plugin = GoldenPlugin.sealed(marketDir.resolve(PLUGIN));
        Path data = jar.resolve(".minion").resolve("plugins").resolve("data").resolve(PLUGIN);

        // ===== 0. 发布前体检：合格；把装上去之后要先批准的东西列出来；这一步不安装 =====
        PluginValidator.Report report = PluginValidator.validate(
                new PluginInstaller(jar, new PluginMarketplace(jar), false), true, plugin);
        assertTrue(report.text(), report.valid());
        assertTrue(report.text(), report.text().contains("脚本工具 " + TOOL));
        assertTrue("体检不安装", new PluginInstaller(jar, new PluginMarketplace(jar)).installed().isEmpty());

        // ===== 1. 经目录市场安装（安装即启用） =====
        PluginMarketplace marketplace = new PluginMarketplace(jar);
        assertEquals("已登记市场 local（directory）", marketplace.add("local", "directory", marketDir.toString()));
        PluginInstaller installer = new PluginInstaller(jar, marketplace);
        String installed = installer.install(PLUGIN);
        assertTrue(installed, installed.startsWith("已安装 " + PLUGIN + "@1.0.0"));

        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("ws"));
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        RoutingFakeLlm llm = new RoutingFakeLlm();
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp, llm);
        try {
            SessionHandle h = manager.createSession("golden 验收");
            manager.activateSession(h);

            // ===== 2. 没批准：技能、命令、子代理照常；脚本工具不注册、Hook 不附着、数据目录不发 =====
            assertEquals("greet", h.loop.allSkills().get(0).name);
            AgentDefinitions.Definition reviewer = h.loop.agentDefinitions().get(0);
            assertEquals("reviewer", reviewer.name);
            assertEquals("Read", reviewer.tools);
            assertTrue(reviewer.systemPrompt, reviewer.systemPrompt.contains(ROLE));
            assertEquals("plugin:" + PLUGIN, reviewer.source);
            assertEquals("/golden-demo:hello", "/" + manager.pluginCommandsSnapshot().get(0).qualified());
            assertNull(h.loop.registry().get(TOOL));
            assertFalse("没批准的 Hook 不附着", h.loop.ccHookSystem().matches(HookSystem.SESSION_START, ""));
            assertTrue("声明了 pluginData：装载时就发数据目录（批准管的是能不能把它交给脚本和 Hook）", Files.isDirectory(data));
            assertEquals("批准之前没有东西往数据目录里写", 0,
                    lines(data.resolve("ran.log")) + lines(data.resolve("hook-ran.log")));
            String listed = manager.pluginCommand(new String[]{"/plugin", "list"});
            assertTrue(listed, listed.contains("命令 /golden-demo:hello") && listed.contains("/plugin approve " + PLUGIN));
            assertTrue(listed, listed.contains("脚本工具 " + TOOL));
            String health = manager.pluginCommand(new String[]{"/plugin", "health", PLUGIN});
            assertFalse(health, health.contains("SHA-256 不匹配") || health.contains("已损坏"));

            // 审批材料：权限声明、脚本工具、Hook 各要执行什么（3 项），数据目录的事也在上面
            String asking = manager.pluginCommand(new String[]{"/plugin", "approve", PLUGIN});
            assertTrue(asking, asking.contains("有 3 项可执行能力等待批准"));
            assertTrue(asking, asking.contains("权限声明 — ") && asking.contains("执行本地命令: 是"));
            assertTrue(asking, asking.contains("脚本工具 " + TOOL)
                    && asking.contains("运行时: cmd；脚本: scripts/stamp.cmd") && asking.contains("声明只读: 否"));
            assertTrue(asking, asking.contains("Hook SessionStart") && asking.contains("scripts\\hello.cmd"));
            assertTrue("批准的人看得到这条能力拿得到数据目录: " + asking, asking.contains("MINION_PLUGIN_DATA"));
            assertTrue("拒绝的结果回到系统行", await(15_000, () -> lastSystem(h).startsWith("没有批准")));
            assertNull(h.loop.registry().get(TOOL));
            manager.llm.addTurn("先等着。" + AgentLoop.TASK_COMPLETE_MARKER);
            int before = llm.requests.size();
            manager.dispatchCommand(h, "先打个招呼");
            assertTrue("这一轮要跑完", finished(llm, h, before));
            assertFalse("没批准的 Hook 一次都没跑", Files.exists(data.resolve("hook-ran.log")));

            // ===== 3. 批准：脚本工具进已打开的会话和新会话，Hook 附着 =====
            confirmUi.pluginDecision = Decision.APPROVE;
            manager.pluginCommand(new String[]{"/plugin", "approve", PLUGIN});
            assertTrue("批准后已打开的会话里就有", await(30_000, () -> h.loop.registry().get(TOOL) != null));
            assertTrue("数据目录的标记文件在", Files.isRegularFile(data.resolve(".minion-plugin-data.json")));
            assertTrue(h.loop.ccHookSystem().matches(HookSystem.SESSION_START, ""));
            assertTrue(await(15_000, () -> lastSystem(h).startsWith("已批准插件 " + PLUGIN)));
            SessionHandle late = manager.createSession("批准后新建的会话");
            assertNotNull("批准后新建的会话里也有", late.loop.registry().get(TOOL));
            assertTrue(late.loop.ccHookSystem().matches(HookSystem.SESSION_START, ""));

            // ===== 4. SessionStart Hook：新会话的第一条输入进来时真的跑（只往数据目录里追加一行） =====
            manager.activateSession(late);
            manager.llm.addTurn("开始了。" + AgentLoop.TASK_COMPLETE_MARKER);
            before = llm.requests.size();
            manager.dispatchCommand(late, "开始");
            assertTrue("Hook 跑过并写下了标记", hookTurn(llm, late, before, data.resolve("hook-ran.log")));
            assertEquals(1, lines(data.resolve("hook-ran.log")));

            // ===== 5. 经会话调用脚本工具：参数不合声明的在确认之前就拒绝、不起进程；合法的那次弹确认后执行 =====
            manager.activateSession(h);
            manager.llm.addTurnWithTools(Collections.singletonList(call("t1", TOOL, "{\"name\":\"x\"}")), null);
            manager.llm.addTurnWithTools(Collections.singletonList(call("t2", TOOL, "{\"name\":3}")), null);
            manager.llm.addTurn("写好了。" + AgentLoop.TASK_COMPLETE_MARKER);
            before = llm.requests.size();
            manager.dispatchCommand(h, "请调用脚本工具");
            assertTrue("这一轮要跑完", finished(llm, h, before));
            assertEquals("脚本只跑了合法的那一次", 1, lines(data.resolve("ran.log")));
            List<FakeLlmClient.RequestRecord> turn = llm.requests.subList(before, llm.requests.size());
            assertEquals("合法调用的回执回到模型", "stamp done", resultOfCall(turn, "t1"));
            assertEquals("不合法的参数在确认之前就被拒绝，原因回到模型",
                    TOOL + " 参数无效: 参数 name: 须是 string 类型", resultOfCall(turn, "t2"));
            assertTrue("确认卡上说明是哪个插件的哪个脚本",
                    confirmUi.anyAsking(TOOL + "（插件 " + PLUGIN + " 的脚本工具：cmd scripts/stamp.cmd）"));

            // ===== 6. 插件命令：/golden-demo:hello <名字> 展开后发进会话 =====
            manager.llm.addTurn("你好，小王。" + AgentLoop.TASK_COMPLETE_MARKER);
            before = llm.requests.size();
            manager.dispatchCommand(h, "/golden-demo:hello 小王");
            assertTrue("这一轮要跑完", finished(llm, h, before));
            assertTrue("命令正文带着参数发进了会话",
                    anyMessage(llm.requests.subList(before, llm.requests.size()), "向 小王 问好，只用一句话。"));

            // ===== 7. 技能：说明进发给模型的请求（模型据此决定什么时候用）；点名加载时正文回到上下文 =====
            assertTrue("技能的说明在请求里", anyMessage(llm.requests, SKILL_DESCRIPTION));
            manager.llm.addTurnWithTools(Collections.singletonList(call("s1", "Skill", "{\"name\":\"greet\"}")), null);
            manager.llm.addTurn("你好呀。" + AgentLoop.TASK_COMPLETE_MARKER);
            before = llm.requests.size();
            manager.dispatchCommand(h, "加载 greet 技能");
            assertTrue("这一轮要跑完", finished(llm, h, before));
            assertTrue("技能正文回到模型", anyMessage(llm.requests.subList(before, llm.requests.size()), SKILL_BODY));

            // ===== 8. 重载：批准不丢，工具和 Hook 都还在，数据目录不动 =====
            String reloaded = manager.pluginCommand(new String[]{"/plugin", "reload"});
            assertTrue(reloaded, reloaded.startsWith("插件已重载："));
            assertNotNull(h.loop.registry().get(TOOL));
            assertTrue(h.loop.ccHookSystem().matches(HookSystem.SESSION_START, ""));
            assertEquals(1, lines(data.resolve("ran.log")));

            // ===== 9. 升级到 2.0.0：装上之后批准要重来（脚本换了目录、换内容，旧批准不沿用）——重载时当场为新版本弹确认；
            //      拒绝就都不生效，批准了跑的才是新版本的脚本 =====
            write(plugin.resolve("scripts/stamp.cmd"), STAMP_V2);
            GoldenPlugin.withManifest(plugin, "version", "2.0.0");
            GoldenPlugin.seal(plugin);
            confirmUi.pluginDecision = Decision.REJECT;
            String upgraded = manager.pluginCommand(new String[]{"/plugin", "install", PLUGIN});
            assertTrue(upgraded, upgraded.contains(PLUGIN + "@2.0.0"));
            assertEquals("2.0.0", installer.installed().get(0).version);
            assertTrue("重载时为新版本的可执行能力重新弹确认", await(30_000, () -> confirmUi.anyAsking("golden-demo\\2.0.0\\scripts\\hello.cmd")
                    && confirmUi.anyAsking("脚本工具 " + TOOL)));
            assertTrue("旧批准不沿用：工具摘掉", await(30_000, () -> h.loop.registry().get(TOOL) == null));
            assertFalse("旧批准不沿用：Hook 摘掉", h.loop.ccHookSystem().matches(HookSystem.SESSION_START, ""));
            assertEquals("新版本的脚本在批准之前一次都没跑", 1, lines(data.resolve("ran.log")));
            String askingAgain = manager.pluginCommand(new String[]{"/plugin", "approve", PLUGIN});
            assertTrue(askingAgain, askingAgain.contains("可执行能力等待批准")
                    && askingAgain.contains("脚本工具 " + TOOL) && askingAgain.contains("Hook SessionStart"));
            confirmUi.pluginDecision = Decision.APPROVE;
            manager.pluginCommand(new String[]{"/plugin", "approve", PLUGIN});
            assertTrue("再批准后工具回来", await(30_000, () -> h.loop.registry().get(TOOL) != null));
            manager.llm.addTurnWithTools(Collections.singletonList(call("t3", TOOL, "{\"name\":\"y\"}")), null);
            manager.llm.addTurn("升级后也写好了。" + AgentLoop.TASK_COMPLETE_MARKER);
            before = llm.requests.size();
            manager.dispatchCommand(h, "再写一次");
            assertTrue("这一轮要跑完", finished(llm, h, before));
            turn = llm.requests.subList(before, llm.requests.size());
            assertEquals("升级后这次调用的回执是新版本的脚本给的；模型看到的对话: " + conversation(turn),
                    "stamp v2 done", resultOfCall(turn, "t3"));
            assertEquals("数据目录升级后保留：原来那一行还在，又添了一行", 2, lines(data.resolve("ran.log")));
            assertEquals(1, lines(data.resolve("hook-ran.log")));

            // ===== 10. 子代理（放在最后：脚本桩的回合用尽后只会重复最后一张，这一轮之后不再往里加牌）：
            //      角色提示词给到子代理；工具白名单（Read）落到子代理的工具清单上 =====
            llm.child.addTurnWithTools(Collections.singletonList(call("c1", "Read", "{\"path\":\"notes.txt\"}")), null);
            llm.child.addTurn("复核完毕。" + AgentLoop.TASK_COMPLETE_MARKER);
            manager.llm.addTurnWithTools(Collections.singletonList(call("a1", "task",
                    "{\"description\":\"复核纪要\",\"subagent_type\":\"reviewer\"}")), null);
            // 根自己也读一次：结束核验要有主 Agent 成功的工具回执
            manager.llm.addTurnWithTools(Collections.singletonList(call("a2", "Read", "{\"path\":\"notes.txt\"}")), null);
            manager.llm.addTurn("收到。" + AgentLoop.TASK_COMPLETE_MARKER);
            int childBefore = llm.child.requests.size();
            before = llm.requests.size();
            manager.dispatchCommand(h, "派复核员看一下");
            assertTrue("这一轮要跑完", finished(llm, h, before));
            assertTrue("子代理真的被派了", llm.child.requests.size() > childBefore);
            Message first = llm.child.requests.get(childBefore).messages.get(0);
            assertTrue("子代理拿到角色提示词: " + (first.content == null ? "" : first.content.substring(0, Math.min(80, first.content.length()))),
                    first.content != null && first.content.startsWith(ROLE_MARK) && first.content.contains(ROLE));
            List<String> childTools = toolNames(llm.child.requests.get(childBefore).tools);
            assertTrue("子代理的工具清单里有 Read: " + childTools, childTools.contains("Read"));
            assertFalse("白名单之外的工具不派给子代理: " + childTools,
                    childTools.contains("Write") || childTools.contains("Bash") || childTools.contains(TOOL));
            assertTrue("子代理成功返回", anyMessage(llm.requests.subList(before, llm.requests.size()), "【状态】已返回"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }
}
