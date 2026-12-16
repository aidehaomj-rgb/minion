package com.minion.gui;

import com.minion.core.agent.AutomationGrants;
import com.minion.core.agent.LocalJobs;
import javafx.util.StringConverter;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * W14「自动化」窗口里不碰界面也能验的部分：项目下拉显示名、触发方式的名称映射、Cron 预览、
 * 带扩展授权的启用确认文案、编辑时授权有没有变（变了才需要再确认一次）。
 * 真正的窗口（编辑框、确认卡收起 / 回来）归内网实机验收。
 */
public class AutomationCenterTest {

    @Test public void theDefaultWorkspaceIsShownByItsDisplayNameButKeepsItsInternalName() {
        StringConverter<String> names = AutomationCenter.projectNames();
        assertEquals("默认项目", names.toString("default"));
        assertEquals("oa-portal", names.toString("oa-portal"));
        assertEquals("", names.toString(null));
        assertNull("下拉不能手输：没有从文字反查内部名这一说", names.fromString("默认项目"));
        assertEquals("default", com.minion.gui.session.ProjectPicker.exact(
                Arrays.asList("default", "oa-portal"), "默认项目"));
    }

    @Test public void triggerKindsMapBothWays() {
        assertEquals(0, AutomationCenter.kindIndex("timer"));
        assertEquals(1, AutomationCenter.kindIndex("file"));
        assertEquals(2, AutomationCenter.kindIndex("cron"));
        assertEquals("timer", AutomationCenter.kindOf(0));
        assertEquals("file", AutomationCenter.kindOf(1));
        assertEquals("cron", AutomationCenter.kindOf(2));
    }

    @Test public void scheduleLineTellsCronWatchDepthAndIntervalApart() {
        LocalJobs.Job job = new LocalJobs.Job();
        assertEquals("每 60 分钟", AutomationCenter.schedule(job));
        job.kind = "cron"; job.cron = "0 9 * * 1-5";
        assertEquals("Cron 0 9 * * 1-5", AutomationCenter.schedule(job));
        job.kind = "file"; job.watchDir = "src"; job.watchDepth = 1;
        assertEquals("目录变化 · src", AutomationCenter.schedule(job));
        job.watchDepth = 3;
        assertEquals("目录变化 · src（往下 3 层）", AutomationCenter.schedule(job));
    }

    @Test public void cronPreviewShowsTheNextFireOrWhatIsWrong() {
        assertTrue(AutomationCenter.cronPreview("").contains("下一次触发时间"));
        assertTrue(AutomationCenter.cronPreview("   ").contains("下一次触发时间"));
        assertTrue(AutomationCenter.cronPreview("0 9 * * 1-5"), AutomationCenter.cronPreview("0 9 * * 1-5").startsWith("下一次："));
        assertTrue(AutomationCenter.cronPreview("9 * * *").contains("5 个字段"));
        assertTrue(AutomationCenter.cronPreview("0 0 30 2 *").contains("等不到触发日期"));
    }

    @Test public void enablingAJobWithGrantsSaysExactlyWhatWillNotBeConfirmedAnyMore() {
        LocalJobs.Job job = new LocalJobs.Job();
        assertEquals("没有扩展授权的：原文案不变", "将使用所选对话当前模型和指定只读工具执行，不会立即补跑。", AutomationCenter.enableMessage(job));
        job.grants = new ArrayList<String>(Arrays.asList(AutomationGrants.DATABASE, AutomationGrants.DELIVER));
        job.deliverDir = "reports";
        String message = AutomationCenter.enableMessage(job);
        assertTrue(message, message.startsWith("将使用所选对话当前模型和指定只读工具执行，不会立即补跑。"));
        assertTrue(message, message.contains("只读数据库查询"));
        assertTrue(message, message.contains("写交付目录里的文档"));
        assertTrue(message, message.contains("交付目录：reports"));
        assertFalse(message, message.contains("内网站点检索"));
    }

