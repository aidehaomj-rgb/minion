package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** 组合 2 第二批：表单预演的纯逻辑（取字段、两个哈希、确认卡正文）。不碰会话，不发 CDP */
public class BrowserFormDiffTest {
    private static final String PAGE = "http://oa/apply?token=secret-token-123";
    private static final String PAGE_VERSION = "doc-42|" + PAGE + "|7";

    /** 只写测试关心的字段 */
    private static int nodeIds;

    private static JsonObject node(String role, String name, String value, Boolean checked) {
        JsonObject n = new JsonObject();
        n.addProperty("nodeId", "n" + (++nodeIds));
        n.addProperty("ignored", false);
        n.addProperty("backendDOMNodeId", 1000 + nodeIds);
        n.add("role", val(role));
        if (name != null) n.add("name", val(name));
        if (value != null) n.add("value", val(value));
        JsonArray props = new JsonArray();
        if (checked != null) {
            JsonObject p = new JsonObject();
            p.addProperty("name", "checked");
            p.add("value", val(checked ? "true" : "false"));
            props.add(p);
        }
        if (props.size() > 0) n.add("properties", props);
        return n;
    }

    private static JsonObject val(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("value", text);
        return o;
    }

    private static AccessibilitySnapshot snapshot(String pageVersion, JsonObject... nodes) {
        JsonArray list = new JsonArray();
        for (JsonObject n : nodes) list.add(n);
        JsonObject tree = new JsonObject();
        tree.add("nodes", list);
        return AccessibilitySnapshot.from(Collections.singletonList(
                new AccessibilitySnapshot.Frame("F1", null, "", PAGE, tree, null)),
                1280, 720, 1L, pageVersion, "申请页", PAGE);
    }

    private static BrowserFormDiff.FieldVal field(String value) { return new BrowserFormDiff.FieldVal(value, false); }

    private static BrowserFormDiff.FieldVal secret(String value) { return new BrowserFormDiff.FieldVal(value, true); }

    private static Map<String, BrowserFormDiff.FieldVal> fields(Object... pairs) {
        Map<String, BrowserFormDiff.FieldVal> out = new LinkedHashMap<String, BrowserFormDiff.FieldVal>();
        for (int i = 0; i < pairs.length; i += 2) out.put((String) pairs[i], (BrowserFormDiff.FieldVal) pairs[i + 1]);
        return out;
    }

    // ==================== 取字段 ====================

    @Test public void extractKeepsPageOrderAndIgnoresNonFieldNodes() {
        AccessibilitySnapshot snap = snapshot(PAGE_VERSION,
                node("heading", "申请", null, null),
                node("textbox", "申请人", "张三", null),
                node("button", "提交", null, null),
                node("combobox", "部门", "采购部", null),
                node("searchbox", "关键字", "", null),
                node("spinbutton", "数量", "3", null),
                node("checkbox", "同意条款", null, true),
                node("radio", "加急", null, false));
        Map<String, BrowserFormDiff.FieldVal> fields = BrowserFormDiff.extract(snap);
        assertEquals(java.util.Arrays.asList("申请人", "部门", "关键字", "数量", "同意条款", "加急"),
                new ArrayList<String>(fields.keySet()));
        assertEquals("张三", fields.get("申请人").value);
        assertEquals("checked", fields.get("同意条款").value);
        assertEquals("unchecked", fields.get("加急").value);
        assertEquals("", fields.get("关键字").value);
        assertFalse(fields.get("申请人").password);
    }

    @Test public void duplicateNamesGetStableOrdinalsAndNamelessUsesRef() {
        AccessibilitySnapshot snap = snapshot(PAGE_VERSION,
                node("textbox", "金额", "1", null), node("textbox", "备注", "", null), node("textbox", "金额", "2", null));
        Map<String, BrowserFormDiff.FieldVal> fields = BrowserFormDiff.extract(snap);
        assertEquals("1", fields.get("金额").value);
        assertEquals("2", fields.get("金额#2").value);
        assertEquals("", fields.get("备注").value);

        AccessibilitySnapshot nameless = snapshot(PAGE_VERSION, node("textbox", null, "无名称的值", null));
        Map<String, BrowserFormDiff.FieldVal> byRef = BrowserFormDiff.extract(nameless);
        assertEquals(1, byRef.size());
        assertEquals("无名称的值", byRef.get(nameless.refs().get(0).ref).value);
    }

