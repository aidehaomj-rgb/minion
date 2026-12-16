package com.minion.core.agent;

import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.TaskTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR12 / P2-3：内置 browser 子代理的定义本身，以及主 Agent 的「派 browser 子 Agent」规则什么时候生效。
 *
 * <p>这里的用例用到 BR12 新加的接口（{@code AgentDefinitions.browser()}、{@code AgentLoop.dispatchesBrowserSubagents()}、
 * {@code browser.subagent.auto}），在旧代码上编译不过——旧代码上的红由 {@link BrowserSubagentDispatchTest}（只用旧入口）和 A/B 开关来证。
 */
public class BrowserSubagentDefinitionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 主 Agent 和子 Agent 各一个模型桩；withBrowser = 浏览器插件启用着，withTask = 工具表里有 task 工具；configDir 里有 config.properties */
    private static final class Rig {
        final FakeLlmClient parent = new FakeLlmClient();
        final FakeLlmClient child = new FakeLlmClient();
        final AgentLoop loop;

        Rig(Path work, Path configDir, boolean withBrowser, boolean withTask) throws IOException {
            Workspace ws = new Workspace(work.toString());
            ToolRegistry registry = new ToolRegistry();
            if (withBrowser) {
                // 不会去连 Chrome 的管理器（没配路径、没启用）；这里只借五个工具的名字
                com.minion.core.tools.plugin.BrowserManager manager =
                        new com.minion.core.tools.plugin.BrowserManager(new com.minion.core.tools.plugin.BrowserConfig());
                registry.register(new com.minion.core.tools.browser.BrowserTool(manager));
                registry.register(new com.minion.core.tools.browser.BrowserActionTool(manager, ws));
                registry.register(new com.minion.core.tools.browser.BrowserEvalTool(manager));
                registry.register(new com.minion.core.tools.browser.BrowserScreenshotTool(manager, ws, null));
                registry.register(new com.minion.core.tools.browser.BrowserDebugTool(manager));
            }
            registry.register(new ReadTool(ws));
            loop = new AgentLoop(parent, registry, new SystemPromptBuilder(null),
                    new ConfirmGate(Config.load(configDir), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                    new AgentUi() { }, null, ws, Session.create(ws.workDir(), "model"));
            if (withTask) registry.register(new TaskTool(loop));
            loop.setAgentRuntimeFactory((name, id) ->
                    new AgentRuntime(child, name == null ? "model" : name, 60000, .8, registry, loop.workspace(), true));
        }
    }

    private Rig rig(boolean withBrowser, boolean withTask) throws IOException {
        return new Rig(tmp.newFolder().toPath(), tmp.newFolder().toPath(), withBrowser, withTask);
    }

    private Config config(String properties) throws IOException {
        Path dir = tmp.newFolder().toPath();
        if (properties != null) Files.write(dir.resolve("config.properties"), properties.getBytes(StandardCharsets.UTF_8));
        return Config.load(dir);
    }

    /** 定义写在代码里，不在任何文件里：名字、白名单、来源、模型层级都对，提示词的要点齐 */
    @Test public void theBuiltInDefinitionCarriesTheWhitelistAndLivesInNoFile() throws Exception {
        AgentDefinitions.Definition d = AgentDefinitions.browser();
        assertEquals(AgentDefinitions.BROWSER_TYPE, d.name);
        assertEquals("Browser,BrowserAction,BrowserEval,BrowserScreenshot,BrowserDebug,Read", d.tools);
        assertEquals(AgentDefinitions.BROWSER_TOOLS, d.tools);
        assertEquals(AgentDefinitions.SOURCE_BUILTIN, d.source);
        assertNull("没有对应的文件", d.path);
        assertEquals("模型层级不写 = 跟主模型", "", d.modelTier);
        assertEquals("", d.model);
        assertFalse(d.description.isEmpty());
        for (String point : new String[]{"只做浏览器里的任务", "不写工作区文件", "ax_snapshot", "expectedVersion", "manual_takeover",
                "不处理验证码", "不要输出整页 HTML", "userConfirmed", "\"status\"", "\"conclusion\"", "\"evidence\"", "\"next\"",
                "没做成的如实写"})
            assertTrue("提示词要点：" + point, d.systemPrompt.contains(point));
        assertTrue("提示词有上限意识（和文件定义同一个上限）",
                d.systemPrompt.length() <= AgentDefinitions.MAX_SYSTEM_PROMPT_CHARS);
        assertTrue("项目的定义清单里没有它", AgentDefinitions.loadAll(tmp.getRoot().toString()).isEmpty());
    }

    /** 内网浏览器方案 BR15：提示词里要说清站点档案——动手之前先看 status / ax_snapshot 里的 site、按它的备注和路径走、不要点的字样要确认、怎么存 */
    @Test public void thePromptTellsTheChildAboutSiteProfiles() {
        String prompt = AgentDefinitions.browser().systemPrompt;
        for (String point : new String[]{"站点档案", "site_list", "site_get", "site_save", "denyClickText", "paths", "selectors", "userConfirmed"})
            assertTrue("提示词要点：" + point, prompt.contains(point));
        assertTrue("提示词有上限意识（和文件定义同一个上限）", prompt.length() <= AgentDefinitions.MAX_SYSTEM_PROMPT_CHARS);
    }

    /** 内网浏览器方案 BR16：提示词里要说清流程——先 flow_list 看有没有存过的、flow_run 一步失败就停不要从头盲跑、存要用户在确认卡上同意 */
    @Test public void thePromptTellsTheChildAboutFlows() {
        String prompt = AgentDefinitions.browser().systemPrompt;
        for (String point : new String[]{"流程", "flow_list", "flow_get", "flow_run", "flow_save", "inputs", "${site.", "pageVersion", "不要从头盲跑", "userConfirmed"})
            assertTrue("提示词要点：" + point, prompt.contains(point));
        assertTrue("提示词有上限意识（和文件定义同一个上限）", prompt.length() <= AgentDefinitions.MAX_SYSTEM_PROMPT_CHARS);
    }

    /** 规则要同时满足三件事：开关开着、工具表里有浏览器工具、工具表里有 task 工具；停用插件后规则自己消失 */
    @Test public void theDispatchRuleNeedsTheSwitchTheBrowserToolsAndTheTaskTool() throws Exception {
        Rig on = rig(true, true);
        Rig noBrowser = rig(false, true);
        Rig noTask = rig(true, true);
        try {
            assertTrue(on.loop.dispatchesBrowserSubagents());
            assertTrue(on.loop.browserSubagentAvailable());
            assertFalse("浏览器插件没启用", noBrowser.loop.dispatchesBrowserSubagents());
            assertFalse(noBrowser.loop.browserSubagentAvailable());
            // 主 Agent 的注册表里 AgentLoop 自己会登记 task 工具；没有它的运行面（受限的工具表）派不出去，规则也不该出现
            noTask.loop.registry().remove("Task");
            assertFalse("没有 task 工具就派不出去", noTask.loop.dispatchesBrowserSubagents());
            assertTrue("拿得到 browser 这个类型（派发入口还在）", noTask.loop.browserSubagentAvailable());
            // 停用插件 = 工具表里拿不到浏览器工具：不用重建会话，规则就没有了
            on.loop.registry().remove("BrowserAction");
            assertFalse(on.loop.dispatchesBrowserSubagents());
            assertFalse(on.loop.browserSubagentAvailable());
        } finally { on.loop.shutdown(); noBrowser.loop.shutdown(); noTask.loop.shutdown(); }
    }

    /** 主 Agent 的系统提示词：规则生效时多出「浏览器任务」一段，而且每轮字节一样（不打提示缓存）；插件没启用 / 开关关着时没有这一段 */
    @Test public void theMainAgentGetsTheDispatchRuleOnlyWhileItApplies() throws Exception {
        Rig on = rig(true, true);
        Rig off = rig(false, true);
        Rig switchedOff = rig(true, true);
        try {
            RuntimeFeatureSettings.from(config("browser.subagent.auto=false\n")).apply(switchedOff.loop);
            for (Rig r : new Rig[]{on, off, switchedOff}) {
                r.parent.addTurn("查到了。" + AgentLoop.TASK_COMPLETE_MARKER);
                r.parent.addTurn("再看一次。" + AgentLoop.TASK_COMPLETE_MARKER);
                r.loop.runUserTurn("查待办");
                r.loop.runUserTurn("再看一次");
            }
            String system = on.parent.requests.get(0).messages.get(0).content;
            assertTrue(system, system.contains("=== 浏览器任务 ===") && system.contains("subagent_type=\"browser\"")
                    && system.contains("run_in_background=true") && system.contains("主对话只收它的结论"));
            assertEquals("同一次会话里每一轮的系统提示词字节一样", system, on.parent.requests.get(1).messages.get(0).content);
            assertEquals("接在稳定段后面", PromptTemplates.browserDispatchSection(),
                    system.substring(system.length() - PromptTemplates.browserDispatchSection().length()));
            assertFalse("插件没启用就没有这一段", off.parent.requests.get(0).messages.get(0).content.contains("浏览器任务"));
            assertFalse("开关关着就没有这一段", switchedOff.parent.requests.get(0).messages.get(0).content.contains("浏览器任务"));
            assertFalse(switchedOff.loop.dispatchesBrowserSubagents());
        } finally { on.loop.shutdown(); off.loop.shutdown(); switchedOff.loop.shutdown(); }
    }

    /** browser 子 Agent 自己的提示词里没有「派 browser 子 Agent」这一段（它没有 task 工具，不要再往下设） */
    @Test public void theBrowserChildItselfDoesNotGetTheDispatchRule() throws Exception {
        Rig r = rig(true, true);
        try {
            r.child.addTurn("查到了");
            r.loop.session().taskState.begin("查待办", false);
            assertTrue(r.loop.runSubAgent(JsonParser.parseString("{\"description\":\"查待办\",\"subagent_type\":\"browser\"}").getAsJsonObject())
                    .contains("查到了"));
            String system = r.child.requests.get(0).messages.get(0).content;
            assertTrue(system, system.startsWith("[子代理角色定义 browser]\n"));
            assertFalse("子 Agent 的提示词里没有派发规则", system.contains("浏览器任务"));
        } finally { r.loop.shutdown(); }
    }

    /** 开关的出厂值是开（方案 §5.2），从配置读到、写到会话上；写 false 就关 */
    @Test public void theSwitchIsOnByDefaultAndReachesTheSessionFromTheConfig() throws Exception {
        assertTrue(config(null).browserSubagentAuto());
        assertFalse(config("browser.subagent.auto=false\n").browserSubagentAuto());
        Rig fresh = rig(true, true), switchedOff = rig(true, true);
        try {
            assertTrue("会话的硬编码默认 = 出厂值", fresh.loop.browserSubagentAuto());
            RuntimeFeatureSettings.from(config(null)).apply(fresh.loop);
            assertTrue(fresh.loop.dispatchesBrowserSubagents());
            RuntimeFeatureSettings off = RuntimeFeatureSettings.from(config("browser.subagent.auto=false\n"));
            assertFalse(off.browserSubagentAuto);
            off.apply(switchedOff.loop);
            assertFalse(switchedOff.loop.browserSubagentAuto());
            assertFalse(switchedOff.loop.dispatchesBrowserSubagents());
            // 关的只是「自动派发」的提示：显式派发照样可以
            switchedOff.child.addTurn("查到了");
            switchedOff.loop.session().taskState.begin("查待办", false);
            assertTrue(switchedOff.loop.runSubAgent(JsonParser.parseString(
                    "{\"description\":\"查待办\",\"subagent_type\":\"browser\"}").getAsJsonObject()).contains("查到了"));
        } finally { fresh.loop.shutdown(); switchedOff.loop.shutdown(); }
    }
}
