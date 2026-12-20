package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.llm.ImagePart;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** ComputerBatch 的 returnState（2026-12-20 对标优化）：批次停下来之后自动取一次最新界面带回，省掉单独再观察一轮 */
public class ComputerBatchReturnStateTest {
    /** 记下每次调用的动作；Window / Screen 的替身像真的一样产出一份观察 */
    private static class Fake implements Tool {
        final String name;
        final boolean mutating;
        final List<String> actions = new ArrayList<String>();
        final List<JsonObject> calls = new ArrayList<JsonObject>();
        String observation = "";
        ToolResult result;
        Fake(String name) { this(name, "Mouse".equals(name)); }
        Fake(String name, boolean mutating) { this.name = name; this.mutating = mutating; result = ToolResult.success("ok-" + name); }
        @Override public String name() { return name; }
        @Override public String description() { return name; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject args) { return !mutating; }
        @Override public boolean isHighRisk(JsonObject args) { return mutating; }
        @Override public ToolResult execute(JsonObject args) {
            actions.add(args.get("action").getAsString());
            calls.add(args.deepCopy());
            return result;
        }
    }

    private static JsonObject step(String tool) {
        JsonObject step = new JsonObject();
        step.addProperty("tool", tool);
        JsonObject args = new JsonObject();
        args.addProperty("action", "click");
        step.add("args", args);
        return step;
    }

    private static JsonObject request(String state, String... tools) {
        JsonArray steps = new JsonArray();
        for (String tool : tools) steps.add(step(tool));
        JsonObject out = new JsonObject();
        out.add("steps", steps);
        if (state != null) out.addProperty("returnState", state);
        return out;
    }

    private static JsonObject report(ToolResult result) { return JsonParser.parseString(result.output).getAsJsonObject(); }

    /** 批次报告里带回的最新界面；没带就是没带，先断言再取 */
    private static JsonObject state(ToolResult result) {
        JsonObject report = report(result);
        assertTrue("批次报告里应当有 state：" + result.output, report.has("state"));
        return report.getAsJsonObject("state");
    }

    private static Map<String, Tool> tools(Fake... fakes) {
        Map<String, Tool> out = new LinkedHashMap<String, Tool>();
        for (Fake fake : fakes) out.put(fake.name, fake);
        return out;
    }

    private static ComputerBatch batch(Map<String, Tool> tools, ComputerUseSession session) {
        return new ComputerBatch(tools, session, timeout -> true, 1);
    }

    /** Window 的替身：ui_tree 时像真工具那样在本会话里产出一份观察（之后 click_control 靠它核对前台窗口） */
    private static Fake window(final ComputerUseSession session) {
        Fake window = new Fake("Window") {
        @Override public ToolResult execute(JsonObject args) {
                actions.add(args.get("action").getAsString());
                calls.add(args.deepCopy());
                ComputerUseSession.Observation seen = session.observe(new Rectangle(0, 0, 20, 20), 1);
                observation = seen.id;
                return ToolResult.success("控件树：@c1 Button 「确定」 | observationId=" + seen.id);
            }
        };
        return window;
    }

    @Test public void theTreeOfTheForegroundWindowIsCarriedBackAfterTheBatchAndStaysValid() {
        ComputerUseSession session = new ComputerUseSession();
        Fake mouse = new Fake("Mouse"), window = window(session);
        ToolResult out = batch(tools(mouse, window), session).execute(request("tree", "Mouse"));
        assertTrue(out.output, out.ok);
        JsonObject state = state(out);
        assertEquals("tree", state.get("kind").getAsString());
        assertTrue(state.get("ok").getAsBoolean());
        assertTrue(state.get("output").getAsString(), state.get("output").getAsString().contains("@c1 Button 「确定」"));
        assertEquals(Arrays.asList("click"), mouse.actions);
        assertEquals("批次结束后才取，而且只取一次", Arrays.asList("ui_tree"), window.actions);
        // 批次里的观察在批次结束时作废；这一份是之后取的，留在会话里，可以直接接着用
        assertEquals(window.observation, session.latestObservationId());
        assertFalse(window.observation.isEmpty());
        assertTrue(state.get("output").getAsString().contains("observationId=" + window.observation));
    }

    @Test public void withoutReturnStateNothingIsObserved() {
        ComputerUseSession session = new ComputerUseSession();
        Fake mouse = new Fake("Mouse"), window = window(session);
        ToolResult out = batch(tools(mouse, window), session).execute(request(null, "Mouse"));
        assertTrue(out.output, out.ok);
        assertFalse(report(out).has("state"));
        assertEquals(Collections.<String>emptyList(), window.actions);
        assertEquals("批次结束观察立即失效", "", session.latestObservationId());
        assertTrue(batch(tools(mouse, window), session).execute(request("none", "Mouse")).ok);
        assertEquals(Collections.<String>emptyList(), window.actions);
    }

