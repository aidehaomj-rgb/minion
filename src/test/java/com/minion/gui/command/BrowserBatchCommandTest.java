package com.minion.gui.command;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserFlow;
import com.minion.core.tools.browser.BrowserFlowStore;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@code /batch} 这条命令本身（内网浏览器方案 BR17）：在 /help 和命令面板里；不带参数给用法（接了流程目录就列流程）；
 * 浏览器插件没启用时说清楚、不发送；启用时展开成一条指令走正常的发送路径，由主 Agent 调 BrowserBatch——
 * 开跑前的那张确认卡仍然留给用户，命令不替用户点。**只用 BR17 之前就有的入口**（登记的是替身工具）：这个类在旧代码上编译得过、跑起来是红的
 * （旧代码不认识 `/batch`）；真的 `BrowserBatch` 工具在 `com.minion.core.tools.browser` 的几个 `BrowserBatch*Test` 里。
 */
public class BrowserBatchCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private SessionHandle h;
    private CommandDispatcher dispatcher;
    private final List<Boolean> toThisSession = new ArrayList<Boolean>();
    private final List<String> bodies = new ArrayList<String>();

    @Before public void setUp() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        SessionController controller = new SessionController();
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), controller, null,
                new Workspace(tmp.getRoot().getPath()), s);
        h = new SessionHandle("sid123456789", "ws", s, loop, controller, "标题", false, llm);
        dispatcher = new CommandDispatcher().pluginPromptSender((handle, text) -> {
            toThisSession.add(handle == h);
            bodies.add(text);
        });
    }

    @After public void tearDown() { h.loop.shutdown(); }

    @Test public void batchIsACommandEvenWhenTheBrowserPluginIsOff() {
        for (String input : new String[] {"/batch", "/批量", "/batch status b-1", "/batch stop b-1"}) {
            String r = dispatcher.dispatch(h, input);
            assertNotNull(input, r);
            assertFalse(input + " → " + r, r.startsWith("未知命令"));
        }
        assertTrue("没有 BrowserBatch 工具（插件没启用）：不发送", bodies.isEmpty());
        assertTrue(dispatcher.dispatch(h, "/batch status b-1").contains("浏览器插件没有启用") && dispatcher.dispatch(h, "/batch x").contains("本次未发送"));
    }

    @Test public void withoutArgumentsItGivesTheUsage_andListsTheFlowsWhenAStoreIsWired() throws Exception {
        String bare = dispatcher.dispatch(h, "/batch");
        assertTrue(bare, bare.startsWith("用法: /batch"));
        for (String word : new String[] {"start", "status", "stop", "resume", "只跑没跑过的行", "危险点击默认不放行", "browser-batch/",
                "流程里的危险点击默认不放行", "所在的行按失败记", "没存过流程"})
            assertTrue(bare, bare.contains(word));
        assertTrue(bare, bare.contains("没有接流程目录"));
        BrowserFlowStore store = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"));
        BrowserFlow flow = BrowserFlow.of("oa-leave", "OA请假记录导出");
        BrowserFlow.Input month = new BrowserFlow.Input();
        month.name = "month";
        flow.inputs.add(month);
        flow.steps.add(new com.google.gson.JsonParser().parse("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}").getAsJsonObject());
        dispatcher.flowStore(() -> store);
        assertTrue("有目录、没流程", dispatcher.dispatch(h, "/batch").contains("还没有流程"));
        store.save(flow);
        String listed = dispatcher.dispatch(h, "/批量");
        assertTrue(listed, listed.contains("已有的流程：") && listed.contains("oa-leave  OA请假记录导出") && listed.contains("参数: month"));
    }

    @Test public void withThePluginOnItExpandsIntoOneInstructionForTheMainAgent() {
        // 这个类只用 BR17 之前就有的入口（旧代码上编译得过、跑起来是红的）：所以这里登记的是一个叫 BrowserBatch 的替身工具，不是真的那一个
        h.loop.registry().register(new com.minion.core.tools.Tool() {
            @Override public String name() { return "BrowserBatch"; }
            @Override public String description() { return "替身"; }
            @Override public com.google.gson.JsonObject schema() { return new com.google.gson.JsonObject(); }
            @Override public com.minion.core.tools.ToolResult execute(com.google.gson.JsonObject args) { return com.minion.core.tools.ToolResult.success("{}"); }
        });
        String r = dispatcher.dispatch(h, "/batch oa-leave inputs/2026-05.csv");
        assertTrue(r, r.contains("已交给主 Agent"));
        assertEquals(1, bodies.size());
        assertEquals("发给当前这个会话", java.util.Collections.singletonList(true), toThisSession);
        String instruction = bodies.get(0);
        assertTrue(instruction, instruction.startsWith("[系统指令] 用户要用浏览器批量作业（参数：oa-leave inputs/2026-05.csv）"));
        for (String word : new String[] {"BrowserBatch", "action=start", "userConfirmed=true", "action=status", "不要自己一行一行地调浏览器工具",
                "不要替用户把会话切到", "不要绕开确认卡", "不要把一批拆成多次调用"})
            assertTrue(instruction, instruction.contains(word));
        assertTrue(dispatcher.dispatch(h, "/batch stop b-1").contains("已交给主 Agent"));
        assertEquals(2, bodies.size());
        assertTrue(bodies.get(1), bodies.get(1).contains("stop b-1") && bodies.get(1).contains("action=stop"));
        assertTrue(dispatcher.dispatch(h, "/batch resume b-1 oa-leave in.csv").contains("已交给主 Agent"));
        assertTrue(bodies.get(2), bodies.get(2).contains("resume b-1") && bodies.get(2).contains("resume=<批次id>") && bodies.get(2).contains("不会自动重做"));
    }

    @Test public void batchIsInTheHelpAndTheCommandPalette() {
        assertTrue(dispatcher.dispatch(h, "/help").contains("/batch <流程> <输入表>"));
        boolean listed = false;
        for (String[] entry : CommandDispatcher.helpCatalog()) if ("/batch".equals(entry[0])) listed = true;
        assertTrue("命令面板里有 /batch", listed);
        assertTrue("运行中输入时按命令立即处理", CommandDispatcher.isDocumented("/batch status b-1"));
        assertFalse("中文别名和别的命令一样不在清单里", CommandDispatcher.isDocumented("/批量 status b-1"));
    }
}
