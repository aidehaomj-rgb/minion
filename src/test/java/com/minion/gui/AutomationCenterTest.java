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
}
