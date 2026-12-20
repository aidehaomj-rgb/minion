package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 等待类动作不靠 Chrome 的那部分（内网浏览器方案 BR6）：用一个记命令的假 CDP 客户端，盯每一轮探测问了什么、拿到代答之后做了什么——
 * 导航中途的报错不当失败接着问、别的报错立刻往外抛、等出现的动作碰到登录控件就暂停会话、等消失的动作不暂停、
 * 参数不对的在问浏览器之前就拒绝、wait 不带 state 还是原来的行为；老的 wait 和点击之后等回执的那两段轮询，整页跳转途中也接着等。
 * 这里不冒充 Chrome：页面脚本真的看到了什么在 BrowserWaitActionsTest。
 */
public class BrowserWaitActionsFlowTest {
    private static final Pattern SELECTOR = Pattern.compile("deepQueryAll\\((?:d|document),\"([^\"]*)\"\\)");
    private static final String LOGIN_PAGE = "http://oa/login";

    /** 一类探测的代答：按先后给，用完了一直给最后一个；IOException 表示这一条命令本身失败 */
    private static final class Script {
        final List<Object> steps = new ArrayList<Object>();
        int calls;
        Object next() throws IOException {
            Object step = steps.isEmpty() ? null : steps.get(Math.min(calls, steps.size() - 1));
            calls++;
            if (step instanceof IOException) throw (IOException) step;
            return step;
        }
    }

    /**
     * 假浏览器（直连页面端点）。按 Java 这边发过来的脚本里带回的 kind 代答；普通的 info 探测（return info;）按 selector 代答：
     * #submit 可以有自己的代答序列，别的元素看 visible / disabled / authRequired 三个开关。
     */
    private static final class WaitCdp extends CdpClient {
        final List<String> expressions = Collections.synchronizedList(new ArrayList<String>());
        final Script url = new Script(), text = new Script(), gone = new Script(), submit = new Script();
        /** 别的元素的 info 探测也可以排代答（按 selector） */
        final java.util.Map<String, Script> infos = new java.util.HashMap<String, Script>();
        boolean connected;
        /** 普通 info 探测的缺省样子 */
        boolean visible = true, disabled, authRequired;

        WaitCdp() { super(1000, 1000); }

        @Override public void connect(String wsUrl) { connected = true; }

        @Override public boolean isConnected() { return connected; }

        @Override public JsonObject command(String method, JsonObject params) throws IOException {
            JsonObject p = params == null ? new JsonObject() : params;
            if (!"Runtime.evaluate".equals(method)) return new JsonObject();
            String expression = str(p, "expression");
            expressions.add(expression);
            if (expression.contains("kind:'wait_url'")) return wrap(url.next());
            if (expression.contains("kind:'wait_text'")) return wrap(text.next());
            if (expression.contains("kind:'wait_gone'")) return wrap(gone.next());
            if (expression.contains("hitText") && expression.contains("hitSelector")) {
                JsonObject probe = new JsonObject(); probe.addProperty("executed", true);
                probe.addProperty("text", "提交"); probe.addProperty("hitText", "");
                probe.addProperty("hitSelector", ""); probe.addProperty("submission", false); return value(probe);
            }
            if (expression.contains("return info;")) {
                String selector = selectorOf(expression);
                if ("#submit".equals(selector) && !submit.steps.isEmpty()) return wrap(submit.next());
                Script scripted = infos.get(selector);
                if (scripted != null && !scripted.steps.isEmpty()) return wrap(scripted.next());
                return value(info(selector));
            }
            if (expression.contains("e.click();return {executed:true,before:info};")) return value(WaitCdp.obj("executed", true, "before", info(selectorOf(expression))));
            if (expression.contains("document.readyState")) return value(new JsonPrimitive("complete"));
            return new JsonObject();
        }

        private JsonObject info(String selector) {
            boolean present = !selector.equals("#missing");
            JsonObject info = new JsonObject();
            info.addProperty("pageVersion", "pv");
            info.addProperty("url", LOGIN_PAGE);
            info.addProperty("title", "页面");
            info.addProperty("matches", present ? 1 : 0);
            info.addProperty("visible", present && visible);
            info.addProperty("interactive", present && visible && !disabled);
            info.addProperty("disabled", disabled);
            info.addProperty("authRequired", authRequired);
            info.addProperty("text", "");
            info.addProperty("tag", "BUTTON");
            info.addProperty("role", "");
            info.addProperty("inputType", "");
            info.addProperty("value", "");
            info.add("checked", null);
            info.addProperty("contentEditable", false);
            info.add("rect", obj("x", 10, "y", 10, "width", 100, "height", 20));
            return info;
        }

