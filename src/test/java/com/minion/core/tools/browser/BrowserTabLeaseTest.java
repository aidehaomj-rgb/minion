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
 * 页签租约（浏览器对标优化 P0-1，2026-12-25）：每个对话第一次用浏览器时拿到自己的专属页签，不再绑所有对话共用的那个；
 * 别的对话的专属页签不能切过去、不能关；绑着的页签没了之后下一次另建，不落回别人的页签；
 * 开关关掉完整回到 2.4.40。内存里的假浏览器，不连网络、不弹窗口。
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

    @Test public void aReadOnlyFirstCallStaysOnTheSharedTabAndTheFirstPageChangeMovesToItsOwnTab() throws Exception {
        BrowserTabHandle c = conversation("sess-C");
        ToolResult status = new BrowserTool(manager, c).execute(json("action", "status"));
        assertTrue(status.output, status.ok);
        assertTrue(c.bound());
        assertEquals("只读调用先临时落在共用的默认页签上", "P1", c.targetId());
        assertTrue(c.provisional());
        assertEquals("只读调用不专门建页签", 1, fake.pages.size());
        assertEquals(0, session.leases().size());
        ToolResult opened = open(c, "http://oa.corp/c");
        assertTrue(opened.output, opened.ok);
        assertNotEquals("第一次要改页面：换到自己的专属页签", "P1", c.targetId());
        assertFalse(c.provisional());
        assertEquals("sess-C", session.leases().ownerOf(c.targetId()));
        assertEquals(1, session.leases().size());
    }

    @Test public void theFirstPageActionBasedOnTheSharedTabIsRefusedWithGuidanceAndNothingIsSent() throws Exception {
        BrowserTabHandle d = conversation("sess-D");
        BrowserActionTool tool = new BrowserActionTool(manager, workspace, d, null);
        ToolResult peek = tool.execute(json("action", "status"));   // 先看了一眼：临时落在共用的默认页签上（空白页）
        assertTrue(peek.output, peek.ok);
        assertEquals("P1", d.targetId());
        ToolResult r = asPageChange(() -> tool.execute(json("action", "type", "selector", "#name", "value", "不该输进去")));
        assertFalse(r.ok);
        assertTrue("挡回去的是「没执行」", r.noSideEffect);
        assertTrue(r.output, r.output.contains("专属页签") && r.output.contains("没有执行") && r.output.contains("重新观察"));
        assertNotEquals("句柄已经指到它自己的专属页签上（空白页）", "P1", d.targetId());
        assertEquals("没有往任何页面上发输入", 0, fake.count("Input.insertText"));
        ToolResult moved = new BrowserTool(manager, d).execute(json("action", "status"));
        assertTrue(moved.output, moved.ok);
        assertTrue(moved.output, moved.output.contains("about:blank"));
        ToolResult after = new BrowserTool(manager, d).execute(json("action", "status"));
        assertTrue(after.output, after.ok);
        assertEquals("之后的调用都在自己的页签上", d.targetId(), session.leases().targetOf("sess-D"));
    }

    @Test public void aLeasedTabThatWasClosedMakesTheNextUseOpenANewOneNotAnotherConversationsTab() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        String asTab = a.targetId(), bsTab = b.targetId();
        fake.closePage(asTab);
        ToolResult gone = open(a, "http://oa.corp/a2");
        assertFalse(gone.output, gone.ok);
        assertTrue(gone.output, gone.output.contains("标签页不存在"));
        assertFalse("绑着的页签没了：句柄解绑", a.bound());
        assertNull("它的租约作废", session.leases().ownerOf(asTab));
        ToolResult again = open(a, "http://oa.corp/a2");
        assertTrue(again.output, again.ok);
        assertNotEquals("不落回别人（B）的页签", bsTab, a.targetId());
        assertNotEquals("也不落回共用的默认页签", "P1", a.targetId());
        assertEquals("sess-A", session.leases().ownerOf(a.targetId()));
        assertEquals("B 的页签、B 的租约原样不动", bsTab, b.targetId());
        assertEquals("sess-B", session.leases().ownerOf(bsTab));
        assertEquals("http://oa.corp/a2", fake.pages.get(a.targetId()).url);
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
        // 自己的页签自己照常
        assertTrue(session.switchTab(asTab, asTab).contains("已切换标签页"));
        assertTrue(session.closeTab(asTab, asTab).contains("已关闭标签页"));
    }

    @Test public void reachingTheLeaseCapFallsBackToTheSharedTabWithoutStealingAnyones() throws Exception {
        manager.config().maxTabLeases = 2;
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B"), c = conversation("sess-C");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        ToolResult third = open(c, "http://oa.corp/c");
        assertTrue(third.output, third.ok);
        assertEquals("到上限了：沿用共用的默认页签（2.4.40 的行为）", "P1", c.targetId());
        assertEquals(2, session.leases().size());
        assertEquals("sess-A", session.leases().ownerOf(a.targetId()));
        assertEquals("sess-B", session.leases().ownerOf(b.targetId()));
        assertEquals("http://oa.corp/c", fake.pages.get("P1").url);
        assertEquals("没有多开页签", 3, fake.pages.size());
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
        a.bind(extra);   // 工具层 switch_tab 之后照常做的这一步
        ToolResult status = new BrowserTool(manager, a).execute(json("action", "status"));
        assertTrue(status.output, status.ok);
        assertEquals("之后的调用落在切过去的页签上", extra, a.targetId());
        assertEquals("sess-A", session.leases().ownerOf(extra));
        assertNull("换页签就是换租约：原来那个让出来", session.leases().ownerOf(asTab));
        assertEquals(1, session.leases().size());
    }

    @Test public void switchTabTouchingTheSharedTabIsStillThereBehindTheRollbackSwitch() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        manager.config().tabLeaseAutoCreate = false;
        manager.config().switchTabTouchGlobalCurrent = true;
        assertTrue(open(a, "http://oa.corp/a").ok);
        String extra = session.createTab("http://oa.corp/x");
        assertTrue(session.switchTab(extra, "P1").contains("已切换标签页"));
        assertEquals("回退开关：和 2.4.40 一样改了共用的默认页签", extra, session.sharedDefaultTabId());
    }

    @Test public void panelUserActionsAreNeverRefusedByTheFreshTabGuard() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        // 面板上用户亲手点的（不带执行守卫的标记）：和 2.4.40 一样落在当前的页签上，不会被「第一次使用浏览器」那句挡下
        ToolResult out = session.asUser(() -> session.withHandle(a, () -> ToolResult.success(session.pageInfo())));
        assertTrue(out.output, out.ok);
        assertTrue(a.bound());
        assertFalse("没有那句拒绝", out.output.contains("专属页签"));
        assertEquals(1, fake.pages.size());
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

    @Test public void aDirectCallWithoutTheGuardsMarkBindsLikeBeforeWithoutOpeningATab() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        BrowserActionTool tool = new BrowserActionTool(manager, workspace, a, null);
        // 不经执行守卫、也没设标记的直接调用（固定会话的用法、测试）：和 2.4.40 一样绑在当前的页签上，不建专属页签、不拒绝
        ToolResult first = tool.execute(json("action", "click", "selector", "#submit", "expectedVersion", "v1", "receiptSelector", "#done"));
        assertTrue(a.bound());
        assertEquals("P1", a.targetId());
        assertTrue(a.provisional());
        assertEquals(1, fake.pages.size());
        assertEquals(0, session.leases().size());
        assertFalse("没有「第一次使用浏览器」的那句拒绝", first.output.contains("专属页签"));
    }

    @Test public void aPageTheUserAlreadyOpenedOnTheSharedTabIsClaimedNotAbandoned() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        ToolResult peek = new BrowserTool(manager, a).execute(json("action", "status"));   // 先看了一眼：临时落在共用的默认页签上
        assertTrue(peek.output, peek.ok);
        assertEquals("P1", a.targetId());
        // 用户在面板的地址栏里给这个对话打开了页面（面板上亲手点的：不带标记）
        fake.pages.get("P1").domNodes = 40;
        fake.pages.get("P1").bodyText = "待办列表";
        String opened = session.asUser(() -> session.withHandle(a, () -> session.open("http://oa.corp/todo")));
        assertTrue(opened, opened.contains("已打开"));
        assertEquals("P1", a.targetId());
        assertEquals(0, session.leases().size());
        // 模型第一次要改页面：认领这个已经打开页面的页签，不另开空白页、也不拒绝
        BrowserActionTool tool = new BrowserActionTool(manager, workspace, a, null);
        ToolResult acted = asPageChange(() -> tool.execute(json("action", "status")));
        assertTrue(acted.output, acted.ok);
        assertEquals("还在用户打开的那个页签上", "P1", a.targetId());
        assertFalse(a.provisional());
        assertEquals("sess-A", session.leases().ownerOf("P1"));
        assertEquals("http://oa.corp/todo", fake.pages.get("P1").url);
        assertEquals("认领的不是新建：租约就是这一张", 1, session.leases().size());
        assertEquals(1, fake.pages.size() - 1);   // 另外那一个是给后面的对话另挑的共用默认页签
        // 它成了这个对话的专属页签：别的对话切不过来、后来的对话各拿各的
        BrowserTabHandle b = conversation("sess-B");
        assertTrue(open(b, "http://oa.corp/b").ok);
        assertNotEquals("P1", b.targetId());
        try { session.switchTab("P1", b.targetId()); fail("别的对话切不过来"); }
        catch (IOException refused) { assertRefused(refused, "另一个对话的专属页签"); }
        // 被认领的那个页签不再当所有对话共用的默认页签：另挑了（或新开了）一个没被租的
        assertTrue(session.sharedDefaultTabId(), !session.sharedDefaultTabId().isEmpty() && !"P1".equals(session.sharedDefaultTabId()));
        assertNull(session.leases().ownerOf(session.sharedDefaultTabId()));
    }

    @Test public void atTheLeaseCapAFallbackStaysOnTheSharedTabAndNeverOnAnotherConversationsTab() throws Exception {
        manager.config().maxTabLeases = 1;
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        String asTab = a.targetId();
        assertTrue(open(b, "http://oa.corp/b").ok);   // 到上限了：b 沿用所有对话共用的默认页签（2.4.40 的行为）
        assertEquals("P1", b.targetId());
        assertEquals("http://oa.corp/b", fake.pages.get("P1").url);
        assertNull("共用的默认页签不登记成谁的租约", session.leases().ownerOf("P1"));
        assertEquals("a 的页签、a 的租约原样不动", "http://oa.corp/a", fake.pages.get(asTab).url);
        assertEquals("sess-A", session.leases().ownerOf(asTab));
        assertEquals(1, session.leases().size());
    }
}
