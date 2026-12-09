package com.minion.core.tools.dev;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * W15（开发说明点名的验收项）：本地 Mock stdio JSON-RPC server（{@link MockLspServer}，子进程）上核对报文——
 * initialize → initialized → didOpen → definition / references / callHierarchy 符合 LSP 3.17，
 * 乱序的通知与编号对不上的响应不干扰 id 匹配。服务端收到的每一帧都记在 trace 文件里，断言都对着它做。
 */
public class LspToolProtocolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<LspTool> running = new ArrayList<LspTool>();
    @After public void stopServers() { for (LspTool tool : running) tool.shutdown(); }

    private static final String PY = "x = 1\n\n\ndef 干活():\n    return 干活()\n";
    private Path work, file, trace;

    /** 起一个工作区（a.py：两行赋值与空行之后的一个函数）；LSP server 命令指向子进程里的 Mock */
    private LspTool server(String mode) throws Exception {
        work = tmp.newFolder().toPath();
        file = work.resolve("a.py");
        Files.write(file, PY.getBytes(StandardCharsets.UTF_8));
        trace = tmp.getRoot().toPath().resolve("trace-" + mode + ".jsonl");
        Map<String, String> servers = new HashMap<String, String>();
        servers.put("python", command(trace, mode));
        LspTool tool = new LspTool(work.toString(), servers);
        running.add(tool);
        return tool;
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
    /** 带方法的帧（请求与通知）的方法名，按到达顺序 */
    private static List<String> methods(List<JsonObject> frames) {
        List<String> out = new ArrayList<String>();
        for (JsonObject frame : frames) if (frame.has("method")) out.add(frame.get("method").getAsString());
        return out;
    }
    private static List<JsonObject> requests(List<JsonObject> frames) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject frame : frames) if (frame.has("method") && frame.has("id")) out.add(frame);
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
    private static JsonObject calls(ToolResult result) {
        return JsonParser.parseString(result.output).getAsJsonObject().getAsJsonObject("result").getAsJsonArray("calls").get(0).getAsJsonObject();
    }

    @Test public void initializeInitializedDidOpenThenEveryQueryFollowsTheProtocol() throws Exception {
        LspTool lsp = server("normal");
        String path = file.toString(), uri = file.toUri().toString();
        ToolResult definition = lsp.execute(args("goToDefinition", path, 5, 5));
        assertTrue(definition.output, definition.ok);
        assertTrue(definition.output, definition.output.contains("file:///mock/definition-target.py"));
        assertTrue(lsp.execute(args("findReferences", path, 5, 12)).ok);
        ToolResult incoming = lsp.execute(args("incomingCalls", path, 2, 5));
        assertTrue(incoming.output, incoming.ok);
        ToolResult outgoing = lsp.execute(args("outgoingCalls", path, 2, 5));
        assertTrue(outgoing.output, outgoing.ok);
        assertTrue(lsp.execute(args("documentSymbol", path, 1, 1)).ok);
        ToolResult hover = lsp.execute(args("hover", path, 1, 1));
        assertTrue(hover.output, hover.output.contains("hover 内容：中文"));
        assertTrue(lsp.execute(args("goToImplementation", path, 1, 1)).ok);
        JsonObject symbolQuery = args("workspaceSymbol", path, 0, 0);
        symbolQuery.addProperty("query", "订单");
        assertTrue(lsp.execute(symbolQuery).ok);
        lsp.shutdown();

        List<JsonObject> frames = frames();
        assertEquals("收发顺序：握手 → 打开文档 → 各查询；调用层级每次都先 prepare", Arrays.asList(
                "initialize", "initialized", "textDocument/didOpen",
                "textDocument/definition", "textDocument/references",
                "textDocument/prepareCallHierarchy", "callHierarchy/incomingCalls",
                "textDocument/prepareCallHierarchy", "callHierarchy/outgoingCalls",
                "textDocument/documentSymbol", "textDocument/hover", "textDocument/implementation", "workspace/symbol",
                "shutdown", "exit"), methods(frames));

        JsonObject initialize = sent(frames, "initialize");
        assertEquals("2.0", initialize.get("jsonrpc").getAsString());
        assertTrue("请求带整数编号", initialize.get("id").getAsJsonPrimitive().isNumber());
        JsonObject init = initialize.getAsJsonObject("params");
        assertEquals(work.toUri().toString(), init.get("rootUri").getAsString());
        assertTrue(init.get("capabilities").isJsonObject());
        assertTrue("父进程号：服务端拿它盯着我们", init.has("processId") && !init.get("processId").isJsonNull());
        assertEquals(work.toUri().toString(), init.getAsJsonArray("workspaceFolders").get(0).getAsJsonObject().get("uri").getAsString());
        assertFalse("initialized 是通知，不带编号", sent(frames, "initialized").has("id"));

        JsonObject open = document(sent(frames, "textDocument/didOpen"));
        assertEquals(uri, open.get("uri").getAsString());
        assertEquals("python", open.get("languageId").getAsString());
        assertEquals(1, open.get("version").getAsInt());
        assertEquals("服务端拿到的是磁盘上的全文", PY, open.get("text").getAsString());
        assertEquals("同一份文档只打开一次", 1, count(frames, "textDocument/didOpen"));

        JsonObject definitionRequest = sent(frames, "textDocument/definition");
        assertTrue("textDocument 是对象 {uri}，不是字符串", definitionRequest.getAsJsonObject("params").get("textDocument").isJsonObject());
        assertEquals(uri, document(definitionRequest).get("uri").getAsString());
        assertEquals("1-based 换成 0-based", 4, position(definitionRequest).get("line").getAsInt());
        assertEquals(4, position(definitionRequest).get("character").getAsInt());
        JsonObject references = sent(frames, "textDocument/references");
        assertEquals(11, position(references).get("character").getAsInt());
        assertTrue(references.getAsJsonObject("params").getAsJsonObject("context").get("includeDeclaration").getAsBoolean());
        JsonObject prepare = sent(frames, "textDocument/prepareCallHierarchy");
        assertEquals(uri, document(prepare).get("uri").getAsString());
        assertEquals(1, position(prepare).get("line").getAsInt());
        JsonObject item = sent(frames, "callHierarchy/incomingCalls").getAsJsonObject("params").getAsJsonObject("item");
        assertEquals("item 是 prepare 给的条目：名字、uri、范围都在", "foo", item.get("name").getAsString());
        assertEquals(uri, item.get("uri").getAsString());
        assertTrue(item.get("range").isJsonObject());
        assertTrue(item.get("selectionRange").isJsonObject());
        assertEquals("foo", sent(frames, "callHierarchy/outgoingCalls").getAsJsonObject("params").getAsJsonObject("item").get("name").getAsString());
        JsonObject symbolRequest = sent(frames, "workspace/symbol");
        assertEquals("订单", symbolRequest.getAsJsonObject("params").get("query").getAsString());
        assertFalse("工作区级的查询不带文档", symbolRequest.getAsJsonObject("params").has("textDocument"));
        assertTrue("收尾的 shutdown 是请求、exit 是通知", sent(frames, "shutdown").has("id") && !sent(frames, "exit").has("id"));

        List<JsonObject> requests = requests(frames);
        for (int i = 0; i < requests.size(); i++)
            assertEquals("请求编号递增且不重复：" + requests.get(i).get("method"), i + 1, requests.get(i).get("id").getAsInt());

        assertEquals("[\"foo\"]", JsonParser.parseString(incoming.output).getAsJsonObject().getAsJsonObject("result").get("symbols").toString());
        assertEquals("caller", calls(incoming).getAsJsonObject("from").get("name").getAsString());
        assertEquals("callee", calls(outgoing).getAsJsonObject("to").get("name").getAsString());
        assertEquals("didOpen 之后服务端推来的诊断进了被动缓存", 1, lsp.diagnosticsOf(path).size());
        assertTrue(lsp.diagnosticsOf(path).get(0).getAsJsonObject().get("message").getAsString().contains("变量未使用"));
    }

    /** Mock 在真答复之前先发乱序通知、一条编号 +1000 的响应、别的文件的诊断；真答复 400 毫秒后才到 */
    @Test public void strayNotificationsAndAResponseWithAnotherIdDoNotSatisfyTheRequest() throws Exception {
        LspTool lsp = server("slow-noise");
        long start = System.currentTimeMillis();
        ToolResult result = lsp.execute(args("goToDefinition", file.toString(), 5, 5));
        assertTrue(result.output, result.ok);
        assertTrue(result.output, result.output.contains("definition-target"));
        assertFalse("编号对不上的那条响应被当成了结果", result.output.contains("stale-answer"));
        assertTrue("等的是 400 毫秒后才到的真答复", System.currentTimeMillis() - start >= 350);
        assertEquals("别的文件的诊断不会算到这个文件头上", 1, lsp.diagnosticsOf(file.toString()).size());
    }

    @Test public void aNullResultIsAResponseNotATimeout() throws Exception {
        LspTool lsp = server("null");
        ToolResult result = lsp.execute(args("goToDefinition", file.toString(), 5, 5));
        assertTrue(result.output, result.ok);
        assertTrue("结果统一包在 result 里，这里是 null", result.output.contains("\"result\": null"));
        assertTrue(result.output, result.output.contains("空结果"));
        assertFalse(result.output, result.output.contains("超时"));
    }

    @Test public void callHierarchiesSaySoWhenThePositionHasNoSymbol() throws Exception {
        LspTool lsp = server("empty-prepare");
        ToolResult result = lsp.execute(args("incomingCalls", file.toString(), 2, 5));
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("没有可以查调用层级的符号"));
        assertEquals(1, count(frames(), "textDocument/prepareCallHierarchy"));
        assertEquals("位置上没有符号：第二段不发", 0, count(frames(), "callHierarchy/incomingCalls"));
    }

    @Test public void aServerWithoutTheCapabilityIsNotAsked() throws Exception {
        LspTool lsp = server("no-calls");
        ToolResult result = lsp.execute(args("incomingCalls", file.toString(), 2, 5));
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("callHierarchyProvider"));
        assertEquals(0, count(frames(), "textDocument/prepareCallHierarchy"));
        assertEquals("没声明的能力：连文档都不打开", 0, count(frames(), "textDocument/didOpen"));
        assertTrue("server 还是好的，别的查询照常", lsp.execute(args("goToDefinition", file.toString(), 5, 5)).ok);
        assertEquals(1, count(frames(), "initialize"));
    }

    @Test public void anErrorResponseFailsOnlyThatRequest() throws Exception {
        LspTool lsp = server("error-hover");
        ToolResult hover = lsp.execute(args("hover", file.toString(), 1, 1));
        assertFalse(hover.ok);
        assertTrue(hover.output, hover.output.contains("boom-内部错误"));
        assertFalse("请求级的失败不算 server 坏了", hover.output.contains("本会话禁用"));
        assertTrue(lsp.execute(args("goToDefinition", file.toString(), 5, 5)).ok);
        List<JsonObject> frames = frames();
        assertEquals("同一个 server 接着用，不重新握手", 1, count(frames, "initialize"));
        assertEquals("同一份文档接着用，不重新打开", 1, count(frames, "textDocument/didOpen"));
    }

    @Test public void requestsFromTheServerAreAnswered() throws Exception {
        LspTool lsp = server("request");
        ToolResult result = lsp.execute(args("goToDefinition", file.toString(), 5, 5));
        assertTrue(result.output, result.ok);
        JsonObject answer = null;
        for (JsonObject frame : frames()) if (frame.has("id") && !frame.has("method")) answer = frame;
        assertNotNull("服务端反过来发的请求得到了答复", answer);
        assertEquals(7000, answer.get("id").getAsInt());
        assertEquals("workspace/configuration：按它的 items 逐项答 null（没这项配置）", "[null,null]", answer.get("result").toString());
    }

    /** LSP 规定打开的文档以客户端发来的全文为准：磁盘上变了要发 didChange；没变就什么都不发 */
    @Test public void anOpenedDocumentIsKeptInStepWithTheDiskThroughDidChange() throws Exception {
        LspTool lsp = server("normal");
        Files.write(file, PY.getBytes("GBK"));                 // 内网老代码：记事本 ANSI 保存
        assertTrue(lsp.execute(args("hover", file.toString(), 1, 1)).ok);
        String changed = PY + "干活()\n";
        Files.write(file, changed.getBytes("GBK"));
        assertTrue(lsp.execute(args("hover", file.toString(), 1, 1)).ok);
        assertTrue(lsp.execute(args("hover", file.toString(), 1, 1)).ok);
        List<JsonObject> frames = frames();
        assertEquals(Arrays.asList("initialize", "initialized", "textDocument/didOpen", "textDocument/hover",
                "textDocument/didChange", "textDocument/hover", "textDocument/hover"), methods(frames));
        assertEquals("GBK 文件按探测到的编码解码之后再发给服务端", PY, document(sent(frames, "textDocument/didOpen")).get("text").getAsString());
        JsonObject change = sent(frames, "textDocument/didChange");
        assertFalse("didChange 是通知", change.has("id"));
        JsonObject changedDocument = document(change);
        assertEquals(file.toUri().toString(), changedDocument.get("uri").getAsString());
        assertEquals("版本号加一", 2, changedDocument.get("version").getAsInt());
        assertEquals("全文同步", changed, change.getAsJsonObject("params").getAsJsonArray("contentChanges").get(0)
                .getAsJsonObject().get("text").getAsString());
        assertEquals("没再变就不重复发", 1, count(frames, "textDocument/didChange"));
    }

    @Test public void aServerThatGoesAwayIsReportedAsDeadAndIsNotRestarted() throws Exception {
        LspTool lsp = server("die");
        ToolResult first = lsp.execute(args("goToDefinition", file.toString(), 5, 5));
        assertFalse(first.ok);
        assertTrue(first.output, first.output.contains("关闭了输出"));
        assertFalse("输出断了不是超时", first.output.contains("超时"));
        ToolResult second = lsp.execute(args("goToDefinition", file.toString(), 5, 5));
        assertFalse(second.ok);
        assertTrue(second.output, second.output.contains("不可用"));
        assertEquals("本会话里不再重新拉起", 1, count(frames(), "initialize"));
    }

    @Test public void workspaceSymbolsNeedNoOpenDocument() throws Exception {
        LspTool lsp = server("normal");
        JsonObject query = args("workspaceSymbol", file.toString(), 0, 0);
        query.addProperty("query", "订单");
        assertTrue(lsp.execute(query).ok);
        assertEquals(Arrays.asList("initialize", "initialized", "workspace/symbol"), methods(frames()));
    }

    @Test public void shutdownFollowsTheLifecycleAndAServerThatIgnoresItIsStillStopped() throws Exception {
        LspTool polite = server("normal");
        assertTrue(polite.execute(args("hover", file.toString(), 1, 1)).ok);
        long start = System.currentTimeMillis();
        polite.shutdown();
        List<String> tail = methods(frames());
        assertEquals("收尾：先 shutdown 请求，再 exit 通知", Arrays.asList("shutdown", "exit"), tail.subList(tail.size() - 2, tail.size()));
        assertTrue("守规矩的服务端自己退出", System.currentTimeMillis() - start < 3000);

        LspTool stubborn = server("ignore-shutdown");
        assertTrue(stubborn.execute(args("hover", file.toString(), 1, 1)).ok);
        LspTool.LanguageSession session = sessionOf(stubborn);
        start = System.currentTimeMillis();
        stubborn.close(session);
        assertFalse("不配合的服务端最后也被结束掉", session.process.isAlive());
        assertTrue("等它回 shutdown、等它退出都有限时", System.currentTimeMillis() - start < 8000);
        tail = methods(frames());
        assertEquals(Arrays.asList("shutdown", "exit"), tail.subList(tail.size() - 2, tail.size()));
    }

    @Test public void aRelativeFilePathIsResolvedAgainstTheWorkspace() throws Exception {
        LspTool lsp = server("normal");
        assertTrue(lsp.execute(args("hover", "a.py", 1, 1)).ok);
        assertEquals(file.toUri().toString(), document(sent(frames(), "textDocument/didOpen")).get("uri").getAsString());
    }

    // ==================== 2026-12-10 审计 P1 #30 ====================

    /** 话多的 server：stderr 没人读的话，写满管道就卡死在 write 上，再也不读 stdin——握手 / 请求全部超时 */
    @Test public void aChattyStderrDoesNotStrangleTheServer() throws Exception {
        int init = LspTool.initTimeoutMs;
        LspTool.initTimeoutMs = 1500;
        try {
            LspTool lsp = server("noisy-stderr");
            ToolResult hover = lsp.execute(args("hover", file.toString(), 1, 1));
            assertTrue(hover.output, hover.ok);
            assertTrue("stderr 的最后一段留了下来（排障用）", sessionOf(lsp).stderrTail().contains("启动日志写完了"));
        } finally { LspTool.initTimeoutMs = init; }
    }

    /** 服务端卡住不吭声（不回话、不退出、也不再读 stdin）：收尾不能被它拖死。以前先关输出流、后杀进程——读线程正卡在 read 上时，
     *  JDK 8 关管道会一直等到 read 返回，进程不死就永远回不来 */
    @Test public void aHungServerIsClosedWithoutBlocking() throws Exception {
        int request = LspTool.requestTimeoutMs;
        LspTool.requestTimeoutMs = 700;
        try {
            LspTool lsp = server("mute");
            ToolResult hover = lsp.execute(args("hover", file.toString(), 1, 1));
            assertFalse(hover.ok);
            assertTrue(hover.output, hover.output.contains("响应超时"));
            final LspTool.LanguageSession session = sessionOf(lsp);
            final long start = System.currentTimeMillis();
            Thread closer = new Thread(() -> lsp.close(session), "lsp-closer");
            closer.setDaemon(true);
            closer.start();
            closer.join(15000);
            assertFalse("收尾被卡住的 server 拖死了", closer.isAlive());
            assertTrue("等它回 shutdown、等它退出都有限时", System.currentTimeMillis() - start < 8000);
            assertFalse(session.process.isAlive());
        } finally { LspTool.requestTimeoutMs = request; }
    }

    /** LSP 是只读工具、不设确认：读取范围不能比 Read 工具宽。工作区之外的文件不打开——内容不会全文发给 server，
     *  查询结果也不会带回来。以前给个绝对路径就能打开磁盘上任何文件 */
    @Test public void aFileOutsideTheWorkspaceIsNeverOpened() throws Exception {
        LspTool lsp = server("normal");
        Path outside = tmp.newFolder("elsewhere").toPath().resolve("b.py");
        Files.write(outside, PY.getBytes(StandardCharsets.UTF_8));
        ToolResult refused = lsp.execute(args("hover", outside.toString(), 1, 1));
        assertFalse(refused.ok);
        assertTrue(refused.output, refused.output.contains("不在工作区内"));
        assertTrue("没有为它拉起 server", frames().isEmpty());
        assertTrue("工作区里的文件照常", lsp.execute(args("hover", file.toString(), 1, 1)).ok);
    }

    @Test public void anOversizedFileIsNotSentToTheServer() throws Exception {
        LspTool lsp = server("normal");
        char[] big = new char[LspTool.MAX_DOCUMENT_BYTES + 1];
        Arrays.fill(big, '#');
        Path huge = work.resolve("big.py");
        Files.write(huge, new String(big).getBytes(StandardCharsets.UTF_8));
        ToolResult refused = lsp.execute(args("documentSymbol", huge.toString(), 1, 1));
        assertFalse(refused.ok);
        assertTrue(refused.output, refused.output.contains("太大"));
        assertTrue("没有为它拉起 server", frames().isEmpty());
        assertTrue("别的文件照常", lsp.execute(args("hover", file.toString(), 1, 1)).ok);
    }

    /** 文件一时读不出来（被别的程序锁着）：只是这一次查询不成。以前读文件的异常也算“连接故障”，一次就把这门语言禁用了。
     *  用文件锁模拟；系统不认同进程文件锁的机器上跳过 */
    @Test public void anUnreadableFileFailsOnlyThatRequestAndKeepsTheLanguageUsable() throws Exception {
        LspTool lsp = server("normal");
        assertTrue(lsp.execute(args("hover", file.toString(), 1, 1)).ok);
        java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file,
                java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE);
        java.nio.channels.FileLock lock = channel.lock();
        ToolResult refused;
        try { refused = lsp.execute(args("hover", file.toString(), 1, 1)); }
        finally { lock.release(); channel.close(); }
        org.junit.Assume.assumeFalse("这台机器上文件锁挡不住读取，这条用例验证不了", refused.ok);
        assertFalse(refused.output, refused.output.contains("本会话禁用"));
        assertTrue(refused.output, refused.output.contains("读取文件失败"));
        assertTrue("server 还是好的，同一个接着用", lsp.execute(args("hover", file.toString(), 1, 1)).ok);
        assertEquals("没有重新握手", 1, count(frames(), "initialize"));
    }

    /** 调用层级分两段：哪一段没等到答复都是超时。以前第一段超时被说成“这个位置没有符号”，第二段超时被说成“没有调用” */
    @Test public void aTimeoutInTheCallHierarchyIsReportedAsATimeout() throws Exception {
        int timeout = LspTool.requestTimeoutMs;
        LspTool.requestTimeoutMs = 700;
        try {
            LspTool silent = server("silent-prepare");
            ToolResult first = silent.execute(args("incomingCalls", file.toString(), 2, 5));
            assertFalse(first.ok);
            assertTrue(first.output, first.output.contains("响应超时"));
            assertFalse("超时不是“这个位置上没有符号”", first.output.contains("没有可以查调用层级的符号"));
            assertEquals("请求确实发出去了", 1, count(frames(), "textDocument/prepareCallHierarchy"));

            LspTool quiet = server("silent-calls");
            ToolResult second = quiet.execute(args("outgoingCalls", file.toString(), 2, 5));
            assertFalse(second.ok);
            assertTrue(second.output, second.output.contains("响应超时"));
            assertEquals("两段都发出去了", 1, count(frames(), "callHierarchy/outgoingCalls"));
            assertTrue("超时不算 server 坏了：同一个接着用", quiet.execute(args("hover", file.toString(), 1, 1)).ok);
            assertEquals(1, count(frames(), "initialize"));
        } finally { LspTool.requestTimeoutMs = timeout; }
    }

    /** server 进程挂进 Job Object：Minion 被杀掉时整棵树跟着收，不留孤儿；收尾后 release */
    @Test public void aServerIsTrackedWhileItRunsAndReleasedWhenItIsClosed() throws Exception {
        org.junit.Assume.assumeTrue("Job Object 只在 Windows 上有",
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        LspTool lsp = server("normal");
        assertTrue(lsp.execute(args("hover", file.toString(), 1, 1)).ok);
        LspTool.LanguageSession session = sessionOf(lsp);
        assertTrue("进程挂进了 Job Object", com.minion.core.tools.ProcessCleanup.isTracked(session.process));
        lsp.close(session);
        assertFalse(session.process.isAlive());
        assertFalse("收尾后 release", com.minion.core.tools.ProcessCleanup.isTracked(session.process));
    }

    @Test public void serverCommandsWithQuotedPathsAreSplitCorrectly() {
        assertEquals(Arrays.asList("pyright-langserver", "--stdio"), LspTool.splitCommand("  pyright-langserver --stdio  "));
        assertEquals(Arrays.asList("C:\\Program Files\\jdtls\\bin\\jdtls.bat", "-data", "D:\\ws data", "--stdio"),
                LspTool.splitCommand("\"C:\\Program Files\\jdtls\\bin\\jdtls.bat\" -data \"D:\\ws data\" --stdio"));
        assertEquals("引号里的反斜线是路径的一部分，只有 \\\" 是一个双引号",
                Arrays.asList("say", "a \"quoted\" word"), LspTool.splitCommand("say \"a \\\"quoted\\\" word\""));
        assertEquals(Collections.<String>emptyList(), LspTool.splitCommand("   "));
        assertEquals(Collections.<String>emptyList(), LspTool.splitCommand(null));
        assertEquals("不用引号的命令拆法与以前一样（已批准的指纹不变）",
                Arrays.asList("pyright-langserver", "--stdio"), LspTool.splitCommand("pyright-langserver --stdio"));
    }

    /** 开发说明：lsp.enabled 必须保持默认 false，只有内网手动配了 server 才启用 */
    @Test public void lspStaysOffByDefault() throws Exception {
        assertFalse(Config.load(tmp.newFolder().toPath()).lspEnabled());
        List<String> lines = Files.readAllLines(Paths.get("src/resource/replica-offline.properties"), StandardCharsets.UTF_8);
        assertTrue("离线预设里写明默认关闭", lines.contains("lsp.enabled=false"));
        assertFalse(new LspTool(tmp.newFolder().toString(), Collections.<String, String>emptyMap()).isEnabled());
    }

    private static LspTool.LanguageSession sessionOf(LspTool tool) throws Exception {
        Field sessions = LspTool.class.getDeclaredField("sessions");
        sessions.setAccessible(true);
        Map<String, LspTool.LanguageSession> map = (Map<String, LspTool.LanguageSession>) sessions.get(tool);
        return map.get("python");
    }
}
