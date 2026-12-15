package com.minion.core.agent;

import com.minion.core.agent.TaskBoardModel.BoardRow;
import com.minion.gui.TaskStrip;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** Part E 任务条纯展示逻辑（headless）：n/m 计数、当前行选取、空态隐藏、全完成文案、
 *  截断、图标、行标签徽标、重绘签名排除输出尾部。
 *  直接构造 BoardRow（包内构造器）覆盖 todo/task/background 全分支，不起进程。
 *
 *  <p>WP20 §9.5 起语义变了：isDone 只认 completed / reviewed / validated。以前它把「不再推进」的行
 *  （待复核、取消、失败、中断）都算成 done，任务条会把失败显示成 ✓、把待复核算进完成数——这里按新语义逐条钉住。 */
public class TaskStripModelTest {

    private static BoardRow row(String kind, String title, String status, String owner, Integer exit) {
        return new BoardRow(kind, kind + "-1", title, owner, status, "", "", exit);
    }

    /** 旧快照里的中文状态（迁移兼容） */
    private static BoardRow todo(String title, boolean done) {
        return row(TaskBoardModel.KIND_TODO, title, done ? "完成" : "待办", "", null);
    }

    /** 新三态 */
    private static BoardRow todo(String title, String status, String activeForm) {
        return new BoardRow(TaskBoardModel.KIND_TODO, "id-" + title, title, "", status, "", "", null,
                TaskBoardModel.outcome(TaskBoardModel.KIND_TODO, status, null), 1L, activeForm, "", false);
    }

    private static BoardRow superseded(String title) {
        return new BoardRow(TaskBoardModel.KIND_TODO, "old-" + title, title, "", TaskBoardModel.OUTCOME_SUPERSEDED,
                "", "", null, TaskBoardModel.OUTCOME_SUPERSEDED, 1L, "", "", true);
    }

    @Test public void countsAndCurrentTitle() {
        List<BoardRow> rows = Arrays.asList(
                todo("已完成项", true), todo("第一个未完成", false), todo("第二个未完成", false));
        int[] c = TaskStrip.counts(rows);
        assertEquals(1, c[0]);
        assertEquals(3, c[1]);
        assertEquals("第一个未完成", TaskStrip.currentTitle(rows));
    }

    @Test public void emptyRowsHiddenAndBlankSummary() {
        List<BoardRow> empty = new ArrayList<BoardRow>();
        assertEquals("", TaskStrip.summaryText(empty));
        assertArrayEquals(new int[]{0, 0}, TaskStrip.counts(empty));
        assertEquals("", TaskStrip.currentTitle(empty));
    }

    @Test public void allDoneSummary() {
        List<BoardRow> rows = Arrays.asList(todo("甲", true), todo("乙", true));
        assertEquals("✓ 任务清单 2/2 已完成", TaskStrip.summaryText(rows));
        assertEquals("", TaskStrip.currentTitle(rows));   // 全完成无当前行
    }

    @Test public void partialSummaryCarriesCurrent() {
        List<BoardRow> rows = Arrays.asList(todo("做完", true), todo("进行中", false));
        assertEquals("任务清单 1/2 完成  当前：进行中", TaskStrip.summaryText(rows));
    }

    @Test public void currentTitleTruncatedTo60() {
        StringBuilder longTitle = new StringBuilder();
        for (int i = 0; i < 80; i++) longTitle.append("字");
        List<BoardRow> rows = Arrays.asList(todo(longTitle.toString(), false));
        String cur = TaskStrip.currentTitle(rows);
        assertEquals(61, cur.length());   // 60 + 省略号
        assertTrue(cur.endsWith("…"));
        assertTrue(TaskStrip.summaryText(rows).contains(cur));
    }

    @Test public void runningTasksCountsOnlySubAgentsThatAreStillRunning() {
        List<BoardRow> rows = Arrays.asList(
                row(TaskBoardModel.KIND_TASK, "甲", "running", "worker", null),
                row(TaskBoardModel.KIND_TASK, "乙", "running", "reviewer", null),
                row(TaskBoardModel.KIND_TASK, "丙", "returned_needs_review", "worker", null),
                todo("待办", false),
                row(TaskBoardModel.KIND_BACKGROUND, "后台命令", "RUNNING", "", null));
        assertEquals("只数运行中的子 Agent：待复核、待办、后台作业都不算", 2, TaskStrip.runningTasks(rows));
        assertEquals(0, TaskStrip.runningTasks(new ArrayList<BoardRow>()));
        assertTrue("摘要里的进行中数与它同源", TaskStrip.summaryText(rows).contains("2 进行中"));
    }

