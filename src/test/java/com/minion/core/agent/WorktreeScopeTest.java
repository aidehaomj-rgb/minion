package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/** 会话切入 worktree 期间的两道闸（2026-12-02，EnterWorktree 真正切换之后） */
public class WorktreeScopeTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject json(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    /** 带路径的参数用 JsonObject 拼：Windows 路径里的反斜杠拼进 JSON 字面量会是无效转义 */
    private static JsonObject pathArg(Path path) {
        JsonObject args = new JsonObject();
        args.addProperty("path", path.toString().replace('\\', '/'));
        return args;
    }

    /** 最简“写文件”工具：高危、非只读，真正落盘；相对路径按会话当前目录解析（与 WriteTool 一致） */
    private static final class FakeWrite implements Tool {
        private final Workspace workspace;
        FakeWrite(Workspace workspace) { this.workspace = workspace; }
        @Override public String name() { return "Write"; }
        @Override public String description() { return "test write"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isHighRisk(JsonObject args) { return true; }
        @Override public ToolResult execute(JsonObject args) throws Exception {
            Path target = Paths.get(args.get("path").getAsString());
            if (!target.isAbsolute()) target = workspace.cwd().resolve(target);
            target = target.toAbsolutePath().normalize();
            Files.createDirectories(target.getParent());
            Files.write(target, (args.has("content") ? args.get("content").getAsString() : "x").getBytes("UTF-8"));
            return ToolResult.success("written");
        }
    }
    private static final Tool READ = new Tool() {
        @Override public String name() { return "Read"; }
        @Override public String description() { return "test read"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject args) { return true; }
        @Override public ToolResult execute(JsonObject args) { return ToolResult.success("read"); }
    };

    /** 切入 worktree 期间：带路径的写操作只能落在 worktree 里；读主目录不受限；项目根之外（临时目录等）不受限 */
    @Test public void writesStayInsideTheWorktreeWhileEntered() throws Exception {
        Path project = tmp.newFolder("project").toPath();
        Path worktree = project.resolve(".minion/git-worktrees/wt");
        Files.createDirectories(worktree.resolve("src"));
        Files.createDirectories(project.resolve("src"));
        Workspace ws = new Workspace(project.toString());
        ToolExecutionGuard guard = new ToolExecutionGuard(ws, false);
        Tool write = new FakeWrite(ws);
        JsonObject mainFile = pathArg(project.resolve("src/main.txt"));
        JsonObject inside = pathArg(worktree.resolve("src/new.txt"));
        JsonObject relative = json("{\"path\":\"src/rel.txt\"}");
        JsonObject elsewhere = pathArg(tmp.newFolder("elsewhere").toPath().resolve("x.txt"));

        assertTrue("未切入：主目录的文件照常能写", guard.execute(write, mainFile).ok);
        assertTrue(ws.enterWorktree(worktree) != null);
        JsonObject deniedWrite = pathArg(project.resolve("src/main.txt"));
        deniedWrite.addProperty("content", "must not land");
        ToolResult denied = guard.execute(write, deniedWrite);
        assertFalse(denied.ok);
        assertTrue(denied.output, denied.output.contains("不能改主目录的文件"));
        assertEquals("被拒绝的写入没有落盘", "x", new String(Files.readAllBytes(project.resolve("src/main.txt")), "UTF-8"));
        JsonObject climbing = json("{\"path\":\"../src/main.txt\"}");
        climbing.addProperty("content", "must not land");
        assertFalse("用 .. 爬回主目录也不行", guard.execute(write, climbing).ok);
        assertEquals("x", new String(Files.readAllBytes(project.resolve("src/main.txt")), "UTF-8"));
        assertTrue(guard.execute(write, inside).ok);
        assertTrue(Files.exists(worktree.resolve("src/new.txt")));
        assertTrue("相对路径落在 worktree 里", guard.execute(write, relative).ok);
        assertTrue(Files.exists(worktree.resolve("src/rel.txt")));
        assertTrue("项目根之外不受这道闸影响", guard.execute(write, elsewhere).ok);
        assertTrue("读主目录不受限", guard.execute(READ, mainFile).ok);
        ws.exitWorktree();
        assertTrue("退出后恢复", guard.execute(write, mainFile).ok);
    }

    /** worktree 在外层 .minion 之下：登记为会话的可信根之后，文件工具不再因为 .minion 段弹敏感路径确认；worktree 内部的 .git 照旧 */
    @Test public void enteredWorktreeIsTrustedForSensitivePathPrompts() throws Exception {
        Path project = tmp.newFolder("project2").toPath();
        Path worktree = project.resolve(".minion/git-worktrees/wt");
        Files.createDirectories(worktree);
        Config config = Config.load(tmp.newFolder().toPath());   // 默认 workspace-write：工作区内的文件写入自动放行
        // FakeConfirmUi(REJECT) 只拒第一次、之后默认放行；这里每次询问都必须是拒绝
        ConfirmGate gate = new ConfirmGate(config, new ConfirmUi() {
            @Override public Decision ask(String message) { return Decision.REJECT; }
        });
        gate.setWorkspaceRoot(project);
        Tool write = new FakeWrite(new Workspace(project.toString()));
        JsonObject file = pathArg(worktree.resolve("a.txt"));
        JsonObject gitFile = pathArg(worktree.resolve(".git"));
        assertFalse("没有登记可信根：外层 .minion 段会触发敏感路径询问，被拒绝", gate.check(write, file));
        gate.setSessionWorktreeRoot(worktree);
        assertTrue(gate.check(write, file));
        assertFalse("worktree 内部的 .git 照旧敏感", gate.check(write, gitFile));
        JsonObject mainFile = pathArg(project.resolve("a.txt"));
        assertTrue("主目录自己的文件照常按 workspace-write 放行", gate.check(write, mainFile));
        gate.setSessionWorktreeRoot(null);
        assertFalse(gate.check(write, file));
    }
}
