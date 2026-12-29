package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 面板「接管 / 继续」的内核（浏览器对标优化 P0-6，2026-12-25）：点「接管」不拿会话大锁、立刻生效，正在等的循环马上停；
 * 只停被接管那个对话（browser.userTakeoverScope=sessionTabs）；面板按真实状态分流恢复——没接管不报错、
 * 登录暂停由人核对后解开、结果不确定的动作要用户亲手选已生效 / 未生效。模型那条 resume 的规矩（userConfirmed + resumeToken）不松。
 * 内存里的假浏览器，不连网络、不弹窗口。
 */
public class BrowserPanelTakeoverTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String IDLE = "IDLE", USER_TAKEOVER = "USER_TAKEOVER", PAUSED_LOGIN = "PAUSED_LOGIN",
            UNCERTAIN_WRITE = "UNCERTAIN_WRITE", PAUSED_OTHER = "PAUSED_OTHER";

    private FakeBrowserCdp fake;
    private BrowserSession session;
    private BrowserManager manager;
    private BrowserTabHandle a, b;
    private ExecutorService pool;

    @Before public void setUp() throws Exception {
        fake = new FakeBrowserCdp("P1");
        session = fake.session();
        session.navigationWaitMs = 2000;
        manager = FakeBrowserCdp.manager(session);
        a = conversation("sess-A");
        b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        pool = Executors.newFixedThreadPool(3);
    }

    @After public void tearDown() { pool.shutdownNow(); session.close(); }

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

    private static JsonObject refresh() { return json("action", "refresh"); }

    private ToolResult act(BrowserTabHandle handle, JsonObject args) { return new BrowserTool(manager, handle).execute(args); }

    private ToolResult open(BrowserTabHandle handle, String url) { return act(handle, open(url)); }

    private JsonObject status(String sessionId) { return manager.panelTakeoverStatus(sessionId); }

    private JsonObject resume(String sessionId, String resolution) throws Exception { return manager.resumeFromPanel(sessionId, resolution); }

    private FakeBrowserCdp.Page pageOf(BrowserTabHandle handle) { return fake.pages.get(handle.targetId()); }

    private JsonObject latch(BrowserTabHandle handle) throws Exception {
        return session.onTab(handle.targetId(), () -> session.latchState());
    }

    private static boolean hasReceipt(JsonObject latch, String kind) throws Exception {
        for (JsonElement e : latch.getAsJsonArray("interactionReceipts"))
            if (kind.equals(e.getAsJsonObject().has("kind") ? e.getAsJsonObject().get("kind").getAsString() : "")) return true;
        return false;
    }

    private static JsonElement receipt(JsonObject latch, String kind) throws Exception {
        for (JsonElement e : latch.getAsJsonArray("interactionReceipts"))
            if (kind.equals(e.getAsJsonObject().has("kind") ? e.getAsJsonObject().get("kind").getAsString() : "")) return e;
        return null;
    }

    private static void until(BooleanSupplier condition, String what) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < end) Thread.sleep(10);
        assertTrue(what, condition.getAsBoolean());
    }

    private void expireTakeover() throws Exception {
        Field expires = BrowserSession.class.getDeclaredField("userTakeoverExpiresAt");
        expires.setAccessible(true);
        expires.setLong(session, System.currentTimeMillis() - 1);
    }

    // ==================== 契约 ====================

    @Test public void thePanelContractIsExactlyTheseTwoSignatures() throws Exception {
        java.lang.reflect.Method status = BrowserSession.class.getMethod("panelTakeoverStatus");
        java.lang.reflect.Method resume = BrowserSession.class.getMethod("resumeFromPanel", String.class);
        assertEquals(JsonObject.class, status.getReturnType());
        assertEquals(0, status.getParameterTypes().length);
        assertEquals(JsonObject.class, resume.getReturnType());
        assertEquals(1, resume.getParameterTypes().length);
        assertEquals(String.class, resume.getParameterTypes()[0]);
    }

    // ==================== IDLE ====================

    @Test public void whenNothingIsPausedThePanelIsToldSoAndResumeIsNotAnError() throws Exception {
        JsonObject status = status("sess-A");
        assertEquals(IDLE, status.get("state").getAsString());
        assertFalse(status.get("userTakeover").getAsBoolean());
        assertFalse(status.get("paused").getAsBoolean());
        assertFalse(status.get("uncertain").getAsBoolean());
        assertTrue(status.get("latchState").getAsString().length() > 0);
        assertEquals(a.targetId(), status.get("targetId").getAsString());
        JsonObject resumed = resume("sess-A", "");
        assertTrue(resumed.toString(), resumed.get("ok").getAsBoolean());
        assertEquals(IDLE, resumed.get("state").getAsString());
        assertTrue(resumed.get("message").getAsString().contains("没有接管或暂停"));
        JsonObject confirm = resume("sess-A", "confirm_login");
        assertTrue(confirm.get("ok").getAsBoolean());
    }

    // ==================== USER_TAKEOVER ====================

    @Test public void takingOverStopsOnlyThatConversationAndThePanelContinuesIt() throws Exception {
        JsonObject taken = manager.pauseForUserTakeover("sess-A");
        assertEquals("waiting_user", taken.get("status").getAsString());
        assertTrue(taken.get("userTakeover").getAsBoolean());
        assertEquals(USER_TAKEOVER, status("sess-A").get("state").getAsString());
        assertTrue(status("sess-A").get("userTakeover").getAsBoolean());
        assertTrue(status("sess-A").get("latchState").getAsString().contains("接管"));
        assertEquals("别的对话不受影响", IDLE, status("sess-B").get("state").getAsString());

        ToolResult refused = act(a, refresh());
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("用户正在接管"));
        assertEquals("A 的页签没有被刷新", 0, fake.commandsOn("S-" + a.targetId(), "Page.reload"));
        ToolResult other = act(b, refresh());
        assertTrue("B 照常：" + other.output, other.ok);

        JsonObject resumed = resume("sess-A", "");
        assertTrue(resumed.toString(), resumed.get("ok").getAsBoolean());
        assertEquals(IDLE, resumed.get("state").getAsString());
        assertTrue(resumed.get("message").getAsString().contains("已继续"));
        assertTrue("继续之后 A 又能动了", act(a, refresh()).ok);
        assertEquals("留了「用户已接管完成」的回执", "user_takeover", receipt(latch(a), "user_takeover").getAsJsonObject().get("kind").getAsString());
    }

    @Test public void withTheOldScopeEveryConversationStops() throws Exception {
        manager.config().userTakeoverScope = "browser";
        manager.pauseForUserTakeover("sess-A");
        assertEquals(USER_TAKEOVER, status("sess-A").get("state").getAsString());
        assertEquals("browser：整个浏览器一起停（2.4.40 的行为）", USER_TAKEOVER, status("sess-B").get("state").getAsString());
        ToolResult refused = act(b, refresh());
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("用户正在接管"));
        manager.config().userTakeoverScope = "sessionTabs";
    }

    @Test public void aStuckPageKeepsTheTakeoverAndSaysWhy() throws Exception {
        manager.pauseForUserTakeover("sess-A");
        pageOf(a).url = "http://oa.corp/sso/login";
        JsonObject still = resume("sess-A", "");
        assertFalse(still.toString(), still.get("ok").getAsBoolean());
        assertEquals(USER_TAKEOVER, still.get("state").getAsString());
        assertTrue(still.get("message").getAsString(), still.get("message").getAsString().contains("登录页"));
        assertEquals("接管还挂着", USER_TAKEOVER, status("sess-A").get("state").getAsString());
        assertFalse("模型那边仍然被拦", act(a, refresh()).ok);
    }

    @Test public void anExpiredTakeoverCanBeContinuedUnlessTheOldLimitIsSwitchedBackOn() throws Exception {
        manager.pauseForUserTakeover("sess-A");
        expireTakeover();
        assertTrue("只在状态里标过期", status("sess-A").get("takeoverExpired").getAsBoolean());
        assertTrue("默认不拦：" + resume("sess-A", ""), resume("sess-A", "").get("ok").getAsBoolean());

        manager.config().takeoverTtlEnforced = true;
        manager.pauseForUserTakeover("sess-A");
        JsonObject fresh = resume("sess-A", "");
        assertTrue("没过期的照常能继续", fresh.get("ok").getAsBoolean());
        manager.pauseForUserTakeover("sess-A");
        expireTakeover();
        JsonObject refused = resume("sess-A", "");
        assertFalse(refused.toString(), refused.get("ok").getAsBoolean());
        assertTrue(refused.get("message").getAsString(), refused.get("message").getAsString().contains("超过 15 分钟"));
        assertEquals(USER_TAKEOVER, status("sess-A").get("state").getAsString());
    }

    // ==================== PAUSED_LOGIN / PAUSED_OTHER ====================

    @Test public void aLoginPauseWithoutTakeoverIsReportedAsPausedLoginAndConfirmLoginResumesIt() throws Exception {
        FakeBrowserCdp.Page page = pageOf(a);
        page.url = "http://oa.corp/login";
        page.passwordVisible = true;
        JsonObject login = session.onTab(a.targetId(), () -> session.ensureLogin("", ""));
        assertFalse(login.get("loggedIn").getAsBoolean());
        JsonObject status = status("sess-A");
        assertEquals(PAUSED_LOGIN, status.get("state").getAsString());
        assertFalse("这不是用户接管", status.get("userTakeover").getAsBoolean());
        assertTrue(status.get("paused").getAsBoolean());

        JsonObject still = resume("sess-A", "");
        assertFalse(still.toString(), still.get("ok").getAsBoolean());
        assertEquals(PAUSED_LOGIN, still.get("state").getAsString());
        assertTrue(still.get("message").getAsString(), still.get("message").getAsString().contains("登录页"));
        assertEquals("暂停还挂着", PAUSED_LOGIN, status("sess-A").get("state").getAsString());

        page.url = "http://oa.corp/home";
        page.passwordVisible = false;
        JsonObject confirmed = resume("sess-A", "confirm_login");
        assertTrue(confirmed.toString(), confirmed.get("ok").getAsBoolean());
        assertEquals(IDLE, confirmed.get("state").getAsString());
        assertEquals(IDLE, status("sess-A").get("state").getAsString());
        JsonElement audit = receipt(latch(a), "human_reconciliation");
        assertNotNull("留了人工核对的回执", audit);
        assertEquals("panel", audit.getAsJsonObject().get("source").getAsString());
        assertTrue(audit.getAsJsonObject().get("note").getAsString().contains("登录"));
        assertTrue("登录之后模型又能动了", act(a, refresh()).ok);
    }

    @Test public void aPauseForSomeOtherManualStepIsContinuedByAPanelClickToo() throws Exception {
        session.onTab(a.targetId(), () -> { session.reliability().pause("请人工处理页面上的弹窗后再继续"); return null; });
        assertEquals(PAUSED_OTHER, status("sess-A").get("state").getAsString());
        JsonObject resumed = resume("sess-A", "");
        assertTrue(resumed.toString(), resumed.get("ok").getAsBoolean());
        assertEquals(IDLE, resumed.get("state").getAsString());
    }

    @Test public void aPlainContinueAlsoEndsATakeoverTogetherWithALoginPauseOnTheSameTab() throws Exception {
        FakeBrowserCdp.Page page = pageOf(a);
        page.url = "http://oa.corp/login";
        page.passwordVisible = true;
        session.onTab(a.targetId(), () -> session.ensureLogin("", ""));
        manager.pauseForUserTakeover("sess-A");
        assertEquals(USER_TAKEOVER, status("sess-A").get("state").getAsString());
        page.url = "http://oa.corp/home";
        page.passwordVisible = false;
        JsonObject resumed = resume("sess-A", "");
        assertTrue(resumed.toString(), resumed.get("ok").getAsBoolean());
        assertEquals("一次点击，接管和同一页签上的登录暂停一起解开：不会「面板说已继续、模型还被拦」", IDLE, resumed.get("state").getAsString());
        assertTrue(act(a, refresh()).ok);
    }

    // ==================== UNCERTAIN_WRITE ====================

    @Test public void anUncertainActionKeepsTheLatchUntilTheUserChoosesWhatHappened() throws Exception {
        session.onTab(a.targetId(), () -> { session.reliability().beginUncertain("click:#pay"); return null; });
        JsonObject status = status("sess-A");
        assertEquals(UNCERTAIN_WRITE, status.get("state").getAsString());
        assertTrue(status.get("uncertain").getAsBoolean());
        assertFalse(status.get("userTakeover").getAsBoolean());

        JsonObject notChosen = resume("sess-A", "");
        assertFalse(notChosen.toString(), notChosen.get("ok").getAsBoolean());
        assertEquals(UNCERTAIN_WRITE, notChosen.get("state").getAsString());
        assertTrue(notChosen.get("message").getAsString(), notChosen.get("message").getAsString().contains("已生效"));
        assertEquals("不给明确的选择就不动", UNCERTAIN_WRITE, status("sess-A").get("state").getAsString());
        assertFalse("模型那边还是被拦着（不会自动重放）", act(a, refresh()).ok);

        JsonObject applied = resume("sess-A", "applied");
        assertTrue(applied.toString(), applied.get("ok").getAsBoolean());
        assertEquals(IDLE, applied.get("state").getAsString());
        JsonElement audit = receipt(latch(a), "human_reconciliation");
        assertEquals("applied", audit.getAsJsonObject().get("resolution").getAsString());
        assertEquals("panel", audit.getAsJsonObject().get("source").getAsString());
        assertTrue(act(a, refresh()).ok);
    }

    @Test public void notAppliedIsRecordedTheSameWay() throws Exception {
        session.onTab(a.targetId(), () -> { session.reliability().beginUncertain("click:#pay"); return null; });
        JsonObject notApplied = resume("sess-A", "not_applied");
        assertTrue(notApplied.toString(), notApplied.get("ok").getAsBoolean());
        assertEquals(IDLE, notApplied.get("state").getAsString());
        assertEquals("not_applied", receipt(latch(a), "human_reconciliation").getAsJsonObject().get("resolution").getAsString());
    }

    @Test public void anUnknownChoiceIsRefusedWithoutTouchingAnything() throws Exception {
        session.onTab(a.targetId(), () -> { session.reliability().beginUncertain("click:#pay"); return null; });
        JsonObject unknown = resume("sess-A", "maybe");
        assertFalse(unknown.get("ok").getAsBoolean());
        assertEquals(UNCERTAIN_WRITE, unknown.get("state").getAsString());
        assertTrue(unknown.get("message").getAsString().contains("不认识的 resolution"));
    }

    @Test public void theModelSideResumeRulesAreNotLoosenedByThePanelChannel() throws Exception {
        session.onTab(a.targetId(), () -> { session.reliability().pause("需要人工核对结果"); return null; });
        BrowserActionTool tool = new BrowserActionTool(manager, new Workspace(tmp.getRoot().toString()), a, null);
        ToolResult noToken = tool.execute(json("action", "resume", "selector", "h1"));
        assertFalse(noToken.output, noToken.ok);
        assertTrue(noToken.output, noToken.output.contains("需要用户确认及当前 resumeToken"));
        ToolResult guessed = tool.execute(json("action", "resume", "userConfirmed", "true", "resumeToken", "guessed", "selector", "h1"));
        assertFalse(guessed.output, guessed.ok);
        assertEquals("模型没解开", PAUSED_OTHER, status("sess-A").get("state").getAsString());
    }

    // ==================== 回退开关 ====================

    @Test public void withUnifiedResumeOffTheOldStrictBehaviourIsBack() throws Exception {
        manager.config().takeoverUnifiedResume = false;
        JsonObject idle = resume("sess-A", "");
        assertFalse(idle.get("ok").getAsBoolean());
        assertTrue(idle.get("message").getAsString(), idle.get("message").getAsString().contains("当前没有「用户接管」，不能从面板上继续"));

        manager.pauseForUserTakeover("sess-A");
        ToolResult refused = act(a, refresh());
        assertFalse(refused.output, refused.ok);
        JsonObject resumed = resume("sess-A", "");
        assertTrue(resumed.toString(), resumed.get("ok").getAsBoolean());
        assertTrue("接管结束后模型又能动了", act(a, refresh()).ok);
    }

    // ==================== 置位不等会话大锁 ====================

    @Test public void pausingDoesNotWaitForTheSessionMonitor() throws Exception {
        final CountDownLatch holding = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread hog = new Thread(() -> {
            synchronized (session) { holding.countDown(); try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); } }
        }, "session-monitor-hog");
        hog.setDaemon(true);
        hog.start();
        assertTrue(holding.await(3, TimeUnit.SECONDS));
        long started = System.nanoTime();
        JsonObject paused;
        try { paused = session.pauseForUserTakeover(); }
        finally { release.countDown(); hog.join(TimeUnit.SECONDS.toMillis(5)); }
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue("点「接管」没有去等会话大锁（用了 " + took + " 毫秒）", took < 200);
        assertTrue(paused.get("userTakeover").getAsBoolean());
        assertTrue(paused.get("reason").getAsString().contains("用户正在接管"));
        // 没带会话号的那一路按「最近的调用是谁」算范围：setUp 里最后用的是 B，所以停的是 B，A 照常
        assertFalse("被接管那个对话的模型动作停下", act(b, refresh()).ok);
        assertTrue(act(a, refresh()).ok);
    }

    /** P1-8：sessionTabs 下 A 开启人工接管，B 会话在自己页签上的 switch_tab / new_tab / close_tab / open / click 一概不被 A 的接管误拦 */
    @Test public void sessionTabsTakeoverOnADoesNotBlockBSwitchNewOrCloseTabActions() throws Exception {
        String spare = session.createTab("http://oa.corp/spare");
        assertNotNull(spare);
        manager.pauseForUserTakeover("sess-A");
        assertEquals(USER_TAKEOVER, status("sess-A").get("state").getAsString());

        BrowserActionTool bTool = new BrowserActionTool(manager, new Workspace(tmp.getRoot().toString()), b, null);
        ToolResult sw = bTool.execute(json("action", "switch_tab", "targetId", spare));
        assertTrue("B switch_tab 不被 A 接管误拦：" + sw.output, sw.ok);
        ToolResult close = bTool.execute(json("action", "close_tab", "targetId", spare));   // 严格隔离：close_tab 关的是自己租着的页签
        assertTrue("B close_tab 不被误拦：" + close.output, close.ok);
        ToolResult nt = bTool.execute(json("action", "new_tab", "value", "http://oa.corp/b-new", "switch", true));
        assertTrue("B new_tab 不被误拦：" + nt.output, nt.ok);
        String bNewTab = new JsonParser().parseString(nt.output).getAsJsonObject().get("targetId").getAsString();
        assertFalse(bNewTab.isEmpty());
        ToolResult openB = open(b, "http://oa.corp/b-after");
        assertTrue("B open 不被误拦：" + openB.output, openB.ok);
        assertTrue("B refresh 不被误拦：" + act(b, refresh()).output, act(b, refresh()).ok);

        BrowserActionTool aTool = new BrowserActionTool(manager, new Workspace(tmp.getRoot().toString()), a, null);
        ToolResult aAct = act(a, refresh());
        assertFalse("A 自己的动作仍被接管暂停", aAct.ok);
        assertTrue(aAct.output, aAct.output.contains("用户正在接管"));
        ToolResult aSw = aTool.execute(json("action", "switch_tab", "targetId", bNewTab));
        assertFalse("A 在接管期间也不能 switch_tab 溜走（若是被接管闸口拦）", aSw.ok);
        assertTrue(aSw.output, aSw.output.contains("用户正在接管"));
    }

    @Test public void aWaitThatIsAlreadyRunningEndsAsSoonAsTheUserTakesOver() throws Exception {
        FakeBrowserCdp.Page page = pageOf(a);
        page.readyState = "loading";
        page.evaluateDelayMs = 100;
        session.navigationWaitMs = 8000;
        int base = fake.commandsOn("S-" + a.targetId(), "Runtime.evaluate");
        Future<ToolResult> opening = pool.submit(() -> act(a, open("http://oa.corp/slow")));
        until(() -> fake.commandsOn("S-" + a.targetId(), "Runtime.evaluate") >= base + 2, "A 的调用已经在这个页签上等页面加载了");
        long started = System.nanoTime();
        manager.pauseForUserTakeover("sess-A");
        ToolResult cut = opening.get(4, TimeUnit.SECONDS);
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertFalse(cut.output, cut.ok);
        assertTrue(cut.output, cut.output.contains("用户正在接管"));
        assertTrue("等页面加载的循环立刻退出来了（用了 " + took + " 毫秒，不是等满 8 秒）", took < 2500);
    }

    @Test public void aStaleTabThatStillHasAPauseIsReportedHonestly() throws Exception {
        session.onTab(a.targetId(), () -> { session.reliability().pause("需要登录：等你登录", null, BrowserReliability.PAUSE_LOGIN); return null; });
        fake.closePage(a.targetId());
        JsonObject gone = resume("sess-A", "");
        assertFalse(gone.get("ok").getAsBoolean());
        assertEquals(PAUSED_LOGIN, gone.get("state").getAsString());
        assertTrue(gone.get("message").getAsString(), gone.get("message").getAsString().contains("不在了"));
    }
}