    @Test public void clipHandlesNullAndNewlines() {
        assertEquals("", TaskStrip.clip(null, 60));
        assertEquals("a b", TaskStrip.clip("a\nb", 60));
        assertEquals("abc", TaskStrip.clip("abc", 60));
    }

    // ---- WP20 §9.5：完成只认 completed / reviewed / validated ----

    @Test public void needsReviewIsNotDone() {
        assertFalse("待复核不是完成", TaskStrip.isDone(row(TaskBoardModel.KIND_TASK, "t", "returned_needs_review", "worker", null)));
        assertFalse("待联合验证不是完成", TaskStrip.isDone(row(TaskBoardModel.KIND_TASK, "t", "merged_needs_validation", "worker", null)));
        assertEquals(TaskBoardModel.OUTCOME_NEEDS_REVIEW, TaskStrip.outcome(row(TaskBoardModel.KIND_TASK, "t", "returned_needs_review", "worker", null)));
        assertEquals("◐", TaskStrip.icon(row(TaskBoardModel.KIND_TASK, "t", "returned_needs_review", "worker", null)));
        assertTrue(TaskStrip.needsReview(row(TaskBoardModel.KIND_TASK, "t", "returned_needs_review", "worker", null)));
    }

    @Test public void failureIsNotDone() {
        String[] failed = {"failed", "timed_out", "failed_or_interrupted", "failed_needs_review", "merge_failed_needs_review"};
        for (String status : failed) {
            BoardRow r = row(TaskBoardModel.KIND_TASK, "t", status, "worker", null);
            assertFalse(status + " 不是完成", TaskStrip.isDone(r));
            assertTrue(status, TaskStrip.isFailed(r));
            assertEquals("✗", TaskStrip.icon(r));
        }
        assertFalse(TaskStrip.isDone(todo("没做完的项", TodoList.PENDING, "")));
    }

    @Test public void cancelledAndUnknownAreNotDone() {
        for (String status : new String[]{"cancelled", "unknown", "interrupted_needs_review", "从没见过的状态"}) {
            BoardRow r = row(TaskBoardModel.KIND_TASK, "t", status, "worker", null);
            assertFalse(status + " 不计入完成", TaskStrip.isDone(r));
            assertTrue(status + " 不再推进", TaskStrip.isClosed(r));
            assertFalse(status + " 也不算在跑", TaskStrip.isActive(r));
        }
    }

    @Test public void reviewedAndValidatedCountAsCompleted() {
        for (String status : new String[]{"completed", "reviewed", "validated"}) {
            BoardRow r = row(TaskBoardModel.KIND_TASK, "t", status, "worker", null);
            assertTrue(status + " 按契约算完成", TaskStrip.isDone(r));
            assertEquals("✓", TaskStrip.icon(r));
            assertEquals("done", TaskStrip.iconClass(r));
        }
    }

    @Test public void isDoneAcrossKinds() {
        assertTrue(TaskStrip.isDone(todo("x", true)));
        assertFalse(TaskStrip.isDone(todo("x", false)));
        assertTrue(TaskStrip.isDone(todo("x", TodoList.COMPLETED, "")));
        assertFalse(TaskStrip.isDone(todo("x", TodoList.IN_PROGRESS, "")));
        assertFalse(TaskStrip.isDone(row(TaskBoardModel.KIND_TASK, "t", "running", "worker", null)));
        assertFalse(TaskStrip.isDone(row(TaskBoardModel.KIND_TASK, "t", "paused", "worker", null)));
        // background：终态或退出码。有退出码就是结束了：0 成功、非 0 失败——失败不是完成
        assertTrue(TaskStrip.isDone(row(TaskBoardModel.KIND_BACKGROUND, "b", "COMPLETED", "shell", 0)));
        assertFalse("退出码 1 是失败", TaskStrip.isDone(row(TaskBoardModel.KIND_BACKGROUND, "b", "RUNNING", "shell", 1)));
        assertFalse(TaskStrip.isDone(row(TaskBoardModel.KIND_BACKGROUND, "b", "RUNNING", "shell", null)));
    }