    @Test public void passwordIsMaskedInTextButStillHashed() {
        Map<String, BrowserFormDiff.FieldVal> plain = fields("密码", secret("abc"), "名称", field("x"));
        List<String> lines = BrowserFormDiff.currentLines(plain);
        assertEquals(2, lines.size());
        assertTrue(lines.get(0), lines.get(0).contains("\"***\""));
        assertFalse(lines.get(0).contains("abc"));
        assertEquals("字段「名称」: 当前值 \"x\"", lines.get(1));
        // 密码变了，页面状态哈希就变（明文进哈希，只是不显示）
        assertNotEquals(BrowserFormDiff.pageStateHash(plain),
                BrowserFormDiff.pageStateHash(fields("密码", secret("abd"), "名称", field("x"))));
    }

    @Test public void snapshotPasswordIsDetectedFromTheNameAndExtraKeysAreHonoured() {
        AccessibilitySnapshot snap = snapshot(PAGE_VERSION,
                node("textbox", "Password", "p-1", null), node("textbox", "确认密码", "p-2", null), node("textbox", "备注", "r", null));
        Map<String, BrowserFormDiff.FieldVal> auto = BrowserFormDiff.extract(snap);
        assertTrue(auto.get("Password").password);
        assertTrue(auto.get("确认密码").password);
        assertFalse(auto.get("备注").password);
        Map<String, BrowserFormDiff.FieldVal> marked = BrowserFormDiff.extract(snap, Collections.singleton("备注"));
        assertTrue(marked.get("备注").password);
    }

    @Test public void targetKeyMatchesByRefThenBySelectorName() {
        AccessibilitySnapshot snap = snapshot(PAGE_VERSION, node("textbox", "申请人", "张三", null), node("textbox", "金额", "1", null));
        Map<String, BrowserFormDiff.FieldVal> fields = BrowserFormDiff.extract(snap);
        String secondRef = snap.refs().get(1).ref;
        assertEquals("金额", BrowserFormDiff.targetKey(snap, fields, secondRef, ""));
        assertEquals("金额", BrowserFormDiff.targetKey(snap, fields, "@" + secondRef, "#anything"));
        assertEquals("申请人", BrowserFormDiff.targetKey(snap, fields, "", "申请人"));
        assertNull(BrowserFormDiff.targetKey(snap, fields, "", "#no-such-name"));
        assertNull(BrowserFormDiff.targetKey(snap, fields, "e999", ""));
    }

    // ==================== 两个哈希分清 ====================

    @Test public void pageStateHashIgnoresThePlannedInputWhileDiffHashTracksIt() {
        Map<String, BrowserFormDiff.FieldVal> page = fields("申请人", field("张三"), "金额", field("10"));
        String pageBefore = BrowserFormDiff.pageStateHash(page);
        Map<String, BrowserFormDiff.FieldVal> toA = BrowserFormDiff.withPlannedValue(page, "申请人", "李四", false);
        Map<String, BrowserFormDiff.FieldVal> toB = BrowserFormDiff.withPlannedValue(page, "申请人", "王五", false);
        // 最重要的一条：准备输入的值不同，可页面状态哈希只看页面上现在的值，两者相同
        assertEquals(pageBefore, BrowserFormDiff.pageStateHash(page));
        assertNotEquals(pageBefore, BrowserFormDiff.pageStateHash(toA));
        assertEquals("输入计划不改传进来的字段表", "张三", page.get("申请人").value);
        // 差异哈希跟着输入计划走
        assertNotEquals(BrowserFormDiff.diffHash(page, toA), BrowserFormDiff.diffHash(page, toB));
        assertEquals(BrowserFormDiff.diffHash(page, toA), BrowserFormDiff.diffHash(
                fields("金额", field("10"), "申请人", field("张三")), toA));
    }

