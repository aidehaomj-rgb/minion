package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.junit.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 流程里的 {@code ${变量}} 怎么代入（内网浏览器方案 BR16；纯逻辑，不要 Chrome）：字符串才换、别的原样、出来的是新的一份；
 * 按点号取前面步骤的结果；{@code ${快照.ref.角色.名字}} 按角色和名字在快照里找引用；取不到值时说清是哪一步、哪个变量。
 */
public class BrowserFlowTemplatesTest {
    /** 照 AccessibilitySnapshot 的写法：第一行页头、每行「缩进 [引用] 角色 "名字"」+ 可选的 value / disabled / in-viewport，最后一行 pageVersion */
    private static final String TREE = "[page ax-3] 流程夹具\n    [e3] textbox \"月份\" value=\"2026-11\" in-viewport\n    [e5] StaticText \"流程夹具：按月份查请假记录\"\n"
            + "    [e7] button \"查询\" in-viewport\n    [e9] button \"导出\" disabled\n    [e11] button \"a.b\"\n"
            + "  [frame f1 http://oa/embed]\n      [f1:e2] link \"详情\"\npageVersion=pv-7";

    private static JsonElement obj(String json) { return new JsonParser().parse(json); }

    private static Map<String, JsonElement> roots() {
        Map<String, JsonElement> roots = new HashMap<String, JsonElement>();
        roots.put("month", new JsonPrimitive("2026-11"));
        roots.put("out", new JsonPrimitive("C:/ws/browser-flows/x-1"));
        roots.put("snap", obj("{\"pageVersion\":\"pv-7\",\"url\":\"http://oa/todo\",\"tree\":" + new JsonPrimitive(TREE) + "}"));
        roots.put("page", obj("{\"page\":{\"pageVersion\":\"deep-1\"}}"));
        return roots;
    }

    @Test public void stringsAreFilledAndEverythingElseIsLeftAlone() throws Exception {
        JsonElement step = obj("{\"action\":\"type\",\"selector\":\"#month\",\"value\":\"${month}\",\"timeoutMs\":3000,\"switch\":true,\"tags\":[\"${month}\",\"x\"],\"ref\":\"@e3\","
                + "\"extra\":{\"note\":\"${month}\",\"n\":1,\"list\":[{\"deep\":\"${out}\"}]}}");
        JsonObject out = (JsonObject) BrowserFlowTemplates.fill(step, roots(), "第 2 步");
        assertEquals("2026-11", out.get("value").getAsString());
        assertEquals("2026-11", out.getAsJsonArray("tags").get(0).getAsString());
        assertEquals("x", out.getAsJsonArray("tags").get(1).getAsString());
        assertEquals(3000, out.get("timeoutMs").getAsInt());
        assertTrue(out.get("switch").getAsBoolean());
        assertEquals("@e3", out.get("ref").getAsString());
        assertEquals("嵌在对象里的也换", "2026-11", out.getAsJsonObject("extra").get("note").getAsString());
        assertEquals("对象里的数字不动", 1, out.getAsJsonObject("extra").get("n").getAsInt());
        assertEquals("嵌在对象里的数组里的对象里的也换", "C:/ws/browser-flows/x-1",
                out.getAsJsonObject("extra").getAsJsonArray("list").get(0).getAsJsonObject().get("deep").getAsString());
        assertEquals("原来那份不改", "${month}", step.getAsJsonObject().get("value").getAsString());
        assertEquals("原来那份里嵌着的也不改", "${month}", step.getAsJsonObject().getAsJsonObject("extra").get("note").getAsString());
        assertNotSame(step, out);
    }

    @Test public void severalVariablesInOneStringAreAllFilled() throws Exception {
        assertEquals("C:/ws/browser-flows/x-1/oa-leave-2026-11.csv", BrowserFlowTemplates.fill("${out}/oa-leave-${month}.csv", roots(), "outputs「file」"));
        assertEquals("没有变量的原样", "table", BrowserFlowTemplates.fill("table", roots(), "第 1 步"));
        assertEquals("空串也是原样", "", BrowserFlowTemplates.fill("", roots(), "第 1 步"));
        assertEquals("相邻的两个", "2026-112026-11", BrowserFlowTemplates.fill("${month}${month}", roots(), "第 1 步"));
    }

