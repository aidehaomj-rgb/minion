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
                "cd sub && git diff --stat", "time git status", "/usr/bin/git status", "mvn test && git status"})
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

    /** 带路径的程序名和带不带路径是同一个口径（2026-12-10 终审）。以前分析器认不出 /usr/bin/xxx，这一层先放过去，
     *  轮到本策略自己的 git 解析时只拦得住 git——/usr/bin/awk 'BEGIN{system(…)}'、/usr/bin/find . -delete、
     *  /usr/bin/sed 'e calc' f 在 worktree 子任务里都是放行的。
     *  /usr/bin/git version 也跟着变了：分析器的 git 只读子命令表里没有 version，不带路径的 git version 一直被拦，
     *  以前只有带路径的写法能绕过分析器落到本策略自己的表上 */
    @Test public void pathPrefixedProgramsFollowTheSameRule() {
        for (String ok : new String[]{"/usr/bin/git status", "/usr/bin/mvn -o test", "/usr/bin/awk '{print $1}'",
                "/usr/bin/find . -name x", "/usr/bin/sed -n '1,5p' f", "/usr/bin/rg pattern src",
                // -e 之后的数据文件不是脚本：文件名以 e / r / w 开头不算命令
                "sed -e 's/a/b/' errors.log", "sed -n -e 'p' readme.txt", "sed --ex 's/a/b/' words.txt",
                "sed -n '/x/=;p' f", "sed -n '/a[/]b/p' f"})
            assertTrue(ok, WorktreeCommandPolicy.commandAllowed(ok));
        for (String no : new String[]{"/usr/bin/git push", "/usr/bin/git version", "/usr/bin/git grep foo",
                "/usr/bin/git --git-dir=x status", "/usr/bin/git -c core.fsmonitor=calc status",
                "/usr/bin/awk -f evil.awk file", "/usr/bin/awk 'BEGIN{system(\"calc\")}'",
                "/usr/bin/find . -delete", "/usr/bin/find . -exec calc ;",
                "/usr/bin/sed 'e calc' f", "/usr/bin/sed -n 'w.bashrc' f", "/usr/bin/sed -n 'ecalc' f",
                "/usr/bin/sed -n '/HI/I e echo YES' f", "/usr/bin/sed --ex='e calc' f", "/usr/bin/sed --fi=prog.sed f",
                "/usr/bin/sed -n '/a[/]b/,/c/ e calc' f", "/usr/bin/rg --pre calc x"})
            assertFalse(no, WorktreeCommandPolicy.commandAllowed(no));
    }

    /** 分析器那道闸先于本策略。W14 起分析器认得 git 的全局选项：`git -C . status`、`git --no-pager log` 不再被当成写操作，
     *  接下来由本策略自己的 git 解析接着管——只放行只读子命令；能换仓库的 --git-dir / --work-tree 分析器放行、这里不放行；
     *  -C 的目录爬回主目录的，permits 那一层按路径拦（见 policyOnlyOpensTheseToolsForWorktreeChildren）。 */
    @Test public void theCommandAnalyzerRunsFirstAndIsNotRelaxed() {
        assertTrue(WorktreeCommandPolicy.commandAllowed("git -C . status"));
        assertTrue(WorktreeCommandPolicy.commandAllowed("git --no-pager log"));
        assertTrue(WorktreeCommandPolicy.commandAllowed("git --literal-pathspecs diff --stat"));
        assertFalse("分析器放行它，但 worktree 子任务不能换仓库", WorktreeCommandPolicy.commandAllowed("git --git-dir=x status"));
        assertFalse(WorktreeCommandPolicy.commandAllowed("git -C sub commit -m x"));
        assertFalse("awk 程序来自文件：分析器要确认，本策略就不放行", WorktreeCommandPolicy.commandAllowed("awk -f evil.awk file"));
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
        for (String closed : new String[]{"Python", "Process", "TaskOutput", "Task", "Memory", "mcp__x__y"})
            assertFalse(closed, worktree.visible(closed));
        assertTrue("W13 起子 Agent 可以只读加载技能（正文作为工具结果返回）", worktree.visible("Skill"));
        assertTrue(worktree.permits("Bash", json("{\"command\":\"mvn test\"}")));
        assertFalse(worktree.permits("Bash", json("{\"command\":\"git push\"}")));
        assertTrue(worktree.permits("Write", json("{\"path\":\"" + slash(worktreeDir.resolve("a.txt")) + "\",\"content\":\"x\"}")));
        assertFalse("worktree 之外（主目录）的文件不能写", worktree.permits("Write", json("{\"path\":\"" + slash(repo.resolve("outside.txt")) + "\",\"content\":\"x\"}")));
        // W14：分析器认得 git 的全局选项之后，-C 换目录看状态可以；爬回主目录的不行
        worktree.setMainRoot(repo.toString());
        assertTrue("在自己的 worktree 里换目录看状态", worktree.permits("Bash", json("{\"command\":\"git -C . status\"}")));
        assertFalse("git -C .. 爬回主目录", worktree.permits("Bash", json("{\"command\":\"git -C .. status\"}")));
        assertFalse(WorktreeCommandPolicy.commandAllowed("git -C .. push"));
        // 2026-12-10 审计 P1 #25：回到主目录的别的写法同样不放行
        for (String back : new String[]{"git -C.. status", "tar -C../.. -xf x.tar", "cat a >../out.txt",
                "cd sub && sed -i s/a/b/ ../../outside.txt"})
            assertFalse(back, worktree.permits("Bash", json("{\"command\":\"" + back + "\"}")));
        // 现场喂给解释器的代码口径本身不拒（后台子 Agent 没法问）；要不要确认由团队成员的口径包装决定，见 TeamRoleToolsTest
        assertTrue(worktree.permits("Bash", json("{\"command\":\"python scripts/build.py\"}")));
        assertTrue(worktree.permits("Bash", json("{\"command\":\"python -c \\\"print(1)\\\"\"}")));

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

    /** 团队成员 coder 的 worktree 在主目录下面五层；子任务的在 .minion/git-worktrees 下面。两种位置都按同一个规则算 */
    private static final String MAIN = "d:/proj";
    private static final String TEAM_WORKTREE = "d:/proj/.minion/teams/dev/worktrees/coder";
    private static final String CHILD_WORKTREE = "d:/proj/.minion/git-worktrees/child-1";

    /** 2026-12-10 审计 P1 #25：回到主目录的路径以前只认 X:/… 和开头是 .. 的词，别的写法都不弹确认就执行 */
    @Test public void pathsBackToTheMainDirectoryAreRecognisedInEveryCommonSpelling() {
        for (String touches : new String[]{
                "mvn -f../pom.xml clean",                              // 短选项粘着相对路径
                "tar -C../../../../../. -xf x.tar", "git -C.. status",
                "git diff --output=D:/proj/out.txt",                   // 长选项粘着绝对路径
                "mvn -Dbuild.directory=../../target",                  // -D 属性
                "cat pom.xml >../pom.copy", "cat pom.xml 2>>D:/proj/err.log",   // 粘着重定向符
                "ls /d/proj/src", "cp /d/proj/pom.xml .",              // Git Bash 写法的绝对路径
                "sed -i s/a/b/ ./.././../../pom.xml",                  // .. 不在开头
                "cd /d/proj && mvn clean", "cd ../.. && ls"})
            assertTrue(touches, WorktreeCommandPolicy.touchesMainDirectory(touches, TEAM_WORKTREE, MAIN));
        // 先进子目录再往上爬：按 cd 之后的目录算才是它真正改到的地方（按 worktree 根算会算到主目录上面去）
        assertTrue(WorktreeCommandPolicy.touchesMainDirectory(
                "cd src && sed -i s/a/b/ ../../../../src/App.java", CHILD_WORKTREE, MAIN));
        assertTrue(WorktreeCommandPolicy.touchesMainDirectory(
                "cd src/main && sed -i s/a/b/ ../../../../../../pom.xml", TEAM_WORKTREE, MAIN));
        // 落在 worktree 里面的不算
        assertFalse(WorktreeCommandPolicy.touchesMainDirectory("cd src/main && cat ../../x", TEAM_WORKTREE, MAIN));
        assertFalse(WorktreeCommandPolicy.touchesMainDirectory("cat ../coder/x", TEAM_WORKTREE, MAIN));
        // 从子目录往上爬过了头：爬出 worktree、落在主目录里，同样算
        assertTrue(WorktreeCommandPolicy.touchesMainDirectory("cd src/main && cat ../../../x", TEAM_WORKTREE, MAIN));
    }

    /** 自测命令的常见写法不能被误伤：误伤就是把成员 / 子任务正当的验证命令拒掉 */
    @Test public void ordinarySelfCheckCommandsAreNotMistakenForTouchingTheMainDirectory() {
        for (String fine : new String[]{
                "mvn -o test", "cd sub && mvn -o -q package", "cd sub && ls ..", "cd sub && cd .. && ls",
                "npm test 2>&1 | tail -20", "mvn test > build.log", "mvn test >build.log", "mvn test >sub/build.log",
                "mvn test > /dev/null", "cat pom.xml > /dev/null",
                "git status && git diff --stat", "git -c core.quotepath=false status", "git log --oneline -n 5",
                "git diff main...feature", "git log HEAD~3..HEAD", "echo a..b", "grep -rn foo --include=*.java .",
                "mvn -Dfile.encoding=UTF-8 test", "ls /usr/bin", "cut -d/ -f1 pom.xml", "tr '/' '_'",
                "python -c \"import os; os.remove('../../x')\"",              // 代码里的 ../../x 不是命令行上的路径
                "cd \"$HOME\" && ls src", "cd $HOME && ls", "cd"})
            assertFalse(fine, WorktreeCommandPolicy.touchesMainDirectory(fine, TEAM_WORKTREE, MAIN));
        // 当前目录不知道之后，往上爬的路径同样不知道会爬到哪：按会碰主目录处理
        assertTrue(WorktreeCommandPolicy.touchesMainDirectory("cd && cat ../x", TEAM_WORKTREE, MAIN));
        assertTrue(WorktreeCommandPolicy.touchesMainDirectory("cd - && cat ../../x", TEAM_WORKTREE, MAIN));
    }

    /** 现场喂给解释器的代码：命令分析器看不到里面做了什么 */
    @Test public void codeFedToAnInterpreterOnTheCommandLineIsRecognised() {
        for (String inline : new String[]{
                "python -c \"print(1)\"", "python3 -c 'import os'", "py -3 -c \"x=1\"", "python -cprint(1)", "python -B -c \"x\"",
                "python", "python -", "cat build.py | python", "python <<'EOF'\nimport os\nEOF",
                "nohup python -c \"x\"", "timeout 60 python -c \"x\"", "env PYTHONPATH=. python -c \"x\"", "FOO=1 python -c \"x\"",
                "node -e \"console.log(1)\"", "node -e\"1\"", "node --eval=1+1", "node -p \"1+1\"",
                "perl -e 'print 1'", "perl -ne 'print if /x/' file.txt", "perl -Ilib -e 'print 1'",
                "ruby -e 'puts 1'", "php -r 'echo 1;'", "mvn test && python -c \"x\""})
            assertTrue(inline, WorktreeCommandPolicy.inlineCode(inline));
        for (String file : new String[]{
                "python build.py", "python -u x.py", "python -m pytest tests -q", "python3 scripts/build.py --out target",
                "node server.js", "perl script.pl", "perl -c script.pl", "ruby spec.rb", "php index.php",
                "python --version", "python -V", "node --version", "perl -v",
                "mvn -o test", "git status", "echo \"python -c x\"", "python x.py --opt-c"})
            assertFalse(file, WorktreeCommandPolicy.inlineCode(file));
        assertTrue("解析不了的按有内联代码处理", WorktreeCommandPolicy.inlineCode("python -c \"unbalanced"));
        assertFalse(WorktreeCommandPolicy.inlineCode(null));
        assertFalse(WorktreeCommandPolicy.inlineCode(""));
    }

    /** 2026-12-10 复核：node --eval 永远认不出来（拼出了三个横线）；-c 跟在带值的 -W / -X 后面、或和别的短选项串在一起
     *  被当成「后面是脚本文件」；包装再套 command / time、env 的赋值名字不合法时都看不到里面的解释器 */
    @Test public void inlineCodeIsRecognisedBehindOptionValuesAttachedFlagsAndMoreWrappers() {
        for (String inline : new String[]{
                "python -W ignore -c \"x\"", "python -Wignore -c \"x\"", "python -uc \"x\"", "python -uc\"x\"", "python -Bc \"x\"",
                "python -X faulthandler -c \"x\"", "python -W error -X dev -c \"x\"",
                "node --eval \"1+1\"", "node --eval=1+1", "node --print \"1\"", "node -pe \"1\"", "node -e\"1\"",
                "env a-b=1 python -c \"x\"", "command python -c \"x\"", "env A=1 command python -c \"x\"",
                "time python -c \"x\"", "builtin python -c \"x\""})
            assertTrue(inline, WorktreeCommandPolicy.inlineCode(inline));
        for (String file : new String[]{
                "python -W ignore x.py", "python -u x.py", "python -Wignore -m pytest", "python --check-hash-based-pycs always x.py",
                "node server.js", "node --check server.js", "node --use-strict server.js", "node -v", "php -S localhost:8000",
                "command python x.py", "env a-b=1 python x.py"})
            assertFalse(file, WorktreeCommandPolicy.inlineCode(file));
    }

    /** 2026-12-10 复核：cd 出了 worktree（cd ../../..）之后，不带 .. 的相对路径也落在主目录里；
     *  以前一律当成「留在当前目录下面」放过 */
    @Test public void relativePathsAfterLeavingTheWorktreeAreResolvedFromWhereCdWent() {
        for (String touches : new String[]{
                "cd ../../.. && sed -i s/a/b/ src/App.java",       // 子任务的 worktree 往上三层就是主目录
                "cd ../../.. && mvn -o clean",
                "cd .. && rm -rf x",                               // 往上一层还在主目录里（.minion 下）
                "cd ../.. && sed -i s/a/b/ other-job/pom.xml"})
            assertTrue(touches, WorktreeCommandPolicy.touchesMainDirectory(touches, CHILD_WORKTREE, MAIN));
        // 出去之后落的地方不在主目录里：不算
        assertFalse(WorktreeCommandPolicy.touchesMainDirectory("cd /c/other && sed -i s/a/b/ src/App.java", CHILD_WORKTREE, MAIN));
        assertFalse(WorktreeCommandPolicy.touchesMainDirectory("cd /c/other && mvn -o test", CHILD_WORKTREE, MAIN));
    }

    private static String slash(Path path) { return path.toString().replace('\\', '/'); }
}