    @Test public void editingSomethingElseDoesNotAskForTheGrantsAgainButChangingThemDoes() {
        LocalJobs.Job stored = new LocalJobs.Job();
        stored.grants = new ArrayList<String>(Collections.singletonList(AutomationGrants.DELIVER));
        stored.deliverDir = "reports";
        LocalJobs.Job same = new LocalJobs.Job();
        same.grants = new ArrayList<String>(Collections.singletonList(AutomationGrants.DELIVER));
        same.deliverDir = " reports "; same.prompt = "改了提示词";
        assertTrue(AutomationCenter.sameGrants(stored, same));
        LocalJobs.Job widened = new LocalJobs.Job();
        widened.grants = new ArrayList<String>(Arrays.asList(AutomationGrants.DELIVER, AutomationGrants.DATABASE));
        widened.deliverDir = "reports";
        assertFalse("多授了一类：要重新确认", AutomationCenter.sameGrants(stored, widened));
        LocalJobs.Job moved = new LocalJobs.Job();
        moved.grants = new ArrayList<String>(Collections.singletonList(AutomationGrants.DELIVER));
        moved.deliverDir = "elsewhere";
        assertFalse("换了交付目录：要重新确认", AutomationCenter.sameGrants(stored, moved));
        LocalJobs.Job plain = new LocalJobs.Job();
        LocalJobs.Job plainToo = new LocalJobs.Job();
        assertTrue(AutomationCenter.sameGrants(plain, plainToo));
    }

    @org.junit.Rule public org.junit.rules.TemporaryFolder tmp = new org.junit.rules.TemporaryFolder();

