package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 富表单动作不靠 Chrome 的那部分（内网浏览器方案 BR5）：用一个记命令的假 CDP 客户端，盯每一步发了什么——按键的两条
 * Input.dispatchKeyEvent、原生鼠标点了几下、选项按 Java 这边匹配出来的序号去点、contenteditable 的文字走 insertText、
 * 格式不对的日期在写值脚本发出去之前就被拦下、结果明确的失败不暂停会话。
 * 这里不冒充 Chrome：页面脚本真的做对了什么在 BrowserFormControlsTest。
 */
public class BrowserFormControlsFlowTest {
    private static final Pattern FORM_STEP = Pattern.compile("\\)\\(e,\"([a-zA-Z]+)\",\"([^\"]*)\",\"([^\"]*)\"\\);\\}\\)\\(\\)$");
    private static final Pattern SELECTOR = Pattern.compile("deepQueryAll\\((?:d|document),\"([^\"]*)\"\\)");
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

    /**
     * 假浏览器（直连页面端点的老路径）。页面是一张小表：#native（SELECT）、#ddBtn（带下拉语义的自定义下拉，点开出 role=option 的三项）、
     * #box（带下拉语义但点了不出选项）、#cb1 / #cb2 / #r1（复选框 / 单选框）、#text、#ce（contenteditable）、#date、#search、#pw（密码框）、
     * #stubborn（清不掉的框）。按 Java 这边发的函数名 / 脚本尾部的「哪一步」代答。
     */
    private static final class FormCdp extends CdpClient {
        static final String[][] OPTIONS = {{"财务部", "fin"}, {"人力资源部", "hr"}, {"信息中心", "it"}};
        static final String[][] NATIVE = {{"请选择", ""}, {"北京", "bj"}, {"上海", "sh"}};
        /** AX 树里的节点：backend 节点号 → 角色 / 名字 / 页面里的元素 */
        static final String[][] NODES = {{"2", "combobox", "原生下拉", "#native"}, {"14", "button", "请选择部门", "#ddBtn"},
                {"6", "checkbox", "复选框A", "#cb1"}, {"90", "checkbox", "复选框B", "#cb2"}, {"91", "radio", "单选A", "#r1"},
                {"4", "textbox", "文本", "#text"}, {"5", "textbox", "搜索", "#search"}, {"49", "spinbutton", "年 年", "#datefield"},
                {"70", "textbox", "富文本", "#rte"}, {"80", "combobox", "点了也不出选项", "#box"}, {"95", "button", "冻住的按钮", "#frozen"}};

        final List<String> commands = Collections.synchronizedList(new ArrayList<String>());
        /** 发过来的每一条脚本（数「某种脚本发了几条」用） */
        final List<String> expressions = Collections.synchronizedList(new ArrayList<String>());
        final List<JsonObject> keyEvents = Collections.synchronizedList(new ArrayList<JsonObject>());
        final List<JsonObject> mouseEvents = Collections.synchronizedList(new ArrayList<JsonObject>());
        final List<String> inserts = Collections.synchronizedList(new ArrayList<String>());
        final List<String> optionClicks = Collections.synchronizedList(new ArrayList<String>());
        final List<String> nativeSets = Collections.synchronizedList(new ArrayList<String>());
        /** 走了原生 setter 的 type（日期框） */
        final List<String> setterCalls = Collections.synchronizedList(new ArrayList<String>());
        boolean connected, open, cb1, cb2 = true, r1, r2 = true, refuseToggle, stubborn;
        String face = "请选择部门", text = "旧值", editable = "可编辑文本", search = "", date = "", nativeValue = "", focused = "", clicking = "";

        FormCdp() { super(1000, 1000); }

        @Override public void connect(String wsUrl) { connected = true; }

        @Override public boolean isConnected() { return connected; }

