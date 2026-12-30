package com.minion.gui.session;

import com.minion.gui.session.WorkQueueView.Need;
import com.minion.gui.session.WorkQueueView.Row;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

/** {@code /work} 多对话任务总览的排序与文字渲染：纯内存，不开窗口、不连浏览器。 */
public class WorkQueueViewTest {
    private static Row row(String id, String title, boolean running, String status, int urgent, int other, boolean unread) {
        List<Need> needs = new ArrayList<Need>();
        if (urgent > 0) needs.add(new Need("等待确认", urgent, "", true));
        if (other > 0) needs.add(new Need("浏览器等待处理", other, "", false));
        return new Row(id, "ws", title, running, true, status, needs, 0, null, null, unread);
    }

    /** 每种状态一个对话，故意按乱序给 */
    private static List<Row> mixed() {
        List<Row> rows = new ArrayList<Row>();
        rows.add(row("s-idle", "空闲", false, "idle", 0, 0, false));
        rows.add(row("s-paused", "暂停", false, "paused", 0, 0, false));
        rows.add(row("s-urgent2", "两个确认", false, "running", 2, 0, false));
        rows.add(row("s-running", "运行", true, "running", 0, 0, false));
        rows.add(row("s-browser", "浏览器等待", false, "idle", 0, 1, false));
        rows.add(row("s-failed", "失败", false, "failed", 0, 0, false));
        rows.add(row("s-unread", "没看过", false, "completed", 0, 0, true));
        rows.add(row("s-urgent1", "一个确认", false, "running", 1, 0, false));
        return rows;
    }

    private static List<String> ids(List<Row> rows) {
        List<String> out = new ArrayList<String>();
        for (Row row : rows) out.add(row.sessionId);
        return out;
    }

    @Test public void urgentNeedsFirstThenOtherNeedsRunningPausedFailedUnreadAndTheRest() {
        List<Row> sorted = WorkQueueView.sort(mixed());
        assertEquals(Arrays.asList("s-urgent2", "s-urgent1", "s-browser", "s-running", "s-failed", "s-paused",
                "s-unread", "s-idle"), ids(sorted));
        // 输入列表不被改动
        assertEquals("s-idle", mixed().get(0).sessionId);
        assertEquals(8, sorted.get(7).index());
    }

    @Test public void samePriorityTiesBreakBySessionId() {
        Row b = row("20261230-0002", "乙", true, "running", 0, 0, false);
        Row a = row("20261230-0001", "甲", true, "running", 0, 0, false);
        Row c = row("20261230-0003", "丙", true, "running", 0, 0, false);
        assertEquals(Arrays.asList("20261230-0001", "20261230-0002", "20261230-0003"),
                ids(WorkQueueView.sort(Arrays.asList(b, c, a))));
        assertEquals(Arrays.asList("20261230-0001", "20261230-0002", "20261230-0003"),
                ids(WorkQueueView.sort(Arrays.asList(c, b, a))));
    }

    @Test public void shuffledInputRendersByteIdentically() {
        List<Row> rows = new ArrayList<Row>();
        for (int i = 0; i < 30; i++) rows.add(row(String.format("20261230-%04d", i), "对话" + i, i % 5 == 0,
                new String[]{"idle", "running", "paused", "failed", "completed"}[i % 5], i % 7 == 0 ? 1 : 0, i % 3 == 0 ? 1 : 0, i % 11 == 0));
        String expected = WorkQueueView.renderList(WorkQueueView.sort(rows), 30, 0, 0, false, "20261230-0004");
        Random random = new Random(20261230L);
        for (int round = 0; round < 50; round++) {
            List<Row> shuffled = new ArrayList<Row>(rows);
            Collections.shuffle(shuffled, random);
            assertEquals("第 " + round + " 次打乱", expected,
                    WorkQueueView.renderList(WorkQueueView.sort(shuffled), 30, 0, 0, false, "20261230-0004"));
        }
    }

    @Test public void emptyListSaysSoAndKeepsTheSafetyLine() {
        String text = WorkQueueView.renderList(WorkQueueView.sort(new ArrayList<Row>()), 0, 0, 0, false, null);
        assertTrue(text.startsWith("多对话任务总览（共 0 个对话；浏览器租约占用 0 个页签）\n"));
        assertTrue(text.contains("\n还没有对话；用 /new 新建一个"));
        assertTrue(text.endsWith(WorkQueueView.SAFETY));
        assertFalse(text.contains("[当前对话]"));
    }

    @Test public void moreThanTwentyRowsAreCutWithTheTotalInFooter() {
        List<Row> rows = new ArrayList<Row>();
        for (int i = 0; i < 25; i++) rows.add(row(String.format("r%02d", i), "对话" + i, false, "idle", 0, 0, false));
        List<Row> sorted = WorkQueueView.sort(rows);
        String text = WorkQueueView.renderList(sorted, 25, 0, 0, false, null);
        assertTrue(text.contains("\n1. 对话0 "));
        assertTrue(text.contains("\n20. 对话19 "));
        assertFalse(text.contains("21. "));
        assertFalse(text.contains("对话24"));
        assertTrue(text.contains("\n共 25 个对话（显示前 20，用 /work show <1-25> 查看详情）"));
        assertEquals(25, sorted.get(24).index());
        assertEquals("对话 25：对话24 (ws, 空闲)", WorkQueueView.renderDetail(sorted.get(24), null, 25).split("\n")[0]);
    }

