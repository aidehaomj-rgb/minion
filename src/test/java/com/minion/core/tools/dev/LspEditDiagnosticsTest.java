package com.minion.core.tools.dev;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 组合 3 第二批：编辑成功后的 LSP 诊断。真实 {@link LspTool} + 子进程里的 {@link MockLspDiagServer}，走真实的 JSON-RPC 帧。
 * 守住三件事：给出来的一定是编辑后那一版的新诊断（不是旧缓存）；拿不到新版本诊断就说「状态未确认」；
 * 从不为诊断拉起 server。
 */
public class LspEditDiagnosticsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<LspTool> running = new ArrayList<LspTool>();
    @After public void stopServers() { for (LspTool tool : running) tool.shutdown(); }

    private static final String CLEAN = "x = 1\n";
    private Path work, file, trace;

    /** 工作区里的 a.py 配上指向 Mock 子进程的 LspTool；文件内容等调用方自己写 */
    private LspTool tool(String mode) throws Exception {
        work = tmp.newFolder("ws").toPath();
        file = work.resolve("a.py");
        trace = tmp.getRoot().toPath().resolve("trace-" + System.nanoTime() + ".jsonl");
        Map<String, String> servers = new HashMap<String, String>();
        servers.put("python", command(trace, mode));
        LspTool tool = new LspTool(work.toString(), servers);
        running.add(tool);
        return tool;
    }

    /** 先跑一次普通查询把 server 拉起来（didOpen 第 1 版）：之后 diagnosticsAfterEdit 只复用这个已在运行的会话 */
    private LspTool started(String mode, String initialText) throws Exception {
        LspTool tool = tool(mode);
        Files.write(file, initialText.getBytes(StandardCharsets.UTF_8));
        ToolResult hover = tool.execute(query(file));
        assertTrue(hover.output, hover.ok);
        return tool;
    }

    private static JsonObject query(Path path) {
        JsonObject o = new JsonObject();
        o.addProperty("operation", "hover");
        o.addProperty("filePath", path.toString());
        o.addProperty("line", 1);
        o.addProperty("character", 1);
        return o;
    }

    private static String command(Path trace, String mode) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String java = Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        return "\"" + java + "\" -cp \"" + System.getProperty("java.class.path") + "\" "
                + MockLspDiagServer.class.getName() + " \"" + trace + "\" " + mode;
    }

    private void content(String text) throws Exception {
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> methods(Path trace) throws Exception {
        List<String> out = new ArrayList<String>();
        if (!Files.exists(trace)) return out;
        for (String line : Files.readAllLines(trace, StandardCharsets.UTF_8)) {
            if (line.trim().isEmpty()) continue;
            JsonObject frame = JsonParser.parseString(line).getAsJsonObject();
            if (frame.has("method") && !frame.has("id")) out.add(frame.get("method").getAsString());
        }
        return out;
    }

    @Test public void freshDiagnosticsCarryTheEditedVersionNotTheEarlierOnes() throws Exception {
        LspTool lsp = started("normal", "x = 1  # DIAG_WARN\n");       // 第 1 版：1 条 Error + 1 条 Warning
        content("x = 1  # DIAG_ERROR\n");                              // 第 2 版：只有 1 条 Error

        String diagnostics = lsp.diagnosticsAfterEdit(file, 3000);

        assertTrue(diagnostics, diagnostics.contains("LSP [python] a.py"));
        assertTrue(diagnostics, diagnostics.contains("mock error v2"));
        assertFalse("第 1 版的诊断不能当成当前状态", diagnostics.contains("v1"));
        assertFalse(diagnostics, diagnostics.contains("mock warning"));
        assertTrue(diagnostics, diagnostics.startsWith("LSP [python] a.py 当前诊断：\n"));
        assertTrue(diagnostics, diagnostics.contains("\n1:3 [Error] mock error v2"));
    }

    @Test public void aCleanEditReportsAFreshNoErrorLine() throws Exception {
        LspTool lsp = started("normal", "x = 1  # DIAG_ERROR\n");       // 第 1 版有错

        String diagnostics = lsp.diagnosticsAfterEdit(file, 3000);
        // 没改磁盘：服务端手上的文本没变，没有新诊断可等
        assertEquals("", diagnostics);

        content(CLEAN);                                                 // 第 2 版改好了
        String fixed = lsp.diagnosticsAfterEdit(file, 3000);

        assertEquals("LSP [python] a.py：无错误（v2）", fixed);
        assertFalse("上一轮的错误不能残留", fixed.contains("mock error"));
    }

    @Test public void noDiagnosticsInTimeIsReportedAsUnconfirmedAndNeverAsTheOldCache() throws Exception {
        LspTool lsp = started("normal", "x = 1  # DIAG_ERROR\n");       // 第 1 版有错，这份旧诊断在缓存里
        content("x = 1  # NO_DIAG\n");                                  // 第 2 版：server 不回诊断

        long started = System.nanoTime();
        String result = lsp.diagnosticsAfterEdit(file, 300);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        assertTrue(result, result.contains("LSP [python] a.py"));
        assertTrue(result, result.contains("未收到新版本诊断"));
        assertTrue(result, result.contains("状态未确认，文件已正常编辑"));
        assertFalse("超时不能把旧缓存的错误当成当前的诊断", result.contains("mock error"));
        assertTrue("短超时要真的按时返回，实际用了 " + elapsedMs + "ms", elapsedMs < 3000);
    }

    @Test public void aToolWithoutARunningSessionReturnsNothingAndStartsNoServer() throws Exception {
        LspTool lsp = tool("normal");
        content("x = 1  # DIAG_ERROR\n");

        long started = System.nanoTime();
        String result = lsp.diagnosticsAfterEdit(file, 3000);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        assertEquals("", result);
        assertTrue("没有会话时不该等满超时，实际用了 " + elapsedMs + "ms", elapsedMs < 1000);
        assertFalse("没有会话时不能拉起 server", Files.exists(Paths.get(trace + ".launches")));
    }

    @Test public void aDiagnosticsPublishedForAnOlderVersionIsNotAccepted() throws Exception {
        LspTool lsp = started("stale-first", CLEAN);                    // 第 1 版：无诊断
        content("x = 1  # DIAG_ERROR\n");                              // 第 2 版：server 先回第 1 版的旧诊断，再回第 2 版的

        String diagnostics = lsp.diagnosticsAfterEdit(file, 3000);

        assertTrue(diagnostics, diagnostics.contains("mock error v2"));
        assertFalse("版本号对不上的旧诊断不能被当成这一版的结果", diagnostics.contains("stale diag"));
    }

    @Test public void aPublishWithoutAVersionNumberStillCountsAsFresh() throws Exception {
        LspTool lsp = started("no-version", CLEAN);                    // 第 1 版：无诊断
        content("x = 1  # DIAG_ERROR\n");                              // 第 2 版：server 回诊断但不带 version

        String diagnostics = lsp.diagnosticsAfterEdit(file, 3000);

        assertTrue(diagnostics, diagnostics.contains("mock error v2"));
        assertTrue(diagnostics, diagnostics.contains("无版本号") || diagnostics.contains("当前诊断"));
    }

    @Test public void diagnosticsAreSortedLimitedAndFlattened() throws Exception {
        LspTool lsp = started("normal", CLEAN);

        content("x = 1  # DIAG_WARN\n");                               // server 先给 Warning 再给 Error
        String mixed = lsp.diagnosticsAfterEdit(file, 3000);
        assertTrue(mixed, mixed.contains("\n2:3 [Error] mock error v2"));
        assertTrue(mixed, mixed.contains("\n4:3 [Warning] mock warning v2"));
        assertTrue("Error 排在 Warning 前面", mixed.indexOf("[Error]") < mixed.indexOf("[Warning]"));

        content("x = 1  # DIAG_MANY\n");                               // 7 条 Error：只列 5 条
        String many = lsp.diagnosticsAfterEdit(file, 3000);
        assertTrue(many, many.contains("mock error 4 v3"));
        assertFalse(many, many.contains("mock error 5 v3"));
        assertTrue(many, many.endsWith("\n…另 2 条"));

        content("x = 1  # DIAG_LONG\n");                               // 多行、超长的 message 压成一行并截断
        String longMessage = lsp.diagnosticsAfterEdit(file, 3000);
        String[] lines = longMessage.split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[1], lines[1].startsWith("1:3 [Error] 第一行 0123456789"));
        assertTrue(lines[1], lines[1].endsWith("…"));
        assertFalse(lines[1], lines[1].contains("  "));
    }

    @Test public void aLanguageWithoutAConfiguredServerIsSkipped() throws Exception {
        LspTool lsp = started("normal", CLEAN);
        Path javaFile = work.resolve("Other.java");
        Files.write(javaFile, "class Other {} // DIAG_ERROR\n".getBytes(StandardCharsets.UTF_8));
        List<String> before = methods(trace);

        assertEquals("", lsp.diagnosticsAfterEdit(javaFile, 3000));

        assertEquals("没有配置 server 的语言不发任何帧给 python 的 server", before, methods(trace));
    }

    @Test public void aFileOutsideTheWorkspaceIsNeverSentToTheServer() throws Exception {
        LspTool lsp = started("normal", CLEAN);
        Path outside = tmp.newFolder("elsewhere").toPath().resolve("b.py");
        Files.write(outside, "x = 1  # DIAG_ERROR\n".getBytes(StandardCharsets.UTF_8));
        List<String> before = methods(trace);

        assertEquals("", lsp.diagnosticsAfterEdit(outside, 3000));

        assertEquals("工作区外的文件不交给 server", before, methods(trace));
    }

    @Test public void diagnosticsArrivingAfterTheTimeoutAreNotTakenByTheNextCallUnprompted() throws Exception {
        LspTool lsp = started("delay=1200", CLEAN);                     // server 要 1.2 秒后才回诊断
        content("x = 1  # DIAG_ERROR\n");

        String late = lsp.diagnosticsAfterEdit(file, 300);
        assertTrue(late, late.contains("未收到新版本诊断"));
        // 文件没有再改：迟到的诊断不会被下一次调用当成「这次编辑的结果」报出去
        assertEquals("", lsp.diagnosticsAfterEdit(file, 3000));
    }
}