        @Override public JsonObject command(String method, JsonObject params) {
            commands.add(method);
            JsonObject p = params == null ? new JsonObject() : params;
            if ("Runtime.evaluate".equals(method)) return evaluate(str(p, "expression"));
            if ("Runtime.callFunctionOn".equals(method)) return callOn(p);
            if ("Input.dispatchKeyEvent".equals(method)) { keyEvents.add(p); return new JsonObject(); }
            if ("Input.insertText".equals(method)) {
                String t = str(p, "text");
                inserts.add(t);
                if ("#ce".equals(focused) || "#rte".equals(focused)) editable = t;
                else if ("#text".equals(focused)) text = t;
                else if ("#search".equals(focused)) search = t;
                return new JsonObject();
            }
            if ("Input.dispatchMouseEvent".equals(method)) {
                mouseEvents.add(p);
                if ("mouseReleased".equals(str(p, "type"))) click(p.get("y").getAsDouble());
                return new JsonObject();
            }
            if ("Accessibility.getFullAXTree".equals(method)) return tree();
            if ("DOM.resolveNode".equals(method)) return wrap("object", obj("objectId", "obj-" + p.get("backendNodeId").getAsInt()));
            if ("DOM.describeNode".equals(method)) {
                String id = str(p, "objectId");
                return wrap("node", obj("backendNodeId", 900 + Integer.parseInt(id.substring(id.lastIndexOf('-') + 1))));
            }
            if ("DOM.getBoxModel".equals(method)) return wrap("model", obj("content", quad(p.get("backendNodeId").getAsInt())));
            if ("Page.getLayoutMetrics".equals(method)) return wrap("cssLayoutViewport", obj("clientWidth", 1280, "clientHeight", 720));
            return new JsonObject();
        }

        /** 触发元素在 10..30 这一行；第 n 个选项（节点号 900+n）在 40+(n-1)*20 起的一行 */
        private JsonArray quad(int backend) {
            double top = backend > 900 ? 40 + (backend - 901) * 20 : 10;
            JsonArray quad = new JsonArray();
            for (double v : new double[]{10, top, 110, top, 110, top + 20, 10, top + 20}) quad.add(new JsonPrimitive(v));
            return quad;
        }

        private void click(double y) {
            if (y < 35) {
                if ("#ddBtn".equals(clicking)) open = !open;
                else if ("#cb1".equals(clicking)) cb1 = refuseToggle ? cb1 : !cb1;
                else if ("#cb2".equals(clicking)) cb2 = !cb2;
                else if ("#r1".equals(clicking)) { r1 = true; r2 = false; }
            } else pickOption((int) ((y - 40) / 20) + 1);
        }

        private void scriptClick(String selector) {
            clicking = selector;
            click(20);
        }

        private void pickOption(int n) {
            if (n < 1 || n > OPTIONS.length) return;
            face = OPTIONS[n - 1][0];
            open = false;
            optionClicks.add(String.valueOf(n));
        }

        private static String elementOf(String objectId) {
            if (objectId.startsWith("obj-opt-")) return "#option" + objectId.substring(8);
            String backend = objectId.substring(objectId.indexOf('-') + 1);
            for (String[] n : NODES) if (n[0].equals(backend)) return n[3];
            return "";
        }

        private JsonObject callOn(JsonObject p) {
            String fn = str(p, "functionDeclaration"), el = elementOf(str(p, "objectId"));
            boolean byValue = !p.has("returnByValue") || p.get("returnByValue").getAsBoolean();
            String a = arg(p, 0), b = arg(p, 1), c = arg(p, 2);
            if (fn.startsWith("function(what,a,b){") || fn.startsWith("function(at,nonce){")) {
                clicking = el;
                if (!byValue || fn.startsWith("function(at,nonce)")) return wrap("result", obj("objectId", "obj-opt-" + a));
                return value(step(el, a, b, c));
            }
            clicking = el;
            if (fn.contains("date_value_rejected")) { date = a; setterCalls.add("type:" + el + ":" + a); return value(obj("executed", true, "value", date)); }
            if (fn.contains("date:false")) return value(obj("executed", true, "date", "#date".equals(el) || "#datefield".equals(el), "type", "date"));
            if (fn.contains("reason:'not_connected'")) return value(obj("executed", true, "docVersion", "dv1"));
            if (fn.contains("version:(")) return value(obj("version", "dv1"));
            if (fn.contains("action==='type'")) return value(obj("executed", true, "focused", true, "before", valueOf(el), "rect", rect(10)));
            if (fn.contains("elementFromPoint(Number(x)")) return value(obj("hit", true));
            if (fn.contains("focused:deepActive(x)===e};}")) { focused = el; return value(obj("executed", true, "focused", !el.isEmpty())); }
            if (fn.contains("executed:now.trim()===''")) return value(obj("executed", true, "value", "#ce".equals(el) ? editable : "#text".equals(el) ? text : ""));
            if (fn.contains("reason:'value_unchanged'")) return value(obj("executed", true, "value", valueOf(el), "text", valueOf(el)));
            return value(obj("executed", true));
        }

