package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.awt.Rectangle;

import static org.junit.Assert.*;

public class ScreenObservationTest {
    @Test public void everyRegionInOneBatchIsUsableAndOneActionInvalidatesTheWholeGroup() {
        ComputerUseSession session = new ComputerUseSession();
        ComputerUseSession.Observation[] observations = session.observeBatch(
                new Rectangle[]{new Rectangle(0, 0, 100, 100), new Rectangle(100, 100, 80, 60)},
                new double[]{1, 2}, new int[]{100, 40}, new int[]{100, 30});
        assertEquals(2, observations.length);
        assertNotEquals(observations[0].id, observations[1].id);
        for (ComputerUseSession.Observation observation : observations)
            assertNull(session.validate(session.observation(observation.id)));
        session.consume(observations[0]);
        for (ComputerUseSession.Observation observation : observations)
            assertNotNull(session.validate(session.observation(observation.id)));
    }

    @Test public void realDesktopCanCaptureTwoRegionsWithoutTouchingInput() {
        if (java.awt.GraphicsEnvironment.isHeadless() || !System.getProperty("os.name", "").toLowerCase().startsWith("windows")) return;
        ScreenTool screen = new ScreenTool(new ComputerUseConfig());
        JsonObject first = new JsonObject(); first.addProperty("x", 0); first.addProperty("y", 0); first.addProperty("w", 64); first.addProperty("h", 64);
        JsonObject second = new JsonObject(); second.addProperty("x", 32); second.addProperty("y", 32); second.addProperty("w", 64); second.addProperty("h", 64);
        com.google.gson.JsonArray regions = new com.google.gson.JsonArray(); regions.add(first); regions.add(second);
        JsonObject args = new JsonObject(); args.addProperty("action", "screenshot"); args.add("regions", regions);
        ToolResult result = screen.execute(args);
        assertTrue(result.output, result.ok);
        assertEquals(2, result.images.size());
        assertTrue(result.output.contains("区域 1") && result.output.contains("区域 2"));
    }

    @Test public void observationReusableOnlyInsideTheSameBatchAndForTenSeconds() {
        final long[] now = {1000};
        ComputerUseSession session = new ComputerUseSession(() -> now[0]);
        ComputerUseSession.Observation observation = session.observe(new Rectangle(0, 0, 100, 100), 1);
        session.beginBatch();
        session.consume(observation);
        assertTrue(session.keepObservation("Mouse", "click", ToolResult.success("ok")));
        assertEquals(observation.id, session.latestObservationId());
        session.endBatch();
        assertEquals("批次结束立即失效", "", session.latestObservationId());

        ComputerUseSession.Observation timed = session.observe(new Rectangle(0, 0, 100, 100), 1);
        session.beginBatch(); now[0] += ComputerUseSession.OBSERVATION_REUSE_MS + 1;
        assertFalse(session.keepObservation("Mouse", "click", ToolResult.success("ok")));
        session.consume(timed);
        assertEquals("超过 10 秒即使批次中也不能复用", "", session.latestObservationId());
        session.endBatch();
    }

    @Test public void ordinaryNewScreenshotStillInvalidatesThePreviousOne() {
        ComputerUseSession session = new ComputerUseSession();
        ComputerUseSession.Observation first = session.observe(new Rectangle(0, 0, 10, 10), 1);
        ComputerUseSession.Observation second = session.observe(new Rectangle(0, 0, 10, 10), 1);
        assertNotNull(session.validate(session.observation(first.id)));
        assertNull(session.validate(session.observation(second.id)));
    }
}
