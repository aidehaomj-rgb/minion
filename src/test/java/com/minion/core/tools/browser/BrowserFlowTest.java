package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 流程的数据模型和校验（内网浏览器方案 BR16；纯逻辑，不要 Chrome）：一份合规的流程长什么样、哪些问题会被逐条报出来
 * （基本字段、参数、每一步按工具的规矩、步骤的 name、${变量} 有没有定义）、规范化。
 */
public class BrowserFlowTest {
    private static final String SNAP = "{\"action\":\"ax_snapshot\",\"name\":\"snap\"}";

    private static BrowserFlow flow(String... steps) {
        BrowserFlow f = BrowserFlow.of("oa-leave", "OA请假记录导出");
        for (String s : steps) f.steps.add(new JsonParser().parse(s));
        return f;
    }

    private static BrowserFlow.Input input(String name, boolean required) {
        BrowserFlow.Input in = new BrowserFlow.Input();
        in.name = name; in.required = required; in.description = "yyyy-MM";
        return in;
    }

    private static String repeat(char c, int n) { char[] a = new char[n]; java.util.Arrays.fill(a, c); return new String(a); }

    /** 问题清单里恰好一条，而且就是这一句 */
    private static void assertOnly(BrowserFlow f, String problem) {
        List<String> all = BrowserFlow.problems(f);
        assertEquals(all.toString(), 1, all.size());
        assertTrue(all.toString(), all.get(0).contains(problem));
    }

    private static boolean mentions(BrowserFlow f, String problem) {
        for (String p : BrowserFlow.problems(f)) if (p.contains(problem)) return true;
        return false;
    }

    @Test public void aWellFormedFlowHasNoProblems() {
        BrowserFlow f = flow("{\"action\":\"open\",\"url\":\"${site.origin}${site.paths.请假查询}\"}", SNAP,
                "{\"action\":\"type\",\"selector\":\"#month\",\"value\":\"${month}\"}",
                "{\"action\":\"click\",\"ref\":\"${snap.ref.button.查询}\",\"expectedVersion\":\"${snap.snapshotVersion}\",\"receiptSelector\":\"#result\"}",
                "{\"action\":\"click\",\"selector\":\"#export\",\"expectedVersion\":\"${snap.pageVersion}\",\"receiptSelector\":\"#done\"}",
                "{\"action\":\"table_export\",\"selector\":\"#result\",\"outputPath\":\"${out}/leave-${month}.csv\"}");
        f.site = "oa";
        f.inputs.add(input("month", true));
        f.inputs.add(input("note", false));
        f.outputs.put("file", "${out}/leave-${month}.csv");
        f.notes = "左侧菜单『流程』→『请假查询』";
        assertTrue(BrowserFlow.problems(f).toString(), BrowserFlow.problems(f).isEmpty());
        assertTrue(BrowserFlow.problems(null).contains("流程是空的"));
    }

    @Test public void theBasicsAreChecked() {
        BrowserFlow f = flow(SNAP);
        f.id = "OA";
        assertOnly(f, "id 只能是小写字母、数字、下划线、连字符");
        f.id = "oa-leave";
        f.name = " ";
        assertOnly(f, "name 不能为空");
        f.name = repeat('名', BrowserFlow.MAX_NAME + 1);
        assertOnly(f, "name 最长 80 个字符");
        f.name = "OA请假记录导出";
        f.site = "不是 id";
        assertOnly(f, "site「不是 id」不是合法的站点档案 id");
        f.site = "oa";
        f.notes = repeat('字', BrowserFlow.MAX_NOTES + 1);
        assertOnly(f, "notes 最长 2000 个字符");
        f.notes = "";
        f.steps = new JsonArray();
        assertOnly(f, "steps 至少要有一步");
        f.steps = null;
        assertOnly(f, "steps 至少要有一步");
    }

    @Test public void inputsAreChecked() {
        BrowserFlow f = flow(SNAP);
        f.inputs.add(input("month", true));
        f.inputs.add(input("month", false));
        assertOnly(f, "inputs 第 2 项的 name「month」和前面的重复");
        f.inputs.remove(1);
        f.inputs.add(input("1x", true));
        assertOnly(f, "inputs 第 2 项的 name「1x」要是字母 / 下划线开头");
        f.inputs.remove(1);
        f.inputs.add(input("my_note2", true));
        assertTrue("字母 / 下划线开头，可以带数字和下划线", BrowserFlow.problems(f).isEmpty());
        f.inputs.get(1).description = repeat('d', BrowserFlow.MAX_INPUT_DESC + 1);
        assertOnly(f, "inputs 第 2 项的 description 最长 200 个字符");
        f.inputs.clear();
        for (int i = 0; i < BrowserFlow.MAX_INPUTS + 1; i++) f.inputs.add(input("p" + i, true));
        assertOnly(f, "inputs 最多 20 个");
        f.inputs.clear();
        f.inputs.add(input("", true));
        assertOnly(f, "inputs 第 1 项没有 name");
    }