        /** 页面函数的某一步（两条路径共用） */
        private JsonObject step(String el, String what, String a, String b) {
            clicking = el;
            if ("kind".equals(what)) {
                boolean select = "#native".equals(el), marked = "#ddBtn".equals(el) || "#box".equals(el);
                return obj("executed", true, "select", select, "marked", marked, "expanded", "#ddBtn".equals(el) ? open : null,
                        "tag", tag(el), "role", "#ddBtn".equals(el) ? "button" : "#box".equals(el) ? "combobox" : "", "hit", true, "rect", rect(10));
            }
            if ("tag".equals(what)) return obj("executed", true, "tagged", 3);
            if ("options".equals(what)) {
                JsonArray list = new JsonArray();
                if (open && "#ddBtn".equals(el))
                    for (int i = 0; i < OPTIONS.length; i++)
                        list.add(obj("index", i + 1, "text", OPTIONS[i][0], "value", OPTIONS[i][1], "disabled", false, "hit", true, "rect", rect(40 + i * 20)));
                return obj("executed", true, "options", list);
            }
            if ("clickAt".equals(what)) {
                int n = Integer.parseInt(a);
                if (!open) return obj("executed", false, "reason", "option_gone");
                pickOption(n);
                return obj("executed", true, "option", obj("index", n));
            }
            if ("face".equals(what)) return obj("executed", true, "display", face, "expanded", open);
            if ("toggle".equals(what)) {
                boolean box = "#cb1".equals(el) || "#cb2".equals(el), radio = "#r1".equals(el);
                if (!box && !radio) return obj("executed", false, "reason", "not_a_toggle", "tag", tag(el), "role", "", "type", inputType(el));
                return obj("executed", true, "native", true, "checked", box ? ("#cb1".equals(el) ? cb1 : cb2) : r1, "mixed", false, "radio", radio);
            }
            if ("focus".equals(what)) { focused = "#frozen".equals(el) ? "" : el; return obj("executed", true, "focused", !"#frozen".equals(el) && !el.isEmpty()); }
            if ("active".equals(what)) return obj("executed", true, "target", obj("tag", tag(focused), "id", focused.startsWith("#") ? focused.substring(1) : focused, "type", inputType(focused),
                    "name", "", "value", valueOf(focused), "checked", null, "contentEditable", "#ce".equals(focused) || "#rte".equals(focused)));
            if ("nativeOptions".equals(what)) {
                JsonArray list = new JsonArray();
                for (int i = 0; i < NATIVE.length; i++) list.add(obj("index", i + 1, "text", NATIVE[i][0], "value", NATIVE[i][1], "disabled", false));
                return obj("executed", true, "multiple", false, "options", list);
            }
            if ("nativeSet".equals(what)) {
                int i = Integer.parseInt(a);
                nativeSets.add(a);
                nativeValue = NATIVE[i][1];
                return obj("executed", true, "option", obj("index", i + 1, "text", NATIVE[i][0], "value", NATIVE[i][1]), "display", NATIVE[i][0]);
            }
            if ("clear".equals(what)) {
                focused = el;
                if ("#stubborn".equals(el)) return obj("executed", false, "value", "x", "contentEditable", false, "tag", "INPUT");
                if ("#ce".equals(el)) editable = ""; else if ("#text".equals(el)) text = "";
                return obj("executed", true, "value", "", "contentEditable", "#ce".equals(el), "tag", tag(el));
            }
            if ("typeFinish".equals(what)) return obj("executed", true, "value", editable, "matches", editable.trim().equals(a.trim()));
            return obj("executed", false, "reason", "unknown_" + what);
        }

        private JsonObject evaluate(String expression) {
            expressions.add(expression);
            Matcher form = FORM_STEP.matcher(expression);
            if (form.find()) return value(step(selectorOf(expression), form.group(1), form.group(2), form.group(3)));
            String selector = selectorOf(expression);
            if (expression.contains("e.click();return {executed:true};")) { scriptClick(selector); return value(obj("executed", true)); }
            if (expression.contains("pd.set.call(e,") && expression.contains("return {executed:true,before:info};")) {
                if ("#ce".equals(selector) || "#rte".equals(selector)) focused = selector;   // 这段脚本对 contenteditable 只做聚焦 + 全选
                if ("#date".equals(selector)) {
                    Matcher v = Pattern.compile("pd\\.set\\.call\\(e,\"([^\"]*)\"\\)").matcher(expression);
                    date = v.find() ? v.group(1) : "";
                    setterCalls.add("type:#date:" + date);
                } else if ("#text".equals(selector) || "#search".equals(selector)) {
                    Matcher v = Pattern.compile("pd\\.set\\.call\\(e,\"([^\"]*)\"\\)").matcher(expression);
                    if (v.find()) { if ("#text".equals(selector)) text = v.group(1); else search = v.group(1); }
                }
                return value(obj("executed", true, "contentEditable", "#ce".equals(selector), "before", valueOf(selector)));
            }
            if (expression.contains("return info;")) return value(scene(selector));
            if (expression.contains("document.readyState")) return value(new JsonPrimitive("complete"));
            if (expression.contains("location.href")) return value(new JsonPrimitive("http://oa/form"));
            return new JsonObject();
        }

