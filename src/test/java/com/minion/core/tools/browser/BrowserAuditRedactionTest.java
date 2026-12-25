package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 审计里的地址脱敏（浏览器对标 P1-4）：tools.json 的 browser.auditUrlRedact 开着（默认）时，审计行里的地址先过一遍
 * {@link BrowserUrlRedactor} 再按 2.4.40 的口径打码——编码过的敏感参数名（{@code %73essionid}）也认得出；关掉只剩 2.4.40 的打码口径。
 * 工具都经 {@link BrowserAudit#note} 进审计，按配置现看；BrowserDebug 的 network / console / page 输出同一个口径。不要 Chrome。
 */
public class BrowserAuditRedactionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path file(String name) { return tmp.getRoot().toPath().resolve(name); }

    private static JsonObject json(String text) { return new JsonParser().parseString(text).getAsJsonObject(); }

    private static JsonObject lastLine(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertFalse("审计文件里没有记录", lines.isEmpty());
        return new JsonParser().parseString(lines.get(lines.size() - 1)).getAsJsonObject();
    }

    private static String content(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    @Test public void withRedactionOnEncodedSensitiveNamesAreCaughtAndOrdinaryNamesStillGetTheOldMask() throws Exception {
        Path file = file("audit-on.jsonl");
        BrowserAudit audit = new BrowserAudit(file, true);
        assertTrue(audit.record("s", "http://oa.corp/cas?%73essionid=AAAA&locale=zh_CN", "Browser",
                json("{\"action\":\"open\",\"url\":\"http://oa.corp/login?ticket=ST-123456&service=http%3A%2F%2Foa.corp%2F&password=hunter2\"}"), true));
        assertTrue("默认构造也是开着", new BrowserAudit(file).record("s", "http://sso.corp:8443/cas?%73essionid=AAAA&view=sql", "Browser",
                json("{\"action\":\"open\",\"url\":\"http://sso.corp:8443/cas?%73essionid=AAAA&view=sql&to%6ben=abc.def\"}"), true));
        assertTrue(new BrowserAudit(file).record("s", "http://oa.corp/report?name=%E5%BC%A0", "BrowserAction",
                json("{\"action\":\"new_tab\",\"value\":\"http://oa.corp/report?client_secret=s3cret&name=%E5%BC%A0\",\"switch\":true}"), true));
        String text = content(file);
        for (String secret : new String[]{"AAAA", "ST-123456", "hunter2", "abc.def", "s3cret"}) assertFalse("不该落盘：" + secret, text.contains(secret));
        JsonObject first = lastLine(file);
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        JsonObject open = new JsonParser().parseString(lines.get(0)).getAsJsonObject(), encoded = new JsonParser().parseString(lines.get(1)).getAsJsonObject();
        assertEquals("原始参数名敏感的照旧 ***；回跳地址、普通参数原样",
                "http://oa.corp/login?ticket=***&service=http%3A%2F%2Foa.corp%2F&password=***", open.getAsJsonObject("args").get("url").getAsString());
        assertEquals("编码过的参数名：值换成 [REDACTED]，名字按原样留着",
                "http://sso.corp:8443/cas?%73essionid=[REDACTED]&view=sql&to%6ben=[REDACTED]", encoded.getAsJsonObject("args").get("url").getAsString());
        assertEquals("http://sso.corp:8443", encoded.get("origin").getAsString());
        assertEquals("new_tab 的地址同一个口径",
                "http://oa.corp/report?client_secret=***&name=%E5%BC%A0", first.getAsJsonObject("args").get("value").getAsString());
    }

    @Test public void withRedactionOffOnlyTheMaskFrom240Applies() throws Exception {
        Path file = file("audit-off.jsonl");
        BrowserAudit audit = new BrowserAudit(file, false);
        String url = "http://sso.corp/cas?%73essionid=AAAA&view=sql&token=abc";
        assertTrue(audit.record("s", "", "Browser", json("{\"action\":\"open\",\"url\":\"" + url + "\"}"), true));
        assertEquals("2.4.40 的口径：原始参数名敏感的 ***，编码过的参数名认不出（值照记）",
                "http://sso.corp/cas?%73essionid=AAAA&view=sql&token=***", lastLine(file).getAsJsonObject("args").get("url").getAsString());
        audit.setUrlRedact(true);
        assertTrue(audit.record("s", "", "Browser", json("{\"action\":\"open\",\"url\":\"" + url + "\"}"), true));
        assertEquals("同一个实例换了口径：下一条就按新的来",
                "http://sso.corp/cas?%73essionid=[REDACTED]&view=sql&token=***", lastLine(file).getAsJsonObject("args").get("url").getAsString());
        assertEquals("不带脱敏口径的静态摘要还是老的", "http://sso.corp/cas?%73essionid=AAAA&view=sql&token=***",
                BrowserAudit.summary(json("{\"action\":\"open\",\"url\":\"" + url + "\"}")).get("url").getAsString());
    }

    /** 工具每一次调用都经 note 进审计：按 tools.json 当时的 browser.auditUrlRedact 来，改了配置不用重建工具 */
    @Test public void toolsGoThroughNoteWhichFollowsTheLiveSetting() throws Exception {
        BrowserConfig config = new BrowserConfig();
        BrowserManager manager = new BrowserManager(config);
        Path file = file("tools.jsonl");
        manager.bindAudit(new BrowserAudit(file, false));   // 实例上是关的：工具的记录不看它，看配置
        String url = "http://oa.corp/cb?%74oken=abc%2Fdef&view=sql";
        JsonObject args = json("{\"action\":\"open\",\"url\":\"" + url + "\",\"ref\":\"@e1\"}");
        try {
            BrowserAudit.note(manager, null, url, "Browser", args, true);
            assertEquals("默认开着：编码过的敏感参数名也脱敏", "http://oa.corp/cb?%74oken=[REDACTED]&view=sql",
                    lastLine(file).getAsJsonObject("args").get("url").getAsString());

            config.auditUrlRedact = false;
            BrowserAudit.note(manager, null, url, "Browser", args, true);
            assertEquals("配置关掉：下一条按 2.4.40 的口径", "http://oa.corp/cb?%74oken=abc%2Fdef&view=sql",
                    lastLine(file).getAsJsonObject("args").get("url").getAsString());

            config.auditEnabled = false;
            BrowserAudit.note(manager, null, url, "Browser", args, true);
            assertEquals("审计总开关关着照旧不记", 2, Files.readAllLines(file, StandardCharsets.UTF_8).size());
        } finally { manager.shutdown(); }
    }

    @Test public void theRedactionHelperNeverThrowsAndAnEmptyAddressStaysEmpty() {
        assertEquals("http://h/p?token=[REDACTED]", BrowserAudit.redacted("http://h/p?token=abc"));
        assertEquals("", BrowserAudit.redacted(""));
        assertNull(BrowserAudit.redacted(null));
        assertEquals("不是地址的原样", "about:blank", BrowserAudit.redacted("about:blank"));
    }

    private static final String NETWORK = "GET https://oa.corp/api/data?ticket=ST-9&view=sql → 200, 12ms [requestId=1.1]\n"
            + "GET https://oa.corp/api/plain?id=7 → 200 [requestId=1.2]";
    private static final String CONSOLE = "[ERROR] Failed to load https://oa.corp/lib.js?access_token=abc.def&v=2\n[LOG] ready";
    private static final String PAGE = "当前页面: 报表 | http://oa.corp/r?name=%E5%BC%A0&id=7#access_token=frag";

    /** BrowserDebug 的 network / console / page 输出：配置开着时地址里敏感参数的值不回给模型（过滤仍按真实地址比）；关着原样 */
    @Test public void debugOutputHidesSensitiveQueryValuesOnlyWhileTheSettingIsOn() throws Exception {
        BrowserConfig config = new BrowserConfig();
        final String[] filteredWith = {""};
        String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        final BrowserSession fake = new BrowserSession(new ChromeLauncher(noChrome, 1, tmp.getRoot().toPath(), false, 1000), new CdpClient(1000, 1000)) {
            @Override public String debugNetwork(int limit, String urlContains, int statusMin, boolean failedOnly) {
                filteredWith[0] = urlContains;
                return NETWORK;
            }
            @Override public String debugConsole(int limit) { return CONSOLE; }
            @Override public String pageInfo() { return PAGE; }
            @Override public synchronized String currentPageUrl() { return "https://oa.corp/api/data?ticket=ST-9&view=sql"; }
        };
        final BrowserManager manager = new BrowserManager(config) {
            @Override public BrowserSession session() { return fake; }
            @Override public BrowserSession existingSession() { return fake; }
        };
        Path file = file("debug.jsonl");
        manager.bindAudit(new BrowserAudit(file, true));
        BrowserDebugTool tool = new BrowserDebugTool(manager);
        try {
            ToolResult network = tool.execute(json("{\"action\":\"network\",\"urlContains\":\"ticket=ST-9\"}"));
            assertTrue(network.ok);
            assertEquals("过滤条件按真实地址比（在脱敏之前）", "ticket=ST-9", filteredWith[0]);
            assertEquals("GET https://oa.corp/api/data?ticket=[REDACTED]&view=sql → 200, 12ms [requestId=1.1]\n"
                    + "GET https://oa.corp/api/plain?id=7 → 200 [requestId=1.2]", network.output);
            assertEquals("[ERROR] Failed to load https://oa.corp/lib.js?access_token=[REDACTED]&v=2\n[LOG] ready", tool.execute(json("{\"action\":\"console\"}")).output);
            assertEquals("# 后面的片段不动；中文参数值、普通参数原样", PAGE, tool.execute(json("{\"action\":\"page\"}")).output);

            config.auditUrlRedact = false;
            assertEquals("配置关掉：原样回给模型", NETWORK, tool.execute(json("{\"action\":\"network\"}")).output);
            assertEquals(CONSOLE, tool.execute(json("{\"action\":\"console\"}")).output);

            ToolResult unknown = tool.execute(json("{\"action\":\"nope\"}"));
            assertFalse(unknown.ok);
            assertEquals("失败的结果不改写", "未知 action: nope（支持 network/response_body/console/page/audit）", unknown.output);

            String audit = content(file);
            assertFalse("调试自己的那几行审计里也没有票据", audit.contains("ST-9"));
            assertFalse("urlContains 是过滤条件，不是地址：照旧只记长度", audit.contains("ticket=ST-9"));
        } finally { manager.shutdown(); }
    }
}
