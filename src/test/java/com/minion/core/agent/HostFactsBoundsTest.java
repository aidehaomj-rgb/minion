package com.minion.core.agent;

import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.llm.Message;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;

/**
 * P2-7 回归（2026-12-22 审查返工）体量那一半：宿主事实块 {@code <minion_host_facts>} 不能因为水位淘汰而回灌，也不能没有上限。
 * 路径是账本 → {@code RecoverySupport.buildHostFacts / injectHostFacts}：恢复决策引擎写进来的可汇报事件 + 已汇报水位。
 */
public class HostFactsBoundsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private ActionLedger ledger(String name) throws Exception {
        return new ActionLedger(tmp.newFolder(name).toPath(), "sess-" + name, true, null);
    }

    private static Map<String, String> attrs(String... pairs) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (int i = 0; i < pairs.length; i += 2) out.put(pairs[i], pairs[i + 1]);
        return out;
    }

    private static int countOf(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    /** 注入之后的事实块本体（请求里只有这一块控制文本） */
    private static String blockIn(List<Message> request) {
        assertEquals("请求里注入了事实块", 1, request.size());
        String content = request.get(0).content;
        int b = content.indexOf(RecoverySupport.HOST_FACTS_BEGIN);
        int e = content.indexOf(RecoverySupport.HOST_FACTS_END);
        assertTrue(b >= 0 && e > b);
        return content.substring(b, e + RecoverySupport.HOST_FACTS_END.length());
    }

    /** 恢复决策引擎那一类可汇报事件：每个 actionId 一个组 */
    private static String reportable(ActionLedger ledger, String actionId, ActionStatus status, String group) throws Exception {
        ActionEvent ev = ledger.appendTransition(actionId, status, status == ActionStatus.VERIFIED ? "TKT-" + actionId : null,
                status == ActionStatus.VERIFIED ? "digest" : null, "事实 " + actionId,
                attrs("reportGroup", group, "reasonCode", "R"), true);
        assertNotNull(ev);
        return ev.getAttributes().get("reportGroup");
    }

    /** 直接往账本里落一条带进程句柄的可汇报事件（{@code appendTransition} 给新动作记的事件不带句柄） */
    private static void reportableWithHandles(ActionLedger ledger, String sid, String actionId, ActionStatus status,
                                              String group, String summary, String target, String handles) throws Exception {
        ActionEvent ev = ActionEvent.builder(actionId)
                .eventId(UUID.randomUUID().toString())
                .taskRevision(1L).sessionId(sid).toolName("Bash").target(target)
                .idempotent(false).status(status).grantRef("grant").summary(summary)
                .processHandle(handles)
                .attributes(attrs("reportGroup", group, "reportable", "true", "reasonCode", "R"))
                .build();
        assertNotNull(ev);
        ledger.store().append(ev);
    }

    // ==================== b. 水位淘汰之后旧组不回灌 ====================

    @Test public void bGroupsEvictedFromTheReportedWatermarkAreNotInjectedAgain() throws Exception {
        ActionLedger ledger = ledger("evicted");
        String sid = "sess-evicted";
        // 一个动作两段历史：先是未知（旧组），后来核实（新组）
        reportable(ledger, "act-history", ActionStatus.UNKNOWN, "batch-old");
        reportable(ledger, "act-history", ActionStatus.VERIFIED, "rec-new");
        for (int i = 1; i <= 300; i++)
            reportable(ledger, "act-" + i, i % 5 == 0 ? ActionStatus.VERIFIED : ActionStatus.UNKNOWN, "batch-" + i);

        // 真实节奏：每一轮请求把当时未汇报的组拼进去、发出后记水位
        for (int round = 0; round < 4; round++) {
            List<Message> request = new ArrayList<Message>();
            RecoverySupport.injectHostFacts(ledger, sid, request, 1L, "grant", true, true);
            if (round == 0) {
                String block = blockIn(request);
                assertTrue("第一轮就不爆量（实际 " + block.length() + " 字符）", block.length() <= RecoverySupport.MAX_HOST_FACTS_CHARS);
                int items = countOf(block, "- actionId=");
                assertTrue("条数有硬上限（实际 " + items + "）: " + block, items >= 1 && items <= RecoverySupport.MAX_HOST_FACTS_ITEMS);
                assertTrue("最新的未知副作用项保留: " + block, block.contains("actionId=act-299 ") && block.contains("actionId=act-276 "));
                assertFalse("超出上限的较早未知项不列: " + block, block.contains("actionId=act-274 "));
                assertTrue("水位留不下这么多组，最早的被淘汰（实际 " + ledger.readReportedGroups().size() + "）",
                        ledger.readReportedGroups().size() <= 256);
                assertFalse(ledger.readReportedGroups().contains("batch-old"));
                assertEquals("被淘汰的条目记进覆盖线", 302L, ledger.reportedCoverageFloor());
            } else {
                assertTrue("第 " + (round + 1) + " 轮：淘汰掉的旧组不回灌", request.isEmpty());
            }
        }
        assertEquals("全部汇报过之后不再注入", "", RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true).text);
        // 重启（新建账本实例）之后一样：被淘汰的旧组不会因为水位里没有它了就整批回灌
        ActionLedger restarted = new ActionLedger(ledger.filePath(), sid);
        assertEquals("", RecoverySupport.buildHostFacts(restarted, sid, 1L, "grant", true).text);
        assertEquals("没有未汇报的组，水位不再被重复写大", 0, RecoverySupport.buildHostFacts(restarted, sid, 1L, "grant", true).groupIds.size());
    }

    @Test public void dAnEventSupersededByANewerStateDoesNotResurfaceThroughItsOldGroup() throws Exception {
        ActionLedger ledger = ledger("superseded");
        String sid = "sess-superseded";
        reportable(ledger, "act-s", ActionStatus.UNKNOWN, "batch-old");
        String newest = reportable(ledger, "act-s", ActionStatus.VERIFIED, "rec-new");
        String block = RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true).text;
        assertEquals("按最新态展示一次（已确认）: " + block, 1, countOf(block, "actionId=act-s"));
        assertTrue(block, block.contains("ticketId="));

        // 最新状态所在的组汇报过了；旧组已经不在水位里（被淘汰）
        ledger.markGroupsReported(Arrays.asList(newest));
        assertFalse(ledger.readReportedGroups().contains("batch-old"));
        assertEquals("旧事件已被新状态覆盖，不能再把同一个动作拉回来重报",
                "", RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true).text);
    }

    // ==================== c. 一下子涌进来大量未汇报的组 ====================

    @Test public void cAFloodOfUnreportedGroupsIsBoundedAndKeepsTheNewestUnresolvedItems() throws Exception {
        ActionLedger ledger = ledger("flood");
        String sid = "sess-flood";
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 600; i++) longText.append('长');
        // 300 个未汇报的动作：前 270 个是已核实的旧完成项，最后 30 个是结果未知、要人工核对的
        for (int i = 1; i <= 300; i++)
            reportable(ledger, i <= 270 ? "done-" + i : "pending-" + i,
                    i <= 270 ? ActionStatus.VERIFIED : ActionStatus.UNKNOWN, "batch-" + i);
        ActionEvent longOne = ledger.appendTransition("done-1", ActionStatus.VERIFIED, null, null, longText.toString(), null, true);
        assertNotNull(longOne);

        String block = RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true).text;
        int items = countOf(block, "- actionId=");
        assertTrue("条数有硬上限（实际 " + items + "）: " + block, items >= 1 && items <= RecoverySupport.MAX_HOST_FACTS_ITEMS);
        assertTrue("总字符有硬上限（实际 " + block.length() + "）", block.length() <= RecoverySupport.MAX_HOST_FACTS_CHARS);
        for (int i = 281; i <= 300; i++)
            assertTrue("最新的未知副作用项要保留: pending-" + i + "\n" + block, block.contains("actionId=pending-" + i + " "));
        assertFalse("超出上限的较早未知项不列: " + block, block.contains("actionId=pending-280 ") || block.contains("actionId=pending-271 "));
        for (int i = 261; i <= 270; i++)
            assertTrue("最新的已完成项保留一部分: done-" + i + "\n" + block, block.contains("actionId=done-" + i + " "));
        assertFalse("最早的旧完成项不整批重灌", block.contains("actionId=done-260 ") || block.contains("actionId=done-2 "));
        assertTrue("要如实说明还有没列出来的: " + block, block.contains("另有") && block.contains("未列出"));
        assertTrue("一条摘要再长也不能撑爆事实块", block.length() <= RecoverySupport.MAX_HOST_FACTS_CHARS);
    }

    // ==================== e. 淘汰之后又涌进来新的一批 ====================

    @Test public void eAfterEvictionNewUnresolvedItemsAreKeptAndOldOnesDoNotReturn() throws Exception {
        ActionLedger ledger = ledger("after-eviction");
        String sid = "sess-after-eviction";
        // 历史：300 个动作都汇报过一轮，最早的几十个组已被水位淘汰
        for (int i = 1; i <= 300; i++)
            reportable(ledger, "old-" + i, ActionStatus.VERIFIED, "batch-old-" + i);
        RecoverySupport.HostFacts first = RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true);
        assertEquals(300, first.groupIds.size());
        assertEquals("组装时会话里已有 300 个事件", 300, first.coveredEventCount);
        ledger.markGroupsReported(first.groupIds, first.coveredEventCount);
        assertTrue("水位留不下这么多组（实际 " + ledger.readReportedGroups().size() + "）", ledger.readReportedGroups().size() <= 256);
        assertFalse(ledger.readReportedGroups().contains("batch-old-1"));
        assertEquals("被淘汰的条目记进覆盖线", 300L, ledger.reportedCoverageFloor());
        assertEquals("", RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true).text);

        // 之后又涌进来一大批没汇报的：40 个没确认（一半结果未知、一半还没派发），100 个已确认
        for (int i = 1; i <= 140; i++) {
            boolean unresolved = i <= 40;
            ActionEvent ev = ledger.appendTransition(unresolved ? "new-" + i : "new-done-" + i,
                    unresolved ? (i % 2 == 0 ? ActionStatus.UNKNOWN : ActionStatus.NOT_SENT) : ActionStatus.VERIFIED,
                    null, null, "事实 " + i, attrs("reportGroup", "batch-new-" + i, "reasonCode", "R"), true);
            assertNotNull(ev);
        }

        RecoverySupport.HostFacts second = RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true);
        String block = second.text;
        assertTrue("总字符有硬上限（实际 " + block.length() + "）", block.length() <= RecoverySupport.MAX_HOST_FACTS_CHARS);
        int items = countOf(block, "- actionId=");
        assertTrue("条数有硬上限（实际 " + items + "）: " + block, items >= 1 && items <= RecoverySupport.MAX_HOST_FACTS_ITEMS);
        for (int i = 21; i <= 40; i++)
            assertTrue("最新的未完成 / 未知副作用项要保留: new-" + i + "\n" + block, block.contains("actionId=new-" + i + " "));
        assertFalse("超出上限的较早未确认项不列: " + block, block.contains("actionId=new-20 ") || block.contains("actionId=new-1 "));
        for (int i = 131; i <= 140; i++)
            assertTrue("最新的已确认项保留一部分: new-done-" + i + "\n" + block, block.contains("actionId=new-done-" + i + " "));
        assertFalse("被淘汰的老组不回来: " + block, block.contains("actionId=old-"));
        assertEquals("这一轮的组只有新来的，不含被淘汰的老组", 140, second.groupIds.size());
        assertEquals(440, second.coveredEventCount);

        ledger.markGroupsReported(second.groupIds, second.coveredEventCount);
        ActionLedger restarted = new ActionLedger(ledger.filePath(), sid);
        assertEquals("重启之后：新来的汇报过了，老的还在覆盖线之下",
                "", RecoverySupport.buildHostFacts(restarted, sid, 1L, "grant", true).text);
    }

    // ==================== 字符上限：条数没到，字符先到 ====================

    @Test public void fEscapeHeavyLinesAreCutByTheCharacterCapBeforeTheItemCount() throws Exception {
        ActionLedger ledger = ledger("spiky");
        String sid = "sess-spiky";
        char[] amps = new char[600];
        Arrays.fill(amps, '&');
        String spiky = new String(amps);
        // 60 个未知副作用动作：目标、摘要全是转义之后翻五倍的字符
        for (int i = 1; i <= 60; i++)
            reportableWithHandles(ledger, sid, "spiky-" + i, ActionStatus.UNKNOWN, "batch-" + i,
                    "事实 " + spiky, "目标 " + spiky, "");

        String block = RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true).text;
        assertTrue("总字符有硬上限（实际 " + block.length() + "）", block.length() <= RecoverySupport.MAX_HOST_FACTS_CHARS);
        assertTrue("最新的一条保留: " + block, block.contains("actionId=spiky-60 "));
        int items = countOf(block, "- actionId=");
        assertTrue("字符上限先到，装不下条数上限那么多（实际 " + items + "）: " + block,
                items >= 1 && items < RecoverySupport.MAX_HOST_FACTS_UNKNOWN_ITEMS);
        assertTrue("装不下的如实说明: " + block, block.contains("另有") && block.contains("未列出"));
        assertTrue("结束标签还在", block.endsWith(RecoverySupport.HOST_FACTS_END));
    }

    @Test public void gRunningProcessHandlesAreBoundedTooAndTheNewestOnesSurvive() throws Exception {
        ActionLedger ledger = ledger("handles");
        String sid = "sess-handles";
        // 60 个未知副作用动作，每个挂着 5 个互不相同的进程句柄：一共 300 个，不设上限能撑到几万字符
        for (int i = 1; i <= 60; i++) {
            StringBuilder handles = new StringBuilder();
            for (int k = 0; k < 5; k++) {
                if (k > 0) handles.append(" | ");
                handles.append("jobId=job-").append(i).append('-').append(k)
                        .append(" pid/runId=run-").append(i).append('-').append(k).append(" status=running");
            }
            reportableWithHandles(ledger, sid, "run-" + i, ActionStatus.UNKNOWN, "batch-" + i,
                    "事实 " + i, "目标 " + i, handles.toString());
        }

        String block = RecoverySupport.buildHostFacts(ledger, sid, 1L, "grant", true).text;
        assertTrue("总字符有硬上限（实际 " + block.length() + "）", block.length() <= RecoverySupport.MAX_HOST_FACTS_CHARS);
        int handleLines = countOf(block, "\n- jobId=");
        assertTrue("句柄有上限（实际 " + handleLines + "）: " + block, handleLines >= 1 && handleLines < 300);
        assertTrue("留下的是最新的: " + block, block.contains("\n- jobId=job-60-0 pid/runId=run-60-0 status=running"));
        assertTrue(block.contains("个句柄未列出"));
        for (int i = 41; i <= 60; i++)
            assertTrue("句柄挤不掉最新的未知副作用项: run-" + i + "\n" + block, block.contains("actionId=run-" + i + " "));
    }
}
