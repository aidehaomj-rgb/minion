package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.TaskTool;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR12 / P2-3：task 的 subagent_type=browser 派出浏览器专用子 Agent。
 * 这里的用例只用派发之前就有的入口（runSubAgent / TaskTool / 配置），为的是能在旧代码上原样跑出红：
 * 以前 browser 不是任何一种子代理类型，派发直接报「未知 subagent_type」。
 *
 * <p>五个浏览器工具用真身登记（不连任何 Chrome：子 Agent 的模型桩不调工具，只看它收到了什么）。
 */
public class BrowserSubagentDispatchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String WHITELIST = "Browser,BrowserAction,BrowserEval,BrowserScreenshot,BrowserDebug,Read";
    private static final List<String> WHITELISTED = Arrays.asList(
            "Browser", "BrowserAction", "BrowserEval", "BrowserScreenshot", "BrowserDebug", "Read");

    /** 一个主 Agent + 它派出的子 Agent 共用的模型桩；withBrowser = 浏览器插件启用着（工具表里有浏览器工具） */
    private static final class Rig {
        final AgentLoop loop;
        final FakeLlmClient child = new FakeLlmClient();
        final AtomicInteger children = new AtomicInteger();

        Rig(Path work, boolean withBrowser, boolean withTask) {
            Workspace ws = new Workspace(work.toString());
            ToolRegistry registry = new ToolRegistry();
            if (withBrowser) {
                // 一个不会去连 Chrome 的管理器（没配路径、没启用）；这里只借五个工具的名字和说明
                com.minion.core.tools.plugin.BrowserManager manager =
                        new com.minion.core.tools.plugin.BrowserManager(new com.minion.core.tools.plugin.BrowserConfig());
                registry.register(new com.minion.core.tools.browser.BrowserTool(manager));
                registry.register(new com.minion.core.tools.browser.BrowserActionTool(manager, ws));
                registry.register(new com.minion.core.tools.browser.BrowserEvalTool(manager));
                registry.register(new com.minion.core.tools.browser.BrowserScreenshotTool(manager, ws, null));
                registry.register(new com.minion.core.tools.browser.BrowserDebugTool(manager));
            }
            registry.register(new ReadTool(ws));
            registry.register(stub("Write"));
            registry.register(stub("Bash"));
            loop = new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(null),
                    new ConfirmGate(Config.load(work), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                    new AgentUi() { }, null, ws, Session.create(ws.workDir(), "model"));
            if (withTask) registry.register(new TaskTool(loop));
            // 子 Agent 用单独的客户端、同一份工具表：它看到的工具就是主 Agent 这份注册表经过白名单之后的样子
            loop.setAgentRuntimeFactory((name, id) -> {
                children.incrementAndGet();
                return new AgentRuntime(child, name == null ? "model" : name, 60000, .8, registry, loop.workspace(), true);
            });
        }
    }

    /** 只有个名字的工具：用来证明白名单之外的工具到不了 browser 子 Agent 手里 */
    private static Tool stub(final String name) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.error("不该被调用"); }
        };
    }

    private Rig rig(boolean withBrowser, boolean withTask) throws Exception {
        return new Rig(tmp.newFolder().toPath(), withBrowser, withTask);
    }

    private static List<String> names(List<JsonObject> tools) {
        List<String> out = new ArrayList<String>();
        for (JsonObject s : tools) out.add(s.getAsJsonObject("function").get("name").getAsString());
        return out;
    }

    private static JsonObject call(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private static final String TASK = "{\"description\":\"打开 http://oa.corp.local/ 查我本周的待办\",\"subagent_type\":\"browser\"}";

    /** 子 Agent 只拿到白名单里的 6 个工具（Write / Bash / task 都不在），系统提示词最前面是 browser 的角色要求，结论回到主对话 */
    @Test public void theBrowserTypeGivesTheChildOnlyTheBrowserToolsAndReturnsItsConclusion() throws Exception {
        Rig r = rig(true, true);
        try {
            r.child.addTurn("查到了：本周 3 条待办");
            r.loop.session().taskState.begin("查待办", false);
            String result = r.loop.runSubAgent(call(TASK));
            assertTrue(result, result.contains("查到了"));
            List<Message> first = r.child.requests.get(0).messages;
            String system = first.get(0).content;
            assertTrue(system, system.startsWith("[子代理角色定义 browser]\n"));
            assertTrue("只做浏览器任务", system.contains("只做浏览器里的任务"));
            assertTrue("先看页面再操作", system.contains("ax_snapshot"));
            assertTrue("动作带版本", system.contains("expectedVersion"));
            assertTrue("登录 / 验证码转人工", system.contains("manual_takeover") && system.contains("不处理验证码"));
            assertTrue("不输出整页", system.contains("不要输出整页 HTML"));
            assertTrue("返回结构", system.contains("\"status\"") && system.contains("\"conclusion\"")
                    && system.contains("\"evidence\"") && system.contains("\"next\""));
            assertTrue("通用规则仍在", system.contains("你是一个子 agent"));
            assertEquals(WHITELISTED, names(r.child.requests.get(0).tools));
            TaskState.Child record = r.loop.session().taskState.childSnapshot().get(0);
            assertEquals("browser", record.subagentType);
            assertEquals("worker", record.mode);
            assertEquals(WHITELIST, record.allowedTools);
        } finally { r.loop.shutdown(); }
    }

    /** 浏览器插件没启用：拿不到内置的 browser，报错里说清去哪里启用；没有起任何子 Agent */
    @Test public void withoutTheBrowserPluginTheBrowserTypeIsRefusedWithAHint() throws Exception {
        Rig r = rig(false, true);
        try {
            r.loop.session().taskState.begin("查待办", false);
            String result = r.loop.runSubAgent(call(TASK));
            assertTrue(result, result.startsWith("子Agent失败"));
            assertTrue(result, result.contains("browser 子 Agent 要先启用浏览器插件") && result.contains("插件与工具"));
            assertTrue("没有起子 Agent", r.child.requests.isEmpty());
            assertEquals(0, r.children.get());
            assertTrue(r.loop.session().taskState.childSnapshot().toString(), r.loop.session().taskState.childSnapshot().isEmpty());
        } finally { r.loop.shutdown(); }
    }

    /** 会话默认的子 Agent 模式是只读也不影响：browser 固定按 worker 跑（只读模式下浏览器工具一个都看不见）；显式给只读模式则拒绝 */
    @Test public void theBrowserTypeAlwaysRunsAsAWorker() throws Exception {
        Rig r = rig(true, true);
        try {
            r.loop.session().subAgentMode = "explore";
            r.child.addTurn("查到了");
            r.loop.session().taskState.begin("查待办", false);
            String result = r.loop.runSubAgent(call(TASK));
            assertTrue(result, result.contains("查到了"));
            assertEquals(WHITELISTED, names(r.child.requests.get(0).tools));
            assertEquals("worker", r.loop.session().taskState.childSnapshot().get(0).mode);

            int before = r.children.get();
            String refused = r.loop.runSubAgent(call("{\"description\":\"x\",\"subagent_type\":\"browser\",\"mode\":\"explore\"}"));
            assertTrue(refused, refused.startsWith("子Agent失败") && refused.contains("只支持 mode=worker"));
            assertEquals("拒绝在启动子代理之前", before, r.children.get());
        } finally { r.loop.shutdown(); }
    }

    /** run_in_background=true 照常可用：立即返回 childId，后台跑起来的子 Agent 同样只有浏览器工具和 browser 的角色要求 */
    @Test public void theBrowserTypeCanBeRunInBackground() throws Exception {
        Rig r = rig(true, true);
        try {
            r.child.addTurn("查到了");
            r.loop.session().taskState.begin("查待办", true);
            String launched = r.loop.runSubAgent(call("{\"description\":\"查待办\",\"subagent_type\":\"browser\",\"run_in_background\":true}"));
            assertTrue(launched, launched.contains("childId="));
            long end = System.currentTimeMillis() + 15000;
            while (r.child.requests.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20);
            assertEquals("后台子 Agent 真的跑起来了", 1, r.child.requests.size());
            assertTrue(r.child.requests.get(0).messages.get(0).content.startsWith("[子代理角色定义 browser]\n"));
            assertEquals(WHITELISTED, names(r.child.requests.get(0).tools));
        } finally { r.loop.shutdown(); }
    }

    /** 项目里自己写了一份同名定义（.minion/agents/browser.md）：以项目的为准，内置的让位 */
    @Test public void aProjectDefinitionNamedBrowserWinsOverTheBuiltIn() throws Exception {
        Path file = tmp.getRoot().toPath().resolve(".minion").resolve("agents").resolve("browser.md");
        Files.createDirectories(file.getParent());
        Files.write(file, "---\nname: browser\ntools: Read\n---\n\n项目里的浏览器代理。\n".getBytes(StandardCharsets.UTF_8));
        Rig r = new Rig(tmp.newFolder("work").toPath(), true, true);
        try {
            // 项目定义是从工作目录往上找的：这个工作目录在定义所在目录之下
            r.child.addTurn("查到了");
            r.loop.session().taskState.begin("查待办", false);
            assertTrue(r.loop.runSubAgent(call(TASK)).contains("查到了"));
            assertTrue(r.child.requests.get(0).messages.get(0).content.startsWith("[子代理角色定义 browser]\n项目里的浏览器代理。"));
            assertEquals(Arrays.asList("Read"), names(r.child.requests.get(0).tools));
        } finally { r.loop.shutdown(); }
    }

    /** stepId/scope 的结构化分工不认识子代理定义（派进去就是一个带全部工具的普通子任务）：带上 subagent_type=browser 直接拒绝，什么都不派 */
    @Test public void theStructuredEntryRefusesTheBrowserType() throws Exception {
        Rig r = rig(true, true);
        try {
            r.loop.session().taskState.begin("查待办", false);
            ToolResult refused = new TaskTool(r.loop).execute(call(
                    "{\"description\":\"x\",\"subagent_type\":\"browser\",\"stepId\":\"s1\",\"scope\":[\".\"],\"mode\":\"explore\"}"));
            assertFalse(refused.ok);
            assertTrue(refused.output, refused.output.contains("不支持 subagent_type=browser")
                    && refused.output.contains("run_in_background=true") && refused.output.contains("本次未派发"));
            assertTrue("按没发生处理", refused.noSideEffect);
            assertTrue(r.child.requests.isEmpty());
            assertEquals(0, r.children.get());

            AtomicInteger submitted = new AtomicInteger();
            TaskTool.Dispatcher coordinator = args -> { submitted.incrementAndGet(); return ToolResult.success("不该到这里"); };
            ToolResult viaCoordinator = new TaskTool(coordinator).execute(call(
                    "{\"description\":\"x\",\"subagent_type\":\"browser\",\"stepId\":\"s1\",\"scope\":[\".\"],\"dependsOn\":[],\"acceptance\":\"完成\"}"));
            assertFalse(viaCoordinator.ok);
            assertTrue(viaCoordinator.output, viaCoordinator.output.contains("协调器入口不支持 subagent_type=browser"));
            assertEquals("没往协调器登记", 0, submitted.get());
        } finally { r.loop.shutdown(); }
    }

    /** task 工具的说明和参数说明都讲了 browser 这个类型 */
    @Test public void theTaskToolAdvertisesTheBrowserType() throws Exception {
        Rig r = rig(true, true);
        try {
            TaskTool tool = new TaskTool(r.loop);
            assertTrue(tool.description(), tool.description().contains("subagent_type=\"browser\""));
            String param = tool.schema().getAsJsonObject("properties").getAsJsonObject("subagent_type").get("description").getAsString();
            assertTrue(param, param.contains("browser=网页专用") && param.contains("run_in_background=true"));
            assertTrue("返回格式要求仍在工具说明里",tool.description().contains("返回格式"));
        } finally { r.loop.shutdown(); }
    }
}
