package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.BrowserPlugin;
import com.minion.core.tools.plugin.ToolContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * 2.4.46 委托批：同页单写者。前半是写门自己的规矩（纯内存）；后半从 BrowserActionTool.execute 的真实入口走：
 * 子 Agent 的写命令还挂在假 Chrome 里时，父会话对同一页的写立刻拿到 browser_family_busy、一条命令都不多发，
 * 读动作不被挡，没有活跃委托时写门完全不介入。不连网络、不弹窗口。
 */
public class BrowserFamilyWriteGateTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PARENT = "sP", CHILD = "sP-agent-c1";

    private FakeBrowserCdp fake;
    private BrowserSession session;
    private BrowserManager manager;
    private BrowserPlugin plugin;
    private Workspace workspace;
    private ConfirmGate derivedGate;
    private List<Tool> parentTools, childTools;
    private ExecutorService pool;

    @Before public void setUp() throws Exception {
        assertEquals("上一条用例没有留下占位", 0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
        workspace = new Workspace(tmp.newFolder("ws").toString());
        fake = new FakeBrowserCdp("P1");
        session = fake.session();
        manager = FakeBrowserCdp.manager(session);
        manager.config().auditEnabled = false;   // 不往程序目录写审计
        plugin = new BrowserPlugin(manager.config(), manager, null);
        ConfirmGate root = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), new FakeConfirmUi(ConfirmUi.Decision.REJECT));
        ConfirmGate parentGate = root.forSession(PARENT);
        derivedGate = ConfirmGate.forBrowserChild(parentGate, CHILD);
        parentTools = plugin.createTools(new ToolContext(workspace, null, null, parentGate, null, PARENT));
        pool = Executors.newFixedThreadPool(3);
    }

    @After public void tearDown() {
        pool.shutdownNow();
        BrowserDelegationRegistry.clearForTest();
        session.close();
        assertEquals("配对释放后写门里不留条目", 0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    private static BrowserActionTool actionIn(List<Tool> tools) {
        for (Tool t : tools) if (t instanceof BrowserActionTool) return (BrowserActionTool) t;
        throw new AssertionError("插件没有建出 BrowserActionTool");
    }

    private static BrowserTool browserIn(List<Tool> tools) {
        for (Tool t : tools) if (t instanceof BrowserTool) return (BrowserTool) t;
        throw new AssertionError("插件没有建出 BrowserTool");
    }

    private int commandsOn(String targetId) {
        int n = 0;
        String prefix = "S-" + targetId + "|";
        for (String c : fake.commands) if (c.startsWith(prefix)) n++;
        return n;
    }

    /** 父会话先打开自己的页（不是 P1：假 Chrome 只挂 P1 以外的页面求值）；然后像派子 Agent 时那样登记委托、建子的工具，再把输入框放上 */
    private String parentPage() throws Exception {
        ToolResult opened = browserIn(parentTools).execute(json("action", "open", "url", "http://oa.corp/form"));
        assertTrue(opened.output, opened.ok);
        String page = manager.tabHandle(PARENT).targetId();
        assertNotEquals("P1", page);
        assertEquals(PARENT, session.leases().ownerOf(page));
        BrowserDelegation delegation = new BrowserDelegation(CHILD, PARENT, null);
        BrowserDelegationRegistry.register(delegation, derivedGate);
        ToolContext tc = new ToolContext(workspace, null, null, derivedGate, null, CHILD);
        tc.setBrowserDelegation(delegation);
        tc.setDelegatedBrowserGate(derivedGate);
        childTools = plugin.createTools(tc);
        assertEquals("子句柄跟着绑在同一页", page, manager.tabHandle(CHILD).targetId());
        fake.pages.get(page).put("#name", new FakeBrowserCdp.Element("姓名"));
        return page;
    }

    /** 让下一次写命令挂在假 Chrome 里（占着写门），直到测试放行 */
    private Future<ToolResult> startHeldWrite(List<Tool> tools, String value) throws Exception {
        fake.holdEvaluates = true;
        Future<ToolResult> running = pool.submit(() -> actionIn(tools).execute(json("action", "type", "selector", "#name", "value", value)));
        assertTrue("写命令在假 Chrome 里被挂住了", fake.evaluating.await(10, TimeUnit.SECONDS));
        return running;
    }

    // ==================== 写门自己 ====================

    @Test public void theSameThreadAndActorCanNestAndReleasesLayerByLayer() {
        BrowserFamilyWriteGate gate = new BrowserFamilyWriteGate();
        assertTrue(gate.tryEnter("sP", "sP-agent-c1", "T1"));
        assertTrue(gate.tryEnter("sP", "sP-agent-c1", "T1"));
        assertTrue(gate.tryEnter("sP", "sP-agent-c1", "T1"));
        assertEquals(1, gate.trackedKeysForTest());
        gate.exit("sP", "sP-agent-c1", "T1");
        gate.exit("sP", "sP-agent-c1", "T1");
        assertEquals("里面两层退了，最外面那层还在", 1, gate.trackedKeysForTest());
        gate.exit("sP", "sP-agent-c1", "T1");
        assertEquals(0, gate.trackedKeysForTest());

        assertTrue("释放之后别人能进", gate.tryEnter("sP", "sP", "T1"));
        gate.exit("sP", "sP", "T1");
        assertEquals(0, gate.trackedKeysForTest());
    }

    @Test public void anotherActorIsRefusedAtOnceEvenOnTheSameThread() {
        BrowserFamilyWriteGate gate = new BrowserFamilyWriteGate();
        assertTrue(gate.tryEnter("sP", "sP-agent-c1", "T1"));
        assertFalse("同一线程上的另一个 actor 也进不来", gate.tryEnter("sP", "sP", "T1"));
        assertFalse(gate.tryEnter("sP", "sP-agent-c2", "T1"));
        assertEquals("进不来就不计数", 1, gate.trackedKeysForTest());
        gate.exit("sP", "sP", "T1");          // 没占到位子的不许释放
        gate.exit("sP", "sP-agent-c2", "T1");
        assertEquals(1, gate.trackedKeysForTest());
        assertTrue("持有者自己还能重入", gate.tryEnter("sP", "sP-agent-c1", "T1"));
        gate.exit("sP", "sP-agent-c1", "T1");
        gate.exit("sP", "sP-agent-c1", "T1");
        assertEquals(0, gate.trackedKeysForTest());
    }

    @Test public void theHoldCoversOnlyThatOneTabOfThatOneOwner() {
        BrowserFamilyWriteGate gate = new BrowserFamilyWriteGate();
        assertTrue(gate.tryEnter("sP", "sP-agent-c1", "T1"));
        assertTrue("同一父会话的另一页不受影响", gate.tryEnter("sP", "sP-agent-c1", "T2"));
        assertTrue("另一个父会话的同一页各算各的", gate.tryEnter("sOther", "sOther", "T1"));
        assertEquals(3, gate.trackedKeysForTest());
        gate.exit("sP", "sP-agent-c1", "T1");
        gate.exit("sP", "sP-agent-c1", "T2");
        gate.exit("sOther", "sOther", "T1");
        assertEquals(0, gate.trackedKeysForTest());
    }

    @Test public void anotherThreadIsRefusedEvenForTheSameActor() throws Exception {
        BrowserFamilyWriteGate gate = new BrowserFamilyWriteGate();
        assertTrue(gate.tryEnter("sP", "sP-agent-c1", "T1"));
        assertFalse("另一个线程、同一个 actor：也进不来", pool.submit(() -> gate.tryEnter("sP", "sP-agent-c1", "T1")).get(10, TimeUnit.SECONDS));
        pool.submit(() -> { gate.exit("sP", "sP-agent-c1", "T1"); return null; }).get(10, TimeUnit.SECONDS);
        assertEquals("别的线程替它释放不算", 1, gate.trackedKeysForTest());
        assertTrue(gate.tryEnter("sP", "sP-agent-c1", "T1"));
        gate.exit("sP", "sP-agent-c1", "T1");
        gate.exit("sP", "sP-agent-c1", "T1");
        assertEquals(0, gate.trackedKeysForTest());
    }

    @Test public void callsWithoutAnOwnerOrATabAreNeverHeld() {
        BrowserFamilyWriteGate gate = new BrowserFamilyWriteGate();
        assertTrue(gate.tryEnter(null, "a", "T1"));
        assertTrue(gate.tryEnter("", "a", "T1"));
        assertTrue(gate.tryEnter(" ", "a", "T1"));
        assertTrue(gate.tryEnter("sP", null, "T1"));
        assertTrue(gate.tryEnter("sP", " ", "T1"));
        assertTrue(gate.tryEnter("sP", "a", null));
        assertTrue(gate.tryEnter("sP", "a", "  "));
        gate.exit(null, "a", "T1");
        gate.exit("sP", null, "T1");
        gate.exit("sP", "a", "");
        gate.exit("sP", "a", "T9");           // 没占过的键：什么都不发生
        assertEquals(0, gate.trackedKeysForTest());
    }

    @Test public void theWriteActionListCoversEveryWriteAndNoRead() {
        for (String write : new String[]{"click", "type", "select", "select_option", "check", "uncheck", "clear",
                "press_key", "scroll", "paginate", "upload", "xy_click", "xy_drag", "xy_scroll", "submit", " CLICK "})
            assertTrue(write, BrowserActionTool.isFamilyWriteAction(write));
        for (String read : new String[]{"ax_snapshot", "ax_find", "ax_subtree", "page_text", "table", "table_export", "extract_content",
                "read_all", "status", "help", "tabs", "site_save", "flow_run", "download_status", "xy", "", null})
            assertFalse(String.valueOf(read), BrowserActionTool.isFamilyWriteAction(read));
    }

    // ==================== 从工具入口走 ====================

    @Test public void whileTheChildWritesAPageTheParentsWriteToThatPageIsRefusedWithoutACommand() throws Exception {
        String page = parentPage();
        Future<ToolResult> childWrite = startHeldWrite(childTools, "子 Agent 在填");
        assertEquals("写门被子 Agent 占着", 1, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
        int before = commandsOn(page);

        long started = System.nanoTime();
        ToolResult busy = actionIn(parentTools).execute(json("action", "type", "selector", "#name", "value", "父会话也要写"));
        long elapsedMs = (System.nanoTime() - started) / 1000000L;
        assertTrue("立刻返回，不排队（这次 " + elapsedMs + " 毫秒）", elapsedMs < 2000);
        assertFalse(busy.output, busy.ok);
        assertTrue("挡回去的是「没执行」", busy.noSideEffect);
        JsonObject parsed = JsonParser.parseString(busy.output).getAsJsonObject();
        assertEquals("browser_family_busy", parsed.get("status").getAsString());
        assertTrue(parsed.get("browser_family_busy").getAsBoolean());
        assertTrue(parsed.get("message").getAsString().contains("本次写命令未发出"));
        assertEquals("假 Chrome 没有收到父会话的任何命令", before, commandsOn(page));
        assertEquals("没占到位子就不会去释放：还是子 Agent 占着", 1, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
        assertEquals("父会话的页没被谁改掉", PARENT, session.leases().ownerOf(page));

        fake.ungate.countDown();
        ToolResult done = childWrite.get(30, TimeUnit.SECONDS);
        assertTrue(done.output, done.ok);
        assertEquals("子 Agent 写完，写门放掉", 0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());

        int afterChild = commandsOn(page);
        ToolResult parentWrite = actionIn(parentTools).execute(json("action", "type", "selector", "#name", "value", "父会话接着写"));
        assertTrue(parentWrite.output, parentWrite.ok);
        assertTrue("父会话的写命令这才发出去", commandsOn(page) > afterChild);
        assertEquals(0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
    }

    @Test public void readsAreNeverHeldByTheWriteGate() throws Exception {
        String page = parentPage();
        Future<ToolResult> childWrite = startHeldWrite(childTools, "子 Agent 在填");
        int before = commandsOn(page);
        try {
            ToolResult busy = actionIn(parentTools).execute(json("action", "type", "selector", "#name", "value", "父会话"));
            assertFalse(busy.output, busy.ok);
            assertTrue(busy.output, busy.output.contains("browser_family_busy"));
            assertEquals(before, commandsOn(page));
        } finally {
            // 读动作不在写门的名单里：它不会被 browser_family_busy 挡下（假 Chrome 挂着这一页的求值，它要等到放行才回来）
            Future<ToolResult> read = pool.submit(() -> actionIn(parentTools).execute(json("action", "ax_snapshot")));
            fake.ungate.countDown();
            ToolResult snapshot = read.get(30, TimeUnit.SECONDS);
            assertTrue(snapshot.output, snapshot.ok);
            assertFalse(snapshot.output, snapshot.output.contains("browser_family_busy"));
            assertTrue("子 Agent 的那一笔照常做完", childWrite.get(30, TimeUnit.SECONDS).ok);
        }
        assertEquals(0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
    }

    @Test public void withoutAnActiveDelegationTheGateStaysOutOfTheWay() throws Exception {
        String page = parentPage();
        BrowserDelegationRegistry.clearForTest();   // 委托已经收回（或者开关关着）：父会话名下没有活跃委托
        assertFalse(BrowserDelegationRegistry.hasActiveDelegationForOwner(PARENT));

        Future<ToolResult> first = startHeldWrite(childTools, "先到的一笔");
        Future<ToolResult> second = pool.submit(() -> actionIn(parentTools).execute(json("action", "type", "selector", "#name", "value", "后到的一笔")));
        Thread.sleep(300);
        assertEquals("写门完全没有介入", 0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());

        fake.ungate.countDown();
        assertTrue(first.get(30, TimeUnit.SECONDS).ok);
        ToolResult later = second.get(30, TimeUnit.SECONDS);
        assertFalse(later.output, later.output.contains("browser_family_busy"));
        assertEquals(0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
        assertEquals(PARENT, session.leases().ownerOf(page));
    }
}
