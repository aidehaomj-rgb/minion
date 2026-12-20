package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-20 对标优化：快照上的焦点 / 可滚动余量标注、引用跨快照稳定、增量输出。
 * 数据是写好的 CDP 树，不冒充真实 Chrome；会话那一层（什么时候给增量、什么时候退回全量）在 BrowserSnapshotSessionTest。
 */
public class AccessibilitySnapshotDeltaTest {
    private static final String LIST = "http://oa/list", SAME_PAGE = "doc-1|" + LIST + "|3";

    private static final Object[] HEADING = {"h", "heading", "台账查询", 0, false, null};
    private static final Object[] QUERY = {"q", "button", "查询", 101, false, null};
    private static final Object[] KEYWORD = {"k", "textbox", "关键字", 102, true, null};
    private static final Object[] EXPORT = {"x", "link", "导出", 100, false, null};

    /** 每行：nodeId, 角色, 名称, backendDOMNodeId（0 = 没有）, focused, value（null = 没有） */
    private static JsonObject tree(Object[]... rows) {
        JsonArray nodes = new JsonArray();
        for (Object[] row : rows) {
            JsonObject node = new JsonObject();
            node.addProperty("nodeId", (String) row[0]);
            node.addProperty("ignored", false);
            JsonObject role = new JsonObject();
            role.addProperty("value", (String) row[1]);
            node.add("role", role);
            JsonObject name = new JsonObject();
            name.addProperty("value", (String) row[2]);
            node.add("name", name);
            if ((Integer) row[3] > 0) node.addProperty("backendDOMNodeId", (Integer) row[3]);
            if ((Boolean) row[4]) {
                JsonArray properties = new JsonArray();
                JsonObject focused = new JsonObject();
                focused.addProperty("name", "focused");
                JsonObject value = new JsonObject();
                value.addProperty("value", "true");
                focused.add("value", value);
                properties.add(focused);
                node.add("properties", properties);
            }
            if (row[5] != null) {
                JsonObject value = new JsonObject();
                value.addProperty("value", (String) row[5]);
                node.add("value", value);
            }
            nodes.add(node);
        }
        JsonObject out = new JsonObject();
        out.add("nodes", nodes);
        return out;
    }

    private static AccessibilitySnapshot snapshot(JsonObject tree, String frameId, long version, String pageVersion,
                                                  AccessibilitySnapshot previous) {
        return AccessibilitySnapshot.from(Collections.singletonList(
                new AccessibilitySnapshot.Frame(frameId, null, "", LIST, tree, null)), 1280, 720, version, pageVersion, "台账", LIST, previous);
    }

    private static JsonObject scroll(int backendNodeId, String tag, String id, String label, int up, int down, int left, int right) {
        JsonObject item = new JsonObject();
        if (backendNodeId > 0) item.addProperty("backendNodeId", backendNodeId);
        item.addProperty("tag", tag);
        item.addProperty("id", id);
        item.addProperty("className", "table-wrap");
        item.addProperty("label", label);
        item.addProperty("up", up);
        item.addProperty("down", down);
        item.addProperty("left", left);
        item.addProperty("right", right);
        return item;
    }

    @Test public void theNodeThatHasTheFocusIsMarkedAndNamed() {
        AccessibilitySnapshot first = snapshot(tree(HEADING, QUERY, KEYWORD), "F1", 1, SAME_PAGE, null);
        assertTrue(first.text(), first.text().contains("[e3] textbox \"关键字\" focused"));
        assertTrue("焦点所在的引用要在 JSON 里指名", first.toJson().has("focusedRef"));
        assertEquals("e3", first.toJson().get("focusedRef").getAsString());
        assertFalse("没有焦点的节点不标", first.text().contains("[e2] button \"查询\" focused"));
        // 焦点在一个没有引用的节点上（比如一个布局容器）：不标任何引用，但说出来
        AccessibilitySnapshot elsewhere = snapshot(tree(HEADING, QUERY, new Object[]{"g", "group", "", 0, true, null}), "F1", 2, SAME_PAGE, null);
        assertFalse(elsewhere.toJson().has("focusedRef"));
        assertFalse(elsewhere.text().contains(" focused"));
        assertEquals("焦点所在的节点不在列出的引用里", elsewhere.toJson().get("focus").getAsString());
    }

