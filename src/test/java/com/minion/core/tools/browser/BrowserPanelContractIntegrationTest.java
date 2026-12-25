package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.gui.PanelTakeoverGateway;
import com.minion.gui.ReflectivePanelTakeoverGateway;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * C 的面板生产网关（真实 {@link ReflectivePanelTakeoverGateway}，不换成假网关）与 A 的真内核
 * （真实 {@link BrowserSession#panelTakeoverStatus} / {@link BrowserSession#resumeFromPanel}，内存 CDP 假浏览器）的跨组契约集成测试。
 */
public class BrowserPanelContractIntegrationTest {
    private static final String SESSION_ID = "sess-A";
    private static final String IDLE = PanelTakeoverGateway.IDLE, USER_TAKEOVER = PanelTakeoverGateway.USER_TAKEOVER,
            PAUSED_LOGIN = PanelTakeoverGateway.PAUSED_LOGIN, UNCERTAIN_WRITE = PanelTakeoverGateway.UNCERTAIN_WRITE;

    private FakeBrowserCdp fake;
    private BrowserSession session;
    private BrowserManager manager;
    private BrowserTabHandle handle;
    private final ReflectivePanelTakeoverGateway gateway = new ReflectivePanelTakeoverGateway();

    @Before public void setUp() throws Exception {
        fake = new FakeBrowserCdp("P1");
        session = fake.session();
        session.navigationWaitMs = 2000;
        manager = FakeBrowserCdp.manager(session);
        handle = new BrowserTabHandle();
        manager.bindTabHandle(SESSION_ID, handle);
        ToolResult opened = new BrowserTool(manager, handle).execute(json("action", "open", "url", "http://oa.corp/a"));
        assertTrue(opened.output, opened.ok);
    }

    @After public void tearDown() { session.close(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private JsonObject status() { return gateway.status(session, handle); }

    private JsonObject resume(String resolution) throws Exception { return gateway.resume(session, handle, resolution); }

    private boolean refreshOk() { return new BrowserTool(manager, handle).execute(json("action", "refresh")).ok; }

    private static String text(JsonObject o, String key) { return o.get(key).getAsString(); }

    @Test public void idleThroughRealKernelAndGatewayIsFriendlyAndNeverARefusalError() throws Exception {
        JsonObject view = status();
        assertTrue("走的是内核真面板入口", view.get("panelApi").getAsBoolean());
        assertEquals(IDLE, text(view, "state"));
        assertFalse(view.get("userTakeover").getAsBoolean());
        assertNotNull(view.get("latchState").getAsString());

        JsonObject out = resume("");
        assertTrue(out.toString(), out.get("ok").getAsBoolean());
        assertEquals(IDLE, text(out, "state"));
        assertFalse(text(out, "message").contains("当前没有「用户接管」"));
        assertEquals(IDLE, text(status(), "state"));
    }

    @Test public void takeoverAndLoginPauseResumeThroughRealKernelAndGatewayWithoutFalseErrors() throws Exception {
        JsonObject taken = gateway.requestTakeover(manager, SESSION_ID);
        assertTrue(taken.get("userTakeover").getAsBoolean());
        assertEquals(USER_TAKEOVER, text(status(), "state"));
        assertTrue(status().get("userTakeover").getAsBoolean());
        assertFalse("接管期间模型的动作被拦", refreshOk());

        JsonObject resumed = resume("");
        assertTrue(resumed.toString(), resumed.get("ok").getAsBoolean());
        assertEquals(IDLE, text(resumed, "state"));
        assertEquals(IDLE, text(status(), "state"));
        assertTrue("接管恢复后模型又能操作", refreshOk());

        FakeBrowserCdp.Page page = fake.pages.get(handle.targetId());
        page.url = "http://oa.corp/login";
        page.passwordVisible = true;
        JsonObject login = session.onTab(handle.targetId(), () -> session.ensureLogin("", ""));
        assertFalse(login.get("loggedIn").getAsBoolean());

        JsonObject loginView = status();
        assertEquals(PAUSED_LOGIN, text(loginView, "state"));
        assertFalse(loginView.get("userTakeover").getAsBoolean());

        JsonObject premature = resume("");
        assertFalse(premature.toString(), premature.get("ok").getAsBoolean());
        assertEquals(PAUSED_LOGIN, text(premature, "state"));
        assertEquals(PAUSED_LOGIN, text(status(), "state"));

        page.url = "http://oa.corp/home";
        page.passwordVisible = false;
        JsonObject confirmed = resume("confirm_login");
        assertTrue(confirmed.toString(), confirmed.get("ok").getAsBoolean());
        assertEquals(IDLE, text(confirmed, "state"));
        assertEquals(IDLE, text(status(), "state"));
        assertTrue("登录暂停恢复后模型又能操作", refreshOk());
    }

    @Test public void uncertainWriteStaysLockedWithoutResolutionAndUnlocksWithApplied() throws Exception {
        session.onTab(handle.targetId(), () -> { session.reliability().beginUncertain("click:#pay"); return null; });
        assertEquals(UNCERTAIN_WRITE, text(status(), "state"));

        JsonObject unchosen = resume("");
        assertFalse(unchosen.toString(), unchosen.get("ok").getAsBoolean());
        assertEquals(UNCERTAIN_WRITE, text(unchosen, "state"));
        assertEquals("没给口径时保持锁定", UNCERTAIN_WRITE, text(status(), "state"));
        assertFalse("不确定动作未核对前模型不能重放", refreshOk());

        JsonObject applied = resume("applied");
        assertTrue(applied.toString(), applied.get("ok").getAsBoolean());
        assertEquals(IDLE, text(applied, "state"));
        assertEquals(IDLE, text(status(), "state"));
        assertTrue("按 applied 核对解锁后模型恢复操作", refreshOk());
    }

    /** P1-1 跨会话隔离：A 面板经真网关读状态、点「继续」，绝不能读到 B 的页签状态、也绝不能解掉 B 的接管或登录暂停 */
    @Test public void panelForSessionANeverReadsOrResumesSessionBTakeoverOrLoginPause() throws Exception {
        BrowserTabHandle hb = new BrowserTabHandle();
        manager.bindTabHandle("sess-B", hb);
        ToolResult openedB = new BrowserTool(manager, hb).execute(json("action", "open", "url", "http://oa.corp/b"));
        assertTrue(openedB.output, openedB.ok);
        assertNotEquals("两个会话各有自己的专属页", handle.targetId(), hb.targetId());

        // B 被接管：A 的状态是 IDLE；A 点继续不会把 B 的接管解掉；B 自己点继续才解开
        gateway.requestTakeover(manager, "sess-B");
        JsonObject aView = gateway.status(session, handle);
        assertEquals(IDLE, text(aView, "state"));
        assertFalse(aView.get("userTakeover").getAsBoolean());
        assertEquals(USER_TAKEOVER, text(gateway.status(session, hb), "state"));
        gateway.resume(session, handle, "");
        assertEquals("A 点继续不动 B 的接管", USER_TAKEOVER, text(gateway.status(session, hb), "state"));
        assertTrue(gateway.resume(session, hb, "").get("ok").getAsBoolean());
        assertEquals(IDLE, text(gateway.status(session, hb), "state"));

        // B 登录暂停：A 点继续同样解不到 B 页上；B 在登录处理完后经网关 confirm_login 解开
        FakeBrowserCdp.Page pageB = fake.pages.get(hb.targetId());
        pageB.url = "http://oa.corp/login";
        pageB.passwordVisible = true;
        session.onTab(hb.targetId(), () -> session.ensureLogin("", ""));
        assertEquals(PAUSED_LOGIN, text(gateway.status(session, hb), "state"));
        assertEquals("A 面板仍看自己的 IDLE 页", IDLE, text(gateway.status(session, handle), "state"));
        gateway.resume(session, handle, "confirm_login");
        assertEquals("A 的恢复绝不会清掉 B 的登录暂停", PAUSED_LOGIN, text(gateway.status(session, hb), "state"));
        assertEquals(PAUSED_LOGIN, text(manager.panelTakeoverStatus("sess-B"), "state"));

        pageB.url = "http://oa.corp/home";
        pageB.passwordVisible = false;
        JsonObject doneB = gateway.resume(session, hb, "confirm_login");
        assertTrue(doneB.toString(), doneB.get("ok").getAsBoolean());
        assertEquals(IDLE, text(doneB, "state"));
        assertEquals(IDLE, text(manager.panelTakeoverStatus("sess-B"), "state"));
    }
}
