package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.LocalJobs;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

/** Cron 工具验收：登记（默认不启用）/列表/删除；非法 prompt 拒绝；账本持久化 */
public class CronToolTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private CronTool tool() throws Exception {
        Path work = tmp.newFolder().toPath();
        return new CronTool(new LocalJobs(new Workspace(work.toString()),
                work.resolve(".minion").resolve("reliability").resolve("s1")));
    }

    @Test public void addDefaultsDisabledListRemove() throws Exception {
        CronTool cron = tool();
        ToolResult added = cron.execute(args(
                "{\"action\":\"add\",\"title\":\"日报\",\"prompt\":\"汇总今日进展\",\"intervalMinutes\":30}"));
        assertTrue(added.output, added.ok);
        assertTrue(added.output.contains("默认未启用"));
        String listed = cron.execute(args("{\"action\":\"list\"}")).output;
        assertTrue(listed.contains("日报"));
        assertTrue(listed.contains("disabled"));   // 登记不自动启用（用户门控）
        // 删除往返（同一账本实例取 id）
        for (LocalJobs.Job j : new ArrayList<>(cron.jobs().snapshot()))
            assertTrue(cron.execute(args("{\"action\":\"remove\",\"id\":\"" + j.id + "\"}")).ok);
        assertTrue(cron.execute(args("{\"action\":\"list\"}")).output.contains("无定时任务"));
    }

    /** 非法输入：空 prompt / 非法间隔 / 未知 action */
    @Test public void invalidInputsRejected() throws Exception {
        CronTool cron = tool();
        assertFalse(cron.execute(args("{\"action\":\"add\",\"prompt\":\"\"}")).ok);
        assertFalse(cron.execute(args(
                "{\"action\":\"add\",\"prompt\":\"x\",\"intervalMinutes\":0}")).ok);
        assertFalse(cron.execute(args("{\"action\":\"pause\"}")).ok);
        assertFalse(cron.execute(args("{\"action\":\"remove\",\"id\":\"\"}")).ok);
    }

    // ==================== W14：标准 Cron 时间表；扩展授权模型给不了 ====================

    /** 带上 cron 就是按标准 5 字段时间表触发的任务；照样默认停用，等用户在工作台启用 */
    @Test public void aStandardCronScheduleRegistersADisabledCronJob() throws Exception {
        CronTool cron = tool();
        ToolResult added = cron.execute(args(
                "{\"action\":\"add\",\"title\":\"工作日晨报\",\"prompt\":\"汇总今日进展\",\"cron\":\"0 9 * * 1-5\"}"));
        assertTrue(added.output, added.ok);
        assertTrue(added.output, added.output.contains("按 Cron「0 9 * * 1-5」"));
        assertTrue(added.output, added.output.contains("默认未启用"));
        LocalJobs.Job job = new ArrayList<>(cron.jobs().snapshot()).get(0);
        assertEquals("cron", job.kind);
        assertEquals("0 9 * * 1-5", job.cron);
        assertFalse(job.enabled);
        assertTrue("没有用户确认过：登记不出扩展授权", job.grants.isEmpty());
        String listed = cron.execute(args("{\"action\":\"list\"}")).output;
        assertTrue(listed, listed.contains("按 Cron「0 9 * * 1-5」"));
        assertTrue(listed, listed.contains("工作日晨报"));
    }

    @Test public void aBrokenOrImpossibleCronIsRejected() throws Exception {
        CronTool cron = tool();
        ToolResult fields = cron.execute(args("{\"action\":\"add\",\"prompt\":\"x\",\"cron\":\"9 * * *\"}"));
        assertFalse(fields.ok);
        assertTrue(fields.output, fields.output.contains("5 个字段"));
        ToolResult never = cron.execute(args("{\"action\":\"add\",\"prompt\":\"x\",\"cron\":\"0 0 30 2 *\"}"));
        assertFalse(never.ok);
        assertTrue(never.output, never.output.contains("等不到触发日期"));
        assertTrue("被拒的登记什么都不留", cron.jobs().snapshot().isEmpty());
    }

    /** 只读数据库查询、内网站点检索、写交付目录：只能由用户在工作台授予并在确认卡上点过“允许” */
    @Test public void theModelCannotGrantItselfExtendedCapabilities() throws Exception {
        CronTool cron = tool();
        String[] attempts = {
            "{\"action\":\"add\",\"prompt\":\"查库\",\"cron\":\"0 8 * * *\",\"grants\":[\"db.readonly\"]}",
            "{\"action\":\"add\",\"prompt\":\"检索\",\"grants\":[\"intranet.search\"]}",
            "{\"action\":\"add\",\"prompt\":\"写日报\",\"deliverDir\":\"deliver\"}",
            "{\"action\":\"add\",\"prompt\":\"写日报\",\"grants\":[\"deliver.docs\"],\"deliverDir\":\"deliver\"}"};
        for (String attempt : attempts) {
            ToolResult refused = cron.execute(args(attempt));
            assertFalse(attempt, refused.ok);
            assertTrue(attempt, refused.output.contains("只能由用户在「自动化」窗口里逐项授予"));
        }
        assertTrue(cron.jobs().snapshot().isEmpty());
        ToolResult empty = cron.execute(args("{\"action\":\"add\",\"prompt\":\"只是空的授权清单\",\"grants\":[]}"));
        assertTrue(empty.output, empty.ok);                         // 空清单等于没要
        assertTrue(cron.jobs().snapshot().get(0).grants.isEmpty());
    }

    // ==================== WP14：status / history / cancel；runNow 不给模型 ====================

    /** 没装配调度器的运行面：cancel 明确回 scheduler_unavailable，不假成功；runNow 一律不给模型 */
    @Test public void withoutASchedulerCancelSaysUnavailableAndRunNowIsRefused() throws Exception {
        CronTool cron = tool();
        cron.execute(args("{\"action\":\"add\",\"title\":\"日报\",\"prompt\":\"汇总今日进展\",\"intervalMinutes\":30}"));
        String id = cron.jobs().snapshot().get(0).id;
        ToolResult run = cron.execute(args("{\"action\":\"runNow\",\"id\":\"" + id + "\"}"));
        assertFalse(run.ok);
        assertTrue(run.output, run.output.contains("run_now_user_only"));
        ToolResult cancel = cron.execute(args("{\"action\":\"cancel\",\"id\":\"" + id + "\"}"));
        assertFalse(cancel.ok);
        assertTrue(cancel.output, cancel.output.contains("scheduler_unavailable"));
        assertEquals(1, cron.jobs().snapshot().size());               // 什么都没动
        assertTrue(cron.isHighRisk(args("{\"action\":\"cancel\",\"id\":\"x\"}")));   // 停运行要先过用户确认
        assertFalse(cron.isHighRisk(args("{\"action\":\"status\",\"id\":\"x\"}")));
        assertFalse(cron.isHighRisk(args("{\"action\":\"history\",\"id\":\"x\"}")));
        assertFalse(cron.execute(args("{\"action\":\"status\",\"id\":\"nope\"}")).ok);
        assertFalse(cron.execute(args("{\"action\":\"history\",\"id\":\"\"}")).ok);
    }

    /** status / history：状态、下一次触发、最近几次的结局和原因分类——和「自动化」窗口同一套说法；不带正文 */
    @Test public void statusAndHistoryUseTheSameWordsTheAutomationWindowUses() throws Exception {
        CronTool cron = tool();
        cron.execute(args("{\"action\":\"add\",\"title\":\"日报\",\"prompt\":\"汇总今日进展正文\",\"intervalMinutes\":30}"));
        String id = cron.jobs().snapshot().get(0).id;
        ToolResult status = cron.execute(args("{\"action\":\"status\",\"id\":\"" + id + "\"}"));
        assertTrue(status.output, status.ok);
        assertTrue(status.output, status.output.contains("状态：停用"));
        assertTrue(status.output, status.output.contains("下一次触发：—（已停用）"));
        assertTrue(status.output, status.output.contains("当前运行：没有在跑的运行"));
        assertTrue(status.output, status.output.contains("「日报」"));
        assertTrue(cron.execute(args("{\"action\":\"history\",\"id\":\"" + id + "\"}")).output.contains("还没有运行记录"));
        // 账本里有了一次手动运行，没跑完
        cron.jobs().setEnabled(id, true, "model");
        String manual = cron.jobs().claimManual(id, 1_700_000_000_000L, "model").activeRunId;
        assertTrue(cron.jobs().onRunFinished(manual, cron.jobs().ownerEpoch(), "failed", "execution_failed",
                "这一轮没有完成（round_limit）", null, 1_700_000_100_000L));
        ToolResult history = cron.execute(args("{\"action\":\"history\",\"id\":\"" + id + "\"}"));
        assertTrue(history.output, history.ok);
        assertTrue(history.output, history.output.contains("手动 · 失败（执行失败）：这一轮没有完成（round_limit）"));
        assertFalse(history.output, history.output.contains("汇总今日进展正文"));     // 运行记录不带提示词正文
        ToolResult after = cron.execute(args("{\"action\":\"status\",\"id\":\"" + id + "\"}"));
        assertTrue(after.output, after.output.contains("状态：已暂停 · 上次运行未完成，需人工处理"));
        assertTrue(after.output, after.output.contains("最近运行记录 1 条"));
    }

    /** cancel 经宿主给的调度器入口：带着任务 id 和原因过去；停的是当前这一次运行，计划任务本身不动 */
    @Test public void cancelGoesThroughTheSchedulerControlAndLeavesTheDefinitionAlone() throws Exception {
        CronTool cron = tool();
        cron.execute(args("{\"action\":\"add\",\"title\":\"日报\",\"prompt\":\"汇总今日进展\",\"intervalMinutes\":30}"));
        String id = cron.jobs().snapshot().get(0).id;
        java.util.List<String> asked = new ArrayList<String>();
        CronTool controlled = new CronTool(cron.jobs(), (jobId, reason) -> {
            asked.add(jobId + "|" + reason);
            return null;                                              // 这项任务当前没有在跑的运行
        });
        ToolResult none = controlled.execute(args("{\"action\":\"cancel\",\"id\":\"" + id + "\"}"));
        assertTrue(none.output, none.ok);
        assertTrue(none.output, none.output.contains("没有在跑的运行"));
        assertEquals(java.util.Arrays.asList(id + "|模型经 Cron 工具请求停止（用户已确认）"), asked);
        assertEquals(1, cron.jobs().snapshot().size());
        CronTool failing = new CronTool(cron.jobs(), (jobId, reason) -> { throw new IllegalStateException("scheduler_unavailable: 还没装配"); });
        ToolResult refused = failing.execute(args("{\"action\":\"cancel\",\"id\":\"" + id + "\"}"));
        assertFalse(refused.ok);
        assertTrue(refused.output, refused.output.contains("scheduler_unavailable"));
        assertFalse(controlled.execute(args("{\"action\":\"cancel\",\"id\":\"nope\"}")).ok);
        assertEquals(1, asked.size());                               // 没这项任务：没去问调度器
    }
}
