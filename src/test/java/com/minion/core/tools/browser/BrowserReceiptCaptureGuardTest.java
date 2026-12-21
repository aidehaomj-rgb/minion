package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** P2-5：captureReceipt 在会话锁内核对 activity.targetId 必须非空且与当前页签一致，避免跨页签错截。 */
public class BrowserReceiptCaptureGuardTest {
    private static final class FakeCdp extends CdpClient {
        int commands;
        volatile String currentUrl = "http://oa.corp/t2";
        FakeCdp() { super(100, 100); }
        @Override public boolean isConnected() { return true; }
        @Override public JsonObject command(String method, JsonObject params) throws java.io.IOException {
            commands++;
            if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject vp = new JsonObject();
                vp.addProperty("clientWidth", 100);
                vp.addProperty("clientHeight", 80);
                JsonObject out = new JsonObject();
                out.add("cssLayoutViewport", vp);
                return out;
            }
            if ("Page.captureScreenshot".equals(method)) {
                JsonObject out = new JsonObject();
                out.addProperty("data", PNG_B64);
                return out;
            }
            return new JsonObject();
        }
    }

    private static final String PNG_B64;
    static {
        try {
            BufferedImage image = new BufferedImage(100, 80, BufferedImage.TYPE_INT_RGB);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(image, "png", bytes);
            PNG_B64 = Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void setCurrentTab(BrowserSession session, String targetId) throws Exception {
        Class<?> tabClass = Class.forName("com.minion.core.tools.browser.BrowserSession$Tab");
        Constructor<?> ctor = tabClass.getDeclaredConstructor(String.class, String.class, String.class);
        ctor.setAccessible(true);
        Object tab = ctor.newInstance(targetId, null, "http://oa.corp/" + targetId);
        Field current = BrowserSession.class.getDeclaredField("current");
        current.setAccessible(true);
        current.set(session, tab);
    }

    private static void capture(BrowserSession session, BrowserActivity activity) throws Exception {
        Method method = BrowserSession.class.getDeclaredMethod("captureReceipt", BrowserActivity.class);
        method.setAccessible(true);
        method.invoke(session, activity);
    }

    @Test public void mismatchedOrEmptyTargetIdIsDroppedBeforeAnyCdpCall() throws Exception {
        FakeCdp cdp = new FakeCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, java.nio.file.Paths.get("."), false, 100), cdp);
        setCurrentTab(session, "T2");
        capture(session, new BrowserActivity("click", "别的页签按钮", 10, 10, 20, 20, 20, 20, "T1"));
        capture(session, new BrowserActivity("click", "无归属活动", 10, 10, 20, 20, 20, 20, ""));
        assertEquals("错页签 / 空 targetId 不查视口不截图", 0, cdp.commands);
        assertEquals("不能把别的页签回执塞进当前会话", 0, session.receiptThumbnails().size());
    }

    @Test public void matchingTargetIdStillCapturesReceiptForCurrentTab() throws Exception {
        FakeCdp cdp = new FakeCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, java.nio.file.Paths.get("."), false, 100), cdp);
        setCurrentTab(session, "T2");
        capture(session, new BrowserActivity("click", "当前页签按钮", 10, 10, 20, 20, 20, 20, "T2"));
        assertEquals(1, session.receiptThumbnails().size());
        BrowserReceiptThumbnails.Receipt receipt = session.receiptThumbnails().recent().get(0);
        assertEquals("T2", receipt.targetId);
        assertEquals("当前页签按钮", receipt.targetLabel);
        assertTrue("匹配页签时确实走了视口 + 截图命令", cdp.commands >= 2);
    }

    @Test public void concurrentActivitiesFromTwoTabsOnlyCaptureCurrentTab() throws Exception {
        final FakeCdp cdp = new FakeCdp();
        final BrowserSession session = new BrowserSession(
                new ChromeLauncher("", 1, java.nio.file.Paths.get("."), false, 100), cdp);
        setCurrentTab(session, "T2");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        final CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> other = pool.submit(new java.util.concurrent.Callable<Void>() {
                @Override public Void call() throws Exception {
                    start.await();
                    capture(session, new BrowserActivity("click", "A 页签", 10, 10, 20, 20, 20, 20, "T1"));
                    return null;
                }
            });
            Future<?> current = pool.submit(new java.util.concurrent.Callable<Void>() {
                @Override public Void call() throws Exception {
                    start.await();
                    capture(session, new BrowserActivity("click", "B 页签", 10, 10, 20, 20, 20, 20, "T2"));
                    return null;
                }
            });
            start.countDown();
            other.get(10, TimeUnit.SECONDS);
            current.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals("并发交错时只保留当前页签的回执", 1, session.receiptThumbnails().size());
        BrowserReceiptThumbnails.Receipt receipt = session.receiptThumbnails().recent().get(0);
        assertEquals("T2", receipt.targetId);
        assertEquals("B 页签", receipt.targetLabel);
    }
}
