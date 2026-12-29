package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 页签租约（浏览器对标优化 P0-1，2026-12-25；2026-12-30 收紧成严格隔离）：每个对话从第一次调用起只在自己的专属页签上操作
 * （只读调用也一样，不落所有对话共用的那个页签）；别的对话的专属页签不能切、不能关、不能显式指定；用户自己打开的页面不被自动认领；
 * 名额满了 / 不自动新建时直接拒绝，绝不退回共用页签；开关关掉完整回到 2.4.40。内存里的假浏览器，不连网络、不弹窗口。
 */
public class BrowserTabLeaseTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FakeBrowserCdp fake;
    private BrowserSession session;
    private BrowserManager manager;
    private Workspace workspace;
    private Path root;

    @Before public void setUp() throws Exception {
        root = tmp.newFolder("ws").toPath();
        workspace = new Workspace(root.toString());
        fake = new FakeBrowserCdp("P1");
        session = fake.session();
        manager = FakeBrowserCdp.manager(session);
    }

    @After public void tearDown() { session.close(); }

    private BrowserTabHandle conversation(String sessionId) {
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.bindTabHandle(sessionId, handle);
        return handle;
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    private static JsonObject open(String url) { return json("action", "open", "url", url); }

    private ToolResult open(BrowserTabHandle handle, String url) { return new BrowserTool(manager, handle).execute(open(url)); }

    /** 像执行守卫那样给这次调用标上「会改页面」（守卫在工具执行之前设、执行完清掉）；直接调工具是没有标记的 */
    private ToolResult asPageChange(java.util.concurrent.Callable<ToolResult> call) throws Exception {
        Boolean was = BrowserCallContext.readOnly(Boolean.FALSE);
        try { return call.call(); }
        finally { BrowserCallContext.readOnly(was); }
    }

    private static void assertRefused(IOException refused, String... words) {
        assertTrue(refused.getMessage(), refused instanceof BrowserSession.NotDispatched);
        for (String word : words) assertTrue(refused.getMessage(), refused.getMessage().contains(word));
    }

    @Test public void twoConversationsGetTheirOwnTabsAndTheSharedTabStaysShared() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        ToolResult first = open(a, "http://oa.corp/a"), second = open(b, "http://oa.corp/b");
        assertTrue(first.output, first.ok);
        assertTrue(second.output, second.ok);
        assertNotEquals("两个对话第一次打开页面，落在不同的页签上", a.targetId(), b.targetId());
        assertNotEquals("P1", a.targetId());
        assertNotEquals("P1", b.targetId());
        assertEquals("sess-A", session.leases().ownerOf(a.targetId()));
        assertEquals("sess-B", session.leases().ownerOf(b.targetId()));
        assertNull("共用的默认页签不归任何对话", session.leases().ownerOf("P1"));
        assertEquals(2, session.leases().size());
        assertEquals("所有对话共用的默认页签没被谁改走", "P1", session.sharedDefaultTabId());
        assertEquals("各自打开的页面落在各自的页签上", "http://oa.corp/a", fake.pages.get(a.targetId()).url);
        assertEquals("http://oa.corp/b", fake.pages.get(b.targetId()).url);
        assertEquals("共用的默认页签没被导航", "about:blank", fake.pages.get("P1").url);
        assertEquals(3, fake.pages.size());
    }

    @Test public void aReadOnlyFirstCallAlreadyGetsItsOwnTabAndNeverTheSharedOne() throws Exception {
        BrowserTabHandle c = conversation("sess-C");
        ToolResult status = new BrowserTool(manager, c).execute(json("action", "status"));
        assertTrue(status.output, status.ok);
        assertTrue(c.bound());
        String own = c.targetId();
        assertNotEquals("只读调用也落在自己的专属页签上，不落共用的默认页签", "P1", own);
        assertFalse("没有「临时落在共用页签上」这回事", c.provisional());
        assertEquals("sess-C", session.leases().ownerOf(own));
        assertEquals(1, session.leases().size());
        assertEquals("只读调用就已经建了专属页签", 2, fake.pages.size());
        assertEquals("共用的默认页签没被动过", "about:blank", fake.pages.get("P1").url);
        ToolResult opened = open(c, "http://oa.corp/c");
        assertTrue(opened.output, opened.ok);
        assertEquals("要改页面时还在自己的页签上", own, c.targetId());
        assertFalse(c.provisional());
        assertEquals("sess-C", session.leases().ownerOf(c.targetId()));
        assertEquals(1, session.leases().size());
    }

    @Test public void theFirstPageActionOnAFreshDedicatedTabIsRefusedWithGuidanceAndNothingIsSent() throws Exception {
        BrowserTabHandle d = conversation("sess-D");
        BrowserActionTool tool = new BrowserActionTool(manager, workspace, d, null);
        // 第一条就是改页面的动作：它依据的是别的页签上的观察——先给这个对话建专属页签（空白页），这次不执行
        ToolResult r = asPageChange(() -> tool.execute(json("action", "type", "selector", "#name", "value", "不该输进去")));
        assertFalse(r.ok);
        assertTrue("挡回去的是「没执行」", r.noSideEffect);
        assertTrue(r.output, r.output.contains("专属页签") && r.output.contains("没有执行") && r.output.contains("重新观察"));
        assertNotEquals("句柄已经指到它自己的专属页签上（空白页）", "P1", d.targetId());
        assertEquals("sess-D", session.leases().ownerOf(d.targetId()));
        assertEquals("没有往任何页面上发输入", 0, fake.count("Input.insertText"));
        assertEquals("共用的默认页签没被动过", "about:blank", fake.pages.get("P1").url);
        ToolResult moved = new BrowserTool(manager, d).execute(json("action", "status"));
        assertTrue(moved.output, moved.ok);
        assertTrue(moved.output, moved.output.contains("about:blank"));
        ToolResult after = new BrowserTool(manager, d).execute(json("action", "status"));
        assertTrue(after.output, after.ok);
        assertEquals("之后的调用都在自己的页签上", d.targetId(), session.leases().targetOf("sess-D"));
        assertEquals("没有再开第二个页签", 2, fake.pages.size());
    }

    @Test public void aLeasedTabThatWasClosedMakesTheNextUseOpenANewOneNotAnotherConversationsTab() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        String asTab = a.targetId(), bsTab = b.targetId();
        fake.closePage(asTab);
        assertNull("页签关了，它的租约立刻作废", session.leases().ownerOf(asTab));
        // 绑着的页签没了：下一次调用直接另建专属页签（不再先报一次「标签页不存在」），不落回别人的页签、也不落回共用页签
        ToolResult again = open(a, "http://oa.corp/a2");
        assertTrue(again.output, again.ok);
        assertNotEquals("不落回别人（B）的页签", bsTab, a.targetId());
        assertNotEquals("也不落回共用的默认页签", "P1", a.targetId());
        assertEquals("sess-A", session.leases().ownerOf(a.targetId()));
        assertEquals("B 的页签、B 的租约原样不动", bsTab, b.targetId());
        assertEquals("sess-B", session.leases().ownerOf(bsTab));
        assertEquals("http://oa.corp/a2", fake.pages.get(a.targetId()).url);
        assertEquals("没有多开：旧页签已经不在了", 3, fake.pages.size());
    }

    @Test public void switchTabAndCloseTabOnAnotherConversationsTabAreRefusedAndThatTabStays() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        String asTab = a.targetId(), bsTab = b.targetId();
        try { session.switchTab(bsTab, asTab); fail("切到别人的专属页签不该做成"); }
        catch (IOException refused) { assertRefused(refused, "另一个对话的专属页签", "未执行"); }
        try { session.closeTab(bsTab, asTab); fail("关别人的专属页签不该做成"); }
        catch (IOException refused) { assertRefused(refused, "另一个对话的专属页签", "未执行"); }
        try { session.withHandle(a, bsTab, () -> "touched"); fail("显式 targetId 改绑到别人的专属页签不该做成"); }
        catch (IOException refused) { assertRefused(refused, "另一个对话的专属页签"); }
        try { session.switchTab(bsTab, null); fail("没带调用方身份也一样挡"); }
        catch (IOException refused) { assertRefused(refused, "另一个对话的专属页签"); }
        assertNotNull("对方的页签还在", fake.pages.get(bsTab));
        assertEquals("A 的句柄还指着它自己的页签", asTab, a.targetId());
        assertEquals("共用的默认页签没被谁改走", "P1", session.sharedDefaultTabId());
        // 没有会话号的调用不能冒充租约持有者：A 自己的页签也不让碰（严格隔离只认调用自己带的会话号）
        try { session.switchTab(asTab, null); fail("没有会话号的调用不该切到租约页签上"); }
        catch (IOException refused) { assertRefused(refused, "另一个对话的专属页签", "未执行"); }
        try { session.closeTab(asTab, null); fail("没有会话号的调用不该关租约页签"); }
        catch (IOException refused) { assertRefused(refused, "另一个对话的专属页签", "未执行"); }
        assertNotNull("A 的页签还在", fake.pages.get(asTab));
        // 带上自己的身份：自己的页签自己照常
        assertTrue(session.asToolOwner("sess-A", () -> session.switchTab(asTab, asTab)).contains("已切换标签页"));
        assertTrue(session.asToolOwner("sess-A", () -> session.closeTab(asTab, asTab)).contains("已关闭标签页"));
        assertNull("页签关了，租约跟着作废", session.leases().ownerOf(asTab));
    }

    @Test public void reachingTheLeaseCapRefusesTheThirdConversationWithoutTouchingAnyTab() throws Exception {
        manager.config().maxTabLeases = 2;
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B"), c = conversation("sess-C");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        String asTab = a.targetId(), bsTab = b.targetId();
        ToolResult third = open(c, "http://oa.corp/c");
        assertFalse(third.output, third.ok);
        assertTrue("挡回去的是「没执行」", third.noSideEffect);
        assertTrue(third.output, third.output.contains("页签隔离") && third.output.contains("上限") && third.output.contains("未执行"));
        assertFalse("没有自己的页签：句柄不绑到任何页签上", c.bound());
        assertEquals(2, session.leases().size());
        assertEquals("sess-A", session.leases().ownerOf(asTab));
        assertEquals("sess-B", session.leases().ownerOf(bsTab));
        assertEquals("共用的默认页签没被导航", "about:blank", fake.pages.get("P1").url);
        assertEquals("A、B 的页签原样不动", "http://oa.corp/a", fake.pages.get(asTab).url);
        assertEquals("http://oa.corp/b", fake.pages.get(bsTab).url);
        assertEquals("没有多开页签", 3, fake.pages.size());
        // 只读调用也一样被拒：读也只读自己的页签
        ToolResult status = new BrowserTool(manager, c).execute(json("action", "status"));
        assertFalse(status.output, status.ok);
        assertTrue(status.output, status.output.contains("上限"));
        assertFalse(c.bound());
        // 名额放出来之后照常
        manager.releaseTabLease("sess-A");
        ToolResult after = open(c, "http://oa.corp/c");
        assertTrue(after.output, after.ok);
        assertNotEquals("P1", c.targetId());
        assertNotEquals(asTab, c.targetId());
        assertNotEquals(bsTab, c.targetId());
        assertEquals("sess-C", session.leases().ownerOf(c.targetId()));
        assertEquals("http://oa.corp/c", fake.pages.get(c.targetId()).url);
    }

    @Test public void switchesOffRestoreTheBaseline() throws Exception {
        manager.config().tabLeaseAutoCreate = false;
        manager.config().tabLeaseEnforced = false;
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        assertEquals("2.4.40：都绑当时的默认页签", "P1", a.targetId());
        assertEquals("P1", b.targetId());
        assertEquals("后一个对话把同一个页签导航走了", "http://oa.corp/b", fake.pages.get("P1").url);
        assertEquals(0, session.leases().size());
        fake.addPage("P9", "http://oa.corp/other");
        assertTrue(session.switchTab("P9", "P1").contains("已切换标签页"));
        assertTrue(session.closeTab("P9", "P1").contains("已关闭标签页"));
    }

    @Test public void aRebuiltHandleKeepsTheConversationsTabWhenAskedTo() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        String asTab = a.targetId();
        BrowserTabHandle rebuilt = conversation("sess-A");   // 工具注册表重建：换了一个新句柄
        assertTrue(open(rebuilt, "http://oa.corp/a3").ok);
        assertEquals("原来登记的租约页签还认", asTab, rebuilt.targetId());
        assertEquals(1, session.leases().size());
        assertEquals("http://oa.corp/a3", fake.pages.get(asTab).url);
    }

    @Test public void notKeepingTheLeaseOnRebindOpensAFreshTab() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        String asTab = a.targetId();
        manager.config().preserveLeaseOnRebind = false;
        BrowserTabHandle rebuilt = conversation("sess-A");
        assertTrue(open(rebuilt, "http://oa.corp/a4").ok);
        assertNotEquals("不保留租约：重新建一个", asTab, rebuilt.targetId());
        assertEquals("sess-A", session.leases().ownerOf(rebuilt.targetId()));
        assertNull(session.leases().ownerOf(asTab));
        assertEquals(1, session.leases().size());
    }

    @Test public void switchTabMovesOnlyTheCallersContextAndTheLeaseFollowsTheHandle() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        String asTab = a.targetId();
        String extra = session.createTab("http://oa.corp/x");
        String out = session.switchTab(extra, asTab);
        assertTrue(out, out.contains("已切换标签页") && out.contains("http://oa.corp/x"));
        assertEquals("所有对话共用的默认页签没被 switchTab 改走", "P1", session.sharedDefaultTabId());
        assertEquals("不带句柄的用法在同一条线程上跟着切过去的页签（和 2.4.40 在同一个线程上的表现一样）", extra, session.currentTabId());
        assertNull("调用方还没把句柄绑过去：页签不算它的", session.leases().ownerOf(extra));
        session.bindHandleAndLease(a, extra);   // 工具层 switch_tab 之后照常做的这一步：认领和绑句柄一起做
        assertEquals("sess-A", session.leases().ownerOf(extra));
        assertNull("换页签就是换租约：原来那个让出来", session.leases().ownerOf(asTab));
        assertEquals(1, session.leases().size());
        ToolResult status = new BrowserTool(manager, a).execute(json("action", "status"));
        assertTrue(status.output, status.ok);
        assertEquals("之后的调用落在切过去的页签上", extra, a.targetId());
        // 绕过租约直接改绑句柄（面板旧下拉、别处的 handle.bind）不再算数：句柄指着不在自己租约表里的页签，下一次调用被挡回去并解绑
        BrowserTabHandle raw = conversation("sess-R");
        assertTrue(open(raw, "http://oa.corp/r").ok);
        String rsTab = raw.targetId();
        raw.bind(extra);
        ToolResult refused = new BrowserTool(manager, raw).execute(json("action", "status"));
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("页签隔离") && refused.output.contains("未执行"));
        assertFalse("句柄已解绑", raw.bound());
        assertEquals("A 的租约没被动", "sess-A", session.leases().ownerOf(extra));
        ToolResult again = new BrowserTool(manager, raw).execute(json("action", "status"));
        assertTrue(again.output, again.ok);
        assertEquals("重新发起后回到自己的专属页签", rsTab, raw.targetId());
        assertEquals("sess-R", session.leases().ownerOf(rsTab));
    }

    @Test public void switchTabTouchingTheSharedTabIsStillThereBehindTheRollbackSwitch() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        manager.config().tabLeaseAutoCreate = false;
        manager.config().switchTabTouchGlobalCurrent = true;
        // 严格隔离 + 不自动新建：这个对话还没有自己的页签，先拒绝（不落共用页签）；显式 new_tab / switch_tab 之后才有
        ToolResult refused = open(a, "http://oa.corp/a");
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("页签隔离") && refused.output.contains("tabLeaseAutoCreate=false"));
        assertFalse(a.bound());
        assertEquals("共用的默认页签没被导航", "about:blank", fake.pages.get("P1").url);
        assertEquals(1, fake.pages.size());
        String extra = session.createTab("http://oa.corp/x");
        assertTrue(session.asToolOwner("sess-A", () -> session.switchTab(extra, "P1")).contains("已切换标签页"));
        assertEquals("回退开关：和 2.4.40 一样改了共用的默认页签", extra, session.sharedDefaultTabId());
        assertEquals("显式切换登记成自己的专属页签", "sess-A", session.leases().ownerOf(extra));
    }

    @Test public void panelUserActionsAreNeverRefusedByTheFreshTabGuard() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        // 面板上用户亲手点的（不带执行守卫的标记）：和 2.4.40 一样落在当前的页签上，不会被「第一次使用浏览器」那句挡下；
        // 也不因此把页签绑给这个对话、登记成租约——用户自己开的页面留给用户
        ToolResult out = session.asUser(() -> session.withHandle(a, () -> ToolResult.success(session.pageInfo())));
        assertTrue(out.output, out.ok);
        assertFalse("用户亲手点的：不绑句柄", a.bound());
        assertEquals(0, session.leases().size());
        assertFalse("没有那句拒绝", out.output.contains("专属页签"));
        assertEquals(1, fake.pages.size());
        // 模型用起来之后：用户再点，落在模型自己的专属页签上
        assertTrue(open(a, "http://oa.corp/a").ok);
        String own = a.targetId();
        ToolResult after = session.asUser(() -> session.withHandle(a, () -> ToolResult.success(session.pageInfo())));
        assertTrue(after.output, after.ok);
        assertEquals(own, a.targetId());
        assertEquals(1, session.leases().size());
    }

    @Test public void aDangerousClickOnAFreshTabIsRefusedButTheModelCanObserveAndActAfterwards() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        ConfirmGate gate = new ConfirmGate(com.minion.core.config.Config.load(tmp.newFolder("cfg").toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        BrowserActionTool tool = new BrowserActionTool(manager, workspace, a, gate);
        ToolResult refused = asPageChange(() -> tool.execute(json("action", "click", "selector", "#submit", "expectedVersion", "v1", "receiptSelector", "#done")));
        assertFalse(refused.ok);
        assertTrue(refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("专属页签"));
        ToolResult opened = open(a, "http://oa.corp/form");
        assertTrue("导航是照常往下走的: " + opened.output, opened.ok);
        assertTrue(opened.output.contains("targetId"));
    }


    // ==================== 调用会不会改页面：标记说了算 ====================

    @Test public void aDirectCallWithoutTheGuardsMarkStillGetsItsOwnTabAndIsNotRefused() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        BrowserActionTool tool = new BrowserActionTool(manager, workspace, a, null);
        // 不经执行守卫、也没设标记的直接调用（固定会话的用法、测试）：不被「第一次使用浏览器」那句挡下，但页签照样是这个对话自己的
        ToolResult first = tool.execute(json("action", "click", "selector", "#submit", "expectedVersion", "v1", "receiptSelector", "#done"));
        assertTrue(a.bound());
        assertNotEquals("不落共用的默认页签", "P1", a.targetId());
        assertFalse(a.provisional());
        assertEquals("sess-A", session.leases().ownerOf(a.targetId()));
        assertEquals(2, fake.pages.size());
        assertFalse("没有「第一次使用浏览器」的那句拒绝", first.output.contains("专属页签"));
    }

    @Test public void aPageTheUserAlreadyOpenedOnTheSharedTabIsNeverClaimedByTheConversation() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        // 用户在面板的地址栏里给这个对话打开了页面（面板上亲手点的：不带标记）
        fake.pages.get("P1").domNodes = 40;
        fake.pages.get("P1").bodyText = "待办列表";
        String opened = session.asUser(() -> session.withHandle(a, () -> session.open("http://oa.corp/todo")));
        assertTrue(opened, opened.contains("已打开"));
        assertEquals("用户打开的页面在共用的默认页签上", "http://oa.corp/todo", fake.pages.get("P1").url);
        assertFalse("用户亲手开的页签不被绑给这个对话", a.bound());
        assertEquals(0, session.leases().size());
        // 模型第一次调用：另开自己的专属页签，不认领用户打开的那一页
        ToolResult acted = new BrowserTool(manager, a).execute(json("action", "status"));
        assertTrue(acted.output, acted.ok);
        assertNotEquals("不落在用户打开的那个页签上", "P1", a.targetId());
        assertFalse(a.provisional());
        assertEquals("sess-A", session.leases().ownerOf(a.targetId()));
        assertNull("用户打开的那一页不归任何对话", session.leases().ownerOf("P1"));
        assertEquals("用户打开的那一页原样", "http://oa.corp/todo", fake.pages.get("P1").url);
        assertEquals("租约只有模型自己那一张", 1, session.leases().size());
        assertEquals(2, fake.pages.size());
        // 后来的对话也不自动认领它
        BrowserTabHandle b = conversation("sess-B");
        assertTrue(open(b, "http://oa.corp/b").ok);
        assertNotEquals("P1", b.targetId());
        assertNull(session.leases().ownerOf("P1"));
        // 模型自己显式 switch_tab 到它，才登记成自己的专属页签
        ToolResult switched = new BrowserActionTool(manager, workspace, b, null).execute(json("action", "switch_tab", "targetId", "P1"));
        assertTrue(switched.output, switched.ok);
        assertEquals("P1", b.targetId());
        assertEquals("sess-B", session.leases().ownerOf("P1"));
        // 登记之后别的对话切不过来；被登记的那个页签不再当所有对话共用的默认页签
        try { session.asToolOwner("sess-A", () -> session.switchTab("P1", a.targetId())); fail("别的对话切不过来"); }
        catch (IOException refused) { assertRefused(refused, "另一个对话的专属页签"); }
        assertTrue(session.sharedDefaultTabId(), !session.sharedDefaultTabId().isEmpty() && !"P1".equals(session.sharedDefaultTabId()));
        assertNull(session.leases().ownerOf(session.sharedDefaultTabId()));
    }

    @Test public void atTheLeaseCapTheSecondConversationIsRefusedAndNeverLandsOnTheSharedOrTheOtherTab() throws Exception {
        manager.config().maxTabLeases = 1;
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        String asTab = a.targetId();
        ToolResult second = open(b, "http://oa.corp/b");   // 到上限了：拒绝，不落共用的默认页签、也不落 A 的页签
        assertFalse(second.output, second.ok);
        assertTrue("挡回去的是「没执行」", second.noSideEffect);
        assertTrue(second.output, second.output.contains("页签隔离") && second.output.contains("上限") && second.output.contains("未执行"));
        assertFalse(b.bound());
        assertEquals("共用的默认页签没被导航", "about:blank", fake.pages.get("P1").url);
        assertNull("共用的默认页签不登记成谁的租约", session.leases().ownerOf("P1"));
        assertEquals("a 的页签、a 的租约原样不动", "http://oa.corp/a", fake.pages.get(asTab).url);
        assertEquals("sess-A", session.leases().ownerOf(asTab));
        assertEquals(1, session.leases().size());
        // 显式 new_tab 也一样：先拒绝，不先建出页签
        int createdBefore = fake.count("Target.createTarget");
        ToolResult newTab = new BrowserActionTool(manager, workspace, b, null).execute(json("action", "new_tab", "value", "http://oa.corp/b2"));
        assertFalse(newTab.output, newTab.ok);
        assertTrue(newTab.output, newTab.output.contains("上限"));
        assertEquals("没有建出新页签", createdBefore, fake.count("Target.createTarget"));
        assertEquals(2, fake.pages.size());
        // 已经有名额的对话不受上限影响：换页签、关自己的页签照常
        assertTrue(session.asToolOwner("sess-A", () -> session.closeTab(asTab, asTab)).contains("已关闭标签页"));
        assertTrue(open(b, "http://oa.corp/b").ok);
        assertNotEquals("P1", b.targetId());
        assertEquals("sess-B", session.leases().ownerOf(b.targetId()));
    }
}