    @Test public void anyOldOrNewValueChangeMovesTheDiffHash() {
        Map<String, BrowserFormDiff.FieldVal> old = fields("申请人", field("张三"), "金额", field("10"));
        Map<String, BrowserFormDiff.FieldVal> neu = BrowserFormDiff.withPlannedValue(old, "金额", "20", false);
        String base = BrowserFormDiff.diffHash(old, neu);
        assertNotEquals(base, BrowserFormDiff.diffHash(fields("申请人", field("张"), "金额", field("10")), neu));
        assertNotEquals(base, BrowserFormDiff.diffHash(old, BrowserFormDiff.withPlannedValue(old, "金额", "21", false)));
        assertNotEquals(base, BrowserFormDiff.diffHash(old, BrowserFormDiff.withPlannedValue(neu, "新字段", "x", false)));
        assertEquals(base, BrowserFormDiff.diffHash(old, new LinkedHashMap<String, BrowserFormDiff.FieldVal>(neu)));
    }

    @Test public void pageStateHashIsOrderIndependentAndValueSensitive() {
        Map<String, BrowserFormDiff.FieldVal> a = fields("甲", field("1"), "乙", field("2"));
        Map<String, BrowserFormDiff.FieldVal> b = fields("乙", field("2"), "甲", field("1"));
        assertEquals(BrowserFormDiff.pageStateHash(a), BrowserFormDiff.pageStateHash(b));
        assertNotEquals(BrowserFormDiff.pageStateHash(a), BrowserFormDiff.pageStateHash(fields("甲", field("1"), "乙", field("3"))));
        assertNotEquals(BrowserFormDiff.pageStateHash(a), BrowserFormDiff.pageStateHash(fields("甲", field("1"))));
        // key 里带分隔符也不会混淆
        assertNotEquals(BrowserFormDiff.pageStateHash(fields("a", field("b=c"), "d", field("e"))),
                BrowserFormDiff.pageStateHash(fields("a", field("b"), "c=d", field("e"))));
        assertEquals(64, BrowserFormDiff.pageStateHash(a).length());
        assertTrue(BrowserFormDiff.pageStateHash(a).matches("[0-9a-f]{64}"));
    }

    // ==================== 预演正文 ====================

    @Test public void changeLinesShowOldNewEmptyingAndAddition() {
        Map<String, BrowserFormDiff.FieldVal> old = fields("申请人", field("张三"), "备注", field(""), "密码", secret("p"));
        Map<String, BrowserFormDiff.FieldVal> neu = new LinkedHashMap<String, BrowserFormDiff.FieldVal>(old);
        neu.put("申请人", field("李四"));
        neu.put("备注", field("请加急"));
        neu.put("密码", secret("q"));
        List<String> lines = BrowserFormDiff.changeLines(old, neu);
        assertEquals(java.util.Arrays.asList(
                "字段「申请人」: \"张三\" → \"李四\"",
                "字段「备注」: 空 → \"请加急\"",
                "字段「密码」: \"***\" → \"***\""), lines);
        assertTrue(BrowserFormDiff.changeLines(old, old).isEmpty());
        assertTrue(BrowserFormDiff.changeLines(old, BrowserFormDiff.withPlannedValue(old, "申请人", "张三", false)).isEmpty());
        Map<String, BrowserFormDiff.FieldVal> added = new LinkedHashMap<String, BrowserFormDiff.FieldVal>(old);
        added.put("新字段", field("x"));
        assertEquals(java.util.Arrays.asList("字段「新字段」: 新增 \"x\""), BrowserFormDiff.changeLines(old, added));
        Map<String, BrowserFormDiff.FieldVal> cleared = new LinkedHashMap<String, BrowserFormDiff.FieldVal>(neu);
        cleared.put("申请人", field(""));
        assertTrue(BrowserFormDiff.changeLines(neu, cleared).get(0).contains("\"李四\" → 清空"));
        Map<String, BrowserFormDiff.FieldVal> removed = new LinkedHashMap<String, BrowserFormDiff.FieldVal>(neu);
        removed.remove("备注");
        assertTrue(BrowserFormDiff.changeLines(neu, removed).get(0).contains("删除 \"请加急\""));
    }

