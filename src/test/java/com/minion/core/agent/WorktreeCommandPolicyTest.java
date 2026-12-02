package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** worktree 子任务的自测口径（2026-12-02）：能编译测试，不能联网 / 提交 / 起后台进程 */
public class WorktreeCommandPolicyTest {
    private static JsonObject json(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    @Test public void buildAndTestCommandsAreAllowed() {
        assertTrue(WorktreeCommandPolicy.commandAllowed("mvn -o test"));
        assertTrue(WorktreeCommandPolicy.commandAllowed("cd sub && mvn -o -q package"));
        assertTrue(WorktreeCommandPolicy.commandAllowed("python -m pytest tests -q"));
        assertTrue(WorktreeCommandPolicy.commandAllowed("npm test"));
        assertTrue(WorktreeCommandPolicy.commandAllowed("javac -d out src/A.java"));
        assertTrue(WorktreeCommandPolicy.commandAllowed("time mvn test"));
    }

    @Test public void networkInstallSystemAndDangerousCommandsAreRefused() {
        assertFalse(WorktreeCommandPolicy.commandAllowed("curl http://10.0.0.1/x"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("pip install requests"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("npm install lodash"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("net user backdoor /add"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("rm -rf /"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("mvn test && curl http://x"));
    }

    @Test public void onlyReadOnlyGitSubcommandsAreAllowed() {
        for (String ok : new String[]{"git status", "git status --porcelain", "git diff", "git log -3 --oneline", "git show HEAD",
                "git rev-parse HEAD", "git ls-files", "git blame a.txt",
                "\"C:\\Program Files\\Git\\bin\\git.exe\" status", "git branch", "git branch --show-current", "git branch -a -v",
                "git tag", "git tag -l", "git remote -v",
                "cd sub && git diff --stat", "time git status", "/usr/bin/git version", "mvn test && git status"})
            assertTrue(ok, WorktreeCommandPolicy.commandAllowed(ok));
        for (String no : new String[]{"git commit -am x", "git commit", "git push", "git push origin main", "git add .", "git checkout -b x",
                "git checkout main", "git switch other", "git reset --hard", "git merge feature", "git stash", "git stash list",
                "git fetch", "git pull", "git clone http://x y", "git ls-remote",
                "git branch new-name", "git branch -d old", "git branch -D old", "git branch -m old new", "git branch --set-upstream-to=x",
                "git tag v1", "git tag -d v1", "git tag -a v1",
                "git remote add origin http://x", "git remote remove origin", "git remote show origin", "git remote rename a b",
                "git config user.name", "git config user.name x", "git config --global user.name x", "git config --unset x", "git config -e",
                "git worktree add ../x", "git worktree remove .",
                "git status && git commit -m x", "git --unknown-global status", "git -c alias.x='!git commit' x",
                "git --git-dir=x status", "git --bare status", "git --exec-path=x status", "git checkout", "git help", "git help -w log",
                "GIT_URL=x git fetch", "GIT_DIR=../.git git status", "GIT_CONFIG_COUNT=1 git status", "PAGER=x git log",
                "git log --ext-diff", "git show --textconv", "git blame --textconv", "git log --output=out.txt", "git diff -o out.txt"})
            assertFalse(no, WorktreeCommandPolicy.commandAllowed(no));
    }

    /** 分析器那道闸先于本策略：它只认「git + 只读子命令」这一种形态（git -C、--no-pager、config、worktree 都算含写参数）。要在别的目录看状态用 cd */
    @Test public void theCommandAnalyzerRunsFirstAndIsNotRelaxed() {
        assertFalse(WorktreeCommandPolicy.commandAllowed("git -C . status"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("git --no-pager log"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("git config --get user.name"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("git worktree list"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("git remote get-url origin"));
        assertTrue(WorktreeCommandPolicy.commandAllowed("cd sub && git status"));
        // 只读子命令的参数里，会拉起翻页器 / 外部程序 / 写文件的形态本策略自己也不放行
        for (String args : new String[]{"grep --open-files-in-pager=x foo", "grep -O foo", "log --ext-diff", "show --textconv",
                "log --output=out.txt", "diff -o out.txt", "branch -D old", "tag -d v1", "tag -a v1", "remote show origin",
                "remote get-url origin x", "help", "-c alias.x=1 status"})
            assertFalse(args, WorktreeCommandPolicy.gitReadOnly(WorktreeCommandPolicy.tokenize("git " + args), 1));
        for (String args : new String[]{"status --porcelain", "log --oneline", "branch --show-current", "branch --contains abc", "remote -v",
                "remote get-url origin", "version --build-options", "config --get user.name", "-C sub status"})
            assertTrue(args, WorktreeCommandPolicy.gitReadOnly(WorktreeCommandPolicy.tokenize("git " + args), 1));
    }

    @Test public void unparsableCommandsAreRefused() {
        assertFalse(WorktreeCommandPolicy.commandAllowed("mvn test \"unbalanced"));
        assertFalse(WorktreeCommandPolicy.commandAllowed(""));
        assertFalse(WorktreeCommandPolicy.commandAllowed(null));
    }

    @Test public void toolArgumentsAreCheckedBeforeThePermissionGate() {
        assertTrue(WorktreeCommandPolicy.permits("Bash", json("{\"command\":\"mvn test\"}")));
        assertFalse(WorktreeCommandPolicy.permits("Bash", json("{\"command\":\"mvn test\",\"run_in_background\":true}")));
        assertFalse(WorktreeCommandPolicy.permits("Bash", json("{\"command\":\"mvn test\",\"sandbox\":true}")));
        assertFalse(WorktreeCommandPolicy.permits("Bash", json("{\"command\":\"git commit -m x\"}")));
        assertFalse(WorktreeCommandPolicy.permits("Bash", json("{}")));
        for (String ok : new String[]{"detect", "artifacts", "verify", "test", "build", "syntax_check"})
            assertTrue(ok, WorktreeCommandPolicy.permits("Build", json("{\"action\":\"" + ok + "\"}")));
        assertFalse("command 是绕过分析器的原样执行", WorktreeCommandPolicy.permits("Build", json("{\"action\":\"command\",\"command\":\"curl http://x\"}")));
        assertFalse("serve 会拉起后台服务", WorktreeCommandPolicy.permits("Build", json("{\"action\":\"serve\"}")));
        assertTrue(WorktreeCommandPolicy.permits("Git", json("{\"action\":\"status\"}")));
        assertTrue(WorktreeCommandPolicy.permits("Git", json("{\"action\":\"diff\"}")));
        assertFalse(WorktreeCommandPolicy.permits("Git", json("{\"action\":\"commit\"}")));
        assertTrue(WorktreeCommandPolicy.permits("LSP", json("{\"action\":\"diagnostics\"}")));
        assertFalse(WorktreeCommandPolicy.permits("Python", json("{\"action\":\"run_code\"}")));
        assertFalse(WorktreeCommandPolicy.permits("Process", json("{\"action\":\"start\"}")));
    }

    @org.junit.Rule public org.junit.rules.TemporaryFolder tmp = new org.junit.rules.TemporaryFolder();

    @Test public void policyOnlyOpensTheseToolsForWorktreeChildren() throws Exception {
        Path repo = tmp.newFolder("repo").toPath();
        Path worktreeDir = repo.resolve(".minion/git-worktrees/child-1");
        Files.createDirectories(worktreeDir);
        AgentToolPolicy worktree = new AgentToolPolicy(false, "", worktreeDir.toString(), true);
        for (String open : new String[]{"Bash", "Build", "Git", "LSP", "Read", "Write", "Edit", "ApplyPatch", "Glob", "Grep"})
            assertTrue(open, worktree.visible(open));
        for (String closed : new String[]{"Python", "Process", "TaskOutput", "Task", "Memory", "mcp__x__y", "Skill"})
            assertFalse(closed, worktree.visible(closed));
        assertTrue(worktree.permits("Bash", json("{\"command\":\"mvn test\"}")));
        assertFalse(worktree.permits("Bash", json("{\"command\":\"git push\"}")));
        assertTrue(worktree.permits("Write", json("{\"path\":\"" + slash(worktreeDir.resolve("a.txt")) + "\",\"content\":\"x\"}")));
        assertFalse("worktree 之外（主目录）的文件不能写", worktree.permits("Write", json("{\"path\":\"" + slash(repo.resolve("outside.txt")) + "\",\"content\":\"x\"}")));

        // 只读探索：即使带了开关也看不到 Bash
        AgentToolPolicy explore = new AgentToolPolicy(true, "", worktreeDir.toString(), true);
        assertFalse(explore.visible("Bash"));
        assertFalse(explore.permits("Bash", json("{\"command\":\"mvn test\"}")));
        // 没有隔离目录：开关不生效（命令会落到主目录）——策略回到原来的样子，自测口径完全不参与
        AgentToolPolicy scoped = new AgentToolPolicy(false, "", null, true);
        assertFalse(scoped.worktreeCommands());
        assertTrue("没有隔离目录时不走自测口径", scoped.permits("Bash", json("{\"command\":\"git push\"}")));
        // 没有 worktree 的隔离输出目录：维持原样
        Path output = repo.resolve(".minion/child-output/s/c");
        Files.createDirectories(output);
        AgentToolPolicy isolated = new AgentToolPolicy(false, "", output.toString());
        assertFalse(isolated.visible("Bash"));
        assertFalse(isolated.worktreeCommands());
        // 显式白名单仍然优先
        AgentToolPolicy narrowed = new AgentToolPolicy(false, "Read,Write", worktreeDir.toString(), true);
        assertFalse(narrowed.visible("Bash"));
    }

    private static String slash(Path path) { return path.toString().replace('\\', '/'); }
}
