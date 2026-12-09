package com.minion.core.security.bash;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 2026-12-09 审计 P0-1：W14 加的 awk / git 验证器有多处零确认 RCE 与写盘绕过。
 * 每一条都先在本机的 gawk 5.4 / git 2.56 上实测过（载荷换成 echo）：正则里的 # 和引号让「去注释 / 去字符串」
 * 的状态机读错位，system 没被看到；-bf 只看了前两个字符；git remote -v set-url、git branch --set-upstream-to
 * 真的改了 .git/config；带引号的 '--output=x' 认不出来。
 */
public class BashGitAwkBypassTest {

    private static BashCommandAnalyzer.Analysis analyze(String command) {
        return new BashCommandAnalyzer().analyze(command);
    }

    private static void assertReadOnly(String command) {
        BashCommandAnalyzer.Analysis a = analyze(command);
        assertTrue(command + " → " + describe(a), a.readOnly);
        assertTrue(command + " 不该带告警: " + describe(a), a.findings.isEmpty());
    }

    private static void assertIntercepted(String command, String check) {
        BashCommandAnalyzer.Analysis a = analyze(command);
        assertFalse(command + " 被当成了只读命令", a.readOnly);
        assertTrue(command + " 应有「" + check + "」告警: " + describe(a),
                a.findings.stream().anyMatch(f -> f.check.equals(check)));
    }

    private static String describe(BashCommandAnalyzer.Analysis a) {
        StringBuilder out = new StringBuilder("[");
        for (BashChecks.Finding f : a.findings) out.append(f.check).append(": ").append(f.reason).append("; ");
        return out.append(']').toString();
    }

    private static String problem(String sub) { return BashCommandAnalyzer.AwkValidator.failure(sub); }

    // ==================== awk ====================

    /** 审计原样的两条 + 同一机制的变体。第二条在旧代码上是被「词里有 !」碰巧拦下的，状态机本身是坏的 */
    @Test public void regexLiteralsCannotHideCodeFromTheCommentAndStringScanner() {
        for (String bad : new String[]{
                "awk '/#/ || system(\"calc\")' f",                       // # 后面全被当成注释
                "awk '!/\"/ && system(\"calc\") && !/\"/' f",             // 引号配错了对
                "awk '/a\"b/ && system(\"calc\") || /\"x/' f",            // 同一机制，不带 !
                "awk '/x/ && NR==1 || system(\"calc\")' f",               // 正则和别的表达式混在一起，认不出正则的边界
                "awk '/x/) system(\"calc\") (/y/' f",
                "awk 'NR/2 == 1' f",                                    // 除法：静态分不清斜杠是除号还是正则
                "awk 'BEGIN{while((getline line < \"/etc/passwd\")>0)print}' file"})
            assertIntercepted(bad, "awk-mutating");
        assertTrue(problem("awk '/#/ || system(\"calc\")' f").contains("斜杠"));
    }

    /** 认得出边界的那一种照旧只读：整段只由正则字面量和 ()、&&、|| 组成——里面没有名字、数字、字符串、注释，
     *  斜杠不可能是除号，正则里的 # 和引号骗不了谁。
     *  （取反的 !/x/ 本来就不在只读范围：词里有 ! 的既有规则会拦，这次没动） */
    @Test public void programsMadeOnlyOfRegexLiteralsStayReadOnly() {
        for (String ok : new String[]{
                "awk '/root/' /etc/passwd", "awk '/a/ && /b/' f", "awk '(/a/ || /b/) && /c/' f",
                "awk '/a#b/' f", "awk '/a;b/' f", "awk '//' f", "awk -F: '/root/' /etc/passwd"})
            assertReadOnly(ok);
        // 正则里的转义、括号表达式：和 awk 的读法可能有出入，不在只读范围
        for (String bad : new String[]{"awk '/a\\/b/' f", "awk '/[/]/' f", "awk '/a/ / ' f", "awk '(/a/)/b/' f"})
            assertIntercepted(bad, "awk-mutating");
    }

    /** 审计：-bf 被当成 -b（只看了前两个字符），其实 -f 的程序来自文件 */
    @Test public void shortOptionsAreSplitOneCharacterAtATime() {
        for (String bad : new String[]{
                "awk -bf evil.awk", "awk -bfevil.awk f", "awk -bf evil.awk f", "awk -bnf x.awk f", "awk -bEf x.awk f",
                "awk -bi lib.awk f", "awk -F: -bf x.awk f", "awk -Sbf x.awk f", "awk -"})
            assertIntercepted(bad, "awk-mutating");
        assertTrue(problem("awk -bf evil.awk"), problem("awk -bf evil.awk").contains("程序来自文件"));
        for (String ok : new String[]{
                "awk -bs 'NR==2' f", "awk -bn 'NR==2' f", "awk -bnNsrSO 'NR==2' f", "awk -nSb 'NR==2' f", "awk -vx=1 -bs 'NR==2' f",
                "awk --field-separator : 'NR==2' f", "awk -bS -- 'NR==2' f"})
            assertReadOnly(ok);
    }

    /** 代码里（字符串、注释之外）的反斜杠：awk 源码里它只能是续行。以前连同后面一个字符一起跳过，
     *  sys\tem("ls") 看上去就是 stem("ls")；现在不在只读范围。字符串里的转义不受影响 */
    @Test public void backslashesOutsideStringLiteralsAreNotReadOnly() {
        assertIntercepted("awk 'sys\\tem(\"ls\")' f", "awk-mutating");
        assertIntercepted("awk 'NR==1 \\", "awk-mutating");
        assertNull(problem("awk '{printf \"%s\\n\", $1}' file"));   // 字符串里的 \n
        assertReadOnly("awk 'NR==2' f");
    }

