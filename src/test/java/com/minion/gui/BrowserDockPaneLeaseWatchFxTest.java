package com.minion.gui;

import com.minion.core.tools.browser.BrowserMirror;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.control.ComboBox;
import javafx.scene.control.TextField;
import javafx.scene.image.ImageView;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 2.4.46 右侧「浏览器」面板的租约观看：看哪一页先问租约；换对话时不留上一个对话的残帧；
 * 地址栏跟着正在看的页签走（用户打字时不覆盖）；下拉里标出页签属于谁；主窗口最小化才挂起观看。
 * JFXPanel 里搭真实的面板，不开窗口、不连 Chrome（管理器是记录型的）。
 */
public class BrowserDockPaneLeaseWatchFxTest {
    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        return f.get(30, TimeUnit.SECONDS);
    }

    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(20);
        }
        fail("等不到：" + what);
    }

    /** 假浏览器会话：只报页签清单和已知的页签地址 */
    private static class FakeSession extends BrowserSession {
        volatile String[][] rows = {};
        FakeSession() {
            super(new ChromeLauncher(Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString(), 1, Paths.get("."), false, 1000),
                    new CdpClient(1000, 1000));
        }
        @Override public List<String[]> tabSummaries() { return Arrays.asList(rows); }
        @Override public synchronized String currentTabId() { return "T-A"; }
        @Override public String knownTabUrl(String targetId) { return "T-A".equals(targetId) ? "http://a/current" : ""; }
    }

    /** 记录型的管理器：租约相关的几个只读入口由测试给值 */
    private static final class FakeManager extends BrowserManager {
        final FakeSession fake = new FakeSession();
        final BrowserTabHandle handle = new BrowserTabHandle();
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        volatile String leased, familyLease, leaseOwner, familyActive = "T-family";
        FakeManager(String modelTarget) {
            super(new BrowserConfig());
            handle.bind(modelTarget);
            bindTabHandle("s1", handle);
        }
        @Override public BrowserSession session() { return fake; }
        @Override public BrowserSession existingSession() { return fake; }
        @Override public String browserEndpointIfRunning() { return "ws://127.0.0.1:1/devtools/browser/none"; }
        @Override public String mirrorVersion() { return null; }
        @Override public boolean revealPlacedWindow() { return false; }
        @Override public BrowserTabHandle tabHandle(String sessionId) { return "s1".equals(sessionId) ? handle : null; }
        @Override public String mirrorTargetId(String sessionId) { calls.add("旧链:" + sessionId); return handle.bound() ? handle.targetId() : "T-A"; }
        @Override public String familyActiveTargetId(String sessionId, String mainSessionId) { return familyActive; }
        @Override public String leasedMirrorTargetId(String sessionId) { calls.add("租约:" + sessionId); return leased; }
        @Override public String familyRecentLeasedTargetId(String mainSessionId) { calls.add("家族租约:" + mainSessionId); return familyLease; }
        @Override public String leaseOwnerOfTarget(String targetId) { return leaseOwner; }
        @Override public String knownTabUrl(String targetId) { return "http://x/known"; }
        int count(String prefix) {
            synchronized (calls) { int n = 0; for (String call : calls) if (call.startsWith(prefix)) n++; return n; }
        }
    }

    private final List<BrowserDockPane> panes = new ArrayList<BrowserDockPane>();

    @After public void closePanes() throws Exception { for (BrowserDockPane pane : panes) fx(() -> { pane.close(); return null; }); }

    private BrowserDockPane pane(final BrowserManager manager) throws Exception {
        return fx(() -> {
            BrowserDockPane pane = new BrowserDockPane(() -> manager, () -> null, () -> 2,
                    (source, listener, maxFps) -> new BrowserMirror(source, listener, maxFps));
            pane.setPrefSize(600, 400);
            panes.add(pane);
            return pane;
        });
    }

    private static Object field(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try { Field f = type.getDeclaredField(name); f.setAccessible(true); return f.get(target); }
            catch (NoSuchFieldException higherUp) { type = type.getSuperclass(); }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object call(Object target, String name) throws Exception {
        return call(target, name, new Class<?>[0]);
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method method = BrowserDockPane.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        try { return method.invoke(target, args); }
        catch (java.lang.reflect.InvocationTargetException e) { throw (Exception) e.getCause(); }
    }

    private static String followTarget(final BrowserDockPane pane, final BrowserManager m, final String sid) throws Exception {
        return fx(() -> (String) call(pane, "followTarget", new Class<?>[]{BrowserManager.class, String.class}, m, sid));
    }

    private static String addressText(final BrowserDockPane pane) throws Exception {
        return fx(() -> ((TextField) field(pane, "address")).getText());
    }

    private static void setAddressFocused(final BrowserDockPane pane, final boolean focused) throws Exception {
        fx(() -> {
            TextField address = (TextField) field(pane, "address");
            Method setFocused = Node.class.getDeclaredMethod("setFocused", boolean.class);
            setFocused.setAccessible(true);
            setFocused.invoke(address, focused);
            return null;
        });
    }

    @Test public void theMirrorFollowsTheLeasedTabBeforeTheOldFallbackChain() throws Exception {
        FakeManager m = new FakeManager("T-model");
        m.leased = "T-lease";
        m.familyLease = "T-lease-family";
        BrowserDockPane pane = pane(m);
        assertEquals("本会话正在用的页签优先", "T-lease", followTarget(pane, m, "s1"));
        assertEquals("有租约就不去问旧链", 0, m.count("旧链:"));
        m.leased = null;
        assertEquals("本会话没租约：看家族里最近在用的", "T-lease-family", followTarget(pane, m, "s1"));
        m.familyLease = null;
        assertEquals("都没有：走原来的回退链", "T-family", followTarget(pane, m, "s1"));
        m.familyActive = null;
        assertEquals("最后才是镜像原先的目标", "T-model", followTarget(pane, m, "s1"));
        assertEquals("四轮里只有最后一轮问了一次旧链", 1, m.count("旧链:"));
    }

    @Test public void theAddressBarShowsTheViewedTabUnlessTheUserIsTyping() throws Exception {
        FakeManager m = new FakeManager("T-model");
        BrowserDockPane pane = pane(m);
        fx(() -> {
            @SuppressWarnings("unchecked") ComboBox<BrowserDockPane.TabItem> tabs = (ComboBox<BrowserDockPane.TabItem>) field(pane, "tabs");
            tabs.setItems(javafx.collections.FXCollections.observableArrayList(
                    new BrowserDockPane.TabItem("T-1", "页签一", "http://x/one"), new BrowserDockPane.TabItem("T-2", "页签二", "http://x/two")));
            return null;
        });
        fx(() -> { call(pane, "syncAddressFromViewedTab"); return null; });
        assertEquals("没有正在看的页签时不动地址栏", "", addressText(pane));

        fx(() -> { set(pane, "currentTargetId", "T-1"); call(pane, "syncAddressFromViewedTab"); return null; });
        assertEquals("http://x/one", addressText(pane));
        fx(() -> { set(pane, "currentTargetId", "T-3"); call(pane, "syncAddressFromViewedTab"); return null; });
        assertEquals("清单里没有的页签：问管理器内存里已知的地址（不连 Chrome）", "http://x/known", addressText(pane));

        setAddressFocused(pane, true);
        try {
            fx(() -> { ((TextField) field(pane, "address")).setText("http://typing"); set(pane, "currentTargetId", "T-2"); call(pane, "syncAddressFromViewedTab"); return null; });
            assertEquals("用户正在地址框里打字：不覆盖", "http://typing", addressText(pane));
        } finally { setAddressFocused(pane, false); }
        fx(() -> { call(pane, "syncAddressFromViewedTab"); return null; });
        assertEquals("离开地址框以后接着跟", "http://x/two", addressText(pane));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try { Field f = type.getDeclaredField(name); f.setAccessible(true); f.set(target, value); return; }
            catch (NoSuchFieldException higherUp) { type = type.getSuperclass(); }
        }
        throw new NoSuchFieldException(name);
    }

    @Test public void changingTheConversationClearsTheStaleFrame() throws Exception {
        FakeManager m = new FakeManager("T-model");
        BrowserDockPane pane = pane(m);
        final javafx.scene.control.Label[] placeholder = new javafx.scene.control.Label[1];
        fx(() -> {
            ImageView view = (ImageView) field(pane, "view");
            placeholder[0] = (javafx.scene.control.Label) field(pane, "placeholder");
            BufferedImage image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
            pane.setSession("s1");
            view.setImage(javafx.embed.swing.SwingFXUtils.toFXImage(image, null));
            assertTrue(view.getImage() != null);
            pane.setSession("s1");
            assertTrue("同一个对话：画面还在", view.getImage() != null);
            pane.setSession("s2");
            assertNull("换了对话：上一个对话的残帧清掉", view.getImage());
            return null;
        });
        assertEquals("正在接入当前对话的浏览器页签…", placeholder[0].getText());
        fx(() -> { call(pane, "render"); return null; });
        assertEquals("画面还没来，占位继续说正在接入", "正在接入当前对话的浏览器页签…", placeholder[0].getText());
    }

    @Test public void theTabDropdownLabelsWhoseLeaseEachTabIs() throws Exception {
        FakeManager m = new FakeManager("T-model");
        BrowserDockPane pane = pane(m);
        fx(() -> { pane.setSession("s1"); return null; });
        m.leaseOwner = "s1";
        assertEquals("[当前对话] ", fx(() -> call(pane, "ownerTagOf", new Class<?>[]{String.class}, "T-x")));
        m.leaseOwner = "s1-agent-c1";
        assertEquals("[子任务] ", fx(() -> call(pane, "ownerTagOf", new Class<?>[]{String.class}, "T-x")));
        m.leaseOwner = "s2";
        assertEquals("[其它对话] ", fx(() -> call(pane, "ownerTagOf", new Class<?>[]{String.class}, "T-x")));
        m.leaseOwner = "  ";
        assertEquals("没有租约就不标", "", fx(() -> call(pane, "ownerTagOf", new Class<?>[]{String.class}, "T-x")));

        assertEquals("[当前对话] 标题 — u", new BrowserDockPane.TabItem("T", "标题", "u", "[当前对话] ").toString());
        assertEquals("三参构造的老写法：文字不变", "标题 — u", new BrowserDockPane.TabItem("T", "标题", "u").toString());
        assertEquals("(无标题) — u", new BrowserDockPane.TabItem("T", "", "u", null).toString());
        List<BrowserDockPane.TabItem> a = new ArrayList<BrowserDockPane.TabItem>(), b = new ArrayList<BrowserDockPane.TabItem>();
        a.add(new BrowserDockPane.TabItem("T", "标题", "u"));
        b.add(new BrowserDockPane.TabItem("T", "标题", "u"));
        assertEquals("归属没变：算同一份清单，不刷新下拉", Boolean.TRUE, call(null, "sameItems", new Class<?>[]{List.class, List.class}, a, b));
        b.set(0, new BrowserDockPane.TabItem("T", "标题", "u", "[子任务] "));
        assertEquals("归属变了：要刷新下拉", Boolean.FALSE, call(null, "sameItems", new Class<?>[]{List.class, List.class}, a, b));
    }

    @Test public void thePanelWiresRecoveryIntoTheMirrorItCreates() throws Exception {
        FakeManager m = new FakeManager("T-model");
        BrowserDockPane pane = fx(() -> {
            BrowserDockPane created = new BrowserDockPane(() -> m, () -> null, () -> 2);
            created.setPrefSize(600, 400);
            panes.add(created);
            created.panelShown();
            return created;
        });
        eventually("面板建好了自己的镜像", () -> field(pane, "mirror") != null);
        BrowserMirror mirror = (BrowserMirror) field(pane, "mirror");
        Method retry = BrowserMirror.class.getDeclaredMethod("hiddenRetryAfterMs", boolean.class);
        retry.setAccessible(true);
        Method params = BrowserMirror.class.getDeclaredMethod("buildIdleShotParams", boolean.class, boolean.class, int.class);
        params.setAccessible(true);
        assertEquals("后台页截图失败后按配置的间隔重试（面板接的默认 4 秒）", 4000L, ((Long) retry.invoke(mirror, false)).longValue());
        assertEquals("最小化仍按原来的 15 秒", 15000L, ((Long) retry.invoke(mirror, true)).longValue());
        assertTrue("后台页用快速截图参数", ((com.google.gson.JsonObject) params.invoke(mirror, false, true, 1)).has("fromSurface"));
    }

    @Test public void watchingIsSuspendedOnlyWhenARealStageIsIconified() throws Exception {
        FakeManager m = new FakeManager("T-model");
        BrowserDockPane pane = pane(m);
        assertEquals("面板不在任何 Stage 里：不挂起", Boolean.FALSE, field(pane, "stageIconifiedViewerSuspended"));
        fx(() -> { call(pane, "watchViewerStage", new Class<?>[]{javafx.stage.Window.class}, (Object) null); return null; });
        assertEquals(Boolean.FALSE, field(pane, "stageIconifiedViewerSuspended"));
        fx(() -> { call(pane, "refreshViewerSuspended", new Class<?>[]{boolean.class}, true); return null; });
        assertEquals("真窗口最小化：挂起", Boolean.TRUE, field(pane, "stageIconifiedViewerSuspended"));
        fx(() -> { call(pane, "refreshViewerSuspended", new Class<?>[]{boolean.class}, false); return null; });
        assertEquals("还原以后恢复", Boolean.FALSE, field(pane, "stageIconifiedViewerSuspended"));
    }

    @Test public void aNormalPanelWithoutAnyLeaseFallsBackExactlyAsBefore() throws Exception {
        FakeManager m = new FakeManager("T-model");
        BrowserDockPane pane = pane(m);
        assertEquals("T-family", followTarget(pane, m, "s1"));
        assertEquals(1, m.count("租约:"));
        assertEquals(1, m.count("家族租约:"));
        assertEquals("家族回退先于旧链，旧链这一轮不问", 0, m.count("旧链:"));
    }
}
