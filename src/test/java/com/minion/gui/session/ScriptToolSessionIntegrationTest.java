package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpStore;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.skills.Skill;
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
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 2026-12-07 内网效能升级 W7：声明式脚本工具经真实 SessionManager 端到端——
 * 插件包里的 tools/ 与技能目录里的 tools/ 声明的脚本工具，没批准时都不注册、清单与系统行说明怎么批准；
 * 批准后进已打开的会话与新会话；模型经会话调用时每次确认，参数不合声明的调用在确认之前就被拒绝、不起进程；
 * 撤销批准后从所有会话摘掉。脚本用 cmd 运行时（Windows 都有），不依赖本机装没装 Python。
 */
public class ScriptToolSessionIntegrationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String TOOL = "plugin_demo_stamp", SKILL_TOOL = "skill_doc_tools_echo";
    private static final String PARAMETERS = "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}";
    /** 脚本每跑一次往上一级的 ran.log 追加一行，并输出约定的 JSON 回执（.cmd 里只放 ASCII：cmd 按 GBK 读批处理） */
    private static final String STAMP = "@echo off\r\necho ran>> \"%MINION_PLUGIN_DIR%\\..\\ran.log\"\r\n"
            + "echo {\"ok\":true,\"output\":\"stamp done\"}\r\n";
    private static final String ECHO = "@echo off\r\necho ran>> \"%MINION_PLUGIN_DIR%\\ran.log\"\r\n"
            + "echo {\"ok\":true,\"output\":\"skill tool done\"}\r\n";

    /** 确认桩：工具调用的确认一律放行并记下正文；可执行能力的审批按各自的开关走 */
    private static final class ScriptedConfirmUi implements ConfirmUi {
        volatile Decision pluginDecision = Decision.REJECT, skillDecision = Decision.REJECT;
        final List<String> asked = Collections.synchronizedList(new ArrayList<String>());
        @Override public Decision ask(String message) {
            asked.add(message);
            if (message.startsWith("插件可执行能力批准")) return pluginDecision;
            if (message.startsWith("技能可执行能力批准")) return skillDecision;
            return Decision.APPROVE;
        }
        boolean anyAsking(String needle) {
            synchronized (asked) { for (String message : asked) if (message.contains(needle)) return true; }
            return false;
        }
    }

    private static final class Manager extends SessionManager {
        final FakeLlmClient llm = new FakeLlmClient();
        Manager(ConfirmUi confirmUi, Config config, Path jar, WorkspaceManager ws, McpManager mcp) {
            super(confirmUi, config, jar, ws, ModelManager.load(jar), new ArrayList<Skill>(), null, mcp);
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

    private static JsonObject declaration(String name, String entry) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("description", "测试用的脚本工具");
        o.addProperty("runtime", "cmd");
        o.addProperty("entry", entry);
        o.addProperty("timeoutSeconds", 30);
        o.add("parameters", com.google.gson.JsonParser.parseString(PARAMETERS));
        return o;
    }

    /** 插件包：tools/stamp.json + scripts/stamp.cmd，经本地目录市场安装（安装即启用）。返回脚本写标记文件的路径 */
    private Path installPlugin(Path jar) throws Exception {
        Path plugin = tmpFolder("market").resolve("demo");
        JsonObject manifest = new JsonObject();
        manifest.addProperty("name", "demo");
        manifest.addProperty("version", "1.0.0");
        manifest.addProperty("description", "带脚本工具的测试插件");
        write(plugin.resolve(".minion-plugin/plugin.json"), manifest.toString());
        write(plugin.resolve("tools/stamp.json"), declaration("stamp", "scripts/stamp.cmd").toString());
        write(plugin.resolve("scripts/stamp.cmd"), STAMP);
        PluginMarketplace marketplace = new PluginMarketplace(jar);
        assertEquals("已登记市场 local（directory）", marketplace.add("local", "directory", plugin.getParent().toString()));
        com.minion.core.plugins.PluginInstaller installer = new com.minion.core.plugins.PluginInstaller(jar, marketplace);
        String installed = installer.install("demo");
        assertTrue(installed, installed.startsWith("已安装 demo@1.0.0"));
        assertEquals(1, installer.installed().size());
        return installer.installed().get(0).cacheDir.getParent().resolve("ran.log");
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
        List<String> lines = Files.readAllLines(file, StandardCharsets.ISO_8859_1);
        int nonEmpty = 0;
        for (String line : lines) if (!line.trim().isEmpty()) nonEmpty++;
        return nonEmpty;
    }

    private static ToolCall call(String id, String name, String arguments) {
        ToolCall call = new ToolCall();
        call.id = id; call.name = name; call.arguments = arguments;
        return call;
    }

    private static boolean anyMessage(List<FakeLlmClient.RequestRecord> requests, String needle) {
        for (FakeLlmClient.RequestRecord r : requests)
            for (Message m : r.messages)
                if (m.content != null && m.content.contains(needle)) return true;
        return false;
    }

    @Test public void pluginAndSkillScriptToolsGoLiveOnlyAfterApproval() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar"), work = tmpFolder("work");
        Path pluginRuns = installPlugin(jar);
        Path skill = work.resolve(".minion").resolve("skills").resolve("doc-tools");
        write(skill.resolve("SKILL.md"), "---\nname: doc-tools\ndescription: 文档工具\n---\n登记文档。\n");
        write(skill.resolve("tools/echo.json"), declaration("echo", "scripts/echo.cmd").toString());
        write(skill.resolve("scripts/echo.cmd"), ECHO);
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", work.toString(), null, ".minion/skills"));
        assertTrue(workspaces.setCurrent("ws"));
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("脚本工具验收");
            manager.activateSession(h);

            // ===== 1. 没批准：两个脚本工具都不注册；清单与系统行说明怎么批准 =====
            assertNull("插件的脚本工具没批准不注册", h.loop.registry().get(TOOL));
            assertNull("技能目录的脚本工具没批准不注册", h.loop.registry().get(SKILL_TOOL));
            String listed = manager.pluginCommand(new String[]{"/plugin", "list"});
            assertTrue(listed, listed.contains("脚本工具 " + TOOL) && listed.contains("/plugin approve demo"));
            assertTrue(listed, listed.contains("技能 doc-tools 的 " + SKILL_TOOL) && listed.contains("/plugin approve skill:doc-tools"));
            assertTrue("新会话的系统行提示技能的脚本工具怎么批准", lastSystem(h).contains("/plugin approve skill:doc-tools"));
            String asking = manager.pluginCommand(new String[]{"/plugin", "approve", "demo"});
            assertTrue(asking, asking.contains("1 项可执行能力等待批准") && asking.contains("脚本工具 " + TOOL));
            assertTrue(asking, asking.contains("运行时: cmd；脚本: scripts/stamp.cmd") && asking.contains("声明只读: 否"));
            assertTrue("拒绝的结果回到系统行", await(15_000, () -> lastSystem(h).startsWith("没有批准")));
            assertNull(h.loop.registry().get(TOOL));
            assertEquals("被拒绝的脚本一次都没跑", 0, lines(pluginRuns));

            // ===== 2. 批准：工具进已打开的会话，也进批准之后新建的会话 =====
            confirmUi.pluginDecision = Decision.APPROVE;
            manager.pluginCommand(new String[]{"/plugin", "approve", "demo"});
            assertTrue("批准后已打开的会话里就有", await(30_000, () -> h.loop.registry().get(TOOL) != null));
            SessionHandle late = manager.createSession("批准后新建的会话");
            assertNotNull("批准后新建的会话里也有", late.loop.registry().get(TOOL));

            // ===== 3. 经会话真实调用：合法的那次弹确认后执行；参数不合声明的那次在确认之前就拒绝、不起进程 =====
            manager.activateSession(h);
            manager.llm.addTurnWithTools(Collections.singletonList(call("t1", TOOL, "{\"name\":\"x\"}")), null);
            manager.llm.addTurnWithTools(Collections.singletonList(call("t2", TOOL, "{\"name\":3}")), null);
            manager.llm.addTurn("做完了。" + AgentLoop.TASK_COMPLETE_MARKER);
            int before = manager.llm.requests.size();
            manager.dispatchCommand(h, "请调用脚本工具");
            assertTrue("这一轮要跑完", await(120_000, () -> manager.llm.requests.size() > before && !h.running));
            assertEquals("脚本只跑了合法的那一次", 1, lines(pluginRuns));
            assertTrue("回执里的 output 回到模型", anyMessage(manager.llm.requests, "stamp done"));
            assertTrue("不合法的参数被拒绝的原因回到模型",
                    anyMessage(manager.llm.requests, TOOL + " 参数无效: 参数 name: 须是 string 类型"));
            assertTrue("确认卡上说明是哪个插件的哪个脚本",
                    confirmUi.anyAsking(TOOL + "（插件 demo 的脚本工具：cmd scripts/stamp.cmd）"));

            // ===== 4. 撤销：从所有会话摘掉 =====
            String revoked = manager.pluginCommand(new String[]{"/plugin", "revoke", "demo"});
            assertTrue(revoked, revoked.startsWith("已撤销插件 demo 的 1 项批准"));
            assertNull(h.loop.registry().get(TOOL));
            assertNull(late.loop.registry().get(TOOL));

            // ===== 5. 技能目录的脚本工具走同一个批准入口 =====
            String skillAsking = manager.pluginCommand(new String[]{"/plugin", "approve", "skill:doc-tools"});
            assertTrue(skillAsking, skillAsking.contains("技能 doc-tools 有 1 项脚本工具等待批准"));
            assertTrue(await(15_000, () -> lastSystem(h).startsWith("没有批准")));
            assertNull(h.loop.registry().get(SKILL_TOOL));
            assertEquals(0, lines(skill.resolve("ran.log")));
            confirmUi.skillDecision = Decision.APPROVE;
            manager.pluginCommand(new String[]{"/plugin", "approve", "skill:doc-tools"});
            assertTrue("批准后已打开的会话里就有", await(30_000, () -> h.loop.registry().get(SKILL_TOOL) != null));
            assertTrue(await(15_000, () -> lastSystem(h).startsWith("已批准技能 doc-tools 的 1 项")));
            assertTrue("技能的批准落在 jar 目录的用户级信任库，不落项目目录",
                    Files.exists(jar.resolve(".minion").resolve("trust.json"))
                            && !Files.exists(work.resolve(".minion").resolve("trust.json")));
            String skillRevoked = manager.pluginCommand(new String[]{"/plugin", "revoke", "skill:doc-tools"});
            assertTrue(skillRevoked, skillRevoked.startsWith("已撤销技能 doc-tools 的 1 项"));
            assertNull(h.loop.registry().get(SKILL_TOOL));
            String notOurs = manager.pluginCommand(new String[]{"/plugin", "approve", "skill:nosuch"});
            assertTrue(notOurs, notOurs.contains("当前空间没有名为 nosuch 的技能"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    /** 信任复核关掉（应急排障）时技能的脚本工具照常注册，但要像插件的那样明示「没有经过复核」，不能悄悄启用 */
    @Test public void skillToolsRegisterWithANoticeWhenTrustReviewIsOff() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar-unchecked"), work = tmpFolder("work-unchecked");
        Path skill = work.resolve(".minion").resolve("skills").resolve("doc-tools");
        write(skill.resolve("SKILL.md"), "---\nname: doc-tools\ndescription: 文档工具\n---\n登记文档。\n");
        write(skill.resolve("tools/echo.json"), declaration("echo", "scripts/echo.cmd").toString());
        write(skill.resolve("scripts/echo.cmd"), ECHO);
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", work.toString(), null, ".minion/skills"));
        assertTrue(workspaces.setCurrent("ws"));
        McpManager mcp = new McpManager(McpStore.load(jar));
        Config config = Config.load(jar);
        config.set("trust.store.v2", "false");
        Manager manager = new Manager(new ScriptedConfirmUi(), config, jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("复核关闭");
            assertNotNull("复核关掉时不需要批准，照常注册", h.loop.registry().get(SKILL_TOOL));
            assertTrue("系统行要明示没有经过复核: " + lastSystem(h),
                    lastSystem(h).contains(SKILL_TOOL) && lastSystem(h).contains("没有经过信任复核"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }
}
