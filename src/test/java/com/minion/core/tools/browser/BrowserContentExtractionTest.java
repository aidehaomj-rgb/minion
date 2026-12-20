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

import javax.script.ScriptEngine;
import javax.script.ScriptException;
import java.io.IOException;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * 2026-12-20 M2 余项：extract_content 的脚本规则（JDK8 Nashorn + 模拟 DOM）与工具接入（参数校验、只读分类、结果元信息）。
 * 不是真实 Chrome 渲染证据。
 */
public class BrowserContentExtractionTest {
    /** 浏览器会话替身：inspect 直接把脚本放到 Nashorn 模拟 DOM 上跑，按 CDP 的 returnByValue 口径回 JSON 字符串 */
    static class NashornSession extends BrowserSession {
        final ScriptEngine engine;
        String lastExpression = "";
        NashornSession(String domScript) throws Exception {
            super(null, new CdpClient(100, 100));
            engine = BrowserDomTestSupport.engine();
            engine.eval(BrowserDomTestSupport.prelude() + domScript);
        }
        @Override synchronized String inspect(String expression) throws IOException {
            lastExpression = expression;
            try {
                Object raw = engine.eval("(function(){return JSON.stringify(" + expression + ");})()");
                return raw == null ? "null" : String.valueOf(raw);
            } catch (ScriptException e) {
                throw new IOException("JS 异常: " + e.getMessage(), e);
            }
        }
    }

    private static String pageWithArticle() {
        return ""
                + "var html=E('html',{},[E('body',{},[\n"
                + "  E('nav',{},['导航噪音']),\n"
                + "  E('aside',{},['侧栏噪音']),\n"
                + "  E('footer',{},['页脚噪音']),\n"
                + "  E('script',{},['脚本噪音']),\n"
                + "  E('style',{},['样式噪音']),\n"
                + "  E('div',{id:'hidden',hidden:''},['隐藏噪音']),\n"
                + "  E('div',{'aria-hidden':'true'},['读屏噪音']),\n"
                + "  E('main',{id:'article'},[\n"
                + "    E('h1',{},['文章标题']),\n"
                + "    E('p',{},['第一段 ',E('strong',{},['重点']),' 和',E('br'),'换行']),\n"
                + "    E('p',{},['*粗* _斜_ [链接] <标签>']),\n"
                + "    E('p',{},['# 假标题']),\n"
                + "    E('ul',{},[E('li',{},['项一']),E('li',{},['项二',E('ol',{},[E('li',{},['子项'])])])]),\n"
                + "    E('table',{},[E('thead',{},[E('tr',{},[E('th',{},['列一']),E('th',{},['列二'])])]),\n"
                + "      E('tbody',{},[E('tr',{},[E('td',{},['A|B']),E('td',{},['C*D'])])])]),\n"
                + "    E('div',{id:'widget'},null,[E('h2',{},['影子标题']),E('p',{},['影子正文'])]),\n"
                + "    E('div',{'aria-hidden':'true'},null,[E('p',{},['影子里的噪音'])])\n"
                + "  ])\n"
                + "])]);\n"
                + "var document=D([html]);\n"
                + "document.title='公告详情';\n"
                + "document.location.href='http://oa.corp/notice/1';\n";
    }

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

    @Test public void defaultExtractionTurnsNoisyPageIntoCompactMarkdownAndUsesOpenShadowRoots() throws Exception {
        NashornSession session = new NashornSession(pageWithArticle());
        BrowserActionTool tool = new BrowserActionTool(session);
        ToolResult result = tool.execute(args("action", "extract_content"));
        assertTrue(result.output, result.ok);
        JsonObject out = JsonParser.parseString(result.output).getAsJsonObject();
        assertEquals("extract_content", out.get("kind").getAsString());
        assertEquals("公告详情", out.get("title").getAsString());
        assertEquals("http://oa.corp/notice/1", out.get("url").getAsString());
        assertEquals(12000, out.get("maxChars").getAsInt());
        assertFalse(out.get("truncated").getAsBoolean());
        assertFalse(out.get("empty").getAsBoolean());
        String md = out.get("markdown").getAsString();
        assertTrue(md, md.startsWith("# 文章标题"));
        assertTrue(md, md.contains("第一段 重点 和 换行"));
        assertTrue("列表每项一行", md.contains("- 项一\n- 项二\n  1. 子项"));
        assertTrue("表格转 Markdown 表头与分隔行", md.contains("| 列一 | 列二 |\n| --- | --- |\n| A\\|B | C\\*D |"));
        assertTrue("Markdown 特殊字符转义", md.contains("\\*粗\\* \\_斜\\_ \\[链接\\] \\<标签\\>"));
        assertTrue("行首 # 不能变成标题或原文噪音", md.contains("\\# 假标题"));
        assertTrue("开放 shadowRoot 里的正文要收进来", md.contains("## 影子标题") && md.contains("影子正文"));
        for (String noise : new String[]{"导航噪音", "侧栏噪音", "页脚噪音", "脚本噪音", "样式噪音", "隐藏噪音", "读屏噪音", "影子里的噪音"})
            assertFalse("噪音应移除：" + noise + "\n" + md, md.contains(noise));
        assertEquals(md.length(), out.get("chars").getAsInt());
        assertFalse(out.has("hint"));
        assertTrue("提取是只读动作，不能点任何元素", (Boolean) session.engine.eval("clicked===null"));
    }