        private JsonObject wrap(Object step) { return step == null ? new JsonObject() : value(step); }

        private static String selectorOf(String expression) {
            Matcher m = SELECTOR.matcher(expression);
            return m.find() ? m.group(1) : "";
        }

        private static JsonObject obj(Object... kv) {
            JsonObject o = new JsonObject();
            for (int i = 0; i < kv.length; i += 2) {
                Object v = kv[i + 1];
                if (v == null) o.add(String.valueOf(kv[i]), null);
                else if (v instanceof JsonElement) o.add(String.valueOf(kv[i]), (JsonElement) v);
                else if (v instanceof Number) o.addProperty(String.valueOf(kv[i]), (Number) v);
                else if (v instanceof Boolean) o.addProperty(String.valueOf(kv[i]), (Boolean) v);
                else o.addProperty(String.valueOf(kv[i]), String.valueOf(v));
            }
            return o;
        }

        private static JsonObject value(Object v) { return obj("result", obj("value", v)); }

        private static String str(JsonObject o, String k) { return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : ""; }

        /** 发过来的脚本里带 needle 的有几条 */
        int count(String needle) {
            int n = 0;
            synchronized (expressions) { for (String e : expressions) if (e.contains(needle)) n++; }
            return n;
        }

        /** 最后一条带 needle 的脚本 */
        String last(String needle) {
            synchronized (expressions) {
                for (int i = expressions.size() - 1; i >= 0; i--) if (expressions.get(i).contains(needle)) return expressions.get(i);
            }
            return "";
        }
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private WaitCdp fake;
    private BrowserSession session;
    private BrowserActionTool tool;

    @Before public void connectToTheFakeBrowser() throws Exception {
        fake = new WaitCdp();
        fake.connected = true;
        session = new BrowserSession(new ChromeLauncher("", 1, java.nio.file.Paths.get("."), false, 100) {
            @Override public String browserEndpoint() throws Exception { throw new IOException("未找到 Chrome(测试)"); }
            @Override public String pageEndpoint() throws Exception { throw new IOException("未找到 Chrome(测试)"); }
        }, fake);
        tool = new BrowserActionTool(BrowserManager.ofSession(session), new Workspace(tmp.newFolder("ws").toString()));
    }

