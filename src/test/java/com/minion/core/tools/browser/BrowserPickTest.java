package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import static org.junit.Assert.*;

/** M4-A：指选元素解析与结构化引用（角色 / 文本 / 选择器 / 框、引号换行超长安全、只读参数） */
public class BrowserPickTest {
    private static JsonObject describe(String attrsJson, String innerText) {
        JsonObject node = new JsonObject();
        node.addProperty("nodeName", "BUTTON");
        node.addProperty("localName", "button");
        if (attrsJson != null) node.add("attributes", JsonParser.parseString(attrsJson));
        if (innerText != null) {
            JsonObject text = new JsonObject();
            text.addProperty("nodeName", "#text");
            text.addProperty("nodeValue", innerText);
            com.google.gson.JsonArray children = new com.google.gson.JsonArray();
            children.add(text);
            node.add("children", children);
        }
        JsonObject response = new JsonObject();
        response.add("node", node);
        return response;
    }

    private static JsonObject box(double x, double y, double w, double h) {
        JsonObject response = new JsonObject();
        JsonObject model = new JsonObject();
        com.google.gson.JsonArray quad = new com.google.gson.JsonArray();
        for (double value : new double[]{x, y, x + w, y, x + w, y + h, x, y + h}) quad.add(value);
        model.add("border", quad);
        response.add("model", model);
        return response;
    }

    @Test public void parsesRoleTextSelectorRectFromDescribeAndBoxModel() {
        BrowserPick pick = BrowserPick.fromResponses(
                describe("[\"id\",\"btnExport\",\"aria-label\",\"导出 Excel\"]", null),
                box(10, 20, 120, 32));
        assertNotNull(pick);
        assertEquals("button", pick.role);
        assertEquals("导出 Excel", pick.text);
        assertEquals("#btnExport", pick.selector);
        assertTrue(pick.hasRect);
        assertEquals(10, pick.x, 0.001);
        assertEquals(20, pick.y, 0.001);
        assertEquals(120, pick.width, 0.001);
        assertEquals(32, pick.height, 0.001);
        assertEquals("@page[button:\"导出 Excel\" selector=\"#btnExport\"]", pick.reference());
        assertTrue(pick.displayLabel().contains("button「导出 Excel」"));
    }

    @Test public void derivesSelectorAndRoleForCommonElements() {
        JsonObject link = new JsonObject();
        link.addProperty("nodeName", "A");
        link.addProperty("localName", "a");
        link.add("attributes", JsonParser.parseString("[\"href\",\"/list\",\"class\",\"nav-link active\"]"));
        link.add("children", JsonParser.parseString("[{\"nodeName\":\"#text\",\"nodeValue\":\"用户名单\"}]"));
        JsonObject response = new JsonObject(); response.add("node", link);
        BrowserPick pick = BrowserPick.fromResponses(response, null);
        assertNotNull(pick);
        assertEquals("link", pick.role);
        assertEquals("用户名单", pick.text);
        assertEquals("a.nav-link", pick.selector);
        assertFalse(pick.hasRect);
    }

    @Test public void passwordInputNeverLeaksValueAndFallsBackToLabel() {
        JsonObject input = new JsonObject();
        input.addProperty("nodeName", "INPUT");
        input.addProperty("localName", "input");
        input.add("attributes", JsonParser.parseString("[\"type\",\"password\",\"value\",\"s3cr3t\",\"aria-label\",\"密码\"]"));
        JsonObject response = new JsonObject(); response.add("node", input);
        BrowserPick pick = BrowserPick.fromResponses(response, null);
        assertNotNull(pick);
        assertEquals("textbox", pick.role);
        assertEquals("密码", pick.text);
        assertFalse(pick.reference().contains("s3cr3t"));
    }

    @Test public void referenceEscapesQuotesNewlinesAndTruncatesLongText() {
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 120; i++) longText.append("很长的文字");
        String raw = "他说\"点击\"\n这里\u0000\u202E" + longText;
        String ref = BrowserPick.formatReference("button", raw, "button[aria-label=\"含\"引号\"]\n第二行");
        assertNotNull(ref);
        assertTrue(ref.startsWith("@page[button:\""));
        assertFalse("不能有原始换行", ref.contains("\n"));
        assertFalse("不能有控制符", ref.contains("\u0000"));
        assertFalse("不能有 BiDi 控制符", ref.contains("\u202E"));
        assertTrue("引号转义", ref.contains("\\\""));
        assertTrue("超长截断", ref.contains("…"));
        assertTrue("总长度有界：实际 " + ref.length(), ref.length() <= 260);
        assertEquals("@page[button:\"确定\" selector=\"#ok\"]", BrowserPick.formatReference("button", "确定", "#ok"));
    }

    @Test public void unsafeIdUsesQuotedAttributeSelector() {
        BrowserPick pick = BrowserPick.fromResponses(
                describe("[\"id\",\"a b\\\"c\"]", "确定"),
                box(1, 1, 10, 10));
        assertNotNull(pick);
        assertFalse("基础选择器本身已含元素名，不能再叠 # 前缀", pick.selector.startsWith("#"));
        assertTrue(pick.selector.startsWith("button[id=\""));
        assertTrue(pick.selector.contains("\\\""));
    }

    @Test public void longIdAttributeSelectorIsTruncatedWithoutLosingClosingQuoteBracket() {
        StringBuilder id = new StringBuilder();
        for (int i = 0; i < 300; i++) id.append(i % 2 == 0 ? 'x' : 'y');
        BrowserPick pick = BrowserPick.fromResponses(
                describe("[\"id\",\"" + id + "\"]", "确定"),
                box(1, 1, 10, 10));
        assertNotNull(pick);
        assertFalse(pick.selector, pick.selector.startsWith("#"));
        assertTrue(pick.selector, pick.selector.startsWith("button[id=\""));
        assertTrue("尾部必须保留完整 \"]，不能截出半截属性选择器: " + pick.selector,
                pick.selector.endsWith("\"]"));
        assertTrue("长度受限: " + pick.selector.length(), pick.selector.length() <= 120);
        // 属性值里的省略号不应破坏引号结构
        assertEquals("属性值里不应出现裸引号", -1, pick.selector.substring("button[id=\"".length(),
                pick.selector.length() - 2).replace("\\\"", "").indexOf('"'));
    }

    @Test public void malformedOrEmptyDescribeReturnsNullAndParamsAreReadOnly() {
        assertNull(BrowserPick.fromResponses(null, box(0, 0, 1, 1)));
        assertNull(BrowserPick.fromResponses(new JsonObject(), null));
        JsonObject locate = BrowserPick.nodeForLocationParams(12.5, 34.5);
        assertEquals("CDP x 是 integer，四舍五入", 13, locate.get("x").getAsInt());
        assertEquals(35, locate.get("y").getAsInt());
        assertEquals(-1, BrowserPick.describeNodeParams(9).get("depth").getAsInt());
        assertEquals(9, BrowserPick.boxModelParams(9).get("backendNodeId").getAsInt());
    }
}