    @Test public void aScreenshotComesBackWithItsImage() {
        ComputerUseSession session = new ComputerUseSession();
        Fake mouse = new Fake("Mouse"), screen = new Fake("Screen");
        ImagePart image = new ImagePart();
        ToolResult shot = ToolResult.image("屏幕截图 observationId=obs-1", image);
        screen.result = shot;
        ToolResult out = batch(tools(mouse, screen), session).execute(request("screenshot", "Mouse"));
        assertTrue(out.output, out.ok);
        assertEquals("screenshot", state(out).get("kind").getAsString());
        assertEquals(Arrays.asList("screenshot"), screen.actions);
        assertNotNull(out.images);
        assertEquals(1, out.images.size());
        assertSame(image, out.images.get(0));
    }

    @Test public void theStateIsAlsoBroughtBackAfterAFailedStep() {
        ComputerUseSession session = new ComputerUseSession();
        Fake mouse = new Fake("Mouse"), window = window(session);
        mouse.result = ToolResult.error("bad-Mouse");
        ToolResult out = batch(tools(mouse, window), session).execute(request("tree", "Mouse"));
        assertFalse(out.ok);
        assertEquals("failed", report(out).get("status").getAsString());
        assertTrue(state(out).get("output").getAsString().contains("控件树"));
        assertEquals(Arrays.asList("ui_tree"), window.actions);
    }

    @Test public void aWrongValueOrAMissingToolIsRejectedBeforeAnyStepRuns() {
        ComputerUseSession session = new ComputerUseSession();
        Fake mouse = new Fake("Mouse"), window = window(session);
        ComputerBatch batch = batch(tools(mouse, window), session);
        ToolResult wrong = batch.execute(request("treee", "Mouse"));
        assertFalse(wrong.ok);
        assertTrue(wrong.output, wrong.output.contains("returnState 只能是 none / tree / diff / screenshot"));
        assertTrue(wrong.noSideEffect);
        ToolResult missing = batch(tools(mouse), session).execute(request("tree", "Mouse"));
        assertFalse(missing.output, missing.ok);
        assertTrue(missing.output, missing.output.contains("没有 Window"));
        assertEquals("一步都没有执行", Collections.<String>emptyList(), mouse.actions);
        assertEquals(Collections.<String>emptyList(), window.actions);
    }

    @Test public void aBatchCancelledByTheUserDoesNotObserveAnything() {
        ComputerUseSession session = new ComputerUseSession();
        Fake mouse = new Fake("Mouse"), window = window(session);
        Thread.currentThread().interrupt();
        try {
            ToolResult out = batch(tools(mouse, window), session).execute(request("tree", "Mouse"));
            assertEquals("cancelled", report(out).get("status").getAsString());
            assertFalse(report(out).has("state"));
            assertEquals(Collections.<String>emptyList(), mouse.actions);
            assertEquals("用户叫停之后就不再动桌面，连只读的观察也不做", Collections.<String>emptyList(), window.actions);
        } finally {
            assertTrue(Thread.interrupted());
        }
    }

    @Test public void diffStateUsesUiTreeDiffProtocolWithReturnHwndAndBackground() {
        ComputerUseSession session = new ComputerUseSession();
        Fake mouse = new Fake("Mouse"), window = window(session);
        JsonObject req = request("diff", "Mouse");
        req.addProperty("returnHwnd", "0x7777");
        req.addProperty("background", true);
        ToolResult out = batch(tools(mouse, window), session).execute(req);
        assertTrue(out.output, out.ok);
        assertEquals("diff", state(out).get("kind").getAsString());
        assertEquals(Arrays.asList("ui_tree"), window.actions);
        JsonObject call = window.calls.get(window.calls.size() - 1);
        assertTrue("diff 走 ui_tree diff 协议", call.has("diff") && call.get("diff").getAsBoolean());
        assertTrue("returnHwnd 透传", call.has("hwnd"));
        assertEquals("0x7777", call.get("hwnd").getAsString());
        assertTrue("透传 background 参数", call.has("background") && call.get("background").getAsBoolean());
        assertNull("diff 不带截图", out.images);

        ToolResult none = batch(tools(mouse, window), session).execute(request("none", "Mouse"));
        assertTrue(none.output, none.ok);
        assertFalse("显式 none 不返回 state", report(none).has("state"));
        ToolResult missing = batch(tools(mouse), session).execute(request("diff", "Mouse"));
        assertFalse(missing.output, missing.ok);
        assertTrue(missing.output, missing.output.contains("没有 Window"));
    }
}