        private static String selectorOf(String expression) {
            Matcher m = SELECTOR.matcher(expression);
            return m.find() ? m.group(1) : "";
        }

        private String valueOf(String selector) {
            if ("#text".equals(selector)) return text;
            if ("#ce".equals(selector) || "#rte".equals(selector)) return editable;
            if ("#native".equals(selector)) return nativeValue;
            if ("#search".equals(selector)) return search;
            if ("#date".equals(selector) || "#datefield".equals(selector)) return date;
            if ("#pw".equals(selector)) return "***";
            if ("#stubborn".equals(selector)) return stubborn ? "x" : "";
            return "";
        }

        private static String tag(String selector) {
            if (Arrays.asList("#text", "#search", "#date", "#datefield", "#pw", "#cb1", "#cb2", "#r1", "#stubborn").contains(selector)) return "INPUT";
            if ("#native".equals(selector)) return "SELECT";
            if (Arrays.asList("#ce", "#rte", "#ddBtn", "#box").contains(selector)) return "DIV";
            return selector.isEmpty() ? "HTML" : "BODY";
        }

        private static String inputType(String selector) {
            if ("#date".equals(selector) || "#datefield".equals(selector)) return "date";
            if ("#pw".equals(selector)) return "password";
            if ("#cb1".equals(selector) || "#cb2".equals(selector)) return "checkbox";
            if ("#r1".equals(selector)) return "radio";
            return Arrays.asList("#text", "#search", "#stubborn").contains(selector) ? "text" : "";
        }

        private JsonObject scene(String selector) {
            boolean present = !selector.equals("#missing");
            Boolean checked = null;
            if ("#cb1".equals(selector)) checked = cb1;
            if ("#cb2".equals(selector)) checked = cb2;
            if ("#r1".equals(selector)) checked = r1;
            JsonObject info = new JsonObject();
            info.addProperty("pageVersion", "pv");
            info.addProperty("url", "http://oa/form");
            info.addProperty("title", "表单");
            info.addProperty("matches", present ? 1 : 0);
            info.addProperty("visible", present);
            info.addProperty("interactive", present);
            info.addProperty("disabled", false);
            info.addProperty("authRequired", false);
            info.addProperty("text", valueOf(selector));
            info.addProperty("tag", tag(selector));
            info.addProperty("role", "#ddBtn".equals(selector) ? "button" : "#box".equals(selector) ? "combobox" : "");
            info.addProperty("inputType", inputType(selector));
            info.addProperty("value", valueOf(selector));
            info.add("checked", checked == null ? null : new JsonPrimitive(checked));
            info.addProperty("contentEditable", "#ce".equals(selector) || "#rte".equals(selector));
            info.add("rect", rect(10));
            return info;
        }

        private static JsonObject rect(double top) { return obj("x", 10, "y", top, "width", 100, "height", 20); }