    @After public void disconnect() throws Exception { session.close(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    private JsonObject ok(String... pairs) {
        ToolResult r = tool.execute(json(pairs));
        assertTrue(r.output, r.ok);
        return parse(r);
    }

    private String error(String... pairs) {
        ToolResult r = tool.execute(json(pairs));
        assertFalse(r.output, r.ok);
        return r.output;
    }

    private String status() { return parse(tool.execute(json("action", "status"))).get("status").getAsString(); }

    private static String str(JsonObject o, String k) { return o.get(k).getAsString(); }

    /** 结果里的布尔字段：先看它在不在（不在就是没按说好的回，不能让空指针冒充断言失败） */
    private static boolean flag(JsonObject o, String k) {
        assertTrue("结果里没有 " + k + ": " + o, o.has(k) && !o.get(k).isJsonNull());
        return o.get(k).getAsBoolean();
    }

    /** 结果里的整数（毫秒、个数）：同上 */
    private static long number(JsonObject o, String k) {
        assertTrue("结果里没有 " + k + ": " + o, o.has(k) && !o.get(k).isJsonNull());
        return o.get(k).getAsLong();
    }

    /** 一轮 wait_url / wait_text / wait_gone 探测带回的样子（多余的键值对追加在后面） */
    private static JsonObject scene(Object... extra) {
        JsonObject o = WaitCdp.obj("url", LOGIN_PAGE, "title", "登录", "pageVersion", "pv1", "authRequired", false, "readyState", "complete");
        if (extra.length > 0) {
            JsonObject all = WaitCdp.obj(extra);
            for (java.util.Map.Entry<String, JsonElement> e : all.entrySet()) o.add(e.getKey(), e.getValue());
        }
        return o;
    }

    private static void steps(Script script, Object... items) { Collections.addAll(script.steps, items); }

    // ===================== wait_url =====================

    @Test public void waitUrlKeepsAskingWhileThePageIsNavigating() {
        steps(fake.url, scene(), new IOException("Execution context was destroyed"), scene(), scene("url", "http://oa/list"));
        JsonObject hit = ok("action", "wait_url", "value", "/oa/list");
        assertEquals("http://oa/list", str(hit, "url"));
        assertEquals("wait_url", str(hit, "action"));
        assertEquals("passed", str(hit, "status"));
        assertTrue("回了等了多久: " + hit, number(hit, "elapsedMs") >= 200);
        assertFalse("不带 gone", flag(hit, "gone"));
        assertEquals("/oa/list", str(hit, "value"));
        assertTrue(hit.has("pageVersion") && hit.has("readyState"));
        assertEquals("导航中途的报错不算失败，接着问了 4 次", 4, fake.url.calls);
    }

    @Test public void waitUrlMatchesByExactTextOrByRegex() {
        steps(fake.url, scene("url", "http://oa/detail/42"));
        assertEquals("http://oa/detail/42", str(ok("action", "wait_url", "value", "oa/detail/42"), "url"));
        ok("action", "wait_url", "value", "^http://oa/(list|detail)/[0-9]+$", "regex", "true");
        ok("action", "wait_url", "value", "detail/[0-9]+", "regex", "true");       // 正则按「找得到」算命中
        String message = error("action", "wait_url", "value", "OA/detail", "timeoutMs", "200");
        assertTrue(message, message.contains("超时") && message.contains("OA/detail") && message.contains("http://oa/detail/42"));
        String anchored = error("action", "wait_url", "value", "^detail", "regex", "true", "timeoutMs", "200");
        assertTrue(anchored, anchored.contains("超时"));
    }

    @Test public void waitUrlRefusesBadArgumentsBeforeAskingTheBrowser() {
        String none = error("action", "wait_url");
        assertTrue(none, none.contains("wait_url 需要 value"));
        assertTrue(error("action", "wait_url", "value", " ", "regex", "true").contains("需要 value"));
        assertTrue(error("action", "wait_url", "value", "[", "regex", "true").contains("正则不合法"));
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < BrowserWait.MAX_REGEX + 1; i++) tooLong.append('a');
        assertTrue(error("action", "wait_url", "value", tooLong.toString(), "regex", "true").contains("太长"));
        assertEquals("参数不对就没有问浏览器", 0, fake.count("kind:'wait_url'"));
    }

    @Test public void waitUrlGoneHitsWhenTheAddressStopsMatchingAndOnlyTimesOutOtherwise() {
        steps(fake.url, scene(), scene(), scene("url", "http://oa/index"));
        JsonObject hit = ok("action", "wait_url", "value", "/login", "gone", "true");
        assertTrue(flag(hit, "gone"));
        assertEquals("http://oa/index", str(hit, "url"));
        steps(fake.url, scene());                                   // 接着地址又一直是登录页
        String message = error("action", "wait_url", "value", "/login", "gone", "true", "timeoutMs", "200");
        assertTrue(message, message.contains("超时") && message.contains("/login") && message.contains(LOGIN_PAGE));
        assertEquals("等不到地址不算需要人工，会话照常", "ready", status());
    }

    // ===================== wait_text =====================

    @Test public void waitTextReportsWhetherTheTextAppeared() {
        steps(fake.text, scene("found", false), scene("found", false), scene("found", true));
        JsonObject hit = ok("action", "wait_text", "value", "提交\"成功'\n");
        assertTrue(flag(hit, "found"));
        assertEquals("提交\"成功'\n", str(hit, "value"));
        assertTrue(number(hit, "elapsedMs") >= 200);
        String expression = fake.last("kind:'wait_text'");
        assertTrue(expression, expression.contains("indexOf(" + new com.google.gson.Gson().toJson("提交\"成功'\n") + ")>=0"));
        assertTrue("在渲染出来的文字里找: " + expression, expression.contains("d.body.innerText"));
        assertFalse("只回找到没，不回页面文字", hit.has("text"));
    }

    @Test public void waitTextPausesTheSessionWhenLoginControlsShowUpFirst() {
        steps(fake.text, scene("found", false), scene("found", false, "authRequired", true));
        String message = error("action", "wait_text", "value", "提交成功");
        assertTrue(message, message.contains("waiting_user") && message.contains("登录"));
        assertEquals("waiting_user", status());
    }

    @Test public void waitTextThatIsAlreadyThereWinsOverTheLoginCheck() {
        steps(fake.text, scene("found", true, "authRequired", true));
        assertTrue(flag(ok("action", "wait_text", "value", "修改成功"), "found"));
        assertEquals("ready", status());
    }

    @Test public void waitTextGoneKeepsWaitingEvenOnALoginPageAndSaysSoWhenItTimesOut() {
        steps(fake.text, scene("found", true, "authRequired", true), scene("found", true, "authRequired", true), scene("found", false));
        JsonObject hit = ok("action", "wait_text", "value", "登录框", "gone", "true");
        assertFalse(flag(hit, "found"));
        assertTrue(flag(hit, "gone"));
        assertEquals("等消失的动作不暂停", "ready", status());
        steps(fake.text, scene("found", true, "authRequired", true));   // 接着文字又一直在
        String message = error("action", "wait_text", "value", "登录框", "gone", "true", "timeoutMs", "200");
        assertTrue(message, message.contains("超时") && message.contains("登录框") && message.contains("一直在"));
        assertEquals("ready", status());
    }

    @Test public void waitTextNeedsAValueAndGoesIntoTheFrameItIsGiven() {
        assertTrue(error("action", "wait_text").contains("wait_text 需要 value"));
        steps(fake.text, scene("found", true));
        ok("action", "wait_text", "value", "x", "frameSelector", "#fr");
        String expression = fake.last("kind:'wait_text'");
        assertTrue(expression, expression.contains("deepQueryAll(document,\"#fr\")") && expression.contains("选择器不是frame"));
    }

    // ===================== wait_gone =====================

    @Test public void waitGoneCountsWhatIsStillShownAndNeedsASelector() {
        assertTrue(error("action", "wait_gone").contains("selector"));
        steps(fake.gone, scene("matches", 2, "shown", 2), scene("matches", 2, "shown", 1), scene("matches", 1, "shown", 0));
        JsonObject hit = ok("action", "wait_gone", "selector", ".mask");
        assertEquals(1, number(hit, "matches"));
        assertEquals(0, number(hit, "shown"));
        assertEquals("wait_gone", str(hit, "action"));
        String expression = fake.last("kind:'wait_gone'");
        assertTrue(expression, expression.contains("deepQueryAll(d,\".mask\")"));
        assertTrue("不占位置 / 不可见 / 透明算消失: " + expression, expression.contains("getComputedStyle") && expression.contains("opacity"));
        // 探针自己的 visible() 本来就看视口（那是别的动作在用）；「消失」用的 shown() 不看
        String shown = expression.substring(expression.indexOf("function shown(x){"));
        shown = shown.substring(0, shown.indexOf("return true;}"));
        assertFalse("不看它在不在视口里: " + shown, shown.contains("innerWidth") || shown.contains("innerHeight"));
    }

    @Test public void waitGoneSaysHowManyAreStillThereWhenItTimesOut() {
        steps(fake.gone, scene("matches", 1, "shown", 1, "authRequired", true));
        String message = error("action", "wait_gone", "selector", "#mask", "timeoutMs", "200");
        assertTrue(message, message.contains("超时") && message.contains("#mask") && message.contains("匹配 1 个，看得见 1 个") && message.contains("登录/验证码控件"));
        assertEquals("等消失不暂停", "ready", status());
    }

    // ===================== wait / wait_selector 的 state =====================

    @Test public void waitSelectorStateEnabledWaitsForEnabledAndStateGoneUsesTheGoneProbe() {
        steps(fake.submit, WaitCdp.obj("visible", true, "disabled", true), WaitCdp.obj("visible", true, "disabled", true), WaitCdp.obj("visible", true, "disabled", false));
        JsonObject enabled = ok("action", "wait_selector", "selector", "#submit", "state", "enabled");
        assertEquals("enabled", str(enabled, "state"));
        assertFalse(flag(enabled, "disabled"));
        assertEquals("passed", str(enabled, "status"));
        assertTrue(number(enabled, "elapsedMs") >= 200);
        assertEquals(3, fake.submit.calls);
        steps(fake.gone, scene("matches", 1, "shown", 0));
        JsonObject left = ok("action", "wait", "selector", "#mask", "state", "gone");
        assertEquals("gone", str(left, "state"));
        assertEquals(1, fake.count("kind:'wait_gone'"));
    }

    @Test public void waitSelectorStateVisibleStopsOnLoginControls() {
        steps(fake.submit, WaitCdp.obj("visible", false, "disabled", false, "authRequired", false), WaitCdp.obj("visible", false, "disabled", false, "authRequired", true));
        String message = error("action", "wait_selector", "selector", "#submit", "state", "visible");
        assertTrue(message, message.contains("waiting_user"));
        assertEquals("waiting_user", status());
    }

    @Test public void waitSelectorWithStateTimesOutWithWhatTheElementIsNow() {
        fake.disabled = true;
        String message = error("action", "wait_selector", "selector", "#submit", "state", "enabled", "timeoutMs", "200");
        assertTrue(message, message.contains("超时") && message.contains("enabled") && message.contains("visible=true disabled=true"));
        assertEquals("ready", status());
        fake.visible = false;
        String hidden = error("action", "wait_selector", "selector", "#submit", "state", "visible", "timeoutMs", "200");
        assertTrue(hidden, hidden.contains("visible=false"));
    }

    @Test public void waitSelectorWithoutStateBehavesAsBefore() {
        JsonObject hit = ok("action", "wait_selector", "selector", "#submit");
        assertTrue(flag(hit, "interactive"));
        assertFalse("老行为的回执没有这些", hit.has("state") || hit.has("elapsedMs") || hit.has("action") || hit.has("status"));
        assertTrue(flag(ok("action", "wait_selector", "selector", "#submit", "interactive", "false"), "visible"));
        assertEquals("没带 state 就不碰新的探测", 0, fake.count("kind:'wait_"));
    }

    @Test public void badStateIsRefusedBeforeAskingTheBrowser() {
        assertTrue(error("action", "wait_selector", "selector", "#submit", "state", "hidden").contains("不认识的 state"));
        assertTrue(error("action", "wait_selector", "selector", "#submit", "state", "gone", "interactive", "false").contains("只能给一个"));
        assertEquals("参数不对就没有探页面", 0, fake.count("kind:'wait_") + fake.count("return info;"));
    }

    // ===================== 工具说明和入参表 =====================

    @Test public void theToolAdvertisesTheWaitActionsAndTheirParameters() {
        JsonObject properties = tool.schema().getAsJsonObject("properties");
        assertEquals("string", properties.getAsJsonObject("state").get("type").getAsString());
        assertEquals("boolean", properties.getAsJsonObject("regex").get("type").getAsString());
        assertEquals("boolean", properties.getAsJsonObject("gone").get("type").getAsString());
        String description = BrowserActionTool.helpText("wait");
        for (String word : new String[]{"wait_text", "wait_url", "wait_gone", "state=visible|enabled|gone", "regex=true", "gone=true", "elapsedMs"})
            assertTrue("帮助文案里没有 " + word, description.contains(word));
    }

    // ===================== 报错怎么处理 =====================

    @Test public void otherBrowserErrorsAreNotRetried() {
        steps(fake.url, new IOException("JS 异常: TypeError: x is undefined"));
        assertTrue(error("action", "wait_url", "value", "x").contains("x is undefined"));
        assertEquals(1, fake.url.calls);
        assertEquals("ready", status());
    }

    @Test public void aPageThatNeverStopsNavigatingTimesOutWithTheLastError() {
        steps(fake.url, new IOException("Inspected target navigated or closed"));
        String message = error("action", "wait_url", "value", "x", "timeoutMs", "200");
        assertTrue(message, message.contains("超时") && message.contains("导航") && message.contains("Inspected target navigated or closed"));
        assertEquals("ready", status());
    }

    // ===================== 老的等待在导航中途也一样接着等 =====================

    @Test public void waitSelectorKeepsWaitingWhileThePageIsNavigating() {
        steps(fake.submit, new IOException("Execution context was destroyed"), WaitCdp.obj("visible", true, "interactive", true, "disabled", false, "authRequired", false, "pageVersion", "pv"));
        JsonObject hit = ok("action", "wait_selector", "selector", "#submit");
        assertTrue(flag(hit, "interactive"));
        assertEquals("导航中途那一次不算，接着问到为止", 2, fake.submit.calls);
        assertEquals("ready", status());
    }

    @Test public void waitSelectorStillFailsRightAwayOnOtherBrowserErrors() {
        steps(fake.submit, new IOException("JS 异常: TypeError: boom"));
        String message = error("action", "wait_selector", "selector", "#submit");
        assertTrue(message, message.contains("boom"));
        assertEquals(1, fake.submit.calls);
    }

    @Test public void aClickWaitsForItsReceiptAcrossANavigation() {
        Script receipt = new Script();
        steps(receipt, WaitCdp.obj("visible", false, "text", ""), new IOException("Execution context was destroyed"),
                WaitCdp.obj("visible", true, "text", "已提交", "authRequired", false));
        fake.infos.put("#done", receipt);
        JsonObject out = ok("action", "click", "selector", "#submit", "expectedVersion", "pv", "receiptSelector", "#done", "receiptText", "已提交");
        assertEquals("passed", str(out, "status"));
        assertEquals("点之前看一次，点之后看到跳转中途那一次不算、再看到回执", 3, receipt.calls);
        assertEquals("ready", status());
    }
}
