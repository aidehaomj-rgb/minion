package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.tools.browser.BrowserMirror;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.gui.cursor.BrowserCursorBridge;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.image.Image;
import javafx.scene.image.PixelReader;
import javafx.scene.paint.Color;
import javafx.scene.SnapshotParameters;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** BrowserDockPane 与 AgentCursorOverlay 挂载接线（JFXPanel 不开窗口，不连 Chrome）。 */
public class BrowserDockPaneCursorFxTest {
    @BeforeClass public static void toolkit() {
        try {
            javax.swing.SwingUtilities.invokeAndWait(JFXPanel::new);
        } catch (Exception e) { throw new RuntimeException(e); }
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        try { return f.get(30, TimeUnit.SECONDS); }
        catch (TimeoutException t) { throw new AssertionError("FX 线程 30 秒未响应", t); }
    }

    private static void eventually(String what, Callable<Boolean> cond) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            if (cond.call()) return;
            Thread.sleep(25);
        }
        fail("等不到：" + what);
    }

    private static byte[] jpeg(int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpeg", out);
        return out.toByteArray();
    }

    private static final class RecordingMirrors implements BrowserDockPane.Mirrors {
        final List<BrowserMirror> made = new ArrayList<BrowserMirror>();
        BrowserMirror.Listener lastListener;
        @Override public BrowserMirror create(BrowserMirror.Source source, BrowserMirror.Listener listener, int maxFps) {
            BrowserMirror m = new BrowserMirror(source, listener, maxFps);
            made.add(m);
            lastListener = listener;
            return m;
        }
    }

    private static class FakeManager extends BrowserManager {
        final BrowserSession fakeSession;
        final BrowserTabHandle handle = new BrowserTabHandle();
        final List<String> calls = new ArrayList<String>();

        FakeManager(BrowserSession fake) {
            super(new BrowserConfig());
            this.fakeSession = fake;
            bindTabHandle("s1", handle);
        }
        @Override public BrowserSession session() { return fakeSession; }
        @Override public BrowserSession existingSession() { return fakeSession; }
        @Override public String browserEndpointIfRunning() { return null; }
        @Override public BrowserTabHandle tabHandle(String sessionId) { return handle; }
        @Override public JsonObject latchState(String sessionId) { return new JsonObject(); }
        @Override public JsonObject pauseForUserTakeover(String sessionId) {
            calls.add("managerTakeover@" + Thread.currentThread().getName());
            JsonObject r = new JsonObject(); r.addProperty("status", "waiting_user"); r.addProperty("userTakeover", true);
            return r;
        }
    }

    private static BrowserSession bareSessionOverridePause(AtomicInteger sessionPauseCalls, List<String> threads) {
        String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        return new BrowserSession(new ChromeLauncher(noChrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)) {
            @Override public List<String[]> tabSummaries() { return java.util.Collections.singletonList(new String[]{"T-1", "测试页", "http://127.0.0.1/"}); }
            @Override public synchronized String currentTabId() { return "T-1"; }
            @Override public synchronized JsonObject pauseForUserTakeover() {
                sessionPauseCalls.incrementAndGet();
                threads.add(Thread.currentThread().getName() + ":" + Thread.currentThread().isDaemon());
                JsonObject r = new JsonObject(); r.addProperty("status", "waiting_user"); r.addProperty("userTakeover", true);
                return r;
            }
        };
    }

    private final List<BrowserDockPane> panes = new ArrayList<BrowserDockPane>();

    @After public void tearDown() throws Exception {
        fx(() -> { for (BrowserDockPane p : panes) p.close(); return null; });
        panes.clear();
    }

    @Test public void overlayIsTopmostMouseTransparentAndFollowsAgentCursorEnabledSwitch() throws Exception {
        FakeManager manager = new FakeManager(bareSessionOverridePause(new AtomicInteger(), new ArrayList<String>()));
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = fx(() -> {
            BrowserDockPane p = new BrowserDockPane(() -> manager, () -> null, () -> 2, mirrors);
            p.setPrefSize(600, 400);
            new Scene(p, 600, 400);
            p.applyCss();
            p.layout();
            ((Parent) p.getCenter()).layout();
            panes.add(p);
            return p;
        });

        assertTrue(pane.cursorBridge() != null);
        assertTrue(fx(() -> {
            Parent stage = (Parent) pane.getCenter();
            List<Node> children = stage.getChildrenUnmodifiable();
            int overlayIdx = children.indexOf(pane.agentCursorOverlay().view());
            return overlayIdx == children.size() - 1
                    && overlayIdx > children.indexOf(pane.view())
                    && overlayIdx > children.indexOf(pane.hudCanvas());
        }));
        assertTrue(fx(() -> pane.agentCursorOverlay().view().isMouseTransparent()));
        Node child = ((Parent) pane.agentCursorOverlay().view()).getChildrenUnmodifiable().get(0);
        assertTrue(fx(child::isMouseTransparent));

        pane.panelShown();
        eventually("开关默认开：overlay 订阅会话 hub 且显示可用", () -> {
            fx(() -> null);
            return pane.agentCursorOverlay().isEnabled() && pane.agentCursorOverlay().view().isVisible()
                    && pane.cursorBridge().isSubscribed();
        });

        // 收到一帧镜像后画一个 aim/press，画布有非透明像素；再验证开关关闭后清干净并隐藏节点
        mirrors.lastListener.frame(jpeg(800, 600), 0, 0, 800, 600);
        eventually("镜像帧贴到 ImageView", () -> fx(() -> pane.view().getImage() != null));
        fx(() -> {
            pane.applyCss();
            pane.layout();
            ((Parent) pane.getCenter()).layout();
            pane.cursorBridge().triggerSyncMapping();
            pane.agentCursorOverlay().aim(1, 1, 400, 300, true, "clicking", "点击");
            pane.agentCursorOverlay().press(1, 2, 400, 300);
            return null;
        });
        eventually("活动光标启动计时器画点", () -> fx(() -> canvasHasVisiblePixel(pane)));

        manager.config().agentCursorEnabled = false;
        pane.cursorBridge().triggerRefresh();
        eventually("agentCursorEnabled=false：隐藏 overlay、停止绘制并注销订阅", () -> {
            fx(() -> null);
            return !pane.agentCursorOverlay().isEnabled() && !pane.agentCursorOverlay().view().isVisible()
                    && !pane.cursorBridge().isSubscribed();
        });
        eventually("关闭后画布全透明", () -> fx(() -> !canvasHasVisiblePixel(pane)));

        manager.config().agentCursorEnabled = true;
        pane.cursorBridge().triggerRefresh();
        eventually("重新打开开关：恢复订阅与 overlay", () -> {
            fx(() -> null);
            return pane.agentCursorOverlay().isEnabled() && pane.agentCursorOverlay().view().isVisible()
                    && pane.cursorBridge().isSubscribed();
        });
    }

    private static boolean canvasHasVisiblePixel(BrowserDockPane pane) {
        Canvas canvas = (Canvas) ((Parent) pane.agentCursorOverlay().view()).getChildrenUnmodifiable().get(0);
        SnapshotParameters params = new SnapshotParameters();
        params.setFill(Color.TRANSPARENT);
        Image snap = canvas.snapshot(params, null);
        if (snap == null || snap.getWidth() <= 0 || snap.getHeight() <= 0) return false;
        PixelReader pr = snap.getPixelReader();
        for (int y = 0; y < (int) snap.getHeight(); y++) {
            for (int x = 0; x < (int) snap.getWidth(); x++) {
                if (((pr.getArgb(x, y) >>> 24) & 0xff) != 0) return true;
            }
        }
        return false;
    }

    @Test public void firstAgentEventAutoSelectsBrowserTabOnceAndNeverPullsBackAfterUserSwitchesAway() throws Exception {
        FakeManager manager = new FakeManager(bareSessionOverridePause(new AtomicInteger(), new ArrayList<String>()));
        BrowserDockPane pane = fx(() -> {
            BrowserDockPane p = new BrowserDockPane(() -> manager, () -> null, () -> 2, new RecordingMirrors());
            panes.add(p);
            return p;
        });
        final TabPane tabs = fx(TabPane::new);
        final Tab previewTab = new Tab("预览", new javafx.scene.control.Label("preview"));
        previewTab.setClosable(false);
        final Tab browserTab = new Tab("浏览器", pane);
        browserTab.setClosable(false);
        AtomicInteger tabSwitches = new AtomicInteger();
        fx(() -> {
            tabs.getTabs().addAll(previewTab, browserTab);
            tabs.getSelectionModel().select(previewTab);
            tabs.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> {
                if (a == browserTab) { pane.panelHidden(); tabSwitches.incrementAndGet(); }
                if (b == browserTab) { pane.panelShown(); tabSwitches.incrementAndGet(); }
            });
            // 与 WorkspaceDock 一样复用手动切到「浏览器」页签的内部选中动作
            pane.setAutoShowBrowserAction(() -> tabs.getSelectionModel().select(browserTab));
            new Scene(tabs, 800, 600);
            return null;
        });
        assertFalse(pane.shown());
        eventually("桥接已订阅会话 hub（再发射，避免首批发到零订阅者）", () -> fx(() -> pane.cursorBridge().isSubscribed()));

        // 后台线程从真实 hub 发射首个动作事件（模拟模型打开 / 使用浏览器）
        Thread emitter = new Thread(() -> {
            com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Action a =
                    manager.fakeSession.agentActions().begin("点击", "clicking");
            a.aim(100, 120, "PLAN_POINT");
            a.press(100, 120);
            a.release(100, 120);
            a.result(true, false, "已核对");
            a.end();
        });
        emitter.start();
        emitter.join(5000);

        eventually("首个非 CLEAR 浏览器事件自动选中「浏览器」页签并开始镜像", () -> fx(() ->
                tabs.getSelectionModel().getSelectedItem() == browserTab && pane.shown()));
        Thread.sleep(200);
        fx(() -> null);
        int switchesAfterFirst = tabSwitches.get();
        assertEquals("选中浏览器页只切了一次（preview → browser）", 1, switchesAfterFirst);

        // 后续动作不反复切页
        for (int i = 0; i < 5; i++) {
            Thread t = new Thread(() -> {
                com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Action a =
                        manager.fakeSession.agentActions().begin("滚动", "scrolling");
                a.scroll(100, 120, "PLAN_POINT", 0, 100);
                a.end();
            });
            t.start();
            t.join(5000);
        }
        Thread.sleep(200);
        fx(() -> null);
        assertEquals("后续动作不再触发页签切换", switchesAfterFirst, tabSwitches.get());

        // 用户手动切回预览页：后续浏览器事件绝不把用户拽回去
        fx(() -> { tabs.getSelectionModel().select(previewTab); return null; });
        assertFalse(pane.shown());
        Thread t = new Thread(() -> {
            com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Action a =
                    manager.fakeSession.agentActions().begin("点击", "clicking");
            a.aim(200, 200, "PLAN_POINT");
            a.end();
        });
        t.start();
        t.join(5000);
        Thread.sleep(300);
        fx(() -> null);
        assertEquals("用户手动切走后绝不拽回", 0, tabs.getSelectionModel().getSelectedIndex() == 1 ? 1 : 0);
        assertFalse(pane.shown());
    }

    @Test public void existingTakeoverButtonClearsCursorAndRunsHubTakeoverOnDaemonThreadWhileKeepingManagerPath() throws Exception {
        AtomicInteger sessionPauseCalls = new AtomicInteger();
        final List<String> threads = java.util.Collections.synchronizedList(new ArrayList<String>());
        BrowserSession fake = bareSessionOverridePause(sessionPauseCalls, threads);
        FakeManager manager = new FakeManager(fake);
        RecordingMirrors mirrors = new RecordingMirrors();
        BrowserDockPane pane = fx(() -> {
            BrowserDockPane p = new BrowserDockPane(() -> manager, () -> null, () -> 2, mirrors);
            new Scene(p, 600, 400);
            p.setSession("s1");
            panes.add(p);
            return p;
        });
        pane.panelShown();
        mirrors.lastListener.frame(jpeg(800, 600), 0, 0, 800, 600);
        eventually("接管前订阅就绪且镜像帧已贴上", () -> pane.cursorBridge().isSubscribed() && fx(() -> pane.view().getImage() != null));

        fx(() -> {
            pane.applyCss();
            pane.layout();
            ((Parent) pane.getCenter()).layout();
            BrowserCursorBridge.ViewportMapping m = pane.currentMappingForTest();
            pane.agentCursorOverlay().setViewportMapping(m.offsetX, m.offsetY, m.viewWidth, m.viewHeight, m.cssWidth, m.cssHeight);
            pane.agentCursorOverlay().aim(5, 1, 300, 200, true, "clicking", "点击");
            pane.agentCursorOverlay().press(5, 2, 300, 200);
            return null;
        });
        eventually("接管前光标已画到画布上", () -> fx(() -> canvasHasVisiblePixel(pane)));

        Boolean clicked = fx(() -> {
            for (Node n : ((Parent) pane.getTop()).getChildrenUnmodifiable()) {
                if (findAndFire(n)) return true;
            }
            return false;
        });
        assertTrue(clicked);

        eventually("会话级 requestTakeover 在后台守护线程执行并置上接管闩锁", () ->
                sessionPauseCalls.get() >= 1 && !threads.isEmpty());
        assertTrue("走的是 requestTakeover 会话入口", threads.get(0).startsWith("minion-browser-cursor-takeover:true"));
        assertFalse("绝不在 FX 线程调会话同步接管", threads.get(0).contains("JavaFX"));

        eventually("现有 manager.pauseForUserTakeover(sessionId) 路径也照常走原面板后台线程", () -> {
            synchronized (manager.calls) {
                for (String c : manager.calls) if (c.startsWith("managerTakeover@minion-browser-panel")) return true;
            }
            return false;
        });
        eventually("接管后视觉层立即清屏（画布全透明）", () -> fx(() -> !canvasHasVisiblePixel(pane)));
        eventually("原「你正在接管」状态提示不被覆盖", () -> fx(() -> pane.statusLabel().getText().contains("你正在接管")));
    }

    private static boolean findAndFire(Node n) {
        if (n instanceof javafx.scene.control.Button
                && "接管".equals(((javafx.scene.control.Button) n).getText())) {
            ((javafx.scene.control.Button) n).fire();
            return true;
        }
        if (n instanceof Parent) {
            for (Node child : ((Parent) n).getChildrenUnmodifiable()) if (findAndFire(child)) return true;
        }
        return false;
    }

    /** 自动弹出后首帧镜像晚于动作事件的场景：无帧时先收到 aim（映射无效画不出），约 2 秒状态行给出低干扰等待提示；
     *  第一帧镜像到达后无需新动作事件就按缓存的最近 aim 重画出像素，同时状态行恢复正常。 */
    @Test public void cursorPaintsCachedAimWhenFirstFrameArrivesAndWaitingFrameStatusRecovers() throws Exception {
        FakeManager manager = new FakeManager(bareSessionOverridePause(new AtomicInteger(), new ArrayList<String>()));
        RecordingMirrors mirrors = new RecordingMirrors();
        final AtomicInteger autoShows = new AtomicInteger();
        BrowserDockPane pane = fx(() -> {
            BrowserDockPane p = new BrowserDockPane(() -> manager, () -> null, () -> 2, mirrors);
            p.setPrefSize(600, 400);
            p.setAutoShowBrowserAction(autoShows::incrementAndGet);
            new Scene(p, 600, 400);
            p.applyCss();
            p.layout();
            ((Parent) p.getCenter()).layout();
            panes.add(p);
            return p;
        });
        pane.panelShown();
        eventually("开关默认开：桥已订阅会话 hub", () -> fx(() -> pane.cursorBridge().isSubscribed()));

        Thread t = new Thread(() -> {
            com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Action a =
                    manager.fakeSession.agentActions().begin("点击", "clicking");
            a.aim(400, 300, "PLAN_POINT");
            a.end();
        });
        t.start();
        t.join(5000);

        eventually("动作已触发一次自动弹出回调（aim 已应用到模型）", () -> fx(() -> autoShows.get() == 1));
        Thread.sleep(200);
        fx(() -> null);
        assertTrue("尚无镜像帧时映射无效、画布为空", fx(() -> pane.view().getImage() == null
                && !pane.currentMappingForTest().isValid() && !canvasHasVisiblePixel(pane)));

        eventually("持续约 2 秒无有效帧：状态行显示虚拟指针等待浏览器画面帧提示",
                () -> fx(() -> BrowserDockPane.CURSOR_WAITING_FRAME_TEXT.equals(pane.statusLabel().getText())));
        assertFalse("没有帧时不应伪造光标像素", fx(() -> canvasHasVisiblePixel(pane)));

        // 第一帧到达（没有发出任何新的浏览器动作事件）
        mirrors.lastListener.frame(jpeg(800, 600), 0, 0, 800, 600);
        eventually("映射变有效后立即补画最近 aim 的光标像素，且状态行恢复正常提示",
                () -> fx(() -> pane.view().getImage() != null
                        && pane.currentMappingForTest().isValid()
                        && canvasHasVisiblePixel(pane)
                        && !pane.statusLabel().getText().contains("虚拟指针等待浏览器画面帧")));

        // 开关关闭时不订阅、光标隐藏；重新打开后恢复
        manager.config().agentCursorEnabled = false;
        pane.cursorBridge().triggerRefresh();
        eventually("开关关闭：注销订阅并隐藏 overlay", () -> fx(() ->
                !pane.cursorBridge().isSubscribed() && !pane.agentCursorOverlay().isEnabled()
                        && !pane.agentCursorOverlay().view().isVisible()));
        manager.config().agentCursorEnabled = true;
        pane.cursorBridge().triggerRefresh();
        eventually("开关重新打开：恢复订阅与 overlay 可用", () -> fx(() ->
                pane.cursorBridge().isSubscribed() && pane.agentCursorOverlay().isEnabled()
                        && pane.agentCursorOverlay().view().isVisible()));
    }
}
