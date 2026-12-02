package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

import static org.junit.Assert.*;

/** §3.5 worktree 入口验收：Enter 建目录并切入（无 .git 时 disabled）、Exit keep/cleanup */
public class WorktreeToolsTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path gitRepo() throws Exception {
        Path repo = tmp.newFolder().toPath();
        new ProcessBuilder("git", "init", "-q")
                .directory(repo.toFile()).redirectErrorStream(true).start().waitFor();
        Files.write(repo.resolve("a.txt"), "x".getBytes("UTF-8"));
        new ProcessBuilder("git", "add", "-A").directory(repo.toFile())
                .redirectErrorStream(true).start().waitFor();
        new ProcessBuilder("git", "-c", "user.email=t@t", "-c", "user.name=t",
                "commit", "-qm", "init").directory(repo.toFile())
                .redirectErrorStream(true).start().waitFor();
        return repo;
    }

    private static JsonObject args(String json) {
        return com.google.gson.JsonParser.parseString(json).getAsJsonObject();
    }

    private static String worktreeOf(com.minion.core.tools.ToolResult in) {
        return in.output.split("\n")[0].replace("已创建并切入 worktree: ", "");
    }

    @Test public void enterSwitchesTheSessionIntoTheWorktreeAndExitRestoresIt() throws Exception {
        Path repo = gitRepo();
        Workspace ws = new Workspace(repo.toString());
        ConfirmGate gate = new ConfirmGate(
                com.minion.core.config.Config.load(tmp.newFolder().toPath()),
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        java.util.List<String> scopes = new java.util.ArrayList<String>();
        WorktreeTools tools = new WorktreeTools(ws, "session123", gate, scopes::add);   // 会话据此只记自己切入的 worktree
        WorktreeTools.EnterWorktreeTool enter = tools.new EnterWorktreeTool();
        assertTrue(enter.isEnabled());
        com.minion.core.tools.ToolResult in = enter.execute(new JsonObject());
        assertTrue(in.output, in.ok);
        assertTrue(in.output, in.output.startsWith("已创建并切入 worktree: "));
        String path = worktreeOf(in);
        Path worktree = Paths.get(path);
        assertTrue(Files.isDirectory(worktree));
        assertEquals("切入时告诉会话", java.util.Collections.singletonList(path), scopes);
        // 2026-12-02：以前只建目录不切入（外部体检报告点名）。现在当前目录就是 worktree，账本根仍是项目根
        assertTrue(ws.inWorktree());
        assertEquals(worktree.toAbsolutePath().normalize(), ws.cwd());
        assertEquals("项目根（账本、检查点、子 Agent 记录的位置）不变", repo.toAbsolutePath().normalize().toString(), ws.workDir());
        assertNull("cd 不能跑出 worktree", ws.cd(".."));
        assertEquals(worktree.toAbsolutePath().normalize(), ws.cwd());
        Files.createDirectories(worktree.resolve("src"));
        assertEquals(worktree.resolve("src").toAbsolutePath().normalize(), ws.cd("src"));
        assertEquals("空 cd 回到 worktree 根", worktree.toAbsolutePath().normalize(), ws.cd(""));
        // 已在 worktree 里不能再 Enter
        com.minion.core.tools.ToolResult again = enter.execute(args("{\"name\":\"another\"}"));
        assertFalse(again.ok);
        assertTrue(again.output.contains("要先 ExitWorktree"));
        // Exit keep：保留目录，当前目录回到项目根
        WorktreeTools.ExitWorktreeTool exit = tools.new ExitWorktreeTool();
        com.minion.core.tools.ToolResult kept = exit.execute(new JsonObject());
        assertTrue(kept.output, kept.ok);
        assertTrue(kept.output.contains("保留"));
        assertFalse(ws.inWorktree());
        assertEquals("退出时告诉会话", Arrays.asList(path, null), scopes);
        assertEquals(repo.toAbsolutePath().normalize(), ws.cwd());
        assertTrue(Files.isDirectory(worktree));
        // 再进一次（换名）后 cleanup：目录被移除
        com.minion.core.tools.ToolResult second = enter.execute(args("{\"name\":\"second\"}"));
        assertTrue(second.output, second.ok);
        assertTrue(ws.inWorktree());
        com.minion.core.tools.ToolResult cleaned = exit.execute(args("{\"cleanup\":true}"));
        assertTrue(cleaned.output, cleaned.ok);
        assertFalse(Files.exists(Paths.get(worktreeOf(second))));
        assertFalse(ws.inWorktree());
        assertEquals(repo.toAbsolutePath().normalize(), ws.cwd());
        assertEquals(Arrays.asList(path, null, worktreeOf(second), null), scopes);
        assertFalse("未 Enter 时 Exit 报错", exit.execute(new JsonObject()).ok);
    }

    /** 重启后新的工具实例没有 active，但会话恢复在 worktree 里：以 workspace 的作用域为准，仍能 Exit */
    @Test public void exitWorksAfterRestartFromTheWorkspaceScope() throws Exception {
        Path repo = gitRepo();
        Workspace ws = new Workspace(repo.toString());
        WorktreeTools first = new WorktreeTools(ws, "session123", null);
        com.minion.core.tools.ToolResult in = first.new EnterWorktreeTool().execute(new JsonObject());
        assertTrue(in.output, in.ok);
        Path worktree = Paths.get(worktreeOf(in));
        // 模拟重启：Workspace 按会话记录恢复到 worktree，工具实例是新的
        Workspace restored = new Workspace(repo.toString());
        assertTrue(restored.enterWorktree(worktree) != null);
        restored.restore(worktree.toString());
        WorktreeTools second = new WorktreeTools(restored, "session123", null);
        com.minion.core.tools.ToolResult out = second.new ExitWorktreeTool().execute(new JsonObject());
        assertTrue(out.output, out.ok);
        assertFalse(restored.inWorktree());
        assertEquals(repo.toAbsolutePath().normalize(), restored.cwd());
    }

    /** 有未提交改动：默认拒绝清理；discard=true 才丢弃（对应 Claude Code 的 discard_changes） */
    @Test public void cleanupRefusesUncommittedChangesUnlessDiscardIsAsked() throws Exception {
        Path repo = gitRepo();
        Workspace ws = new Workspace(repo.toString());
        ConfirmGate gate = new ConfirmGate(
                com.minion.core.config.Config.load(tmp.newFolder().toPath()),
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        WorktreeTools tools = new WorktreeTools(ws, "session123", gate);
        com.minion.core.tools.ToolResult in = tools.new EnterWorktreeTool().execute(new JsonObject());
        assertTrue(in.output, in.ok);
        Path worktree = Paths.get(worktreeOf(in));
        Files.write(worktree.resolve("a.txt"), "edited in worktree".getBytes("UTF-8"));
        WorktreeTools.ExitWorktreeTool exit = tools.new ExitWorktreeTool();
        com.minion.core.tools.ToolResult refused = exit.execute(args("{\"cleanup\":true}"));
        // 清不掉也照样退出 worktree（目录保留待清理）：以前这里直接返回错误、会话被留在 worktree 里，目录永久留下
        assertTrue(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("a.txt") && refused.output.contains("未能清理"));
        assertFalse("清理失败也会退出 worktree", ws.inWorktree());
        assertTrue(Files.exists(worktree));
        // 用户确认丢弃后再清：对应 discard=true
        new com.minion.core.agent.ChildTaskIsolation(repo).remove(worktree.getFileName().toString(), true);
        assertFalse(Files.exists(worktree));
        assertFalse(ws.inWorktree());
    }

    /** 无 .git：Enter 工具 disabled 且执行明确报错 */
    @Test public void nonGitWorkspaceDisabled() throws Exception {
        Path plain = tmp.newFolder().toPath();
        WorktreeTools tools = new WorktreeTools(new Workspace(plain.toString()), "s", null);
        WorktreeTools.EnterWorktreeTool enter = tools.new EnterWorktreeTool();
        assertFalse(enter.isEnabled());
        assertFalse(enter.execute(new JsonObject()).ok);
        // 未 Enter 时 Exit 报错
        assertFalse(tools.new ExitWorktreeTool().execute(new JsonObject()).ok);
    }
}
