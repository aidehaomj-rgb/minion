package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AccessibilitySnapshotTest {

    @Test public void buildsBoundedSemanticRefsAndRejectsUnknownRefs() {
        JsonObject tree = new JsonObject();
        JsonArray nodes = new JsonArray();
        JsonObject root = node("root", "RootWebArea", "查获记录管理", 0);
        root.add("childIds", ids("form", "table"));
        nodes.add(root);
        JsonObject form = node("form", "generic", "", 0);
        form.add("childIds", ids("date", "submit"));
        nodes.add(form);
        nodes.add(node("date", "textbox", "起止日期", 101));
        nodes.add(node("submit", "button", "查询", 102));
        JsonObject table = node("table", "table", "明细列表", 103);
        table.add("childIds", ids("hidden"));
        nodes.add(table);
        JsonObject hidden = node("hidden", "button", "不应出现", 104);
        addProperty(hidden, "hidden", "true");
        nodes.add(hidden);
        tree.add("nodes", nodes);

        AccessibilitySnapshot snapshot = AccessibilitySnapshot.from(
                tree, new JsonObject(), 1280, 720, 7, "page-v1", "查获记录管理", "http://oa.local/records");

        assertEquals(3, snapshot.refs().size());
        assertEquals("textbox", snapshot.resolve("@e1").role);
        assertEquals("起止日期", snapshot.resolve("e1").name);
        assertEquals("button", snapshot.resolve("e2").role);
        assertEquals("table", snapshot.resolve("e3").role);
        assertEquals(0, snapshot.resolve("e2").depth);
        assertNull(snapshot.resolve("e99"));
        assertNull(snapshot.resolve("button"));
        assertTrue(snapshot.text().contains("pageVersion=page-v1"));
        assertTrue(snapshot.text().contains("[e2] button \"查询\""));
        assertFalse(snapshot.text().contains("不应出现"));
        assertEquals("ax-7", snapshot.toJson().get("snapshotVersion").getAsString());
    }

    @Test public void mapsDomSnapshotBoundsAndViewportIntersection() {
        JsonObject tree = new JsonObject();
        JsonArray nodes = new JsonArray();
        nodes.add(node("a", "button", "可见", 201));
        nodes.add(node("b", "link", "屏外", 202));
        tree.add("nodes", nodes);

        JsonObject snapshot = new JsonObject();
        JsonArray documents = new JsonArray();
        JsonObject doc = new JsonObject();
        JsonObject nodeArrays = new JsonObject();
        JsonArray backends = new JsonArray(); backends.add(201); backends.add(202);
        JsonArray indexes = new JsonArray(); indexes.add(0); indexes.add(1);
        nodeArrays.add("backendNodeId", backends);
        nodeArrays.add("layoutNodeIndex", indexes);
        JsonObject layout = new JsonObject();
        JsonArray bounds = new JsonArray();
        bounds.add(box(10, 10, 80, 30));
        bounds.add(box(10, 900, 80, 30));
        layout.add("bounds", bounds);
        doc.add("nodes", nodeArrays);
        doc.add("layout", layout);
        documents.add(doc);
        snapshot.add("documents", documents);

        AccessibilitySnapshot result = AccessibilitySnapshot.from(
                tree, snapshot, 1280, 720, 1, "p", "t", "u");
        assertNotNull(result.resolve("e1").rect);
        assertTrue(result.resolve("e1").inViewport);
        assertFalse(result.resolve("e2").inViewport);
    }

    @Test public void capsSnapshotAtFourHundredRefs() {
        JsonObject exactTree = new JsonObject();
        JsonArray exactNodes = new JsonArray();
        for (int i = 1; i <= 400; i++) exactNodes.add(node("x" + i, "button", "x" + i, 2000 + i));
        exactTree.add("nodes", exactNodes);
        AccessibilitySnapshot exact = AccessibilitySnapshot.from(
                exactTree, new JsonObject(), 0, 0, 1, "p", "t", "u");
        assertEquals(400, exact.refs().size());
        assertFalse("恰好400且没有后续节点时不应标截断",
                exact.toJson().get("truncated").getAsBoolean());

        JsonArray nodes = new JsonArray();
        for (int i = 1; i <= 450; i++) nodes.add(node("n" + i, "button", "b" + i, 1000 + i));
        JsonObject tree = new JsonObject();
        tree.add("nodes", nodes);
        AccessibilitySnapshot snapshot = AccessibilitySnapshot.from(
                tree, new JsonObject(), 0, 0, 1, "p", "t", "u");
        assertEquals(AccessibilitySnapshot.MAX_REFS, snapshot.refs().size());
        assertTrue(snapshot.toJson().get("truncated").getAsBoolean());
        assertNull(snapshot.resolve("e401"));
        assertNotNull(snapshot.resolve("e400"));
    }

    /** 跨 iframe：主框架引用不变，子 frame 的引用带 f 前缀并记住自己该在哪条会话上解析 */
    @Test public void childFramesGetPrefixedRefsAndResolveOnTheirOwnSession() {
        JsonObject main = tree(new String[][]{{"m", "button", "提交", "11"}});
        JsonObject child = tree(new String[][]{{"c1", "textbox", "姓名", "21"}, {"c2", "button", "保存", "22"}});
        JsonObject remote = tree(new String[][]{{"o1", "button", "保存", "31"}});
        java.util.List<AccessibilitySnapshot.Frame> frames = java.util.Arrays.asList(
                new AccessibilitySnapshot.Frame("", null, "", "http://oa/top", main, null),
                new AccessibilitySnapshot.Frame("F1", null, "", "http://oa/frame", child, null),
                new AccessibilitySnapshot.Frame("IF1", "S-OOP", "F1", "http://other/frame", remote, null));

        AccessibilitySnapshot snapshot = AccessibilitySnapshot.from(frames, 1280, 720, 3, "pv", "t", "u");

        assertEquals(4, snapshot.refs().size());
        assertEquals(2, snapshot.frameCount());
        assertEquals("e1", snapshot.resolve("@e1").ref);
        AccessibilitySnapshot.Ref inProcess = snapshot.resolve("@F1:E2");
        assertEquals("f1:e2", inProcess.ref);
        assertEquals("F1", inProcess.frameId);
        assertEquals("进程内 frame 没有自己的会话", "S-PAGE", inProcess.sessionFor("S-PAGE"));
        assertFalse("子 frame 的边界是它自己视口里的，不标 in-viewport", inProcess.inViewport);
        AccessibilitySnapshot.Ref oop = snapshot.resolve("f2:e4");
        assertEquals("IF1", oop.frameId);
        assertEquals("跨进程 iframe 用自己的会话", "S-OOP", oop.sessionFor("S-PAGE"));
        assertNull(snapshot.resolve("f9:e1"));
        assertNull(snapshot.resolve("f0:e1"));
        assertNull(snapshot.resolve("f1:e99"));
        assertTrue(snapshot.text(), snapshot.text().contains("[frame f1 http://oa/frame]"));
        assertTrue(snapshot.text(), snapshot.text().contains("[f2:e4] button \"保存\""));
        assertEquals(3, snapshot.frames().size());
        assertEquals("F1", snapshot.frames().get(2).parentId);
        assertEquals(2, snapshot.toJson().get("frames").getAsInt());
        assertTrue(snapshot.toJson().get("inViewportUnavailable").getAsBoolean());

        // 上限是全页 400 个：主框架占满后，子 frame 里还有节点就算截断
        JsonObject big = new JsonObject();
        JsonArray nodes = new JsonArray();
        for (int i = 1; i <= 400; i++) nodes.add(node("x" + i, "button", "x" + i, 2000 + i));
        big.add("nodes", nodes);
        AccessibilitySnapshot capped = AccessibilitySnapshot.from(java.util.Arrays.asList(
                new AccessibilitySnapshot.Frame("", null, "", "http://oa/top", big, null),
                new AccessibilitySnapshot.Frame("F1", null, "", "http://oa/frame", child, null)), 0, 0, 1, "p", "t", "u");
        assertEquals(400, capped.refs().size());
        assertTrue(capped.toJson().get("truncated").getAsBoolean());
    }

    private static JsonObject tree(String[][] rows) {
        JsonObject tree = new JsonObject();
        JsonArray nodes = new JsonArray();
        for (String[] row : rows) nodes.add(node(row[0], row[1], row[2], Integer.parseInt(row[3])));
        tree.add("nodes", nodes);
        return tree;
    }

    private static JsonObject node(String id, String role, String name, int backend) {
        JsonObject node = new JsonObject();
        node.addProperty("nodeId", id);
        node.addProperty("ignored", false);
        JsonObject roleObject = new JsonObject(); roleObject.addProperty("type", "role"); roleObject.addProperty("value", role);
        node.add("role", roleObject);
        JsonObject nameObject = new JsonObject(); nameObject.addProperty("type", "computedString"); nameObject.addProperty("value", name);
        node.add("name", nameObject);
        if (backend > 0) node.addProperty("backendDOMNodeId", backend);
        return node;
    }

    private static void addProperty(JsonObject node, String name, String value) {
        JsonArray properties = node.has("properties") ? node.getAsJsonArray("properties") : new JsonArray();
        JsonObject property = new JsonObject();
        property.addProperty("name", name);
        JsonObject raw = new JsonObject(); raw.addProperty("type", "boolean"); raw.addProperty("value", value);
        property.add("value", raw);
        properties.add(property);
        node.add("properties", properties);
    }

    private static JsonArray ids(String... values) {
        JsonArray out = new JsonArray();
        for (String value : values) out.add(value);
        return out;
    }

    private static JsonArray box(int x, int y, int w, int h) {
        JsonArray out = new JsonArray();
        out.add(x); out.add(y); out.add(w); out.add(h);
        return out;
    }
}
