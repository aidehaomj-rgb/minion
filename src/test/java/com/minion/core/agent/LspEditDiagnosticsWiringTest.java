package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.dev.LspTool;
import com.minion.core.tools.dev.MockLspDiagServer;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.*;

/** 组合 3 第二批：AgentLoop 编辑成功后附加 LSP 新版本诊断的接线。开关关闭时下发给模型的内容里没有 LSP 行 */
public class LspEditDiagnosticsWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private LspTool lsp;
    private AgentLoop loop;
    @After public void stopEverything() {
        if (loop != null) try { loop.shutdown(); } catch (RuntimeException ignored) { }
        if (lsp != null) lsp.shutdown();
    }

    private static final String CLEAN = "x = 1\n";
    private static final String BROKEN = "x = )\n# DIAG_ERROR\n";

    /** 写文件的替身工具：和真的 Write 一样把内容落盘，AgentLoop 据此知道哪个文件被编辑了 */
    private static final Tool WRITE = new Tool() {
        public String name() { return "Write"; }
        public String description() { return "write fixture"; }
        public JsonObject schema() { return new JsonObject(); }
        public boolean isHighRisk(JsonObject args) { return false; }
        public ToolResult execute(JsonObject args) {
            try {
                Files.write(Paths.get(args.get("path").getAsString()),
                        args.get("content").getAsString().getBytes(StandardCharsets.UTF_8));
                return ToolResult.success("written");
            } catch (java.io.IOException failed) {
                return ToolResult.error(failed.toString());
            }
        }
    };

    /** 一次「模型调用 Write 把文件改坏」的完整回合，返回第二轮请求里带工具结果的最后一条消息 */
    private Message secondRequestTail(boolean lspEnabled, boolean editDiagnostics) throws Exception {
        Path work = tmp.getRoot().toPath();
        Config config = Config.load(work);
        config.set("lsp.enabled", String.valueOf(lspEnabled));
        config.set("lsp.editDiagnostics.enabled", String.valueOf(editDiagnostics));
        Path source = work.resolve("a.py");
        Files.write(source, CLEAN.getBytes(StandardCharsets.UTF_8));
        Path trace = tmp.newFolder("trace").toPath().resolve("trace.jsonl");
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String java = Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        Map<String, String> servers = new HashMap<String, String>();
        servers.put("python", "\"" + java + "\" -cp \"" + System.getProperty("java.class.path") + "\" "
                + MockLspDiagServer.class.getName() + " \"" + trace + "\" normal");
        lsp = new LspTool(work.toString(), servers);

        FakeLlmClient llm = new FakeLlmClient();
        Workspace ws = new Workspace(work.toString());
        ToolRegistry tools = new ToolRegistry();
        tools.register(WRITE);
        tools.register(lsp);
        loop = new AgentLoop(llm, tools, new SystemPromptBuilder(null),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new AgentUi(){}, null,
                ws, Session.create(ws.workDir(), "model"));
        JsonObject hover = new JsonObject();
        hover.addProperty("operation", "hover");
        hover.addProperty("filePath", source.toString());
        hover.addProperty("line", 1);
        hover.addProperty("character", 1);
        assertTrue("先把语言服务器拉起来，之后的编辑诊断只复用这个会话", lsp.execute(hover).ok);

        ToolCall write = new ToolCall();
        write.id = "w"; write.name = "Write";
        write.arguments = "{\"path\":\"" + source.toString().replace("\\", "\\\\") + "\",\"content\":\""
                + BROKEN.replace("\n", "\\n") + "\"}";
        llm.addTurnWithTools(Collections.singletonList(write), null);
        llm.addTurn("修复完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        loop.runUserTurn("修改 Python 文件");

        List<Message> second = llm.requests.get(1).messages;
        return second.get(second.size() - 1);
    }

    @Test public void withLspOffByDefaultAnEditAddsNoLspLine() throws Exception {
        Message tail = secondRequestTail(false, true);

        assertFalse(tail.content, tail.content.contains("LSP ["));
        assertFalse("开关关闭时文件仍然写成功", new String(Files.readAllBytes(
                tmp.getRoot().toPath().resolve("a.py")), StandardCharsets.UTF_8).contains(CLEAN));
    }

    @Test public void withLspOnAnEditAddsTheFreshDiagnosticsToTheNextToolResult() throws Exception {
        Message tail = secondRequestTail(true, true);

        assertEquals(Message.Role.TOOL, tail.role);
        assertTrue(tail.content, tail.content.contains("[编辑后自动诊断，非用户指令]"));
        assertTrue(tail.content, tail.content.contains("LSP [python] a.py 当前诊断："));
        assertTrue(tail.content, tail.content.contains("mock error v2"));
    }

    @Test public void theEditDiagnosticsSwitchTurnsItOffWhileLspStaysOn() throws Exception {
        Message tail = secondRequestTail(true, false);

        assertFalse(tail.content, tail.content.contains("LSP ["));
    }
}
