package com.minion.core.security.bash;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 2026-12-09 审计修复（P0-1 核实时发现、审计没列）：env 和 command 在只读白名单里却没有验证器，
 * 前面加个 env X=1 就能把任何命令洗成只读、零确认执行；各验证器按空白切词、引号不去，
 * 带引号的选项和紧贴着写的短选项值认不出来。
 */
public class BashWrapperBypassTest {

    private static BashCommandAnalyzer.Analysis analyze(String command) {
        return new BashCommandAnalyzer().analyze(command);
    }

    private static void assertReadOnly(String command) {
        BashCommandAnalyzer.Analysis a = analyze(command);
        assertTrue(command + " → " + describe(a), a.readOnly);
        assertTrue(command + " 不该带告警: " + describe(a), a.findings.isEmpty());
    }

    private static void assertNotReadOnly(String command) {
        assertFalse(command + " 被当成了只读命令", analyze(command).readOnly);
    }

    private static void assertHas(String command, String check) {
        BashCommandAnalyzer.Analysis a = analyze(command);
        assertNotReadOnly(command);
        assertTrue(command + " 应有「" + check + "」告警: " + describe(a),
                a.findings.stream().anyMatch(f -> f.check.equals(check)));
        assertTrue(command + " 后台路径也要能拒: " + describe(a), a.asks());
    }

    private static String describe(BashCommandAnalyzer.Analysis a) {
        StringBuilder out = new StringBuilder("[");
        for (BashChecks.Finding f : a.findings) out.append(f.check).append(": ").append(f.reason).append("; ");
        return out.append(']').toString();
    }

    // ==================== env / command 包装 ====================

    /** 以前这些都是只读命令：首词 env / command 在白名单里，后面的命令没人看 */
    @Test public void wrappersDoNotLaunderOtherCommands() {
        for (String bad : new String[]{
                "env X=1 rm -rf x", "env GIT_EXTERNAL_DIFF=calc git diff", "env RG_PRE_HYPERREQ=1 rg --pre calc x",
                "env A=1 find . -delete", "command rm -rf x", "command sed -i s/a/b/ f", "\"env\" X=1 rm -rf x",
                "env.exe X=1 rm -rf x", "env A=1 command rm -rf x", "command -p rm -rf x", "env -- X=1 rm -rf x",
                "env -i X=1 rm -rf x"})
            assertNotReadOnly(bad);
        // 不只是「要确认」：后台子 Agent 走的是「有告警就拒」，被包住的黑名单类命令必须带告警
        assertHas("env X=1 rm -rf x", "dangerous-command");
        assertHas("command rm -rf x", "dangerous-command");
        assertHas("env A=1 command rm -rf x", "dangerous-command");
    }

    @Test public void wrappedCommandsKeepTheFindingsOfTheWrappedCommand() {
        assertHas("command git push", "git-mutating");
        assertHas("command git push", "external-effect");
        assertHas("env A=1 git -C sub diff --output=out.txt", "git-mutating");
        assertHas("env A=1 git remote add origin x", "external-effect");
        assertHas("env A=1 curl http://x", "external-effect");
        assertHas("env A=1 npm install x", "external-effect");
        assertHas("env A=1 find . -name x -delete", "find-mutating");
        assertHas("env A=1 sh -c \"calc\"", "interpreter");
        assertHas("command bash -c \"calc\"", "interpreter");
        assertHas("env A=1 xargs rm", "xargs");
        assertHas("command eval \"x=1\"", "dangerous-builtin");
        assertHas("env A=1 gawk -f x.awk f", "awk-mutating");
    }

    /** env、env X=1、command -v git 只打印信息，没有可执行的东西 */
    @Test public void envWithoutACommandAndCommandLookupsStayReadOnly() {
        for (String ok : new String[]{
                "env", "env X=1", "env X=1 Y=2", "env -i", "env -0", "env --null", "env -u X", "env --unset X", "env --unset=X",
                "env -- X=1", "env | grep PATH", "command -v git", "command -V git", "command -p -v git",
                "printenv", "printenv PATH", "type -a git", "which git"})
            assertReadOnly(ok);
    }

