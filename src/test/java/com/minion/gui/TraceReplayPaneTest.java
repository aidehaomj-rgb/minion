package com.minion.gui;

import com.minion.core.agent.ModelRequestObservation;
import com.minion.core.agent.SessionTrace;
import com.minion.core.agent.StopGate;
import com.minion.core.agent.TraceRecorder;
import com.minion.core.agent.TraceTimeline;
import com.minion.core.llm.PromptCacheBreakDetector;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * W18「诊断」页：读一个任务的时间轴，把每轮耗时 / TTFT / KV 前缀 / 工具耗时排序 / StopGate 判定 / 子 Agent 树摆出来，
 * 并且能沿时间回放（游标处正在发生什么）。只读：自始至终不改时间轴文件。
 */
public class TraceReplayPaneTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private TraceReplayPane pane;

    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    @After public void close() throws Exception {
        if (pane != null) fx(() -> pane.close());
    }

    private static void fx(Runnable work) throws Exception {
        CompletableFuture<Void> done = new CompletableFuture<Void>();
        Platform.runLater(() -> {
            try { work.run(); done.complete(null); }
            catch (Throwable e) { done.completeExceptionally(e); }
        });
        done.get(30, TimeUnit.SECONDS);
    }

    private static void await(Callable<Boolean> check) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < end) {
            if (check.call()) return;
            Thread.sleep(20);
        }
        fail("诊断页没有在限时内刷新");
    }

    private static ModelRequestObservation request(long durationMs, long ttftMs, String finish) {
        return new ModelRequestObservation(finish, true, "", 1200, 300, 0, false, durationMs, ttftMs, 1);
    }

    private static void pause(long ms) throws InterruptedException { Thread.sleep(ms); }

    /** 3 轮（第 2 轮的 KV 前缀变了）、Bash 比 Read 慢、一次压缩、一个子 Agent、一次 completed 判定。
     *  stretch 把各段之间的等待拉长（播放用例要一段够走的时间），事件内容不变 */
    private Path sampleTrace(String sessionId, int stretch) throws Exception {
        Path work = tmp.newFolder("ws-" + sessionId).toPath();
        TraceRecorder recorder = TraceRecorder.recorder(new Workspace(work.toString()), sessionId, "内网模型");
        recorder.onUserMessage("整理季度数据");
        pause(35L * stretch);
        recorder.onModelRequest(request(30, 10, "tool_calls"));
        recorder.onCachePrefix(null, -1, -1, 9000);
        recorder.onToolCall("r", "Read", null);
        pause(10L * stretch);
        recorder.onToolResult("r", "Read", ToolResult.success("ok"));
        pause(45L * stretch);
        recorder.onCompressingChanged(true);
        pause(10L * stretch);
        recorder.onCompressingChanged(false);
        recorder.onModelRequest(request(40, 20, "tool_calls"));
        recorder.onCachePrefix(PromptCacheBreakDetector.PREFIX_CHANGED_CAUSE, -1, -1, -1);
        recorder.onChildEvent("c-1", "START", "后台子任务（explore）: 查资料", null);
        recorder.onToolCall("b", "Bash", null);
        pause(50L * stretch);
        recorder.onToolResult("b", "Bash", ToolResult.success("ok"));
        pause(25L * stretch);
        recorder.onChildEvent("c-1", "DONE", "查完了", null);
        recorder.onModelRequest(request(20, 5, "stop"));
        recorder.onCachePrefix(null, -1, -1, 4000);
        StopGate.Decision decision = new StopGate.Decision();
        decision.status = "completed"; decision.kind = "task"; decision.source = "review"; decision.reason = "文件已核对"; decision.valid = true;
        recorder.onStopDecision(decision);
        recorder.onStatsLine("⏱ 1.2s");
        return SessionTrace.file(work, sessionId);
    }

    private void open(Path file) throws Exception {
        pane = new TraceReplayPane();
        fx(() -> pane.showTrace(file, () -> false));
        await(() -> pane.shownRounds() == 3);
        await(() -> pane.lanesDrawn() > 0);   // 轮次表先填、图后画：等整次渲染走完再断言，别和 FX 线程抢
    }

    @Test public void theTaskIsLaidOutAsRoundsToolsVerdictsAndChildren() throws Exception {
        Path file = sampleTrace("layout", 1);
        String before = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        open(file);

        assertEquals(3, pane.shownRounds());
        assertEquals("主 Agent 的 3 轮 + 1 个子 Agent = 图上 4 行", 4, pane.lanesDrawn());
        assertEquals("按总耗时降序：Bash(50ms) 在 Read(10ms) 前", Arrays.asList("Bash", "Read"), pane.toolOrder());
        assertEquals(1, pane.shownStops());
        assertEquals(1, pane.childCount());
        assertEquals(1, pane.runCount());
        assertEquals(18, pane.shownEvents());
        assertTrue(pane.statusText(), pane.statusText().startsWith("任务 1 · 3 轮") && pane.statusText().contains("已结束"));
        assertEquals("刚打开时游标停在末端", "任务已结束", pane.headline());
        assertTrue("列是格式化好的文字：按表头排序只会按字符串排（10 排在 2 前面），不能让点表头打乱回放顺序",
                pane.columnsAreNotSortable());
        assertTrue("只读：回放器不改时间轴文件",
                before.equals(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)));
    }

    @Test public void replaySaysWhatIsHappeningAtTheCursor() throws Exception {
        Path file = sampleTrace("replay", 1);
        open(file);
        TraceTimeline.Run run = TraceTimeline.read(file).last();
        TraceTimeline.Round first = run.rounds.get(0), second = run.rounds.get(1);

        fx(() -> pane.seekTo(first.startMs + 3));
        assertTrue(pane.headline(), pane.headline().contains("第 1 轮：等待首 token"));
        fx(() -> pane.seekTo(first.startMs + 25));
        assertTrue(pane.headline(), pane.headline().contains("第 1 轮：模型生成中"));
        fx(() -> pane.seekTo(first.startMs + 38));
        assertTrue(pane.headline(), pane.headline().contains("第 1 轮：工具 [Read]"));
        fx(() -> pane.seekTo(second.responseMs + 25));   // Bash 从第 2 次请求结束那一刻跑 50ms
        assertTrue(pane.headline(), pane.headline().contains("第 2 轮：工具 [Bash]") && pane.headline().contains("子 Agent 运行中：[c-1]"));
        fx(() -> pane.seekTo(run.durationMs()));
        assertEquals("任务已结束", pane.headline());
        assertTrue("游标处的事件在事件表里被选中", pane.selectedEvent() >= 0);
    }

    @Test public void playingMovesTheCursorAlongTheTimelineAndStopsAtTheEnd() throws Exception {
        Path file = sampleTrace("play", 4);   // 拉长到一秒上下，1× 速播放要真的走一段时间
        open(file);
        long total = TraceTimeline.read(file).last().durationMs();
        assertTrue("样本要够播放走一段: " + total, total > 600);
        fx(() -> {
            pane.playbackSpeed("1×");
            pane.playFromStart();
        });
        await(() -> pane.cursorMs() > 60);
        assertTrue("还在播", pane.playing());
        assertTrue("播放途中在中间某处", pane.cursorMs() < total);
        await(() -> !pane.playing());
        assertEquals("播完停在末端", total, pane.cursorMs());
    }

    @Test public void theEventListFiltersAndASessionWithoutATraceSaysSo() throws Exception {
        Path file = sampleTrace("filter", 1);
        open(file);
        fx(() -> pane.filterEvents("Bash"));
        assertEquals("发起与返回两条", 2, pane.shownEvents());
        fx(() -> pane.filterEvents("compaction"));
        assertEquals(2, pane.shownEvents());
        fx(() -> pane.filterEvents(""));
        assertEquals(18, pane.shownEvents());

        Path missing = file.resolveSibling("never-ran.jsonl");
        fx(() -> pane.showTrace(missing, null));
        await(() -> pane.shownRounds() == 0 && pane.statusText().contains("还没有时间轴"));
        assertEquals("这个会话还没有时间轴", pane.statusText());
        fx(() -> pane.showTrace(null, null));
        assertEquals("无活动会话", pane.statusText());
    }

    /** 右侧栏把这一页接成第五个页签，并且在切换会话 / 清空 / 关闭时都带着它（WorkspaceDock 没有轻量的测试脚手架，这里按源码核对） */
    @Test public void theDockWiresThePaneInAsAFifthTabAndClosesIt() throws Exception {
        String dock = new String(Files.readAllBytes(
                java.nio.file.Paths.get("src/main/java/com/minion/gui/WorkspaceDock.java")), StandardCharsets.UTF_8);
        assertTrue("要有「诊断」页签", dock.contains("new Tab(\"诊断\",trace)"));
        assertTrue("页签顺序：预览 / 文件 / 变更 / 运行 / 诊断 / 浏览器（内网浏览器方案 BR13 加的第六页，接线见 BrowserDockPaneFxTest）",
                dock.contains("addAll(previewTab,filesTab,changesTab,runtimeTab,traceTab,browserTab)"));
        assertTrue("切到这一页时按当前会话重读", dock.contains("if(b==traceTab)trace.setSession(owner)"));
        assertTrue("换会话要跟着换", dock.contains("runtime.setSession(handle);trace.setSession(handle)"));
        assertTrue("清空要跟着清", dock.contains("trace.setSession(null)"));
        assertTrue("关右侧栏要一起关（停定时器、停读取线程）", dock.contains("runtime.close();trace.close()"));
        assertTrue("经典界面（ui.chat.mode=classic）的右侧栏只有预览页，不建这一页", dock.contains("changes=null;runtime=null;files=null;trace=null"));
    }
}
