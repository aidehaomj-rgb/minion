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
    /** 插件技能的说明：出现在发给模型的请求里，停用插件后的下一轮起不再出现 */
    private static final String SKILL_DESCRIPTION = "插件内置技能的说明文字";
    private static final String PARAMETERS = "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}";
    /** 脚本每跑一次往上一级的 ran.log 追加一行，并输出约定的 JSON 回执（.cmd 里只放 ASCII：cmd 按 GBK 读批处理） */
    private static final String STAMP = "@echo off\r\necho ran>> \"%MINION_PLUGIN_DIR%\\..\\ran.log\"\r\n"
            + "echo {\"ok\":true,\"output\":\"stamp done\"}\r\n";
    private static final String ECHO = "@echo off\r\necho ran>> \"%MINION_PLUGIN_DIR%\\ran.log\"\r\n"
            + "echo {\"ok\":true,\"output\":\"skill tool done\"}\r\n";

    /** 确认桩：工具调用的确认一律放行并记下正文；可执行能力的审批按各自的开关走 */
    private static final class ScriptedConfirmUi implements ConfirmUi {
        volatile Decision pluginDecision = Decision.REJECT, skillDecision = Decision.REJECT;
        /** 可执行能力批准弹窗弹出来之后、给出决定之前跑的一段（模拟“弹窗期间磁盘上的内容被改了”） */
        volatile Runnable beforeApprovalDecision;
        final List<String> asked = Collections.synchronizedList(new ArrayList<String>());
        @Override public Decision ask(String message) {
            asked.add(message);
            Runnable hook = beforeApprovalDecision;
            if (message.startsWith("插件可执行能力批准")) {
                if (hook != null) hook.run();
                return pluginDecision;
            }
            if (message.startsWith("技能可执行能力批准")) {
                if (hook != null) hook.run();
                return skillDecision;
            }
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
        write(plugin.resolve("skills/x/SKILL.md"), "---\nname: x\ndescription: " + SKILL_DESCRIPTION + "\n---\n插件技能正文\n");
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

    /** 建工作区并登记（登记时技能目录要已经存在），返回 <工作区>/.minion/skills/<skillDir> */
    private Path skillWorkspace(WorkspaceManager workspaces, String work, String skillDir) throws Exception {
        Path workDir = tmpFolder(work);
        Path skill = Files.createDirectories(workDir.resolve(".minion").resolve("skills").resolve(skillDir));
        assertTrue(workspaces.add("ws", workDir.toString(), null, ".minion/skills"));
        assertTrue(workspaces.setCurrent("ws"));
        return skill;
    }

    /**
     * 审计 P1 #14：脚本目录变得核对不了（多出字节码缓存）的声明拿不到指纹，不能再进批准清单。
     * 以前 registerSkillToolsToAllSessions 直接 trust.isTrusted(d.spec())、批准时直接 store.approve(a.spec)，
     * 遇到 null 都是空指针。声明每次都从磁盘重新解析，解析阶段就核对不了的进不了清单并说明原因；
     * 解析之后才变成核对不了的那几毫秒窗口由判空兜住。
     */
    @Test public void aSkillToolWhoseDirectoryTurnedUnverifiableIsSkippedWithAReason() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar-unverifiable");
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        Path skill = skillWorkspace(workspaces, "work-unverifiable", "doc-tools");
        write(skill.resolve("SKILL.md"), "---\nname: doc-tools\ndescription: 文档工具\n---\n登记文档。\n");
        write(skill.resolve("tools/a.json"), declaration("a", "scripts/a/a.cmd").toString());
        write(skill.resolve("tools/b.json"), declaration("b", "scripts/b/b.cmd").toString());
        write(skill.resolve("scripts/a/a.cmd"), ECHO);
        write(skill.resolve("scripts/b/b.cmd"), ECHO);
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        confirmUi.skillDecision = Decision.APPROVE;
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("核对不了");
            manager.activateSession(h);
            // b 的脚本目录里多出字节码缓存：核对不了了
            Files.createDirectories(skill.resolve("scripts").resolve("b").resolve("__pycache__"));
            String asking = manager.pluginCommand(new String[]{"/plugin", "approve", "skill:doc-tools"});
            assertTrue(asking, asking.contains("技能 doc-tools 有 1 项脚本工具等待批准"));
            assertTrue(asking, asking.contains("tools/b.json 已跳过") && asking.contains("字节码缓存"));
            assertTrue("能核对的那一个批准后进会话", await(30_000, () -> h.loop.registry().get("skill_doc_tools_a") != null));
            assertNull("核对不了的那个不注册", h.loop.registry().get("skill_doc_tools_b"));
            assertTrue(await(15_000, () -> lastSystem(h).startsWith("已批准技能 doc-tools 的 1 项")));

            // a 也核对不了了：补注册照常走完，不抛异常，新会话照常可用
            Files.createDirectories(skill.resolve("scripts").resolve("a").resolve("__pycache__"));
            manager.toolAssembler.registerSkillToolsToAllSessions("doc-tools");
            SessionHandle late = manager.createSession("之后新建的会话");
            assertTrue("新建的会话照常可用", late.isLoaded());
            assertNull(late.loop.registry().get("skill_doc_tools_a"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    /** WP15：声明的必填环境变量在宿主里没有值的技能脚本工具——批准清单里不出现、不注册，并点名缺的是哪个变量（只有名字） */
    @Test public void aSkillToolWhoseRequiredVariableIsMissingIsSkippedAndNamed() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar-missing-env");
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        Path skill = skillWorkspace(workspaces, "work-missing-env", "doc-tools");
        write(skill.resolve("SKILL.md"), "---\nname: doc-tools\ndescription: 文档工具\n---\n登记文档。\n");
        JsonObject fine = declaration("a", "scripts/a/a.cmd");
        fine.add("env", com.google.gson.JsonParser.parseString("{\"PATH\":\"required\"}"));
        JsonObject broken = declaration("b", "scripts/b/b.cmd");
        broken.add("env", com.google.gson.JsonParser.parseString("{\"PATH\":\"required\",\"WP15_TEST_MISSING_VARIABLE\":\"required\"}"));
        write(skill.resolve("tools/a.json"), fine.toString());
        write(skill.resolve("tools/b.json"), broken.toString());
        write(skill.resolve("scripts/a/a.cmd"), ECHO);
        write(skill.resolve("scripts/b/b.cmd"), ECHO);
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        confirmUi.skillDecision = Decision.APPROVE;
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("缺环境变量");
            manager.activateSession(h);
            String asking = manager.pluginCommand(new String[]{"/plugin", "approve", "skill:doc-tools"});
            assertTrue(asking, asking.contains("技能 doc-tools 有 1 项脚本工具等待批准"));
            assertTrue(asking, asking.contains("skill_doc_tools_b 已跳过：声明的必填环境变量 WP15_TEST_MISSING_VARIABLE 在宿主环境里没有值"));
            assertTrue("批准材料里写着要读哪个变量（只有名字）", asking.contains("从宿主环境读取（值不显示）: PATH（必填）"));
            assertTrue("能跑的那一个批准后进会话", await(30_000, () -> h.loop.registry().get("skill_doc_tools_a") != null));
            assertNull("缺必填变量的那个不注册", h.loop.registry().get("skill_doc_tools_b"));
            String listing = manager.toolAssembler.skillToolsListing();
            assertTrue(listing, listing.contains("skill_doc_tools_b 已跳过") && listing.contains("WP15_TEST_MISSING_VARIABLE"));
            assertFalse("跳过的那个不出现在工具清单里", listing.contains("skill_doc_tools_b —"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    /** WP15：退出键 plugins.scriptTools.fullHostEnv 在界面这条装配路径上生效（出厂 false；无界面那边见 HeadlessPluginsTest） */
    @Test public void theEnvironmentEscapeHatchReachesTheSessionRunner() throws Exception {
        Path on = tmpFolder("jar-full-env");
        write(on.resolve("config.properties"), "plugins.scriptTools.fullHostEnv=true\n");
        WorkspaceManager workspaces = WorkspaceManager.load(on);
        McpManager mcp = new McpManager(McpStore.load(on));
        Manager manager = new Manager(new ScriptedConfirmUi(), Config.load(on), on, workspaces, mcp);
        try {
            assertTrue("写了 true 才退回 WP15 之前的做法", manager.toolAssembler.scriptRunner().inheritsFullHostEnv());
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
        Path plain = tmpFolder("jar-default-env");
        WorkspaceManager plainSpaces = WorkspaceManager.load(plain);
        McpManager plainMcp = new McpManager(McpStore.load(plain));
        Manager fresh = new Manager(new ScriptedConfirmUi(), Config.load(plain), plain, plainSpaces, plainMcp);
        try {
            assertFalse("出厂不继承宿主的全部环境", fresh.toolAssembler.scriptRunner().inheritsFullHostEnv());
        } finally {
            fresh.shutdown();
            plainMcp.shutdown();
        }
    }

    /** 审计 P1 #14：一个技能最多声明 16 个脚本工具（与插件同口径），第 17 个起不注册并说明 */
    @Test public void aSkillMayDeclareAtMostSixteenScriptTools() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar-cap");
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        Path skill = skillWorkspace(workspaces, "work-cap", "many-tools");
        write(skill.resolve("SKILL.md"), "---\nname: many-tools\ndescription: 很多工具\n---\n登记文档。\n");
        write(skill.resolve("scripts/echo.cmd"), ECHO);
        for (int i = 0; i <= 16; i++)
            write(skill.resolve("tools/t" + i + ".json"), declaration("t" + i, "scripts/echo.cmd").toString());
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        confirmUi.skillDecision = Decision.APPROVE;
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("上限");
            manager.activateSession(h);
            String asking = manager.pluginCommand(new String[]{"/plugin", "approve", "skill:many-tools"});
            assertTrue(asking, asking.contains("技能 many-tools 有 16 项脚本工具等待批准"));
            assertTrue(await(30_000, () -> h.loop.registry().get("skill_many_tools_t15") != null));
            int registered = 0;
            for (com.minion.core.tools.Tool tool : h.loop.registry().all())
                if (tool.name().startsWith("skill_many_tools_t")) registered++;
            assertEquals("前 16 个注册", 16, registered);
            assertNull("排在第 17 个的（按文件名序是 t9）不注册", h.loop.registry().get("skill_many_tools_t9"));
            assertNotNull(h.loop.registry().get("skill_many_tools_t16"));
            String listed = manager.pluginCommand(new String[]{"/plugin", "list"});
            assertTrue(listed, listed.contains("一个技能最多声明 16 个脚本工具"));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    /** 审计 P1 #14：技能的脚本工具与已有工具重名时不注册，不能把同名的非脚本工具盖掉 */
    @Test public void aSkillToolNeverReplacesAnExistingNonScriptTool() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar-clash");
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        Path skill = skillWorkspace(workspaces, "work-clash", "doc-tools");
        write(skill.resolve("SKILL.md"), "---\nname: doc-tools\ndescription: 文档工具\n---\n登记文档。\n");
        write(skill.resolve("tools/echo.json"), declaration("echo", "scripts/echo.cmd").toString());
        write(skill.resolve("scripts/echo.cmd"), ECHO);
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        confirmUi.skillDecision = Decision.APPROVE;
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("重名");
            manager.activateSession(h);
            manager.pluginCommand(new String[]{"/plugin", "approve", "skill:doc-tools"});
            assertTrue(await(30_000, () -> h.loop.registry().get(SKILL_TOOL) != null));
            com.minion.core.tools.Tool standIn = new com.minion.core.tools.Tool() {
                @Override public String name() { return SKILL_TOOL; }
                @Override public String description() { return "同名的外部工具"; }
                @Override public JsonObject schema() { return new JsonObject(); }
                @Override public com.minion.core.tools.ToolResult execute(JsonObject args) {
                    return com.minion.core.tools.ToolResult.success("原工具");
                }
            };
            h.loop.registry().remove(SKILL_TOOL);
            h.loop.registry().register(standIn);
            manager.toolAssembler.registerSkillScriptTools(h);   // 建会话时走的就是它
            assertSame("同名的非脚本工具不能被盖掉", standIn, h.loop.registry().get(SKILL_TOOL));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    /** 审计 P1 #12：弹确认期间脚本被改过——落盘的只认列清单时的那一份指纹，改过的内容不会被批准；改回去后照常 */
    @Test public void approvalDoesNotCoverChangesMadeWhileThePromptIsOpen() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar-changed");
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        Path skill = skillWorkspace(workspaces, "work-changed", "doc-tools");
        write(skill.resolve("SKILL.md"), "---\nname: doc-tools\ndescription: 文档工具\n---\n登记文档。\n");
        write(skill.resolve("tools/echo.json"), declaration("echo", "scripts/echo.cmd").toString());
        write(skill.resolve("scripts/echo.cmd"), ECHO);
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        confirmUi.skillDecision = Decision.APPROVE;
        confirmUi.beforeApprovalDecision = () -> {
            try { write(skill.resolve("scripts/echo.cmd"), ECHO.replace("skill tool done", "swapped")); }
            catch (Exception e) { throw new RuntimeException(e); }
        };
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("弹窗期间被改");
            manager.activateSession(h);
            manager.pluginCommand(new String[]{"/plugin", "approve", "skill:doc-tools"});
            assertTrue(await(15_000, () -> lastSystem(h).contains("列出来之后内容变了")));
            assertNull("改过的内容没有被批准", h.loop.registry().get(SKILL_TOOL));

            // 改回原样后重新批准：照常
            confirmUi.beforeApprovalDecision = null;
            write(skill.resolve("scripts/echo.cmd"), ECHO);
            manager.pluginCommand(new String[]{"/plugin", "approve", "skill:doc-tools"});
            assertTrue(await(30_000, () -> h.loop.registry().get(SKILL_TOOL) != null));
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }

    private static boolean hasSkill(SessionHandle h, String name) {
        for (Skill s : h.loop.allSkills()) if (s.name.equalsIgnoreCase(name)) return true;
        return false;
    }

    /** 第 from 次请求之后的那些请求 */
    private static List<FakeLlmClient.RequestRecord> requestsSince(List<FakeLlmClient.RequestRecord> all, int from) {
        return new ArrayList<FakeLlmClient.RequestRecord>(all.subList(from, all.size()));
    }

    private static boolean anyTool(List<FakeLlmClient.RequestRecord> requests, String tool) {
        for (FakeLlmClient.RequestRecord r : requests)
            for (com.google.gson.JsonObject schema : r.tools)
                if (schema.has("function") && tool.equals(schema.getAsJsonObject("function").get("name").getAsString())) return true;
        return false;
    }

    /** 跑一轮：模型先按脚本里的安排回一段工具调用，再收尾；返回这一轮里发给模型的请求 */
    private List<FakeLlmClient.RequestRecord> turn(Manager manager, SessionHandle h, String prompt,
            String callId, String arguments) throws Exception {
        manager.llm.addTurnWithTools(Collections.singletonList(call(callId, TOOL, arguments)), null);
        manager.llm.addTurn("做完了。" + AgentLoop.TASK_COMPLETE_MARKER);
        int before = manager.llm.requests.size();
        manager.dispatchCommand(h, prompt);
        assertTrue("这一轮要跑完", await(120_000, () -> manager.llm.requests.size() > before && !h.running));
        return requestsSince(manager.llm.requests, before);
    }

    /**
     * W8 验收：同一个活跃会话里，第 1 轮用得上插件的技能与脚本工具；停用插件后第 2 轮立即不再注入
     * （脚本工具当场摘掉，技能与说明在下一轮开始前换掉），不用新建会话；重新启用后第 3 轮又回来。
     */
    @Test public void disablingAPluginTakesEffectOnTheNextTurnOfTheSameSession() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑",
                System.getProperty("os.name", "").toLowerCase().contains("win"));
        Path jar = tmpFolder("jar-hot"), work = tmpFolder("work-hot");
        Path pluginRuns = installPlugin(jar);
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("ws"));
        McpManager mcp = new McpManager(McpStore.load(jar));
        ScriptedConfirmUi confirmUi = new ScriptedConfirmUi();
        confirmUi.pluginDecision = Decision.APPROVE;
        Manager manager = new Manager(confirmUi, Config.load(jar), jar, workspaces, mcp);
        try {
            SessionHandle h = manager.createSession("热生效验收");
            manager.activateSession(h);
            manager.pluginCommand(new String[]{"/plugin", "approve", "demo"});
            assertTrue(await(30_000, () -> h.loop.registry().get(TOOL) != null));
            assertTrue("插件启用着：会话里有它的技能", hasSkill(h, "x"));

            // 第 1 轮：技能说明进了请求，脚本工具调得动
            List<FakeLlmClient.RequestRecord> first = turn(manager, h, "第一轮", "t1", "{\"name\":\"x\"}");
            assertEquals(1, lines(pluginRuns));
            assertTrue(anyMessage(first, "stamp done"));
            assertTrue("第 1 轮：系统提示里有插件的技能说明", h.loop.buildSystemPrompt().contains(SKILL_DESCRIPTION));
            assertTrue(anyTool(first, TOOL));

            // 停用：同一个会话，不新建。脚本工具当场摘掉；技能要等下一轮开始前才换
            String disabled = manager.pluginCommand(new String[]{"/plugin", "disable", "demo"});
            assertTrue(disabled, disabled.startsWith("已停用 demo") && disabled.contains("已重载"));
            assertNull("脚本工具当场从会话里摘掉", h.loop.registry().get(TOOL));
            assertEquals("这一轮还没开始：技能说明还在", true, hasSkill(h, "x"));
            assertTrue(h.loop.buildSystemPrompt().contains(SKILL_DESCRIPTION));

            // 第 2 轮：开始前换掉——技能说明与工具都不再给模型；模型再点这个工具，脚本不会跑
            List<FakeLlmClient.RequestRecord> second = turn(manager, h, "第二轮", "t2", "{\"name\":\"y\"}");
            assertFalse("下一轮开始前技能已换掉", hasSkill(h, "x"));
            assertFalse("第 2 轮：系统提示里没有插件的技能说明", h.loop.buildSystemPrompt().contains(SKILL_DESCRIPTION));
            assertFalse("第 2 轮的工具表里没有它", anyTool(second, TOOL));
            assertEquals("脚本没有再跑", 1, lines(pluginRuns));

            // 重新启用：第 3 轮又回来了（脚本没变，批准继续有效）
            String enabled = manager.pluginCommand(new String[]{"/plugin", "enable", "demo"});
            assertTrue(enabled, enabled.startsWith("已启用 demo") && enabled.contains("已重载"));
            assertNotNull(h.loop.registry().get(TOOL));
            List<FakeLlmClient.RequestRecord> third = turn(manager, h, "第三轮", "t3", "{\"name\":\"z\"}");
            assertTrue("启用后下一轮起技能又有了", hasSkill(h, "x"));
            assertTrue(h.loop.buildSystemPrompt().contains(SKILL_DESCRIPTION));
            assertEquals("脚本又能跑了", 2, lines(pluginRuns));

            SessionHandle late = manager.createSession("启用后新建的会话");
            assertTrue("新会话照常拿到", hasSkill(late, "x") && late.loop.registry().get(TOOL) != null);
        } finally {
            manager.shutdown();
            mcp.shutdown();
        }
    }
}
