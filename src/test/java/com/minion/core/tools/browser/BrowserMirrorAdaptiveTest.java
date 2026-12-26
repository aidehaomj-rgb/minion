package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Connection-level coverage for adaptive screencast reconfiguration. */
public class BrowserMirrorAdaptiveTest {
    private MockWebServer browser;
    private BrowserMirrorTest.FakeChrome fake;
    private BrowserMirrorTest.Where where;
    private BrowserMirrorTest.Recorder recorder;
    private final List<BrowserMirror> mirrors = new ArrayList<BrowserMirror>();

    @Before public void setUp() throws Exception {
        browser = new MockWebServer();
        fake = new BrowserMirrorTest.FakeChrome();
        for (int i = 0; i < 8; i++) browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        where = new BrowserMirrorTest.Where();
        where.endpoint = "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake";
        recorder = new BrowserMirrorTest.Recorder();
    }

    @After public void tearDown() throws Exception {
        for (BrowserMirror mirror : mirrors) mirror.stop();
        browser.shutdown();
    }

    private BrowserMirror mirror(int maxFps) {
        BrowserMirror mirror = new BrowserMirror(where, recorder, maxFps);
        mirror.setAdaptiveSuppliers(() -> true, () -> 15, () -> 3000L);
        mirrors.add(mirror);
        return mirror;
    }

    private static void eventually(String description, long timeoutMs, Callable<Boolean> condition) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.call()) return;
            Thread.sleep(50L);
        }
        fail("Timed out waiting for " + description);
    }

    @Test public void connectionStartsWithBaselineEveryNthFrame() throws Exception {
        BrowserMirror mirror = mirror(2);
        mirror.start();
        eventually("initial screencast", 4000L, () -> fake.count("Page.startScreencast") >= 1);
        assertEquals(2, fake.first("Page.startScreencast").getAsJsonObject("params").get("everyNthFrame").getAsInt());
        assertEquals(2, mirror.appliedEveryNth());
    }

    @Test public void activityReconfiguresTheLiveConnectionWithStopAndStart() throws Exception {
        BrowserMirror mirror = mirror(2);
        mirror.start();
        eventually("initial screencast", 4000L, () -> fake.count("Page.startScreencast") >= 1);
        mirror.onAgentActivity(System.currentTimeMillis());
        eventually("adaptive screencast", 4000L, () -> fake.count("Page.startScreencast") >= 2);
        JsonObject latest = latestStart();
        assertEquals(1, latest.getAsJsonObject("params").get("everyNthFrame").getAsInt());
        assertTrue(fake.count("Page.stopScreencast") >= 1);
        assertEquals(1, mirror.appliedEveryNth());
        assertEquals(15, mirror.appliedMaxFps());
    }

    @Test public void repeatedActivityDoesNotRepeatReconfigurationDuringHold() throws Exception {
        BrowserMirror mirror = mirror(2);
        mirror.setAdaptiveSuppliers(() -> true, () -> 15, () -> 1200L);
        mirror.start();
        eventually("initial screencast", 4000L, () -> fake.count("Page.startScreencast") >= 1);
        mirror.onAgentActivity(System.currentTimeMillis());
        eventually("adaptive screencast", 4000L, () -> fake.count("Page.startScreencast") >= 2);
        int starts = fake.count("Page.startScreencast");
        for (int i = 0; i < 10; i++) {
            mirror.onAgentActivity(System.currentTimeMillis());
            Thread.sleep(50L);
        }
        Thread.sleep(300L);
        assertEquals(starts, fake.count("Page.startScreencast"));
    }

    @Test public void activityTimeoutReturnsToBaseline() throws Exception {
        BrowserMirror mirror = mirror(2);
        mirror.setAdaptiveSuppliers(() -> true, () -> 15, () -> 800L);
        mirror.start();
        eventually("initial screencast", 4000L, () -> fake.count("Page.startScreencast") >= 1);
        mirror.onAgentActivity(System.currentTimeMillis());
        eventually("active screencast", 4000L, () -> fake.count("Page.startScreencast") >= 2);
        eventually("baseline screencast", 4000L, () -> {
            JsonObject latest = latestStart();
            return fake.count("Page.startScreencast") >= 3 && latest.getAsJsonObject("params").get("everyNthFrame").getAsInt() == 2 && mirror.appliedEveryNth() == 2;
        });
        assertEquals(2, mirror.appliedEveryNth());
        assertEquals(2, mirror.appliedMaxFps());
    }

    @Test public void disabledAdaptiveModeNeverReconfigures() throws Exception {
        BrowserMirror mirror = new BrowserMirror(where, recorder, 2);
        mirror.setAdaptiveSuppliers(() -> false, () -> 15, () -> 1000L);
        mirrors.add(mirror);
        mirror.start();
        eventually("initial screencast", 4000L, () -> fake.count("Page.startScreencast") >= 1);
        int starts = fake.count("Page.startScreencast");
        int stops = fake.count("Page.stopScreencast");
        for (int i = 0; i < 10; i++) {
            mirror.onAgentActivity(System.currentTimeMillis());
            Thread.sleep(50L);
        }
        Thread.sleep(1200L);
        assertEquals(starts, fake.count("Page.startScreencast"));
        assertEquals(stops, fake.count("Page.stopScreencast"));
        assertEquals(2, fake.first("Page.startScreencast").getAsJsonObject("params").get("everyNthFrame").getAsInt());
    }

    @Test public void everyFrameIsAckedEvenWhenRateLimited() throws Exception {
        fake.framesToPush = 6;
        BrowserMirror mirror = new BrowserMirror(where, recorder, 15);
        mirror.setAdaptiveSuppliers(() -> false, () -> 15, () -> 1000L);
        mirrors.add(mirror);
        mirror.start();
        eventually("all frame acknowledgements", 4000L, () -> fake.acks.get() >= 6);
        BrowserDiagnostics.Snapshot snapshot = mirror.diagnostics().snapshot();
        assertEquals(6L, snapshot.ackCount);
        assertEquals(6L, snapshot.frameCount);
        assertTrue(snapshot.droppedByLimit > 0);
        assertTrue(recorder.frames.get() < 6);
    }

    private JsonObject latestStart() {
        JsonObject latest = null;
        synchronized (fake.messages) {
            for (JsonObject message : fake.messages) {
                if (message.has("method") && "Page.startScreencast".equals(message.get("method").getAsString())) latest = message;
            }
        }
        return latest;
    }

    @Test public void desiredValuesStillFollowActivityAndHold() {
        BrowserMirror mirror = mirror(2);
        mirror.onAgentActivity(1000L);
        assertEquals(1, mirror.desiredEveryNth(1500L));
        assertEquals(15, mirror.desiredMaxFps(1500L));
        assertEquals(2, mirror.desiredEveryNth(4001L));
    }
}