    @Test public void threeStateIcon() {
        assertEquals("✓", TaskStrip.icon(todo("x", true)));
        assertEquals("○", TaskStrip.icon(todo("x", false)));
        assertEquals("▶", TaskStrip.icon(todo("x", TodoList.IN_PROGRESS, "")));
        assertEquals("▶", TaskStrip.icon(row(TaskBoardModel.KIND_TASK, "t", "running", "worker", null)));
        assertEquals("◔", TaskStrip.icon(row(TaskBoardModel.KIND_TASK, "t", "paused", "worker", null)));   // 在办但暂停等待
        assertEquals("◔", TaskStrip.icon(row(TaskBoardModel.KIND_TASK, "t", "waiting_user", "worker", null)));
        assertEquals("等待用户", TaskStrip.chipText(row(TaskBoardModel.KIND_TASK, "t", "waiting_user", "worker", null)));
        assertEquals("▶", TaskStrip.icon(row(TaskBoardModel.KIND_BACKGROUND, "b", "RUNNING", "shell", null)));
        assertEquals("✗", TaskStrip.icon(row(TaskBoardModel.KIND_BACKGROUND, "b", "FAILED", "shell", 2)));
        assertEquals("▨", TaskStrip.icon(superseded("旧项")));
    }

    @Test public void rowLabelBadges() {
        assertTrue(TaskStrip.rowLabel(todo("待办事项", false)).startsWith("○ 待办事项"));
        String running = TaskStrip.rowLabel(todo("核对第 3 章", TodoList.IN_PROGRESS, "正在核对第 3 章"));
        assertTrue(running.contains("▶ 核对第 3 章"));
        assertTrue("进行中说法进提示", running.contains("正在核对第 3 章"));
        assertTrue("稳定 id 进提示（模型按 id 改清单，界面上能看到是哪一项）", running.contains("[id-核对第 3 章]"));
        assertTrue(TaskStrip.rowLabel(superseded("旧项")).contains("已过期"));
        String task = TaskStrip.rowLabel(row(TaskBoardModel.KIND_TASK, "核对数据", "running", "worker", null));
        assertTrue(task.contains("▶ 核对数据"));
        assertTrue(task.contains("worker·running"));
        String bg = TaskStrip.rowLabel(row(TaskBoardModel.KIND_BACKGROUND, "跑脚本", "COMPLETED", "shell", 0));
        assertTrue(bg.contains("✓ 跑脚本"));
        assertTrue(bg.contains("exit=0"));
    }

    @Test public void signatureIgnoresRecentOutput() {
        BoardRow a = new BoardRow(TaskBoardModel.KIND_BACKGROUND, "b-1", "跑脚本", "shell", "RUNNING", "", "输出甲", null);
        BoardRow b = new BoardRow(TaskBoardModel.KIND_BACKGROUND, "b-1", "跑脚本", "shell", "RUNNING", "", "输出乙更长", null);
        assertEquals("输出尾部变化不应触发重绘", TaskStrip.signature(Arrays.asList(a)), TaskStrip.signature(Arrays.asList(b)));
        BoardRow c = new BoardRow(TaskBoardModel.KIND_BACKGROUND, "b-1", "跑脚本", "shell", "COMPLETED", "", "输出甲", 0);
        assertNotEquals("状态变化应触发重绘", TaskStrip.signature(Arrays.asList(a)), TaskStrip.signature(Arrays.asList(c)));
    }

    // ---- 摘要：n/m 只数当前工作集的完成数；待复核、失败、取消、未知分开列；后台进程另算 ----

    @Test public void summaryListsEachNonCompletedCategorySeparately() {
        List<BoardRow> rows = Arrays.asList(
                todo("甲", TodoList.COMPLETED, ""), todo("乙", TodoList.COMPLETED, ""),
                row(TaskBoardModel.KIND_TASK, "丙", "returned_needs_review", "worker", null),
                row(TaskBoardModel.KIND_TASK, "丁", "failed", "worker", null),
                todo("戊", TodoList.IN_PROGRESS, ""));
        // 规格示例：2/5 完成 · 1 待复核 · 1 失败 · 1 进行中（当前 = 工作集里第一条没完成的）
        assertEquals("任务清单 2/5 完成 · 1 待复核 · 1 失败 · 1 进行中  当前：丙", TaskStrip.summaryText(rows));
    }

