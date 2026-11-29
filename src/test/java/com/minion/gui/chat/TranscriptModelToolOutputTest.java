package com.minion.gui.chat;

import com.minion.gui.session.EventList;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TranscriptModelToolOutputTest {

    @Test public void liveOutputAttachesToRunningToolAndFreezesAfterResult() {
        TranscriptModel model = new TranscriptModel();
        model.accept(new EventList.Ev(EventList.Kind.TOOL_CALL, "Bash", "{}",
                null, "call-1"));
        model.accept(new EventList.Ev(EventList.Kind.TOOL_OUTPUT, "step 1\n",
                false, null, "call-1"));
        model.accept(new EventList.Ev(EventList.Kind.TOOL_OUTPUT, "step 2\n",
                false, null, "call-1"));

        TranscriptModel.TimelineBlock timeline = (TranscriptModel.TimelineBlock) model.blocks().get(0);
        TranscriptModel.ToolStep step = (TranscriptModel.ToolStep) timeline.steps.get(0);
        assertTrue(step.liveOutput.toString().contains("step 2"));

        model.accept(new EventList.Ev(EventList.Kind.TOOL_RESULT, "Bash", "ok\nstep 1\nstep 2",
                null, "call-1"));
        model.accept(new EventList.Ev(EventList.Kind.TOOL_OUTPUT, "late\n",
                false, null, "call-1"));
        assertEquals("step 1\nstep 2\n", step.liveOutput.toString());
    }

    @Test public void childLiveOutputShowsOnlyTailThenClears() {
        TranscriptModel model = new TranscriptModel();
        model.accept(new EventList.Ev(EventList.Kind.SUB_AGENT_START,
                "调查", null, "child-1"));
        model.accept(new EventList.Ev(EventList.Kind.TOOL_CALL,
                "Bash", "{}", "child-1"));
        model.accept(new EventList.Ev(EventList.Kind.TOOL_OUTPUT,
                "one\ntwo\nthree\n", false, "child-1"));

        TranscriptModel.AgentsBlock board = (TranscriptModel.AgentsBlock) model.blocks().get(0);
        TranscriptModel.AgentCell cell = board.cells.get("child-1");
        assertEquals("two\nthree", cell.liveToolLine);

        model.accept(new EventList.Ev(EventList.Kind.TOOL_RESULT,
                "Bash", "ok\nthree", "child-1"));
        assertEquals(null, cell.liveToolLine);
    }
}