    @Test public void appendModeConcatenatesOntoTheOldValue() {
        Map<String, BrowserFormDiff.FieldVal> page = fields("备注", field("第一行"));
        Map<String, BrowserFormDiff.FieldVal> planned = BrowserFormDiff.withPlannedValue(page, "备注", "第二行", true);
        assertEquals("第一行第二行", planned.get("备注").value);
        assertEquals("第二行", BrowserFormDiff.withPlannedValue(page, "备注", "第二行", false).get("备注").value);
        assertEquals("第二行", BrowserFormDiff.withPlannedValue(page, "表里没有的字段", "第二行", true).get(BrowserFormDiff.UNMATCHED_TARGET).value);
        assertEquals(2, BrowserFormDiff.withPlannedValue(page, "表里没有的字段", "第二行", true).size());
    }

    @Test public void unmatchedTargetIsShownAsItsOwnLine() {
        Map<String, BrowserFormDiff.FieldVal> page = fields("申请人", field("张三"));
        Map<String, BrowserFormDiff.FieldVal> planned = BrowserFormDiff.withPlannedValue(page, null, "新值", false);
        assertEquals(java.util.Arrays.asList("字段「" + BrowserFormDiff.UNMATCHED_TARGET + "」: 新增 \"新值\""),
                BrowserFormDiff.changeLines(page, planned));
    }

    @Test public void previewCapsLinesValueLengthAndHidesUrlTokens() {
        List<String> many = new ArrayList<String>();
        for (int i = 0; i < 12; i++) many.add("行" + i);
        String text = BrowserFormDiff.previewText("ABCDEFGHIJKLMNOP", PAGE_VERSION, "说明", many, " 处变化");
        assertTrue(text, text.startsWith("表单预演（targetId=ABCDEFGHIJKL，文档="));
        assertTrue(text, text.contains("…另有 4 处变化"));
        assertFalse(text, text.contains("行8"));
        assertTrue(text, text.endsWith("说明"));

        String longValue = BrowserFormDiff.currentLines(fields("名称", field(repeat('长', 80)))).get(0);
        assertTrue(longValue, longValue.contains(repeat('长', 40) + "…"));
        assertFalse(longValue.contains(repeat('长', 41)));

        // pageVersion 里带着地址和 token：正文里只出现文档号的哈希，不出现地址和参数
        String doc = BrowserFormDiff.docVersionShort(PAGE_VERSION);
        assertEquals(12, doc.length());
        assertFalse(doc, doc.matches(".*[g-z].*"));
        String enter = BrowserFormDiff.previewText("T1", PAGE_VERSION, null, BrowserFormDiff.currentLines(fields("备注", field("ok"))), " 个字段未列出");
        assertFalse(enter, enter.contains("secret-token-123"));
        assertFalse(enter, enter.contains("token="));
        assertEquals("表单预演（targetId=T1，文档=" + doc + "）：\n字段「备注」: 当前值 \"ok\"", enter);
        // 名称或值里带了凭据参数：打码
        String masked = BrowserFormDiff.previewText("T1", PAGE_VERSION, null,
                BrowserFormDiff.currentLines(fields("地址", field("http://x/y?access_token=abc123&b=1"))), " 个字段未列出");
        assertFalse(masked, masked.contains("abc123"));
        assertTrue(masked, masked.contains("access_token=***"));
        String oversized = BrowserFormDiff.previewText("T1", PAGE_VERSION, null,
                Collections.singletonList(repeat('x', 3000)), " 个字段未列出");
        assertEquals(BrowserFormDiff.MAX_TEXT_CHARS, oversized.length());
    }

    @Test public void emptyFormIsStatedPlainly() {
        List<String> none = BrowserFormDiff.currentLines(fields("名称", field("")));
        assertTrue(none.isEmpty());
        assertEquals(2, BrowserFormDiff.currentLines(fields("名称", field("a"), "密码", secret("p"))).size());
        assertEquals("", BrowserFormDiff.docVersionShort(""));
        assertTrue(BrowserFormDiff.sameDocument("doc-1|http://a|1", "doc-1|http://a|9"));
        assertFalse(BrowserFormDiff.sameDocument("doc-1|http://a|1", "doc-2|http://a|1"));
        assertFalse(BrowserFormDiff.sameDocument("", "doc-2|http://a|1"));
    }

    private static String repeat(char c, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(c);
        return b.toString();
    }
}