    @Test public void withinSelectorScopesExtractionAndRejectsMissingOrAmbiguousRanges() throws Exception {
        NashornSession session = new NashornSession(pageWithArticle()
                + "var html2=E('html',{},[E('body',{},["
                + "E('div',{id:'one',class:'card'},[E('h3',{},['卡片一'])]),"
                + "E('div',{id:'two',class:'card'},[E('h3',{},['卡片二'])])])]);"
                + "document=D([html2]);");
        BrowserActionTool tool = new BrowserActionTool(session);
        ToolResult ok = tool.execute(args("action", "extract_content", "within", "#one"));
        assertTrue(ok.output, ok.ok);
        JsonObject out = JsonParser.parseString(ok.output).getAsJsonObject();
        assertTrue(out.get("markdown").getAsString().contains("### 卡片一"));
        assertFalse(out.get("markdown").getAsString().contains("卡片二"));
        assertEquals("selector", out.get("withinKind").getAsString());
        assertEquals("#one", out.get("within").getAsString());
        assertTrue(session.lastExpression.contains("deepQueryAll(d,\"#one\")"));

        ToolResult missing = tool.execute(args("action", "extract_content", "within", "#nope"));
        assertFalse(missing.ok);
        assertTrue(missing.output, missing.output.contains("必须唯一匹配"));
        ToolResult ambiguous = tool.execute(args("action", "extract_content", "within", ".card"));
        assertFalse(ambiguous.ok);
        assertTrue(ambiguous.output, ambiguous.output.contains("匹配 2 个"));
    }

    @Test public void emptyContentIsReportedGracefullyAndTruncationNeverSplitsSurrogatePairs() throws Exception {
        NashornSession emptySession = new NashornSession(
                "var document=D([E('html',{},[E('body',{},[E('nav',{},['只有导航']),E('script',{},['x'])])])]);");
        JsonObject empty = JsonParser.parseString(new BrowserActionTool(emptySession)
                .execute(args("action", "extract_content")).output).getAsJsonObject();
        assertTrue(empty.get("empty").getAsBoolean());
        assertEquals("", empty.get("markdown").getAsString());
        assertEquals(0, empty.get("chars").getAsInt());
        assertFalse(empty.get("truncated").getAsBoolean());
        assertTrue(empty.get("hint").getAsString().contains("没有提取到正文内容"));

        NashornSession emojiSession = new NashornSession(
                "var document=D([E('html',{},[E('body',{},[E('main',{id:'m'},[E('p',{},['a\\uD83D\\uDE00b'])])])])]);");
        JsonObject clipped = JsonParser.parseString(new BrowserActionTool(emojiSession)
                .execute(args("action", "extract_content", "maxChars", 2)).output).getAsJsonObject();
        assertTrue(clipped.get("truncated").getAsBoolean());
        String md = clipped.get("markdown").getAsString();
        assertEquals("截断在 emoji 高代理前面，不能留下半个 emoji", "a", md);
        assertEquals(1, clipped.get("chars").getAsInt());
        assertFalse("结果里不能有孤立代理项", md.length() == 1 && Character.isSurrogate(md.charAt(0)));
        assertTrue(clipped.get("hint").getAsString().contains("不拆代理对"));
        assertEquals("a", BrowserContentExtraction.clipSafe("a\uD83D\uDE00b", 2));
        assertEquals("a\uD83D\uDE00", BrowserContentExtraction.clipSafe("a\uD83D\uDE00b", 3));
        assertEquals("abc", BrowserContentExtraction.clipSafe("abc", 5));
        assertEquals("", BrowserContentExtraction.clipSafe("", 0));
    }

