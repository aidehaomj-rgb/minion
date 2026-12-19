package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

import static org.junit.Assert.*;

public class BrowserMirrorInputRealTest {
    static BrowserFixtureServer fixtures;
    static RealChrome chrome;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start(); chrome = RealChrome.start();
    }
    @AfterClass public static void stop() {
        if (chrome != null) chrome.close(); if (fixtures != null) fixtures.stop();
    }

    private static JsonObject event(String action, double x, double y) {
        JsonObject out = new JsonObject(); out.addProperty("action", action);
        out.addProperty("x", x); out.addProperty("y", y); out.addProperty("button", "left"); out.addProperty("clickCount", 1);
        return out;
    }
    private static void key(BrowserMirror mirror, String action, String code) {
        JsonObject event = new JsonObject(); event.addProperty("action", action); event.addProperty("code", code);
        assertTrue(mirror.input(event));
    }
    private static void click(BrowserMirror mirror, double x, double y) {
        assertTrue(mirror.input(event("mousePressed", x, y))); assertTrue(mirror.input(event("mouseReleased", x, y)));
    }
    private static String string(BrowserSession session, String expression) throws Exception {
        return com.google.gson.JsonParser.parseString(session.evaluate(expression)).getAsString();
    }
    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) { if (condition.call()) return; Thread.sleep(25); }
        fail("等不到：" + what);
    }

    @Test public void realChromeReceivesMouseDragWheelAndUnicodeThroughTheMirrorQueue() throws Exception {
        BrowserManager manager = chrome.manager();
        try {
            BrowserSession session = manager.session();
            JsonObject open = new JsonObject(); open.addProperty("action", "open"); open.addProperty("url", fixtures.url("/mirror-input.html"));
            ToolResult opened = new BrowserTool(manager).execute(open);
            assertTrue(opened.output, opened.ok);
            final List<String> targets = Collections.synchronizedList(new ArrayList<String>());
            BrowserMirror mirror = new BrowserMirror(new BrowserMirror.Source() {
                @Override public String browserEndpoint() { return manager.browserEndpointIfRunning(); }
                @Override public String targetId() { return manager.mirrorTargetId(null); }
                @Override public boolean screencastEnabled() { return true; }
            }, new BrowserMirror.Listener() {
                @Override public void frame(byte[] jpeg, int x, int y, int w, int h) { }
                @Override public void status(String text, boolean connected) { }
                @Override public void target(String targetId) { targets.add(targetId); }
            });
            try {
                mirror.start(); eventually("镜像附着", () -> !targets.isEmpty());
                click(mirror, 50, 40);
                eventually("文本框聚焦", () -> "t".equals(string(session, "document.activeElement.id")));
                JsonObject text = new JsonObject(); text.addProperty("action", "insertText"); text.addProperty("text", "中文😀");
                assertTrue(mirror.input(text));
                eventually("中文与 emoji 输入", () -> "中文😀".equals(string(session, "document.getElementById('t').value")));
                key(mirror, "keyDown", "BACK_SPACE"); key(mirror, "keyUp", "BACK_SPACE");
                eventually("退格删除 emoji 的一对代理单元", () -> "中文".equals(string(session, "document.getElementById('t').value")));
                key(mirror, "keyDown", "ENTER"); key(mirror, "keyUp", "ENTER");
                eventually("Enter 在文本框换行", () -> "中文\n".equals(string(session, "document.getElementById('t').value")));
                click(mirror, 60, 125);
                eventually("点击", () -> "1".equals(session.evaluate("window.clicks||0")));
                assertTrue(mirror.input(event("mousePressed", 45, 195)));
                assertTrue(mirror.input(event("mouseMoved", 75, 205)));
                assertTrue(mirror.input(event("mouseReleased", 75, 205)));
                eventually("拖拽", () -> "true".equals(session.evaluate("!!window.dragged")));
                JsonObject wheel = event("mouseWheel", 180, 200); wheel.addProperty("deltaY", 120); wheel.addProperty("deltaX", 0);
                assertTrue(mirror.input(wheel));
                eventually("滚轮", () -> "120".equals(session.evaluate("window.wheeled||0")));
                eventually("队列排空", () -> mirror.pendingInputs() == 0);
            } finally { mirror.close(); }
        } finally { manager.shutdown(); }
    }
}
