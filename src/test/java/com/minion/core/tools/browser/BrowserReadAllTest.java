package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AutomationGrants;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;
import org.junit.Test;

import java.io.IOException;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * 2026-12-20 M2 余项：read_all 的参数校验、字段抽取脚本（JDK8 Nashorn 模拟 DOM）、快照 ref 映射与只读分类。
 * 不依赖真实 Chrome 网络。
 */
public class BrowserReadAllTest {
    private static JsonObject args(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object v = pairs[i + 1];
            if (v instanceof JsonElement) o.add(String.valueOf(pairs[i]), (JsonElement) v);
            else if (v instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) v);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(v));
        }
        return o;
    }

    private static JsonObject field(String selector, String attr) {
        JsonObject o = new JsonObject();
        o.addProperty("selector", selector);
        if (attr != null) o.addProperty("attr", attr);
        return o;
    }

    private static JsonObject fields() {
        JsonObject f = new JsonObject();
        f.add("name", field("span.name", null));
        f.add("href", field("a", "href"));
        f.add("value", field("input", "value"));
        return f;
    }

    private static String listPage() {
        return ""
                + "var row1=E('div',{class:'item'},[E('span',{class:'name'},['甲']),E('a',{href:'http://oa.corp/1'},['详情']),E('input',{value:'v1'})]);\n"
                + "var shadowRow=E('div',{class:'item'},[E('span',{class:'name'},['影子条目']),E('a',{href:'http://oa.corp/shadow'},['打开']),E('input',{value:'sv'})]);\n"
                + "var host=E('div',{id:'host'},null,[shadowRow]);\n"
                + "var row3=E('div',{class:'item'},[E('span',{class:'name'},['丙'])]);\n"
                + "var document=D([E('html',{},[E('body',{},[row1,host,row3])])]);\n"
                + "document.title='请假列表';\n"
                + "document.location.href='http://oa.corp/list';\n";
    }

    private static JsonObject runScript(BrowserContentExtractionTest.NashornSession session, JsonObject args, boolean withRefs) throws Exception {
        BrowserReadAll.Parsed parsed = BrowserReadAll.parse(args);
        String expr = BrowserReadAll.script(parsed, withRefs);
        Object raw = session.engine.eval("JSON.stringify(" + expr + ")");
        return JsonParser.parseString(String.valueOf(raw)).getAsJsonObject();
    }

    @Test public void fieldsAreExtractedFromLightAndShadowRowsWithMissingFieldsAsEmptyStrings() throws Exception {
        BrowserContentExtractionTest.NashornSession session = new BrowserContentExtractionTest.NashornSession(listPage());
        JsonObject out = runScript(session, args("selector", ".item", "fields", fields()), false);
        assertEquals(3, out.get("matched").getAsInt());
        assertFalse(out.get("truncated").getAsBoolean());
        JsonArray records = out.getAsJsonArray("records");
        assertEquals(3, records.size());
        JsonObject first = records.get(0).getAsJsonObject();
        assertEquals("甲", first.get("name").getAsString());
        assertEquals("http://oa.corp/1", first.get("href").getAsString());
        assertEquals("v1", first.get("value").getAsString());
        JsonObject shadow = records.get(1).getAsJsonObject();
        assertEquals("影子条目", shadow.get("name").getAsString());
        assertEquals("http://oa.corp/shadow", shadow.get("href").getAsString());
        assertEquals("sv", shadow.get("value").getAsString());
        JsonObject third = records.get(2).getAsJsonObject();
        assertEquals("丙", third.get("name").getAsString());
        assertEquals("缺字段不报错、值为空串", "", third.get("href").getAsString());
        assertEquals("", third.get("value").getAsString());
        assertEquals("请假列表", out.get("title").getAsString());
        assertEquals("http://oa.corp/list", out.get("url").getAsString());
    }

    @Test public void limitTruncatesMatchedRowsAndEmptyListIsReported() throws Exception {
        BrowserContentExtractionTest.NashornSession session = new BrowserContentExtractionTest.NashornSession(listPage());
        JsonObject limited = runScript(session, args("selector", ".item", "fields", fields(), "limit", 2), false);
        assertEquals(2, limited.getAsJsonArray("records").size());
        assertEquals(3, limited.get("matched").getAsInt());
        assertTrue(limited.get("truncated").getAsBoolean());
        JsonObject empty = runScript(session, args("selector", ".none", "fields", fields()), false);
        assertEquals(0, empty.getAsJsonArray("records").size());
        assertEquals(0, empty.get("matched").getAsInt());
        assertFalse(empty.get("truncated").getAsBoolean());
    }

    @Test public void parametersAreValidatedFailClosedWithClearLimits() throws Exception {
        assertEquals(50, BrowserReadAll.DEFAULT_LIMIT);
        assertEquals(200, BrowserReadAll.MAX_LIMIT);
        assertEquals(50, BrowserReadAll.parse(args("selector", ".item", "fields", fields())).limit);
        assertEquals(200, BrowserReadAll.parse(args("selector", ".item", "fields", fields(), "limit", 200)).limit);
        for (Object bad : new Object[]{0, -1, 201, 1000, "abc", true, 1.5}) {
            try {
                BrowserReadAll.parse(args("selector", ".item", "fields", fields(), "limit", bad));
                fail("limit=" + bad + " 应拒绝");
            } catch (IOException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("limit 必须是 1–200 的整数"));
            }
        }
        JsonArray single = new JsonArray(); single.add(20);
        JsonObject badLimit = args("selector", ".item", "fields", fields());
        badLimit.add("limit", single);
        try { BrowserReadAll.parse(badLimit); fail("单元素数组 limit 应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("limit")); }

        try { BrowserReadAll.parse(args("fields", fields())); fail("缺 selector 应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("需要 selector")); }
        JsonObject selectorArray = args("fields", fields()); JsonArray sa = new JsonArray(); sa.add(".item"); selectorArray.add("selector", sa);
        try { BrowserReadAll.parse(selectorArray); fail("selector 数组应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("selector 必须是非空字符串")); }
        try { BrowserReadAll.parse(args("selector", ".item")); fail("缺 fields 应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("需要 fields")); }
        JsonObject fieldsArray = args("selector", ".item"); fieldsArray.add("fields", new JsonArray());
        try { BrowserReadAll.parse(fieldsArray); fail("fields 数组应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("fields 必须是对象")); }
        try { BrowserReadAll.parse(args("selector", ".item", "fields", new JsonObject())); fail("空 fields 应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("不能为空")); }
        JsonObject noSelector = new JsonObject(); noSelector.add("name", new JsonObject());
        try { BrowserReadAll.parse(args("selector", ".item", "fields", noSelector)); fail("字段缺 selector 应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("缺少 selector")); }
        JsonObject badFieldSelector = new JsonObject();
        JsonArray fsa = new JsonArray(); fsa.add("span"); JsonObject fs = new JsonObject(); fs.add("selector", fsa);
        badFieldSelector.add("name", fs);
        try { BrowserReadAll.parse(args("selector", ".item", "fields", badFieldSelector)); fail("字段 selector 数组应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("必须是非空字符串")); }
        JsonObject unknownKey = new JsonObject();
        JsonObject uk = new JsonObject(); uk.addProperty("selector", "span"); uk.addProperty("attribute", "href");
        unknownKey.add("name", uk);
        try { BrowserReadAll.parse(args("selector", ".item", "fields", unknownKey)); fail("不认识的字段键应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("只支持 selector 与 attr")); }
        JsonObject badAttr = new JsonObject();
        badAttr.add("name", field("a", "html"));
        try { BrowserReadAll.parse(args("selector", ".item", "fields", badAttr)); fail("不支持的 attr 应拒绝"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("只能是 text / href / value")); }
    }

    @Test public void nonScalarArgumentsAreRejectedInValidateInputHighRiskAndExecute() throws Exception {
        BrowserActionTool tool = new BrowserActionTool(new BrowserContentExtractionTest.NashornSession(listPage()));
        JsonArray arr = new JsonArray(); arr.add("a"); arr.add("b");
        JsonObject fieldsArray = args("action", "read_all", "selector", ".item"); fieldsArray.add("fields", arr);
        assertTrue("非标量 fields 按高危 fail-closed", tool.isHighRisk(fieldsArray));
        assertFalse(tool.validateInput(fieldsArray).ok);
        ToolResult badFields = tool.execute(fieldsArray);
        assertFalse(badFields.ok);
        assertTrue(badFields.noSideEffect);

        JsonObject nestedArray = args("action", "read_all", "selector", ".item");
        JsonObject fields = new JsonObject();
        JsonObject spec = new JsonObject();
        JsonArray sa = new JsonArray(); sa.add("span.name"); spec.add("selector", sa);
        fields.add("name", spec);
        nestedArray.add("fields", fields);
        assertTrue("字段 selector 单元素数组不能静默解包", tool.isHighRisk(nestedArray));
        assertFalse(tool.validateInput(nestedArray).ok);
        ToolResult badNested = tool.execute(nestedArray);
        assertFalse(badNested.ok);
        assertTrue(badNested.noSideEffect);

        JsonObject limitArray = args("action", "read_all", "selector", ".item", "fields", fields());
        limitArray.add("limit", arr);
        assertTrue(tool.isHighRisk(limitArray));
        ValidationResult invalid = tool.validateInput(limitArray);
        assertFalse(invalid.ok);
        ToolResult badLimit = tool.execute(limitArray);
        assertFalse(badLimit.ok);
        assertTrue(badLimit.noSideEffect);
    }

    @Test public void toolResultWithoutSnapshotExplainsMissingRefsAndEmptyLists() throws Exception {
        BrowserContentExtractionTest.NashornSession session = new BrowserContentExtractionTest.NashornSession(listPage());
        BrowserActionTool tool = new BrowserActionTool(session);
        ToolResult result = tool.execute(args("action", "read_all", "selector", ".item", "fields", fields()));
        assertTrue(result.output, result.ok);
        JsonObject out = JsonParser.parseString(result.output).getAsJsonObject();
        assertEquals("read_all", out.get("kind").getAsString());
        assertEquals(".item", out.get("selector").getAsString());
        assertEquals(50, out.get("limit").getAsInt());
        assertEquals(3, out.get("count").getAsInt());
        assertEquals(3, out.get("matched").getAsInt());
        assertFalse(out.get("truncated").getAsBoolean());
        assertFalse(out.get("refsAttached").getAsBoolean());
        assertTrue(out.get("hint").getAsString().contains("没有 AX 快照"));
        assertEquals("影子条目", out.getAsJsonArray("records").get(1).getAsJsonObject().get("name").getAsString());
        assertTrue("read_all 是只读动作，不能点任何元素", (Boolean) session.engine.eval("clicked===null"));

        ToolResult empty = tool.execute(args("action", "read_all", "selector", ".none", "fields", fields()));
        assertTrue(empty.output, empty.ok);
        JsonObject emptyOut = JsonParser.parseString(empty.output).getAsJsonObject();
        assertEquals(0, emptyOut.get("count").getAsInt());
        assertTrue(emptyOut.get("hint").getAsString().contains("空列表"));
    }

    private static AccessibilitySnapshot snapshotAt(String url, long version) {
        JsonArray nodes = new JsonArray();
        nodes.add(axNode("n1", "button", "打开", 101));
        nodes.add(axNode("n2", "link", "第二行操作", 102));
        JsonObject tree = new JsonObject(); tree.add("nodes", nodes);
        return AccessibilitySnapshot.from(Collections.singletonList(
                new AccessibilitySnapshot.Frame("F1", null, "", url, tree, null)),
                1280, 720, version, "doc|" + url + "|3", "请假列表", url);
    }

    private static JsonObject axNode(String id, String role, String name, int backend) {
        JsonObject node = new JsonObject();
        node.addProperty("nodeId", id);
        node.addProperty("ignored", false);
        JsonObject r = new JsonObject(); r.addProperty("value", role); node.add("role", r);
        JsonObject n = new JsonObject(); n.addProperty("value", name); node.add("name", n);
        node.addProperty("backendDOMNodeId", backend);
        return node;
    }

    private static JsonObject meta(String recordsJson, String url, int matched, boolean truncated) {
        JsonObject value = new JsonObject();
        value.add("records", JsonParser.parseString(recordsJson).getAsJsonArray());
        value.addProperty("matched", matched);
        value.addProperty("truncated", truncated);
        value.addProperty("title", "请假列表");
        value.addProperty("url", url);
        return value;
    }

    /** 替身：验证有快照时把行 / 首个可操作元素映射成快照 ref，并走完释放对象组的收尾 */
    static class RefSession extends BrowserSession {
        final AccessibilitySnapshot snapshot;
        final JsonObject meta;
        int released;
        RefSession(AccessibilitySnapshot snapshot, JsonObject meta) {
            super(null, new CdpClient(100, 100));
            this.snapshot = snapshot;
            this.meta = meta;
        }
        @Override public EnterContext enterContext(String targetId) {
            return new EnterContext(true, snapshot, snapshot.version(), false, false, false, snapshot.url(), BrowserPolicy.none());
        }
        @Override synchronized JsonObject evaluateScript(String expression, String objectGroup, boolean returnByValue) {
            JsonObject r = new JsonObject();
            r.addProperty("objectId", "root-1");
            return r;
        }
        @Override synchronized JsonObject callOnResult(String objectId, String group, String fn, boolean byValue, String... args) {
            JsonObject result = new JsonObject();
            if (fn.contains("this.records")) {
                result.add("value", meta.deepCopy());
            } else if (fn.contains("this.rows")) {
                result.addProperty("objectId", "rows-1");
            } else if (fn.contains("this.actions")) {
                result.addProperty("objectId", "actions-1");
            }
            return result;
        }
        @Override synchronized JsonObject objectProperties(String objectId, String group) {
            JsonArray entries = new JsonArray();
            if ("rows-1".equals(objectId)) {
                entries.add(propEntry("0", "row-0"));
                entries.add(propEntry("1", "row-1"));
            } else if ("actions-1".equals(objectId)) {
                entries.add(propEntry("0", "act-0"));
                JsonObject nullEntry = new JsonObject();
                nullEntry.addProperty("name", "1");
                JsonObject nullValue = new JsonObject();
                nullValue.addProperty("type", "object");
                nullValue.addProperty("subtype", "null");
                nullEntry.add("value", nullValue);
                entries.add(nullEntry);
            }
            JsonObject r = new JsonObject(); r.add("result", entries);
            return r;
        }
        private static JsonObject propEntry(String name, String objectId) {
            JsonObject entry = new JsonObject();
            entry.addProperty("name", name);
            JsonObject value = new JsonObject();
            value.addProperty("objectId", objectId);
            entry.add("value", value);
            return entry;
        }
        @Override synchronized int backendNodeIdOfObject(String objectId, String group) {
            if ("act-0".equals(objectId)) return 101;
            if ("row-0".equals(objectId)) return 100;
            if ("row-1".equals(objectId)) return 102;
            return 0;
        }
        @Override synchronized void releaseScriptGroup(String objectGroup) { released++; }
    }

    @Test public void recordsCarryActionableRefsFromTheLatestSnapshot() throws Exception {
        AccessibilitySnapshot snap = snapshotAt("http://oa.corp/list", 7);
        JsonObject meta = meta("[{\"name\":\"甲\"},{\"name\":\"乙\"}]", "http://oa.corp/list", 2, false);
        RefSession session = new RefSession(snap, meta);
        ToolResult result = new BrowserActionTool(session).execute(args("action", "read_all", "selector", ".item", "fields", fields()));
        assertTrue(result.output, result.ok);
        JsonObject out = JsonParser.parseString(result.output).getAsJsonObject();
        assertTrue(out.get("refsAttached").getAsBoolean());
        assertEquals("ax-7", out.get("snapshotVersion").getAsString());
        JsonArray records = out.getAsJsonArray("records");
        JsonObject first = records.get(0).getAsJsonObject();
        JsonObject second = records.get(1).getAsJsonObject();
        assertTrue("首条应带行内操作元素的 ref", first.has("ref") && first.get("ref").isJsonPrimitive());
        assertEquals("首条直接点行里的操作按钮", "e1", first.get("ref").getAsString());
        assertTrue("第二条应退回行本身的 ref", second.has("ref") && second.get("ref").isJsonPrimitive());
        assertEquals("没有可操作元素时退回行本身的 ref", "e2", second.get("ref").getAsString());
        assertEquals("对象组用后释放", 1, session.released);
    }

    @Test public void staleSnapshotUrlOrFrameSelectorLeavesRefsOffWithAHint() throws Exception {
        AccessibilitySnapshot other = snapshotAt("http://oa.corp/other", 9);
        RefSession stale = new RefSession(other, meta("[{\"name\":\"甲\"}]", "http://oa.corp/list", 1, false));
        ToolResult staleResult = new BrowserActionTool(stale).execute(args("action", "read_all", "selector", ".item", "fields", fields()));
        assertTrue(staleResult.output, staleResult.ok);
        JsonObject staleOut = JsonParser.parseString(staleResult.output).getAsJsonObject();
        assertFalse(staleOut.get("refsAttached").getAsBoolean());
        assertTrue(staleOut.get("hint").getAsString().contains("地址和当前页面不一致"));
        assertEquals(1, stale.released);
        assertTrue("页面地址不一致时不该再取句柄", staleOut.getAsJsonArray("records").get(0).getAsJsonObject().has("name"));

        // frameSelector 路径不尝试映射主文档快照 ref
        class FrameSession extends BrowserSession {
            final String metaJson;
            FrameSession(String metaJson) { super(null, new CdpClient(100, 100)); this.metaJson = metaJson; }
            @Override public EnterContext enterContext(String targetId) { return new EnterContext(true, snapshotAt("http://oa.corp/list", 3), 3, false, false, false, "http://oa.corp/list", BrowserPolicy.none()); }
            @Override synchronized String inspect(String expression) { return metaJson; }
        }
        String metaJson = meta("[{\"name\":\"甲\"}]", "http://oa.corp/list", 1, false).toString();
        ToolResult frameResult = new BrowserActionTool(new FrameSession(metaJson))
                .execute(args("action", "read_all", "selector", ".item", "fields", fields(), "frameSelector", "#fr"));
        assertTrue(frameResult.output, frameResult.ok);
        JsonObject frameOut = JsonParser.parseString(frameResult.output).getAsJsonObject();
        assertFalse(frameOut.get("refsAttached").getAsBoolean());
        assertTrue(frameOut.get("hint").getAsString().contains("frameSelector"));
    }

    @Test public void readAllIsReadOnlyInGuardGrantsAndSiteLockAndSchemaAdvertisesParameters() throws Exception {
        JsonObject args = args("action", "read_all", "selector", ".item", "fields", fields());
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction", args));
        assertTrue(AutomationGrants.covers(Collections.singletonList(AutomationGrants.BROWSER_READ), null, null, "BrowserAction", args));
        assertFalse(SiteLockManager.isWrite("read_all"));
        BrowserActionTool tool = new BrowserActionTool((BrowserSession) null);
        assertFalse(tool.isHighRisk(args));
        String description = tool.description();
        assertTrue("常驻说明保留只读动作", description.length() <= 350 && description.contains("read_all") && description.contains("extract_content"));
        String help = BrowserActionTool.helpText("content");
        for (String word : new String[]{"read_all", "fields", "attr", "text", "href", "value", "limit", "200", "50", "Shadow DOM"})
            assertTrue("帮助文案应写清 " + word, help.contains(word));
        JsonObject props = tool.schema().getAsJsonObject("properties");
        assertTrue(props.has("within") && props.has("fields") && props.has("limit"));
        assertEquals("object", props.getAsJsonObject("fields").get("type").getAsString());
        assertEquals("integer", props.getAsJsonObject("limit").get("type").getAsString());
        assertTrue(props.getAsJsonObject("fields").get("description").getAsString().contains("href"));
    }

    /** P1-2：read_all 的 attr=value 对 input[type=password] 必须脱敏（与 BrowserForm / BrowserReliability 同口径）。 */
    @Test public void passwordInputValueIsMaskedAndEmptyPasswordStaysEmpty() throws Exception {
        String page = ""
                + "var r1=E('div',{class:'item'},[E('input',{type:'password',value:'s3cr3t'})]);\n"
                + "var r2=E('div',{class:'item'},[E('input',{type:'password',value:''})]);\n"
                + "var r3=E('div',{class:'item'},[E('input',{type:'text',value:'plain'})]);\n"
                + "var document=D([E('html',{},[E('body',{},[r1,r2,r3])])]);\n"
                + "document.title='表单';document.location.href='http://oa.corp/form';\n";
        BrowserContentExtractionTest.NashornSession session = new BrowserContentExtractionTest.NashornSession(page);
        JsonObject out = runScript(session, args("selector", ".item", "fields", fields()), false);
        JsonArray records = out.getAsJsonArray("records");
        assertEquals("已填密码框只回 ***", "***", records.get(0).getAsJsonObject().get("value").getAsString());
        assertEquals("空密码框回空串", "", records.get(1).getAsJsonObject().get("value").getAsString());
        assertEquals("普通文本框不受影响", "plain", records.get(2).getAsJsonObject().get("value").getAsString());
    }

    /** P3-3：metaUrl / snapshot.url 任一为空都按严格 fail-closed 不挂 ref。 */
    @Test public void blankMetaOrSnapshotUrlStrictlyLeavesRefsOff() throws Exception {
        AccessibilitySnapshot snapshotWithUrl = snapshotAt("http://oa.corp/list", 7);
        RefSession metaEmpty = new RefSession(snapshotWithUrl, meta("[{\"name\":\"甲\"}]", "", 1, false));
        ToolResult r1 = new BrowserActionTool(metaEmpty).execute(args("action", "read_all", "selector", ".item", "fields", fields()));
        assertTrue(r1.output, r1.ok);
        JsonObject o1 = JsonParser.parseString(r1.output).getAsJsonObject();
        assertFalse("metaUrl 为空不挂 ref", o1.get("refsAttached").getAsBoolean());
        assertFalse(o1.getAsJsonArray("records").get(0).getAsJsonObject().has("ref"));
        assertEquals(1, metaEmpty.released);

        AccessibilitySnapshot snapshotEmpty = snapshotAt("", 8);
        RefSession snapshotUrlEmpty = new RefSession(snapshotEmpty, meta("[{\"name\":\"甲\"}]", "http://oa.corp/list", 1, false));
        ToolResult r2 = new BrowserActionTool(snapshotUrlEmpty).execute(args("action", "read_all", "selector", ".item", "fields", fields()));
        assertTrue(r2.output, r2.ok);
        JsonObject o2 = JsonParser.parseString(r2.output).getAsJsonObject();
        assertFalse("snapshot.url 为空不挂 ref", o2.get("refsAttached").getAsBoolean());
        assertFalse(o2.getAsJsonArray("records").get(0).getAsJsonObject().has("ref"));
        assertEquals(1, snapshotUrlEmpty.released);
    }
}