    @Test public void everyStepIsCheckedByItsTool() {
        String[][] cases = {
                {"{\"action\":\"open\"}", "steps 第 1 步的 open 要带 url"},
                {"{\"tool\":\"Browser\",\"action\":\"click\"}", "steps 第 1 步：Browser 这一步的 action 只能是 open / refresh / back"},
                {"{\"tool\":\"BrowserEval\",\"action\":\"x\"}", "steps 第 1 步的 tool「BrowserEval」不认识"},
                {"{\"tool\":\"BrowserDebug\",\"action\":\"audit\"}", "steps 第 1 步：BrowserDebug 这一步的 action 只能是 network / console / page"},
                {"{\"tool\":\"BrowserScreenshot\"}", "steps 第 1 步的截图要带 path"},
                {"{}", "steps 第 1 步没有 action"},
                {"{\"action\":\"Flow\"}", "steps 第 1 步的 action「Flow」写法不对"},
                {"\"e7\"", "steps 第 1 步要是对象（一次工具调用的参数）"},
                {"{\"action\":\"click\",\"tool\":5}", "steps 第 1 步的 tool 要是字符串"},
                {"{\"action\":5}", "steps 第 1 步的 action 要是字符串"},
                {"{\"action\":\"click\",\"name\":5}", "steps 第 1 步的 name 要是字符串"}};
        for (String[] c : cases) assertOnly(flow(c[0]), c[1]);
        for (String action : new String[]{"flow_run", "flow_save", "flow_list", "flow_get", "site_save", "site_list", "manual_takeover", "resume"})
            assertOnly(flow("{\"action\":\"" + action + "\"}"), "的 action「" + action + "」不能写进流程");
        for (String ok : new String[]{"{\"action\":\"ensure_login\",\"selector\":\"#user\"}", "{\"action\":\"status\"}",
                "{\"tool\":\"BrowserScreenshot\",\"path\":\"${out}/a.png\"}", "{\"tool\":\"BrowserDebug\",\"action\":\"network\",\"count\":20}",
                "{\"action\":\"open\",\"url\":\"http://oa/\"}", "{\"action\":\"refresh\"}", "{\"action\":\"back\"}",
                "{\"action\":\"click\",\"selector\":\"#a\",\"expectedVersion\":\"pv-1\",\"receiptSelector\":\"#r\"}"})
            assertTrue(ok, BrowserFlow.problems(flow(ok)).isEmpty());
    }

    /** click 在动作那一头是硬性要求（两条路都要）：存流程时就报出来 */
    @Test public void aClickStepNeedsAVersionAndAReceipt() {
        assertOnly(flow("{\"action\":\"click\",\"selector\":\"#a\",\"receiptSelector\":\"#r\"}"), "steps 第 1 步的 click 要带 expectedVersion");
        assertOnly(flow("{\"action\":\"click\",\"selector\":\"#a\",\"expectedVersion\":\"pv-1\"}"), "steps 第 1 步的 click 要带 receiptSelector");
        assertEquals("两样都没有就两条都报", 2, BrowserFlow.problems(flow("{\"action\":\"click\",\"ref\":\"@e3\"}")).size());
        assertTrue("ref 那条路带了就行", BrowserFlow.problems(flow(SNAP,
                "{\"action\":\"click\",\"ref\":\"@e3\",\"expectedVersion\":\"${snap.snapshotVersion}\",\"receiptSelector\":\"#r\"}")).isEmpty());
    }

    /** ref 动作核对的是快照版本：expectedVersion 写成 pageVersion 跑的时候会被「页面快照已改变」拒绝——存之前就提醒 */
    @Test public void aRefClickMustUseTheSnapshotVersionNotThePageVersion() {
        assertOnly(flow(SNAP, "{\"action\":\"click\",\"ref\":\"@e3\",\"expectedVersion\":\"${snap.pageVersion}\",\"receiptSelector\":\"#r\"}"),
                "steps 第 2 步：ref 动作的 expectedVersion 要用那份快照的 ${名字.snapshotVersion}");
        assertTrue("选择器动作用 pageVersion 是对的", BrowserFlow.problems(flow(SNAP,
                "{\"action\":\"click\",\"selector\":\"#a\",\"expectedVersion\":\"${snap.pageVersion}\",\"receiptSelector\":\"#r\"}")).isEmpty());
    }