    @Test public void withinRefExtractsOnlyThatSnapshotNode() throws Exception {
        String dom = "var article=E('main',{id:'article'},[E('h2',{},['范围标题']),E('p',{},['范围正文'])]);"
                + "var outside=E('p',{},['范围外正文']);"
                + "var document=D([E('html',{},[E('body',{},[article,outside])])]);";
        final NashornSession session = new NashornSession(dom) {
            AccessibilitySnapshot snapshot = snapshotAt(100, "http://oa.corp/list");
            @Override public EnterContext enterContext(String targetId) {
                return new EnterContext(true, snapshot, 3, false, false, false, "http://oa.corp/list", BrowserPolicy.none());
            }
            @Override synchronized void preparePageScript() { }
            @Override synchronized String resolveAxObject(AccessibilitySnapshot.Ref target, String objectGroup, String frameSession) { return "obj-" + target.backendNodeId; }
            @Override synchronized JsonObject callOn(String objectGroup, String sessionId, String objectId, String function, String... args) throws IOException {
                try {
                    Object raw = engine.eval("(function(root){return JSON.stringify((" + function + ").call(root));})(document.getElementById('article'))");
                    return JsonParser.parseString(String.valueOf(raw)).getAsJsonObject();
                } catch (ScriptException e) { throw new IOException("JS 异常: " + e.getMessage(), e); }
            }
            @Override synchronized void releaseScriptGroups(String objectGroup, String frameSession) { }
        };
        ToolResult result = new BrowserActionTool(session).execute(args("action", "extract_content", "within", "@e1"));
        assertTrue(result.output, result.ok);
        JsonObject out = JsonParser.parseString(result.output).getAsJsonObject();
        assertTrue(out.get("markdown").getAsString().contains("## 范围标题"));
        assertTrue(out.get("markdown").getAsString().contains("范围正文"));
        assertFalse("范围外的正文不该被提取", out.get("markdown").getAsString().contains("范围外正文"));
        assertEquals("ref", out.get("withinKind").getAsString());
        assertEquals("@e1", out.get("within").getAsString());
    }

    private static AccessibilitySnapshot snapshotAt(int backendId, String url) {
        JsonArray nodes = new JsonArray();
        JsonObject node = new JsonObject();
        node.addProperty("nodeId", "n1");
        node.addProperty("ignored", false);
        JsonObject role = new JsonObject(); role.addProperty("value", "heading"); node.add("role", role);
        JsonObject name = new JsonObject(); name.addProperty("value", "范围"); node.add("name", name);
        node.addProperty("backendDOMNodeId", backendId);
        nodes.add(node);
        JsonObject tree = new JsonObject(); tree.add("nodes", nodes);
        return AccessibilitySnapshot.from(Collections.singletonList(
                new AccessibilitySnapshot.Frame("F1", null, "", url, tree, null)),
                1280, 720, 3, "", "列表页", url);
    }

    @Test public void invalidArgumentsAreRejectedBeforeTouchingTheBrowserAndFailClosed() throws Exception {
        BrowserActionTool tool = new BrowserActionTool(new NashornSession(pageWithArticle()));
        for (Object bad : new Object[]{0, -1, 50001, "abc", true}) {
            ToolResult result = tool.execute(args("action", "extract_content", "maxChars", bad));
            assertFalse(String.valueOf(bad) + " 应拒绝", result.ok);
            assertTrue(result.output, result.output.contains("maxChars"));
            assertTrue("参数非法不产生副作用", result.noSideEffect);
        }
        JsonArray single = new JsonArray(); single.add(100);
        JsonObject arrayArgs = args("action", "extract_content");
        arrayArgs.add("maxChars", single);
        assertTrue("单元素数组不能被 Gson 静默解包", tool.isHighRisk(arrayArgs));
        ValidationResult invalid = tool.validateInput(arrayArgs);
        assertFalse(invalid.ok);
        ToolResult blocked = tool.execute(arrayArgs);
        assertFalse(blocked.ok);
        assertTrue(blocked.noSideEffect);

        JsonObject withinArray = args("action", "extract_content");
        JsonArray wa = new JsonArray(); wa.add("#a"); withinArray.add("within", wa);
        assertFalse(tool.validateInput(withinArray).ok);
        assertTrue(tool.isHighRisk(withinArray));
    }

    @Test public void extractContentIsReadOnlyInGuardGrantsAndSiteLock() throws Exception {
        JsonObject args = args("action", "extract_content");
        assertTrue(ToolExecutionGuard.readOnly("BrowserAction", args));
        assertTrue(AutomationGrants.covers(Collections.singletonList(AutomationGrants.BROWSER_READ), null, null, "BrowserAction", args));
        assertFalse(SiteLockManager.isWrite("extract_content"));
        assertFalse(new BrowserActionTool((BrowserSession) null).isHighRisk(args));
        assertTrue("帮助文案说明新动作与只读语义", new BrowserActionTool((BrowserSession) null).description().contains("extract_content")
                && new BrowserActionTool((BrowserSession) null).description().contains("只读"));
    }
}
