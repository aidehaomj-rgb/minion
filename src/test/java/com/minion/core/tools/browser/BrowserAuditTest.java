package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 浏览器动作审计（内网浏览器方案 BR8）：一次动作一行 JSON，只记必要的摘要——输入的文字、执行的脚本、回执文字只记长度，
 * 选择器只记形状（引号里的内容不记），地址里敏感的参数值打码。写不进去不抛，也不冒充记上了。不要 Chrome。
 */
public class BrowserAuditTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private BrowserAudit audit() { return new BrowserAudit(tmp.getRoot().toPath().resolve("browser").resolve("audit.jsonl")); }

    private static JsonObject json(String text) { return new JsonParser().parseString(text).getAsJsonObject(); }

    private List<String> lines() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("browser").resolve("audit.jsonl");
        return Files.isRegularFile(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : java.util.Collections.<String>emptyList();
    }

    private static JsonObject last(List<String> lines) throws Exception {
        assertFalse("审计文件里没有记录", lines.isEmpty());
        String line = lines.get(lines.size() - 1);
        assertTrue("一行一条 JSON: " + line, line.startsWith("{") && line.endsWith("}"));
        return new JsonParser().parseString(line).getAsJsonObject();
    }

    @Test public void nothingIsWrittenUntilSomethingHappens() throws Exception {
        Path file = audit().file();
        assertFalse("构造的时候不建目录、不建文件", Files.exists(file));
        assertTrue(audit().tail(10).isEmpty());
    }

    @Test public void eachActionIsOneJsonLineWithTimeSessionOriginAndSummary() throws Exception {
        BrowserAudit a = audit();
        assertTrue(a.record("sess-1", "http://oa.corp/flow/list?id=7", "BrowserAction",
                json("{\"action\":\"click\",\"ref\":\"@e12\",\"expectedVersion\":\"v-123456789\"}"), true));
        assertTrue(a.record("sess-1", "", "Browser", json("{\"action\":\"status\"}"), false));
        List<String> lines = lines();
        assertEquals(2, lines.size());
        JsonObject first = new JsonParser().parseString(lines.get(0)).getAsJsonObject();
        assertTrue(first.get("time").getAsString(), first.get("time").getAsString().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}[+-]\\d{2}:\\d{2}"));
        assertEquals("sess-1", first.get("session").getAsString());
        assertEquals("http://oa.corp", first.get("origin").getAsString());
        assertEquals("BrowserAction", first.get("tool").getAsString());
        assertEquals("click", first.get("action").getAsString());
        assertTrue(first.get("ok").getAsBoolean());
        JsonObject args = first.getAsJsonObject("args");
        assertEquals("click", args.get("action").getAsString());
        assertEquals("@e12", args.get("ref").getAsString());
        assertEquals("<len:11>", args.get("expectedVersion").getAsString());
        JsonObject second = new JsonParser().parseString(lines.get(1)).getAsJsonObject();
        assertFalse(second.get("ok").getAsBoolean());
        assertEquals("status", second.get("action").getAsString());
        assertEquals("", second.get("origin").getAsString());   // 不带地址的那次没有源
    }

    @Test public void typedTextScriptsAndReceiptsOnlyLeaveTheirLength() throws Exception {
        audit().record("s", "http://oa.corp/", "BrowserAction", json("{\"action\":\"type\",\"selector\":\"#pw\",\"value\":\"hunter2!\","
                + "\"receiptSelector\":\"#msg\",\"receiptText\":\"保存成功\"}"), true);
        JsonObject args = last(lines()).getAsJsonObject("args");
        assertEquals("<len:8>", args.get("value").getAsString());
        assertEquals("<len:4>", args.get("receiptText").getAsString());
        assertEquals("#pw", args.get("selector").getAsString());
        audit().record("s", "http://oa.corp/", "BrowserEval", json("{\"expression\":\"document.querySelector('#x').value='张三'\",\"awaitPage\":true}"), true);
        JsonObject eval = last(lines()).getAsJsonObject("args");
        assertEquals("<len:39>", eval.get("expression").getAsString());
        assertTrue(eval.get("awaitPage").getAsBoolean());
        audit().record("s", "http://oa.corp/", "BrowserAction", json("{\"action\":\"resume\",\"resumeToken\":\"abcdef\",\"value\":\"请核对\"}"), true);
        JsonObject resume = last(lines()).getAsJsonObject("args");
        assertEquals("<len:6>", resume.get("resumeToken").getAsString());
        assertEquals("<len:3>", resume.get("value").getAsString());
        String file = new String(Files.readAllBytes(audit().file()), StandardCharsets.UTF_8);
        assertFalse("正文一个字都不落盘", file.contains("hunter2") || file.contains("张三") || file.contains("保存成功") || file.contains("abcdef"));
    }

    @Test public void selectorsKeepTheirShapeButNotQuotedContent() throws Exception {
        audit().record("s", "http://oa.corp/", "BrowserAction", json("{\"action\":\"click\",\"selector\":\"input[value=\\\"张三\\\"][data-x='a b']\","
                + "\"frameSelector\":\"iframe#main\",\"nextSelector\":\"tr:nth-child(2) > a\"}"), true);
        JsonObject args = last(lines()).getAsJsonObject("args");
        assertEquals("input[value=…][data-x=…]", args.get("selector").getAsString());
        assertEquals("iframe#main", args.get("frameSelector").getAsString());
        assertEquals("tr:nth-child(2) > a", args.get("nextSelector").getAsString());
        audit().record("s", "http://oa.corp/", "BrowserAction", json("{\"action\":\"click\",\"selector\":\"" + repeat("a.b ", 60) + "\"}"), true);
        assertTrue("太长的截断", last(lines()).getAsJsonObject("args").get("selector").getAsString().length() <= 101);
    }

    @Test public void urlsKeepOrdinaryParametersButMaskSensitiveOnesAndTheFragment() {
        assertEquals("http://oa.corp/flow/list?id=7&name=%E5%BC%A0%E4%B8%89",
                BrowserAudit.maskUrl("http://oa.corp/flow/list?id=7&name=%E5%BC%A0%E4%B8%89"));
        assertEquals("http://oa.corp/login?ticket=***&service=http%3A%2F%2Foa.corp%2F&password=***",
                BrowserAudit.maskUrl("http://oa.corp/login?ticket=ST-123456&service=http%3A%2F%2Foa.corp%2F&password=hunter2"));
        assertEquals("http://oa.corp/oauth#***", BrowserAudit.maskUrl("http://oa.corp/oauth#access_token=abc.def&x=1"));
        assertEquals("https://sso.corp:8443/cas?sessionid=***&locale=zh_CN", BrowserAudit.maskUrl("https://sso.corp:8443/cas?sessionid=AAAA&locale=zh_CN"));
        assertEquals("<len:12>", BrowserAudit.maskUrl("not a url at"));
        assertEquals("<len:0>", BrowserAudit.maskUrl(""));
        String longValue = BrowserAudit.maskUrl("http://oa.corp/x?q=" + repeat("v", 400));
        assertTrue(longValue, longValue.length() <= 200);
    }

    @Test public void openingAnAddressRecordsTheMaskedAddressNotJustItsLength() throws Exception {
        audit().record("s", "http://oa.corp/", "Browser", json("{\"action\":\"open\",\"url\":\"http://oa.corp/flow?id=9&token=abc\"}"), true);
        JsonObject args = last(lines()).getAsJsonObject("args");
        assertEquals("http://oa.corp/flow?id=9&token=***", args.get("url").getAsString());
        audit().record("s", "http://oa.corp/", "BrowserAction", json("{\"action\":\"new_tab\",\"value\":\"http://oa.corp/report?sign=x\",\"switch\":true}"), true);
        JsonObject tab = last(lines()).getAsJsonObject("args");
        assertEquals("http://oa.corp/report?sign=***", tab.get("value").getAsString());
        assertTrue(tab.get("switch").getAsBoolean());
    }

    @Test public void pathsBooleansAndNumbersAreKeptAndUnknownKeysGetLengths() throws Exception {
        audit().record("s", "", "BrowserAction", json("{\"action\":\"download_setup\",\"path\":\"exports/今天\",\"timeoutMs\":15000,"
                + "\"whatever\":\"some text\",\"nested\":{\"a\":1}}"), true);
        JsonObject args = last(lines()).getAsJsonObject("args");
        assertEquals("exports/今天", args.get("path").getAsString());
        assertEquals(15000, args.get("timeoutMs").getAsInt());
        assertEquals("<len:9>", args.get("whatever").getAsString());
        assertEquals("<complex>", args.get("nested").getAsString());
        assertEquals("{}", BrowserAudit.summary(null).toString());
        assertEquals("{}", BrowserAudit.summary(new JsonObject()).toString());
    }

    @Test public void tailReturnsTheLastLinesAtMostOneHundred() throws Exception {
        BrowserAudit a = audit();
        for (int i = 0; i < 130; i++)
            a.record("s", "", "Browser", json("{\"action\":\"open\",\"url\":\"http://oa.corp/p" + i + "\"}"), true);
        List<String> all = a.tail(1000);
        assertEquals(100, all.size());
        assertTrue(all.get(0), all.get(0).contains("/p30\""));
        assertTrue(all.get(99), all.get(99).contains("/p129\""));
        assertEquals(3, a.tail(3).size());
        assertEquals(130, lines().size());
    }

    @Test public void theFileIsRotatedWhenItGrowsPastTwoMegabytes() throws Exception {
        BrowserAudit a = audit();
        // 之前的记录已经超过 2 MB（直接铺一份，省得真写几千条）
        byte[] old = new byte[(int) BrowserAudit.ROTATE_BYTES + 10];
        java.util.Arrays.fill(old, (byte) 'x');
        Files.createDirectories(a.file().getParent());
        Files.write(a.file(), old);
        assertTrue(a.record("s", "", "Browser", json("{\"action\":\"status\"}"), true));
        Path rotated = a.file().resolveSibling("audit.jsonl.1");
        assertTrue("超过 2 MB 之后上一份改名留下", Files.isRegularFile(rotated));
        assertEquals(old.length, Files.size(rotated));
        assertEquals("新文件里只有这一次的记录", 1, lines().size());
        assertEquals(1, a.tail(10).size());
    }

    @Test public void aFailedWriteIsReportedNotSwallowed() throws Exception {
        Path dir = tmp.newFolder("not-a-file").toPath();
        BrowserAudit a = new BrowserAudit(dir);
        assertFalse(a.record("s", "", "Browser", json("{\"action\":\"status\"}"), true));
        assertTrue(a.tail(5).isEmpty());
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }
}