    @Test public void failedCancelledAndUnknownNeverReachFullCompletion() {
        List<BoardRow> rows = Arrays.asList(
                todo("甲", TodoList.COMPLETED, ""),
                row(TaskBoardModel.KIND_TASK, "乙", "failed", "worker", null),
                row(TaskBoardModel.KIND_TASK, "丙", "cancelled", "worker", null),
                row(TaskBoardModel.KIND_TASK, "丁", "unknown", "worker", null));
        assertArrayEquals(new int[]{1, 4}, TaskStrip.counts(rows));
        assertEquals(0.25, TaskStrip.progress(rows), 0.0001);
        assertEquals("任务清单 1/4 完成 · 1 失败 · 1 已取消 · 1 待核对  当前：乙", TaskStrip.summaryText(rows));
    }

    @Test public void backgroundJobsAreCountedSeparatelyFromTheWorkingSet() {
        List<BoardRow> rows = Arrays.asList(
                todo("汇总", TodoList.PENDING, ""),
                row(TaskBoardModel.KIND_BACKGROUND, "跑脚本", "RUNNING", "shell", null),
                row(TaskBoardModel.KIND_BACKGROUND, "另一个", "COMPLETED", "shell", 0));
        assertArrayEquals("后台进程不进 n/m", new int[]{0, 1}, TaskStrip.counts(rows));
        assertEquals("任务清单 0/1 完成  当前：汇总 · 后台 2", TaskStrip.summaryText(rows));
    }

    @Test public void supersededRowsAreHistoryNotDebt() {
        List<BoardRow> rows = Arrays.asList(superseded("旧项甲"), superseded("旧项乙"));
        assertArrayEquals(new int[]{0, 0}, TaskStrip.counts(rows));
        assertEquals("待重规划：上一版 2 项已过期", TaskStrip.summaryText(rows, TodoList.REQUIRED));
        assertEquals("", TaskStrip.currentTitle(rows));
    }

    @Test public void activeFormShowsAsCurrentTitle() {
        List<BoardRow> rows = Arrays.asList(todo("核对章节", TodoList.IN_PROGRESS, "正在核对第 3 章"));
        assertEquals("正在核对第 3 章", TaskStrip.currentTitle(rows));
        assertEquals("进行中", TaskStrip.chipText(todo("核对章节", TodoList.IN_PROGRESS, "")));
        assertEquals("已过期", TaskStrip.chipText(superseded("旧项")));
    }

    // ---- 运行中 / 待复核的子 Agent 进摘要 ----

    @Test public void runningChildInSummary() {
        List<BoardRow> rows = Arrays.asList(
                todo("汇总", false),
                row(TaskBoardModel.KIND_TASK, "chunk_1 提取", "running", "explore", null));
        assertEquals("任务清单 0/2 完成 · 1 进行中  当前：汇总", TaskStrip.summaryText(rows));
    }

    @Test public void multipleRunningChildren() {
        List<BoardRow> rows = Arrays.asList(
                row(TaskBoardModel.KIND_TASK, "chunk_1", "running", "worker", null),
                row(TaskBoardModel.KIND_TASK, "chunk_2", "running", "worker", null));
        assertTrue(TaskStrip.summaryText(rows).endsWith("0/2 完成 · 2 进行中  当前：chunk_1"));
    }

    @Test public void returnedChildIsListedAsNeedsReviewNotCompleted() {
        List<BoardRow> rows = Arrays.asList(
                todo("汇总", false),
                row(TaskBoardModel.KIND_TASK, "chunk_1", "returned_needs_review", "worker", null));
        assertEquals("任务清单 0/2 完成 · 1 待复核  当前：汇总", TaskStrip.summaryText(rows));
    }

    @Test public void allTodosDoneWithRunningChild() {
        List<BoardRow> rows = Arrays.asList(
                todo("甲", true),
                row(TaskBoardModel.KIND_TASK, "chunk_1", "running", "explore", null));
        assertEquals("任务清单 1/2 完成 · 1 进行中  当前：chunk_1", TaskStrip.summaryText(rows));
    }

