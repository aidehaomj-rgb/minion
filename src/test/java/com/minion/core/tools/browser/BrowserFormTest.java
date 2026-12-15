package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** {@link BrowserForm}：选项匹配、日期格式校验、页面函数的步骤（内网浏览器方案 BR5）。纯函数，不碰浏览器 */
public class BrowserFormTest {
    private static BrowserForm.Option option(int index, String text, String value) {
        BrowserForm.Option o = new BrowserForm.Option();
        o.index = index;
        o.text = text;
        o.value = value;
        return o;
    }

    private static List<BrowserForm.Option> cities() {
        List<BrowserForm.Option> out = new ArrayList<BrowserForm.Option>();
        out.add(option(1, "请选择", ""));
        out.add(option(2, "北京", "bj"));
        out.add(option(3, "上海", "sh"));
        return out;
    }

    private static IOException failure(List<BrowserForm.Option> options, String value, int index) {
        try { BrowserForm.pick(options, value, index); return null; }
        catch (IOException e) { return e; }
    }

    @Test public void optionsAreMatchedByValueFirstThenTextThenCaseInsensitively() throws Exception {
        List<BrowserForm.Option> options = cities();
        assertEquals(1, BrowserForm.pick(options, "bj", 0).at);
        assertEquals("value", BrowserForm.pick(options, "bj", 0).by);
        assertEquals(2, BrowserForm.pick(options, "上海", 0).at);
        assertEquals("text", BrowserForm.pick(options, "上海", 0).by);
        assertEquals("值不分大小写", 2, BrowserForm.pick(options, "SH", 0).at);
        assertEquals("value", BrowserForm.pick(options, "SH", 0).by);
        assertEquals("两头的空白不算", 2, BrowserForm.pick(options, "  上海 ", 0).at);
        assertEquals("文字不分大小写", 0, BrowserForm.pick(Arrays.asList(option(1, "Beijing", "bj")), "beijing", 0).at);
        assertEquals("text", BrowserForm.pick(Arrays.asList(option(1, "Beijing", "bj")), "BEIJING", 0).by);
        assertEquals("序号优先于值", 0, BrowserForm.pick(options, "sh", 1).at);
        assertEquals("index", BrowserForm.pick(options, "sh", 1).by);
        assertEquals("值和文字一样时算按值匹配上的", "value", BrowserForm.pick(Arrays.asList(option(1, "甲", "甲")), "甲", 0).by);
        // 「值的精确匹配」要排在「文字不分大小写」前面：否则会先被 SH 这一项的文字抢走
        List<BrowserForm.Option> tricky = Arrays.asList(option(1, "SH", "x"), option(2, "别的", "sh"));
        assertEquals("值的精确匹配优先", 1, BrowserForm.pick(tricky, "sh", 0).at);
        assertEquals("value", BrowserForm.pick(tricky, "sh", 0).by);
        assertEquals("文字的精确匹配排在值不分大小写的前面", 0, BrowserForm.pick(Arrays.asList(option(1, "SH", "a"), option(2, "乙", "Sh")), "SH", 0).at);
        assertEquals("text", BrowserForm.pick(Arrays.asList(option(1, "SH", "a"), option(2, "乙", "Sh")), "SH", 0).by);
    }

    @Test public void aMissingOptionIsReportedWithTheOnesThatExist() {
        IOException missing = failure(cities(), "东京", 0);
        assertNotNull(missing);
        assertTrue(missing.getMessage(), missing.getMessage().contains("东京") && missing.getMessage().contains("1. 请选择")
                && missing.getMessage().contains("2. 北京(bj)") && missing.getMessage().contains("3. 上海(sh)")
                && missing.getMessage().contains("index") && missing.getMessage().contains("未执行"));
        IOException outOfRange = failure(cities(), "", 9);
        assertNotNull(outOfRange);
        assertTrue(outOfRange.getMessage(), outOfRange.getMessage().contains("没有第 9 个选项") && outOfRange.getMessage().contains("一共 3 个"));
        IOException neither = failure(cities(), "  ", 0);
        assertNotNull(neither);
        assertTrue(neither.getMessage(), neither.getMessage().contains("需要 value") && neither.getMessage().contains("index"));
        IOException none = failure(new ArrayList<BrowserForm.Option>(), "", 1);
        assertNotNull(none);
        assertTrue(none.getMessage(), none.getMessage().contains("一共 0 个"));
    }