    @Test public void stepNamesAreChecked() {
        BrowserFlow f = flow("{\"action\":\"ax_snapshot\",\"name\":\"1x\"}");
        assertOnly(f, "steps 第 1 步的 name「1x」要是字母 / 下划线开头");
        f = flow("{\"action\":\"ax_snapshot\",\"name\":\"snap\"}", "{\"action\":\"ax_snapshot\",\"name\":\"snap\"}");
        assertOnly(f, "steps 第 2 步的 name「snap」和前面的步骤重了");
        f = flow("{\"action\":\"ax_snapshot\",\"name\":\"month\"}");
        f.inputs.add(input("month", true));
        assertOnly(f, "steps 第 1 步的 name「month」和输入参数 / 保留的名字重了");
        for (String reserved : new String[]{"site", "out"}) {
            f = flow("{\"action\":\"ax_snapshot\",\"name\":\"" + reserved + "\"}");
            assertOnly(f, "steps 第 1 步的 name「" + reserved + "」和输入参数 / 保留的名字重了");
        }
        assertTrue("关联了站点也还是保留的", !BrowserFlow.problems(flow("{\"action\":\"ax_snapshot\",\"name\":\"site\"}")).isEmpty());
    }

    @Test public void everyVariableHasToBeDefinedBeforeItIsUsed() {
        BrowserFlow f = flow("{\"action\":\"open\",\"url\":\"${nope}/x\"}");
        assertOnly(f, "steps 第 1 步用到了没有定义的变量 nope（能用的：输入参数、前面带 name 的步骤、out）");
        f = flow("{\"action\":\"click\",\"ref\":\"@e7\",\"expectedVersion\":\"${snap.snapshotVersion}\",\"receiptSelector\":\"#status\"}");
        assertOnly(f, "steps 第 1 步用到了没有定义的变量 snap");
        f = flow(SNAP, "{\"action\":\"click\",\"ref\":\"@e7\",\"expectedVersion\":\"${snap.snapshotVersion}\",\"receiptSelector\":\"#status\"}");
        assertTrue("后面的步骤可以用前面的结果", BrowserFlow.problems(f).isEmpty());
        f.outputs.put("file", "${snap.pageVersion}.csv");
        assertTrue("outputs 在最后算，哪一步的结果都能用", BrowserFlow.problems(f).isEmpty());
        f.outputs.put("bad", "${nope}");
        assertOnly(f, "outputs 第 2 项用到了没有定义的变量 nope");
        f.outputs.clear();
        f.steps.add(new JsonParser().parse("{\"action\":\"ax_snapshot\",\"name\":\"self\",\"selector\":\"${self.pageVersion}\"}"));
        assertOnly(f, "steps 第 3 步用到了没有定义的变量 self");
        f = flow("{\"action\":\"open\",\"url\":\"${site.entryUrl}/x\"}");
        assertOnly(f, "steps 第 1 步用到了没有定义的变量 site（能用的：输入参数、前面带 name 的步骤、out）");
        f.site = "oa";
        assertTrue("关联了站点就能用 site", BrowserFlow.problems(f).isEmpty());
        f = flow("{\"action\":\"type\",\"selector\":\"#m\",\"value\":\"${month}\"}");
        assertTrue("没声明参数就不能用", mentions(f, "用到了没有定义的变量 month"));
        f.inputs.add(input("month", false));
        assertTrue("声明了就能用，不必填也行", BrowserFlow.problems(f).isEmpty());
    }

    @Test public void malformedTemplatesAreReported() {
        assertOnly(flow("{\"action\":\"open\",\"url\":\"${a b}/x\"}"), "steps 第 1 步里的 ${a b} 写法不对");
        assertOnly(flow("{\"action\":\"open\",\"url\":\"${}\"}"), "steps 第 1 步里的 ${} 写法不对");
        assertOnly(flow("{\"action\":\"type\",\"selector\":\"#a\",\"value\":\"价格 ${100\"}"), "steps 第 1 步里有没写完的 ${");
        BrowserFlow half = flow("{\"action\":\"type\",\"selector\":\"#a\",\"value\":\"${month}${y\"}");
        half.inputs.add(input("month", true));
        assertOnly(half, "steps 第 1 步里有没写完的 ${");
        assertTrue("不是模板的 $ 不动", BrowserFlow.problems(flow("{\"action\":\"type\",\"selector\":\"#a\",\"value\":\"价格 $100\"}")).isEmpty());
        assertTrue("数组里的也查", mentions(flow("{\"action\":\"click\",\"selector\":\"#a\",\"tags\":[\"${nope}\"]}"), "用到了没有定义的变量 nope"));
    }

