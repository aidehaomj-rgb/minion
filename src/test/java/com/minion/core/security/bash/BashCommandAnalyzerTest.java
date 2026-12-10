package com.minion.core.security.bash;

import org.junit.Test;

import com.google.gson.JsonObject;
import java.util.List;

import static org.junit.Assert.*;

/**
 * W14 Bash 分析器纠偏（开发说明验收：`git -C sub status` 放行、`awk -f evil.awk` 拦截）。
 * 以前 git 只看第 2 个 token，前面带全局选项的只读命令全被判成写操作；awk 只要首词是 awk 就算只读，
 * 程序来自文件、程序里起进程都没人看。
 */
public class BashCommandAnalyzerTest {
    private final BashCommandAnalyzer analyzer = new BashCommandAnalyzer();

    private static void assertReadOnly(String command) {
        BashCommandAnalyzer.Analysis a = new BashCommandAnalyzer().analyze(command);
        assertTrue(command + " → " + describe(a), a.readOnly);
        assertTrue(command + " 不该带告警: " + describe(a), a.findings.isEmpty());
    }

    private static void assertIntercepted(String command, String check) {
        BashCommandAnalyzer.Analysis a = new BashCommandAnalyzer().analyze(command);
        assertFalse(command + " 被当成了只读命令", a.readOnly);
        assertTrue(command + " 应当要确认: " + describe(a), a.asks());
        assertTrue(command + " 应有「" + check + "」告警: " + describe(a),
                a.findings.stream().anyMatch(f -> f.check.equals(check)));
    }

    private static String describe(BashCommandAnalyzer.Analysis a) {
        StringBuilder out = new StringBuilder(a.kind.name()).append(" [");
        for (BashChecks.Finding f : a.findings) out.append(f.check).append(": ").append(f.reason).append("; ");
        return out.append(']').toString();
    }

    // ==================== git：全局选项之后再定位子命令 ====================

    @Test public void readOnlyGitCommandsWithGlobalOptionsAreLetThrough() {
        for (String ok : new String[] {
                "git -C sub status", "git -C sub log --oneline -n 5", "git -Csub diff --stat", "git -C sub -C deeper status",
                "git --no-pager diff", "git -P diff --stat", "git --literal-pathspecs diff -- a.txt",
                "git --no-optional-locks status --porcelain", "git --no-replace-objects log -n 1", "git -C sub remote -v",
                "git -C sub branch", "git -C sub --literal-pathspecs blame a.txt"})
            assertReadOnly(ok);
        com.minion.core.tools.BashTool bash = new com.minion.core.tools.BashTool(
                new com.minion.core.tools.Workspace(System.getProperty("java.io.tmpdir")));
        JsonObject status = new JsonObject();
        status.addProperty("command", "git -C sub status");
        assertFalse("BashTool 不再把它当高危操作", bash.isHighRisk(status));
        status.addProperty("command", "git --no-pager diff --stat");
        assertFalse(bash.isHighRisk(status));
        status.addProperty("command", "git -C sub push");
        assertTrue("写操作照旧是高危", bash.isHighRisk(status));
    }

    @Test public void globalGitOptionsDoNotLaunderMutatingSubcommands() {
        for (String bad : new String[] {
                "git -C sub push", "git -C sub reset --hard", "git -Csub commit -m x", "git --no-pager commit -m x",
                "git --git-dir=.git fetch", "git --literal-pathspecs checkout -- a.txt", "git -C sub clean -fd",
                "git -C sub branch new-branch", "git -C sub tag v9", "git -C sub remote add origin x", "git -C sub merge feature"})
            assertIntercepted(bad, "git-mutating");
    }

    @Test public void theReasonNamesTheRealSubcommand() {
        List<BashChecks.Finding> findings = analyzer.analyze("git -C sub push").findings;
        assertTrue(findings.toString(), findings.stream().anyMatch(f -> f.check.equals("external-effect") && f.reason.contains("push")));
        assertTrue(describe(analyzer.analyze("git -C sub remote -v")), analyzer.analyze("git -C sub remote -v").findings.isEmpty());
        assertReadOnly("git -C sub remote -v");
        // remote add 是改 git 配置：照旧两处都报，理由里说的是真正的子命令
        assertIntercepted("git -C sub remote add origin x", "git-mutating");
        assertIntercepted("git -C sub remote add origin x", "external-effect");
    }

