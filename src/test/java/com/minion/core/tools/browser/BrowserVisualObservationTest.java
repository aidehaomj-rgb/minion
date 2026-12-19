package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class BrowserVisualObservationTest {
    private static final String PNG_1PX = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class FakeCdp extends CdpClient {
        boolean connected = true;
        double scrollY;
        final List<String> input = new ArrayList<String>();
        FakeCdp() { super(100, 100); }
        @Override public boolean isConnected() { return connected; }
        @Override public JsonObject command(String method, JsonObject params) {
            if ("Page.captureScreenshot".equals(method)) {
                JsonObject out = new JsonObject(); out.addProperty("data", PNG_1PX); return out;
            }
            if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject(); viewport.addProperty("clientWidth", 100); viewport.addProperty("clientHeight", 80);
                JsonObject out = new JsonObject(); out.add("cssLayoutViewport", viewport); return out;
            }
            if ("Input.dispatchMouseEvent".equals(method)) {
                input.add(params.toString()); return new JsonObject();
            }
            if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonObject value = new JsonObject();
                if (expression.contains("hitText") && expression.contains("hitSelector")) {
                    value.addProperty("executed", true); value.addProperty("text", "canvas");
                    value.addProperty("hitText", ""); value.addProperty("hitSelector", ""); value.addProperty("submission", false);
                } else {
                    value.addProperty("pageVersion", "page-1"); value.addProperty("url", "http://oa.corp/canvas");
                    value.addProperty("title", "Canvas"); value.addProperty("visible", true);
                    value.addProperty("scrollX", 0); value.addProperty("scrollY", scrollY);
                    value.addProperty("viewportWidth", 100); value.addProperty("viewportHeight", 80);
                }
                JsonObject result = new JsonObject(); result.add("value", value);
                JsonObject out = new JsonObject(); out.add("result", result); return out;
            }
            return new JsonObject();
        }
    }

    private static String field(String caption, String name) {
        String marker = name + "=";
        int at = caption.indexOf(marker);
        assertTrue(caption, at >= 0);
        int end = at + marker.length();
        while (end < caption.length() && "；\n ".indexOf(caption.charAt(end)) < 0) end++;
        return caption.substring(at + marker.length(), end);
    }

    @Test public void screenshotReturnsAnImageAndCoordinateActionConsumesItsObservation() throws Exception {
        FakeCdp cdp = new FakeCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 100), cdp);
        JsonObject initialProbe = session.reliability().probe("", "", false);
        assertTrue(initialProbe.toString(), initialProbe.has("pageVersion"));
        assertEquals("page-1", initialProbe.get("pageVersion").getAsString());
        BrowserVisual.Capture capture = session.visualScreenshot(tmp.newFile("view.png").toString(), false, new JsonObject());
        assertNotNull(capture.image);
        String id = field(capture.caption, "observationId"), version = field(capture.caption, "pageVersion");
        JsonObject args = new JsonObject();
        args.addProperty("action", "xy_click"); args.addProperty("observationId", id); args.addProperty("expectedVersion", version);
        args.addProperty("x", 0); args.addProperty("y", 0);
        ToolResult result = new BrowserActionTool(session).execute(args);
        assertTrue(result.output, result.ok);
        assertTrue(result.output, result.output.contains("executed_unverified"));
        assertEquals("移动 + 按下 + 抬起", 3, cdp.input.size());
        assertTrue(cdp.input.get(1), cdp.input.get(1).contains("mousePressed"));
        assertTrue(cdp.input.get(1), cdp.input.get(1).contains("\"x\":0.0"));
        ToolResult stale = new BrowserActionTool(session).execute(args);
        assertFalse(stale.ok);
        assertTrue(stale.output, stale.output.contains("视觉观察") || stale.output.contains("stale_visual"));
        assertEquals("旧观察不得再发鼠标事件", 3, cdp.input.size());
    }

    @Test public void outOfRangeVisualCoordinatesDoNotDispatchInput() throws Exception {
        FakeCdp cdp = new FakeCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 100), cdp);
        JsonObject initialProbe = session.reliability().probe("", "", false);
        assertTrue(initialProbe.toString(), initialProbe.has("pageVersion"));
        assertEquals("page-1", initialProbe.get("pageVersion").getAsString());
        BrowserVisual.Capture capture = session.visualScreenshot(tmp.newFile("view.png").toString(), false, new JsonObject());
        JsonObject args = new JsonObject();
        args.addProperty("action", "xy_click"); args.addProperty("observationId", field(capture.caption, "observationId"));
        args.addProperty("expectedVersion", field(capture.caption, "pageVersion")); args.addProperty("x", 99); args.addProperty("y", 0);
        ToolResult result = new BrowserActionTool(session).execute(args);
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("超出观察范围"));
        assertTrue(cdp.input.isEmpty());
    }

    @Test public void scrollingAfterAScreenshotInvalidatesItsCoordinatesWithoutDomMutation() throws Exception {
        FakeCdp cdp = new FakeCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 100), cdp);
        BrowserVisual.Capture capture = session.visualScreenshot(tmp.newFile("scroll.png").toString(), false, new JsonObject());
        cdp.scrollY = 200;
        JsonObject args = new JsonObject(); args.addProperty("action", "xy_click");
        args.addProperty("observationId", field(capture.caption, "observationId"));
        args.addProperty("expectedVersion", field(capture.caption, "pageVersion")); args.addProperty("x", 0); args.addProperty("y", 0);
        ToolResult result = new BrowserActionTool(session).execute(args);
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("滚动位置"));
        assertTrue(cdp.input.isEmpty());
    }

    @Test public void shortBatchStopsAtTheFirstFailureAndMarksTheRemainderNotExecuted() throws Exception {
        FakeCdp cdp = new FakeCdp();
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 100), cdp);
        BrowserVisual.Capture capture = session.visualScreenshot(tmp.newFile("batch.png").toString(), false, new JsonObject());
        JsonObject step = new JsonObject();
        step.addProperty("action", "xy_click"); step.addProperty("observationId", field(capture.caption, "observationId"));
        step.addProperty("expectedVersion", field(capture.caption, "pageVersion")); step.addProperty("x", 0); step.addProperty("y", 0);
        JsonArray steps = new JsonArray(); steps.add(step.deepCopy()); steps.add(step.deepCopy()); steps.add(step.deepCopy());
        JsonObject batch = new JsonObject(); batch.addProperty("action", "batch"); batch.add("steps", steps);
        ToolResult result = new BrowserActionTool(session).execute(batch);
        assertFalse(result.ok);
        JsonObject report = com.google.gson.JsonParser.parseString(result.output).getAsJsonObject();
        assertEquals("failed", report.get("status").getAsString());
        assertEquals(2, report.get("step").getAsInt());
        assertEquals(1, report.getAsJsonArray("notExecuted").size());
        assertEquals(3, report.getAsJsonArray("notExecuted").get(0).getAsJsonObject().get("index").getAsInt());
        assertEquals("只有第一步发过一次鼠标", 3, cdp.input.size());
    }

    @Test public void accessibilityFindAndSubtreeStayInsideTheCurrentSnapshot() {
        JsonObject tree = new JsonObject(); JsonArray nodes = new JsonArray();
        JsonObject list = axNode("1", "listbox", "地区", 1); JsonArray children = new JsonArray(); children.add("2"); list.add("childIds", children);
        nodes.add(list); nodes.add(axNode("2", "option", "华东", 2)); nodes.add(axNode("3", "button", "提交", 3)); tree.add("nodes", nodes);
        AccessibilitySnapshot snapshot = AccessibilitySnapshot.from(tree, null, 800, 600, 1, "page-1", "OA", "http://oa.corp");
        JsonObject found = snapshot.find("华东", 20);
        assertEquals(1, found.get("count").getAsInt());
        assertEquals("e2", found.getAsJsonArray("matches").get(0).getAsJsonObject().get("ref").getAsString());
        JsonObject subtree = snapshot.subtree("e1");
        assertEquals(2, subtree.get("count").getAsInt());
        assertTrue(subtree.get("tree").getAsString(), subtree.get("tree").getAsString().contains("华东"));
    }

    private static JsonObject axNode(String id, String role, String name, int backend) {
        JsonObject node = new JsonObject(); node.addProperty("nodeId", id); node.addProperty("backendDOMNodeId", backend);
        JsonObject r = new JsonObject(); r.addProperty("value", role); node.add("role", r);
        JsonObject n = new JsonObject(); n.addProperty("value", name); node.add("name", n);
        return node;
    }
}
