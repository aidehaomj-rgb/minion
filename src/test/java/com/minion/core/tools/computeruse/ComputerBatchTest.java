package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class ComputerBatchTest {
    private static class Fake implements Tool {
        final String name;
        final boolean readOnly, highRisk, succeed;
        int calls;
        Fake(String name, boolean readOnly, boolean highRisk, boolean succeed) {
            this.name = name; this.readOnly = readOnly; this.highRisk = highRisk; this.succeed = succeed;
        }
        @Override public String name() { return name; }
        @Override public String description() { return name; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject args) { return readOnly; }
        @Override public boolean isHighRisk(JsonObject args) { return highRisk; }
        @Override public ToolResult execute(JsonObject args) { calls++; return succeed ? ToolResult.success("ok-" + name) : ToolResult.error("bad-" + name); }
    }

    private static JsonObject step(String tool) {
        JsonObject step = new JsonObject(); step.addProperty("tool", tool);
        JsonObject args = new JsonObject(); args.addProperty("action", "click"); step.add("args", args); return step;
    }
    private static JsonObject request(String... tools) {
        JsonArray steps = new JsonArray(); for (String tool : tools) steps.add(step(tool));
        JsonObject out = new JsonObject(); out.add("steps", steps); return out;
    }
    private static JsonObject report(ToolResult result) { return JsonParser.parseString(result.output).getAsJsonObject(); }

    @Test public void stopsAtFirstFailureAndMarksTheRestNotExecuted() {
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        Fake mouse = new Fake("Mouse", false, true, false), keyboard = new Fake("Keyboard", false, true, true);
        tools.put("Mouse", mouse); tools.put("Keyboard", keyboard);
        ComputerBatch batch = new ComputerBatch(tools, new ComputerUseSession(), timeout -> true, 1);
        JsonObject request = request("Mouse", "Keyboard");
        assertTrue(batch.isHighRisk(request));
        JsonObject out = report(batch.execute(request));
        assertEquals("failed", out.get("status").getAsString());
        assertEquals(1, mouse.calls); assertEquals(0, keyboard.calls);
        assertEquals("not_executed", out.getAsJsonArray("steps").get(1).getAsJsonObject().get("status").getAsString());
    }

    @Test public void settleTimeoutLatchesInsteadOfReplaying() {
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        Fake mouse = new Fake("Mouse", false, true, true), next = new Fake("Keyboard", false, true, true);
        tools.put("Mouse", mouse); tools.put("Keyboard", next);
        ComputerUseSession session = new ComputerUseSession();
        ComputerBatch batch = new ComputerBatch(tools, session, timeout -> false, 1);
        JsonObject out = report(batch.execute(request("Mouse", "Keyboard")));
        assertEquals("uncertain", out.get("status").getAsString());
        assertEquals(1, mouse.calls); assertEquals(0, next.calls);
        assertNotNull(session.automationProblem());
        assertEquals("not_executed", out.getAsJsonArray("steps").get(1).getAsJsonObject().get("status").getAsString());
    }

    @Test public void readOnlyStepsDoNotNeedSettlingAndPreflightHasNoSideEffects() {
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        Fake screen = new Fake("Screen", true, false, true);
        tools.put("Screen", screen);
        ComputerBatch batch = new ComputerBatch(tools, new ComputerUseSession(), timeout -> { throw new AssertionError("只读不应等待"); }, 1);
        JsonObject request = request("Screen");
        assertTrue(batch.isReadOnly(request)); assertFalse(batch.isHighRisk(request));
        assertEquals("completed", report(batch.execute(request)).get("status").getAsString());
        JsonObject invalid = request("Clipboard");
        assertTrue("未知工具失败关闭", batch.isHighRisk(invalid));
        assertFalse(batch.execute(invalid).ok); assertEquals(1, screen.calls);
    }

    @Test public void dynamicIdsComeFromTheExecutorNotPrefilledStaleValues() {
        ComputerUseSession session = new ComputerUseSession();
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        final String[] clicked = {""};
        tools.put("Screen", new Fake("Screen", true, false, true) {
            @Override public ToolResult execute(JsonObject args) {
                ComputerUseSession.Observation observation = session.observe(new java.awt.Rectangle(0, 0, 20, 20), 1);
                return ToolResult.success(observation.id);
            }
        });
        tools.put("Mouse", new Fake("Mouse", false, true, true) {
            @Override public ToolResult execute(JsonObject args) { clicked[0] = args.get("observationId").getAsString(); return ToolResult.success("ok"); }
        });
        JsonObject request = request("Screen", "Mouse");
        request.getAsJsonArray("steps").get(1).getAsJsonObject().getAsJsonObject("args").addProperty("observationId", "$latestObservation");
        ComputerBatch batch = new ComputerBatch(tools, session, timeout -> true, 1);
        assertEquals("completed", report(batch.execute(request)).get("status").getAsString());
        assertEquals("obs-1", clicked[0]);
        assertEquals("批次结束观察立即失效", "", session.latestObservationId());
    }

    @Test public void settlerRequiresConsecutiveStableSamples() {
        final String[] samples = {"a", "b", "b", "b"};
        final int[] index = {0};
        ActionSettler settler = new ActionSettler(() -> samples[Math.min(index[0]++, samples.length - 1)], 5, 1);
        assertTrue(settler.settle(100));
        ActionSettler alwaysChanging = new ActionSettler(() -> java.util.UUID.randomUUID().toString(), 5, 1);
        assertFalse(alwaysChanging.settle(20));
    }
}
