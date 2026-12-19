package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class BrowserMirrorInputQueueTest {
    private static BrowserMirror mirror() throws Exception {
        BrowserMirror mirror = new BrowserMirror(new BrowserMirror.Source() {
            @Override public String browserEndpoint() { return null; }
            @Override public String targetId() { return "T"; }
            @Override public boolean screencastEnabled() { return true; }
        }, new BrowserMirror.Listener() {
            @Override public void frame(byte[] jpeg, int x, int y, int w, int h) { }
            @Override public void status(String text, boolean connected) { }
            @Override public void target(String targetId) { }
        });
        Field running = BrowserMirror.class.getDeclaredField("running"); running.setAccessible(true); running.setBoolean(mirror, true);
        Field target = BrowserMirror.class.getDeclaredField("inputTarget"); target.setAccessible(true); target.set(mirror, "T");
        return mirror;
    }
    private static JsonObject event(String action) {
        JsonObject out = new JsonObject(); out.addProperty("action", action);
        if (action.startsWith("mouse")) { out.addProperty("x", 1); out.addProperty("y", 1); }
        if (action.startsWith("key")) out.addProperty("code", "ENTER");
        return out;
    }

    @Test public void resizeDiscardingTerminatesAndKeepsOnlyReleaseEvents() throws Exception {
        BrowserMirror mirror = mirror();
        assertTrue(mirror.input(event("mousePressed")));
        assertTrue(mirror.input(event("mouseReleased")));
        assertTrue(mirror.input(event("keyUp")));
        FutureTask<Integer> task = new FutureTask<Integer>(new Callable<Integer>() {
            @Override public Integer call() { mirror.discardPendingInputs(); return mirror.pendingInputs(); }
        });
        Thread worker = new Thread(task, "resize-discard-test"); worker.setDaemon(true); worker.start();
        assertEquals("含 release 的队列不能死循环", Integer.valueOf(2), task.get(2, TimeUnit.SECONDS));
        mirror.close();
    }
}