    @Test public void earlierStepResultsAreReachedByDottedPath() throws Exception {
        assertEquals("pv-7", BrowserFlowTemplates.resolve("snap.pageVersion", roots(), "第 3 步"));
        assertEquals("http://oa/todo", BrowserFlowTemplates.resolve("snap.url", roots(), "第 3 步"));
        assertEquals("deep-1", BrowserFlowTemplates.resolve("page.page.pageVersion", roots(), "第 3 步"));
        assertEquals("2026-11", BrowserFlowTemplates.resolve("month", roots(), "第 3 步"));
    }

    /** 取到了就回它的值；取不到（抛了 IOException）直接判这一项失败，好过把异常原样抛出去 */
    private static String resolved(String path) {
        try { return BrowserFlowTemplates.resolve(path, roots(), "第 3 步"); }
        catch (IOException notFound) { throw new AssertionError("${" + path + "} 没取到：" + notFound.getMessage(), notFound); }
    }

    @Test public void aReferenceIsFoundByRoleAndNameInTheSnapshot() throws Exception {
        assertEquals("@e7", resolved("snap.ref.button.查询"));
        assertEquals("有 value 的输入框也找得到", "@e3", resolved("snap.ref.textbox.月份"));
        assertEquals("禁用的按钮也找得到（引用取得到，点不点得动是动作那一头的事）", "@e9", resolved("snap.ref.button.导出"));
        assertEquals("子 frame 的引用带前缀", "@f1:e2", resolved("snap.ref.link.详情"));
        assertEquals("名字里带点也行", "@e11", resolved("snap.ref.button.a.b"));
        try {
            BrowserFlowTemplates.resolve("snap.ref.StaticText.a.b", roots(), "第 3 步");
            fail("名字必须整个对上");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("快照里没有角色是「StaticText」、名字是「a.b」的节点"));
        }
    }

    @Test public void theRefLookupSaysWhatWasMissing() throws Exception {
        try {
            BrowserFlowTemplates.resolve("snap.ref.button.不存在", roots(), "第 3 步");
            fail("快照里没有这个节点就该报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("第 3 步里的 ${snap.ref.button.不存在}：快照里没有角色是「button」、名字是「不存在」的节点"));
        }
        try {
            BrowserFlowTemplates.resolve("month.ref.button.查询", roots(), "第 3 步");
            fail("不是快照就该报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("这一步的结果不是一份快照"));
        }
    }

    @Test public void everyWayToMissIsNamed() {
        String[][] cases = {
                {"nope", "没有定义的变量 nope"},
                {"snap.nope", "取不到单个值"},
                {"snap", "取不到单个值"},
                {"a b", "写法不对"}};
        for (String[] c : cases) {
            try {
                BrowserFlowTemplates.resolve(c[0], roots(), "第 4 步");
                fail("${" + c[0] + "} 该报错");
            } catch (IOException expected) {
                assertTrue("${" + c[0] + "} → " + expected.getMessage(), expected.getMessage().startsWith("第 4 步") && expected.getMessage().contains(c[1]));
            }
        }
        try {
            BrowserFlowTemplates.fill("${month} 和 ${nope", roots(), "第 5 步");
            fail("没写完的 ${ 该报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().startsWith("第 5 步") && expected.getMessage().contains("写法不对"));
        }
        try {
            BrowserFlowTemplates.fill("价格是 $100", roots(), "第 5 步");
            assertEquals("不是模板的 $ 不动", "价格是 $100", BrowserFlowTemplates.fill("价格是 $100", roots(), "第 5 步"));
        } catch (IOException notExpected) { throw new AssertionError(notExpected); }
    }

    @Test public void whetherAFlowUsesOutIsSeenThroughStepsAndOutputs() throws Exception {
        BrowserFlow withOut = new BrowserFlow();
        withOut.steps.add(obj("{\"action\":\"table_export\",\"outputPath\":\"${out}/a.csv\"}"));
        withOut.outputs.put("file", "a.csv");
        assertTrue("步骤的参数里用到", BrowserFlowTemplates.usesRoot(withOut, "out"));
        BrowserFlow nested = new BrowserFlow();
        nested.steps.add(obj("{\"action\":\"click\",\"selector\":\"#a\",\"tags\":[\"x\",{\"note\":\"${out}\"}]}"));
        assertTrue("嵌在数组 / 对象里也算", BrowserFlowTemplates.usesRoot(nested, "out"));
        BrowserFlow outOnlyInOutputs = new BrowserFlow();
        outOnlyInOutputs.steps.add(obj("{\"action\":\"click\",\"selector\":\"#a\"}"));
        outOnlyInOutputs.outputs.put("file", "${out}/a.csv");
        assertTrue("只在 outputs 里用到也算", BrowserFlowTemplates.usesRoot(outOnlyInOutputs, "out"));
        BrowserFlow without = new BrowserFlow();
        without.steps.add(obj("{\"action\":\"type\",\"value\":\"没有变量\"}"));
        without.outputs.put("file", "a.csv");
        assertFalse(BrowserFlowTemplates.usesRoot(without, "out"));
        assertFalse(BrowserFlowTemplates.usesRoot(new BrowserFlow(), "out"));
    }

    @Test public void aStepResultIsCapturedAsAnObject() {
        assertEquals("{\"status\":\"ok\",\"pageVersion\":\"pv-1\"}", BrowserFlowTemplates.captured("{\"status\":\"ok\",\"pageVersion\":\"pv-1\"}").toString());
        assertEquals("{\"items\":[1,2]}", BrowserFlowTemplates.captured("[1,2]").toString());
        assertEquals("{\"result\":\"done\"}", BrowserFlowTemplates.captured("\"done\"").toString());
        assertEquals("{\"result\":42}", BrowserFlowTemplates.captured("42").toString());
        assertEquals("{\"result\":\"已打开页面\"}", BrowserFlowTemplates.captured("已打开页面").toString());
        assertEquals("{\"result\":\"a: b\"}", BrowserFlowTemplates.captured("a: b").toString());
        assertEquals("{\"result\":\"第 1 行\\n第 2 行\"}", BrowserFlowTemplates.captured("第 1 行\n第 2 行").toString());
        assertEquals("{\"result\":\"\"}", BrowserFlowTemplates.captured(null).toString());
    }

    @Test public void aPathMayNotRunPastASingleValue() throws Exception {
        // 越过单个值的路径就该报错，不能把半路上碰到的值当成结果
        try {
            BrowserFlowTemplates.resolve("snap.pageVersion.x", roots(), "第 4 步");
            fail("${snap.pageVersion.x} 该报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("取不到单个值"));
        }
        assertEquals("走到头是单个值才对", "pv-7", BrowserFlowTemplates.resolve("snap.pageVersion", roots(), "第 4 步"));
        assertEquals("深一层的对象也走得到", "deep-1", BrowserFlowTemplates.resolve("page.page.pageVersion", roots(), "第 4 步"));
    }

    @Test public void theLinkedSiteIsSeenAsFields() {
        BrowserSite site = BrowserSite.of("oa", "办公OA", "http://oa.corp.local");
        site.entryUrl = "http://oa.corp.local/";
        site.paths.put("我的待办", "/workflow/todo");
        site.selectors.put("搜索框", "input[name=q]");
        Map<String, JsonElement> siteRoots = new HashMap<String, JsonElement>();
        siteRoots.put("site", BrowserFlowTemplates.siteJson(site));
        try {
            assertEquals("http://oa.corp.local/", BrowserFlowTemplates.resolve("site.entryUrl", siteRoots, "第 1 步"));
            assertEquals("第一个源：和站内路径拼成完整地址", "http://oa.corp.local", BrowserFlowTemplates.resolve("site.origin", siteRoots, "第 1 步"));
            assertEquals("/workflow/todo", BrowserFlowTemplates.resolve("site.paths.我的待办", siteRoots, "第 1 步"));
            assertEquals("input[name=q]", BrowserFlowTemplates.resolve("site.selectors.搜索框", siteRoots, "第 1 步"));
            assertEquals("oa", BrowserFlowTemplates.resolve("site.id", siteRoots, "第 1 步"));
            assertEquals("办公OA", BrowserFlowTemplates.resolve("site.name", siteRoots, "第 1 步"));
        } catch (IOException impossible) { throw new AssertionError(impossible); }
    }
}
