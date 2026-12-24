package com.minion.gui.cursor;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTool;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.SnapshotParameters;
import javafx.scene.canvas.Canvas;
import javafx.scene.image.Image;
import javafx.scene.image.PixelReader;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * 端到端（光标链路零 mock）：真实 BrowserActionTool / BrowserTool 工具入口 → 真实 BrowserSession（FakeCdp 传输，不启真 Chrome）
 * → 真实 BrowserAgentActionHub（含 wireAgentCursor 开关）→ 真实 BrowserCursorBridge（Platform.runLater poster 并泵 FX 循环）
 * → 真实 AgentCursorOverlay（挂在真实 Scene 的 StackPane 里）→ canvas 快照非透明像素。
 */
public class BrowserToolCursorEndToEndFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(JFXPanel::new);
        Platform.setImplicitExit(false);
    }

    /** 假页面直连 CDP（参照 BrowserAgentActionSourceTest.FakeCdp）：主框架 F-P1，#save 框 [200,100]-[260,120]（中心 230,110），#done 点击后回执 */
    private static final class FakeCdp extends CdpClient {
        volatile boolean clicked;
        private CdpClient.NavigationListener navigation;
        final AtomicInteger scrollScripts = new AtomicInteger();

        FakeCdp() { super(1000, 1000); }

        @Override public boolean isConnected() { return true; }

        @Override public void setNavigationListener(CdpClient.NavigationListener listener) {
            navigation = listener;
            super.setNavigationListener(listener);
        }

        void mainFrameNavigated(String url) { if (navigation != null) navigation.mainFrameNavigated(null, "F-P1", url); }

        @Override public JsonObject command(String method, JsonObject params) {
            JsonObject r = new JsonObject();
            if ("Page.navigate".equals(method)) {
                r.addProperty("frameId", "F-P1");
            } else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F-P1"); frame.addProperty("url", "http://oa/top");
                JsonObject tree = new JsonObject(); tree.add("frame", frame); r.add("frameTree", tree);
            } else if ("Runtime.evaluate".equals(method)) {
                JsonObject result = new JsonObject();
                result.add("value", evaluate(params.has("expression") ? params.get("expression").getAsString() : ""));
                r.add("result", result);
            } else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject();
                viewport.addProperty("clientWidth", 800); viewport.addProperty("clientHeight", 600);
                r.add("cssLayoutViewport", viewport);
            }
            return r;
        }

        private JsonElement evaluate(String expression) {
            if (expression.contains("scrollBy")) {
                scrollScripts.incrementAndGet();
                return new JsonPrimitive("已滚动，尚未证明新数据加载");
            }
            if (expression.contains("hitText") && expression.contains("hitSelector")) {
                JsonObject probe = new JsonObject(); probe.addProperty("executed", true);
                probe.addProperty("text", ""); probe.addProperty("hitText", ""); probe.addProperty("hitSelector", ""); probe.addProperty("submission", false);
                return probe;
            }
            if (expression.contains("minionNewWindow")) {
                JsonObject none = new JsonObject(); none.addProperty("minionNewWindow", "");
                return none;
            }
            if (expression.contains("return info;")) return scene(expression);
            if (expression.contains("document.readyState")) return new JsonPrimitive("complete");
            if (expression.contains("e.click();") || expression.contains("e.value=")) {
                if (expression.contains("e.click();")) clicked = true;
                JsonObject done = new JsonObject(); done.addProperty("executed", true);
                return done;
            }
            if (expression.contains("location.href")) return new JsonPrimitive("http://oa/top");
            return new JsonPrimitive(true);
        }

        private JsonObject scene(String expression) {
            boolean done = expression.contains("\"#done\""), save = expression.contains("\"#save\"");
            JsonObject scene = new JsonObject();
            scene.addProperty("pageVersion", "pv"); scene.addProperty("title", "t"); scene.addProperty("url", "http://oa/top");
            scene.addProperty("visible", true); scene.addProperty("interactive", true); scene.addProperty("matches", 1);
            scene.addProperty("disabled", false); scene.addProperty("authRequired", false);
            scene.addProperty("scrollX", 0); scene.addProperty("scrollY", 0);
            scene.addProperty("viewportWidth", 800); scene.addProperty("viewportHeight", 600);
            scene.addProperty("text", done ? (clicked ? "saved" : "anchor") : "保存");
            scene.addProperty("tag", "BUTTON");
            scene.addProperty("value", "");
            if (save || !done) {
                JsonObject rect = new JsonObject();
                rect.addProperty("x", 200); rect.addProperty("y", 100); rect.addProperty("width", 60); rect.addProperty("height", 20);
                scene.add("rect", rect);
            }
            return scene;
        }
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object v = pairs[i + 1];
            if (v instanceof JsonElement) o.add(String.valueOf(pairs[i]), (JsonElement) v);
            else if (v instanceof Number) o.addProperty(String.valueOf(pairs[i]), (Number) v);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(v));
        }
        return o;
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        return f.get(30, TimeUnit.SECONDS);
    }

    private interface Condition { boolean ok() throws Exception; }

    /** 泵 JavaFX 事件循环（runLater barrier + 短暂等待 Hub worker / 解码 / poster 投递），直到条件成立 */
    private static void pumpUntil(String what, long timeoutMs, Condition condition) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        AssertionError last = null;
        while (System.currentTimeMillis() < deadline) {
            fx(() -> null);
            boolean ok;
            try { ok = condition.ok(); } catch (AssertionError e) { last = e; ok = false; }
            if (ok) { fx(() -> null); return; }
            Thread.sleep(20);
        }
        if (last != null) throw last;
        fail("等不到（FX 已泵排）：" + what);
    }

    private BrowserSession session;
    private FakeCdp cdp;
    private BrowserManager manager;
    private BrowserCursorBridge bridge;
    private AgentCursorOverlay overlay;
    private final AtomicLong clock = new AtomicLong(50_000L);
    private final AtomicInteger autoShows = new AtomicInteger();

    @After public void cleanUp() throws Exception {
        try {
            fx(() -> {
                if (bridge != null) bridge.close();
                if (overlay != null) { overlay.setEnabled(false); overlay.clearAndStop(); }
                return null;
            });
        } catch (Exception ignored) { }
        if (session != null) { try { session.close(); } catch (RuntimeException ignored) { } }
    }

    private void setUpChain(boolean openFirst) throws Exception {
        clock.set(50_000L);
        cdp = new FakeCdp();
        session = new BrowserSession(new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 1000), cdp);
        if (openFirst) session.open("http://oa/top");
        manager = BrowserManager.ofSession(session);   // ofSession 内部走真实 wireAgentCursor
        manager.config().agentCursorEnabled = true;
        session.setAgentCursorEnabledBy(() -> manager.config().agentCursorEnabled);

        fx(() -> {
            overlay = new AgentCursorOverlay(new AgentCursorMotionModel(clock::get), new AgentCursorOverlay.FxPoster() {
                @Override public void post(Runnable task) { Platform.runLater(task); }
            });
            StackPane root = new StackPane(overlay.view());
            root.setPrefSize(800, 600);
            new javafx.scene.Scene(root, 800, 600);
            root.resize(800, 600);
            root.applyCss();
            root.layout();
            overlay.setViewportMapping(0, 0, 800, 600, 800, 600);
            bridge = new BrowserCursorBridge(overlay, manager::existingSession,
                    () -> manager.config().agentCursorEnabled, autoShows::incrementAndGet,
                    () -> new BrowserCursorBridge.ViewportMapping(0, 0, 800, 600, 800, 600),
                    Platform::runLater);
            bridge.refreshNow();
            return null;
        });
        pumpUntil("桥通过真实 Hub 订阅成功且 overlay 可用", 10_000, () -> fx(() ->
                bridge.isSubscribed() && overlay.isEnabled() && overlay.view().isVisible()));
    }

    private int countAlphaPixels(final int x0, final int y0, final int w, final int h) throws Exception {
        return fx(() -> {
            overlay.runPendingFrameOnFx();
            Image snap = overlay.canvasNode().snapshot(new SnapshotParameters(), null);
            PixelReader pr = snap.getPixelReader();
            int count = 0;
            for (int y = y0; y < Math.min(snap.getHeight(), y0 + h); y++) {
                for (int x = x0; x < Math.min(snap.getWidth(), x0 + w); x++) {
                    if (((pr.getArgb(x, y) >>> 24) & 0xff) != 0) count++;
                }
            }
            return count;
        });
    }

    /** 只数箭头所在区域的像素（避开顶部 y=10..34 的状态胶囊），确保验的是光标本体不是胶囊底色 */
    private int arrowPixelsAt(double viewX, double viewY) throws Exception {
        return countAlphaPixels((int) viewX - 12, (int) viewY - 12, 34, 34);
    }

    @Test public void realSelectorClickAndScrollReachCanvasPixelsAndSurvive10sIdleAndNavigationEpoch() throws Exception {
        setUpChain(true);
        final Workspace workspace = new Workspace(tmp.getRoot().toString());
        BrowserActionTool tool = new BrowserActionTool(manager, workspace);

        // ① 真实 BrowserActionTool 选择器 click（r.act 脚本点击链路）——不手工 enqueue 任何事件
        ToolResult click = tool.execute(json("action", "click", "selector", "#save",
                "expectedVersion", "pv", "receiptSelector", "#done", "receiptText", "saved"));
        assertTrue("selector click 应成功: " + click.output, click.ok);

        pumpUntil("selector click 事件经 Hub→Bridge→Overlay 画到真实画布像素", 10_000, () ->
                overlay.model().isEpochBound() && Math.abs(overlay.model().getTargetCssX() - 230) < 1e-6
                        && arrowPixelsAt(230, 110) > 40);
        assertEquals("真实工具动作触发了自动弹出回调", 1, autoShows.get());

        // ② 推进模型时钟到动作结束后 +10 秒（模拟 LLM 思考间隔）：光标仍保持 alpha=1 可见且画布仍有光标像素
        clock.addAndGet(10_000L);
        assertEquals("默认 30s 阈值下 +10s 不应淡出", 1.0, overlay.model().getCursorAlpha(clock.get()), 0.0);
        assertTrue("+10s 后画布上光标本体仍然非透明可见（旧 1.5s 阈值此处 alpha=0、光标像素为 0）",
                arrowPixelsAt(overlay.model().getCurrentViewX(clock.get()), overlay.model().getCurrentViewY(clock.get())) > 40);

        // ③ 真实 BrowserActionTool scroll（普通 action=scroll，以前完全不发光标事件）
        ToolResult scroll = tool.execute(json("action", "scroll", "value", 500));
        assertTrue("scroll 工具调用成功: " + scroll.output, scroll.ok);
        assertEquals("页面确实执行了 scrollBy 脚本", 1, cdp.scrollScripts.get());
        pumpUntil("真实 scroll 工具动作产生 SCROLL 事件并画出滚动提示，指针保持可见", 10_000, () -> {
            for (AgentCursorMotionModel.Hint h : overlay.model().getHints())
                if (h.getDeltaY() == 500) return arrowPixelsAt(230, 110) > 40;
            return false;
        });

        // 滚动提示 400ms 过期后再等一段思考时间（距上次动作已约 15s）：指针仍停在最近位置可见
        clock.addAndGet(5_000L);
        assertEquals(1.0, overlay.model().getCursorAlpha(clock.get()), 0.0);
        assertTrue(arrowPixelsAt(overlay.model().getCurrentViewX(clock.get()), overlay.model().getCurrentViewY(clock.get())) > 40);

        // ④ 页面跳转 advanceEpoch：旧代次光标被 CLEAR 清掉；随后在新页面上跑真实点击，桥 clearAndStop 后模型重新 bind 新 epoch 画出光标
        final long oldEpoch = overlay.model().getSessionEpoch();
        session.agentActions().advanceEpoch("页面跳转");
        pumpUntil("advanceEpoch 发出的 CLEAR 经桥清掉旧页面指针", 10_000,
                () -> fx(() -> !overlay.model().isEpochBound()));

        cdp.clicked = false;   // 新页面回执尚未达成，第二次点击会真正执行而非 already_satisfied
        ToolResult clickAfterNav = tool.execute(json("action", "click", "selector", "#save",
                "expectedVersion", "pv", "receiptSelector", "#done", "receiptText", "saved"));
        assertTrue("导航后新页面点击应成功: " + clickAfterNav.output, clickAfterNav.ok);
        pumpUntil("advanceEpoch 之后新动作在新代次重新 bind 并画出光标像素", 10_000, () -> {
            long hubEpoch = session.agentActions().epoch();
            return overlay.model().isEpochBound()
                    && overlay.model().getSessionEpoch() > oldEpoch
                    && overlay.model().getSessionEpoch() == hubEpoch
                    && arrowPixelsAt(230, 110) > 40;
        });

        // 开关关闭：同一真实工具链路不再画光标；重新打开后恢复
        manager.config().agentCursorEnabled = false;
        bridge.refreshNow();
        pumpUntil("开关关闭后桥注销订阅并清屏隐藏", 10_000, () -> fx(() -> !bridge.isSubscribed() && !overlay.isEnabled()));
        manager.config().agentCursorEnabled = true;
        bridge.refreshNow();
        pumpUntil("开关重新打开后桥重新订阅", 10_000, () -> fx(() -> bridge.isSubscribed() && overlay.isEnabled()));
    }

    @Test public void realBrowserToolOpenEmitsCursorAndRedrawsOnNewPageEpochAfterSecondOpen() throws Exception {
        setUpChain(false);   // 不预先 open：真实 BrowserTool(open) 负责第一次连接与导航
        BrowserTool browserTool = new BrowserTool(manager);

        ToolResult first = browserTool.execute(json("action", "open", "url", "http://oa/top"));
        assertTrue("第一次 open 成功: " + first.output, first.ok);
        // 首次导航锚点取视口中心 (400,300)（FakeCdp cssLayoutViewport 800x600）
        pumpUntil("BrowserTool open 完成后在新页面上画出光标像素（未被 advanceEpoch 清完就丢）", 10_000, () ->
                overlay.model().isEpochBound()
                        && overlay.model().getSessionEpoch() == session.agentActions().epoch()
                        && arrowPixelsAt(400, 300) > 40);

        final long firstEpoch = session.agentActions().epoch();
        ToolResult second = browserTool.execute(json("action", "open", "url", "http://oa/next"));
        assertTrue("第二次 open 成功: " + second.output, second.ok);
        pumpUntil("第二次 open 换代次后新页面上重新画出光标像素", 10_000, () ->
                session.agentActions().epoch() > firstEpoch
                        && overlay.model().isEpochBound()
                        && overlay.model().getSessionEpoch() == session.agentActions().epoch()
                        && arrowPixelsAt(400, 300) > 40);
        assertTrue(arrowPixelsAt(400, 300) > 40);
    }
}
