package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-25 对标优化 B 组 P0-4（工具侧）：审计记动作真正执行的那个页签当时的地址（不是调用结束后会话当前页面的），
 * 回执里带上实际落在的页签；关掉 actionAuditActualTargetUrl 就是 2.4.40 的行为。顺带守住 Schema 里补上的闭环参数真的在起作用。
 * 假浏览器开着两个页签（http://oa/one、http://hr/two），两个会话各绑一个；不连 Chrome。
 */
public class BrowserGroupBAuditTargetTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private GroupBRig rig;

    @After public void disconnect() throws Exception { if (rig != null) rig.close(); }

    private void twoSessions() throws Exception {
        rig = new GroupBRig(tmp, "P1", "http://oa/one", "P2", "http://hr/two");
        rig.manager.bindAudit(new BrowserAudit(tmp.getRoot().toPath().resolve("audit.jsonl")));
        assertTrue(rig.tool(new BrowserTabHandle()).execute(GroupBRig.json("action", "status")).ok);
        assertEquals("会话的当前页签是 P1", "P1", rig.session.currentTabId());
    }

    private JsonObject lastAuditLine() throws Exception {
        List<String> tail = rig.manager.boundAudit().tail(1);
        assertEquals(1, tail.size());
        return new JsonParser().parseString(tail.get(0)).getAsJsonObject();
    }

    /** 在 P2 上做的动作：审计记 P2 当时的地址（以前记的是 onTab 把会话切回 P1 之后的地址）；回执里带 targetId=P2 */
    @Test public void auditRecordsTheTabTheActionReallyRanOnAndTheReceiptNamesIt() throws Exception {
        twoSessions();
        BrowserTabHandle b = new BrowserTabHandle();
        ToolResult onOther = rig.tool(b).execute(GroupBRig.json("action", "snapshot", "selector", "#x", "targetId", "P2"));
        assertTrue(onOther.output, onOther.ok);
        JsonObject receipt = new JsonParser().parseString(onOther.output).getAsJsonObject();
        assertEquals("http://hr/two", receipt.get("url").getAsString());
        assertEquals("回执写明实际落在的页签", "P2", receipt.get("targetId").getAsString());
        assertEquals("会话的当前页签已经切回 P1", "P1", rig.session.currentTabId());
        JsonObject line = lastAuditLine();
        assertEquals("snapshot", line.get("action").getAsString());
        assertEquals("审计记的是动作真正执行的那个页签的源", "http://hr", line.get("origin").getAsString());
        // 换回 P1 上的动作记 P1；status 的回执也带 targetId
        assertTrue(rig.tool(new BrowserTabHandle()).execute(GroupBRig.json("action", "snapshot", "selector", "#x")).ok);
        assertEquals("http://oa", lastAuditLine().get("origin").getAsString());
        JsonObject status = new JsonParser().parseString(rig.tool(b).execute(GroupBRig.json("action", "status")).output).getAsJsonObject();
        assertEquals("P2", status.get("tab").getAsString());
        assertEquals("P2", status.get("targetId").getAsString());
        assertEquals("http://hr", lastAuditLine().get("origin").getAsString());
        // new_tab 记它去的那个地址
        rig.tool(b).execute(GroupBRig.json("action", "new_tab", "value", "http://hr/new", "switch", false));
        assertEquals("http://hr", lastAuditLine().get("origin").getAsString());
        // 动作回执不带图
        assertNull(onOther.images);
    }

    /** 关掉 actionAuditActualTargetUrl：审计和回执都是 2.4.40 的样子 */
    @Test public void withTheSwitchOffAuditAndReceiptsAreWhatTheyWere() throws Exception {
        twoSessions();
        rig.config.actionAuditActualTargetUrl = false;
        BrowserTabHandle b = new BrowserTabHandle();
        ToolResult onOther = rig.tool(b).execute(GroupBRig.json("action", "status", "targetId", "P2"));
        assertTrue(onOther.output, onOther.ok);
        JsonObject receipt = new JsonParser().parseString(onOther.output).getAsJsonObject();
        assertEquals("P2", receipt.get("tab").getAsString());
        assertFalse("2.4.40 的回执没有 targetId 这一项", receipt.has("targetId"));
        assertEquals("2.4.40 记的是调用结束后会话当前页面的地址", "http://oa", lastAuditLine().get("origin").getAsString());
    }

    /** Schema 里补声明的 expectTargetId / expectedObservationEpoch 真的把着关：对不上就不发（明确未执行） */
    @Test public void theClosedLoopGuardsRefuseATargetOrAnEpochThatDoesNotMatch() throws Exception {
        twoSessions();
        BrowserTabHandle b = new BrowserTabHandle();
        ToolResult wrongTab = rig.tool(b).execute(GroupBRig.json("action", "click", "selector", "#x", "expectedVersion", "pv-1",
                "receiptSelector", "#done", "expectTargetId", "P-OTHER", "targetId", "P2"));
        assertFalse(wrongTab.output, wrongTab.ok);
        assertTrue("写前拒绝，明确未发出", wrongTab.noSideEffect);
        assertTrue(wrongTab.output, wrongTab.output.contains("跨页签保护") && wrongTab.output.contains("绑定目标页签 P-OTHER") && wrongTab.output.contains("未发出动作"));
        ToolResult staleEpoch = rig.tool(b).execute(GroupBRig.json("action", "click", "selector", "#x", "expectedVersion", "pv-1",
                "receiptSelector", "#done", "expectedObservationEpoch", 999, "targetId", "P2"));
        assertFalse(staleEpoch.output, staleEpoch.ok);
        assertTrue(staleEpoch.noSideEffect);
        assertTrue(staleEpoch.output, staleEpoch.output.contains("观察标识已过期") && staleEpoch.output.contains("未发出动作"));
        assertEquals("两次都没发鼠标事件", 0, rig.fake.count("Input.dispatchMouseEvent"));
    }
}
