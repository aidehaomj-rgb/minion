package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * 2026-12-10 复核：循环带 fileScope 时（团队成员的 coder：文件在它自己的 worktree 里，项目级状态仍在主目录），
 * 工具收发的相对路径都按 fileScope 解析。改完文件的语法诊断以前按主目录解析——查的是主目录里没改的那一份，
 * fileScope 里改坏的地方诊断不出来。
 */
public class AgentLoopFileScopeTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void editDiagnosticsForARelativePathFollowTheFileScope() throws Exception {
        Path main = tmp.newFolder("main").toPath();
        Path scope = Files.createDirectories(main.resolve("wt"));
        Files.write(Files.createDirectories(main.resolve("src")).resolve("App.java"),
                "class App {}\n".getBytes(StandardCharsets.UTF_8));          // 主目录里那份是好的
        Files.write(Files.createDirectories(scope.resolve("src")).resolve("App.java"),
                "class Broken {\n".getBytes(StandardCharsets.UTF_8));        // fileScope 里那份少了右括号
        FakeLlmClient llm = new FakeLlmClient();
        Workspace ws = new Workspace(main.toString());
        ToolRegistry tools = new ToolRegistry();
        tools.register(new Tool() {
            @Override public String name() { return "Write"; }
            @Override public String description() { return "write fixture"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return false; }
            @Override public ToolResult execute(JsonObject args) { return ToolResult.success("written"); }
        });
        AgentLoop loop = new AgentLoop(llm, tools, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(Decision.APPROVE)),
                new AgentUi() {}, null, ws, Session.create(ws.workDir(), "model"));
        loop.setFileScope(new Workspace(scope.toString()));
        try {
            ToolCall write = new ToolCall();
            write.id = "w";
            write.name = "Write";
            write.arguments = "{\"path\":\"src/App.java\",\"content\":\"class Broken {\"}";
            llm.addTurnWithTools(Collections.singletonList(write), null);
            llm.addTurn("修好了。" + AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("改 App.java");
            StringBuilder seen = new StringBuilder();
            for (FakeLlmClient.RequestRecord request : llm.requests)
                for (Message m : request.messages) seen.append(m.content).append('\n');
            assertTrue("fileScope 里改坏的文件要诊断出来（以前查的是主目录里没改的那一份）: " + seen,
                    seen.toString().contains("[编辑后自动诊断"));
        } finally {
            loop.shutdown();
        }
    }
}
