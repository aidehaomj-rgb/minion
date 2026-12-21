package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** M4-B：浏览器等待人工状态的无锁只读快照（不启动 Chrome、不读原因正文）。 */
public class BrowserNeedsYouTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class SilentCdp extends CdpClient {
        SilentCdp() { super(100, 100); }
        @Override public boolean isConnected() { return false; }
        @Override public JsonObject command(String method, JsonObject params) { return new JsonObject(); }
    }

    private static Object field(BrowserSession session,String name) throws Exception {
        java.lang.reflect.Field field=BrowserSession.class.getDeclaredField(name);field.setAccessible(true);return field.get(session);
    }

    @Test public void pausedTabExposesGenericNeedsYouLabelWithoutLaunchingBrowser() throws Exception {
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 100),
                new SilentCdp());
        assertNull(session.needsYouLabel(""));

        session.reliability().pause("需要登录：密码是 secret-999");
        assertEquals("浏览器等待人工处理", session.needsYouLabel(""));
        assertFalse(session.needsYouLabel("").contains("secret-999"));
        assertFalse(session.needsYouLabel("").contains("登录"));

        // 通过 BrowserManager 只读查询：只有真正绑定过页签的会话才算浏览器状态，未绑定会话不得回落全局 current 误报
        BrowserManager manager = BrowserManager.ofSession(session);
        BrowserTabHandle bound = new BrowserTabHandle();
        bound.bind("T1");
        manager.bindTabHandle("sess-bound", bound);
        manager.bindTabHandle("sess-unbound", new BrowserTabHandle());
        assertNull("绑定页签后只查该页签，不回落 noTab", manager.existingNeedsYou("sess-bound"));
        assertNull("未绑定页签的会话不能误报", manager.existingNeedsYou("sess-unbound"));
        assertNull("没登记过句柄的无关会话不能误报", manager.existingNeedsYou("sess-never-used"));
        assertNull("null 会话号不能误报", manager.existingNeedsYou(null));

        // 全局用户接管也只对绑定了页签的会话上报，避免扇出到多工作空间无关会话
        java.lang.reflect.Field takeover = BrowserSession.class.getDeclaredField("userTakeover");
        takeover.setAccessible(true);
        takeover.setBoolean(session, true);
        assertNull("指定页签不回落 noTab 或全局接管", manager.existingNeedsYou("sess-bound"));
        @SuppressWarnings("unchecked") java.util.Map<String,BrowserReliability> tabs=(java.util.Map<String,BrowserReliability>)
                field(session,"reliabilityByTab");
        BrowserReliability own=new BrowserReliability(session);own.pause("target secret");tabs.put("T1",own);
        assertEquals("已记录页签必须显示用户接管", "浏览器由你接管中",session.needsYouLabel("T1"));
        assertNull("另一个页签不受 T1 暂停或接管影响",session.needsYouLabel("T2"));
        assertNull("userTakeover 不对未绑定会话上报", manager.existingNeedsYou("sess-unbound"));
        assertNull("userTakeover 不对无关会话上报", manager.existingNeedsYou("sess-never-used"));

        // 没有建过浏览器会话的管理器：只读返回 null，不触发 detectBrowser
        BrowserManager empty = new BrowserManager(new BrowserConfig()) {
            @Override protected ChromeLauncher.Detection detectBrowser() {
                throw new AssertionError("existingNeedsYou 不得触发 Chrome 探测");
            }
        };
        assertNull(empty.existingNeedsYou("sess-1"));
    }

    @Test public void targetedPauseAndCurrentTabTakeoverRemainDistinct() throws Exception {
        BrowserSession session=new BrowserSession(new ChromeLauncher("",1,tmp.getRoot().toPath(),false,100),new SilentCdp());
        @SuppressWarnings("unchecked") java.util.Map<String,BrowserReliability> tabs=(java.util.Map<String,BrowserReliability>)field(session,"reliabilityByTab");
        BrowserReliability own=new BrowserReliability(session);own.pause("target secret");tabs.put("T1",own);
        assertEquals("浏览器等待人工处理",session.needsYouLabel("T1"));
        java.lang.reflect.Field takeover=BrowserSession.class.getDeclaredField("userTakeover");takeover.setAccessible(true);takeover.setBoolean(session,true);
        Class<?> type=Class.forName("com.minion.core.tools.browser.BrowserSession$Tab");
        java.lang.reflect.Constructor<?> ctor=type.getDeclaredConstructor(String.class,String.class,String.class);ctor.setAccessible(true);
        Object tab=ctor.newInstance("CURRENT","s1","");
        java.lang.reflect.Field current=BrowserSession.class.getDeclaredField("current");current.setAccessible(true);current.set(session,tab);
        assertEquals("浏览器由你接管中",session.needsYouLabel("CURRENT"));
        assertNull(session.needsYouLabel("UNRELATED"));
    }
}
