package com.minion.core.agent;

import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/** 时间轴读回来的回放模型：任务没结束时各轮怎么算（2026-12-10 审计 P1 #36）。写下去的每一行、脱敏、配对在 SessionTraceTest 里验 */
public class TraceTimelineTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path work;

    @Before public void workspace() throws Exception { work = tmp.newFolder("ws").toPath(); }

    private static ModelRequestObservation request(long durationMs, long ttftMs, String finish) {
        return new ModelRequestObservation(finish, true, "", 1200, 300, 0, false, durationMs, ttftMs, 1);
    }

    /** 任务没结束（进程被杀、还在跑）：前面的轮次照样有结束时刻，只有最后一轮算进行中 */
    @Test public void aTaskThatNeverEndedStillSaysWhenItsEarlierRoundsEnded() throws Exception {
        TraceRecorder recorder = TraceRecorder.recorder(new Workspace(work.toString()), "s-open", null);
        recorder.onUserMessage("三轮，第三轮没等到回复进程就被杀了");
        Thread.sleep(35);
        recorder.onModelRequest(request(30, 10, "tool_calls"));
        recorder.onToolCall("a", "Read", null);
        Thread.sleep(20);
        recorder.onToolResult("a", "Read", ToolResult.success("x"));
        Thread.sleep(45);
        recorder.onModelRequest(request(40, 30, "tool_calls"));
        recorder.onToolCall("b", "Bash", null);
        Thread.sleep(25);
        recorder.onModelRequest(request(20, 5, "tool_calls"));   // 没有统计行：这一轮还在等

        TraceTimeline.Run run = TraceTimeline.load(work, "s-open").last();
        assertFalse("没有结束行：任务如实算没结束", run.ended);
        List<TraceTimeline.Round> rounds = run.rounds;
        assertEquals(3, rounds.size());
        assertTrue("前两轮早就过去了：有结束时刻", rounds.get(0).endMs >= 0 && rounds.get(1).endMs >= 0);
        assertEquals("上一轮到下一轮的请求开始为止", rounds.get(1).startMs, rounds.get(0).endMs);
        assertEquals(Math.max(rounds.get(1).responseMs, rounds.get(2).startMs), rounds.get(1).endMs);
        assertTrue("结束时刻不会早于这一轮自己的回复", rounds.get(0).endMs >= rounds.get(0).responseMs);
        assertTrue(rounds.get(1).durationMs() >= 30);
        assertEquals("最后一轮还在进行", -1L, rounds.get(2).endMs);
        assertEquals(-1L, rounds.get(2).durationMs());
    }
}
