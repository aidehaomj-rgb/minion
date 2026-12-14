package com.minion.core.tools.dev;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP9：拿真实语言服务器（开发机上 VS Code 自带的 CSS / HTML 语言服务器）实跑之后补的几样——
 * 此前的用例没有盯住、开发说明点名的场景。都是本地 Mock 子进程（{@link MockLspServer}），断言对着 trace 文件做：
 * <ul>
 *   <li>启动失败（握手一直不答、命令根本起不来）：说清原因，本会话里不再重新拉起——每次都白等一轮握手超时正是验收里不许的；</li>
 *   <li>请求超时之后发 {@code $/cancelRequest}；服务端对被取消请求回的错误答复是迟到的旧答复，丢掉；</li>
 *   <li>迟到响应：上一回超时放弃的请求，答复在下一回请求进行中才到，不能当成下一回的结果；</li>
 *   <li>中文路径：发给服务端的 URI 做百分号编码；服务端回的文件 URI 旁边带解码后的 path；</li>
 *   <li>结果里的位置和入参同一口径（1-based）。</li>
 * </ul>
 */
public class LspToolRealServerFindingsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<LspTool> running = new ArrayList<LspTool>();
    @After public void stopServers() { for (LspTool tool : running) tool.shutdown(); }

    private static final String PY = "x = 1\n\n\ndef 干活():\n    return 干活()\n";
    private Path work, file, trace;

    private LspTool track(LspTool tool) { running.add(tool); return tool; }

    /** 工作区里放一份 a.py（relative 给了就放在那个相对路径下，用来带中文目录）；LSP server 命令指向子进程里的 Mock */
    private LspTool server(String mode) throws Exception { return server(mode, null, "a.py"); }
    /** workspaceFolder 给了就把工作区本身建在那个名字的子目录里（用来让 rootUri 里也带中文） */
    private LspTool server(String mode, String workspaceFolder, String relative) throws Exception {
        work = workspaceFolder == null ? tmp.newFolder().toPath() : Files.createDirectories(tmp.newFolder().toPath().resolve(workspaceFolder));
        file = work.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.write(file, PY.getBytes(StandardCharsets.UTF_8));
        trace = tmp.getRoot().toPath().resolve("trace-" + mode + ".jsonl");
        Map<String, String> servers = new HashMap<String, String>();
        servers.put("python", command(trace, mode));
        return track(new LspTool(work.toString(), servers));
    }

    /** 带空格的路径用引号包起来——顺带走了 LspTool 自己的命令拆分 */
    private static String command(Path trace, String mode) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String java = Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        return "\"" + java + "\" -cp \"" + System.getProperty("java.class.path") + "\" "
                + MockLspServer.class.getName() + " \"" + trace + "\" " + mode;
    }

    private static JsonObject args(String operation, String filePath, int line, int character) {
        JsonObject o = new JsonObject();
        o.addProperty("operation", operation);
        o.addProperty("filePath", filePath);
        if (line > 0) o.addProperty("line", line);
        if (character > 0) o.addProperty("character", character);
        return o;
    }

    private List<JsonObject> frames() throws Exception {
        List<JsonObject> out = new ArrayList<JsonObject>();
        if (!Files.exists(trace)) return out;
        for (String line : Files.readAllLines(trace, StandardCharsets.UTF_8))
            if (!line.trim().isEmpty()) out.add(JsonParser.parseString(line).getAsJsonObject());
        return out;
    }
    private static JsonObject sent(List<JsonObject> frames, String method) {
        for (JsonObject frame : frames) if (frame.has("method") && method.equals(frame.get("method").getAsString())) return frame;
        return null;
    }
    private static int count(List<JsonObject> frames, String method) {
        int n = 0;
        for (JsonObject frame : frames) if (frame.has("method") && method.equals(frame.get("method").getAsString())) n++;
        return n;
    }
    private static JsonObject document(JsonObject frame) { return frame.getAsJsonObject("params").getAsJsonObject("textDocument"); }
    private static JsonObject position(JsonObject frame) { return frame.getAsJsonObject("params").getAsJsonObject("position"); }

    /** Mock 一共被拉起过几次（每起一个进程往 launches 文件追加一行） */
    private int launches() throws IOException {
        Path marker = Paths.get(trace + ".launches");
        return Files.exists(marker) ? Files.readAllLines(marker, StandardCharsets.UTF_8).size() : 0;
    }

    // ==================== 启动失败 ====================

    /** initialize 一直不答：第一次等到握手超时并说清原因；之后的调用直接说「本会话里不再重试」，不再拉起第二个进程、不再空等 */
    @Test public void aServerThatNeverAnswersInitializeIsLaunchedOnce() throws Exception {
        int init = LspTool.initTimeoutMs;
        LspTool.initTimeoutMs = 800;
        try {
            LspTool lsp = server("silent-init");
            ToolResult first = lsp.execute(args("hover", file.toString(), 1, 1));
            assertFalse(first.ok);
            assertTrue(first.output, first.output.contains("启动失败"));
            assertTrue(first.output, first.output.contains("initialize 超时"));
            assertTrue(first.output, first.output.contains("不再重试"));
            long start = System.currentTimeMillis();
            ToolResult second = lsp.execute(args("hover", file.toString(), 1, 1));
            long waited = System.currentTimeMillis() - start;
            assertFalse(second.ok);
            assertEquals("第二次说的是同一个原因", first.output, second.output);
            assertTrue("不再空等一轮握手超时（等了 " + waited + " 毫秒）", waited < LspTool.initTimeoutMs / 2);
            assertEquals("只拉起过一个 server 进程", 1, launches());
            assertEquals(1, count(frames(), "initialize"));
        } finally { LspTool.initTimeoutMs = init; }
    }

    /** 命令根本起不来（可执行文件不存在）：原因直达调用方；同样只试一次 */
    @Test public void aCommandThatCannotStartIsReportedWithTheReasonAndIsNotTriedAgain() throws Exception {
        work = tmp.newFolder().toPath();
        file = work.resolve("a.py");
        Files.write(file, PY.getBytes(StandardCharsets.UTF_8));
        Map<String, String> servers = new HashMap<String, String>();
        servers.put("python", "no-such-minion-lsp-server-9f3 --stdio");
        LspTool lsp = track(new LspTool(work.toString(), servers));
        ToolResult first = lsp.execute(args("hover", file.toString(), 1, 1));
        assertFalse(first.ok);
        assertTrue(first.output, first.output.contains("启动失败"));
        assertTrue(first.output, first.output.contains("不再重试"));
        assertTrue(first.output, first.output.contains("no-such-minion-lsp-server-9f3"));
        assertFalse("结果里只点程序名，不带命令的参数: " + first.output, first.output.contains("--stdio"));
        assertEquals("第二次不用再试，说的是同一个原因", first.output, lsp.execute(args("hover", file.toString(), 1, 1)).output);
    }

    // ==================== 取消与迟到响应 ====================

    /** 请求超时之后发 $/cancelRequest，让服务端别再白算；守规矩的服务端对被取消的请求回一个错误答复——那是迟到的旧答复，丢掉 */
    @Test public void aTimedOutRequestIsCancelledAndTheCancellationReplyIsIgnored() throws Exception {
        int timeout = LspTool.requestTimeoutMs;
        LspTool.requestTimeoutMs = 600;
        try {
            LspTool lsp = server("silent-prepare");
            ToolResult first = lsp.execute(args("incomingCalls", file.toString(), 2, 5));
            assertFalse(first.ok);
            assertTrue(first.output, first.output.contains("响应超时"));
            List<JsonObject> frames = frames();
            JsonObject cancelled = sent(frames, "$/cancelRequest");
            assertNotNull("超时之后要通知服务端取消", cancelled);
            assertEquals("取消的就是刚才超时的那一条请求",
                    sent(frames, "textDocument/prepareCallHierarchy").get("id"), cancelled.getAsJsonObject("params").get("id"));
            assertFalse("取消是通知，不带编号", cancelled.has("id"));
            ToolResult hover = lsp.execute(args("hover", file.toString(), 1, 1));
            assertTrue("被取消请求的错误答复没有当成这次的结果: " + hover.output, hover.ok);
            assertTrue(hover.output, hover.output.contains("hover 内容"));
            assertEquals("同一个 server 接着用", 1, count(frames(), "initialize"));
        } finally { LspTool.requestTimeoutMs = timeout; }
    }

    /** 收尾时的 shutdown 请求超时了也不发取消：LSP 规定 shutdown 不受取消影响 */
    @Test public void theShutdownRequestIsNeverCancelled() throws Exception {
        LspTool lsp = server("ignore-shutdown");
        assertTrue(lsp.execute(args("hover", file.toString(), 1, 1)).ok);
        lsp.shutdown();
        assertNull(sent(frames(), "$/cancelRequest"));
    }

    /** 上一回超时放弃的请求，答复在下一回请求进行中才到：丢掉，下一回拿到的是它自己的结果 */
    @Test public void aLateAnswerToAnAbandonedRequestIsDropped() throws Exception {
        int timeout = LspTool.requestTimeoutMs;
        LspTool.requestTimeoutMs = 500;
        try {
            LspTool lsp = server("late-answer");            // 第一条 hover 的答复晚 900 毫秒才发
            ToolResult hover = lsp.execute(args("hover", file.toString(), 1, 1));
            assertFalse(hover.ok);
            assertTrue(hover.output, hover.output.contains("响应超时"));
            ToolResult symbols = lsp.execute(args("documentSymbol", file.toString(), 1, 1));
            assertTrue(symbols.output, symbols.ok);
            assertTrue(symbols.output, symbols.output.contains("Symbol"));
            assertFalse("迟到的 hover 答复没有混进来", symbols.output.contains("hover 内容"));
        } finally { LspTool.requestTimeoutMs = timeout; }
    }

    // ==================== 中文路径、位置口径 ====================

    /** 中文路径：发给服务端的 URI 要做百分号编码（LSP 的 URI 按 RFC 3986）——文档、工作区根都一样；服务端照原样回的 URI 旁边带一份解码后的 path 给模型直接用 */
    @Test public void chinesePathsTravelAsPercentEncodedUrisAndComeBackWithAPlainPath() throws Exception {
        LspTool lsp = server("echo-uri", "项目工作区", "样式/订单.py");
        ToolResult definition = lsp.execute(args("goToDefinition", file.toString(), 5, 5));
        assertTrue(definition.output, definition.ok);
        Path absolute = file.toAbsolutePath().normalize();
        String uri = document(sent(frames(), "textDocument/didOpen")).get("uri").getAsString();
        assertFalse("URI 里不能有裸的中文: " + uri, uri.contains("项目") || uri.contains("订单") || uri.contains("样式"));
        assertTrue(uri, uri.contains("%E9%A1%B9%E7%9B%AE") && uri.contains("%E8%AE%A2%E5%8D%95"));
        assertEquals("编码后的 URI 解回来还是这个文件", absolute, Paths.get(new java.net.URI(uri)));
        assertEquals("查询用的是同一个 URI", uri, document(sent(frames(), "textDocument/definition")).get("uri").getAsString());

        JsonObject init = sent(frames(), "initialize").getAsJsonObject("params");
        assertFalse("工作区根目录的名字也是中文: " + init.get("rootUri"), init.get("rootUri").getAsString().contains("项目工作区"));
        assertTrue(init.get("rootUri").getAsString(), init.get("rootUri").getAsString().startsWith("file:///") && init.get("rootUri").getAsString().endsWith("/"));
        assertEquals(work.toAbsolutePath().normalize(), Paths.get(new java.net.URI(init.get("rootUri").getAsString())));
        assertEquals(init.get("rootUri").getAsString(), init.getAsJsonArray("workspaceFolders").get(0).getAsJsonObject().get("uri").getAsString());

        JsonObject location = JsonParser.parseString(definition.output).getAsJsonObject()
                .getAsJsonArray("result").get(0).getAsJsonObject();
        assertEquals("服务端回的 URI 原样保留", uri, location.get("uri").getAsString());
        assertEquals("旁边带解码后的路径", absolute.toString(), location.get("path").getAsString());

        ToolResult implementation = lsp.execute(args("goToImplementation", file.toString(), 1, 1));
        assertTrue(implementation.output, implementation.ok);
        JsonObject jdt = JsonParser.parseString(implementation.output).getAsJsonObject()
                .getAsJsonArray("result").get(0).getAsJsonObject();
        assertEquals("jdt://contents/某库.jar/com/x/Y.class", jdt.get("uri").getAsString());
        assertFalse("不是文件 URI 就不编 path", jdt.has("path"));
    }

    /** 结果里的位置和入参同一口径：1-based。LSP 报文里是 0-based，发给服务端的仍是 0-based，给模型看的换过来 */
    @Test public void positionsInResultsAreOneBasedLikeTheArguments() throws Exception {
        LspTool lsp = server("normal");
        ToolResult hover = lsp.execute(args("hover", file.toString(), 1, 1));
        JsonObject range = JsonParser.parseString(hover.output).getAsJsonObject().getAsJsonObject("result").getAsJsonObject("range");
        assertEquals("Mock 回的 start 是 line 1（0-based），给模型的是 2", 2, range.getAsJsonObject("start").get("line").getAsInt());
        assertEquals("Mock 回的 start 是 character 4，给模型的是 5", 5, range.getAsJsonObject("start").get("character").getAsInt());
        assertEquals(2, range.getAsJsonObject("end").get("line").getAsInt());
        assertEquals(7, range.getAsJsonObject("end").get("character").getAsInt());
        ToolResult symbols = lsp.execute(args("documentSymbol", file.toString(), 1, 1));
        JsonObject symbol = JsonParser.parseString(symbols.output).getAsJsonObject().getAsJsonArray("result").get(0).getAsJsonObject();
        assertEquals(2, symbol.getAsJsonObject("range").getAsJsonObject("start").get("line").getAsInt());
        assertEquals("selectionRange 的 start 是 character 4 → 5", 5,
                symbol.getAsJsonObject("selectionRange").getAsJsonObject("start").get("character").getAsInt());
        assertEquals("发给服务端的还是 0-based", 0, position(sent(frames(), "textDocument/hover")).get("line").getAsInt());
        assertEquals("描述里说清楚结果也是 1-based", true,
                new LspTool("x", Collections.<String, String>emptyMap()).description().contains("入参和结果里的 line/character 都是 1-based"));
    }

    /** ASCII 路径编出来要和 JDK 的 Path.toUri() 逐字一样（服务端见到的 URI 形态不变）；中文和非 ASCII 才是这里补上的编码。
     *  JDK 8 在 Windows 上 toUri() 会编空格、百分号、#、方括号，但把 é、中文、表情符号原样留下 */
    @Test public void asciiPathsEncodeExactlyLikeTheJdkAndNonAsciiGetsEncoded() {
        org.junit.Assume.assumeTrue("盘符写法只在 Windows 上成立", System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        for (String name : new String[]{"C:\\ws dir\\a b.txt", "C:\\w+(x)&y=z$f,g;h@i!j'k~l`m^n.txt", "C:\\w\\pct%20hash#frag.txt",
                "C:\\w\\[bracket]{brace}.txt", "C:\\w\\dot.name..old", "C:\\w\\back\\slash.txt"}) {
            Path path = Paths.get(name);
            assertEquals(name, path.toAbsolutePath().normalize().toUri().toString(), LspTool.fileUri(path));
        }
        assertEquals("file:///C:/w/%E9%A1%B9%E7%9B%AE/%E8%AE%A2%E5%8D%95.txt", LspTool.fileUri(Paths.get("C:\\w\\项目\\订单.txt")));
        assertEquals("file:///C:/w/caf%C3%A9.txt", LspTool.fileUri(Paths.get("C:\\w\\café.txt")));
        assertEquals("表情符号按 UTF-8 编成四字节", "file:///C:/w/emoji%20%F0%9F%98%80.txt",
                LspTool.fileUri(Paths.get("C:\\w\\emoji \uD83D\uDE00.txt")));
        assertEquals("解回来还是本机路径", "C:\\w\\项目\\订单.txt",
                LspTool.localPath(LspTool.fileUri(Paths.get("C:\\w\\项目\\订单.txt"))));
        assertEquals("服务端回了没编码的旧形态也认", "C:\\w\\项目\\订单.txt", LspTool.localPath("file:///C:/w/项目/订单.txt"));
    }
}
