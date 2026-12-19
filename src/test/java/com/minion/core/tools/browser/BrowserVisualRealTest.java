package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Path;

import static org.junit.Assert.*;

public class BrowserVisualRealTest {
    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private BrowserManager manager;
    private BrowserTool browser;
    private BrowserActionTool action;
    private BrowserScreenshotTool screenshot;
    private Path workspace;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start(); chrome = RealChrome.start();
    }
    @AfterClass public static void stop() {
        if (chrome != null) chrome.close(); if (fixtures != null) fixtures.stop();
    }
    @Before public void open() throws Exception {
        workspace = java.nio.file.Files.createTempDirectory("minion-visual-real");
        fixtures.clearReports(); manager = chrome.manager();
        BrowserTabHandle handle = new BrowserTabHandle();
        browser = new BrowserTool(manager, handle);
        action = new BrowserActionTool(manager, new Workspace(workspace.toString()), handle);
        screenshot = new BrowserScreenshotTool(manager, new Workspace(workspace.toString()), null, null, null, handle);
        ToolResult opened = browser.execute(args("action", "open", "url", fixtures.url("/visual-canvas.html")));
        assertTrue(opened.output, opened.ok);
    }
    @After public void close() {
        if (manager != null) manager.shutdown();
        if (workspace != null) try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(workspace)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { java.nio.file.Files.deleteIfExists(path); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }

    @Test public void canvasClickZoomAndShortBatchAllProduceBusinessReceipts() {
        JsonObject first = screenshot("canvas.png");
        ToolResult clicked = action.execute(visualArgs("xy_click", first, 70, 70, "clicked-1"));
        assertTrue(clicked.output, clicked.ok);
        assertTrue(clicked.output, clicked.output.contains("clicked-1"));

        JsonObject second = screenshot("before-zoom.png");
        JsonObject zoomArgs = args("path", "zoom.png", "observationId", text(second, "observationId"),
                "expectedVersion", text(second, "pageVersion"), "x", 0, "y", 0, "w", 120, "h", 120);
        ToolResult zoomedResult = screenshot.execute(zoomArgs);
        assertTrue(zoomedResult.output, zoomedResult.ok);
        JsonObject zoomed = fields(zoomedResult.output);
        ToolResult clickedAgain = action.execute(visualArgs("xy_click", zoomed, 70, 70, "clicked-2"));
        assertTrue(clickedAgain.output, clickedAgain.ok);

        JsonObject third = screenshot("batch.png");
        JsonObject step = visualArgs("xy_click", third, 70, 70, "clicked-3");
        JsonArray steps = new JsonArray(); steps.add(step);
        JsonObject batch = new JsonObject(); batch.addProperty("action", "batch"); batch.add("steps", steps);
        ToolResult batched = action.execute(batch);
        assertTrue(batched.output, batched.ok);
        assertTrue(batched.output, batched.output.contains("clicked-3"));
        assertEquals(3, fixtures.reports("visual").size());
    }

    private JsonObject screenshot(String path) {
        ToolResult result = screenshot.execute(args("path", path));
        assertTrue(result.output, result.ok);
        assertNotNull(result.images); assertEquals(1, result.images.size());
        return fields(result.output);
    }

    private static JsonObject visualArgs(String name, JsonObject observation, int x, int y, String receipt) {
        JsonObject out = args("action", name, "observationId", text(observation, "observationId"),
                "expectedVersion", text(observation, "pageVersion"), "x", x, "y", y,
                "receiptSelector", "#status", "receiptText", receipt, "timeoutMs", 5000);
        return out;
    }

    private static JsonObject fields(String caption) {
        JsonObject out = new JsonObject();
        out.addProperty("observationId", field(caption, "observationId"));
        out.addProperty("pageVersion", field(caption, "pageVersion"));
        return out;
    }

    private static String field(String caption, String name) {
        String marker = name + "="; int start = caption.indexOf(marker);
        assertTrue(caption, start >= 0); start += marker.length();
        int end = start; while (end < caption.length() && "；\n ".indexOf(caption.charAt(end)) < 0) end++;
        return caption.substring(start, end);
    }

    private static String text(JsonObject object, String key) { return object.get(key).getAsString(); }

    private static JsonObject args(Object... pairs) {
        JsonObject out = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Number) out.addProperty(String.valueOf(pairs[i]), (Number) value);
            else out.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return out;
    }
}