    @Test public void scrollRemainderIsAnnotatedOnTheRefAndListedForContainersWithoutOne() {
        AccessibilitySnapshot plain = snapshot(tree(HEADING, QUERY, KEYWORD), "F1", 1, SAME_PAGE, null);
        assertFalse(plain.text().contains("scrollable"));
        assertFalse(plain.toJson().has("scrollable"));
        JsonObject info = new JsonObject();
        JsonObject doc = new JsonObject();
        doc.addProperty("up", 0);
        doc.addProperty("down", 3250);
        doc.addProperty("left", 0);
        doc.addProperty("right", 0);
        info.add("doc", doc);
        JsonArray items = new JsonArray();
        items.add(scroll(101, "BUTTON", "", "", 0, 1240, 0, 40));          // 对得上引用 e2
        items.add(scroll(999, "DIV", "dataWrap", "合同列表", 100, 0, 0, 0)); // 布局容器，自己没有引用
        items.add(scroll(0, "DIV", "flat", "", 0, 0, 0, 0));                 // 没有余量：不算能滚
        info.add("items", items);
        plain.noteScroll(info);
        assertTrue(plain.text(), plain.text().contains("[e2] button \"查询\" scrollable up=0 down=1240 left=0 right=40"));
        assertTrue(plain.text(), plain.text().contains("[scrollable] 文档 up=0 down=3250"));
        assertTrue(plain.text(), plain.text().contains("[scrollable] DIV#dataWrap.table-wrap「合同列表」 up=100 down=0"));
        assertFalse(plain.text().contains("flat"));
        assertFalse("不是滚动容器的引用不标", plain.text().contains("[e3] textbox \"关键字\" scrollable"));
        JsonArray listed = plain.toJson().getAsJsonArray("scrollable");
        assertEquals(3, listed.size());
        assertEquals("document", listed.get(0).getAsJsonObject().get("scope").getAsString());
        assertEquals("e2", listed.get(2).getAsJsonObject().get("ref").getAsString());
        assertEquals(1240, listed.get(2).getAsJsonObject().get("down").getAsInt());
    }

    @Test public void refsStayWithTheirNodesWhenSomethingIsAddedInFrontOfThem() {
        AccessibilitySnapshot first = snapshot(tree(HEADING, QUERY, KEYWORD), "F1", 1, SAME_PAGE, null);
        assertEquals(Arrays.asList("e1", "e2", "e3"), refs(first));
        AccessibilitySnapshot second = snapshot(tree(HEADING, EXPORT, QUERY, KEYWORD), "F1", 2, SAME_PAGE, first);
        assertTrue(second.refsCarried());
        assertEquals("旧节点保持原引用，新节点接着最大号往后编", Arrays.asList("e1", "e4", "e2", "e3"), refs(second));
        assertEquals("查询", second.resolve("e2").name);
        assertEquals("导出", second.resolve("e4").name);
        AccessibilitySnapshot fresh = snapshot(tree(HEADING, EXPORT, QUERY, KEYWORD), "F1", 3, SAME_PAGE, null);
        assertFalse("不给上一份就还是顺序编号", fresh.refsCarried());
        assertEquals(Arrays.asList("e1", "e2", "e3", "e4"), refs(fresh));
    }

    @Test public void theDiffListsAddedChangedAndRemovedNodesAndOnlyCountsTheRest() {
        AccessibilitySnapshot first = snapshot(tree(HEADING, QUERY, KEYWORD), "F1", 1, SAME_PAGE, null);
        AccessibilitySnapshot second = snapshot(tree(HEADING, EXPORT,
                new Object[]{"q", "button", "查询", 101, true, null},        // 焦点挪到了按钮上
                new Object[]{"k", "textbox", "关键字", 102, false, "合同"},  // 输入了文字
                new Object[]{"t", "table", "合同台账", 103, false, null}), "F1", 2, SAME_PAGE, first);
        JsonObject diff = second.diffJson(first);
        assertEquals("ax-2", diff.get("snapshotVersion").getAsString());
        assertTrue(diff.get("diff").getAsBoolean());
        JsonObject summary = diff.getAsJsonObject("diffSummary");
        assertEquals("ax-1", summary.get("base").getAsString());
        assertEquals(2, summary.get("added").getAsInt());
        assertEquals(2, summary.get("changed").getAsInt());
        assertEquals(0, summary.get("removed").getAsInt());
        assertEquals(1, summary.get("unchanged").getAsInt());
        String text = diff.get("tree").getAsString();
        assertTrue(text, text.contains("新增 2、变化 2、消失 0、未变 1"));
        assertTrue(text, text.contains("+ [e4] link \"导出\""));
        assertTrue(text, text.contains("+ [e5] table \"合同台账\""));
        assertTrue(text, text.contains("~ [e2] button \"查询\" focused\n    变化：得到焦点 focused"));
        assertTrue(text, text.contains("~ [e3] textbox \"关键字\" value=\"合同\"\n    变化：value \"\" → \"合同\"；失去焦点"));
        assertFalse("没变的节点不列出来", text.contains("[e1] heading"));

        AccessibilitySnapshot third = snapshot(tree(HEADING, KEYWORD), "F1", 3, SAME_PAGE, second);
        JsonObject gone = third.diffJson(second);
        // 导出、查询、合同台账三个不在了；关键字还在（值和焦点变了，算变化）
        assertEquals(3, gone.getAsJsonObject("diffSummary").get("removed").getAsInt());
        assertTrue(gone.get("tree").getAsString(), gone.get("tree").getAsString().contains("- [e2] button \"查询\""));
        assertEquals("e3", third.resolve("e3").ref);

        JsonObject same = second.diffJson(second);
        assertEquals(0, same.getAsJsonObject("diffSummary").get("added").getAsInt());
        assertTrue(same.get("tree").getAsString(), same.get("tree").getAsString().contains("@no_change 和上一份相比没有变化"));
    }

