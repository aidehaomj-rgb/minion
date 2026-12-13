package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.PromptCacheBreakDetector;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/** W18 任务时间轴：写下去的每一行、脱敏、配对，以及读回来的回放模型 */
public class SessionTraceTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path work;

    @Before public void workspace() throws Exception { work = tmp.newFolder("ws").toPath(); }

    private static List<JsonObject> read(Path file) throws Exception {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.trim().isEmpty()) continue;
            out.add(new JsonParser().parse(line).getAsJsonObject());
        }
        return out;
    }

    private static List<String> types(Path file) throws Exception {
        List<String> out = new ArrayList<String>();
        for (JsonObject line : read(file)) out.add(line.get("e").getAsString());
        return out;
    }

    /** 一次已结束的模型请求：耗时与 TTFT 都很短，配上线程睡眠让「请求开始时刻」落在任务开始之后（和真实轨迹一致） */
    private static ModelRequestObservation request(long durationMs, long ttftMs, String finish) {
        return new ModelRequestObservation(finish, true, "", 1200, 300, 0, false, durationMs, ttftMs, 1);
    }

    private TraceRecorder recorder(String sessionId) throws Exception {
        return TraceRecorder.recorder(new Workspace(work.toString()), sessionId, null);
    }

    @Test public void everyRecordedCallbackBecomesOneRedactedLineAndReadsBackAsOneTask() throws Exception {
        TraceRecorder recorder = TraceRecorder.recorder(new Workspace(work.toString()), "s-one", "内网模型");
        JsonObject args = new JsonParser().parse("{\"command\":\"curl -H 'Authorization: Bearer abcdef123456' http://x\","
                + "\"password\":\"p@ss word\",\"nested\":{\"api_key\":\"k1-2-3\",\"max_tokens\":100},\"path\":\"a.txt\"}").getAsJsonObject();
        StopGate.Decision decision = new StopGate.Decision();
        decision.status = "completed"; decision.kind = "task"; decision.source = "review";
        decision.reason = "文件已逐个核对"; decision.valid = true;

        recorder.onUserMessage("密码是 password=hunter2，帮我部署");
        Thread.sleep(35);
        recorder.onModelRequest(request(30, 8, "tool_calls"));
        recorder.onCachePrefix(null, -1, -1, 12345);
        recorder.onToolCall("c1", "Bash", args);
        Thread.sleep(20);
        recorder.onToolResult("c1", "Bash", ToolResult.success("ok\n第二行"));
        recorder.onChildEvent("child-a", "START", "后台子任务（explore）: 读 a.txt", null);
        recorder.onChildModelRequest("child-a", new ModelRequestObservation("stop", true, "", 500, 80, 0, true, 700, 120, 0));
        recorder.onChildEvent("child-a", "TOOL_CALL", "Read", "{\"path\":\"a.txt\"}");
        recorder.onChildEvent("child-a", "TOOL_RESULT", "Read", "ok\n文件内容");
        recorder.onChildEvent("child-a", "DONE", "读完了", null);
        recorder.onCompressingChanged(true);
        recorder.onCompressingChanged(false);
        recorder.onRetryProgress(RetryProgress.of(2, 429, "rate limited"));
        recorder.onRetryProgress(RetryProgress.none());
        recorder.onWarning("token=abc123 连接不稳");
        recorder.onAskUserStart("继续吗？");
        recorder.onAskUserDone("继续");
        recorder.onStopDecision(decision);
        // 量太大的增量与旧式回调：故意不记
        recorder.onThinking("想"); recorder.onContent("答"); recorder.onToolOutput("c1", "Bash", "chunk", false);
        recorder.onResponseEnd(); recorder.onSubAgentStart("旧式"); recorder.onSubAgentDelta("旧式");
        recorder.onStatsLine("⏱ 3.2s  in 1.5k  out 300  thinking 0  ctx 2.0k/128k (2%)");

        List<JsonObject> lines = read(SessionTrace.file(work, "s-one"));
        List<String> types = types(SessionTrace.file(work, "s-one"));
        assertEquals("start", types.get(0));
        assertEquals("end", types.get(types.size() - 1));
        for (String recorded : new String[]{"user", "request", "kv", "tool_call", "tool_result", "child", "compaction",
                "retry", "retry_end", "notice", "ask", "stop"})
            assertTrue("缺事件 " + recorded, types.contains(recorded));
        for (String delta : new String[]{"thinking", "content", "tool_output"})
            assertFalse("不该记 " + delta, types.contains(delta));
        long previous = -1;
        for (JsonObject line : lines) {
            assertEquals(SessionTrace.VERSION, line.get("v").getAsInt());
            assertTrue("t 单调不减", line.get("t").getAsLong() >= previous);
            previous = line.get("t").getAsLong();
        }

        String raw = new String(Files.readAllBytes(SessionTrace.file(work, "s-one")), StandardCharsets.UTF_8);
        for (String secret : new String[]{"hunter2", "p@ss word", "k1-2-3", "abcdef123456", "abc123"})
            assertFalse("口令 " + secret + " 不能落盘", raw.contains(secret));
        assertTrue(raw, raw.contains("<redacted>"));

        TraceTimeline.Timeline timeline = TraceTimeline.load(work, "s-one");
        assertEquals(1, timeline.runs.size());
        TraceTimeline.Run run = timeline.runs.get(0);
        assertTrue(run.ended);
        assertTrue(run.startedAt > 0);
        assertEquals("内网模型", run.model);
        assertEquals("user", run.origin);
        assertTrue(run.prompt, run.prompt.contains("<redacted>"));
        assertTrue(run.stats, run.stats.startsWith("⏱ 3.2s"));
        assertEquals(1, run.rounds.size());
        assertEquals(1, run.stops.size());
        assertEquals(1, run.children.size());
        assertEquals(1, run.compactions);
        assertEquals(1, run.retries);
        assertEquals(1, run.notices.size());

        TraceTimeline.Round round = run.rounds.get(0);
        assertEquals(30L, round.modelMs);
        assertEquals(8L, round.ttftMs);
        assertEquals(1200, round.inputTokens);
        assertEquals("tool_calls", round.finish);
        assertTrue(round.ok);
        assertTrue("KV 事件跟在它的 request 后面，读回来挂在同一轮", round.prefixTracked);
        assertFalse(round.prefixChanged);
        assertEquals("未变（命中 12345）", round.prefixLabel());
        assertEquals(1, round.tools.size());
        TraceTimeline.ToolCall call = round.tools.get(0);
        assertTrue(call.finished);
        assertTrue(call.ok);
        assertTrue("按调用 ID 配对出的耗时 ≥ 两次回调之间的间隔", call.durationMs() >= 15);
        assertTrue(call.args, call.args.contains("\"password\":\"<redacted>\""));
        assertTrue("嵌套里的 api_key 也抹", call.args.contains("\"api_key\":\"<redacted>\""));
        assertTrue("max_tokens 这类计数不抹: " + call.args, call.args.contains("\"max_tokens\":100"));
        assertTrue("普通参数留着", call.args.contains("\"path\":\"a.txt\""));
        assertTrue(call.output, call.output.startsWith("ok"));
        assertTrue("最后一轮一直到任务结束", round.durationMs() >= round.modelMs);
        assertEquals(call.durationMs(), round.toolTotalMs());

        TraceTimeline.Child child = run.children.get(0);
        assertEquals("child-a", child.id);
        assertEquals(1, child.requests);
        assertEquals(500, child.inputTokens);
        assertEquals(1, child.tools.size());
        assertTrue(child.tools.get(0).finished);
        assertTrue(child.tools.get(0).ok);
        assertEquals("读完了", child.summary);
        assertTrue(child.durationMs() >= 0);
        assertEquals("主 Agent 的 Bash + 子 Agent 的 Read", 2, run.ranking().size());
        assertEquals("warning", run.notices.get(0).level);
        assertTrue(run.notices.get(0).text, run.notices.get(0).text.contains("<redacted>"));

        TraceTimeline.Stop stop = run.stops.get(0);
        assertEquals("completed", stop.status);
        assertEquals("review", stop.source);
        assertEquals("文件已逐个核对", stop.reason);
        assertTrue(stop.valid);
        assertTrue("事件表里的一行字", run.events.get(1).summary().startsWith("输入："));
    }

    @Test public void parallelToolsArePairedByIdEvenWhenTheyReturnOutOfOrder() throws Exception {
        TraceRecorder recorder = recorder("s-par");
        recorder.onUserMessage("跑");
        recorder.onModelRequest(request(10, 5, "tool_calls"));
        recorder.onToolCall("a", "Read", null);
        recorder.onToolCall("b", "Bash", null);
        Thread.sleep(30);
        recorder.onToolResult("b", "Bash", ToolResult.error("boom"));   // 后发起的先返回
        Thread.sleep(30);
        recorder.onToolResult("a", "Read", ToolResult.success("x"));
        recorder.onStatsLine("done");

        TraceTimeline.Run run = TraceTimeline.load(work, "s-par").last();
        TraceTimeline.Round round = run.rounds.get(0);
        assertEquals(2, round.tools.size());
        TraceTimeline.ToolCall read = round.tools.get(0), bash = round.tools.get(1);
        assertTrue(bash.durationMs() >= 20);
        assertTrue("Read 多等了后一段", read.durationMs() >= 50);
        assertTrue(read.ok);
        assertFalse(bash.ok);
        assertEquals("各配各的返回", "boom", bash.output);
        assertEquals(2, run.ranking().size());
        assertTrue(run.totalToolMs() >= 70);
        assertEquals("两个并行工具：墙钟跨度 = 最早发起到最后一个返回", read.durationMs(), round.toolSpanMs());
        assertTrue("各工具耗时之和比墙钟跨度大（并行那一段被算了两次）", round.toolTotalMs() >= round.toolSpanMs() + 20);
    }

    @Test public void roundsAreSplitByRequestEventsAndEachCarriesItsOwnPrefixVerdict() throws Exception {
        TraceRecorder recorder = recorder("s-rounds");
        recorder.onUserMessage("三轮");
        Thread.sleep(35);
        recorder.onModelRequest(request(30, 10, "tool_calls"));
        recorder.onCachePrefix(null, -1, -1, 8000);
        recorder.onToolCall("a", "Read", null);
        Thread.sleep(5);
        recorder.onToolResult("a", "Read", ToolResult.success("x"));
        Thread.sleep(45);
        recorder.onModelRequest(request(40, 30, "tool_calls"));
        recorder.onCachePrefix(PromptCacheBreakDetector.PREFIX_CHANGED_CAUSE, -1, -1, -1);
        recorder.onToolCall("b", "Bash", null);
        recorder.onToolResult("b", "Bash", ToolResult.success("y"));
        Thread.sleep(25);
        recorder.onModelRequest(request(20, 5, "stop"));
        recorder.onCachePrefix("服务端原因", 12000, 3000, 3000);
        recorder.onStatsLine("ok");

        List<TraceTimeline.Round> rounds = TraceTimeline.load(work, "s-rounds").last().rounds;
        assertEquals(3, rounds.size());
        TraceTimeline.Round first = rounds.get(0), second = rounds.get(1), third = rounds.get(2);
        assertEquals("未变（命中 8000）", first.prefixLabel());
        assertEquals("已变：客户端变更（稳定前缀变化）", second.prefixLabel());
        assertEquals("骤降 12000→3000：服务端原因", third.prefixLabel());
        assertTrue(second.prefixChanged);
        assertTrue(third.prefixChanged);
        assertFalse(first.prefixChanged);
        assertEquals(30L, first.modelMs);
        assertEquals(30L, second.ttftMs);
        assertTrue("请求开始时刻 = 请求结束回调的时刻减去请求耗时", first.startMs > 0 && first.responseMs - first.startMs == 30L);
        assertTrue("上一轮的请求结束后下一轮才开始", second.startMs >= first.responseMs);
        assertEquals("下一轮请求开始 = 上一轮结束", second.startMs, first.endMs);
        assertEquals(1, first.tools.size());
        assertEquals(1, second.tools.size());
        assertEquals(0, third.tools.size());
        assertTrue("最后一轮到任务结束行", third.endMs >= third.responseMs && third.durationMs() >= 20);
    }

    @Test public void withoutCacheBreakDetectionRoundsSaySoInsteadOfClaimingThePrefixNeverChanged() throws Exception {
        TraceRecorder recorder = recorder("s-nokv");
        recorder.onModelRequest(request(10, 5, "stop"));   // 无人值守的任务：没有用户输入，第一个请求自动开段
        recorder.onStatsLine("done");
        TraceTimeline.Run run = TraceTimeline.load(work, "s-nokv").last();
        assertEquals("auto", run.origin);
        assertEquals(1, run.rounds.size());
        assertFalse(run.rounds.get(0).prefixTracked);
        assertEquals("未跟踪", run.rounds.get(0).prefixLabel());
    }

    @Test public void callbacksBetweenTasksDoNotOpenAPhantomTask() throws Exception {
        TraceRecorder recorder = recorder("s-idle");
        recorder.onUserMessage("第一段");
        recorder.onStatsLine("⏱ 1.0s");
        // 回合结束后会话还会推上下文统计、相位、晚到的通知与子 Agent 返回：都不是新任务
        recorder.onContextStats(1200, 128000);
        recorder.onWarning("后台任务收尾");
        recorder.onError("晚到的错误");
        recorder.onChildEvent("late-child", "DONE", "晚到的返回", null);
        recorder.onArtifactCreated("report.md");
        recorder.onPhase("verifying");
        recorder.onAskUserStart("?");
        recorder.onTaskCompletionTime("完成时间");
        recorder.onToolResult("orphan", "Read", ToolResult.success("x"));
        assertEquals(Arrays.asList("start", "user", "end"), types(SessionTrace.file(work, "s-idle")));
        TraceTimeline.Timeline timeline = TraceTimeline.load(work, "s-idle");
        assertEquals("回放里只有一段，而且是结束过的", 1, timeline.runs.size());
        assertTrue(timeline.last().ended);
    }

    @Test public void tasksAppendToTheSameFileAndOneKilledMidwayStaysOpen() throws Exception {
        TraceRecorder first = recorder("s-many");
        first.onUserMessage("第一个任务，进程随后被杀");
        first.onModelRequest(request(10, 5, "stop"));   // 没有统计行
        TraceRecorder next = recorder("s-many");
        next.onUserMessage("重启后的第二个任务");
        next.onModelRequest(request(10, 5, "stop"));
        next.onStatsLine("⏱ 3.0s");
        assertEquals(Arrays.asList("start", "user", "request", "start", "user", "request", "end"), types(SessionTrace.file(work, "s-many")));
        TraceTimeline.Timeline timeline = TraceTimeline.load(work, "s-many");
        assertEquals(2, timeline.runs.size());
        assertEquals("第一个任务，进程随后被杀", timeline.runs.get(0).prompt);
        assertFalse("被杀的那次任务没有结束行：回放里如实显示未结束", timeline.runs.get(0).ended);
        assertEquals("⏱ 3.0s", timeline.runs.get(1).stats);
        assertTrue(timeline.runs.get(1).ended);
        assertEquals("⏱ 3.0s", timeline.last().stats);
    }

    /** 2026-12-10 审计 P1 #37：停用以后的写入器什么都不写，连「另起一段任务」也不写 */
    @Test public void aRetiredWriterWritesNothingAndNeverStartsAnotherTask() throws Exception {
        SessionTrace.Writer writer = SessionTrace.Writer.open(work, "s-retire", null);
        writer.emit("user", SessionTrace.obj("text", "开始"));
        Path file = SessionTrace.file(work, "s-retire");
        int before = read(file).size();
        writer.retire();
        writer.duringRun("notice", SessionTrace.obj("text", "晚到的通知"));
        writer.emit("notice", SessionTrace.obj("text", "晚到的通知"));
        writer.startRun("user");
        writer.endRun("⏱ 1.0s");
        assertTrue(writer.disabled());
        assertEquals("停用以后一条也不写", before, read(file).size());
        SessionTrace.delete(work, "s-retire");
        writer.emit("notice", SessionTrace.obj("text", "删了以后才到"));
        assertFalse("删掉的文件不会回来", Files.exists(file));
    }

    @Test public void theSwitchShipsOnInBothPropertyFilesAndIsListedInTheFlagCatalog() throws Exception {
        for (String file : new String[]{"src/resource/config.properties", "src/resource/replica-offline.properties"}) {
            java.util.Properties props = new java.util.Properties();
            try (java.io.Reader reader = Files.newBufferedReader(java.nio.file.Paths.get(file), StandardCharsets.UTF_8)) {
                props.load(reader);
            }
            assertEquals(file, "true", props.getProperty("trace.enabled"));
        }
        assertTrue("开关要进 /config 的目录，否则查不到来源", com.minion.core.config.FeatureFlags.known("trace.enabled"));
        Config on = Config.load(tmp.newFolder("jar-on").toPath());
        assertTrue("默认开", on.traceEnabled());
        on.set("trace.enabled", "false");
        assertFalse(on.traceEnabled());
    }

    @Test public void theSwitchOrAnUnwritableWorkspaceNeverBreaksTheHost() throws Exception {
        Session session = Session.create(work.toString(), "m");
        final List<String> reached = new ArrayList<String>();
        AgentUi host = new AgentUi() {
            @Override public void onUserMessage(String text) { reached.add("user"); }
            @Override public void onModelRequest(ModelRequestObservation observation) { reached.add("request"); }
            @Override public void onStatsLine(String line) { reached.add("stats"); }
        };
        assertSame("没有会话就不挂", host, TraceRecorder.attach(host, new Workspace(work.toString()), null, null));
        Config off = Config.load(tmp.newFolder("jar").toPath());
        off.set("trace.enabled", "false");
        assertSame("trace.enabled=false：不挂记录器", host, TraceRecorder.attach(host, new Workspace(work.toString()), session, off));
        assertFalse("开关关着不建目录", Files.exists(work.resolve(SessionTrace.DIR)));

        AgentUi wired = TraceRecorder.attach(host, new Workspace(work.toString()), session, null);
        assertTrue(wired instanceof AgentUiTee);
        assertSame(host, ((AgentUiTee) wired).first());
        assertTrue(((AgentUiTee) wired).second() instanceof TraceRecorder);
        assertFalse("会话还没跑任务：先不建 traces 目录", Files.exists(work.resolve(SessionTrace.DIR)));
        wired.onUserMessage("开始");
        assertTrue(Files.isRegularFile(SessionTrace.file(work, session.id)));

        // .minion 被一个同名文件占着：建不出 traces 目录。挂得上，但一条也写不进去，界面回调一个不少
        Path blocked = tmp.newFolder("blocked").toPath();
        Files.write(blocked.resolve(".minion"), "x".getBytes(StandardCharsets.UTF_8));
        AgentUi tee = TraceRecorder.attach(host, new Workspace(blocked.toString()), session, null);
        reached.clear();
        tee.onUserMessage("开始");
        tee.onModelRequest(request(10, 5, "stop"));
        tee.onStatsLine("done");
        assertEquals(Arrays.asList("user", "request", "stats"), reached);
        assertFalse(Files.exists(blocked.resolve(SessionTrace.DIR)));
        assertTrue("记录器自己知道已经停写", ((TraceRecorder) ((AgentUiTee) tee).second()).disabled());
    }

    @Test public void writingStopsAtTheCapWithACutMarkerAndAnOversizedFileIsRotatedAway() throws Exception {
        Path file = SessionTrace.file(work, "s-cap");
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < 300; i++) pad.append('x');
        SessionTrace.Writer writer = new SessionTrace.Writer(file, 1500, null);
        int written = 0;
        for (; written < 40 && !writer.disabled(); written++) writer.emit("notice", SessionTrace.obj("text", pad.toString()));
        assertTrue(writer.disabled());
        assertTrue("没到 40 条就停了", written < 40);
        List<JsonObject> lines = read(file);
        assertEquals("cut", lines.get(lines.size() - 1).get("e").getAsString());
        assertTrue(Files.size(file) < 1500 + 200);
        writer.emit("notice", SessionTrace.obj("text", "停写以后"));
        assertEquals("停写后再发什么也不写", lines.size(), read(file).size());

        SessionTrace.rotate(file, 100);
        assertTrue(Files.isRegularFile(SessionTrace.rotated(file)));
        assertFalse(Files.exists(file));
        SessionTrace.delete(work, "s-cap");
        assertFalse("会话删除时连轮转文件一起带走", Files.exists(SessionTrace.rotated(file)));
    }

    @Test public void freeTextIsClippedAndToolResultsKeepOnlyAHead() throws Exception {
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 2000; i++) longText.append("很长");
        TraceRecorder recorder = recorder("s-clip");
        recorder.onUserMessage(longText.toString());
        recorder.onModelRequest(request(10, 5, "tool_calls"));
        recorder.onToolCall("w", "Write", new JsonParser().parse("{\"content\":\"" + longText + "\"}").getAsJsonObject());
        recorder.onToolResult("w", "Write", ToolResult.success(longText.toString()));
        for (JsonObject line : read(SessionTrace.file(work, "s-clip")))
            assertTrue("一行不该被大段正文撑开", line.toString().length() < 1200);
        TraceTimeline.Run run = TraceTimeline.load(work, "s-clip").last();
        assertEquals(SessionTrace.MAX_TEXT_CHARS + 1, run.prompt.length());
        assertEquals(SessionTrace.MAX_PREVIEW_CHARS + 1, run.rounds.get(0).tools.get(0).output.length());
    }

    /** 2026-12-10 审计 P1 #35：数组里直接放的字符串以前原样落盘（只递归了对象，没看数组里的字符串元素） */
    @Test public void stringsInsideArraysAreRedactedToo() throws Exception {
        JsonObject args = new JsonParser().parse("{\"commands\":[\"curl -H 'Authorization: Bearer abcdef123456' http://x\","
                + "\"export PASSWORD=hunter2\",\"--verbose\"],\"nested\":[[\"token=abc123\",42,true,null],{\"api_key\":\"k1-2-3\"}],"
                + "\"count\":7,\"tags\":[\"部署\",\"回滚\"]}").getAsJsonObject();
        String out = SessionTrace.args("Bash", args.toString());
        for (String secret : new String[]{"abcdef123456", "hunter2", "abc123", "k1-2-3"})
            assertFalse("数组里的口令 " + secret + " 不能落盘: " + out, out.contains(secret));
        assertTrue(out, out.contains("\"commands\":[\"curl -H 'Authorization: <redacted> <redacted>' http://x\",")
                && out.contains("\"export PASSWORD=<redacted>\""));
        assertTrue(out, out.contains("[\"token=<redacted>\",42,true,null]") && out.contains("\"api_key\":\"<redacted>\""));
        assertTrue(out, out.contains("\"--verbose\"") && out.contains("\"count\":7"));
        assertTrue("不带口令的字符串原样留着", out.contains("\"tags\":[\"部署\",\"回滚\"]"));

        TraceRecorder recorder = recorder("s-array");
        recorder.onToolCall("c", "Bash", args);
        String raw = new String(Files.readAllBytes(SessionTrace.file(work, "s-array")), StandardCharsets.UTF_8);
        assertFalse(raw, raw.contains("abcdef123456") || raw.contains("hunter2"));

        assertEquals("非字符串元素不是口令，原样", "{\"a\":[1,true,null,{}],\"b\":[[]]}", SessionTrace.args("Read", "{\"a\":[1,true,null,{}],\"b\":[[]]}"));
        assertTrue("整个参数就是一个字符串：当普通文本脱敏", SessionTrace.args("Bash", "\"password=hunter2\"").contains("<redacted>"));
        assertFalse(SessionTrace.args("Bash", "\"password=hunter2\"").contains("hunter2"));
    }

    @Test public void theReaderSkipsGarbageAndAHalfWrittenLastLine() throws Exception {
        Path file = SessionTrace.file(work, "s-bad");
        Files.createDirectories(file.getParent());
        Files.write(file, ("{\"v\":1,\"t\":0,\"e\":\"start\",\"run\":1,\"at\":1,\"origin\":\"user\"}\n"
                + "not json at all\n"
                + "{\"v\":1,\"t\":5,\"e\":\"user\",\"text\":\"你好\"}\n"
                + "{\"v\":1,\"t\":9,\"e\":\"request\",\"finish_reas").getBytes(StandardCharsets.UTF_8));
        TraceTimeline.Timeline timeline = TraceTimeline.read(file);
        assertTrue(timeline.truncatedTail);
        assertEquals(1, timeline.unreadable);
        assertEquals(1, timeline.runs.size());
        assertEquals("你好", timeline.last().prompt);
        assertFalse("最后一行没写完：这个任务算还在跑", timeline.last().ended);
        assertEquals(0, timeline.last().rounds.size());
        assertTrue("文件不存在 = 新会话还没跑过任务", TraceTimeline.load(work, "never-ran").runs.isEmpty());
    }

    @Test public void legacyCallbacksWithoutCallIdsAreStillPairedByToolName() throws Exception {
        TraceRecorder recorder = recorder("s-legacy");
        recorder.onUserMessage("旧式");
        recorder.onModelRequest(request(10, 5, "tool_calls"));
        recorder.onToolCall("Read", null);          // 不带调用 ID 的旧回调
        recorder.onToolResult("Read", ToolResult.success("x"));
        TraceTimeline.Run run = TraceTimeline.load(work, "s-legacy").last();
        assertEquals(1, run.rounds.get(0).tools.size());
        assertTrue(run.rounds.get(0).tools.get(0).finished);
    }

    /** WP20 §9.4：清单提交、引导对账都进时间轴（回放时能核对「每一步完成时立刻可见」），但只记摘要，不记整份清单 */
    @Test public void aTodoUpdateIsRecordedAsOneSummaryLine() throws Exception {
        TraceRecorder recorder = recorder("s-todo");
        recorder.onUserMessage("登记清单");
        recorder.onTaskBoardChanged(TaskBoardEvent.published("s-todo", "task-1", 1, 3, 7, TaskBoardEvent.TODO_UPDATED,
                TodoList.CURRENT, "重排", "1/2 完成 · 1 待办", Arrays.asList("add a1 甲", "status b2 pending → completed"),
                Arrays.asList(new TodoList.TodoItem("不该进时间轴的整份清单项", false)), new JsonObject()));
        recorder.onTaskBoardChanged(TaskBoardEvent.published("s-todo", "task-1", 1, 3, 8, TaskBoardEvent.RECONCILIATION,
                TodoList.PENDING_GUIDANCE, null, "1/2 完成", Arrays.asList("reconciliation pending_guidance"),
                java.util.Collections.<TodoList.TodoItem>emptyList(), new JsonObject()));
        recorder.onStatsLine(" 0.1s");

        List<JsonObject> todoLines = new ArrayList<JsonObject>();
        for (JsonObject line : read(SessionTrace.file(work, "s-todo"))) if ("todo".equals(line.get("e").getAsString())) todoLines.add(line);
        assertEquals("两次各记一条", 2, todoLines.size());
        JsonObject updated = todoLines.get(0);
        assertEquals(3, updated.get("list_version").getAsLong());
        assertEquals(1, updated.get("revision").getAsLong());
        assertEquals("todo_updated", updated.get("kind").getAsString());
        assertEquals("add a1 甲；status b2 pending → completed", updated.get("changes").getAsString());
        String raw = updated.toString();
        assertFalse("只记摘要：整份清单不进时间轴 " + raw, raw.contains("不该进时间轴"));
        assertFalse(raw, raw.contains("snapshot") || raw.contains("items"));
        assertEquals("pending_guidance", todoLines.get(1).get("reconciliation").getAsString());

        java.lang.reflect.Method describe = TraceTimeline.class.getDeclaredMethod("describe", String.class, JsonObject.class);
        describe.setAccessible(true);
        assertEquals("清单更新 current（清单版本 3） 1/2 完成 · 1 待办  add a1 甲；status b2 pending → completed",
                describe.invoke(null, "todo", updated));
    }

    /** AgentUi 上「故意不直接落盘」的回调。AgentUi 新增回调时 everyCallbackIsEitherRecordedOrOnTheIgnoreList 会要求先做这个决定 */
    private static final Set<String> NOT_RECORDED = new HashSet<String>(Arrays.asList(
            "onThinking", "onContent", "onResponseEnd", "onToolOutput", "onSubAgentStart", "onSubAgentDelta", "onSubAgentDone",
            "onSteeringReceipt", "onIntentGuard", "onExternalWaitChanged"));   // 最后一个默认转给 onWarning，记成 notice

    @Test public void everyCallbackIsEitherRecordedOrOnTheIgnoreList() {
        Set<String> recorded = new HashSet<String>();
        for (Method method : TraceRecorder.class.getDeclaredMethods())
            if (Modifier.isPublic(method.getModifiers())) recorded.add(method.getName());
        for (Method callback : AgentUi.class.getDeclaredMethods())
            assertTrue("AgentUi 新增了回调 " + callback.getName() + "：先决定记不记（不记就进 NOT_RECORDED 清单）",
                    recorded.contains(callback.getName()) || NOT_RECORDED.contains(callback.getName()));
    }

    @Test public void theTeeForwardsEveryCallbackExactlyOnceAndCoversTheWholeInterface() throws Exception {
        Method[] all = AgentUi.class.getDeclaredMethods();
        final List<String> first = new ArrayList<String>(), second = new ArrayList<String>();
        AgentUiTee tee = new AgentUiTee(recording(first), recording(second));
        List<String> called = new ArrayList<String>();
        for (Method callback : all) {
            Class<?>[] types = callback.getParameterTypes();
            Object[] args = new Object[types.length];
            for (int i = 0; i < types.length; i++) {
                if (types[i] == JsonObject.class) args[i] = new JsonObject();
                else if (types[i] == ToolResult.class) args[i] = ToolResult.success("x");
                else if (types[i] == RetryProgress.class) args[i] = RetryProgress.none();
                else if (types[i] == String.class) args[i] = "x";
                else if (types[i] == boolean.class) args[i] = true;
                else if (types[i] == int.class) args[i] = 1;
                else if (types[i] == long.class) args[i] = -1L;
                else args[i] = null;
            }
            assertNotNull("AgentUiTee 必须覆写 " + callback.getName() + "，否则界面收不到这个回调",
                    AgentUiTee.class.getDeclaredMethod(callback.getName(), types));
            callback.invoke(tee, args);
            called.add(callback.getName());
        }
        assertTrue("AgentUi 的回调数（" + called.size() + "）变了：清单测试要重新看一眼", called.size() >= 33);
        assertEquals(called, first);
        assertEquals(called, second);
    }

    /** 把每个被调到的回调按名字记下来（Proxy 连 default 方法也拦，不会自己走转调） */
    private static AgentUi recording(final List<String> sink) {
        return (AgentUi) Proxy.newProxyInstance(AgentUi.class.getClassLoader(), new Class<?>[]{AgentUi.class},
                (proxy, method, args) -> {
                    sink.add(method.getName());
                    return null;
                });
    }

    @Test public void aThrowingHostStillThrowsAndTheRecorderItselfNeverDoes() throws Exception {
        AgentUi throwing = new AgentUi() {
            @Override public void onContent(String delta) { throw new IllegalStateException("界面炸了"); }
        };
        TraceRecorder recorder = recorder("s-throw");
        try {
            new AgentUiTee(throwing, recorder).onContent("x");
            fail("界面回调抛出的异常照旧往外抛，和没挂记录器时一样");
        } catch (IllegalStateException expected) {
            assertEquals("界面炸了", expected.getMessage());
        }
        recorder.onToolResult(null, null, null);
        recorder.onChildEvent(null, null, null, null);
        recorder.onToolCall(null, null, null);
        recorder.onStopDecision(null);
        recorder.onCachePrefix(null, 0, 0, 0);
        recorder.onStatsLine(null);
        assertEquals("start", types(SessionTrace.file(work, "s-throw")).get(0));
    }
}
