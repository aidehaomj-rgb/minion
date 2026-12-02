package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 切入的 worktree 随会话落盘与恢复（EnterWorktree 真正切换之后，2026-12-02） */
public class AgentLoopWorktreeScopeTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private AgentLoop loop() { return loop(new Workspace(tmp.getRoot().getPath()), Session.create(tmp.getRoot().getPath(), "test-model")); }

    /** 同一项目的会话共用一个 Workspace（与 SessionManager 一致） */
    private AgentLoop loop(Workspace shared) { return loop(shared, Session.create(tmp.getRoot().getPath(), "test-model")); }

    /** 与 SessionManager 一致：loop 直接持有要恢复的那个 Session 对象（落盘的 cwd / worktree 就在它上面） */
    private AgentLoop loop(Workspace shared, Session session) {
        FakeLlmClient llm = new FakeLlmClient();
        Config config = Config.load(tmp.getRoot().toPath());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        ContextManager cm = new ContextManager(200000, 0.8, 10, llm, 0);
        return new AgentLoop(llm, new ToolRegistry(),
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"), confirm, new RecordingUi(), cm,
                shared, session);
    }

    /** 模拟 EnterWorktree / ExitWorktree 工具对会话记录的回调：会话只记自己切入的 worktree */
    private static void entered(AgentLoop loop, Path worktree) { loop.session().worktree = worktree.toString(); }
    private static void exited(AgentLoop loop) { loop.session().worktree = null; }

    @Test public void theEnteredWorktreeIsPersistedWithTheSessionAndRestoredAfterRestart() throws Exception {
        Path project = tmp.getRoot().toPath();
        Path worktree = project.resolve(".minion/git-worktrees/wt");
        Files.createDirectories(worktree.resolve("sub"));
        AgentLoop first = loop();
        assertNull(first.session().worktree);
        assertTrue(first.workspace().enterWorktree(worktree) != null);
        entered(first, worktree);
        first.workspace().cd("sub");
        first.persistSession();
        Session saved = first.session();
        assertEquals(worktree.toAbsolutePath().normalize().toString(), saved.worktree);
        assertEquals(worktree.resolve("sub").toAbsolutePath().normalize().toString(), saved.cwd);

        // 重启：新建的 loop 只带上记录，不动共用的工作区（它可能正被别的会话用着）；会话被激活 / 开始一轮时才切过去
        AgentLoop restored = loop(new Workspace(tmp.getRoot().getPath()), saved);
        restored.restoreSession(saved);
        assertFalse("装载本身不切共用的工作区", restored.workspace().inWorktree());
        assertEquals(saved.worktree, restored.session().worktree);
        restored.restoreWorktreeScope();
        assertTrue(restored.workspace().inWorktree());
        assertEquals(worktree.toAbsolutePath().normalize(), restored.workspace().worktreeRoot());
        assertEquals(worktree.resolve("sub").toAbsolutePath().normalize(), restored.workspace().cwd());
        assertEquals(saved.worktree, restored.session().worktree);

        // /new 退出 worktree
        AgentLoop fresh = loop();
        fresh.restoreSession(restored.session());
        fresh.restoreWorktreeScope();
        assertTrue(fresh.workspace().inWorktree());
        fresh.startNewSession();
        assertFalse(fresh.workspace().inWorktree());
        assertNull(fresh.session().worktree);
        assertEquals(project.toAbsolutePath().normalize(), fresh.workspace().cwd());

        // worktree 已经被清理：回到项目根，记录里的 worktree 清掉，不留一个进不去的目录
        AgentLoop stale = loop();
        saved.worktree = project.resolve(".minion/git-worktrees/removed").toString();
        saved.cwd = project.resolve(".minion/git-worktrees/removed").toString();
        stale.restoreSession(saved);
        stale.restoreWorktreeScope();
        assertFalse(stale.workspace().inWorktree());
        assertNull(stale.session().worktree);
        assertEquals(project.toAbsolutePath().normalize(), stale.workspace().cwd());
    }

    /** 同一项目的会话共用工作区：别的会话切入的 worktree 不写进自己的记录；切换会话时恢复各自的作用域；作用域被退出后记录清空 */
    @Test public void eachSessionKeepsItsOwnWorktreeScope() throws Exception {
        Path project = tmp.getRoot().toPath();
        Path worktree = project.resolve(".minion/git-worktrees/wt");
        Files.createDirectories(worktree.resolve("sub"));
        Workspace shared = new Workspace(project.toString());
        AgentLoop a = loop(shared), b = loop(shared);
        assertTrue(a.workspace().enterWorktree(worktree) != null);
        entered(a, worktree);
        a.workspace().cd("sub");
        a.persistSession();
        assertEquals(worktree.toAbsolutePath().normalize().toString(), a.session().worktree);
        // b 自己没切入过：共用的工作区此刻在 a 的 worktree 里，b 落盘时不认领 worktree（cwd 会被共用工作区带成 a 的目录）
        b.persistSession();
        assertNull("别的会话切入的 worktree 不写进自己的记录", b.session().worktree);
        assertEquals(worktree.resolve("sub").toAbsolutePath().normalize().toString(), b.session().cwd);
        // 切到 b（没有会话在跑）：恢复 b 自己的作用域——没有 worktree，当前目录是项目根，不落在 a 的 worktree 里
        b.restoreWorktreeScope();
        assertFalse(b.workspace().inWorktree());
        assertEquals(project.toAbsolutePath().normalize(), b.workspace().cwd());
        // 切回 a：a 的 worktree 与当前目录都还在
        a.restoreWorktreeScope();
        assertTrue(a.workspace().inWorktree());
        assertEquals(worktree.resolve("sub").toAbsolutePath().normalize(), a.workspace().cwd());
        // a 退出 worktree（ExitWorktree 清掉自己的记录）后落盘：记录为空
        exited(a);
        a.workspace().exitWorktree();
        a.persistSession();
        assertNull(a.session().worktree);
        // 作用域被别人退出而 a 的记录还没清：落盘时发现 worktree 已经不在了，记录一并清掉，重启不会再钻进去
        assertTrue(a.workspace().enterWorktree(worktree) != null);
        entered(a, worktree);
        shared.exitWorktree();
        a.persistSession();
        assertNull(a.session().worktree);
        AgentLoop restarted = loop();
        restarted.restoreSession(a.session());
        assertFalse(restarted.workspace().inWorktree());
    }

    /** 子 Agent 不能替会话切入 / 退出 worktree：这改的是同项目会话共用的“当前目录” */
    @Test public void childrenCannotEnterOrExitTheSessionWorktree() {
        for (String blocked : new String[]{"EnterWorktree", "ExitWorktree"}) {
            assertFalse(blocked, new AgentToolPolicy(false, "").visible(blocked));
            assertFalse(blocked, new AgentToolPolicy(false, "", "D:/repo/.minion/git-worktrees/c", true).visible(blocked));
            assertFalse(blocked, new AgentToolPolicy(true, "").permits(blocked, new com.google.gson.JsonObject()));
        }
    }
}