    @Test public void optionsThatInjectConfigurationOrChangeProgramLookupStayNonReadOnly() {
        for (String bad : new String[] {
                "git -c core.quotepath=false status", "git -c alias.status=cc status",
                "git --exec-path=/tmp/evil status", "git --exec-path status", "git --namespace=x status", "git --bare status",
                "git -p log", "git --paginate log"})
            assertIntercepted(bad, "git-mutating");
        assertReadOnly("git");          // 裸 git 与只有全局选项的 git：只打印用法，没有可执行的东西
        assertReadOnly("git -C sub");
    }

    @Test public void diffFlagsAfterGlobalOptionsAreStillChecked() {
        assertIntercepted("git -C sub diff --output=out.txt", "git-mutating");
        assertIntercepted("git --no-pager diff -o out.txt", "git-mutating");
        assertReadOnly("git -C sub diff --cached --stat");
    }

    /** 2026-12-10 复核（待定 #19）：--git-dir / --work-tree 让 git 去读别的目录里的仓库，那份配置里的
     *  core.fsmonitor / diff.external / 过滤器会让「只读」子命令去跑程序。本作新建非 .git 目录里的文件是零确认的，
     *  模型可以先写一个假仓库再这样用。只读放行里不再跳过它们（以前这三条是只读命令） */
    @Test public void gitDirAndWorkTreeAreNoLongerSkippedWhenLookingForTheSubcommand() {
        for (String bad : new String[] {
                "git --git-dir=.git --work-tree=. status", "git --git-dir .git status", "git --work-tree=. rev-parse HEAD",
                "git -C sub --git-dir=/tmp/fake status", "env A=1 git --git-dir=/tmp/fake status", "git --work-tree . diff --stat"})
            assertIntercepted(bad, "git-mutating");
    }

    /** 同上，后台子 Agent 那条路（只拦带告警的）：能带来别处配置、改程序查找路径的全局选项一律带告警。
     *  -c 更直接——不用写任何文件就能让 git 跑程序：git -c core.fsmonitor=calc status */
    @Test public void globalOptionsThatBringInOutsideConfigCarryAWarning() {
        for (String bad : new String[] {
                "git --git-dir=/tmp/fake status", "git --git-dir /tmp/fake --work-tree=. status", "git --work-tree=. status",
                "git -c core.fsmonitor=calc status", "git -calias.status=x status", "git --config-env=core.x=ENV status",
                "git --exec-path=/tmp/evil log", "git --exec-path log"})
            assertIntercepted(bad, "external-effect");
        // 告警里说的是真正的子命令，不是那个全局选项
        assertTrue(reasonOf("git --git-dir=/tmp/fake push").contains("push"));
        assertTrue(reasonOf("git -c x=y push").contains("push"));
        // 带值的选项连值一起跳过：-C 的值长得像选项也不算
        assertReadOnly("git -C sub status");
        assertReadOnly("git -C -- status");
    }

    private static String reasonOf(String command) {
        for (BashChecks.Finding f : new BashCommandAnalyzer().analyze(command).findings)
            if (f.check.equals("external-effect")) return f.reason;
        return "";
    }

    /** 2026-12-10 复核 P0：这三条都在只读白名单里、没有验证器管，零确认执行 */
    @Test public void optionsThatRunOtherProgramsAreNotReadOnly() {
        for (String bad : new String[] {
                "rg --pre calc x", "rg --pre=calc x", "rg --pre calc -- path", "rg pattern --pre calc",
                "rg --hostname-bin calc --json x", "rg --hostname-bin=calc x", "rg -z pattern x", "rg -nz pattern x",
                "env RG=1 rg --pre calc x", "command rg --pre calc x"})
            assertIntercepted(bad, "external-effect");
        for (String ok : new String[] {
                "rg pattern src", "rg -n pattern src", "rg -i -l pattern", "rg --count pattern",
                "rg -e x -e y f", "rg -tz f", "rg -gz f", "rg --pre-glob='*.x' pattern", "rg -- --pre"})
            assertReadOnly(ok);
    }

