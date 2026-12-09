package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 2026-12-10 审计 P1 #30：会话关闭时它的语言服务器要收掉。以前全库没有人调 LspTool.shutdown——每装载一个会话就多留一个
 * server 进程，一直到 JVM 退出。这里用真的 AgentLoop + 子进程里的 Mock LSP server，看 Mock 收到的报文。
 */
public class LspSessionShutdownTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 和 LspToolProtocolTest 一样：server 命令指向子进程里的 Mock（java -cp … MockLspServer trace） */
    private static String command(Path trace) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String java = Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        return "\"" + java + "\" -cp \"" + System.getProperty("java.class.path") + "\" "
                + com.minion.core.tools.dev.MockLspServer.class.getName() + " \"" + trace + "\"";
    }

    /** Mock 记下来的帧里，带方法的那些（请求与通知）的方法名，按到达顺序 */
    private static List<String> methods(Path trace) throws Exception {
        List<String> out = new java.util.ArrayList<String>();
        if (!Files.exists(trace)) return out;
        for (String line : Files.readAllLines(trace, StandardCharsets.UTF_8)) {
            if (line.trim().isEmpty()) continue;
            JsonObject frame = JsonParser.parseString(line).getAsJsonObject();
            if (frame.has("method")) out.add(frame.get("method").getAsString());
        }
        return out;
    }

    @Test public void closingTheLoopStopsItsLanguageServers() throws Exception {
        Path work = tmp.newFolder().toPath();
        Path file = work.resolve("a.py");
        Files.write(file, "x = 1\n".getBytes(StandardCharsets.UTF_8));
        Path trace = tmp.getRoot().toPath().resolve("trace.jsonl");
        Map<String, String> servers = Collections.singletonMap("python", command(trace));
        com.minion.core.tools.dev.LspTool lsp = new com.minion.core.tools.dev.LspTool(work.toString(), servers);
        ToolRegistry registry = new ToolRegistry();
        registry.register(lsp);
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()), new FakeConfirmUi(ConfirmUi.Decision.REJECT)),
                new RecordingUi(), null, new Workspace(work.toString()), Session.create(work.toString(), "same-model"));
        JsonObject hover = new JsonObject();
        hover.addProperty("operation", "hover");
        hover.addProperty("filePath", file.toString());
        try {
            assertTrue("查询成功，说明 server 起来了", lsp.execute(hover).ok);
            assertFalse("关之前没有收尾", methods(trace).contains("shutdown"));
        } finally { loop.shutdown(); }
        List<String> tail = methods(trace);
        assertEquals("会话关闭：按协议收尾（shutdown 请求、exit 通知），而且是最后两帧",
                java.util.Arrays.asList("shutdown", "exit"), tail.subList(tail.size() - 2, tail.size()));
    }
}