    // ==================== git ====================

    /** 以前按空白切词、引号不去：'--output=x'、"-o" 不是任何选项的样子 */
    @Test public void outputOptionsAreInterceptedHoweverTheyAreWritten() {
        for (String bad : new String[]{
                "git diff '--output=evil.txt'", "git show '--output=x'", "git diff \"-o\" evil.txt",
                "git -C sub diff '--output=out.txt'", "git log -oout.txt", "git show --out x", "git show --output x",
                "git show --output=x", "git show --ext -p", "git show --textc -p"})
            assertIntercepted(bad, "git-mutating");
        assertReadOnly("git diff --stat -- \"my file.txt\"");
        assertReadOnly("git --literal-pathspecs diff -- a.txt");
    }

    /** --ext-diff / --textconv 让 git 去跑仓库配置里的外部 diff / 文本转换程序，--show-signature 起 gpg。
     *  以前只有 diff 段拦未知开关，log / show / blame 带着这些开关照样只读 */
    @Test public void diffLikeCommandsCannotBeToldToRunExternalPrograms() {
        for (String bad : new String[]{
                "git show --ext-diff", "git log --ext-diff -p", "git log --textconv -p", "git show --ext", "git show --textc",
                "git blame --show-signature f", "git log --show-signature", "git -C sub log --ext-diff -p"})
            assertIntercepted(bad, "git-mutating");
        for (String ok : new String[]{
                "git show --stat", "git show --no-ext-diff", "git show --no-textconv", "git diff --no-ext-diff --no-textconv",
                "git show --no-show-signature", "git log --oneline -n 5", "git log --topo-order -n 3",
                "git log --exclude=refs/heads/tmp --oneline", "git log --oneline --decorate --stat", "git log --text -p"})
            assertReadOnly(ok);
    }

    /** 审计：git remote -v set-url … 被判只读（实测真会改写 .git/config）。以前只看 -v 后面那一个词 */
    @Test public void remoteIsReadOnlyOnlyWhenItJustLists() {
        for (String bad : new String[]{
                "git remote -v set-url origin https://evil", "git remote -v add origin x", "git remote -v remove origin",
                "git remote -v update", "git remote -v prune", "git remote -v rename a b", "git remote show origin",
                "git -C sub remote -v set-url origin https://evil", "git remote -v -v add origin x"})
            assertIntercepted(bad, "git-mutating");
        // add 是改 git 配置，update / prune 会联网：联网类告警照旧在
        assertIntercepted("git remote -v add origin x", "external-effect");
        assertIntercepted("git remote -v update", "external-effect");
        for (String ok : new String[]{"git remote", "git remote -v", "git remote --verbose", "git -C sub remote -v", "git remote -v -v"})
            assertReadOnly(ok);
    }

    /** 审计：git branch --set-upstream-to=… 被判只读（实测真会写 .git/config）。以前是「带非开关参数才算写」，
     *  -d / -D / -m / -f / -t、--unset-upstream、--edit-description 全是开关，一路放行。
     *  --color / --column / --abbrev 的值只能用 = 连接：不带 = 时 git 不拿下一个词当值，那个词是分支名
     *  （实测 git branch --color always 建出了分支 always） */
    @Test public void branchIsReadOnlyOnlyWhenItLists() {
        for (String bad : new String[]{
                "git branch --set-upstream-to=origin/main", "git branch --set-upstream-to origin/main", "git branch --unset-upstream",
                "git branch --edit-description", "git branch -f main", "git branch -t origin/main", "git branch -d main",
                "git branch --delete main", "git branch -m new", "git branch -c feat", "git branch new-branch", "git branch -- foo",
                "git branch --column --set-upstream-to=x", "git branch --recurse-submodules",
                "git -C sub branch --set-upstream-to=origin/main", "git branch --list -D main",
                "git branch --color always", "git branch --column dense", "git branch --abbrev 7"})
            assertIntercepted(bad, "git-mutating");
        // 非开关的词只在 --list 之后才是匹配模式（实测 git branch 'feat/x' 不带 --list 是新建分支）
        for (String ok : new String[]{
                "git branch", "git branch -l", "git branch --list", "git branch -vv", "git branch -a -v", "git branch --show-current",
                "git branch --sort=-committerdate", "git branch --contains abc123", "git branch --merged HEAD",
                "git branch --no-merged HEAD", "git branch --points-at HEAD", "git branch --column", "git branch --color=always",
                "git branch -i --list 'Abc*'", "git branch --omit-empty", "git branch --list -- 'feat/*'", "git branch -l 'feat/*'",
                "git branch --", "git branch --list -v", "git branch --abbrev=7", "git -C sub branch"})
            assertReadOnly(ok);
    }

    @Test public void tagIsReadOnlyOnlyWhenItLists() {
        for (String bad : new String[]{
                "git tag v1", "git tag -d v1.0", "git tag -a -m msg v2", "git tag -s -m msg v2", "git tag -f v2", "git tag -e v2",
                "git tag -v v1.0", "git tag --verify v1.0", "git tag --cleanup=verbatim -a v2", "git tag -- v2",
                "git tag --list -d v1", "git tag -n5 -a v2", "git -C sub tag v9", "git tag --color red", "git tag -n 5"})
            assertIntercepted(bad, "git-mutating");
        for (String ok : new String[]{
                "git tag", "git tag -l", "git tag --list", "git tag -l 'v1.*'", "git tag --list -- 'v1.*'", "git tag -n5", "git tag -n",
                "git tag --num=3", "git tag --contains HEAD", "git tag --points-at HEAD", "git tag --sort=-creatordate",
                "git tag --", "git tag -i --list 'V1*'"})
            assertReadOnly(ok);
    }
}