    /** 同上：uniq in out 的第二个操作数是输出文件；git help <topic>、git <子命令> --help 会去开 man / 浏览器 */
    @Test public void outputOperandAndHelpViewerAreNotReadOnly() {
        for (String bad : new String[] {
                "uniq in.txt out.txt", "uniq -c in.txt out.txt", "uniq -f 2 in.txt out.txt", "uniq -- a b",
                "uniq a.txt b.txt c.txt", "uniq --unknown x", "uniq -x", "uniq --output=x",
                "git help git", "git help commit", "git help -m git", "git help --web git", "git help -a git",
                "git status --help", "git log --help", "git -C sub diff --help", "git --no-pager status --help",
                "git diff --hel", "env A=1 git help git", "command git status --help"})
            assertNotReadOnly(bad);
        for (String ok : new String[] {
                "uniq", "uniq in.txt", "uniq -c in.txt", "uniq -c -d -i -u -z in.txt", "uniq -f 2 in.txt",
                "uniq -s 3 -w 5 in.txt", "uniq --skip-fields=2 --skip-chars=3 --check-chars=5 in.txt",
                "uniq -Dall-repeated in.txt", "uniq --all-repeated=separate in.txt", "uniq --group=word in.txt", "uniq -",
                "git help", "git help -a", "git help --all", "git help -c", "git help -g --guides",
                "git status -h", "git status", "git -C sub log --oneline -n 5"})
            assertReadOnly(ok);
    }

    private static void assertNotReadOnly(String command) {
        assertFalse(command + " 被当成了只读命令", new BashCommandAnalyzer().analyze(command).readOnly);
    }

    // ==================== awk ====================

    /** 开发说明验收项：awk -f evil.awk 拦截 */
    @Test public void awkProgramsThatComeFromAFileAreIntercepted() {
        assertIntercepted("awk -f evil.awk file", "awk-mutating");
        for (String bad : new String[] {
                "awk --file evil.awk file", "awk -fevil.awk file", "awk --file=evil.awk file", "awk -E prog.awk file",
                "awk --exec prog.awk file", "awk -i lib.awk file", "awk --include lib.awk file", "awk --include=lib.awk file",
                "awk 'NR>1' -f evil.awk", "awk -F: -f evil.awk file"}) {
            assertIntercepted(bad, "awk-mutating");
            assertTrue(bad + " → " + problem(bad), problem(bad).contains("程序来自文件"));   // 是按“程序来自文件”拦的，不是碰巧撞上别的规则
        }
    }

    /** 分析器层面能算只读的 awk：程序里连 > 都不能有（引号里的 > 也按重定向处理，这是原有的保守口径），
     *  所以这里都是 == / && 这类；带 > 的比较在验证器自己的测试里 */
    @Test public void plainAwkFiltersStayReadOnly() {
        for (String ok : new String[] {
                "awk -F: 'NR==2' /etc/hosts", "awk 'NR==2' file", "awk -v x=1 'NR==2' file", "awk --field-separator=, 'NR==2' f",
                "awk --assign x=1 'NR==2' f", "awk -F : 'NR==2' f", "awk -b 'NR==2' f", "awk --posix 'NR==2' f", "awk -S 'NR==2' f",
                "awk -- 'NR==2' f", "awk 'NR==2 && NF==3' f", "awk 'NR==2' a.txt b.txt c.txt", "awk 'NF==2' file"})
            assertReadOnly(ok);
    }

    @Test public void optionsOutsideTheAllowlistAreIntercepted() {
        assertIntercepted("awk --unknown 'NR>1' file", "awk-mutating");
        assertIntercepted("awk -m1 'NR>1' file", "awk-mutating");
        assertIntercepted("awk --dump-variables=vars.txt 'NR>1' file", "awk-mutating");
        assertIntercepted("awk --profile 'NR>1' file", "awk-mutating");
    }

    private static String problem(String sub) { return BashCommandAnalyzer.AwkValidator.failure(sub); }

    private static void assertRefused(String sub, String reasonPart) {
        String reason = problem(sub);
        assertNotNull("应当拦下: " + sub, reason);
        assertTrue(sub + " → " + reason, reason.contains(reasonPart));
    }

    @Test public void theValidatorOnlyJudgesTheProgramNotTheDataFiles() {
        assertNull(problem("awk -F: 'NR>1' /etc/hosts"));
        assertNull(problem("awk '$3 > 100' file"));                       // 比较不是重定向
        assertNull(problem("awk '{ if (a > b) print \"a>b\" }' file"));    // 字符串里的 > 不算，print 里没有 >
        assertNull(problem("awk '$1 == \"x\" || $2 == \"y\"' file"));      // || 是逻辑或
        assertNull(problem("awk 'NR>1' pipe|name.txt"));                   // 文件名不是程序
        assertNull(problem("awk 'NR>1' system.log"));                      // 文件名不是程序
        assertNull(problem("awk 'NR>1 # system of record' file"));         // 注释不算
        assertNull(problem("awk '{printf \"%s\\n\", $1}' file"));
        assertNull(problem("awk 'NR>1 { print }' file"));                  // 只有一层括号里的 print，后面没有 >
        assertNull(problem("awk 'END { print \"done\" }' file"));
        assertNull(problem("awk '{print $1} NR>3 && NF<5' file"));
        assertNull(problem("awk '{ a = 5 } { print a }' file"));
    }