        private JsonObject tree() {
            JsonArray nodes = new JsonArray();
            for (String[] n : NODES) {
                JsonObject node = new JsonObject();
                node.addProperty("nodeId", "n" + n[0]);
                node.addProperty("ignored", false);
                node.addProperty("backendDOMNodeId", Integer.parseInt(n[0]));
                node.add("role", obj("value", n[1]));
                node.add("name", obj("value", n[2]));
                nodes.add(node);
            }
            return obj("nodes", nodes);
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

        private static JsonObject wrap(String key, Object value) { return obj(key, value); }

        private static JsonObject value(Object v) { return wrap("result", obj("value", v)); }

        private static String arg(JsonObject p, int i) {
            return p.has("arguments") && p.getAsJsonArray("arguments").size() > i && p.getAsJsonArray("arguments").get(i).getAsJsonObject().has("value")
                    ? p.getAsJsonArray("arguments").get(i).getAsJsonObject().get("value").getAsString() : "";
        }

        private static String str(JsonObject o, String k) { return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : ""; }

        /** 发过来的脚本里带 needle 的有几条 */
        int count(String needle) {
            int n = 0;
            synchronized (expressions) { for (String e : expressions) if (e.contains(needle)) n++; }
            return n;
        }
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FormCdp fake;
    private BrowserSession session;
    private BrowserActionTool tool;

    @Before public void connectToTheFakeBrowser() throws Exception {
        fake = new FormCdp();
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

    private String status() { return parse(tool.execute(json("action", "status"))).get("status").getAsString(); }

    private static String str(JsonObject o, String k) { return o.get(k).getAsString(); }

    /** 先取快照，再按「角色 + 名字」的 ref 做动作（带上快照版本） */
    private JsonObject onRef(String role, String name, String action, String... extra) {
        ToolResult snapshot = tool.execute(json("action", "ax_snapshot"));
        assertTrue(snapshot.output, snapshot.ok);
        JsonObject out = parse(snapshot);
        String ref = "";
        for (String line : out.get("tree").getAsString().split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(2).equals(role) && m.group(3).equals(name)) ref = m.group(1);
        }
        assertFalse("快照里没有 " + role + " \"" + name + "\": " + out.get("tree"), ref.isEmpty());
        JsonObject args = json("action", action, "ref", "@" + ref, "expectedVersion", out.get("snapshotVersion").getAsString());
        for (int i = 0; i < extra.length; i += 2) args.addProperty(extra[i], extra[i + 1]);
        return args;
    }

    // ===================== 按键 =====================

    @Test public void pressKeySendsKeyDownAndKeyUpWithTheVirtualKeyCode() {
        ToolResult r = tool.execute(json("action", "press_key", "selector", "#search", "key", "Enter"));
        assertTrue(r.output, r.ok);
        assertEquals("按下、抬起各一条", 2, fake.keyEvents.size());
        JsonObject down = fake.keyEvents.get(0), up = fake.keyEvents.get(1);
        assertEquals("keyDown", str(down, "type"));
        assertEquals("Enter", str(down, "key"));
        assertEquals("Enter", str(down, "code"));
        assertEquals(13, down.get("windowsVirtualKeyCode").getAsInt());
        assertEquals("\r", str(down, "text"));
        assertEquals(0, down.get("modifiers").getAsInt());
        assertEquals("keyUp", str(up, "type"));
        assertEquals("Enter", str(up, "key"));
        assertFalse("抬起不带文本", up.has("text"));
        JsonObject out = parse(r);
        assertEquals("passed", out.get("status").getAsString());
        assertEquals("Enter", out.get("key").getAsString());
        assertEquals("native", out.get("input").getAsString());
        assertEquals("search", out.getAsJsonObject("target").get("id").getAsString());
        ToolResult shifted = tool.execute(json("action", "press_key", "selector", "#search", "key", "Tab", "modifiers", "shift"));
        assertTrue(shifted.output, shifted.ok);
        assertEquals(8, fake.keyEvents.get(2).get("modifiers").getAsInt());
        assertEquals("shift", parse(shifted).get("modifierNames").getAsString());
    }

    @Test public void pressKeyWithoutATargetGoesToWhateverIsFocusedAndOtherActionsNeedASelector() {
        fake.focused = "#search";
        ToolResult r = tool.execute(json("action", "press_key", "key", "ArrowDown"));
        assertTrue(r.output, r.ok);
        assertEquals("search", parse(r).getAsJsonObject("target").get("id").getAsString());
        assertEquals("ArrowDown", str(fake.keyEvents.get(0), "key"));
        assertEquals(40, fake.keyEvents.get(0).get("windowsVirtualKeyCode").getAsInt());
        assertEquals(2, fake.keyEvents.size());
        ToolResult noSelector = tool.execute(json("action", "clear"));
        assertFalse(noSelector.output, noSelector.ok);
        assertTrue(noSelector.output, noSelector.output.contains("需要 selector"));
        assertEquals("clear 一步都没发", 0, fake.count(")(e,\"clear\""));
        assertEquals("ready", status());
    }

    @Test public void anUnknownKeyIsRefusedBeforeAnyKeyIsSent() {
        ToolResult r = tool.execute(json("action", "press_key", "selector", "#search", "key", "Shift"));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("不认识的按键") && r.output.contains("Enter"));
        assertTrue(fake.keyEvents.isEmpty());
        assertEquals("ready", status());
    }

    @Test public void onTheRefPathPressKeyFocusesTheNodeFirst() {
        ToolResult r = tool.execute(onRef("textbox", "搜索", "press_key", "key", "Enter"));
        assertTrue(r.output, r.ok);
        assertEquals("#search", fake.focused);
        assertEquals(2, fake.keyEvents.size());
        assertEquals("search", parse(r).getAsJsonObject("target").get("id").getAsString());
        assertEquals("ax-1", parse(r).get("snapshotVersion").getAsString());
    }

    // ===================== 复选框 / 单选框 =====================

