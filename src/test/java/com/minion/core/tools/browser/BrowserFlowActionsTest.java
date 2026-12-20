package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@code BrowserAction} 的流程动作里不碰页面的那一段（内网浏览器方案 BR16）：flow_list / flow_get / flow_save 的规矩
 * （存之前校验、一律要用户在确认卡上同意、确认卡上写清每一步做什么、改的时候只动带了的字段），和 flow_run 动页面之前的检查
 * （参数缺没缺、类型对不对、关联的站点档案在不在）。
 *
 * <p>不要 Chrome：管理器配的是一个不存在的浏览器路径，这些用例没有一个走到连接那一步（流程里带句柄，跑完核对步骤记录里只有 flow_run 自己那一条）。
 * 真正跑起来的在 {@link BrowserFlowRealTest}。</p>
 */
public class BrowserFlowActionsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private BrowserManager manager;
    private BrowserTabHandle handle;
    private BrowserActionTool tool;
    private FakeConfirmUi ui;
    private BrowserSiteStore sites;
    private BrowserFlowStore store;
    private Path ws;

    @Before public void setUp() throws Exception {
        BrowserConfig config = new BrowserConfig();
        // 只是要让 session() 建得出会话；路径不存在，这些用例也没有一个去连浏览器
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        manager = new BrowserManager(config);
        sites = new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites"));
        store = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"), sites);
        manager.setSites(sites);
        manager.setFlows(store);
        ws = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(ws);
        ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        handle = new BrowserTabHandle();
        tool = rig(ui, handle);
    }

    @After public void tearDown() {
        if (manager != null) manager.shutdown();
    }

    private BrowserActionTool rig(FakeConfirmUi confirmUi, BrowserTabHandle tab) {
        return new BrowserActionTool(manager, new Workspace(ws.toString()), tab,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), confirmUi).forSession("sess-flow"));
    }

    /** 步骤记录去掉用时（「flow_run ✗ 0.0s」→「flow_run ✗」），用时会随机器负载变 */
    private static List<String> labels(List<String> steps) {
        List<String> out = new java.util.ArrayList<String>();
        for (String step : steps) out.add(step.replaceAll(" [0-9.]+s$", ""));
        return out;
    }

    private static JsonObject json(String text) {
        try { return new JsonParser().parse(text).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + text, notJson); }
    }

    private static JsonObject args(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i++) {
            Object v = pairs[i + 1];
            if (v instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) v);
            else if (v instanceof JsonObject) o.add(String.valueOf(pairs[i]), (JsonObject) v);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(v));
            i++;
        }
        return o;
    }

    private ToolResult call(Object... pairs) { return tool.execute(args(pairs)); }

    private static JsonObject flowJson() {
        return json("{\"id\":\"oa-leave\",\"name\":\"OA请假记录导出\",\"site\":\"oa\","
                + "\"inputs\":[{\"name\":\"month\",\"required\":true,\"description\":\"yyyy-MM\"}],"
                + "\"steps\":[{\"action\":\"open\",\"url\":\"${site.entryUrl}/leave\"},{\"action\":\"ax_snapshot\",\"name\":\"snap\"},"
                + "{\"action\":\"type\",\"selector\":\"#month\",\"value\":\"${month}\"}],\"outputs\":{\"file\":\"${out}/leave-${month}.csv\"}}");
    }

    private void hasSite(String id) throws IOException { sites.save(BrowserSite.of(id, "办公" + id, "http://" + id + ".corp.local")); }

    private void saveApproved() throws IOException {
        hasSite("oa");
        ToolResult saved = call("action", "flow_save", "userConfirmed", true, "flow", flowJson());
        assertTrue(saved.output, saved.ok);
        ui.asked.clear();
    }

    private static List<String> strings(JsonArray a) {
        String[] out = new String[a.size()];
        for (int i = 0; i < a.size(); i++) out[i] = a.get(i).getAsString();
        return Arrays.asList(out);
    }

    // ==================== flow_list / flow_get ====================

    @Test public void aToolWithoutAFlowStoreSaysSo() {
        manager.setFlows(null);
        ToolResult out = call("action", "flow_list");
        assertFalse(out.ok);
        assertTrue(out.output, out.output.contains("没有流程目录：这个浏览器会话不是由插件建出来的，或者没挂流程目录"));
        assertTrue(call("action", "flow_get", "flowId", "oa-leave").output.contains("没有流程目录"));
        assertTrue(call("action", "flow_save", "flow", flowJson()).output.contains("没有流程目录"));
        assertTrue(call("action", "flow_run", "flowId", "oa-leave").output.contains("没有流程目录"));
    }

    @Test public void flowListShowsEveryFlowWithItsStepsAndInputs() throws Exception {
        saveApproved();
        assertTrue("还没有第二个", json(call("action", "flow_list").output).getAsJsonArray("flows").size() == 1);
        BrowserFlow other = BrowserFlow.of("oa-report", "报表");
        other.notes = "每周一跑";
        other.steps.add(new JsonParser().parse("{\"action\":\"status\"}"));
        store.save(other);
        Files.write(store.dir().resolve("broken.json"), "{ 不是 JSON".getBytes(StandardCharsets.UTF_8));
        ToolResult out = call("action", "flow_list");
        assertTrue(out.output, out.ok);
        JsonObject list = json(out.output);
        assertEquals(store.dir().toString(), list.get("dir").getAsString());
        assertEquals(2, list.getAsJsonArray("flows").size());
        JsonObject first = list.getAsJsonArray("flows").get(0).getAsJsonObject();
        assertEquals("oa-leave", first.get("id").getAsString());
        assertEquals("OA请假记录导出", first.get("name").getAsString());
        assertEquals("oa", first.get("site").getAsString());
        assertEquals(Arrays.asList("open", "ax_snapshot", "type"), strings(first.getAsJsonArray("steps")));
        assertEquals("month", first.getAsJsonArray("inputs").get(0).getAsJsonObject().get("name").getAsString());
        assertTrue(first.getAsJsonArray("inputs").get(0).getAsJsonObject().get("required").getAsBoolean());
        assertTrue(first.get("updatedAt").getAsString().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}"));
        JsonObject second = list.getAsJsonArray("flows").get(1).getAsJsonObject();
        assertEquals("oa-report", second.get("id").getAsString());
        assertEquals("备注也带着，模型不用再 flow_get 一遍", "每周一跑", second.get("notes").getAsString());
        assertFalse("没有站点就不带 site", second.has("site"));
        assertEquals("读不出来的文件在这里说", 1, list.getAsJsonArray("problems").size());
        assertTrue(list.getAsJsonArray("problems").get(0).getAsString().startsWith("broken.json: 读不出来"));
        assertTrue(list.get("hint").getAsString().contains("flow_run"));
        store.remove("oa-report");
        Files.delete(store.dir().resolve("broken.json"));
    }

    @Test public void flowGetNeedsAnIdAndKnowsWhatExists() throws Exception {
        assertTrue(call("action", "flow_get").output.contains("flow_get 需要 flowId"));
        assertTrue(call("action", "flow_get", "flowId", "nope").output.contains("没有这个流程：nope"));
        saveApproved();
        ToolResult out = call("action", "flow_get", "flowId", "oa-leave");
        assertTrue(out.output, out.ok);
        JsonObject one = json(out.output);
        assertTrue("flow_get 回的是整份流程：" + one, one.has("id") && one.has("name") && one.has("steps") && one.has("file"));
        assertEquals("oa-leave", one.get("id").getAsString());
        assertEquals("OA请假记录导出", one.get("name").getAsString());
        assertEquals(3, one.getAsJsonArray("steps").size());
        assertEquals("读出来的已经是规范化之后的样子", "Browser", one.getAsJsonArray("steps").get(0).getAsJsonObject().get("tool").getAsString());
        assertEquals(store.fileOf("oa-leave").toString(), one.get("file").getAsString());
        assertEquals("看 / 列 / 存只记自己那一条步骤记录，页面上什么都没做",
                Arrays.asList("flow_get ✗", "flow_get ✗", "flow_save ✓", "flow_get ✓"), labels(handle.recentSteps()));
    }

    // ==================== flow_save ====================

    @Test public void flowSaveNeedsAFlowObject() {
        ToolResult out = call("action", "flow_save", "userConfirmed", true);
        assertFalse(out.ok);
        assertTrue(out.output, out.output.contains("flow_save 需要 flow（一份流程的 JSON 对象"));
        assertTrue(call("action", "flow_save", "flow", "x").output.contains("flow_save 需要 flow"));
        assertTrue("没有问用户", ui.asked.isEmpty());
    }

    @Test public void aNewFlowIsSavedOnlyAfterTheUserAgrees() throws Exception {
        hasSite("oa");
        ToolResult bare = call("action", "flow_save", "flow", flowJson());
        assertFalse(bare.ok);
        assertTrue(bare.output, bare.output.contains("流程没有保存：新建流程「OA请假记录导出（oa-leave）」"));
        assertTrue(bare.output, bare.output.contains("先向用户说明这个流程每一步做什么") && bare.output.contains("带 userConfirmed=true"));
        assertTrue("还没取得用户的同意，不弹卡", ui.asked.isEmpty());
        assertNull("没有存", store.get("oa-leave"));
        assertFalse(Files.exists(store.dir()));

        ToolResult refused = rig(new FakeConfirmUi(ConfirmUi.Decision.REJECT), new BrowserTabHandle())
                .execute(args("action", "flow_save", "userConfirmed", true, "flow", flowJson()));
        assertFalse(refused.ok);
        assertTrue(refused.output, refused.output.contains("用户没有确认，或者当前运行环境没有确认通道"));
        assertNull("用户拒绝就不存", store.get("oa-leave"));

        ToolResult saved = call("action", "flow_save", "userConfirmed", true, "flow", flowJson());
        assertTrue(saved.output, saved.ok);
        assertEquals("这一回问了一次用户", 1, ui.asked.size());
        JsonObject out = json(saved.output);
        assertTrue(out.get("saved").getAsBoolean());
        assertTrue(out.get("created").getAsBoolean());
        assertEquals(Arrays.asList("name", "site", "inputs", "steps", "outputs"), strings(out.getAsJsonArray("changed")));
        assertEquals("id 不算改的字段（它只在新建的时候定下来）", 0, out.getAsJsonArray("ignored").size());
        assertEquals("oa-leave", out.getAsJsonObject("flow").get("id").getAsString());
        assertTrue(out.get("hint").getAsString().contains("flowId=oa-leave"));
        assertTrue(Files.isRegularFile(store.dir().resolve("oa-leave.json")));
        assertEquals("存下去的是规范化之后的样子", "Browser", store.get("oa-leave").steps.get(0).getAsJsonObject().get("tool").getAsString());
    }

    @Test public void theConfirmationCardSaysWhatTheFlowDoes() throws Exception {
        hasSite("oa");
        call("action", "flow_save", "userConfirmed", true, "flow", flowJson());
        assertEquals(1, ui.asked.size());
        String card = ui.asked.get(0);
        assertTrue(card, card.contains("新建流程「OA请假记录导出（oa-leave）」：站点 oa；3 步（open → ax_snapshot → type）；参数 month（必填）；输出 file"));
        assertTrue(card, card.contains("存在 " + store.fileOf("oa-leave")));
    }

    /** 确认卡上写的是存下去之后的样子（去了首尾空白的），不是模型交上来的原始文字 */
    @Test public void theConfirmationCardShowsTheFlowAsItWillBeStored() throws Exception {
        hasSite("oa");
        JsonObject spaced = flowJson();
        spaced.addProperty("name", "  请假导出  ");
        spaced.addProperty("site", " oa ");
        ToolResult out = call("action", "flow_save", "userConfirmed", true, "flow", spaced);
        assertTrue(out.output, out.ok);
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("新建流程「请假导出（oa-leave）」：站点 oa；"));
        assertFalse(ui.asked.get(0), ui.asked.get(0).contains("「  请假导出"));
        assertEquals("请假导出", store.get("oa-leave").name);
    }

    /** 没给的可选参数不算错：流程照跑（这里第一步因为没有绑 Browser 工具而停下，说明已经过了参数检查） */
    @Test public void anOptionalInputMayBeLeftOut() throws Exception {
        BrowserFlow f = BrowserFlow.of("opt", "可选参数");
        f.inputs.add(optional("note"));
        f.steps.add(new JsonParser().parse("{\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}"));
        store.save(f);
        JsonObject report = json(call("action", "flow_run", "flowId", "opt").output);
        assertEquals(report.toString(), 1, report.get("step").getAsInt());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().contains("没有把 Browser 工具接给 BrowserAction"));
        report = json(call("action", "flow_run", "flowId", "opt", "inputs", json("{\"note\":\"  \"}")).output);
        assertEquals("给了空白也算没给", 1, report.get("step").getAsInt());
    }

    private static BrowserFlow.Input optional(String name) {
        BrowserFlow.Input in = new BrowserFlow.Input();
        in.name = name; in.required = false;
        return in;
    }

    @Test public void savingIsRefusedWhileTheFlowHasProblems() throws Exception {
        hasSite("oa");
        JsonObject nested = flowJson();
        nested.add("steps", new JsonParser().parse("[{\"action\":\"flow_run\",\"flowId\":\"oa-leave\"}]"));
        ToolResult out = call("action", "flow_save", "userConfirmed", true, "flow", nested);
        assertFalse(out.ok);
        assertTrue(out.output, out.output.startsWith("流程不合规，没有保存：\n- ") && out.output.contains("的 action「flow_run」不能写进流程"));
        JsonObject missingSite = flowJson();
        missingSite.addProperty("site", "hr");
        assertTrue(call("action", "flow_save", "userConfirmed", true, "flow", missingSite).output.contains("site「hr」没有对应的站点档案"));
        JsonObject noSteps = flowJson();
        noSteps.add("steps", new JsonArray());
        assertTrue(call("action", "flow_save", "userConfirmed", true, "flow", noSteps).output.contains("steps 至少要有一步"));
        JsonObject undefined = flowJson();
        undefined.add("steps", new JsonParser().parse("[{\"action\":\"type\",\"selector\":\"#month\",\"value\":\"${nope}\"}]"));
        assertTrue("用到了没定义的变量也不存", call("action", "flow_save", "userConfirmed", true, "flow", undefined).output.contains("用到了没有定义的变量 nope"));
        assertTrue("有问题的不问用户", ui.asked.isEmpty());
        assertNull(store.get("oa-leave"));
    }

    @Test public void shapesThatAreNotFlowFieldsAreReportedNotSaved() throws Exception {
        hasSite("oa");
        JsonObject[] bad = {
                flow("steps", new JsonParser().parse("\"x\""), "flow 里的 steps 要是数组"),
                flow("steps", new JsonParser().parse("[\"x\"]"), "flow 里的 steps 每一项要是对象"),
                flow("inputs", new JsonParser().parse("5"), "flow 里的 inputs 要是数组"),
                flow("inputs", new JsonParser().parse("[\"x\"]"), "flow 里的 inputs 每一项要是对象"),
                flow("inputs", new JsonParser().parse("[{\"name\":\"m\",\"required\":\"yes\"}]"), "required 要是 true / false"),
                flow("outputs", new JsonParser().parse("[\"a\"]"), "flow 里的 outputs 要是对象"),
                flow("outputs", new JsonParser().parse("{\"a\":5}"), "flow 里的 outputs 的值要是字符串"),
                flow("name", new JsonParser().parse("5"), "flow 里的 name 要是字符串")};
        for (JsonObject wrong : bad) {
            ToolResult out = call("action", "flow_save", "userConfirmed", true, "flow", wrong);
            assertFalse(wrong.toString(), out.ok);
            assertTrue(wrong.toString() + " → " + out.output, out.output.startsWith("流程不合规，没有保存：\n- ") && out.output.contains(expected(wrong)));
        }
        assertTrue(ui.asked.isEmpty());
        assertNull(store.get("oa-leave"));
    }

    private static JsonObject flow(String key, com.google.gson.JsonElement value, String expected) {
        JsonObject o = flowJson();
        o.add(key, value);
        o.addProperty("__expected", expected);
        return o;
    }

    private static String expected(JsonObject o) { return o.get("__expected").getAsString(); }

    @Test public void anExistingFlowIsChangedOnlyInTheFieldsGiven() throws Exception {
        saveApproved();
        JsonObject patch = json("{\"name\":\"请假导出（改名）\"}");
        ToolResult out = call("action", "flow_save", "flowId", "oa-leave", "userConfirmed", true, "flow", patch);
        assertTrue(out.output, out.ok);
        JsonObject result = json(out.output);
        assertFalse(result.get("created").getAsBoolean());
        assertEquals(Arrays.asList("name"), strings(result.getAsJsonArray("changed")));
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("修改流程「请假导出（改名）（oa-leave）」") && ui.asked.get(0).contains("；改的字段：name。存在 "));
        BrowserFlow back = store.get("oa-leave");
        assertEquals("请假导出（改名）", back.name);
        assertEquals("没带的字段保持原值", "oa", back.site);
        assertEquals(3, back.steps.size());
        assertEquals("${out}/leave-${month}.csv", back.outputs.get("file"));
        assertEquals(1, back.inputs.size());

        JsonObject onlySteps = json("{\"steps\":[{\"action\":\"status\"}]}");
        out = call("action", "flow_save", "flowId", "oa-leave", "userConfirmed", true, "flow", onlySteps);
        assertTrue(out.output, out.ok);
        assertEquals("带了的整项替换", Arrays.asList("steps"), strings(json(out.output).getAsJsonArray("changed")));
        assertEquals(1, store.get("oa-leave").steps.size());

        JsonObject extra = json("{\"notes\":\"只改备注\",\"foo\":1}");
        out = call("action", "flow_save", "flowId", "oa-leave", "userConfirmed", true, "flow", extra);
        assertTrue(out.output, out.ok);
        assertEquals("不认识的字段不改，回在 ignored 里", Arrays.asList("foo"), strings(json(out.output).getAsJsonArray("ignored")));
        assertEquals("只改备注", store.get("oa-leave").notes);
        assertEquals(1, store.get("oa-leave").steps.size());

        // 带了空值 = 清空这一项（和站点档案同一个规矩）
        out = call("action", "flow_save", "flowId", "oa-leave", "userConfirmed", true, "flow", json("{\"site\":\"\",\"inputs\":[],\"outputs\":{}}"));
        assertTrue(out.output, out.ok);
        assertEquals(Arrays.asList("site", "inputs", "outputs"), strings(json(out.output).getAsJsonArray("changed")));
        back = store.get("oa-leave");
        assertEquals("站点去掉了", "", back.site);
        assertTrue("参数清空了", back.inputs.isEmpty());
        assertTrue("输出清空了", back.outputs.isEmpty());
        assertEquals("没带的 notes 还在", "只改备注", back.notes);
    }

    @Test public void theIdOfAFlowCannotBeChangedWhileSaving() throws Exception {
        saveApproved();
        JsonObject other = flowJson();
        other.addProperty("id", "other");
        ToolResult out = call("action", "flow_save", "flowId", "oa-leave", "userConfirmed", true, "flow", other);
        assertFalse(out.ok);
        assertTrue(out.output, out.output.contains("flow 里的 id（other）和 flowId（oa-leave）不一致"));
        assertNull(store.get("other"));
        JsonObject noId = flowJson();
        noId.remove("id");
        assertTrue(call("action", "flow_save", "userConfirmed", true, "flow", noId).output.contains("流程要带 id"));
        JsonObject badId = flowJson();
        badId.addProperty("id", "OA");
        assertTrue(call("action", "flow_save", "userConfirmed", true, "flow", badId).output.contains("id 只能是小写字母、数字、下划线、连字符"));
        assertTrue(ui.asked.isEmpty());
    }

    @Test public void aToolWithoutAConfirmChannelCannotSave() throws Exception {
        hasSite("oa");
        BrowserActionTool bare = new BrowserActionTool(manager, new Workspace(ws.toString()));
        ToolResult out = bare.execute(args("action", "flow_save", "userConfirmed", true, "flow", flowJson()));
        assertFalse(out.ok);
        assertTrue(out.output, out.output.contains("这个会话没有用户确认通道"));
        assertNull(store.get("oa-leave"));
    }

    // ==================== flow_run：动页面之前的检查 ====================

    @Test public void flowRunNeedsASavedFlow() {
        assertTrue(call("action", "flow_run").output.contains("flow_run 需要 flowId"));
        assertTrue(call("action", "flow_run", "flowId", "nope").output.contains("没有这个流程：nope"));
    }

    @Test public void flowRunChecksTheInputsBeforeTouchingThePage() throws Exception {
        saveApproved();
        String[][] cases = {
                {"", "缺少必填参数「month」（yyyy-MM）"},
                {"\"inputs\":{\"month\":\"\"}", "缺少必填参数「month」"},
                {"\"inputs\":{\"x\":\"1\"}", "没有叫「x」的参数（它要的是：month（必填））"},
                {"\"inputs\":{\"month\":{\"a\":1}}", "参数「month」要是字符串，现在给的是一个对象"},
                {"\"inputs\":{\"month\":[\"1\"]}", "参数「month」要是字符串，现在给的是一个数组"},
                {"\"inputs\":[]", "flow_run 的 inputs 要是对象"}};
        for (String[] c : cases) {
            JsonObject a = (JsonObject) new JsonParser().parse("{\"action\":\"flow_run\",\"flowId\":\"oa-leave\"" + (c[0].isEmpty() ? "" : "," + c[0]) + "}");
            ToolResult out = tool.execute(a);
            assertFalse(c[0], out.ok);
            JsonObject report = json(out.output);
            assertEquals(c[0] + " → " + out.output, "failed", report.get("status").getAsString());
            assertEquals(c[0], 0, report.get("step").getAsInt());
            assertEquals(c[0], 0, report.getAsJsonArray("steps").size());
            assertTrue(c[0] + " → " + out.output, report.get("error").getAsString().contains(c[1]));
            assertEquals("oa-leave", report.get("flow").getAsString());
            assertFalse("没到页面那一步，不截图", report.has("screenshot") || report.has("screenshotProblem"));
        }
        assertEquals("每回都只有 flow_run 自己那一条步骤记录（没有页面上的步骤；最前面那条是存流程时留下的）", Arrays.asList(
                        "flow_save ✓", "flow_run ✗", "flow_run ✗", "flow_run ✗", "flow_run ✗", "flow_run ✗", "flow_run ✗"),
                labels(handle.recentSteps()));
        assertFalse("没有建输出目录", Files.exists(ws.resolve("browser-flows")));
    }

    @Test public void aFlowWhoseSiteProfileIsMissingStopsBeforeTheFirstStep() throws Exception {
        saveApproved();
        assertTrue(sites.remove("oa"));
        JsonObject a = json("{\"action\":\"flow_run\",\"flowId\":\"oa-leave\",\"inputs\":{\"month\":\"2026-11\"}}");
        ToolResult out = tool.execute(a);
        assertFalse(out.ok);
        JsonObject report = json(out.output);
        assertEquals("failed", report.get("status").getAsString());
        assertEquals(0, report.get("step").getAsInt());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().contains("流程关联的站点档案「oa」不存在"));
        assertEquals(0, report.getAsJsonArray("steps").size());
    }

    @Test public void theToolAdvertisesTheFlowActions() {
        String description = BrowserActionTool.helpText("flow");
        assertTrue(description, description.contains("flow_list") && description.contains("flow_get") && description.contains("flow_save") && description.contains("flow_run"));
        assertTrue(description, description.contains("${site.entryUrl}") && description.contains("${snap.ref.button.查询}") && description.contains("${out}"));
        assertTrue("存流程要用户确认", description.contains("flow_save（flow=一份流程") && description.contains("一律要用户在确认卡上同意"));
        JsonObject properties = tool.schema().getAsJsonObject("properties");
        for (String key : new String[]{"flowId", "flow", "inputs"})
            assertTrue("schema 里有 " + key, properties.has(key));
        assertEquals("object", properties.getAsJsonObject("flow").get("type").getAsString());
        assertEquals("object", properties.getAsJsonObject("inputs").get("type").getAsString());
    }

    /** 插件建工具时把本会话的 Browser / BrowserScreenshot / BrowserDebug 绑给 BrowserAction：流程里的步骤调的就是它们（同一个页签句柄、同一个确认门） */
    @Test public void thePluginHandsItsOwnToolsToTheFlowSteps() {
        com.minion.core.tools.plugin.BrowserPlugin plugin =
                new com.minion.core.tools.plugin.BrowserPlugin(new BrowserConfig(), manager, null);
        java.util.List<com.minion.core.tools.Tool> tools = plugin.createTools(
                new com.minion.core.tools.plugin.ToolContext(new Workspace(ws.toString()), null, null, null));
        assertEquals("默认 4 个浏览器工具 + 批量入口；任意 JS 默认不注入", 5, tools.size());
        BrowserActionTool action = (BrowserActionTool) tools.get(3);
        assertSame(tools.get(0), action.flowBrowser());
        assertSame(tools.get(1), action.flowScreenshot());
        assertSame(tools.get(2), action.flowDebug());
    }

    /** 没绑那几个工具的 BrowserAction（直接 new 出来的）：流程里用到它们的那一步报错说清，不是空指针 */
    @Test public void aStepThatNeedsAToolWhichWasNotBoundFailsWithAnExplanation() throws Exception {
        BrowserFlow flow = BrowserFlow.of("nav", "导航");
        flow.steps.add(new JsonParser().parse("{\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}"));
        store.save(flow);
        JsonObject report = json(call("action", "flow_run", "flowId", "nav").output);
        assertEquals("failed", report.get("status").getAsString());
        assertEquals(1, report.get("step").getAsInt());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().contains("这个会话没有把 Browser 工具接给 BrowserAction"));
        assertTrue(report.toString(), report.has("failedStep"));
        assertEquals("失败的是哪一步原样带着", "open", report.getAsJsonObject("failedStep").get("action").getAsString());
        assertFalse("没有去连浏览器：页面上没有多出步骤记录", handle.recentSteps().size() > 1);
        assertTrue("没有接截图工具，失败处说清没有截图", report.get("screenshotProblem").getAsString().contains("没有接 BrowserScreenshot 工具"));
    }

    /** 一个只有「打开」这一步的流程（这套工具没绑 Browser，第一步就会停下、不碰浏览器），outputs 里用到 ${out} */
    private void saveFlowUsingOut(String id) throws Exception {
        BrowserFlow f = BrowserFlow.of(id, "要用输出目录的流程");
        f.steps.add(new JsonParser().parse("{\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}"));
        f.outputs.put("file", "${out}/x.csv");
        store.save(f);
    }

    @Test public void twoRunsInTheSameSecondGetTheirOwnOutDirectories() throws Exception {
        saveFlowUsingOut("need-out");
        JsonObject first = json(call("action", "flow_run", "flowId", "need-out").output);
        JsonObject second = json(call("action", "flow_run", "flowId", "need-out").output);
        assertTrue(first.toString(), first.has("out") && second.has("out"));
        Path a = java.nio.file.Paths.get(first.get("out").getAsString()), b = java.nio.file.Paths.get(second.get("out").getAsString());
        assertNotSame("每跑一遍是自己的目录（同一秒里名字撞了就加序号）", a, b);
        for (Path dir : new Path[]{a, b}) {
            assertEquals("建在工作区的 browser-flows 下", ws.resolve("browser-flows"), dir.getParent());
            assertTrue(dir.toString(), dir.getFileName().toString().matches("need-out-\\d{8}-\\d{6}(-\\d+)?"));
            assertTrue(Files.isDirectory(dir));
        }
    }

    @Test public void aFlowThatNeedsAnOutDirStopsWhenThereIsNoWorkspace() throws Exception {
        saveFlowUsingOut("need-out");
        BrowserActionTool noWorkspace = new BrowserActionTool(manager, null, new BrowserTabHandle(),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui).forSession("sess-flow"));
        JsonObject report = json(noWorkspace.execute(args("action", "flow_run", "flowId", "need-out")).output);
        assertEquals(report.toString(), "failed", report.get("status").getAsString());
        assertEquals(0, report.get("step").getAsInt());
        assertTrue(report.get("error").getAsString(), report.get("error").getAsString().contains("功能未配置工作区：这个流程用到了 ${out}"));
        assertFalse("没有建任何目录", Files.exists(ws.resolve("browser-flows")));
    }

    /** 被「停止」打断的：这一步按失败停下，失败处不再去碰浏览器（不截图），报告里标明是被打断的 */
    @Test public void aRunCutByTheStopButtonDoesNotTouchTheBrowserForAFailureScreenshot() throws Exception {
        BrowserFlow f = BrowserFlow.of("cut", "做着做着被停止");
        f.steps.add(new JsonParser().parse("{\"action\":\"type\",\"selector\":\"#month\",\"value\":\"x\"}"));
        f.outputs.put("file", "${out}/x.csv");
        store.save(f);
        // 页面上那一步做着做着，用户按了「停止」（线程被中断、动作按失败回来）——不用真浏览器：在工具入口上模拟
        BrowserActionTool cut = new BrowserActionTool(manager, new Workspace(ws.toString()), new BrowserTabHandle(),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui).forSession("sess-flow")) {
            @Override public ToolResult execute(JsonObject args) {
                if (!"flow_run".equals(args.has("action") ? args.get("action").getAsString() : "")) {
                    Thread.currentThread().interrupt();
                    return ToolResult.error("等待页面已取消");
                }
                return super.execute(args);
            }
        };
        JsonObject report;
        try {
            report = json(cut.execute(args("action", "flow_run", "flowId", "cut")).output);
        } finally { Thread.interrupted(); }   // 不把这个标志留给同一个线程上的后面用例
        assertEquals(report.toString(), "failed", report.get("status").getAsString());
        assertTrue("标明是打断的：" + report, report.has("interrupted") && report.get("interrupted").getAsBoolean());
        assertEquals(1, report.get("step").getAsInt());
        assertTrue(report.toString(), report.has("failedStep"));
        assertEquals("等待页面已取消", report.get("error").getAsString());
        assertFalse("打断的不再截图", report.has("screenshot") || report.has("screenshotProblem"));
    }

    @Test public void aLongErrorIsCutToTwoThousandCharacters() throws Exception {
        saveApproved();
        char[] key = new char[3000];
        Arrays.fill(key, 'k');
        JsonObject inputs = new JsonObject();
        inputs.addProperty(new String(key), "1");
        JsonObject report = json(call("action", "flow_run", "flowId", "oa-leave", "inputs", inputs).output);
        assertEquals("failed", report.get("status").getAsString());
        String error = report.get("error").getAsString();
        assertEquals("报告里不带整段长文字", 2001, error.length());
        assertTrue(error, error.endsWith("…") && error.startsWith("流程「"));
    }
}
