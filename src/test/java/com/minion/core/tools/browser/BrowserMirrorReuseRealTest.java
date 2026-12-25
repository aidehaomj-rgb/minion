package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 面板换页签时沿用调试连接（浏览器对标 P1-4）在本机真实 Chrome 上的那一份：真走 {@code Target.detachFromTarget} →
 * {@code Target.attachToTarget} → 重新开推流，同一条浏览器级连接不断开、不重新握手，新页签的推流帧照常源源而来；
 * tools.json 关掉复用（browser.mirrorReuseConnection=false）才回到每次换页签断开重连。
 * Chrome 是测试自己起的无头实例（空闲端口、临时用户目录，用完销毁），页面只来自本机回环上的夹具服务器；没装 Chrome 的机器上整类跳过。
 */
public class BrowserMirrorReuseRealTest {
    static BrowserFixtureServer fixtures;
    static RealChrome chrome;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
    }

    @AfterClass public static void stop() {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    /** 让页面一直重画（红绿来回换），推流才有源源不断的帧 */
    private static void keepRepainting(BrowserSession session) throws IOException {
        session.evaluate("setInterval(function(){var b=document.body;b.style.background=b.style.background==='rgb(255, 0, 0)'?'#0f0':'#f00';},100);'ok'");
    }

    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(25);
        }
        fail("等不到：" + what);
    }

    private static final class Recorder implements BrowserMirror.Listener {
        final AtomicInteger pushed = new AtomicInteger();   // 带视口尺寸的 = 推流帧（兜底截图不带）
        volatile String current = "";
        final List<String> targets = Collections.synchronizedList(new ArrayList<String>());
        final List<String> statuses = Collections.synchronizedList(new ArrayList<String>());
        @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) {
            if (viewportWidth > 0) pushed.incrementAndGet();
        }
        @Override public void status(String text, boolean connected) { statuses.add(text); }
        @Override public void target(String targetId) { current = targetId; targets.add(targetId); }
        String lastTarget() { synchronized (targets) { return targets.isEmpty() ? "" : targets.get(targets.size() - 1); } }
        boolean saidFailure() { synchronized (statuses) { for (String text : statuses) if (text.startsWith("连接失败")) return true; return false; } }
    }

    @Test public void theRealMirrorSwitchesTabsOnTheSameConnectionAndKeepsReceivingFrames() throws Exception {
        BrowserManager manager = chrome.manager();
        try {
            BrowserSession session = manager.session();
            ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/plain.html")));
            if (!opened.ok) fail("open: " + opened.output);
            keepRepainting(session);
            final String first = session.currentTabId();
            final String[] shown = {first};
            final AtomicInteger connections = new AtomicInteger();
            Recorder recorder = new Recorder();
            BrowserMirror mirror = new BrowserMirror(new BrowserMirror.Source() {
                @Override public String browserEndpoint() { return manager.browserEndpointIfRunning(); }
                @Override public String targetId() { return shown[0]; }
                @Override public boolean screencastEnabled() { return true; }
            }, recorder, 0, () -> { connections.incrementAndGet(); return new CdpClient(5000, 10000); });
            try {
                mirror.start();
                eventually("第一个页签的推流帧", () -> recorder.pushed.get() >= 3 && first.equals(recorder.lastTarget()));
                assertEquals("一条浏览器级连接", 1, connections.get());

                // 模型新开了一个页签（它成了窗口里最前面那一页）：面板跟过去
                String second = session.createTab(fixtures.url("/plain.html?second=1"));
                assertFalse(first.equals(second));
                session.switchTab(second);
                // browser.switchTabTouchGlobalCurrent=false（默认）下 switchTab 只进页签上下文、不改共用的 current：
                // 重画脚本必须在第二个页签自己的上下文（onTab）里注入，否则只会在旧页 first 上跑，second 静止不出推流帧
                session.onTab(second, () -> { keepRepainting(session); return null; });
                Thread.sleep(300);
                int before = recorder.pushed.get();
                long started = System.currentTimeMillis();
                shown[0] = second;
                mirror.poke();
                eventually("同一条连接上换到新页签，新页签的推流帧源源而来", () -> second.equals(recorder.lastTarget())
                        && recorder.pushed.get() >= before + 3);
                long took = System.currentTimeMillis() - started;
                Thread.sleep(500);
                // 主断言：底层连接没断、没走重连握手、切到新页签后推流帧持续到达；墙钟只作宽松兜底
                assertEquals("软切换沿用同一条底层连接、没有重新建连接", 1, connections.get());
                assertFalse("换页签不报连接失败：" + recorder.statuses, recorder.saidFailure());
                assertTrue("换页签没有退化成反复重连握手（实际 " + took + " 毫秒）", took < 5000);

                // tools.json 关掉复用：回到 2.4.40 的旧行为，每次换页签都断开重连
                mirror.setReuseConnectionSupplier(() -> false);
                shown[0] = first;
                mirror.poke();
                eventually("关掉复用：换一条新连接附着回去", () -> first.equals(recorder.lastTarget()) && connections.get() == 2);
            } finally { mirror.close(); }
        } finally { manager.shutdown(); }
    }
}
