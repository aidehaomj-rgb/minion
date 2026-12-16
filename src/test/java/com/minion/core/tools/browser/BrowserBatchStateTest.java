package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 批量作业的断点（内网浏览器方案 BR17）：存取、崩溃时留下的「正在跑」按「中断」记（不算做完、也不算没跑过）、续跑的前提
 * （同一份输入、同一个流程、还有没跑过的行）、只留摘要、坏文件说清是哪份、只留最近的那几份。不要 Chrome，全在测试自己的临时目录里。
 */
public class BrowserBatchStateTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path dir;
    private Path input;

    private void input(String body) throws IOException {
        dir = tmp.getRoot().toPath().resolve("batches");
        input = tmp.getRoot().toPath().resolve("in.csv");
        Files.write(input, body.getBytes(StandardCharsets.UTF_8));
    }

    private static BrowserFlow flow() {
        BrowserFlow f = BrowserFlow.of("oa-leave", "OA请假记录导出");
        BrowserFlow.Input month = new BrowserFlow.Input();
        month.name = "month";
        f.inputs.add(month);
        return f;
    }

    private BrowserBatchState fresh(String id, String digest) throws IOException {
        BrowserFlow flow = flow();
        return BrowserBatchState.create(dir, id, flow, digest, BrowserBatchInput.read(input, null, flow, 500), "result.csv");
    }

    @Test public void aNewStateHasOnePendingRowPerInputRow_andRoundTripsThroughTheFile() throws Exception {
        input("month\n01\n02\n03\n");
        BrowserBatchState state = fresh("b1", "flow-digest");
        assertEquals(3, state.total);
        assertEquals(3, state.rows.size());
        assertEquals(BrowserBatchState.PENDING, state.rows.get(2).status);
        assertEquals("0 / 3 行，失败 0、超时 0、中断 0", state.progress());
        state.save();
        assertTrue(Files.isRegularFile(dir.resolve("b1.state.json")));
        String json = new String(Files.readAllBytes(dir.resolve("b1.state.json")), StandardCharsets.UTF_8);
        assertFalse("目录不进 JSON", json.contains("\"dir\""));
        BrowserBatchState back = BrowserBatchState.load(dir, "b1");
        assertEquals("b1", back.id);
        assertEquals("oa-leave", back.flowId);
        assertEquals("flow-digest", back.flowDigest);
        assertEquals("in.csv", back.inputFile);
        assertEquals(BrowserBatchState.RUNNING, back.status);
        assertEquals(3, back.rows.size());
        assertEquals("读回来目录跟着文件走", dir, back.dir);
        assertNull("文件不在 = null", BrowserBatchState.load(dir, "nope"));
    }

    @Test public void aRowLeftRunningByACrashIsAborted_neverDoneAndNeverToBeRunAgain() throws Exception {
        input("month\n01\n02\n03\n");
        BrowserBatchState state = fresh("b1", "d");
        state.rows.get(0).status = BrowserBatchState.ROW_COMPLETED;
        state.rows.get(1).status = BrowserBatchState.ROW_RUNNING;   // 写到一半崩了
        state.save();
        BrowserBatchState back = BrowserBatchState.load(dir, "b1");
        assertEquals(BrowserBatchState.ROW_COMPLETED, back.rows.get(0).status);
        assertEquals("正在跑的那一行不算做完，也不算没跑过：按「中断」记（它做过一部分，结果不确定）", BrowserBatchState.ROW_ABORTED, back.rows.get(1).status);
        assertTrue(back.rows.get(1).error, back.rows.get(1).error.contains("结果不确定"));
        assertEquals("只剩没跑过的那一行", 1, back.remaining());
        assertEquals("中断", BrowserBatchState.rowStatusText(BrowserBatchState.ROW_ABORTED));
        assertEquals("2 / 3 行，失败 0、超时 0、中断 1", back.progress());
    }

    @Test public void loadingWhileTheBatchIsStillRunningKeepsTheRunningRowAsRunning() throws Exception {
        input("month\n01\n02\n");
        BrowserBatchState state = fresh("b1", "d");
        state.rows.get(0).status = BrowserBatchState.ROW_RUNNING;
        state.save();
        assertEquals("批次还在跑：正在跑的那一行原样留着", BrowserBatchState.ROW_RUNNING, BrowserBatchState.load(dir, "b1", true).rows.get(0).status);
        assertEquals(BrowserBatchState.ROW_ABORTED, BrowserBatchState.load(dir, "b1", false).rows.get(0).status);
    }

    /** 续跑的前提里这一种不该放行：要有一句原因（回 null 直接算失败，不抛空指针） */
    private static String problemOf(BrowserBatchState state, BrowserFlow flow, String digest, BrowserBatchInput input) {
        String problem = state.resumeProblem(flow, digest, input);
        assertNotNull("这一种不该放行：流程「" + flow.id + "」、" + digest + "、" + input.digest, problem);
        return problem;
    }

    @Test public void resumingNeedsTheSameInputTheSameFlowAndSomeRowsNeverRun() throws Exception {
        input("month\n01\n02\n03\n");
        BrowserBatchState state = fresh("b1", "digest-1");
        BrowserFlow same = flow(), other = BrowserFlow.of("hr", "人事");
        BrowserBatchInput sameInput = BrowserBatchInput.read(input, null, same, 500);
        assertNull(state.resumeProblem(same, "digest-1", sameInput));
        assertTrue(problemOf(state, other, "digest-1", sameInput).contains("这份断点是流程「oa-leave」的"));
        assertTrue(problemOf(state, same, "digest-2", sameInput).contains("在存下这份断点之后改过了"));
        BrowserBatchInput changed = new BrowserBatchInput("in.csv", "another-digest");
        assertTrue(problemOf(state, same, "digest-1", changed).contains("输入表和存下这份断点时不是同一份"));
        for (BrowserBatchState.Row row : state.rows) row.status = BrowserBatchState.ROW_COMPLETED;
        assertTrue(problemOf(state, same, "digest-1", sameInput).contains("这个批次没有没跑过的行了"));
        // 做过一部分的行（失败 / 超时 / 中断）不算「没跑过」：只剩它们的时候没什么可续的
        for (BrowserBatchState.Row row : state.rows) row.status = BrowserBatchState.ROW_FAILED;
        assertTrue(problemOf(state, same, "digest-1", sameInput).contains("没有没跑过的行了"));
        state.rows.get(2).status = BrowserBatchState.PENDING;
        assertNull("有一行没跑过就能续", state.resumeProblem(same, "digest-1", sameInput));
    }

    @Test public void onlySummariesAreKept_errorsAreClippedAndCountsAreRight() throws Exception {
        input("month\n01\n02\n03\n04\n");
        BrowserBatchState state = fresh("b1", "d");
        state.rows.get(0).status = BrowserBatchState.ROW_COMPLETED;
        state.rows.get(1).status = BrowserBatchState.ROW_FAILED;
        state.rows.get(1).error = new String(new char[BrowserBatchState.MAX_ERROR + 50]).replace('\0', 'x');
        state.rows.get(2).status = BrowserBatchState.ROW_TIMEOUT;
        state.rows.get(2).screenshot = "browser-batch/g-1/失败.png";
        state.note = "x";
        state.save();
        BrowserBatchState back = BrowserBatchState.load(dir, "b1");
        assertEquals(BrowserBatchState.MAX_ERROR + 1, back.rows.get(1).error.length());   // 截到上限再加省略号
        assertEquals("跑过的算进度：完成、失败、超时都算跑过", "3 / 4 行，失败 1、超时 1、中断 0", back.progress());
        assertEquals(1, back.remaining());
        assertEquals(1, back.count(BrowserBatchState.ROW_COMPLETED));
        assertEquals("失败截图的位置跟着存", "browser-batch/g-1/失败.png", back.rows.get(2).screenshot);
        assertEquals("完成", BrowserBatchState.rowStatusText(BrowserBatchState.ROW_COMPLETED));
        assertEquals("未跑", BrowserBatchState.rowStatusText(BrowserBatchState.PENDING));
        assertEquals(BrowserBatchState.RUNNING, back.status);
        assertFalse(back.finished());
    }

    /** 读不出来要说清是哪份文件（IOException）；抛个空指针之类的运行时异常不算说清 */
    private void assertUnreadable(String id, String words) {
        try {
            BrowserBatchState.load(dir, id);
            fail("「" + id + "」这份断点读不出来才对");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(words));
        } catch (RuntimeException broken) {
            fail("「" + id + "」读不出来，但没说清是哪份文件（" + broken + "）");
        }
    }

    @Test public void aBrokenFileIsNamedWhenLoadedAndSkippedWhenListed() throws Exception {
        input("month\n01\n");
        fresh("good", "d").save();
        Files.write(dir.resolve("bad.state.json"), "{not json".getBytes(StandardCharsets.UTF_8));
        // 是 JSON、但不是一份批量断点的三种：id 和文件名对不上（一份完整的断点换了个文件名）/ 没有行 / 整个是 null
        fresh("someone-else", "d").save();
        Files.move(dir.resolve("someone-else.state.json"), dir.resolve("wrong.state.json"));
        Files.write(dir.resolve("norows.state.json"), "{\"id\":\"norows\"}".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("nothing.state.json"), "null".getBytes(StandardCharsets.UTF_8));
        assertUnreadable("bad", "断点文件读不出来：bad.state.json");
        assertUnreadable("wrong", "id 和文件名对不上");
        assertUnreadable("norows", "断点文件读不出来：norows.state.json");
        assertUnreadable("nothing", "断点文件读不出来：nothing.state.json");
        try { BrowserBatchState.load(dir, "../x"); fail("批次 id 得能当文件名"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("批次 id 写法不对")); }
        assertEquals("列的时候坏文件跳过", 1, BrowserBatchState.list(dir).size());
        assertEquals("目录还没有就是空的", 0, BrowserBatchState.list(tmp.getRoot().toPath().resolve("none")).size());
    }

    @Test public void onlyTheMostRecentBatchesAreKept() throws Exception {
        input("month\n01\n");
        String[] ids = {"b1", "b2", "b3", "b4", "b5"};
        for (int i = 0; i < ids.length; i++) {
            fresh(ids[i], "d").save();
            Files.setLastModifiedTime(dir.resolve(ids[i] + ".state.json"), FileTime.fromMillis(1_000_000L * (i + 1)));   // 手改修改时间：不用等
        }
        BrowserBatchState.keepRecent(dir, 3);
        List<String> left = new ArrayList<String>();
        try (java.nio.file.DirectoryStream<Path> kids = Files.newDirectoryStream(dir)) { for (Path kid : kids) left.add(kid.getFileName().toString()); }
        assertEquals(3, left.size());
        assertFalse("最旧的先删", left.contains("b1.state.json") || left.contains("b2.state.json"));
        List<BrowserBatchState> listed = BrowserBatchState.list(dir);
        assertEquals("最近写过的在前", "b5", listed.get(0).id);
        assertEquals("b3", listed.get(2).id);
    }
}