    @Test public void aCheckboxThatIsAlreadyRightIsNotClicked() {
        ToolResult checked = tool.execute(json("action", "check", "selector", "#cb2"));
        assertTrue(checked.output, checked.ok);
        JsonObject out = parse(checked);
        assertEquals("already_satisfied", out.get("status").getAsString());
        assertFalse(out.get("actionExecuted").getAsBoolean());
        assertTrue(out.get("checked").getAsBoolean());
        ToolResult unchecked = tool.execute(json("action", "uncheck", "selector", "#cb1"));
        assertEquals("already_satisfied", parse(unchecked).get("status").getAsString());
        assertTrue("一下都没点", fake.mouseEvents.isEmpty());
        assertEquals(0, fake.count("e.click();return"));
        assertEquals("ready", status());
    }

    @Test public void aRadioIsNeverUncheckedAndSomethingThatIsNotAToggleIsRefused() {
        ToolResult radio = tool.execute(json("action", "uncheck", "selector", "#r2"));
        assertFalse(radio.output, radio.ok);
        assertTrue(radio.output, radio.output.contains("单选框") && radio.output.contains("未执行"));
        ToolResult notABox = tool.execute(json("action", "check", "selector", "#text"));
        assertFalse(notABox.output, notABox.ok);
        assertTrue(notABox.output, notABox.output.contains("不是复选框") && notABox.output.contains("INPUT") && notABox.output.contains("未执行"));
        assertTrue(fake.mouseEvents.isEmpty());
        assertEquals(0, fake.count("e.click();return"));
        assertEquals("ready", status());
    }

    @Test public void aClickThatDoesNotChangeTheToggleIsReportedAndTheSessionStaysReady() {
        fake.refuseToggle = true;
        ToolResult r = tool.execute(json("action", "check", "selector", "#cb1"));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("点了之后没有勾上") && r.output.contains("只点了一次"));
        assertEquals("移动、按下、抬起", 3, fake.mouseEvents.size());
        assertEquals("结果是明确的：不暂停", "ready", status());
    }

    @Test public void onTheRefPathACheckClicksNativelyOnceAndReadsItBack() {
        ToolResult r = tool.execute(onRef("checkbox", "复选框A", "check"));
        assertTrue(r.output, r.ok);
        assertTrue(fake.cb1);
        assertEquals(3, fake.mouseEvents.size());
        JsonObject out = parse(r);
        assertEquals("passed", out.get("status").getAsString());
        assertTrue(out.get("checked").getAsBoolean());
        assertTrue(out.get("changed").getAsBoolean());
        assertEquals("native", out.get("input").getAsString());
        assertEquals("native", out.get("toggle").getAsString());
        ToolResult again = tool.execute(onRef("checkbox", "复选框A", "check"));
        assertEquals("已经勾上就不再点", "already_satisfied", parse(again).get("status").getAsString());
        assertEquals(3, fake.mouseEvents.size());
    }

