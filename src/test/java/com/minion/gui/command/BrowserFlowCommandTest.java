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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * {@code /flow} 接上流程目录之后的输出（内网浏览器方案 BR16）：列 / 看 / 删 / 文件位置，读不出来的文件说清原因。
 * 全在测试自己的临时目录里；命令的结果只回给用户，不发给模型。命令本身的入口在 {@link BrowserFlowsCommandTest}。
 */
public class BrowserFlowCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private SessionHandle h;
    private FakeLlmClient llm;
    private CommandDispatcher dispatcher;
    private Path dir;
    private BrowserFlowStore store;

    @Before public void setUp() {
        Config config = Config.load(tmp.getRoot().toPath());
        llm = new FakeLlmClient();
        SessionController controller = new SessionController();
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), controller, null,
                new Workspace(tmp.getRoot().getPath()), s);
        h = new SessionHandle("sid123456789", "ws", s, loop, controller, "标题", false, llm);
        dir = tmp.getRoot().toPath().resolve(".minion").resolve("browser").resolve("flows");
        store = new BrowserFlowStore(dir);
        dispatcher = new CommandDispatcher().flowStore(() -> store);
    }

    @After public void tearDown() { h.loop.shutdown(); }

    private static BrowserFlow.Input input(String name, boolean required) {
        BrowserFlow.Input in = new BrowserFlow.Input();
        in.name = name; in.required = required; in.description = "说明";
        return in;
    }

    /** 一个几步的流程；siteId 空串 = 不关联站点 */
    private static BrowserFlow flow(String id, String name, String siteId, String... steps) throws IOException {
        BrowserFlow f = BrowserFlow.of(id, name);
        f.site = siteId;
        for (String step : steps) f.steps.add(new com.google.gson.JsonParser().parse(step));
        return f;
    }

    private static final String SNAP = "{\"action\":\"ax_snapshot\",\"name\":\"snap\"}";

    @Test public void listShowsEveryFlowWithItsSiteStepCountAndInputs() throws Exception {
        BrowserFlow leave = flow("oa-leave", "OA请假记录导出", "oa", "{\"action\":\"open\",\"url\":\"http://oa/leave\"}", SNAP, "{\"action\":\"status\"}");
        leave.inputs.add(input("month", true));
        leave.inputs.add(input("note", false));
        store.save(leave);
        store.save(flow("hr-report", "人事报表", "", "{\"action\":\"status\"}"));
        String r = dispatcher.dispatch(h, "/flow");
        assertTrue(r, r.startsWith("流程 2 个（目录 ") && r.contains(dir.toString()));
        assertTrue(r, r.contains("\n  oa-leave  OA请假记录导出  [站点 oa]  3 步  参数: month（必填）、note"));
        assertTrue("按 id 排序：hr-report 在 oa-leave 前面", r.indexOf("\n  hr-report  ") < r.indexOf("\n  oa-leave  "));
        assertTrue("不关联站点、没有参数的不带那两段", r.contains("\n  hr-report  人事报表  1 步\n") || r.endsWith("\n  hr-report  人事报表  1 步"));
        assertEquals("list 子命令和别名一样", r, dispatcher.dispatch(h, "/flow list"));
        assertEquals("子命令不分大小写", r, dispatcher.dispatch(h, "/flow LIST"));
        assertEquals(r, dispatcher.dispatch(h, "/流程 列表"));
        assertFalse("没有读不出来的文件就不提", r.contains("读不出来"));
    }

    @Test public void anEmptyListSaysSoAndNamesTheDirectory() {
        String r = dispatcher.dispatch(h, "/flow");
        assertTrue(r, r.startsWith("还没有流程") && r.contains(dir.toString()) && r.contains("flow_save"));
        assertFalse("只看不建目录", Files.exists(dir));
    }

    @Test public void unreadableFilesAreListedWithTheReason() throws Exception {
        store.save(flow("oa-leave", "OA请假记录导出", "", "{\"action\":\"status\"}"));
        Files.write(dir.resolve("broken.json"), "{ 坏的".getBytes(StandardCharsets.UTF_8));
        String r = dispatcher.dispatch(h, "/flow list");
        assertTrue(r, r.contains("流程 1 个") && r.contains("\n读不出来的流程（已跳过）:\n  broken.json: "));
    }

    @Test public void showPrintsTheWholeFlowAndWhereTheFileIs() throws Exception {
        BrowserFlow f = flow("oa-leave", "OA请假记录导出", "", "{\"action\":\"open\",\"url\":\"http://oa/leave\"}", SNAP);
        f.inputs.add(input("month", true));
        f.outputs.put("file", "${out}/leave.csv");
        store.save(f);
        String r = dispatcher.dispatch(h, "/flow show oa-leave");
        assertTrue(r, r.contains("\"id\": \"oa-leave\"") && r.contains("\"name\": \"OA请假记录导出\"") && r.contains("\"${out}/leave.csv\""));
        assertTrue("读出来的是规范化之后的样子（导航那一步写明 tool）", r.contains("\"tool\": \"Browser\""));
        assertTrue(r, r.endsWith("文件: " + dir.resolve("oa-leave.json")));
        // 手改了文件：命令看到的就是改过的（不用重启）
        Path file = dir.resolve("oa-leave.json");
        Files.write(file, new String(Files.readAllBytes(file), StandardCharsets.UTF_8).replace("OA请假记录导出", "手改过的流程").getBytes(StandardCharsets.UTF_8));
        assertTrue(dispatcher.dispatch(h, "/flow show oa-leave").contains("\"name\": \"手改过的流程\""));
        assertTrue(dispatcher.dispatch(h, "/flow show nope").startsWith("没有这个流程：nope"));
        assertTrue(dispatcher.dispatch(h, "/flow show").startsWith("用法: /flow show <id>"));
    }

    @Test public void removeDeletesTheFile() throws Exception {
        store.save(flow("oa-leave", "OA请假记录导出", "", "{\"action\":\"status\"}"));
        store.save(flow("hr-report", "人事报表", "", "{\"action\":\"status\"}"));
        String r = dispatcher.dispatch(h, "/flow remove oa-leave");
        assertTrue(r, r.startsWith("已删除流程：oa-leave"));
        assertFalse(Files.exists(dir.resolve("oa-leave.json")));
        assertTrue("别的流程还在", Files.exists(dir.resolve("hr-report.json")));
        assertTrue(dispatcher.dispatch(h, "/flow remove oa-leave").startsWith("没有这个流程：oa-leave"));
        assertTrue(dispatcher.dispatch(h, "/flow remove").startsWith("用法: /flow remove <id>"));
    }

    @Test public void editPointsAtTheFile() throws Exception {
        store.save(flow("oa-leave", "OA请假记录导出", "", "{\"action\":\"status\"}"));
        String r = dispatcher.dispatch(h, "/flow edit oa-leave");
        assertTrue(r, r.startsWith("流程文件：" + dir.resolve("oa-leave.json")) && r.contains("立即生效") && r.contains("跑一遍"));
        assertTrue(dispatcher.dispatch(h, "/flow edit nope").startsWith("没有这个流程：nope"));
        // 手改坏的文件：show 说没有这个流程，edit 照样给出文件在哪（要修的就是它）
        Files.write(dir.resolve("bad.json"), "{\"id\":\"bad\",\"name\":\"改坏了\",\"steps\":[]}".getBytes(StandardCharsets.UTF_8));
        assertTrue(dispatcher.dispatch(h, "/flow show bad").startsWith("没有这个流程：bad"));
        assertTrue(dispatcher.dispatch(h, "/flow edit bad").startsWith("流程文件：" + dir.resolve("bad.json")));
    }

    @Test public void aSupplierThatAnswersNullMeansNotWired() {
        CommandDispatcher off = new CommandDispatcher().flowStore(() -> null);
        assertTrue(off.dispatch(h, "/flow").contains("流程没有接线"));
        assertTrue(off.dispatch(h, "/flow show oa-leave").contains("流程没有接线"));
        CommandDispatcher cleared = new CommandDispatcher().flowStore(() -> store).flowStore(null);
        assertTrue("传 null = 回到没接线，不是空指针", quiet(cleared, "/flow").contains("流程没有接线"));
    }

    /** 带参数的子命令后面没写 id：给用法，不是数组越界 */
    @Test public void subCommandsWithoutAnIdGiveTheUsageInsteadOfBlowingUp() throws Exception {
        store.save(flow("oa-leave", "OA请假记录导出", "", "{\"action\":\"status\"}"));
        for (String sub : new String[]{"show", "remove", "edit", "看", "删除", "编辑"})
            assertEquals(sub, "用法: /flow " + sub + " <id>（先 /flow list 看有哪些）", quiet(dispatcher, "/flow " + sub));
        assertEquals("remove", "用法: /flow remove <id>（先 /flow list 看有哪些）", quiet(dispatcher, "/flow   remove   "));
        assertTrue("流程没被顺手删掉", Files.exists(dir.resolve("oa-leave.json")));
    }

    /** 中文子命令（看 / 删除 / 编辑）和英文的走同一条路 */
    @Test public void theChineseSubcommandsDoTheSameAsTheEnglishOnes() throws Exception {
        store.save(flow("oa-leave", "OA请假记录导出", "", "{\"action\":\"status\"}"));
        assertTrue(dispatcher.dispatch(h, "/flow 看 oa-leave").contains("\"id\": \"oa-leave\""));
        assertTrue(dispatcher.dispatch(h, "/flow 编辑 oa-leave").startsWith("流程文件："));
        assertTrue(dispatcher.dispatch(h, "/流程 删除 oa-leave").startsWith("已删除流程：oa-leave"));
        assertFalse(Files.exists(dir.resolve("oa-leave.json")));
    }

    /** 派发时抛了异常：回异常的类型名（用例里要的是「不抛」，不是空指针） */
    private String quiet(CommandDispatcher d, String input) {
        try { return d.dispatch(h, input); }
        catch (RuntimeException blown) { return "抛了 " + blown.getClass().getSimpleName(); }
    }

    @Test public void listingSurvivesAStoreThatCannotBeRead() {
        CommandDispatcher broken = new CommandDispatcher().flowStore(() -> new BrowserFlowStore(null));
        assertTrue(broken.dispatch(h, "/flow").startsWith("还没有流程"));
    }

    @Test public void flowsNeverReachTheModel() throws Exception {
        store.save(flow("oa-leave", "OA请假记录导出", "", "{\"action\":\"status\"}"));
        dispatcher.dispatch(h, "/flow");
        dispatcher.dispatch(h, "/flow show oa-leave");
        dispatcher.dispatch(h, "/flow remove oa-leave");
        assertTrue("命令的结果只回给用户，不发给模型", llm.requests.isEmpty());
    }
}
