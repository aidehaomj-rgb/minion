package com.minion.gui.session;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.skills.Skill;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.TabLeaseRegistry;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 组合 2 第三批：{@code /work} 的<b>生产入口</b>接线（真实 SessionManager / CommandDispatcher，不开窗口、不连 Chrome）。
 *
 * <p>证明：默认开关下回总览且不启动浏览器；开关关掉时只回一行提示、一次都不读会话；参数不对回用法；
 * 序号越界回提示而不抛异常；未加载的对话看详情后仍是未加载；除了用户明确输入的 {@code open <序号>}
 * 之外不改当前对话，任何情况下都不动页签租约。
 */
public class WorkQueueCommandWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    /** 记下 open 路由到谁；真正切页要 JavaFX，这里不走下去 */
    private static final class Manager extends SessionManager {
        final List<SessionHandle> opened = new ArrayList<SessionHandle>();
        final List<Consumer<String>> openedFeedback = new ArrayList<Consumer<String>>();
        final AtomicInteger collected = new AtomicInteger();

        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models, ToolPluginManager plugins) {
            super(FAKE_UI, config, jar, ws, models, new ArrayList<Skill>(), plugins, null);
        }

        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }

        @Override public void openSessionAcrossProjects(SessionHandle h, Consumer<String> feedback) {
            opened.add(h);
            openedFeedback.add(feedback);
        }

        @Override public List<SessionHandle> allSessions() {
            collected.incrementAndGet();
            return super.allSessions();
        }
    }

    /** 没建过浏览器会话的管理器：谁要是在总览里去探测或启动浏览器，这里立刻报错 */
    private BrowserManager noBrowser() {
        return new BrowserManager(new BrowserConfig()) {
            @Override protected ChromeLauncher.Detection detectBrowser() {
                throw new AssertionError("/work 不应探测或启动浏览器");
            }
        };
    }

    /** 已经有浏览器会话的管理器：指向一个不存在的 Chrome 路径，只借它的内存租约表 */
    private BrowserManager fixedBrowser() {
        String noChrome = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        return BrowserManager.ofSession(new BrowserSession(
                new ChromeLauncher(noChrome, 1, tmp.getRoot().toPath(), false, 1000), new CdpClient(1000, 1000)));
    }

    private ToolPluginManager pluginsWith(final BrowserManager browsers) {
        return new ToolPluginManager(ToolStore.load(tmp.getRoot().toPath().resolve("jar"))) {
            @Override public BrowserManager browserManager() { return browsers; }
        };
    }

    private Manager manager;

    @After public void cleanup() {
        if (manager != null) manager.shutdown();
    }

    private Manager open(String configOverrides, boolean withBrowser) throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config.load(jar);
        if (configOverrides != null) {
            Path file = jar.resolve("config.properties");
            Files.write(file, (new String(Files.readAllBytes(file), StandardCharsets.UTF_8) + "\n" + configOverrides)
                    .getBytes(StandardCharsets.UTF_8));
        }
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path workDir = tmp.newFolder("work").toPath();
        Files.createDirectories(workDir.resolve(".minion").resolve("skills"));
        assertTrue(ws.add("ws", workDir.toString(), null, ".minion/skills"));
        assertTrue(ws.setCurrent("ws"));
        BrowserManager browsers = withBrowser ? fixedBrowser() : noBrowser();
        manager = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar), pluginsWith(browsers));
        return manager;
    }

    private String run(SessionHandle h, String command) {
        return manager.dispatcher().dispatch(h, command);
    }

    /** 在列表里找到标题所在行的序号（序号必须和列表的顺序一致） */
    private static int indexFor(String list, String title) {
        Matcher matcher = Pattern.compile("(?m)^(\\d+)\\. " + Pattern.quote(title) + " ").matcher(list);
        assertTrue("列表里应有「" + title + "」：\n" + list, matcher.find());
        return Integer.parseInt(matcher.group(1));
    }

    private static String lastMessageLine(String detail) {
        for (String line : detail.split("\n")) if (line.startsWith("最近消息")) return line;
        return "";
    }

    private static String leases(BrowserManager browsers) {
        StringBuilder sb = new StringBuilder();
        for (TabLeaseRegistry.Lease lease : browsers.existingSession().leases().snapshot())
            sb.append(lease.ownerKey).append("->").append(lease.targetId).append("\n");
        return sb.toString();
    }

    private SessionHandle unloaded(String id, String title, String preview) {
        Session s = Session.create(tmp.getRoot().getAbsolutePath(), "test-model");
        s.id = id;
        SessionHandle h = new SessionHandle(id, "ws", s, null, new SessionController(), title, false, null);
        h.listPreview = preview;
        return h;
    }

    @Test public void defaultSwitchReturnsOverviewWithoutStartingTheBrowser() throws Exception {
        Manager m = open(null, false);
        SessionHandle h = m.createSession("甲对话");
        m.currentSession = h;
        String out = run(h, "/work");
        assertTrue(out, out.startsWith("多对话任务总览（共 1 个对话；浏览器租约占用 0 个页签）\n"));
        assertTrue(out, out.contains("\n1. 甲对话 (ws, "));
        assertTrue(out, out.contains(" [当前对话]"));
        assertTrue(out, out.contains("；浏览器尚未启动，当前 0 个租约\n仅列出状态，不自动抢页或释放租约；接管浏览器仍需在对应对话内确认"));
        assertNull("总览不能把浏览器会话建出来", m.plugins().browserManager().existingSession());
        assertTrue("没人输入 open 就不能切对话", m.opened.isEmpty());
        assertEquals("别名 /任务", out, run(h, "/任务"));
        assertEquals("/work list", out, run(h, "/work list"));
    }

    @Test public void switchOffAnswersWithTheNoticeOnlyAndCollectsNothing() throws Exception {
        Manager m = open("work.queue.enabled=false", false);
        SessionHandle h = m.createSession("甲对话");
        m.currentSession = h;
        for (String command : new String[]{"/work", "/work list", "/work show 1", "/work open 1"})
            assertEquals(command, "多对话任务总览未开启（work.queue.enabled=false）", run(h, command));
        assertEquals("开关关掉时不读任何会话", 0, m.collected.get());
        assertTrue(m.opened.isEmpty());
        assertSame(h, m.currentSession());
    }

    @Test public void unknownArgumentsAnswerWithUsage() throws Exception {
        Manager m = open(null, false);
        SessionHandle h = m.createSession("甲对话");
        m.currentSession = h;
        for (String command : new String[]{"/work foo", "/work show", "/work show abc", "/work open 1 2", "/work list extra"})
            assertEquals(command, "用法: /work [list] | /work show <序号> | /work open <序号>", run(h, command));
        assertTrue(m.opened.isEmpty());
    }

    @Test public void outOfRangeShowAndOpenAreRefusalsWithoutSideEffects() throws Exception {
        Manager m = open(null, true);
        BrowserManager browsers = m.plugins().browserManager();
        SessionHandle h = m.createSession("甲对话");
        m.currentSession = h;
        browsers.existingSession().leases().bind(h.id, "ABCDEFGHIJKL");
        String before = leases(browsers);
        SessionHandle current = m.currentSession();

        assertEquals("序号超出范围（当前 1..1），请先输入 /work 查看列表", run(h, "/work show 99999"));
        assertEquals("序号超出范围（当前 1..1），请先输入 /work 查看列表", run(h, "/work open 99999"));
        assertTrue("越界的 open 不路由到打开对话", m.opened.isEmpty());
        assertSame("越界的 open 不改当前对话", current, m.currentSession());
        assertEquals("越界的 open 不改任何页签租约", before, leases(browsers));
    }

    @Test public void overviewListsLoadedAndUnloadedSessionsAndShowKeepsTheUnloadedOneUnloaded() throws Exception {
        Manager m = open(null, false);
        SessionHandle h = m.createSession("甲对话");
        m.currentSession = h;
        SessionHandle idle = unloaded("0000-unloaded", "乙对话", "乙的摘要 https://oa.corp/api?ticket=ST-9");
        SessionHandle gone = unloaded("0000-deleted", "丙对话", "不该出现");
        gone.deleted = true;
        m.ctxByName.get("ws").sessions.add(idle);
        m.ctxByName.get("ws").sessions.add(gone);

        String list = run(h, "/work");
        assertTrue(list, list.contains(" 甲对话 (ws, "));
        assertTrue(list, list.contains(" 乙对话 (ws, 空闲, 未加载)"));
        assertFalse("已删除的对话不列出", list.contains("丙对话"));
        assertTrue(list, list.contains("\n共 2 个对话；浏览器尚未启动，当前 0 个租约"));
        assertEquals(list, run(idle, "/work list"));

        int mine = indexFor(list, "甲对话"), theirs = indexFor(list, "乙对话");
        String detail = run(h, "/work show " + theirs);
        assertTrue(detail, detail.startsWith("对话 " + theirs + "：乙对话 (ws, 空闲, 未加载)\n"));
        assertTrue(detail, detail.contains("；未加载（只读了列表里的轻量信息）\n"));
        assertTrue(detail, detail.contains("\n摘要：乙的摘要 https://oa.corp/…\n"));
        assertFalse("查询串里的票据不能出现", detail.contains("ST-9"));
        assertFalse("未加载的对话不读消息", detail.contains("最近消息"));
        assertTrue(detail, detail.endsWith("打开对话：/work open " + theirs + "\n仅列出状态，不自动抢页或释放租约；接管浏览器仍需在对应对话内确认"));
        assertFalse("看详情不算打开对话", detail.contains("甲对话"));
        assertFalse("已加载的对话不能说成未加载", run(h, "/work show " + mine).contains("未加载"));

        assertFalse(idle.isLoaded());
        assertNull(idle.loop);
        assertTrue(m.opened.isEmpty());
        assertSame(h, m.currentSession());
    }

    @Test public void detailSkipsTaskControlMessagesAndRedactsUrls() throws Exception {
        Manager m = open(null, false);
        SessionHandle h = m.createSession("甲对话");
        m.currentSession = h;
        h.session.messages.add(Message.realUser("打开 https://oa.corp/api/data?ticket=ST-9"));
        h.session.messages.add(Message.assistant("好的"));
        h.session.messages.add(Message.taskControl("继续"));
        String detail = run(h, "/work show " + indexFor(run(h, "/work"), "甲对话"));
        assertTrue(detail, detail.contains("\n最近消息（助手）：好的\n"));
        assertFalse("任务控制消息不当成最近一条消息", lastMessageLine(detail).contains("继续"));
        assertEquals("最近消息（助手）：好的", lastMessageLine(detail));

        h.session.messages.add(Message.realUser("再看 https://oa.corp/x?token=SECRET"));
        detail = run(h, "/work show 1");
        assertTrue(detail, detail.contains("\n最近消息（用户）：再看 https://oa.corp/…\n"));
        assertFalse(detail, detail.contains("SECRET"));
    }

    @Test public void leasesAreCountedByOwnerAndNeverChanged() throws Exception {
        Manager m = open(null, true);
        BrowserManager browsers = m.plugins().browserManager();
        SessionHandle h = m.createSession("甲对话");
        m.currentSession = h;
        TabLeaseRegistry registry = browsers.existingSession().leases();
        assertTrue(registry.bind(h.id, "ABCDEFGHIJKLMNOP"));
        assertTrue(registry.bind("some-other-owner", "ZZZZZZZZZZZZZZZZ"));
        String before = leases(browsers);

        String list = run(h, "/work");
        assertTrue(list, list.startsWith("多对话任务总览（共 1 个对话；浏览器租约占用 2 个页签）\n"));
        assertTrue(list, list.contains(" 甲对话 (ws, 空闲, 租约1页) [当前对话]\n"));
        assertTrue(list, list.contains("；另有 1 个页签的租约不属于任何对话\n"));
        assertFalse("完整页签号不出现", list.contains("ABCDEFGHIJKLMNOP"));
        String detail = run(h, "/work show 1");
        assertTrue(detail, detail.contains("\n租约页签：ABCDEFGH\n"));
        assertFalse(detail, detail.contains("ZZZZZZZZ"));

        run(h, "/work list");
        run(h, "/work show 1");
        run(h, "/work show 99999");
        run(h, "/work open 99999");
        run(h, "/work foo");
        assertEquals("只读命令前后租约表逐条相同", before, leases(browsers));
    }

    @Test public void explicitOpenRoutesToTheExistingNavigationAndNothingElse() throws Exception {
        Manager m = open(null, true);
        BrowserManager browsers = m.plugins().browserManager();
        SessionHandle h = m.createSession("甲对话");
        m.currentSession = h;
        browsers.existingSession().leases().bind(h.id, "ABCDEFGHIJKLMNOP");
        String before = leases(browsers);

        assertEquals("正在打开对话「甲对话」（未改变任何页签租约）", run(h, "/work open 1"));
        assertEquals(1, m.opened.size());
        assertSame(h, m.opened.get(0));
        assertNull("沿用现有的无反馈参数", m.openedFeedback.get(0));
        assertEquals(before, leases(browsers));
        assertSame("切换由现有的导航去完成，/work 自己不动当前对话", h, m.currentSession());
    }
}