    @Test public void onTheRefPathAClickThatDoesNotChangeTheToggleIsReported() {
        fake.refuseToggle = true;
        ToolResult r = tool.execute(onRef("checkbox", "复选框A", "check"));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("点了之后没有勾上") && r.output.contains("只点了一次"));
        assertEquals(3, fake.mouseEvents.size());
        assertEquals("结果是明确的：不暂停", "ready", status());
    }

    @Test public void onTheRefPathAnUncheckOnARadioAndASelectOnATextFieldAreRefused() {
        ToolResult radio = tool.execute(onRef("radio", "单选A", "check"));
        assertTrue(radio.output, radio.ok);
        ToolResult unpick = tool.execute(onRef("radio", "单选A", "uncheck"));
        assertFalse(unpick.output, unpick.ok);
        assertTrue(unpick.output, unpick.output.contains("单选框") && unpick.output.contains("未执行"));
        ToolResult notADropdown = tool.execute(onRef("textbox", "文本", "select_option", "value", "甲"));
        assertFalse(notADropdown.output, notADropdown.ok);
        assertTrue(notADropdown.output, notADropdown.output.contains("不带下拉语义") && notADropdown.output.contains("未执行"));
        assertEquals("只点过单选框那一下", 3, fake.mouseEvents.size());
        assertEquals("ready", status());
    }

    @Test public void aDropdownThatIsAlreadyOpenIsNotClickedAgain() {
        fake.open = true;
        ToolResult r = tool.execute(onRef("button", "请选择部门", "select_option", "value", "hr"));
        assertTrue(r.output, r.ok);
        assertEquals("只点了选项那一下", 3, fake.mouseEvents.size());
        assertEquals(Arrays.asList("2"), fake.optionClicks);
        assertEquals("js", parse(r).get("expandInput").getAsString());
    }

    @Test public void aKeyIsNotSentWhenTheTargetCannotBeFocused() {
        ToolResult viaRef = tool.execute(onRef("button", "冻住的按钮", "press_key", "key", "Enter"));
        assertFalse(viaRef.output, viaRef.ok);
        assertTrue(viaRef.output, viaRef.output.contains("聚焦不到") && viaRef.output.contains("未执行"));
        ToolResult viaSelector = tool.execute(json("action", "press_key", "selector", "#frozen", "key", "Enter"));
        assertFalse(viaSelector.output, viaSelector.ok);
        assertTrue(viaSelector.output, viaSelector.output.contains("聚焦不到") && viaSelector.output.contains("未执行"));
        assertTrue("按键一条都没发", fake.keyEvents.isEmpty());
        assertEquals("ready", status());
    }

    @Test public void theToolAdvertisesTheFormActionsAndTheirParameters() {
        BrowserActionTool plain = new BrowserActionTool(session);
        String formHelp = BrowserActionTool.helpText("form");
        assertTrue(formHelp, formHelp.contains("select_option") && formHelp.contains("check / uncheck")
                && formHelp.contains("clear") && formHelp.contains("press_key") && formHelp.contains("yyyy-mm-dd")
                && formHelp.contains("custom=true"));
        assertTrue("常驻说明精简并指向帮助", plain.description().length() <= 350 && plain.description().contains("BrowserAction(action=\"help\""));
        JsonObject properties = plain.schema().getAsJsonObject("properties");
        for (String name : new String[]{"key", "modifiers", "custom", "index", "value", "selector", "ref"})
            assertTrue("入参缺 " + name, properties.has(name));
        assertEquals("boolean", properties.getAsJsonObject("custom").get("type").getAsString());
        assertEquals("integer", properties.getAsJsonObject("index").get("type").getAsString());
    }

    // ===================== 下拉 =====================

    @Test public void aNativeSelectIsSetAtThePositionJavaMatched() {
        ToolResult r = tool.execute(json("action", "select_option", "selector", "#native", "value", "sh"));
        assertTrue(r.output, r.ok);
        assertEquals("清单里从 0 起的位置（上海是第三项）", Arrays.asList("2"), fake.nativeSets);
        JsonObject out = parse(r);
        assertEquals("native_select", out.get("kind").getAsString());
        assertEquals("value", out.get("matchedBy").getAsString());
        assertEquals("sh", out.getAsJsonObject("option").get("value").getAsString());
        assertEquals("上海", out.getAsJsonObject("option").get("text").getAsString());
        assertEquals(3, out.getAsJsonObject("option").get("index").getAsInt());
        assertEquals("上海", out.get("display").getAsString());
        assertTrue("原生 select 不用鼠标", fake.mouseEvents.isEmpty());
    }

    @Test public void aMissingNativeOptionIsRefusedWithoutTouchingTheSelect() {
        ToolResult r = tool.execute(json("action", "select_option", "selector", "#native", "value", "东京"));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("东京") && r.output.contains("北京(bj)") && r.output.contains("未执行"));
        assertTrue(fake.nativeSets.isEmpty());
        assertTrue(fake.mouseEvents.isEmpty());
        assertEquals("不暂停", "ready", status());
    }

    @Test public void aCustomDropdownIsClickedOpenedAndTheMatchedOptionIsClickedWhereItIs() {
        ToolResult r = tool.execute(json("action", "select_option", "selector", "#ddBtn", "value", "hr"));
        assertTrue(r.output, r.ok);
        assertEquals("展开一下、点选项一下：各是移动 + 按下 + 抬起", 6, fake.mouseEvents.size());
        assertEquals(Arrays.asList("2"), fake.optionClicks);
        assertTrue("第二个选项在第二行", fake.mouseEvents.get(4).get("y").getAsDouble() >= 60);
        JsonObject out = parse(r);
        assertEquals("custom", out.get("kind").getAsString());
        assertEquals("native", out.get("input").getAsString());
        assertEquals("native", out.get("expandInput").getAsString());
        assertEquals("value", out.get("matchedBy").getAsString());
        assertEquals("人力资源部", out.get("display").getAsString());
        assertFalse(out.get("expanded").getAsBoolean());
        assertEquals(2, out.getAsJsonObject("option").get("index").getAsInt());
    }

    @Test public void onTheRefPathTheOptionIsPickedByItsOwnIndex() {
        // 改的时候出过一次序号差一位（把清单里从 0 起的位置当成了从 1 起的序号，点到了前一项）：这里盯住点的是第二项
        ToolResult r = tool.execute(onRef("button", "请选择部门", "select_option", "value", "hr"));
        assertTrue(r.output, r.ok);
        assertEquals(Arrays.asList("2"), fake.optionClicks);
        assertEquals(6, fake.mouseEvents.size());
        assertEquals("人力资源部", parse(r).get("display").getAsString());
        assertEquals("ax-1", parse(r).get("snapshotVersion").getAsString());
    }

    @Test public void aDropdownThatShowsNoOptionsIsReportedAndNothingElseIsClicked() {
        ToolResult r = tool.execute(json("action", "select_option", "selector", "#box", "value", "甲", "timeoutMs", "300"));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("没有等到选项") && r.output.contains("没有点任何选项") && r.output.contains("ax_snapshot"));
        assertEquals("只点了展开那一下", 3, fake.mouseEvents.size());
        assertTrue(fake.optionClicks.isEmpty());
        assertEquals("ready", status());
    }

    @Test public void anElementWithoutDropdownSemanticsIsNotClickedUnlessToldTo() {
        ToolResult r = tool.execute(json("action", "select_option", "selector", "#text", "value", "甲"));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("不带下拉语义") && r.output.contains("custom=true") && r.output.contains("未执行"));
        assertTrue(fake.mouseEvents.isEmpty());
        assertEquals(0, fake.count("e.click();return"));
        ToolResult forced = tool.execute(json("action", "select_option", "selector", "#text", "value", "甲", "custom", "true", "timeoutMs", "250"));
        assertFalse(forced.output, forced.ok);
        assertTrue(forced.output, forced.output.contains("没有等到选项"));
        assertEquals("说了是自定义下拉才点那一下", 3, fake.mouseEvents.size());
        assertEquals("ready", status());
    }

    // ===================== type / clear =====================

    @Test public void typingIntoContentEditableUsesTheNativeInsertTextAndReadsItBack() {
        ToolResult r = tool.execute(json("action", "type", "selector", "#ce", "value", "新文字"));
        assertTrue(r.output, r.ok);
        assertEquals(Arrays.asList("新文字"), fake.inserts);
        assertEquals("新文字", parse(r).get("value").getAsString());
        assertTrue("页面没有改写输入的内容", parse(r).get("matchesValue").getAsBoolean());
        assertTrue("不是日期框：没有走日期的 setter", fake.setterCalls.isEmpty());
        assertEquals("ready", status());
    }

    @Test public void aDateWithTheWrongFormatIsRefusedBeforeTheSetterRuns() {
        ToolResult bad = tool.execute(json("action", "type", "selector", "#date", "value", "2026/12/15"));
        assertFalse(bad.output, bad.ok);
        assertTrue(bad.output, bad.output.contains("yyyy-mm-dd") && bad.output.contains("未执行"));
        assertTrue(fake.setterCalls.isEmpty());
        assertEquals("ready", status());
        ToolResult ok = tool.execute(json("action", "type", "selector", "#date", "value", "2026-12-15"));
        assertTrue(ok.output, ok.ok);
        assertEquals(Arrays.asList("type:#date:2026-12-15"), fake.setterCalls);
        assertEquals("2026-12-15", parse(ok).get("value").getAsString());
        assertEquals("date", parse(ok).get("inputType").getAsString());
    }

    @Test public void clearReportsWhatIsLeftWhenThePageKeepsTheValue() {
        ToolResult r = tool.execute(json("action", "clear", "selector", "#text"));
        assertTrue(r.output, r.ok);
        assertEquals("", parse(r).get("value").getAsString());
        assertTrue(parse(r).get("cleared").getAsBoolean());
        assertEquals("", fake.text);
        fake.stubborn = true;
        ToolResult kept = tool.execute(json("action", "clear", "selector", "#stubborn"));
        assertFalse(kept.output, kept.ok);
        assertTrue(kept.output, kept.output.contains("清空之后值还是") && kept.output.contains("没有重试"));
        assertEquals("ready", status());
    }

    @Test public void onTheRefPathClearUsesAnEmptyInsertText() {
        ToolResult r = tool.execute(onRef("textbox", "文本", "clear"));
        assertTrue(r.output, r.ok);
        assertEquals(Arrays.asList(""), fake.inserts);
        assertEquals("", fake.text);
        assertEquals("native", parse(r).get("input").getAsString());
        assertEquals("", parse(r).get("value").getAsString());
    }

    @Test public void passwordValuesAreMaskedInProbesAndReadBacks() {
        ToolResult state = tool.execute(json("action", "status", "selector", "#pw"));
        assertEquals("***", parse(state).getAsJsonObject("page").get("value").getAsString());
        ToolResult key = tool.execute(json("action", "press_key", "selector", "#pw", "key", "End"));
        assertTrue(key.output, key.ok);
        assertEquals("***", parse(key).getAsJsonObject("target").get("value").getAsString());
    }
}
