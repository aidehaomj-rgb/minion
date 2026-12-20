package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.awt.Rectangle;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** P2-1：ComputerBatch 的后台静默步骤走注入的目标窗口健康有界等待（不走前台 DesktopProbe），并支持 returnHwnd。 */
public class ComputerBatchBackgroundTest {
    private static final class FakeTool implements Tool {
        final String name;
        final boolean readOnly;
        final java.util.List<JsonObject> calls = new java.util.ArrayList<JsonObject>();
        FakeTool(String name, boolean readOnly) { this.name = name; this.readOnly = readOnly; }
        @Override public String name() { return name; }
        @Override public String description() { return name; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject args) { return readOnly; }
        @Override public boolean isHighRisk(JsonObject args) { return !readOnly; }
        @Override public ToolResult execute(JsonObject args) {
            calls.add(args.deepCopy());
            return ToolResult.success(readOnly || "ui_tree".equals(args.has("action") ? args.get("action").getAsString() : "")
                    ? "控件树：假树" : "ok-" + name);
        }
    }

    private static JsonObject step(String tool, String action, boolean background, String observationId) {
        JsonObject step = new JsonObject(); step.addProperty("tool", tool);
        JsonObject args = new JsonObject(); args.addProperty("action", action);
        if (observationId != null) args.addProperty("observationId", observationId);
        if (background) args.addProperty("background", true);
        args.addProperty("ref", "@c2");
        args.addProperty("value", "x");
        step.add("args", args);
        return step;
    }

    private static JsonObject request(JsonObject... steps) {
        JsonArray list = new JsonArray();
        for (JsonObject step : steps) list.add(step);
        JsonObject out = new JsonObject();
        out.add("steps", list);
        return out;
    }

    private static JsonObject report(ToolResult result) {
        return JsonParser.parseString(result.output).getAsJsonObject();
    }

    @Test public void backgroundStepsUseTheInjectedBackgroundSettlerWithTheObservedTargetHandle() {
        ComputerUseSession session = new ComputerUseSession();
        String obs = session.observeWindow(new Rectangle(0, 0, 10, 10), 1.0, 0x7777L, 1, "目标窗口").id;
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        FakeTool window = new FakeTool("Window", false);
        tools.put("Window", window);
        final AtomicInteger foregroundCalls = new AtomicInteger();
        final long[] settledHandle = {0L};
        final long[] settledTimeout = {0L};
        ComputerBatch batch = new ComputerBatch(tools, session,
                timeout -> { foregroundCalls.incrementAndGet(); return true; },
                (hwnd, timeout) -> { settledHandle[0] = hwnd; settledTimeout[0] = timeout; return true; },
                1500, 321);
        JsonObject out = report(batch.execute(request(step("Window", "ui_set_value", true, "$latestObservation"))));
        assertEquals("completed", out.get("status").getAsString());
        assertEquals("后台静默步骤不走前台 settler", 0, foregroundCalls.get());
        assertEquals("后台 settler 拿到的是观察里绑定的目标窗口句柄", 0x7777L, settledHandle[0]);
        assertEquals("有界短等待超时", 321L, settledTimeout[0]);
        assertEquals(obs, window.calls.get(0).get("observationId").getAsString());
    }

    @Test public void foregroundStepsStillUseTheForegroundSettler() {
        ComputerUseSession session = new ComputerUseSession();
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        tools.put("Mouse", new FakeTool("Mouse", false));
        final AtomicInteger foregroundCalls = new AtomicInteger();
        final AtomicInteger backgroundCalls = new AtomicInteger();
        ComputerBatch batch = new ComputerBatch(tools, session,
                timeout -> { foregroundCalls.incrementAndGet(); return true; },
                (hwnd, timeout) -> { backgroundCalls.incrementAndGet(); return true; },
                1500, 321);
        JsonObject out = report(batch.execute(request(step("Mouse", "click", false, null))));
        assertEquals("completed", out.get("status").getAsString());
        assertEquals(1, foregroundCalls.get());
        assertEquals(0, backgroundCalls.get());
    }

    @Test public void backgroundSettleFailureLatchesUncertainAndStopsTheRest() {
        ComputerUseSession session = new ComputerUseSession();
        String obs = session.observeWindow(new Rectangle(0, 0, 10, 10), 1.0, 0x7777L, 1, "目标窗口").id;
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        FakeTool window = new FakeTool("Window", false);
        FakeTool next = new FakeTool("Window", false);
        tools.put("Window", window);
        ComputerBatch batch = new ComputerBatch(tools, session,
                timeout -> { throw new AssertionError("后台步骤不应调前台 settler"); },
                (hwnd, timeout) -> false,
                1500, 100);
        JsonObject req = request(step("Window", "ui_set_value", true, obs),
                step("Window", "ui_set_value", true, obs));
        JsonObject out = report(batch.execute(req));
        assertEquals("uncertain", out.get("status").getAsString());
        assertEquals(1, window.calls.size());
        assertEquals("not_executed", out.getAsJsonArray("steps").get(1).getAsJsonObject().get("status").getAsString());
        assertNotNull("静置未确认要锁存等待人工核对", session.automationProblem());
        assertEquals(0, next.calls.size());
    }

    @Test public void returnHwndIsPassedThroughToReturnStateTree() {
        ComputerUseSession session = new ComputerUseSession();
        String obs = session.observeWindow(new Rectangle(0, 0, 10, 10), 1.0, 0x7777L, 1, "目标窗口").id;
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        FakeTool window = new FakeTool("Window", false);
        tools.put("Window", window);
        ComputerBatch batch = new ComputerBatch(tools, session,
                timeout -> true, (hwnd, timeout) -> true, 1500, 100);
        JsonObject req = request(step("Window", "ui_set_value", true, obs));
        req.addProperty("returnState", "tree");
        req.addProperty("returnHwnd", "0x7777");
        JsonObject out = report(batch.execute(req));
        assertEquals("completed", out.get("status").getAsString());
        assertEquals("先执行步骤，再取末尾状态", 2, window.calls.size());
        JsonObject tail = window.calls.get(1);
        assertEquals("ui_tree", tail.get("action").getAsString());
        assertEquals("returnHwnd 透传给末尾 ui_tree", "0x7777", tail.get("hwnd").getAsString());
        assertTrue(out.getAsJsonObject("state").get("output").getAsString().contains("假树"));

        JsonObject bad = request(step("Window", "ui_set_value", true, obs));
        bad.addProperty("returnState", "tree");
        bad.add("returnHwnd", new JsonArray());
        ToolResult rejected = batch.execute(bad);
        assertFalse(rejected.ok);
        assertTrue(rejected.noSideEffect);
        assertEquals("参数非法时一步都不执行", 2, window.calls.size());
    }

    @Test public void backgroundSettlerHealthAndSamplingInsetArePureAndBounded() {
        assertTrue("有效未假死未最小化的目标窗口判定通过",
                ActionSettler.background(0x7777L, hwnd -> hwnd == 0x7777L).settle(1000));
        assertFalse("假死 / 已关闭的目标窗口判定失败",
                ActionSettler.background(0x7777L, hwnd -> false).settle(80));
        assertFalse("句柄缺失 fail-closed", ActionSettler.background(0L, hwnd -> true).settle(80));
        Rectangle area = new Rectangle(100, 50, 800, 600);
        assertEquals("采样矩形内缩 4px", new Rectangle(104, 54, 792, 592), ActionSettler.samplingArea(area));
        assertEquals("太小不内缩", new Rectangle(100, 50, 16, 16),
                ActionSettler.samplingArea(new Rectangle(100, 50, 16, 16)));
    }
}