    @Test public void theOptionListIsReadFromWhatThePageReports() throws Exception {
        JsonObject listing = new JsonParser().parseString("{\"executed\":true,\"options\":["
                + "{\"index\":2,\"text\":\"财务部\",\"value\":\"fin\",\"disabled\":false,\"hit\":true,\"rect\":{\"x\":1.5,\"y\":2,\"width\":100,\"height\":20}},"
                + "{\"index\":3,\"text\":\"信息中心\",\"value\":\"it\",\"disabled\":true,\"hit\":false,\"rect\":null}]}").getAsJsonObject();
        List<BrowserForm.Option> options = BrowserForm.options(listing);
        assertEquals(2, options.size());
        assertEquals(2, options.get(0).index);
        assertEquals("fin", options.get(0).value);
        assertEquals("财务部", options.get(0).text);
        assertTrue(options.get(0).hit);
        assertFalse(options.get(0).disabled);
        assertEquals(1.5, options.get(0).x, 0.0001);
        assertEquals(2, options.get(0).y, 0.0001);
        assertEquals(100, options.get(0).width, 0.0001);
        assertEquals(20, options.get(0).height, 0.0001);
        assertEquals(3, options.get(1).index);
        assertTrue(options.get(1).disabled);
        assertFalse(options.get(1).hit);
        assertEquals(0, options.get(1).width, 0.0001);
        assertTrue(BrowserForm.options(null).isEmpty());
        assertTrue(BrowserForm.options(new JsonObject()).isEmpty());
    }

    @Test public void describingOptionsClipsTheListAndMarksDisabledOnes() {
        assertEquals("1. 请选择  2. 北京(bj)  3. 上海(sh)", BrowserForm.describe(cities()));
        BrowserForm.Option off = option(1, "灰的", "x");
        off.disabled = true;
        assertEquals("1. 灰的(x)(禁用)", BrowserForm.describe(Arrays.asList(off)));
        BrowserForm.Option plainOff = option(4, "禁用的", "");
        plainOff.disabled = true;
        assertEquals("4. 禁用的(禁用)", BrowserForm.describe(Arrays.asList(plainOff)));
        assertEquals("1. (空)", BrowserForm.describe(Arrays.asList(option(1, "", ""))));
        List<BrowserForm.Option> many = new ArrayList<BrowserForm.Option>();
        for (int i = 1; i <= 40; i++) many.add(option(i, "项" + i, "v" + i));
        String described = BrowserForm.describe(many);
        assertTrue(described, described.contains("30. 项30(v30)") && !described.contains("31. 项31") && described.contains("…共 40 个"));
    }

    @Test public void dateFormatsAreCheckedPerInputType() {
        assertTrue(BrowserForm.isDateType("date"));
        assertTrue(BrowserForm.isDateType("datetime-local"));
        assertTrue(BrowserForm.isDateType("time"));
        assertFalse(BrowserForm.isDateType("text"));
        checkOk("date", "2026-12-15");
        checkOk("date", " 2026-12-15 ");
        checkOk("datetime-local", "2026-12-15T09:30");
        checkOk("datetime-local", "2026-12-15T09:30:15");
        checkOk("month", "2026-12");
        checkOk("week", "2026-W01");
        checkOk("time", "09:30");
        checkOk("time", "09:30:15");
        checkRefused("date", "2026/12/15", BrowserForm.YMD);
        checkRefused("date", "2026年12月15日", BrowserForm.YMD);
        checkRefused("date", "", BrowserForm.YMD);
        checkRefused("datetime-local", "2026-12-15", BrowserForm.YMD_HM);
        checkRefused("time", "9:30", "hh:mm");
        checkRefused("month", "2026-12-15", "yyyy-mm");
        checkRefused("week", "2026-01", "yyyy-Www");
    }

    private static void checkOk(String type, String value) {
        try { BrowserForm.checkDate(type, value); }
        catch (IOException e) { fail(type + " 应该接受 " + value + ": " + e.getMessage()); }
    }

    private static void checkRefused(String type, String value, String format) {
        try { BrowserForm.checkDate(type, value); fail(type + " 不该接受 " + value); }
        catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(format) && e.getMessage().contains("未执行")
                    && e.getMessage().contains("type=" + type) && e.getMessage().contains("「" + value + "」"));
        }
    }

    @Test public void thePageFunctionHasEveryStepTheJavaSideAsksFor() {
        for (String what : new String[]{"kind", "tag", "options", "clickAt", "element", "face", "toggle", "focus", "active",
                "nativeOptions", "nativeSet", "clear", "typeFinish"})
            assertTrue("页面函数缺 " + what + " 这一步", BrowserForm.FN.contains("what==='" + what + "'"));
        assertTrue(BrowserForm.FN.startsWith("function(e,what,a,b){"));
        assertTrue(BrowserForm.onNode().contains("(this,what,a,b)"));
        assertTrue(BrowserForm.elementAt().contains("(this,'element',at,nonce)"));
        String script = BrowserForm.script("", "#dd", false, "kind", "", "");
        assertTrue(script, script.startsWith("(function(){") && script.endsWith("})()"));
        assertTrue(script, script.contains(")(e,\"kind\",\"\",\"\");"));
        assertTrue("带记号的那一步把记号传进去", BrowserForm.script("", "#x", true, "tag", "", "abc").contains(")(e,\"tag\",\"\",\"abc\");"));
        assertTrue("参数按 JSON 字符串字面量传，页面里的引号折不开脚本", BrowserForm.script("", "#x", true, "clickAt", "1", "a\"b").contains(")(e,\"clickAt\",\"1\",\"a\\\"b\");"));
        assertTrue("密码框的值只回星号", BrowserForm.FN.contains("password") && BrowserForm.FN.contains("'***'"));
    }
}
