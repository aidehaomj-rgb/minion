package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 面板「接管 / 继续」的生产网关（浏览器对标 P0-6）：按约定好的方法名去调内核——内核有了面板入口就用它的，
 * 还没有（基线）、或者它调用出了事，就退回基线公开的方法拼出状态 / 恢复，两边都不抛到面板上。不要 Chrome、不要界面。
 */
public class ReflectivePanelTakeoverGatewayTest {
    private static final String IDLE = PanelTakeoverGateway.IDLE, USER_TAKEOVER = PanelTakeoverGateway.USER_TAKEOVER,
            PAUSED_LOGIN = PanelTakeoverGateway.PAUSED_LOGIN, UNCERTAIN_WRITE = PanelTakeoverGateway.UNCERTAIN_WRITE,
            PAUSED_OTHER = PanelTakeoverGateway.PAUSED_OTHER;

    private static String noChrome() {
        return Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static String text(JsonObject o, String key) { return o.get(key).getAsString(); }

    /** 约定的两个方法名 */
    @Test public void theTwoKernelMethodNamesAreTheAgreedOnes() {
        assertEquals("panelTakeoverStatus", ReflectivePanelTakeoverGateway.STATUS_METHOD);
        assertEquals("resumeFromPanel", ReflectivePanelTakeoverGateway.RESUME_METHOD);
    }

    /** 内核有了面板入口：状态和恢复都走它，参数原样带过去，应答原样回来 */
    public static final class PanelStub extends BrowserSession {
        volatile JsonObject status = json("state", PAUSED_LOGIN, "latchState", "需要登录（验证码）", "userTakeover", "false");
        volatile JsonObject answer = json("ok", "true", "message", "已确认登录", "state", IDLE);
        volatile String statusFailure, resumeFailure, lastTargetId, lastOwnerKey;
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        PanelStub() { super(new ChromeLauncher(noChrome(), 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)); }
        @Override public JsonObject panelTakeoverStatus(String targetId, String ownerKey) {
            calls.add("status"); lastTargetId = targetId; lastOwnerKey = ownerKey;
            if (statusFailure != null) throw new IllegalStateException(statusFailure);
            return status.deepCopy();
        }
        @Override public JsonObject resumeFromPanel(String targetId, String ownerKey, String resolution) {
            calls.add("resume:" + resolution); lastTargetId = targetId; lastOwnerKey = ownerKey;
            if (resumeFailure != null) throw new IllegalStateException(resumeFailure);
            return answer.deepCopy();
        }
    }

    /** 基线内核的样子（显式不支持面板专用入口，走运行时回退）：在等谁、恢复成不成由测试给 */
    private static final class BaselineStub extends BrowserSession {
        volatile String label, refusal;
        volatile JsonObject latch = json("status", "ready");
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        BaselineStub() { super(new ChromeLauncher(noChrome(), 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)); }
        @Override public JsonObject panelTakeoverStatus(String targetId, String ownerKey) { throw new UnsupportedOperationException("baseline kernel"); }
        @Override public JsonObject resumeFromPanel(String targetId, String ownerKey, String resolution) { throw new UnsupportedOperationException("baseline kernel"); }
        @Override public String needsYouLabel(String targetId) { return label; }
        @Override public synchronized JsonObject latchState() { calls.add("latch"); return latch.deepCopy(); }
        @Override public synchronized <T> T withHandle(BrowserTabHandle handle, TabCall<T> call) throws IOException {
            calls.add("on:" + handle.targetId());
            return call.run();
        }
        @Override public synchronized JsonObject resumeFromUserTakeover() throws IOException {
            calls.add("resume");
            if (refusal != null) throw new IOException(refusal);
            return json("status", "ready", "userTakeoverDone", "true");
        }
    }

    private final ReflectivePanelTakeoverGateway gateway = new ReflectivePanelTakeoverGateway();

    /** 合并后的内核类上已有面板方法，但会话显式抛 UnsupportedOperationException 不支持：不抛到面板，回退基线状态与恢复，被拒原因原样带回 */
    @Test public void aSessionWithoutThePanelMethodsStillGivesAStatusAndNeverThrows() throws Exception {
        BrowserSession bare = new BrowserSession(new ChromeLauncher(noChrome(), 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)) {
            @Override public JsonObject panelTakeoverStatus(String targetId, String ownerKey) { throw new UnsupportedOperationException("baseline kernel"); }
            @Override public JsonObject resumeFromPanel(String targetId, String ownerKey, String resolution) { throw new UnsupportedOperationException("baseline kernel"); }
        };
        assertTrue("方法在合并后的 BrowserSession 类上存在，但运行时显式不支持会回退", ReflectivePanelTakeoverGateway.hasPanelApi(bare));
        JsonObject view = gateway.status(bare, null);
        assertEquals(IDLE, text(view, "state"));
        assertFalse(view.get("userTakeover").getAsBoolean());
        assertFalse("没有面板入口", view.get("panelApi").getAsBoolean());
        assertEquals("", text(view, "latchState"));

        JsonObject refused = gateway.resume(bare, null, "");
        assertFalse(refused.get("ok").getAsBoolean());
        assertEquals("当前没有「用户接管」，不能从面板上继续", text(refused, "message"));

        assertEquals(IDLE, text(gateway.status(null, null), "state"));
        assertEquals("浏览器插件没有配置", text(gateway.resume(null, null, ""), "message"));
    }

    @Test public void theBaselineStatusTellsATakeoverFromALoginPauseFromAnUncertainAction() {
        BaselineStub stub = new BaselineStub();
        assertTrue(ReflectivePanelTakeoverGateway.hasPanelApi(stub));

        stub.label = "浏览器由你接管中";
        stub.latch = json("status", "waiting_user", "reason", "用户正在接管浏览器", "userTakeover", "true");
        JsonObject taken = gateway.status(stub, null);
        assertEquals(USER_TAKEOVER, text(taken, "state"));
        assertTrue(taken.get("userTakeover").getAsBoolean());

        stub.label = "浏览器等待人工处理";
        stub.latch = json("status", "waiting_user", "reason", "需要登录（当前在登录页）");
        assertEquals(PAUSED_LOGIN, text(gateway.status(stub, null), "state"));
        stub.latch = json("status", "waiting_user", "reason", "动作结果不确定，禁止重试", "uncertainAction", "click");
        assertEquals(UNCERTAIN_WRITE, text(gateway.status(stub, null), "state"));
        stub.latch = json("status", "waiting_user", "reason", "请人工接手");
        JsonObject other = gateway.status(stub, null);
        assertEquals(PAUSED_OTHER, text(other, "state"));
        assertFalse(other.get("panelApi").getAsBoolean());

        stub.latch = json("status", "ready");
        assertEquals("在等的是这个会话绑定的那个页签、不是浏览器会话此刻的当前页签：说不出是哪一种，也不说空闲",
                PAUSED_OTHER, text(gateway.status(stub, null), "state"));
        stub.label = null;
        assertEquals(IDLE, text(gateway.status(stub, null), "state"));
    }

    /** 基线的恢复：在会话绑定的页签上调原来的 resumeFromUserTakeover；内核拒绝的原因变成 ok=false + 原文 */
    @Test public void theBaselineResumeRunsOnTheSessionsTabAndBringsBackARefusalAsAMessage() throws Exception {
        BaselineStub stub = new BaselineStub();
        BrowserTabHandle tab = new BrowserTabHandle();
        tab.bind("T-BOUND");
        stub.refusal = "还在登录页上（路径里有一段是 sso）：登录完成后再点「继续」";
        JsonObject refused = gateway.resume(stub, tab, "applied");   // 基线不认口径：照旧走原来的恢复
        assertFalse(refused.get("ok").getAsBoolean());
        assertEquals("还在登录页上（路径里有一段是 sso）：登录完成后再点「继续」", text(refused, "message"));
        assertEquals(Arrays.asList("on:T-BOUND", "resume"), stub.calls);

        stub.calls.clear();
        stub.refusal = null;
        JsonObject done = gateway.resume(stub, tab, "");
        assertTrue(done.get("ok").getAsBoolean());
        assertEquals(IDLE, text(done, "state"));
        assertEquals(Arrays.asList("on:T-BOUND", "resume"), stub.calls);

        stub.calls.clear();
        gateway.resume(stub, null, "");
        assertEquals("没有绑定页签的句柄：直接在会话上", Arrays.asList("resume"), stub.calls);
    }

    @Test public void withThePanelApiTheKernelGetsTheExactCallAndItsAnswerIsPassedThrough() throws Exception {
        PanelStub stub = new PanelStub();
        assertTrue(ReflectivePanelTakeoverGateway.hasPanelApi(stub));

        BrowserTabHandle boundTab = new BrowserTabHandle();
        boundTab.bind("T-PANEL-TAB"); boundTab.own("sess-PANEL");
        JsonObject view = gateway.status(stub, boundTab);
        assertEquals("T-PANEL-TAB", stub.lastTargetId);
        assertEquals("sess-PANEL", stub.lastOwnerKey);
        assertEquals(PAUSED_LOGIN, text(view, "state"));
        assertEquals("需要登录（验证码）", text(view, "latchState"));
        assertFalse(view.get("userTakeover").getAsBoolean());
        assertTrue(view.get("panelApi").getAsBoolean());
        assertEquals("只调了约定的那个方法", Arrays.asList("status"), stub.calls);

        JsonObject out = gateway.resume(stub, null, "confirm_login");
        assertTrue(out.get("ok").getAsBoolean());
        assertEquals("已确认登录", text(out, "message"));
        assertEquals(IDLE, text(out, "state"));
        assertEquals("口径原样带给内核", Arrays.asList("status", "resume:confirm_login"), stub.calls);
        JsonObject outScoped = gateway.resume(stub, boundTab, "applied");
        assertTrue(outScoped.get("ok").getAsBoolean());
        assertEquals("T-PANEL-TAB", stub.lastTargetId);
        assertEquals("sess-PANEL", stub.lastOwnerKey);
        assertTrue(stub.calls.contains("resume:applied"));

        stub.resumeFailure = "内核自己出的事故";
        try {
            gateway.resume(stub, null, "not_applied");
            fail("恢复入口出的事故往上层抛，不吞成「成功」");
        } catch (IOException expected) { assertEquals("内核自己出的事故", expected.getMessage()); }
    }

    @Test public void anAnswerFromTheKernelIsNormalizedAndAKernelCrashFallsBackToTheBaseline() throws Exception {
        PanelStub stub = new PanelStub();
        stub.status = json("state", "SOMETHING_NEW", "userTakeover", "false");
        JsonObject odd = gateway.status(stub, null);
        assertEquals("认不出的状态不当成空闲", PAUSED_OTHER, text(odd, "state"));
        assertEquals("没给的话补空串", "", text(odd, "latchState"));
        stub.status = json("state", USER_TAKEOVER);
        assertTrue("没给 userTakeover：按状态推", gateway.status(stub, null).get("userTakeover").getAsBoolean());

        stub.statusFailure = "内核里出事了";
        JsonObject fallen = gateway.status(stub, null);
        assertEquals("状态入口出事：退回基线拼出来的状态（这里是空闲）", IDLE, text(fallen, "state"));
        assertFalse(fallen.get("panelApi").getAsBoolean());

        stub.resumeFailure = "内核炸了";
        try {
            gateway.resume(stub, null, "not_applied");
            fail("恢复入口出事要抛给上层");
        } catch (IOException expected) { assertEquals("内核炸了", expected.getMessage()); }
    }

    /** 点「接管」只经管理器的会话入口一次 */
    @Test public void takingOverGoesToTheManagersSessionEntryOnce() throws Exception {
        final List<String> asked = new ArrayList<String>();
        BrowserManager manager = new BrowserManager(new BrowserConfig()) {
            @Override public JsonObject pauseForUserTakeover(String sessionId) {
                asked.add(sessionId);
                return json("status", "waiting_user", "userTakeover", "true");
            }
        };
        JsonObject latch = gateway.requestTakeover(manager, "s-9");
        assertEquals(Collections.singletonList("s-9"), asked);
        assertTrue(latch.get("userTakeover").getAsBoolean());
        try {
            gateway.requestTakeover(null, "s-9");
            fail("没有管理器要报错");
        } catch (IOException expected) { assertEquals("浏览器插件没有配置", expected.getMessage()); }
        manager.shutdown();
    }
}
