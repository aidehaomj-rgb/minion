package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 富表单控件在本机真实 Chrome 上（内网浏览器方案 BR5）：{@code form-controls.html} 上的原生 select、自定义下拉、复选框 / 单选框、
 * 清空、按键、contenteditable、日期框。动手前用探针量过（Chrome 159 无头实例）：选择器路径的 type 打到 contenteditable 上只挂了一个
 * value 展示属性、页面文字没变；日期框写进格式不对的值会被浏览器静默清空；Input.dispatchKeyEvent 的 Enter / Tab / Escape / 方向键
 * 页面都收得到（isTrusted）；日期框在 AX 树里是一个 Date 节点加三个数字框。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserFormControlsTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private static Path workspaceDir;
    private BrowserManager manager;
    private BrowserActionTool tool;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
        workspaceDir = Files.createTempDirectory("minion-form-ws");
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (workspaceDir != null) {
            try (Stream<Path> walk = Files.walk(workspaceDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }

    @Before public void openTheFormPage() {
        fixtures.clearReports();
        manager = chrome.manager();
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/form-controls.html")));
        assertTrue(opened.output, opened.ok);
    }

    /** 每个用例自己的管理器：用完只断开自己的调试连接（页签留给 Chrome，进程在类结束时统一结束） */
    @After public void closeManager() { if (manager != null) manager.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    private JsonObject snapshot() {
        ToolResult r = tool.execute(json("action", "ax_snapshot"));
        assertTrue(r.output, r.ok);
        return parse(r);
    }

    /** 树里某个「角色 + 名字」的引用 */
    private static String ref(JsonObject snapshot, String role, String name) {
        for (String line : snapshot.get("tree").getAsString().split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(2).equals(role) && m.group(3).equals(name)) return m.group(1);
        }
        fail("快照里没有 " + role + " \"" + name + "\": " + snapshot.get("tree").getAsString());
        return "";
    }

    /** 树里某个「没有名字的角色」的引用（比如 role=combobox 的元素：Chrome 不从内容给它算名字） */
    private static String unnamedRef(JsonObject snapshot, String role) {
        for (String line : snapshot.get("tree").getAsString().split("\n"))
            if (line.matches("\\s*\\[e\\d+\\] " + role + "\\s*")) return line.replaceAll(".*\\[(e\\d+)\\].*", "$1");
        fail("快照里没有没有名字的 " + role + ": " + snapshot.get("tree").getAsString());
        return "";
    }

    /** 先取一份新快照，再按「角色 + 名字」的 ref 做动作（带上快照版本） */
    private ToolResult ax(String action, String role, String name, String... extra) {
        JsonObject snapshot = snapshot();
        JsonObject args = json("action", action, "ref", "@" + ref(snapshot, role, name), "expectedVersion", snapshot.get("snapshotVersion").getAsString());
        for (int i = 0; i < extra.length; i += 2) args.addProperty(extra[i], extra[i + 1]);
        return tool.execute(args);
    }

    private List<String> reports() { return fixtures.reports("form"); }

    /** 页面的回传要经过 Chrome 再回到夹具服务器：有上限地等到有 n 条 */
    private List<String> awaitReport(int n) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end && reports().size() < n) Thread.sleep(50);
        return reports();
    }

    private String pageValueOf(String selector) {
        ToolResult state = tool.execute(json("action", "status", "selector", selector));
        assertTrue(state.output, state.ok);
        return parse(state).getAsJsonObject("page").get("value").getAsString();
    }

    private String status() { return parse(tool.execute(json("action", "status"))).get("status").getAsString(); }

    // ===================== 下拉 =====================

    @Test public void aNativeSelectIsSetByTextValueOrIndexAndReadBack() throws Exception {
        ToolResult byText = ax("select_option", "combobox", "原生下拉", "value", "上海");
        assertTrue(byText.output, byText.ok);
        JsonObject out = parse(byText);
        assertEquals("native_select", out.get("kind").getAsString());
        JsonObject option = out.getAsJsonObject("option");
        assertEquals("上海", option.get("text").getAsString());
        assertEquals("sh", option.get("value").getAsString());
        assertEquals("第三个选项", 3, option.get("index").getAsInt());
        assertEquals("上海", out.get("display").getAsString());
        assertEquals("按文字匹配上的", "text", out.get("matchedBy").getAsString());
        ToolResult byValue = tool.execute(json("action", "select_option", "selector", "#native", "value", "bj"));
        assertTrue(byValue.output, byValue.ok);
        assertEquals("北京", parse(byValue).getAsJsonObject("option").get("text").getAsString());
        assertEquals("value", parse(byValue).get("matchedBy").getAsString());
        ToolResult byIndex = tool.execute(json("action", "select_option", "selector", "#native", "index", "1"));
        assertTrue(byIndex.output, byIndex.ok);
        assertEquals("", parse(byIndex).getAsJsonObject("option").get("value").getAsString());
        assertEquals("请选择", parse(byIndex).getAsJsonObject("option").get("text").getAsString());
        assertEquals("index", parse(byIndex).get("matchedBy").getAsString());
        assertEquals(java.util.Arrays.asList("change|native|sh", "change|native|bj", "change|native|"), awaitReport(3));
    }

    @Test public void aNativeSelectSaysWhichOptionsExistWhenTheWantedOneIsNotThere() throws Exception {
        ToolResult missing = tool.execute(json("action", "select_option", "selector", "#native", "value", "东京"));
        assertFalse(missing.output, missing.ok);
        assertTrue(missing.output, missing.output.contains("东京") && missing.output.contains("北京") && missing.output.contains("上海")
                && missing.output.contains("bj") && missing.output.contains("index"));
        assertTrue("没改成别的选项", "".equals(pageValueOf("#native")));
        ToolResult neither = tool.execute(json("action", "select_option", "selector", "#native"));
        assertFalse(neither.output, neither.ok);
        assertTrue(neither.output, neither.output.contains("value") && neither.output.contains("index"));
        ToolResult outOfRange = tool.execute(json("action", "select_option", "selector", "#native", "index", "9"));
        assertFalse(outOfRange.output, outOfRange.ok);
        assertTrue(outOfRange.output, outOfRange.output.contains("第 9 个"));
        assertTrue("什么都没点：页面没有回传", reports().isEmpty());
    }

    @Test public void aCustomDropdownIsOpenedPickedAndReadBackThroughItsRef() throws Exception {
        ToolResult picked = ax("select_option", "button", "请选择部门", "value", "人力资源部");
        assertTrue(picked.output, picked.ok);
        JsonObject out = parse(picked);
        assertEquals("custom", out.get("kind").getAsString());
        assertEquals("hr", out.getAsJsonObject("option").get("value").getAsString());
        assertEquals(2, out.getAsJsonObject("option").get("index").getAsInt());
        assertEquals("人力资源部", out.get("display").getAsString());
        assertFalse("选完下拉是收起的", out.get("expanded").getAsBoolean());
        assertEquals("展开和点选都是原生鼠标事件", "native", out.get("input").getAsString());
        assertEquals(java.util.Arrays.asList("dd|hr"), awaitReport(1));
        // 触发按钮上显示的就是选中的那一项：再选时名字已经变了
        ToolResult again = ax("select_option", "button", "人力资源部", "index", "3");
        assertTrue(again.output, again.ok);
        assertEquals("信息中心", parse(again).get("display").getAsString());
        assertEquals(java.util.Arrays.asList("dd|hr", "dd|it"), awaitReport(2));
    }

    @Test public void aCustomDropdownAlsoWorksThroughASelector() throws Exception {
        ToolResult byValue = tool.execute(json("action", "select_option", "selector", "#ddBtn", "value", "it"));
        assertTrue(byValue.output, byValue.ok);
        assertEquals("custom", parse(byValue).get("kind").getAsString());
        assertEquals("信息中心", parse(byValue).get("display").getAsString());
        assertEquals("value", parse(byValue).get("matchedBy").getAsString());
        ToolResult byIndex = tool.execute(json("action", "select_option", "selector", "#ddBtn", "index", "1"));
        assertTrue(byIndex.output, byIndex.ok);
        assertEquals("财务部", parse(byIndex).get("display").getAsString());
        assertEquals("fin", parse(byIndex).getAsJsonObject("option").get("value").getAsString());
        assertEquals(java.util.Arrays.asList("dd|it", "dd|fin"), awaitReport(2));
    }

    @Test public void aDropdownWithoutRolesIsRecognisedByTheItemsThatAppearAfterTheClick() throws Exception {
        // #dd2 什么 role 都没有：外壳的 class 带 dropdown，按自定义下拉处理；选项是展开之后才出现的 li
        ToolResult wrapper = tool.execute(json("action", "select_option", "selector", "#dd2", "value", "深圳"));
        assertTrue(wrapper.output, wrapper.ok);
        assertEquals("custom", parse(wrapper).get("kind").getAsString());
        assertEquals("sz", parse(wrapper).getAsJsonObject("option").get("value").getAsString());
        assertEquals("深圳", parse(wrapper).get("display").getAsString());
        // 触发元素自己一点语义都没有：模型明确说它是自定义下拉（custom=true）才按这个走
        ToolResult forced = tool.execute(json("action", "select_option", "selector", "#dd2Btn", "index", "1", "custom", "true"));
        assertTrue(forced.output, forced.ok);
        assertEquals("广州", parse(forced).get("display").getAsString());
        assertEquals(java.util.Arrays.asList("dd2|sz", "dd2|gz"), awaitReport(2));
    }

    @Test public void aDropdownThatNeverShowsOptionsIsReportedNotGuessed() throws Exception {
        ToolResult nothing = tool.execute(json("action", "select_option", "selector", "#dd3Btn", "value", "甲", "timeoutMs", "1200"));
        assertFalse(nothing.output, nothing.ok);
        assertTrue(nothing.output, nothing.output.contains("没有等到选项") && nothing.output.contains("没有点任何选项") && nothing.output.contains("ax_snapshot"));
        assertEquals("报错之后会话照常可用", "ready", status());
    }

    @Test public void somethingThatIsNotADropdownIsNotClicked() throws Exception {
        ToolResult plain = tool.execute(json("action", "select_option", "selector", "#text", "value", "甲"));
        assertFalse(plain.output, plain.ok);
        assertTrue(plain.output, plain.output.contains("不带下拉语义") && plain.output.contains("custom=true") && plain.output.contains("未执行"));
        assertEquals("ready", status());
        ToolResult viaRef = ax("select_option", "textbox", "文本", "value", "甲");
        assertFalse(viaRef.output, viaRef.ok);
        assertTrue(viaRef.output, viaRef.output.contains("不带下拉语义") && viaRef.output.contains("未执行"));
        assertEquals("ready", status());
    }

    @Test public void aDropdownThatIsAlreadyOpenIsNotClickedAgain() throws Exception {
        // 回车把下拉打开（aria-expanded=true）：这时再选，不能再点触发元素——点了反而是收起
        ToolResult opened = ax("press_key", "button", "请选择部门", "key", "Enter");
        assertTrue(opened.output, opened.ok);
        ToolResult picked = ax("select_option", "button", "请选择部门", "value", "财务部");
        assertTrue(picked.output, picked.ok);
        assertEquals("财务部", parse(picked).get("display").getAsString());
        assertEquals("fin", parse(picked).getAsJsonObject("option").get("value").getAsString());
        assertEquals(java.util.Arrays.asList("dd|fin"), awaitReport(1));
    }

    @Test public void aDisabledOptionIsListedButNeverClicked() throws Exception {
        ToolResult off = tool.execute(json("action", "select_option", "selector", "#ddBtn", "value", "off"));
        assertFalse(off.output, off.ok);
        assertTrue(off.output, off.output.contains("停用的选项") && off.output.contains("禁用的") && off.output.contains("没有点它"));
        assertTrue("没点它：页面没有回传", reports().isEmpty());
        ToolResult listed = tool.execute(json("action", "select_option", "selector", "#ddBtn", "value", "没有这项"));
        assertFalse(listed.output, listed.ok);
        assertTrue(listed.output, listed.output.contains("4. 停用的选项(off)(禁用)") && listed.output.contains("3. 信息中心(it)"));
        assertEquals("ready", status());
        ToolResult viaRef = ax("select_option", "button", "请选择部门", "value", "off");
        assertFalse(viaRef.output, viaRef.ok);
        assertTrue(viaRef.output, viaRef.output.contains("禁用的") && viaRef.output.contains("没有点它"));
        assertTrue("自始至终没点它：页面没有回传", reports().isEmpty());
        assertEquals("ready", status());
    }

    /** 页面上一直看得见的 role=option（菜单里的）不是哪个下拉的选项：找选项时要排除，序号也不能被它挤乱 */
    @Test public void anOptionThatIsAlwaysVisibleOutsideAnyDropdownIsNotTakenForOne() throws Exception {
        ToolResult picked = tool.execute(json("action", "select_option", "selector", "#ddBtn", "index", "2"));
        assertTrue(picked.output, picked.ok);
        assertEquals("人力资源部", parse(picked).get("display").getAsString());
        ToolResult wrapper = tool.execute(json("action", "select_option", "selector", "#dd2", "value", "gz"));
        assertTrue(wrapper.output, wrapper.ok);
        assertEquals("广州", parse(wrapper).get("display").getAsString());
        assertEquals(java.util.Arrays.asList("dd|hr", "dd2|gz"), awaitReport(2));
    }

    /** 展开自定义下拉后找「展开之后才出现的 li」：页面上一直看得见的普通列表（#navlist，排在它前面）不能算选项，index 也不能被它挤乱 */
    @Test public void aPlainListThatIsAlwaysVisibleIsNotTakenForDropdownItems() throws Exception {
        ToolResult picked = tool.execute(json("action", "select_option", "selector", "#dd2", "index", "1"));
        assertTrue(picked.output, picked.ok);
        assertEquals("广州", parse(picked).get("display").getAsString());
        assertEquals("gz", parse(picked).getAsJsonObject("option").get("value").getAsString());
        assertEquals(java.util.Arrays.asList("dd2|gz"), awaitReport(1));
    }

    /** 引用路径上同样：点了展开、等不到选项，就明确报错（说下一步该怎么做），会话照常可用。
     *  Chrome 的 AX 树里 role=combobox 的元素名字不从内容算（这个触发元素在快照里是没有名字的 combobox），按「没名字的那个角色」取引用 */
    @Test public void aDropdownThatNeverShowsOptionsIsAlsoReportedOnTheRefPath() throws Exception {
        JsonObject snapshot = snapshot();
        ToolResult nothing = tool.execute(json("action", "select_option", "ref", "@" + unnamedRef(snapshot, "combobox"),
                "expectedVersion", snapshot.get("snapshotVersion").getAsString(), "value", "甲", "timeoutMs", "1200"));
        assertFalse(nothing.output, nothing.ok);
        assertTrue(nothing.output, nothing.output.contains("没有等到选项") && nothing.output.contains("没有点任何选项") && nothing.output.contains("ax_snapshot"));
        assertEquals("报错之后会话照常可用", "ready", status());
    }

    /** 引用路径上没有下拉语义的元素：模型明确说了（custom=true）才按自定义下拉走——去点开、等选项；等不到照常报错，不暂停 */
    @Test public void aRefWithoutDropdownSemanticsIsOnlyOpenedWhenToldSo() throws Exception {
        ToolResult forced = ax("select_option", "textbox", "文本", "value", "甲", "custom", "true", "timeoutMs", "800");
        assertFalse(forced.output, forced.ok);
        assertTrue(forced.output, forced.output.contains("没有等到选项") && !forced.output.contains("不带下拉语义"));
        assertEquals("ready", status());
    }

    // ===================== 复选框 / 单选框 =====================

    @Test public void checkboxesAreCheckedAndUncheckedAndLeftAloneWhenAlreadyRight() throws Exception {
        ToolResult checked = ax("check", "checkbox", "复选框A");
        assertTrue(checked.output, checked.ok);
        JsonObject out = parse(checked);
        assertTrue(out.get("checked").getAsBoolean());
        assertTrue(out.get("changed").getAsBoolean());
        assertEquals("原生鼠标点出来的", "native", out.get("input").getAsString());
        assertEquals(java.util.Arrays.asList("change|cb1|true"), awaitReport(1));
        ToolResult again = ax("check", "checkbox", "复选框A");
        assertTrue(again.output, again.ok);
        JsonObject already = parse(again);
        assertEquals("已经勾着就不再点", "already_satisfied", already.get("status").getAsString());
        assertFalse(already.get("actionExecuted").getAsBoolean());
        assertTrue(already.get("checked").getAsBoolean());
        ToolResult unchecked = ax("uncheck", "checkbox", "复选框A");
        assertTrue(unchecked.output, unchecked.ok);
        assertFalse(parse(unchecked).get("checked").getAsBoolean());
        // 中间那次 check 没有点：回传里只有「勾上」「取消」两条
        assertEquals(java.util.Arrays.asList("change|cb1|true", "change|cb1|false"), awaitReport(2));
        ToolResult still = ax("uncheck", "checkbox", "复选框A");
        assertEquals("already_satisfied", parse(still).get("status").getAsString());
        ToolResult viaSelector = tool.execute(json("action", "check", "selector", "#cb2"));
        assertTrue(viaSelector.output, viaSelector.ok);
        assertEquals("already_satisfied", parse(viaSelector).get("status").getAsString());
        ToolResult off = tool.execute(json("action", "uncheck", "selector", "#cb2"));
        assertTrue(off.output, off.ok);
        assertFalse(parse(off).get("checked").getAsBoolean());
        assertEquals(java.util.Arrays.asList("change|cb1|true", "change|cb1|false", "change|cb2|false"), awaitReport(3));
    }

    @Test public void aRadioCanBePickedButNotUnpicked() throws Exception {
        ToolResult picked = ax("check", "radio", "单选A");
        assertTrue(picked.output, picked.ok);
        assertTrue(parse(picked).get("checked").getAsBoolean());
        assertEquals(java.util.Arrays.asList("change|r1|true"), awaitReport(1));
        ToolResult unpick = ax("uncheck", "radio", "单选A");
        assertFalse(unpick.output, unpick.ok);
        assertTrue(unpick.output, unpick.output.contains("单选框") && unpick.output.contains("未执行"));
        ToolResult bySelector = tool.execute(json("action", "uncheck", "selector", "#r1"));   // 选择器路径同样拒绝，不点
        assertFalse(bySelector.output, bySelector.ok);
        assertTrue(bySelector.output, bySelector.output.contains("单选框取消不了勾选") && bySelector.output.contains("未执行"));
        ToolResult still = ax("check", "radio", "单选A");
        assertEquals("单选框的勾还在，再 check 不点", "already_satisfied", parse(still).get("status").getAsString());
        assertEquals("ready", status());
    }

    @Test public void checkingSomethingThatIsNotAToggleIsRefused() throws Exception {
        ToolResult notABox = ax("check", "textbox", "文本");
        assertFalse(notABox.output, notABox.ok);
        assertTrue(notABox.output, notABox.output.contains("不是复选框") && notABox.output.contains("未执行"));
        ToolResult viaSelector = tool.execute(json("action", "uncheck", "selector", "#search"));
        assertFalse(viaSelector.output, viaSelector.ok);
        assertTrue(viaSelector.output, viaSelector.output.contains("不是复选框"));
        assertEquals("ready", status());
    }

    // ===================== 清空 / 按键 =====================

    @Test public void clearEmptiesAnInputATextareaAndEditableText() throws Exception {
        assertTrue(tool.execute(json("action", "type", "selector", "#text", "value", "abc")).ok);
        assertEquals("abc", pageValueOf("#text"));
        ToolResult cleared = tool.execute(json("action", "clear", "selector", "#text"));
        assertTrue(cleared.output, cleared.ok);
        assertEquals("", parse(cleared).get("value").getAsString());
        assertTrue(parse(cleared).get("cleared").getAsBoolean());
        assertEquals("", pageValueOf("#text"));
        ToolResult area = ax("clear", "textbox", "多行");
        assertTrue(area.output, area.ok);
        assertEquals("", parse(area).get("value").getAsString());
        assertEquals("原生输入清的", "native", parse(area).get("input").getAsString());
        ToolResult editable = tool.execute(json("action", "clear", "selector", "#ce"));
        assertTrue(editable.output, editable.ok);
        assertEquals("", parse(editable).get("value").getAsString());
        assertTrue(awaitReport(1).contains("change|area|"));
    }

    /** 页面自己会把值填回去的框：清完读回来还有值，不能报成清掉了 */
    @Test public void aFieldThePageRefillsIsReportedNotCleared() throws Exception {
        ToolResult viaSelector = tool.execute(json("action", "clear", "selector", "#stubborn"));
        assertFalse(viaSelector.output, viaSelector.ok);
        assertTrue(viaSelector.output, viaSelector.output.contains("清空之后值还是") && viaSelector.output.contains("改不掉") && viaSelector.output.contains("没有重试"));
        assertEquals("ready", status());
        ToolResult viaRef = ax("clear", "textbox", "改不掉");
        assertFalse(viaRef.output, viaRef.ok);
        assertTrue(viaRef.output, viaRef.output.contains("清空之后值还是") && viaRef.output.contains("改不掉"));
        assertEquals("ready", status());
    }

    /** role=button 的 div 没有 tabindex：看得见、点得着，但聚焦不了——按键不能就这么发出去 */
    @Test public void aKeyIsNotSentWhenTheTargetCannotBeFocused() throws Exception {
        ToolResult viaRef = ax("press_key", "button", "冻住的按钮", "key", "Enter");
        assertFalse(viaRef.output, viaRef.ok);
        assertTrue(viaRef.output, viaRef.output.contains("聚焦不到") && viaRef.output.contains("未执行"));
        ToolResult viaSelector = tool.execute(json("action", "press_key", "selector", "#frozen", "key", "Enter"));
        assertFalse(viaSelector.output, viaSelector.ok);
        assertTrue(viaSelector.output, viaSelector.output.contains("聚焦不到") && viaSelector.output.contains("未执行"));
        assertEquals("ready", status());
    }

    @Test public void pressKeySendsRealKeysToThePage() throws Exception {
        assertTrue(tool.execute(json("action", "type", "selector", "#search", "value", "abc")).ok);
        ToolResult entered = tool.execute(json("action", "press_key", "selector", "#search", "key", "Enter"));
        assertTrue(entered.output, entered.ok);
        JsonObject out = parse(entered);
        assertEquals("Enter", out.get("key").getAsString());
        assertEquals("native", out.get("input").getAsString());
        JsonObject target = out.getAsJsonObject("target");
        assertEquals("search", target.get("id").getAsString());
        assertEquals("abc", target.get("value").getAsString());
        assertTrue(awaitReport(1).contains("search|abc"));
        // 不带 selector / ref：按键发给当前聚焦的那个元素
        ToolResult tabbed = tool.execute(json("action", "press_key", "key", "Tab"));
        assertTrue(tabbed.output, tabbed.ok);
        JsonObject moved = parse(tabbed).getAsJsonObject("target");
        assertEquals("rte", moved.get("id").getAsString());
        assertTrue(moved.get("contentEditable").getAsBoolean());
        ToolResult shifted = tool.execute(json("action", "press_key", "selector", "#search", "key", "Tab", "modifiers", "shift"));
        assertTrue(shifted.output, shifted.ok);
        assertEquals("shift", parse(shifted).get("modifierNames").getAsString());
        assertEquals("Shift+Tab 退到上一个输入框", "text", parse(shifted).getAsJsonObject("target").get("id").getAsString());
    }

    @Test public void keysItDoesNotKnowAreRefusedBeforeAnythingIsSent() throws Exception {
        ToolResult modifier = tool.execute(json("action", "press_key", "selector", "#search", "key", "Shift"));
        assertFalse(modifier.output, modifier.ok);
        assertTrue(modifier.output, modifier.output.contains("不认识的按键"));
        ToolResult chinese = tool.execute(json("action", "press_key", "selector", "#search", "key", "确"));
        assertFalse(chinese.output, chinese.ok);
        assertTrue(chinese.output, chinese.output.contains("不认识的按键"));
        ToolResult unknownModifier = tool.execute(json("action", "press_key", "selector", "#search", "key", "Enter", "modifiers", "hyper"));
        assertFalse(unknownModifier.output, unknownModifier.ok);
        assertTrue(unknownModifier.output, unknownModifier.output.contains("不认识的修饰键"));
        assertEquals("ready", status());
    }

    @Test public void theKeyboardCanOpenACustomDropdown() throws Exception {
        ToolResult opened = ax("press_key", "button", "请选择部门", "key", "Enter");
        assertTrue(opened.output, opened.ok);
        assertEquals("请选择部门", parse(opened).getAsJsonObject("target").get("name").getAsString());
        assertTrue("回车之后选项出来了", snapshot().get("tree").getAsString().contains("财务部"));
    }

    @Test public void aConfirmRaisedByAPressedKeyIsHandledAndTheKeyActionIsClosedOut() throws Exception {
        assertTrue(tool.execute(json("action", "type", "selector", "#confirmSearch", "value", "x")).ok);
        ToolResult entered = tool.execute(json("action", "press_key", "selector", "#confirmSearch", "key", "Enter"));
        assertFalse(entered.output, entered.ok);
        JsonObject waiting = parse(entered);
        assertEquals("waiting_user", waiting.get("status").getAsString());
        assertEquals("confirm", waiting.getAsJsonObject("dialog").get("type").getAsString());
        assertEquals("selector_press_key", waiting.get("interruptedAction").getAsString());
        ToolResult accepted = tool.execute(json("action", "dialog_accept"));
        assertTrue(accepted.output, accepted.ok);
        JsonObject resumed = parse(accepted).getAsJsonObject("action");
        assertNotNull("处理弹窗的结果要带上被打断动作的收尾: " + accepted.output, resumed);
        assertEquals(accepted.output, "passed", resumed.get("status").getAsString());
        assertEquals("收尾的那一份记着是哪个动作（没有回执要核对，所以是直接通过）", "selector_press_key", resumed.get("action").getAsString());
        assertEquals("ready", status());
        ToolResult viaRef = ax("press_key", "textbox", "确认搜索", "key", "Enter");
        assertFalse(viaRef.output, viaRef.ok);
        assertNotNull(viaRef.output, parse(viaRef).get("interruptedAction"));
        assertEquals("ax_press_key", parse(viaRef).get("interruptedAction").getAsString());
        ToolResult dismissed = tool.execute(json("action", "dialog_dismiss"));
        assertTrue(dismissed.output, dismissed.ok);
        assertEquals("passed", parse(dismissed).getAsJsonObject("action").get("status").getAsString());
        assertEquals("ready", status());
        assertEquals(java.util.Arrays.asList("confirm|accepted|x", "confirm|dismissed|x"), awaitReport(2));
    }

    // ===================== type：contenteditable / 日期 =====================

    @Test public void typingIntoEditableTextReplacesTheWholeTextAndReadsItBack() throws Exception {
        ToolResult typed = tool.execute(json("action", "type", "selector", "#ce", "value", "新文字"));
        assertTrue(typed.output, typed.ok);
        JsonObject out = parse(typed);
        assertEquals("新文字", out.get("value").getAsString());
        assertEquals("内容真的换掉了", "新文字", pageValueOf("#ce"));
        assertEquals(java.util.Arrays.asList("input|ce|新文字"), awaitReport(1));
        ToolResult rich = ax("type", "textbox", "富文本", "value", "新正文");
        assertTrue(rich.output, rich.ok);
        JsonObject node = parse(rich).getAsJsonObject("executedNode");
        assertEquals("新正文", node.get("value").getAsString());
        assertEquals("native", node.get("input").getAsString());
        assertEquals("新正文", pageValueOf("#rte"));
        assertEquals(java.util.Arrays.asList("input|ce|新文字", "input|rte|新正文"), awaitReport(2));
    }

    @Test public void dateInputsTakeYmdOnlyAndSaySoOtherwise() throws Exception {
        ToolResult typed = tool.execute(json("action", "type", "selector", "#date", "value", "2026-12-15"));
        assertTrue(typed.output, typed.ok);
        assertEquals("2026-12-15", parse(typed).get("value").getAsString());
        ToolResult slash = tool.execute(json("action", "type", "selector", "#date", "value", "2026/12/15"));
        assertFalse(slash.output, slash.ok);
        assertTrue(slash.output, slash.output.contains("yyyy-mm-dd") && slash.output.contains("未执行"));
        assertEquals("格式不对的值没有把原来的清掉", "2026-12-15", pageValueOf("#date"));
        ToolResult dateTime = tool.execute(json("action", "type", "selector", "#dtl", "value", "2026-12-15T09:30"));
        assertTrue(dateTime.output, dateTime.ok);
        assertEquals("2026-12-15T09:30", parse(dateTime).get("value").getAsString());
        ToolResult badDateTime = tool.execute(json("action", "type", "selector", "#dtl", "value", "2026-12-15"));
        assertFalse(badDateTime.output, badDateTime.ok);
        assertTrue(badDateTime.output, badDateTime.output.contains("yyyy-mm-ddThh:mm") && badDateTime.output.contains("未执行"));
        ToolResult viaRef = ax("type", "Date", "日期", "value", "2027/01/02");
        assertFalse(viaRef.output, viaRef.ok);
        assertTrue("ref 路径同样先校验格式: " + viaRef.output, viaRef.output.contains("yyyy-mm-dd") && viaRef.output.contains("未执行"));
        assertEquals("2026-12-15", pageValueOf("#date"));
        List<String> reports = awaitReport(2);
        assertTrue(reports.toString(), reports.contains("change|date|2026-12-15") && reports.contains("change|dtl|2026-12-15T09:30"));
        assertEquals("ready", status());
    }

    @Test public void aDateCanBeTypedThroughTheRefOfItsYearFieldOrOfTheBoxItself() throws Exception {
        ToolResult viaField = ax("type", "spinbutton", "年 年", "value", "2027-01-02");
        assertTrue(viaField.output, viaField.ok);
        assertEquals("2027-01-02", parse(viaField).getAsJsonObject("executedNode").get("value").getAsString());
        assertEquals("2027-01-02", pageValueOf("#date"));
        ToolResult viaBox = ax("type", "Date", "日期", "value", "2028-03-04");
        assertTrue(viaBox.output, viaBox.ok);
        assertEquals("2028-03-04", parse(viaBox).getAsJsonObject("executedNode").get("value").getAsString());
        assertEquals("2028-03-04", pageValueOf("#date"));
    }

    // ===================== 版本 / 失败之后的状态 / 密码 =====================

    @Test public void formActionsOnARefNeedTheCurrentSnapshotVersion() throws Exception {
        JsonObject snapshot = snapshot();
        String box = "@" + ref(snapshot, "checkbox", "复选框A");
        ToolResult none = tool.execute(json("action", "check", "ref", box));
        assertFalse(none.output, none.ok);
        assertTrue(none.output, none.output.contains("expectedVersion") && none.output.contains("未执行"));
        snapshot();                                   // 再取一份：上一份的版本就旧了
        ToolResult stale = tool.execute(json("action", "check", "ref", box, "expectedVersion", snapshot.get("snapshotVersion").getAsString()));
        assertFalse(stale.output, stale.ok);
        assertTrue(stale.output, stale.output.contains("stale_ax_snapshot"));
        assertTrue("两次都没有点：页面没有回传", reports().isEmpty());
    }

    @Test public void aRefusedFormActionLeavesTheSessionReady() throws Exception {
        assertFalse(tool.execute(json("action", "select_option", "selector", "#native", "value", "东京")).ok);
        assertEquals("ready", status());
        assertFalse(tool.execute(json("action", "type", "selector", "#date", "value", "x")).ok);
        assertEquals("ready", status());
    }

    @Test public void passwordValuesAreNeverReadBack() {
        // 页面上有可见的密码框时，既有的登录检测会挡下所有页面动作（既有行为，BR5 没改）；这里核对的是探测输出不带明文
        assertTrue(new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/password.html"))).ok);
        ToolResult state = tool.execute(json("action", "status", "selector", "#pw"));
        assertTrue(state.output, state.ok);
        assertFalse(state.output, state.output.contains("secret-password-123"));
        assertEquals("***", parse(state).getAsJsonObject("page").get("value").getAsString());
        ToolResult typed = tool.execute(json("action", "type", "selector", "#pw", "value", "new-secret-456"));
        assertFalse("密码框上做不了页面动作（登录检测）", typed.ok);
        assertFalse(typed.output, typed.output.contains("secret"));
        assertFalse(tool.execute(json("action", "ax_snapshot")).output.contains("secret-password-123"));
    }

    /** 快照里日期框自己也有一个引用（Chrome 报的角色是 Date），三个数字框照样在 */
    @Test public void theDateBoxItselfHasARef() {
        String tree = snapshot().get("tree").getAsString();
        assertTrue(tree, tree.contains("Date \"日期\"") && tree.contains("spinbutton \"年 年\""));
    }
}
