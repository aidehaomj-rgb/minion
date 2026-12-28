package com.minion.gui.command;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserSiteStore;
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
 * {@code /sites} 接上档案目录之后的输出（内网浏览器方案 BR15）：列 / 看 / 删 / 文件位置，读不出来的文件说清原因。
 * 全在测试自己的临时目录里；命令的结果只回给用户，不发给模型。命令本身的入口在 {@link BrowserSitesCommandTest}。
 */
public class BrowserSiteCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private SessionHandle h;
    private FakeLlmClient llm;
    private CommandDispatcher dispatcher;
    private Path dir;
    private BrowserSiteStore store;

    @Before public void setUp() {
        Config config = Config.load(tmp.getRoot().toPath());
        llm = new FakeLlmClient();
        SessionController controller = new SessionController();
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), controller, null,
                new Workspace(tmp.getRoot().getPath()), s);
        h = new SessionHandle("sid123456789", "ws", s, loop, controller, "标题", false, llm);
        dir = tmp.getRoot().toPath().resolve(".minion").resolve("browser").resolve("sites");
        store = new BrowserSiteStore(dir);
        dispatcher = new CommandDispatcher().siteStore(() -> store);
    }

    @After public void tearDown() { h.loop.shutdown(); }

    private static BrowserSite site(String id, String name, String... deny) throws IOException {
        BrowserSite s = BrowserSite.of(id, name, "http://" + id + ".corp.local");
        for (String word : deny) s.denyClickText.add(word);
        return s;
    }

    @Test public void listShowsEverySiteWithItsOriginsAndTheWordsNotToClick() throws Exception {
        store.save(site("hr", "人事系统"));
        BrowserSite oa = site("oa", "办公OA", "保存", "作废");
        oa.origins.add("https://oa.corp.local");
        oa.notes = "待办在左侧第二个菜单";
        store.save(oa);
        String r = dispatcher.dispatch(h, "/sites");
        assertTrue(r, r.startsWith("站点档案 2 个（目录 ") && r.contains(dir.toString()));
        assertTrue(r, r.contains("\n  oa  办公OA  http://oa.corp.local https://oa.corp.local  不要点: 保存、作废"));
        assertTrue("按 id 排序：hr 在 oa 前面", r.indexOf("\n  hr  ") < r.indexOf("\n  oa  "));
        assertTrue(r, r.contains("\n  hr  人事系统  http://hr.corp.local"));
        assertEquals("list 子命令和别名一样", r, dispatcher.dispatch(h, "/sites list"));
        assertEquals("子命令不分大小写", r, dispatcher.dispatch(h, "/sites LIST"));
        assertEquals(r, dispatcher.dispatch(h, "/站点 列表"));
        assertFalse("没有读不出来的文件就不提", r.contains("读不出来"));
    }

    @Test public void anEmptyListSaysSoAndNamesTheDirectory() {
        String r = dispatcher.dispatch(h, "/sites");
        assertTrue(r, r.startsWith("还没有站点档案") && r.contains(dir.toString()) && r.contains("site_save"));
        assertFalse("只看不建目录", Files.exists(dir));
    }

    @Test public void unreadableFilesAreListedWithTheReason() throws Exception {
        store.save(site("oa", "办公OA"));
        Files.write(dir.resolve("broken.json"), "{ 坏的".getBytes(StandardCharsets.UTF_8));
        String r = dispatcher.dispatch(h, "/sites list");
        assertTrue(r, r.contains("站点档案 1 个") && r.contains("\n读不出来的档案（已跳过）:\n  broken.json: "));
    }

    @Test public void showPrintsTheWholeProfileAndWhereTheFileIs() throws Exception {
        store.save(site("oa", "办公OA", "保存"));
        String r = dispatcher.dispatch(h, "/sites show oa");
        assertTrue(r, r.contains("\"id\": \"oa\"") && r.contains("\"name\": \"办公OA\"") && r.contains("\"保存\""));
        assertTrue(r, r.endsWith("文件: " + dir.resolve("oa.json")));
        // 手改了文件：命令看到的就是改过的（不用重启）
        Path file = dir.resolve("oa.json");
        Files.write(file, new String(Files.readAllBytes(file), StandardCharsets.UTF_8).replace("办公OA", "手改过的OA").getBytes(StandardCharsets.UTF_8));
        assertTrue(dispatcher.dispatch(h, "/sites show oa").contains("\"name\": \"手改过的OA\""));
        assertTrue(dispatcher.dispatch(h, "/sites show nope").startsWith("没有这个站点档案：nope"));
        assertTrue(dispatcher.dispatch(h, "/sites show").startsWith("用法: /sites show <id>"));
    }

    @Test public void removeDeletesTheFile() throws Exception {
        store.save(site("oa", "办公OA"));
        store.save(site("hr", "人事系统"));
        String r = dispatcher.dispatch(h, "/sites remove oa");
        assertTrue(r, r.startsWith("已删除站点档案：oa"));
        assertFalse(Files.exists(dir.resolve("oa.json")));
        assertTrue("别的档案还在", Files.exists(dir.resolve("hr.json")));
        assertTrue(dispatcher.dispatch(h, "/sites remove oa").startsWith("没有这个站点档案：oa"));
        assertTrue(dispatcher.dispatch(h, "/sites remove").startsWith("用法: /sites remove <id>"));
    }

    @Test public void editPointsAtTheFile() throws Exception {
        store.save(site("oa", "办公OA"));
        String r = dispatcher.dispatch(h, "/sites edit oa");
        assertTrue(r, r.startsWith("档案文件：" + dir.resolve("oa.json")) && r.contains("立即生效"));
        assertTrue(dispatcher.dispatch(h, "/sites edit nope").startsWith("没有这个站点档案：nope"));
    }

    @Test public void aSupplierThatAnswersNullMeansNotWired() throws Exception {
        CommandDispatcher off = new CommandDispatcher().siteStore(() -> null);
        assertTrue(off.dispatch(h, "/sites").contains("站点档案没有接线"));
        assertTrue(off.dispatch(h, "/sites show oa").contains("站点档案没有接线"));
        CommandDispatcher cleared = new CommandDispatcher().siteStore(() -> store).siteStore(null);
        assertTrue("传 null = 回到没接线，不是空指针", quiet(cleared, "/sites").contains("站点档案没有接线"));
    }

    /** 带参数的子命令后面没写 id：给用法，不是数组越界 */
    @Test public void subCommandsWithoutAnIdGiveTheUsageInsteadOfBlowingUp() throws Exception {
        store.save(site("oa", "办公OA"));
        for (String sub : new String[]{"show", "remove", "edit", "看", "删除", "编辑"})
            assertEquals(sub, "用法: /sites " + sub + " <id>（先 /sites list 看有哪些）", quiet(dispatcher, "/sites " + sub));
        assertEquals("remove", "用法: /sites remove <id>（先 /sites list 看有哪些）", quiet(dispatcher, "/sites   remove   "));
        assertTrue("档案没被顺手删掉", Files.exists(dir.resolve("oa.json")));
    }

    /** 中文子命令（看 / 删除 / 编辑）和英文的走同一条路 */
    @Test public void theChineseSubcommandsDoTheSameAsTheEnglishOnes() throws Exception {
        store.save(site("oa", "办公OA", "保存"));
        assertTrue(dispatcher.dispatch(h, "/sites 看 oa").contains("\"id\": \"oa\""));
        assertTrue(dispatcher.dispatch(h, "/sites 编辑 oa").startsWith("档案文件："));
        assertTrue(dispatcher.dispatch(h, "/站点 删除 oa").startsWith("已删除站点档案：oa"));
        assertFalse(Files.exists(dir.resolve("oa.json")));
    }

    /** 派发时抛了异常：回异常的类型名（用例里要的是「不抛」，不是空指针） */
    private String quiet(CommandDispatcher d, String input) {
        try { return d.dispatch(h, input); }
        catch (RuntimeException blown) { return "抛了 " + blown.getClass().getSimpleName(); }
    }

    @Test public void theProfilesTheCommandShowsAreTheOnesOnDisk() throws Exception {
        BrowserSiteStore shared = new BrowserSiteStore(dir);
        CommandDispatcher wired = new CommandDispatcher().siteStore(() -> shared);
        assertTrue(wired.dispatch(h, "/sites").startsWith("还没有站点档案"));
        store.save(site("oa", "办公OA"));   // 别的窗口 / 别的对象存的
        assertTrue(wired.dispatch(h, "/sites").contains("办公OA"));
    }

    @Test public void listingSurvivesAStoreThatCannotBeRead() {
        CommandDispatcher broken = new CommandDispatcher().siteStore(() -> new BrowserSiteStore(null));
        assertTrue(broken.dispatch(h, "/sites").startsWith("还没有站点档案"));
    }

    @Test public void sitesNeverReachTheModel() throws Exception {
        store.save(site("oa", "办公OA", "保存"));
        dispatcher.dispatch(h, "/sites");
        dispatcher.dispatch(h, "/sites show oa");
        dispatcher.dispatch(h, "/sites remove oa");
        assertTrue("命令的结果只回给用户，不发给模型", llm.requests.isEmpty());
    }

    @Test public void manySitesStayOnOneLineEach() throws Exception {
        for (int i = 0; i < 12; i++) store.save(site("s" + String.format("%02d", i), "站点" + i));
        String[] lines = dispatcher.dispatch(h, "/sites").split("\n");
        // 2.4.44 M8：原 13 行清单不变，末尾追加「1 行摘要头 + 每站一行简况」共 13 行
        assertEquals("原一行标题 + 一行一个站点（前 13 行不变），其后为 M8 健康摘要 13 行", 26, lines.length);
        for (int i = 0; i < 12; i++) assertTrue(lines[i + 1], lines[i + 1].startsWith("  s" + String.format("%02d", i) + "  站点" + i + "  http://s"));
        assertTrue(lines[13], lines[13].startsWith("站点健康摘要："));
        for (int i = 0; i < 12; i++) assertTrue(lines[14 + i], lines[14 + i].startsWith("  - id=s" + String.format("%02d", i) + " "));
    }
}
