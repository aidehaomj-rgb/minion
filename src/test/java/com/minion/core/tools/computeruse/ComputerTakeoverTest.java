package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class ComputerTakeoverTest {
    @Test public void expiredTakeoverRequiresANewManualTakeover() {
        final long[] now = {1000};
        ComputerUseSession session = new ComputerUseSession(() -> now[0]);
        JsonObject paused = session.pause("人工接管");
        String token = paused.get("resumeToken").getAsString();
        assertFalse(paused.get("takeoverExpired").getAsBoolean());
        now[0] += ComputerUseSession.TAKEOVER_TTL_MS + 1;
        JsonObject resume = new JsonObject(); resume.addProperty("userConfirmed", true); resume.addProperty("resumeToken", token);
        try {
            session.resume(resume);
            fail("过期恢复必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("超过 15 分钟"));
        }
        assertTrue(session.state().get("takeoverExpired").getAsBoolean());
        assertNotNull(session.automationProblem());
    }

    @Test public void stopRotatesTokensAndInvalidatesObservations() {
        ComputerUseSession session = new ComputerUseSession();
        String token = session.pause("接管").get("resumeToken").getAsString();
        ComputerUseSession.Observation observation = session.observe(new java.awt.Rectangle(0, 0, 10, 10), 1);
        session.stopExecution();
        assertNotEquals(token, session.state().get("resumeToken").getAsString());
        assertNotNull(session.validate(session.observation(observation.id)));
    }

    @Test public void uncertainActionDoesNotExpireIntoAutomaticRecovery() {
        final long[] now = {1000};
        ComputerUseSession session = new ComputerUseSession(() -> now[0]);
        session.markUncertain("Mouse:click");
        now[0] += ComputerUseSession.TAKEOVER_TTL_MS * 2;
        JsonObject state = session.state();
        assertFalse(state.has("takeoverExpired"));
        assertTrue(session.automationProblem().contains("不确定动作"));
    }
}