    @Test public void backgroundRunningIsNotReportedAsChild() {
        List<BoardRow> rows = Arrays.asList(
                row(TaskBoardModel.KIND_BACKGROUND, "跑脚本", "RUNNING", "shell", null));
        assertEquals("后台 1", TaskStrip.summaryText(rows));
    }

    // ---- 对账状态进摘要 ----

    @Test public void pendingGuidanceAndReplanAreStatedUpFront() {
        List<BoardRow> rows = Arrays.asList(todo("甲", true), todo("乙", false));
        assertEquals("待确认 · 任务清单 1/2 完成  当前：乙", TaskStrip.summaryText(rows, TodoList.PENDING_GUIDANCE));
        assertEquals("待重规划 · 任务清单 1/2 完成  当前：乙", TaskStrip.summaryText(rows, TodoList.REQUIRED));
        assertEquals("任务清单 1/2 完成  当前：乙", TaskStrip.summaryText(rows, TodoList.CURRENT));
    }

    // ---- 图标取色/进度/状态徽标 ----

    @Test public void iconClass() {
        assertEquals("done", TaskStrip.iconClass(todo("x", true)));
        assertEquals("pending", TaskStrip.iconClass(todo("x", false)));
        assertEquals("active", TaskStrip.iconClass(row(TaskBoardModel.KIND_TASK, "t", "running", "worker", null)));
        assertEquals("review", TaskStrip.iconClass(row(TaskBoardModel.KIND_TASK, "t", "returned_needs_review", "worker", null)));
        assertEquals("failed", TaskStrip.iconClass(row(TaskBoardModel.KIND_TASK, "t", "failed", "worker", null)));
        assertEquals("closed", TaskStrip.iconClass(row(TaskBoardModel.KIND_TASK, "t", "cancelled", "worker", null)));
        assertEquals("active", TaskStrip.iconClass(row(TaskBoardModel.KIND_BACKGROUND, "b", "RUNNING", "shell", null)));
    }

    @Test public void progressFraction() {
        assertEquals(0.0, TaskStrip.progress(new ArrayList<BoardRow>()), 0.0001);
        assertEquals(0.5, TaskStrip.progress(Arrays.asList(todo("a", true), todo("b", false))), 0.0001);
        assertEquals(1.0, TaskStrip.progress(Arrays.asList(todo("a", true))), 0.0001);
    }

    @Test public void chipTextChineseStatusAndExit() {
        assertEquals("", TaskStrip.chipText(todo("x", false)));
        assertEquals("运行中", TaskStrip.chipText(row(TaskBoardModel.KIND_TASK, "t", "running", "worker", null)));
        assertEquals("待复核", TaskStrip.chipText(row(TaskBoardModel.KIND_TASK, "t", "returned_needs_review", "worker", null)));
        assertEquals("失败/中断", TaskStrip.chipText(row(TaskBoardModel.KIND_TASK, "t", "failed_or_interrupted", "worker", null)));
        assertEquals("exit=0", TaskStrip.chipText(row(TaskBoardModel.KIND_BACKGROUND, "b", "COMPLETED", "shell", 0)));
        assertEquals("排队中", TaskStrip.chipText(row(TaskBoardModel.KIND_BACKGROUND, "b", "QUEUED", "shell", null)));
    }

    /** 内网浏览器方案 BR14：这个会话的浏览器正在动作时，摘要后面多一句「浏览器操作中：<动作>」；清单是空的照旧什么都没有（任务条整条不显示） */
    @Test public void theSummarySaysWhenTheBrowserIsBusy() {
        List<BoardRow> rows = Arrays.asList(todo("做完", true), todo("进行中", false));
        String plain = TaskStrip.summaryText(rows, null);
        assertEquals(plain + " · 浏览器操作中：click", TaskStrip.summaryText(rows, null, "click"));
        assertEquals("清单是空的：不加这一句", "", TaskStrip.summaryText(new ArrayList<BoardRow>(), null, "wait_text"));
        assertEquals("动作名空 = 不在动作", plain, TaskStrip.summaryText(rows, null, ""));
        assertEquals(plain, TaskStrip.summaryText(rows, null, null));
        assertEquals("两个参数的版本不变", plain, TaskStrip.summaryText(rows));
    }
}