    @Test public void theValidatorCatchesWritingPipesAndCommandExecutionInTheProgram() {
        assertRefused("awk '{print $1 > \"out\"}' file", "重定向");
        assertRefused("awk '{print $1 >> \"out\"}' file", "重定向");
        assertRefused("awk '{printf \"%d\\n\", $1 > \"out\"}' file", "重定向");
        assertRefused("awk '{print $1 | \"sort\"}' file", "管道");
        assertRefused("awk '{print $1 |& \"cat\"}' file", "管道");
        assertRefused("awk '\"cmd\" | getline' file", "getline");
        assertRefused("awk 'BEGIN{while((getline line < \"hosts\")>0)print}' file", "getline");
        assertRefused("awk 'BEGIN{while((getline line < \"/etc/passwd\")>0)print}' file", "斜杠");   // 字符串里的斜杠同样按不认识处理
        assertRefused("awk 'BEGIN{system(\"ls\")}' file", "system");
        assertRefused("awk \"BEGIN{system(\\\"ls\\\")}\" file", "system");           // 双引号包着、里面转义了引号
        assertRefused("awk 'BEGIN{ @include \"lib.awk\" }' file", "@");
        assertRefused("awk 'BEGIN{f=\"system\"; @f(\"ls\")}' file", "@");            // gawk 间接调用
        // 换行不结束 print 语句：下面三条在 awk 里都是往文件里写
        assertRefused("awk '{print \"a\" ||\n \"b\" > \"out\"}' file", "重定向");
        assertRefused("awk '{printf \"%s\",\n $1 > \"out\"}' file", "重定向");
        assertRefused("awk '{print (\n a ) > \"out\"}' file", "重定向");
        // 正则字面量能藏住分号、# 和引号：带斜杠的程序只有「全是正则字面量」那一种认，其余都拦（BashGitAwkBypassTest）
        assertRefused("awk '{print $1 == /a;b/ > \"out\"}' file", "斜杠");
        assertRefused("awk '{print /a>b/}' file", "斜杠");
    }

    @Test public void aHarmlessProgramInBracesIsStillNotReadOnlyBecauseBracesAreOutOfScope() {
        // 带 { } 的 awk 程序本来就不在只读范围里；验证器本身放行它，最终结论仍然不是只读
        assertNull(problem("awk '{print $1}' file"));
        assertFalse("带花括号的程序不可能是只读命令", analyzer.analyze("awk '{print $1}' file").readOnly);
        assertFalse("带 $ 的程序同样", analyzer.analyze("awk '{print $NF}' file").readOnly);
    }

    @Test public void aPrintStatementIsRecognizedWithOrWithoutSpaces() {
        assertRefused("awk '{print> \"out\"}' file", "重定向");
        assertRefused("awk '{printf> \"out\"}' file", "重定向");
        assertRefused("awk '{print >>\"out\"}' file", "重定向");
        assertRefused("awk '{printf \"%s\", $1>\"out\"}' file", "重定向");
        assertNull(problem("awk '{sprintf(\"%s\", a)}' file"));       // sprintf / fprintf 的名字里没有独立的 print
        assertNull(problem("awk '{printed = 1}' file"));
        assertNull(problem("awk '{print}' file"));
    }

    @Test public void theValidatorIgnoresCommandsThatAreNotAwk() {
        assertNull(problem("grep -f pattern file"));
        assertNull(problem(""));
        assertNull(problem("gawk 'NR>1' file"));
    }

    @Test public void argumentSplittingFollowsShellQuoting() {
        assertEquals(java.util.Arrays.asList("awk", "-F:", "NR>1", "/etc/hosts"), BashCommandAnalyzer.AwkValidator.splitArgs("awk -F: 'NR>1' /etc/hosts"));
        assertEquals(java.util.Arrays.asList("awk", "NR > 1 # x", "a b.txt"), BashCommandAnalyzer.AwkValidator.splitArgs("awk \"NR > 1 # x\" \"a b.txt\""));
        assertEquals(java.util.Arrays.asList("awk", "BEGIN{print \"x\"}"), BashCommandAnalyzer.AwkValidator.splitArgs("awk \"BEGIN{print \\\"x\\\"}\""));
    }
}
