package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 按选择器 type 的 mode=append / submit=true（2026-12-20 对标优化）。会话是模拟页面：认得发过来的 type 脚本，
 * 按脚本里的字面量改自己的值；回车只记次数。不冒充真实 Chrome。
 */
public class BrowserTypeModeTest {
    private static final Pattern REPLACED_WITH = Pattern.compile("pd\\.set\\.call\\(e,(\"(?:[^\"\\\\]|\\\\.)*\")\\)");
    private static final Pattern APPENDED_WITH = Pattern.compile("e\\.value\\)\\+(\"(?:[^\"\\\\]|\\\\.)*\")");

    private static class PageSession extends BrowserSession {
        String value = "旧内容", typeScript = "", inputType = "text";
        int enters;
        PageSession() { super(null, new CdpClient(100, 100)); }

        @Override synchronized String inspect(String expression) throws IOException {
            if (expression.contains("e.focus();")) {
                typeScript = expression;
                Matcher appended = APPENDED_WITH.matcher(expression), replaced = REPLACED_WITH.matcher(expression);
                if (appended.find()) value += literal(appended.group(1));
                else if (replaced.find()) value = literal(replaced.group(1));
                return "{executed:true}";
            }
            JsonObject o = new JsonObject();
            o.addProperty("pageVersion", "v1");
            o.addProperty("visible", true);
            o.addProperty("interactive", true);
            o.addProperty("matches", 1);
            o.addProperty("disabled", false);
            o.addProperty("authRequired", false);
            o.addProperty("text", "关键字");
            o.addProperty("url", "http://127.0.0.1/search");
            o.addProperty("value", value);
            o.addProperty("inputType", inputType);
            return o.toString();
        }

        @Override void pressEnterOnCurrentTab() { enters++; }

        private static String literal(String quoted) { return new JsonParser().parse(quoted).getAsString(); }
    }

    private static JsonObject call(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject typing(String mode, String submit) {
        JsonObject o = call("action", "type", "selector", "#kw", "value", "合同", "expectedVersion", "v1", "timeoutMs", "100");
        if (mode != null) o.addProperty("mode", mode);
        if (submit != null) o.addProperty("submit", submit);
        return o;
    }

    private static JsonObject receipt(ToolResult result) { return JsonParser.parseString(result.output).getAsJsonObject(); }

    @Test public void typeStillReplacesTheWholeValueByDefaultAndPressesNoKey() {
        PageSession page = new PageSession();
        ToolResult out = new BrowserActionTool(page).execute(typing(null, null));
        assertTrue(out.output, out.ok);
        assertEquals("合同", page.value);
        assertEquals("replace", receipt(out).get("mode").getAsString());
        assertFalse(receipt(out).get("submitted").getAsBoolean());
        assertEquals("mode=replace 不变：整段换掉", 0, page.enters);
    }

    @Test public void appendKeepsWhatIsAlreadyInTheField() {
        PageSession page = new PageSession();
        page.value = "合同";
        JsonObject args = typing("append", null);
        args.addProperty("value", " 2026");
        ToolResult out = new BrowserActionTool(page).execute(args);
        assertTrue(out.output, out.ok);
        assertEquals("合同 2026", page.value);
        assertEquals("append", receipt(out).get("mode").getAsString());
        assertEquals("接在后面，不按回车", 0, page.enters);
        assertTrue(page.typeScript, page.typeScript.contains("String(e.value==null?'':e.value)+"));
    }

    @Test public void submitPressesEnterOnceAfterTheTextIsIn() {
        PageSession page = new PageSession();
        ToolResult out = new BrowserActionTool(page).execute(typing(null, "true"));
        assertTrue(out.output, out.ok);
        assertEquals("先输入、后回车", "合同", page.value);
        assertEquals(1, page.enters);
        assertTrue(receipt(out).get("submitted").getAsBoolean());
    }

    @Test public void submitFalseBehavesLikeNotAskingForIt() {
        PageSession page = new PageSession();
        ToolResult out = new BrowserActionTool(page).execute(typing("append", "false"));
        assertTrue(out.output, out.ok);
        assertFalse(receipt(out).get("submitted").getAsBoolean());
        assertEquals(0, page.enters);
    }

    @Test public void anUnknownModeIsRejectedBeforeTheFieldIsTouched() {
        PageSession page = new PageSession();
        ToolResult out = new BrowserActionTool(page).execute(typing("prepend", null));
        assertFalse(out.output, out.ok);
        assertTrue(out.output, out.output.contains("mode 只能是 replace"));
        assertEquals("旧内容", page.value);
        assertEquals("", page.typeScript);
        assertEquals(0, page.enters);
    }

    @Test public void aDateFieldCanOnlyBeReplaced() {
        PageSession page = new PageSession();
        page.inputType = "date";
        page.value = "2026-12-01";
        ToolResult out = new BrowserActionTool(page).execute(typing("append", null));
        assertFalse(out.output, out.ok);
        assertTrue(out.output, out.output.contains("只能整段替换"));
        assertEquals("2026-12-01", page.value);
        assertEquals("", page.typeScript);
    }
}