    @Test public void anotherFrameStructureMeansNoStableRefsAndAnotherDocumentIsToldApart() {
        AccessibilitySnapshot first = snapshot(tree(HEADING, QUERY, KEYWORD), "F1", 1, SAME_PAGE, null);
        AccessibilitySnapshot otherFrames = AccessibilitySnapshot.from(Arrays.asList(
                new AccessibilitySnapshot.Frame("F1", null, "", LIST, tree(HEADING, QUERY, KEYWORD), null),
                new AccessibilitySnapshot.Frame("F9", null, "F1", LIST + "/frame", tree(new Object[][]{QUERY}), null)),
                1280, 720, 2, SAME_PAGE, "台账", LIST, first);
        assertFalse("frame 多了一个，引用的前缀会对不上：不沿用", otherFrames.refsCarried());
        assertTrue(AccessibilitySnapshot.sameDocument("doc-1|http://oa/list|3", "doc-1|http://oa/list|9"));
        assertFalse("跳转之后文档换了", AccessibilitySnapshot.sameDocument("doc-1|http://oa/list|3", "doc-2|http://oa/list|0"));
        assertFalse("只改了井号后面的路由（单页应用换页）也算换文档", AccessibilitySnapshot.sameDocument("doc-1|http://oa/list|3", "doc-1|http://oa/list#2|9"));
        assertFalse("版本不知道时不猜", AccessibilitySnapshot.sameDocument("", "doc-1|http://oa/list|3"));
    }

    @Test public void multilineAndReadonlyAreParsedIntoRefWithoutChangingRenderedLines() {
        JsonObject first = node("k", "textbox", "备注", 102, true, true, false);
        JsonObject second = node("r", "textbox", "只读说明", 103, false, true, true);
        AccessibilitySnapshot snap = snapshot(treeOf(first, second), "F1", 1, SAME_PAGE, null);
        AccessibilitySnapshot.Ref editable = snap.resolve("e1");
        assertTrue("multiline 属性要进 Ref", editable.multiline);
        assertFalse(editable.readonly);
        AccessibilitySnapshot.Ref readonly = snap.resolve("e2");
        assertTrue(readonly.multiline);
        assertTrue("readonly 属性要进 Ref", readonly.readonly);
        assertTrue(snap.text(), snap.text().contains("[e1] textbox \"备注\" focused"));
        assertFalse("文本行格式不因新字段改变", snap.text().contains("multiline") || snap.text().contains("readonly"));
        assertEquals("e1", snap.focusedNode().ref);
    }

    @Test public void focusedNodeReturnsNullWhenAmbiguousOrOutside() {
        AccessibilitySnapshot twoFocused = snapshot(treeOf(
                node("a", "textbox", "备注", 101, true, true, false),
                node("b", "textbox", "说明", 102, true, true, false)), "F1", 1, SAME_PAGE, null);
        assertNull("多个 focused 节点不猜唯一", twoFocused.focusedNode());
        AccessibilitySnapshot outside = snapshot(treeOf(
                node("g", "group", "", 0, true, false, false)), "F1", 2, SAME_PAGE, null);
        assertNull(outside.focusedNode());
        assertTrue("焦点在引用之外要给 focusOutside", outside.focusOutside());
    }

    private static JsonObject treeOf(JsonObject... rows) {
        JsonArray nodes = new JsonArray();
        for (JsonObject row : rows) nodes.add(row);
        JsonObject out = new JsonObject();
        out.add("nodes", nodes);
        return out;
    }

    /** 自定义属性的节点：nodeId, role, name, backend, focused, multiline, readonly */
    private static JsonObject node(String id, String role, String name, int backend, boolean focused,
                                   boolean multiline, boolean readonly) {
        JsonObject node = new JsonObject();
        node.addProperty("nodeId", id);
        node.addProperty("ignored", false);
        JsonObject r = new JsonObject(); r.addProperty("value", role); node.add("role", r);
        JsonObject n = new JsonObject(); n.addProperty("value", name); node.add("name", n);
        if (backend > 0) node.addProperty("backendDOMNodeId", backend);
        JsonArray props = new JsonArray();
        if (focused) props.add(prop("focused"));
        if (multiline) props.add(prop("multiline"));
        if (readonly) props.add(prop("readonly"));
        if (props.size() > 0) node.add("properties", props);
        return node;
    }

    private static JsonObject prop(String name) {
        JsonObject p = new JsonObject();
        p.addProperty("name", name);
        JsonObject v = new JsonObject();
        v.addProperty("value", "true");
        p.add("value", v);
        return p;
    }

    private static List<String> refs(AccessibilitySnapshot snapshot) {
        List<String> out = new ArrayList<String>();
        for (AccessibilitySnapshot.Ref ref : snapshot.refs()) out.add(ref.ref);
        return out;
    }
}