    @Test public void sizesAreBounded() {
        BrowserFlow f = flow();
        for (int i = 0; i < BrowserFlow.MAX_STEPS + 1; i++) f.steps.add(new JsonParser().parse("{\"action\":\"status\"}"));
        assertOnly(f, "steps 最多 60 步");
        f = flow(SNAP);
        for (int i = 0; i < BrowserFlow.MAX_OUTPUTS + 1; i++) f.outputs.put("o" + i, "x");
        assertOnly(f, "outputs 最多 20 项");
        f.outputs.clear();
        f.outputs.put("", "x");
        assertOnly(f, "outputs 第 1 项没有名字");
        f.outputs.clear();
        f.outputs.put(repeat('k', 41), "x");
        assertOnly(f, "outputs 第 1 项的名字最长 40 个字符");
        f.outputs.clear();
        f.outputs.put("file", " ");
        assertOnly(f, "outputs 第 1 项的值是空的");
    }

    /** 判的是去掉首尾空白之后的样子：模型给的 JSON 里多带个空格不算错 */
    @Test public void validationLooksAtTheTrimmedFlow() {
        BrowserFlow f = flow(SNAP, " {\"action\": \"open\", \"url\": \" ${site.entryUrl}/leave \"} ", "{\"action\":\"type\",\"selector\":\"#month\",\"value\":\"${month}\"}");
        f.site = " oa ";
        f.inputs.add(input(" month ", true));
        f.outputs.put(" file ", " ${out}/a.csv ");
        assertTrue(BrowserFlow.problems(f).toString(), BrowserFlow.problems(f).isEmpty());
        assertEquals("判的时候不改传入的那份", " oa ", f.site);
    }

    @Test public void normalizingTrimsAndWritesDownTheImpliedTool() {
        BrowserFlow f = flow(" {\"action\": \"open\", \"url\": \" ${site.entryUrl}/leave \"} ", "{\"action\":\"refresh\"}",
                "{\"action\":\"type\",\"selector\":\" #month \",\"value\":\"${month}\"}");
        f.site = " oa ";
        f.inputs.add(input(" month ", true));
        f.outputs.put(" file ", " a.csv ");
        BrowserFlow clean = BrowserFlow.normalized(f);
        assertEquals("oa", clean.site);
        assertEquals("month", clean.inputs.get(0).name);
        assertEquals("入参那份不改", " oa ", f.site);
        JsonObject first = clean.steps.get(0).getAsJsonObject();
        assertEquals("Browser", first.get("tool").getAsString());
        assertEquals("${site.entryUrl}/leave", first.get("url").getAsString());
        assertEquals("Browser", clean.steps.get(1).getAsJsonObject().get("tool").getAsString());
        assertEquals("#month", clean.steps.get(2).getAsJsonObject().get("selector").getAsString());
        assertFalse("其余的仍是 BrowserAction（不写 tool）", clean.steps.get(2).getAsJsonObject().has("tool"));
        assertEquals("a.csv", clean.outputs.get("file"));
        assertEquals("OA请假记录导出（oa-leave）", clean.title());
    }

    /** 有问题的流程只去空白：不替它把省掉的 tool 补上（补了就像是替一份坏流程背书）；调用方要先看 problems */
    @Test public void anInvalidFlowIsOnlyTrimmed() {
        BrowserFlow f = flow("{\"action\":\"flow_run\"}", " {\"action\": \"open\", \"url\": \" http://oa/ \"} ");
        f.name = " x ";
        BrowserFlow clean = BrowserFlow.normalized(f);
        assertEquals("x", clean.name);
        assertEquals(2, clean.steps.size());
        assertEquals("http://oa/", clean.steps.get(1).getAsJsonObject().get("url").getAsString());
        assertFalse("有问题的流程不补 tool", clean.steps.get(1).getAsJsonObject().has("tool"));
        try { assertNull("null 进来 null 出去", BrowserFlow.normalized(null)); }
        catch (NullPointerException blown) { fail("null 进来不该空指针：" + blown); }
    }
}