    private static final class Manager extends com.minion.gui.session.SessionManager {
        Manager(com.minion.core.config.Config config, java.nio.file.Path jar,
                com.minion.core.config.WorkspaceManager ws, com.minion.core.config.ModelManager models) {
            super(new com.minion.core.tools.confirm.ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.REJECT; }
            }, config, jar, ws, models, new ArrayList<com.minion.core.skills.Skill>(), null, null);
        }
        @Override public com.minion.core.llm.LlmClient newLlm(com.minion.core.config.ModelConfig mc) {
            return new com.minion.core.llm.FakeLlmClient();
        }
    }

    private com.minion.core.config.WorkspaceManager workspaces(java.nio.file.Path jar, java.nio.file.Path project) {
        com.minion.core.config.WorkspaceManager ws = com.minion.core.config.WorkspaceManager.load(jar);
        assertTrue(ws.update("default", project.toString(), null, null));      // 项目放临时目录，不落在仓库里
        return ws;
    }

    /** 2026-12-10 审计 P1 #28：「自动化」窗口里选的是重启后还没打开过的历史对话时，以前没有门可问（传的是 null），
     *  确认卡根本不出，窗口上只有一句“扩展授权没有确认，任务未保存”。 */
    @Test public void grantsForAConversationThatWasNeverLoadedGoThroughItsOwnSessionGate() throws Exception {
        java.nio.file.Path jar = tmp.newFolder("grant-gate").toPath();
        java.nio.file.Path project = tmp.newFolder("project").toPath();
        com.minion.core.config.ModelManager models = com.minion.core.config.ModelManager.load(jar);
        String id;
        Manager first = new Manager(com.minion.core.config.Config.load(jar), jar, workspaces(jar, project), models);
        try { id = first.createSession("历史对话").id; } finally { first.shutdown(); }

        Manager second = new Manager(com.minion.core.config.Config.load(jar), jar, workspaces(jar, project), models);
        try {
            com.minion.gui.session.SessionHandle unloaded = second.findSession(id);
            assertNotNull(unloaded);
            assertNull("还没装载过的对话：没有 AgentLoop", unloaded.loop);
            com.minion.core.tools.confirm.ConfirmGate gate = AutomationCenter.gateFor(second, unloaded);
            assertNotNull("没装载过的对话用它自己的会话门", gate);
            assertSame("就是装载时会用到的那一扇", second.gateFor(unloaded), gate);
            assertNull("没有对话就没有门", AutomationCenter.gateFor(second, null));

            com.minion.gui.session.SessionHandle loaded = second.createSession("新对话");
            second.activateSession(loaded);
            assertNotNull(loaded.loop);
            assertSame("装载过的对话：用它循环里那扇", loaded.loop.confirmGate(), AutomationCenter.gateFor(second, loaded));
        } finally { second.shutdown(); }
    }

    // ---------- WP14：详情里的下一次触发 / 当前运行 / 最近运行 ----------

    @Test public void theNextFireLineReadsTheScheduledMomentAndSaysWhenThereIsNone() {
        LocalJobs.Job job = new LocalJobs.Job();job.enabled = true;
        assertTrue(AutomationCenter.nextFire(job), AutomationCenter.nextFire(job).contains("尚未排定"));
        long at = java.time.ZonedDateTime.of(2026, 12, 15, 9, 0, 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        job.nextFireAt = at;
        assertEquals("2026-12-15 09:00:00", AutomationCenter.nextFire(job));
        job.nextFireAt = -1;
        assertTrue(AutomationCenter.nextFire(job), AutomationCenter.nextFire(job).contains("等不到下一次"));
        job.enabled = false;
        assertTrue(AutomationCenter.nextFire(job), AutomationCenter.nextFire(job).contains("已停用"));
        job.kind = "file";
        assertTrue(AutomationCenter.nextFire(job), AutomationCenter.nextFire(job).contains("目录文件变化"));
    }

    @Test public void theCurrentRunLineNamesTheAttemptAndWhyItIsWaiting() {
        LocalJobs.Job job = new LocalJobs.Job();
        assertEquals("没有在跑的运行", AutomationCenter.currentRun(job));
        com.minion.core.agent.AutomationRun waiting = new com.minion.core.agent.AutomationRun();
        waiting.runId = "r1";waiting.trigger = com.minion.core.agent.AutomationRun.SCHEDULE;waiting.attempt = 2;
        waiting.dispatchState = com.minion.core.agent.AutomationRun.RETRY_WAIT;
        waiting.failureKind = com.minion.core.agent.AutomationRun.TRANSIENT_DISPATCH;waiting.errorSummary = "没有可加载的宿主";
        job.runs = new ArrayList<>(Collections.singletonList(waiting));job.activeRunId = "r1";job.status = "retry_wait";job.enabled = true;
        assertEquals("定时 · 第 2 次 · 等待重试（没能派发）：没有可加载的宿主", AutomationCenter.currentRun(job));
        assertEquals("等待重试", AutomationCenter.status(job));
        job.enabled = false;
        assertEquals("等待重试（后续已暂停）", AutomationCenter.status(job));
        job.activeRunId = "already-finished";                   // 标记指着的那条运行已经不在记录里：照实说没有在跑的
        assertEquals("没有在跑的运行", AutomationCenter.currentRun(job));
    }

    @Test public void recentRunsAreListedNewestFirstWithOutcomeCategorySummaryAndReferenceOnly() {
        long first = java.time.ZonedDateTime.of(2026, 12, 14, 9, 0, 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        LocalJobs.Job job = new LocalJobs.Job();job.runs = new ArrayList<>();
        com.minion.core.agent.AutomationRun done = new com.minion.core.agent.AutomationRun();
        done.runId = "done";done.trigger = com.minion.core.agent.AutomationRun.SCHEDULE;done.attempt = 1;
        done.dispatchState = com.minion.core.agent.AutomationRun.COMPLETED;done.finishedAt = first;done.resultRef = "completed/reviewer_completed";
        com.minion.core.agent.AutomationRun failed = new com.minion.core.agent.AutomationRun();
        failed.runId = "failed";failed.trigger = com.minion.core.agent.AutomationRun.MANUAL;failed.attempt = 5;
        failed.dispatchState = com.minion.core.agent.AutomationRun.FAILED;failed.failureKind = com.minion.core.agent.AutomationRun.TRANSIENT_DISPATCH;
        failed.finishedAt = first + 60_000L;failed.errorSummary = "连续 5 次没能派发：会话一时加载不出来";
        job.runs.add(done);job.runs.add(failed);                                    // 账本里新的在后
        String[] lines = AutomationCenter.historyText(job, 5).split("\n");
        assertEquals(2, lines.length);
        assertEquals("  2026-12-14 09:01:00  手动 · 第 5 次 · 失败（没能派发）：连续 5 次没能派发：会话一时加载不出来", lines[0]);
        assertEquals("  2026-12-14 09:00:00  定时 · 完成  [completed/reviewer_completed]", lines[1]);   // 第一次尝试不特别标
        assertEquals("只列这么多条", 1, AutomationCenter.historyText(job, 1).split("\n").length);
        assertEquals("还没有记录", "", AutomationCenter.historyText(new LocalJobs.Job(), 5));
    }

    /** 内网浏览器方案 BR18：编辑框里要说清浏览器授权是放开浏览器工具的开关、无人值守做不到的按失败记（这段文字不出界面也能核） */
    @Test public void theEditorExplainsWhatABrowserGrantMeans() {
        String note = AutomationCenter.BROWSER_NOTE;
        assertTrue(note, note.contains("浏览器只读 / 操作") && note.contains("BrowserAction"));
        assertTrue("说清做不到的按失败记、会提示", note.contains("按失败记") && note.contains("提示你"));
        assertTrue("说清不替用户登录、不自己点危险按钮", note.contains("不会替你登录") && note.contains("不会自己点"));
    }
}
