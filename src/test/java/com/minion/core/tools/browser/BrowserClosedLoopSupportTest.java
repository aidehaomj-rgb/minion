package com.minion.core.tools.browser;

import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import org.junit.Test;

import static org.junit.Assert.*;

/** B1 纯逻辑单测：三态分类、E0 事件映射、跨页签/观察绑定、重观察候选判定与密码脱敏（不启动 Chrome）。 */
public class BrowserClosedLoopSupportTest {

    @Test public void closedLoopWriteSetMatchesExistingActionsWithoutNewActionNames() {
        for (String a : new String[]{"click", "type", "select", "select_option", "check", "uncheck", "clear"}) {
            assertTrue(a, BrowserClosedLoopSupport.isClosedLoopWriteAction(a));
        }
        for (String a : new String[]{"status", "ax_snapshot", "help", "extract_content", "reobserve", "download_wait"}) {
            assertFalse(a, BrowserClosedLoopSupport.isClosedLoopWriteAction(a));
        }
        assertFalse(BrowserActionTool.readOnlyAction("click"));
        assertTrue(BrowserActionTool.readOnlyAction("help"));
    }

    @Test public void crossTabAndObservationEpochChecksAreFailClosed() {
        assertNull(BrowserClosedLoopSupport.crossTabProblem("", "T2"));
        assertNull(BrowserClosedLoopSupport.crossTabProblem("T1", "T1"));
        String problem = BrowserClosedLoopSupport.crossTabProblem("T1", "T2");
        assertNotNull(problem);
        assertTrue(problem, problem.contains("跨页签保护") && problem.contains("未发出动作"));

        assertNull(BrowserClosedLoopSupport.staleEpochProblem(0, 10));
        assertNull(BrowserClosedLoopSupport.staleEpochProblem(7, 7));
        assertNotNull(BrowserClosedLoopSupport.staleEpochProblem(7, 8));
    }

    @Test public void reobserveDecisionRejectsAmbiguousDisabledFrameOrSiteMismatch() {
        assertFalse(BrowserClosedLoopSupport.decideReobserve(0, false, true, true).allowed);
        assertFalse(BrowserClosedLoopSupport.decideReobserve(2, false, true, true).allowed);
        assertFalse(BrowserClosedLoopSupport.decideReobserve(1, true, true, true).allowed);
        assertFalse(BrowserClosedLoopSupport.decideReobserve(1, false, false, true).allowed);
        assertFalse(BrowserClosedLoopSupport.decideReobserve(1, false, true, false).allowed);
        BrowserClosedLoopSupport.ReobserveDecision ok = BrowserClosedLoopSupport.decideReobserve(1, false, true, true);
        assertTrue(ok.allowed);
        assertEquals(1, ok.candidateCount);
    }

    @Test public void outcomeMapsThreeStatesToE0AndExtractsTicket() {
        BrowserClosedLoopSupport.Outcome notSent = BrowserClosedLoopSupport.Outcome.notSent("门禁拒绝");
        assertEquals("not_sent", notSent.readback);
        assertEquals(ActionStatus.NOT_SENT, notSent.status);

        BrowserClosedLoopSupport.Outcome verified = BrowserClosedLoopSupport.Outcome.verified("已办结 回执号：TKT-20261222-9876", "TKT-20261222-9876");
        ActionEvent event = verified.toActionEvent("act-1", 42L, "s-1", "BrowserAction", "#submit", false,
                "T-1", "f2", 99L);
        assertEquals(ActionStatus.VERIFIED, event.getStatus());
        assertEquals("act-1", event.getActionId());
        assertEquals(42L, event.getTaskRevision());
        assertEquals("TKT-20261222-9876", event.getTicketId());
        assertEquals("T-1", event.getAttributes().get("targetId"));
        assertEquals("f2", event.getAttributes().get("frame"));
        assertEquals("verified", event.getAttributes().get("readback"));
        assertEquals("TKT-20261222-9876", BrowserClosedLoopSupport.extractTicket("办理成功，回执号：TKT-20261222-9876，请保存"));

        BrowserClosedLoopSupport.Outcome uncertain = BrowserClosedLoopSupport.Outcome.uncertain(ActionStatus.UNKNOWN, "超时");
        assertEquals("uncertain", uncertain.readback);
        assertEquals(ActionStatus.UNKNOWN, uncertain.status);
    }

    @Test public void passwordReadbackNeverLeaksPlaintextInSummaryOrEvent() {
        String secret = "SuperSecret-P@ssw0rd!";
        BrowserClosedLoopSupport.Outcome ok = BrowserClosedLoopSupport.passwordReadbackOutcome(true, true);
        assertEquals(ActionStatus.VERIFIED, ok.status);
        ActionEvent ev = ok.toActionEvent(null, 0, "s", "BrowserAction", "#pwd", false, "T", "", 1);
        assertFalse(ev.getSummary().contains(secret));
        assertFalse(ev.toString().contains(secret));
        for (String v : ev.getAttributes().values()) assertFalse(v.contains(secret));

        BrowserClosedLoopSupport.Outcome mismatch = BrowserClosedLoopSupport.passwordReadbackOutcome(false, true);
        assertEquals(ActionStatus.UNKNOWN, mismatch.status);
        assertEquals("uncertain", mismatch.readback);
        assertFalse(mismatch.summary.contains(secret));
    }

    @Test public void valueMatchesHandlesReplaceAppendAndContentEditable() {
        assertTrue(BrowserClosedLoopSupport.valueMatches(false, false, "abc", "abc"));
        assertFalse(BrowserClosedLoopSupport.valueMatches(false, false, "abc", " abc "));
        assertTrue(BrowserClosedLoopSupport.valueMatches(false, true, "abc", " abc\n"));
        assertTrue(BrowserClosedLoopSupport.valueMatches(true, false, "bc", "xbc"));
        assertFalse(BrowserClosedLoopSupport.valueMatches(true, false, "bc", "bcd"));
    }

    @Test public void dangerousTwentyOneSuffixGuardRemainsIntact() {
        String[] dangerous = {"a.exe", "a.msi", "a.bat", "a.cmd", "a.com", "a.scr", "a.ps1", "a.vbs", "a.vbe", "a.jse",
                "a.wsf", "a.wsh", "a.js", "a.jar", "a.dll", "a.lnk", "a.reg", "a.hta", "a.gadget", "a.application", "a.appref-ms"};
        assertEquals(21, dangerous.length);
        for (String name : dangerous) assertTrue(name, BrowserDownloadGuard.dangerous(name));
        assertFalse(BrowserDownloadGuard.dangerous("report.csv"));
        assertFalse(BrowserDownloadGuard.dangerous("data.xlsx"));
    }
}