    @Test public void twentyOrFewerRowsAreAllListedWithoutTheCutNote() {
        List<Row> rows = new ArrayList<Row>();
        for (int i = 0; i < 20; i++) rows.add(row(String.format("r%02d", i), "对话" + i, false, "idle", 0, 0, false));
        String text = WorkQueueView.renderList(WorkQueueView.sort(rows), 20, 0, 0, false, null);
        assertTrue(text.contains("\n20. 对话19 "));
        assertTrue(text.contains("\n共 20 个对话；浏览器尚未启动，当前 0 个租约"));
    }

    @Test public void currentSessionIsMarkedOnlyOnItsOwnRow() {
        List<Row> sorted = WorkQueueView.sort(mixed());
        String text = WorkQueueView.renderList(sorted, 8, 0, 0, false, "s-browser");
        assertTrue(text.contains("\n3. [浏览器等待处理] 浏览器等待 (ws, 空闲) [当前对话]\n"));
        assertEquals(1, text.split("\\[当前对话\\]", -1).length - 1);
    }

    @Test public void rowsShowLeasesShortTargetsAndUnloadedTag() {
        Row row = new Row("s1", "ws", "甲", false, false, "idle",
                Arrays.asList(new Need("等待确认", 2, "", true), new Need("等待回答", 1, "", true)), 2,
                Arrays.asList("ABCDEFGHIJKLMNOPQ", "12345678zz"), "C:/out/报告.html", false);
        assertEquals("[等待确认×2/等待回答] 甲 (ws, 空闲, 租约2页, 未加载)", WorkQueueView.line(row));
        String text = WorkQueueView.renderList(WorkQueueView.sort(Arrays.asList(row)), 1, 3, 1, true, null);
        assertTrue(text.startsWith("多对话任务总览（共 1 个对话；浏览器租约占用 3 个页签）"));
        assertTrue(text.contains("；另有 1 个页签的租约不属于任何对话\n"));
        assertFalse(text.contains("浏览器尚未启动"));
        List<String> detail = Arrays.asList("租约页签：ABCDEFGH、12345678");
        String shown = WorkQueueView.renderDetail(row, detail, 1);
        assertTrue(shown.startsWith("对话 1：[等待确认×2/等待回答] 甲 (ws, 空闲, 租约2页, 未加载)\n任务状态：idle；未加载（只读了列表里的轻量信息）\n"));
        assertTrue(shown.contains("租约页签：ABCDEFGH、12345678\n"));
        assertFalse(shown.contains("ABCDEFGHIJKLMNOPQ"));
        assertTrue(shown.endsWith("打开对话：/work open 1\n" + WorkQueueView.SAFETY));
    }

    @Test public void urlsKeepOnlySchemeAndHost() {
        assertEquals("看 https://oa.corp/… 和 http://127.0.0.1:9222/… 两个",
                WorkQueueView.safeHosts("看 https://u:p@oa.corp/api/data?ticket=ST-9#frag 和 http://127.0.0.1:9222/json/list 两个"));
        assertFalse(WorkQueueView.safeHosts("https://oa.corp/x?access_token=abc").contains("abc"));
        assertEquals("没有地址", WorkQueueView.safeHosts("没有地址"));
        assertEquals("", WorkQueueView.safeHosts(null));
        assertEquals("", WorkQueueView.shortTarget(null));
        assertEquals("ABCDEFGH", WorkQueueView.shortTarget("ABCDEFGHIJKLMNOPQRSTUVWXYZ"));
    }

    @Test public void longTitleIsCutToFortyOnOneLine() {
        String title = WorkQueueView.clip(WorkQueueView.safeHosts("很长的标题很长很长很长很长很长很长很长很长很长很长很长很长很长\n第二行\t带\t制表 https://x.example/a?token=SECRET"), 40);
        Row row = new Row("s1", "ws", title, false, true, "idle", null, 0, null, null, false);
        String line = WorkQueueView.line(row);
        assertTrue(line.length() < 80);
        assertEquals(1, line.split("\n").length);
        assertFalse(line.contains("SECRET"));
        assertFalse(line.contains("\n"));
        assertTrue(title.endsWith("…"));
        assertEquals(40, title.length());
        assertEquals("a…", WorkQueueView.clip("abcd", 2));
        assertEquals("ab", WorkQueueView.clip(" ab ", 5));
        assertEquals("", WorkQueueView.clip("  ", 5));
    }

    @Test public void indicesStartAtOneAndParseStrictly() {
        List<Row> sorted = WorkQueueView.sort(mixed());
        for (int i = 0; i < sorted.size(); i++) assertEquals(i + 1, sorted.get(i).index());
        assertEquals(1, WorkQueueView.parseIndex(" 1 "));
        assertEquals(99999, WorkQueueView.parseIndex("99999"));
        assertEquals(-1, WorkQueueView.parseIndex("0"));
        assertEquals(-1, WorkQueueView.parseIndex("abc"));
        assertEquals(-1, WorkQueueView.parseIndex("-1"));
        assertEquals(-1, WorkQueueView.parseIndex("1.0"));
        assertEquals(-1, WorkQueueView.parseIndex("12345678901"));
        assertEquals(-1, WorkQueueView.parseIndex(""));
        assertEquals(-1, WorkQueueView.parseIndex(null));
        assertEquals("序号超出范围（当前 1..8），请先输入 /work 查看列表", WorkQueueView.outOfRange(8));
        assertEquals("序号超出范围（当前没有对话），请先输入 /work 查看列表", WorkQueueView.outOfRange(0));
    }
}