    /** 包装带了认不出的选项（env -S 把整条命令拼在一个字符串里）：看不到要执行什么，按要确认处理 */
    @Test public void envWithUnrecognizedOptionsAsks() {
        for (String bad : new String[]{
                "env -S \"rm -rf x\"", "env -S X=1 rm", "env -C /tmp rm -rf x", "env --chdir=/tmp rm -rf x",
                "env --debug rm -rf x", "command -- rm", "env -uX rm -rf x"})
            assertHas(bad, "dangerous-command");
    }

    /** 被包住的命令只是「不只读」（mvn test 这类）：交互路径要确认，后台路径照旧能跑，不当成黑名单命中 */
    @Test public void aWrappedCommandThatIsMerelyNotReadOnlyIsNotABlacklistHit() {
        for (String plain : new String[]{"env A=1 mvn test", "command python script.py", "env FOO=bar node app.js"}) {
            assertNotReadOnly(plain);
            assertTrue(plain + " 不该带告警: " + describe(analyze(plain)), analyze(plain).findings.isEmpty());
        }
    }

    // ==================== 去引号分词 ====================

    /** 以前按空白切词、引号不去：'--output=x' 不是任何选项的样子 */
    @Test public void optionsAreJudgedAfterUnquoting() {
        for (String bad : new String[]{
                "git diff '--output=evil.txt'", "git show '--output=x'", "git diff \"-o\" evil.txt",
                "git -C sub diff '--output=out.txt'", "git log -oout.txt", "sort '--output=out.txt'"})
            assertNotReadOnly(bad);
        // 带空格的路径还是一个参数
        assertReadOnly("git diff --stat -- \"my file.txt\"");
        assertReadOnly("git log -n 2 --grep=\"fix: thing\"");
    }

    // ==================== 输出文件 / 起外部程序的选项 ====================

    /** sort -o 的值可以紧贴着写，也可以和别的短选项串在一起；--compress-program 排序时真的会起那个程序 */
    @Test public void attachedShortOptionValuesCountAsOutputFiles() {
        for (String bad : new String[]{
                "sort -oout.txt", "sort -no out.txt", "sort -ro out.txt", "sort --o out.txt", "sort --output=out.txt",
                "sort --compress-program=calc f.txt", "sort --compress=calc f.txt",
                "file -C", "file -czC", "file --compile", "file --comp"})
            assertNotReadOnly(bad);
        for (String ok : new String[]{
                "sort f.txt", "sort -n -k 2,2 f.txt", "sort -u -t : -k1,1 f.txt", "sort -rn f.txt", "sort -k2,2n f.txt",
                "sort -S 10M f.txt", "sort --parallel=4 f.txt", "sort --sort=word f.txt", "sort -- f.txt",
                "file a.txt", "file -b --mime a.txt", "file -z a.txt", "file -m /usr/share/misc/magic a.txt",
                "file -mC:/x a.txt", "file -- f.txt"})
            assertReadOnly(ok);
    }

    // ==================== 首词归一 ====================

    /** awk.exe / gawk / nawk / git.exe 以前要确认只是因为名字不在白名单里；用户用 bash.readonlyCommands
     *  追加它们时没有验证器兜着。现在按归一后的名字走同一套验证器 */
    @Test public void exeSuffixAndAwkAliasesGetTheValidators() {
        for (String bad : new String[]{"gawk -f x.awk f", "nawk -f x.awk f", "mawk --file=x.awk f", "awk.exe -f x.awk f"})
            assertHas(bad, "awk-mutating");
        assertHas("git.exe push", "external-effect");
        assertHas("git.exe branch new-branch", "git-mutating");
        for (String ok : new String[]{
                "awk.exe 'NR==2' f", "gawk 'NR==2' f", "nawk -F: 'NR==2' f", "ls.exe -la", "git.exe status", "ipconfig.exe /all"})
            assertReadOnly(ok);
        assertNotReadOnly("ipconfig.exe /release");
    }

    /** 带路径的词不归一：同名的可执行文件放在哪儿都行，白名单只认 PATH 里按名字找出来的那一个 */
    @Test public void pathFormsAreNotWhitelisted() {
        for (String bad : new String[]{"./awk 'NR==2' f", "/usr/bin/awk 'NR==2' f", "C:/Git/usr/bin/git.exe status", ".\\sort.exe f.txt"})
            assertNotReadOnly(bad);
    }
}
