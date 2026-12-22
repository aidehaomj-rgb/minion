package com.minion.core.action;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class ActionEventJsonTest {

    @Test
    public void statusWireMappingAndUnknownFallback() {
        assertEquals("not_sent", ActionStatus.NOT_SENT.wire());
        assertEquals("observed", ActionStatus.OBSERVED.getWire());
        assertEquals("unknown", ActionStatus.UNKNOWN.wire());
        assertEquals("verified", ActionStatus.VERIFIED.wire());
        assertEquals(ActionStatus.NOT_SENT, ActionStatus.fromWire("not_sent"));
        assertEquals(ActionStatus.OBSERVED, ActionStatus.fromWire(" OBSERVED "));
        assertEquals(ActionStatus.VERIFIED, ActionStatus.fromWire("verified"));
        assertEquals(ActionStatus.UNKNOWN, ActionStatus.fromWire((String) null));
        assertEquals(ActionStatus.UNKNOWN, ActionStatus.fromWire(""));
        assertEquals(ActionStatus.UNKNOWN, ActionStatus.fromWire("completed"));
        assertEquals(ActionStatus.UNKNOWN, ActionStatus.fromWire("success"));
        assertEquals(ActionStatus.UNKNOWN, ActionStatus.fromWire("done"));
    }

    @Test
    public void roundTripWithChineseSpecialCharsAndAttributes() {
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        attrs.put("site", "内网OA-表单\"甲\"");
        attrs.put("note", "换行\n制表\t反斜杠\\<>&'\"");
        ActionEvent e = ActionEvent.builder("act-中文-001")
                .eventId("evt-1")
                .taskRevision(42L)
                .sessionId("sess-1")
                .toolName("BrowserAction")
                .target("https://oa.local/form?a=1&b=2")
                .idempotent(false)
                .status(ActionStatus.OBSERVED)
                .ticketId("T-act-中文-001")
                .receiptDigest("abc123")
                .summary("已观察到回执，业务待核对：金额 ¥1,234.50\n第二行")
                .processHandle("pid=12345")
                .grantRef("grant:browser.write#f1")
                .timestampMillis(1766380000123L)
                .attributes(attrs)
                .build();

        String json = ActionEventJson.toJson(e);
        ActionEvent back = ActionEventJson.fromJson(json);
        assertEquals(e, back);
        assertEquals("内网OA-表单\"甲\"", back.getAttributes().get("site"));
        assertEquals("换行\n制表\t反斜杠\\<>&'\"", back.getAttributes().get("note"));
        assertTrue("attributes 不可变", throwsUoe(back));
        assertEquals(1766380000123L, back.getTimestampMillis());
    }

    private static boolean throwsUoe(ActionEvent e) {
        try {
            e.getAttributes().put("x", "y");
            return false;
        } catch (UnsupportedOperationException expected) {
            return true;
        }
    }

    @Test
    public void missingFieldsUseDefaultsAndUnknownStatusDegrades() {
        ActionEvent oldLine = ActionEventJson.fromJson("{\"actionId\":\"a-old\",\"sessionId\":\"s1\"}");
        assertEquals("a-old", oldLine.getActionId());
        assertEquals(ActionStatus.UNKNOWN, oldLine.getStatus());
        assertEquals(0L, oldLine.getTaskRevision());
        assertEquals("", oldLine.getTicketId());
        assertEquals("", oldLine.getProcessHandle());
        assertFalse(oldLine.isIdempotent());
        assertTrue(oldLine.getAttributes().isEmpty());

        ActionEvent unknown = ActionEventJson.fromJson("{\"actionId\":\"a2\",\"status\":\"mystery_new\",\"extraField\":{\"k\":1}}");
        assertEquals(ActionStatus.UNKNOWN, unknown.getStatus());
        ActionEvent noStatus = ActionEventJson.fromJson("{\"actionId\":\"a3\"}");
        assertEquals(ActionStatus.UNKNOWN, noStatus.getStatus());
    }

    @Test
    public void missingOrBlankActionIdRejected() {
        assertIllegal("{\"sessionId\":\"s1\"}");
        assertIllegal("{\"actionId\":\"\"}");
        assertIllegal("{\"actionId\":\"   \"}");
        assertIllegal("{\"actionId\":null}");
        assertIllegal("not json at all");
        assertIllegal("[1,2,3]");
        assertIllegal("{\"actionId\":\"a\",\"taskRevision\":\"oops\"}");
        assertThrowsBlankBuilder();
    }

    private static void assertThrowsBlankBuilder() {
        try {
            ActionEvent.builder("  ").build();
            fail("应拒绝空白 actionId");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void assertIllegal(String json) {
        try {
            ActionEventJson.fromJson(json);
            fail("应拒绝非法 JSON: " + json);
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void secretsRedactedInSummaryTargetAndAttributes() {
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        attrs.put("apiKey", "sk-supersecret123456");
        attrs.put("normal", "ok");
        ActionEvent e = ActionEvent.builder("a-sec")
                .target("curl https://x -H \"Authorization: Bearer abcdef123456\" password=hunter2")
                .summary("{\"apiKey\":\"sk-livekey999999\",\"token\":\"tok_secret_123456\"} 其它 password: pass123")
                .attributes(attrs)
                .build();
        String all = e.getTarget() + "|" + e.getSummary() + "|" + e.getAttributes().toString() + "|" + ActionEventJson.toJson(e);
        assertFalse("不得泄露 apiKey", all.contains("sk-supersecret123456"));
        assertFalse("不得泄露 JSON apiKey", all.contains("sk-livekey999999"));
        assertFalse("不得泄露 token", all.contains("tok_secret_123456"));
        assertFalse("不得泄露 password", all.contains("hunter2") || all.contains("pass123"));
        assertFalse("不得泄露 Bearer", all.contains("abcdef123456"));
        assertTrue(all.contains("<redacted>"));
        assertEquals("ok", e.getAttributes().get("normal"));
    }

    @Test
    public void builderDerivationAndStringNullNormalization() {
        ActionEvent base = new ActionEvent(null, "a1", 1L, null, null, null, false, null,
                null, null, null, null, null, 0L, null);
        assertEquals("", base.getSessionId());
        assertEquals("", base.getTicketId());
        assertEquals(ActionStatus.UNKNOWN, base.getStatus());
        assertNotNull(base.getAttributes());
        ActionEvent next = base.withStatus(ActionStatus.VERIFIED, "业务只读核对一致");
        assertEquals(ActionStatus.VERIFIED, next.getStatus());
        assertEquals(ActionStatus.UNKNOWN, base.getStatus());
        assertEquals("a1", next.getActionId());
    }
}
