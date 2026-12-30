package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.agent.ChildBrowserLifecycleHooks;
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

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 2.4.46 委托批：内置 browser 子 Agent 继承父页面租约。从 BrowserPlugin.createTools 和 BrowserActionTool.execute 的真实入口走，
 * 底下是真实 BrowserSession（扁平连接、tabLeaseEnforced 开着）和内存里的假 Chrome：子 Agent 在父租约的页上动作不被当成外人，
 * 别人的页照样碰不了，子结束时父租约原样保留。不连网络、不弹窗口。
 */
public class BrowserDelegationLeaseTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PARENT = "sP", CHILD = "sP-agent-c1", OTHER = "sOther";

    private FakeBrowserCdp fake;
    private BrowserSession session;
    private BrowserManager manager;
    private BrowserPlugin plugin;
    private Workspace workspace;
    private ConfirmGate parentGate, derivedGate;
    /** 父会话的那一份工具：建一次、一直用（它的句柄绑在父会话的页上） */
    private List<Tool> parentTools;

    @Before public void setUp() throws Exception {
        workspace = new Workspace(tmp.newFolder("ws").toString());
        fake = new FakeBrowserCdp("P1");
        session = fake.session();
        manager = FakeBrowserCdp.manager(session);
        manager.config().auditEnabled = false;   // 不往程序目录写审计
        plugin = new BrowserPlugin(manager.config(), manager, null);
        ConfirmGate root = new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), new FakeConfirmUi(ConfirmUi.Decision.REJECT));
        parentGate = root.forSession(PARENT);
        derivedGate = ConfirmGate.forBrowserChild(parentGate, CHILD);
        parentTools = plugin.createTools(new ToolContext(workspace, null, null, parentGate, null, PARENT));
    }

    @After public void tearDown() {
        BrowserDelegationRegistry.clearForTest();
        ChildBrowserLifecycleHooks.clearForTest();
        session.close();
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

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    /** 这个页签的 CDP 会话上收到过几条命令 */
    private int commandsOn(String targetId) {
        int n = 0;
        String prefix = "S-" + targetId + "|";
        for (String c : fake.commands) if (c.startsWith(prefix)) n++;
        return n;
    }

    /** 这个页签上收到过几条写命令（点击、输入那两类页面脚本） */
    private int writeCommandsOn(String targetId) {
        return fake.evaluatesOn("S-" + targetId, "e.click();") + fake.evaluatesOn("S-" + targetId, "pd.set.call(e,");
    }

    /** 像 ChildOrchestrationFacade 那样登记委托，再像 ToolAssembler 那样把委托和派生门放进工具上下文 */
    private List<Tool> delegatedChildTools() {
        BrowserDelegation delegation = new BrowserDelegation(CHILD, PARENT, null);
        BrowserDelegationRegistry.register(delegation, derivedGate);
        ToolContext tc = new ToolContext(workspace, null, null, derivedGate, null, CHILD);
        tc.setBrowserDelegation(delegation);
        tc.setDelegatedBrowserGate(derivedGate);
        return plugin.createTools(tc);
    }

    /** 父会话先打开自己的页：返回那张页的页签号 */
    private String parentOpens(String url) throws Exception {
        BrowserTabHandle parent = manager.tabHandle(PARENT);
        ToolResult opened = browserIn(parentTools).execute(json("action", "open", "url", url));
        assertTrue(opened.output, opened.ok);
        assertEquals("父会话的页签租约", PARENT, session.leases().ownerOf(parent.targetId()));
        return parent.targetId();
    }

    private static void assertNoLeaseRefusal(ToolResult r, String what) {
        assertTrue(what + "：" + r.output, r.ok);
        assertFalse(what + "不该被当成外人挡回去：" + r.output, r.output.contains(BrowserSession.LEASE_REFUSAL_MARK));
        assertFalse(what + "：" + r.output, r.output.contains("browser_family_busy"));
    }

    @Test public void theDelegatedChildWorksOnTheParentsLeasedTab() throws Exception {
        String page = parentOpens("http://oa.corp/form");
        List<Tool> childTools = delegatedChildTools();

        BrowserTabHandle parent = manager.tabHandle(PARENT), child = manager.tabHandle(CHILD);
        assertNotNull("子句柄仍按子会话号登记", child);
        assertNotSame("子用的是自己的句柄，不是父的那一个", parent, child);
        assertEquals("句柄归属改成父会话", PARENT, child.ownerKey());
        assertEquals("实际下命令的记成子会话", CHILD, child.actorKey());
        assertEquals("先绑到父会话正在用的页", page, child.targetId());
        assertEquals("父句柄没被动", page, parent.targetId());
        assertEquals(PARENT, parent.actorKey());
        assertTrue("家族面板照旧认得出这张页属于这个对话", manager.familyTargetIds(PARENT).contains(page));

        BrowserActionTool action = actionIn(childTools);
        int commandsBefore = commandsOn(page);
        ToolResult snapshot = action.execute(json("action", "ax_snapshot"));
        assertNoLeaseRefusal(snapshot, "子 Agent 看页面");
        assertTrue("命令落在父租约的那一页上", commandsOn(page) > commandsBefore);

        fake.pages.get(page).put("#name", new FakeBrowserCdp.Element("姓名"));
        int writesBefore = writeCommandsOn(page);
        ToolResult typed = action.execute(json("action", "type", "selector", "#name", "value", "张三"));
        assertNoLeaseRefusal(typed, "子 Agent 在父租约的页上输入");
        assertTrue("写命令真的发到了那一页", writeCommandsOn(page) > writesBefore);
        assertEquals("页上的租约还是父会话的", PARENT, session.leases().ownerOf(page));
        assertEquals(page, manager.leasedMirrorTargetId(PARENT));
    }

    @Test public void theBrowserToolsOfADelegatedChildCarryTheDerivedGate() throws Exception {
        parentOpens("http://oa.corp/form");
        List<Tool> childTools = delegatedChildTools();
        for (Tool t : childTools) {
            String name = t.getClass().getSimpleName();
            String gateField = "BrowserBatchTool".equals(name) ? "gate" : "BrowserScreenshotTool".equals(name) ? "confirm" : "confirmGate";
            assertSame(name + " 用的是派生确认门", derivedGate, field(t, gateField));
        }
        for (Tool t : parentTools)
            assertSame(t.getClass().getSimpleName() + "（父会话）用的还是它自己的门", parentGate,
                    field(t, "BrowserBatchTool".equals(t.getClass().getSimpleName()) ? "gate" : "BrowserScreenshotTool".equals(t.getClass().getSimpleName()) ? "confirm" : "confirmGate"));
    }

    @Test public void aDelegatedChildStillCannotTouchAnotherConversationsTab() throws Exception {
        String page = parentOpens("http://oa.corp/form");
        ToolResult otherOpened = browserIn(plugin.createTools(new ToolContext(workspace, null, null, parentGate, null, OTHER)))
                .execute(json("action", "open", "url", "http://oa.corp/other"));
        assertTrue(otherOpened.output, otherOpened.ok);
        BrowserTabHandle other = manager.tabHandle(OTHER);
        String foreign = other.targetId();
        assertNotEquals(page, foreign);
        assertEquals(OTHER, session.leases().ownerOf(foreign));
        fake.pages.get(foreign).put("#name", new FakeBrowserCdp.Element("姓名"));

        BrowserActionTool action = actionIn(delegatedChildTools());
        int before = commandsOn(foreign), leaseCount = session.leases().size();
        ToolResult typed = action.execute(json("action", "type", "selector", "#name", "value", "不该输进去", "targetId", foreign));
        assertFalse(typed.output, typed.ok);
        assertTrue("挡回去的是「没执行」：" + typed.output, typed.noSideEffect);
        assertTrue(typed.output, typed.output.contains("另一个对话的专属页签"));
        assertEquals("假 Chrome：别人的页上一条新命令都没有", before, commandsOn(foreign));

        int clicksBefore = commandsOn(foreign);
        ToolResult clicked = action.execute(json("action", "click", "selector", "#name", "expectedVersion", "v1", "receiptSelector", "#done", "targetId", foreign));
        assertFalse(clicked.output, clicked.ok);
        assertTrue(clicked.noSideEffect);
        assertTrue(clicked.output, clicked.output.contains("另一个对话的专属页签"));
        assertEquals(clicksBefore, commandsOn(foreign));

        assertEquals("Q 的归属没变", OTHER, session.leases().ownerOf(foreign));
        assertEquals("父租约 P 的归属没变", PARENT, session.leases().ownerOf(page));
        assertEquals("租约表没有多也没有少", leaseCount, session.leases().size());
        assertEquals("子句柄还绑在父租约的页上", page, manager.tabHandle(CHILD).targetId());
    }

    @Test public void whenTheParentHasNoLeaseYetTheChildsNewTabIsLeasedToTheParent() throws Exception {
        List<Tool> childTools = delegatedChildTools();
        BrowserTabHandle child = manager.tabHandle(CHILD);
        assertEquals(PARENT, child.ownerKey());
        assertEquals(CHILD, child.actorKey());
        assertFalse("父会话还没有租约页：子句柄先不绑", child.bound());

        ToolResult opened = browserIn(childTools).execute(json("action", "open", "url", "http://oa.corp/a"));
        assertTrue(opened.output, opened.ok);
        String page = child.targetId();
        assertNotEquals("不落共用的默认页签", "P1", page);
        assertEquals("新页的租约 owner 是父会话，不是子会话", PARENT, session.leases().ownerOf(page));
        assertEquals(page, session.leasedTargetForOwner(PARENT));
        assertNull("子会话自己名下没有租约", session.leasedTargetForOwner(CHILD));
        assertEquals(page, manager.leasedMirrorTargetId(PARENT));
        assertEquals(1, session.leases().size());
    }

    @Test public void theSuccessCleanupOfTheChildLeavesTheParentsLeaseAlone() throws Exception {
        String page = parentOpens("http://oa.corp/form");
        fake.pages.get(page).put("#name", new FakeBrowserCdp.Element("姓名"));
        BrowserActionTool childAction = actionIn(delegatedChildTools());
        BrowserTabHandle childHandle = manager.tabHandle(CHILD);
        assertEquals(page, childHandle.targetId());
        assertNoLeaseRefusal(childAction.execute(json("action", "type", "selector", "#name", "value", "第一次")), "子 Agent 先写一笔");
        // 第一批 D2 在 RuntimeConfigurer 里登记的那只钩子：成功终态时放开子会话名下的租约、移走子句柄
        ChildBrowserLifecycleHooks.register(CHILD, (fullChildId, ok) -> { if (ok) manager.releaseTabLease(fullChildId); });

        ChildBrowserLifecycleHooks.fire(CHILD, true);
        BrowserDelegationRegistry.remove(CHILD);

        assertNull("子句柄从登记表移除", manager.tabHandle(CHILD));
        assertFalse("子句柄解绑", childHandle.bound());
        assertEquals("父租约原样保留", PARENT, session.leases().ownerOf(page));
        assertTrue("页本身没有被关", fake.pages.containsKey(page));
        assertEquals(page, manager.leasedMirrorTargetId(PARENT));
        assertEquals("父句柄还绑在这一页", page, manager.tabHandle(PARENT).targetId());
        assertFalse("委托已收回", BrowserDelegationRegistry.hasActiveDelegationForOwner(PARENT));
        assertEquals(0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());

        BrowserActionTool parentAction = actionIn(parentTools);
        assertNoLeaseRefusal(parentAction.execute(json("action", "type", "selector", "#name", "value", "父会话接着写")), "父会话在原来的页上继续动作");
        assertEquals(PARENT, session.leases().ownerOf(page));
    }

    @Test public void aFailedChildKeepsEverythingForTheRetry() throws Exception {
        String page = parentOpens("http://oa.corp/form");
        delegatedChildTools();
        // 第一批的规矩：失败、超时、取消都不通知钩子（钩子留着供续跑）
        ChildBrowserLifecycleHooks.register(CHILD, (fullChildId, ok) -> { if (ok) manager.releaseTabLease(fullChildId); });
        ChildBrowserLifecycleHooks.fire(CHILD, false);
        assertNotNull("子句柄还在", manager.tabHandle(CHILD));
        assertEquals("子句柄还绑在父租约的页上", page, manager.tabHandle(CHILD).targetId());
        assertEquals(PARENT, session.leases().ownerOf(page));
        assertEquals("失败不触发清理", 1, ChildBrowserLifecycleHooks.sizeForTest());
    }

    @Test public void withoutADelegationTheChildKeepsItsOwnIndependentLease() throws Exception {
        String page = parentOpens("http://oa.corp/form");
        // 开关关着、或者不是内置的 browser 子 Agent：工具上下文里没有委托，句柄归子会话自己
        List<Tool> childTools = plugin.createTools(new ToolContext(workspace, null, null, derivedGate, null, CHILD));
        BrowserTabHandle child = manager.tabHandle(CHILD);
        assertEquals(CHILD, child.ownerKey());
        assertEquals("actor 就是它自己", CHILD, child.actorKey());
        assertFalse(child.bound());

        ToolResult opened = browserIn(childTools).execute(json("action", "open", "url", "http://oa.corp/child"));
        assertTrue(opened.output, opened.ok);
        String own = child.targetId();
        assertNotEquals(page, own);
        assertEquals("各用各的页签", CHILD, session.leases().ownerOf(own));
        assertEquals(PARENT, session.leases().ownerOf(page));
        assertEquals(page, session.leasedTargetForOwner(PARENT));
        assertEquals(own, session.leasedTargetForOwner(CHILD));

        // 它去碰父会话的页：按原来的严格隔离挡回去，一条命令都不发
        int before = commandsOn(page);
        ToolResult typed = actionIn(childTools).execute(json("action", "type", "selector", "#name", "value", "越界", "targetId", page));
        assertFalse(typed.output, typed.ok);
        assertTrue(typed.noSideEffect);
        assertEquals(before, commandsOn(page));
    }
}
