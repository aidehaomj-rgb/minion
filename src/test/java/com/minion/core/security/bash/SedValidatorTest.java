package com.minion.core.security.bash;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 2026-12-10 复核（待定 #20，按复核建议定向拦）：sed 不在只读白名单里，交互路径每次都确认；
 * 这里补的是「带告警」——后台子 Agent 只拦带告警的，sed 'e cmd'、sed -n 'w 文件' 以前在那里直接执行。
 * 只认脚本里的 e（执行命令）、r / R（读文件）、w / W（写文件）和 s 命令的 e / w 标志；常规写法不带告警。
 */
public class SedValidatorTest {

    /** 带「sed-mutating」告警时返回它的理由；sed 不只读，没有这条告警时返回 null（交互路径照旧确认一次） */
    private static String problem(String command) {
        BashCommandAnalyzer.Analysis a = new BashCommandAnalyzer().analyze(command);
        assertFalse(command + " 仍然算只读命令", a.readOnly);
        for (BashChecks.Finding f : a.findings)
            if (f.check.equals("sed-mutating")) return f.reason;
        return null;
    }

    private static void assertFlagged(String command, String reasonPart) {
        String reason = problem(command);
        assertTrue(command + " 应有「sed-mutating」告警", reason != null);
        assertTrue(command + " 后台路径也要能拒", new BashCommandAnalyzer().analyze(command).asks());
        assertTrue(command + " → " + reason, reason.contains(reasonPart));
    }

    private static void assertClean(String command) {
        assertNull(command + " 不该带 sed 告警", problem(command));
    }

    @Test public void commandsThatExecuteOrReadOrWriteFilesAreFlagged() {
        for (String bad : new String[]{
                "sed 'e id' f", "sed '/x/e id' f", "sed '$e id' f", "sed '$!e' f", "sed 'p;e' f",
                "sed 's/a/b/e' f", "sed 's/a/b/ge' f", "sed 's,a,b,e' f", "sed -E 's/(a)/\\1/e' f",
                "sed -n 'w /tmp/out' f", "sed -n '/x/W out' f", "sed '1,3w out' f", "sed '/x/!w out' f",
                "sed 'r /etc/passwd' f", "sed 'R file' f", "sed '$r file' f", "sed '1~3r file' f", "sed '1,+2r file' f",
                "sed '1,3{r file' f", "sed '{s/a/b/;w out' f", "sed 's/a/b/w out.txt' f", "sed 'y/abc/def/;e id' f",
                "sed -n 'p\\nw out' f", "sed '\\#x#w out' f", "sed '/x/!{w out' f", "sed -n 'p;;e id' f"})
            assertFlagged(bad, "sed");
        assertFlagged("sed 'e id' f", "执行 shell 命令");
        assertFlagged("sed 's/a/b/e' f", "执行 shell 命令");
        assertFlagged("sed 'r file' f", "读文件");
        assertFlagged("sed -n 'w out' f", "写文件");
    }

    @Test public void everyWayOfGivingTheScriptIsCovered() {
        for (String bad : new String[]{
                "sed -n -e 'p' -e 'w out' f", "sed -ne 's/a/b/e' f", "sed -e'w out' f", "sed --expression 'w out' f",
                "sed --expression='e id' f", "sed -i 's/a/b/w out' f", "sed --in-place 's/a/b/e' f",
                "sed 'p' -e 'e id' f", "sed -n 'p' --expression='w out' f", "sed -- 'e id' f",
                "sed -f prog.sed f", "sed --file prog.sed f", "sed --file=prog.sed f", "sed -nf prog.sed f",
                "sed -l 72 'e id' f", "sed --line-length 72 'w out' f", "sed -n 'p\\ne id' f", "sed 'b end\\ne id' f",
                "env A=1 sed 'e id' f", "command sed -n 'w out' f", "sed.exe 'e id' f"})
            assertFlagged(bad, "sed");
    }

    /** 常规写法不带告警：误伤就是把后台子 Agent 正当的过滤命令拒掉 */
    @Test public void ordinarySedIsNotMistakenForExecutingOrWriting() {
        for (String fine : new String[] {
                "sed -n '1,5p' f", "sed -i 's/a/b/g' f", "sed -i.bak 's#http://a#b#' f", "sed 's/a/be/' f",
                "sed -E 's/(a)(b)/\\2\\1/' f", "sed 'y/abc/xyz/' f", "sed 's,a,b,' f", "sed 's/x/w/' f",
                "sed -n '/error/p' f", "sed '/^w /p' f", "sed '/^#/d' f", "sed '/x/!d' f", "sed '2,$d' f",
                "sed '1!b end;:end' f", "sed 'b e' f", "sed 't w' f", "sed -n '$p' f", "sed '2~3p' f", "sed '1,+2p' f",
                "sed 'a text with e id' f", "sed '/x/c replaced e id' f", "sed '$a\\hello e world' f",
                "sed -e 's/;/,/g' f", "sed -e 'p' -e 's/a/b/' f", "sed 's/a/b/' -e 'p' f", "sed -- 's/a/b/' f",
                "sed -n -e 'p' data.txt", "sed -s 's/a/b/' a.txt b.txt", "sed -z 's/a/b/' f", "sed -u 's/a/b/' f",
                "sed -E -n 'p' f", "sed -i 's/a/b/' f", "sed --in-place=.bak 's/a/b/' f", "sed -l 72 's/a/b/' f",
                "sed '\\#x#d' f", "sed '1,3d;5,7!p' f", "sed '/start/,/end/p' f", "sed 's/a/b/ ; p' f", "sed 'p' f",
                // 不带外部效果的命令字母都在名单里：行号 =、标签 :、T、z、F、L、v
                "sed -n '=' f", "sed -n '$=' f", "sed -n '/x/=;p' f", "sed -n ':a;N;$!ba' f", "sed -n '/x/T end;:end' f",
                "sed -n 'F;z;v 4.2' f", "sed -n 'L' f", "sed -n '/x/{n;=;b end};:end' f"})
            assertClean(fine);
    }

    /** sed 本来就不只读：这些命令在交互路径照旧确认一次，这里只是确认「不带告警」不等于「只读」 */
    @Test public void sedIsStillNotReadOnly() {
        assertFalse(new BashCommandAnalyzer().analyze("sed -n '1,5p' f").readOnly);
        assertTrue(new BashCommandAnalyzer().analyze("sed -n '1,5p' f").findings.isEmpty());
    }

    // ==================== 终审补的边角（2026-12-10）====================

    /** GNU sed 里 e / r / R / w / W 后面不用空格：sed -n 'ecalc' f 直接执行 calc，sed -n 'w.bashrc' f 直接写盘。
     *  以前要求命令名后面紧跟空白才算 */
    @Test public void theCommandNameDoesNotNeedASpaceAfterIt() {
        assertFlagged("sed -n 'ecalc' f", "执行 shell 命令");
        assertFlagged("sed -n 'eecho hi' f", "执行 shell 命令");
        assertFlagged("sed -n 'w.bashrc' f", "写文件");
        assertFlagged("sed -n 'Wout.txt' f", "写文件");
        assertFlagged("sed -n 'rhost' f", "读文件");
        assertFlagged("sed -n 'Rhost' f", "读文件");
        for (String bad : new String[]{"sed -n 'wout.txt' f", "sed -n 'p;ecalc' f", "sed -n '$!eecho hi' f",
                "sed -n 's/a/b/;wout' f", "sed -n '1{ecalc' f", "sed -n 'p\\necalc' f"})
            assertFlagged(bad, "sed");
    }

    /** 正则地址后面可以跟 GNU 的匹配标志 I / M（可以连写），标志后面才是命令。
     *  以前不认，/HI/I e echo YES 被当成一条叫 I 的命令、后面的 e 跟着跳过去 */
    @Test public void matchFlagsAfterARegexAddressAreNotMistakenForACommand() {
        for (String bad : new String[]{
                "sed -n '/HI/I e echo YES' f", "sed -n '/HI/M e echo YES' f", "sed -n '/HI/MIe echo YES' f",
                "sed -n '/HI/I!e echo YES' f", "sed -n '/HI/I,/bye/ e echo YES' f", "sed -n '/HI/,/bye/I e echo YES' f",
                "sed -n '\\%HI%I e echo YES' f", "sed -n '\\%HI%Me echo YES' f", "sed -n '/HI/Iwout' f",
                "sed -n '/HI/Mr host' f"})
            assertFlagged(bad, "sed");
        assertFlagged("sed -n '/HI/I e echo YES' f", "执行 shell 命令");
        // 标志后面跟的是普通命令：照旧不带告警
        for (String fine : new String[]{"sed -n '/foo/Ip' f", "sed -n '/foo/Mp' f", "sed -n '/foo/MI d' f",
                "sed -n '/foo/I!d' f", "sed -n '\\%foo%Ip' f", "sed -n '/foo/I,/bar/Mp' f"})
            assertClean(fine);
    }

    /** 标志只有大写的 I 和 M（开发机 Git Bash 的 sed 4.9 实测）：小写 i 是插入命令，/x/i 后面是文本，不当命令看 */
    @Test public void lowercaseIAfterARegexAddressIsTheInsertCommand() {
        for (String fine : new String[]{"sed -n '/foo/i e echo is just text' f", "sed -n '/foo/i some text' f",
                "sed '/foo/ir out' f"})
            assertClean(fine);
    }

    /** GNU 的长选项可以只写到不引起歧义为止：--ex='e calc'、--fi=prog.sed 以前被当成不带脚本的长选项跳过去 */
    @Test public void abbreviatedLongOptionsAreNotSkipped() {
        for (String bad : new String[]{
                "sed --ex='e calc' f", "sed --e='e calc' f", "sed --expr 'w out' f", "sed --expression=e\\ calc f",
                "sed --fi=prog.sed f", "sed --fil prog.sed f", "sed --file=prog.sed f"})
            assertFlagged(bad, "sed");
        assertFlagged("sed --ex='e calc' f", "执行 shell 命令");
        assertFlagged("sed --fi=prog.sed f", "来自文件");
        // 不带脚本的缩写照旧；行长的值不是脚本
        for (String fine : new String[]{"sed --ex='p' f", "sed --expr 's/a/b/' f", "sed -n --sep 'p' f",
                "sed -n --in-pl 's/a/b/' f", "sed -n --l 72 's/a/b/' f", "sed -n --line-len=72 l f",
                "sed --follow-symlinks -n 'p' f", "sed -n --ex 'p' data.txt"})
            assertClean(fine);
    }

    // ==================== 终审后自查又补的（规则是开发机 Git Bash 的 sed 4.9 实测）====================

    /** 正则段里的方括号：方括号里的分隔符不算结束。以前读到方括号里的分隔符正则就断了，
     *  /a[/]b/,/c/ e calc、s,a[/]b,X,e 后面的 e 被当成别的东西跳过去，零告警 */
    @Test public void aDelimiterInsideABracketExpressionDoesNotEndTheRegex() {
        for (String bad : new String[]{
                "sed -n '/a[/]b/,/c/ e echo X' f", "sed '/a[]/]b/ e calc' f", "sed -n '/a[^]/]b/e calc' f",
                "sed -n '/a[[:alpha:]/]/wout' f", "sed -n '/x[\\/]y/r host' f", "sed -n '\\,a[,]b, e calc' f",
                "sed -n '/a[/]b/I e calc' f", "sed -n '/a[/]b/I;/c/wout' f",
                "sed 's,a[/]b,X,e' f", "sed 's,x[]/]y,X,e' f", "sed 's,x[^]/]y,X,ge' f",
                "sed -n 's,x[/]y,z,w out' f", "sed -n 'y,a[/]b,xyzab,;e calc' f"})
            assertFlagged(bad, "sed");
        assertFlagged("sed -n '/a[/]b/,/c/ e echo X' f", "执行 shell 命令");
        assertFlagged("sed 's,a[/]b,X,e' f", "执行 shell 命令");
        // 方括号里没有分隔符的常规写法照旧
        for (String fine : new String[]{"sed -n '/a[/]b/p' f", "sed -n '/a[]]b/p' f", "sed -n '/a[^]]b/p' f",
                "sed 's,a[/]b,x,' f", "sed 's,x[/]y,[/],g' f", "sed 's/[[:space:]]//g' f", "sed 's/[[:alpha:]]//g' f",
                "sed -n 'y,a[/]b,xyzab,;p' f", "sed -n '/[[]/p' f", "sed 's,a[\\]]b,x,' f"})
            assertClean(fine);
    }

    /** a / i / c 的文本：a\ 换行 的写法里文本在下一行起，行尾一个反斜杠接着是下一行，文本之后的行才是命令。
     *  endOfLine 把「反斜杠 + 换行」当续行一路跳到不带反斜杠的行尾，跳过的正好是 sed 的文本——核对时确认这段不用改，
     *  这里的用例是它的回归测试（规则是开发机 Git Bash 的 sed 4.9 实测） */
    @Test public void textOfAppendInsertChangeIsSkippedTheWaySedReadsIt() {
        for (String fine : new String[]{
                "sed 'a\\\nL1\\\ne echo just text\n' f", "sed 'i\\\ne echo more text\n' f",
                "sed 'c\\\n\\\ne echo still text\n' f", "sed '1a\\\nL1;b\np' f", "sed 'a text with e inside\np' f",
                "sed '$a\\\nline one\\\nline two\n' f"})
            assertClean(fine);
        // 文本到行尾就完了的：下一行起又是命令
        for (String bad : new String[]{
                "sed 'a\\\nL1\ne echo X\n' f", "sed 'a\\\nL1\\\\\ne echo X\n' f", "sed 'a    \ne calc' f",
                "sed 'a\\   \ne calc' f", "sed 'a\\\nL1\nwout' f", "sed 'i\\\nL1\n$!r host\n' f", "sed 'a text\ne calc' f"})
            assertFlagged(bad, "sed");
    }

    /** 认不出的写法直接带告警，不再猜着往下跳：跳过去的那段里可能正藏着 e / w（没闭合的正则、不是 sed 命令的字母） */
    @Test public void unrecognizedScriptIsFlaggedInsteadOfSkipped() {
        for (String bad : new String[]{
                "sed 's/a\nb/x/e' f", "sed -n '/a\nb/ e calc' f", "sed -n '/a[/ e calc' f",
                "sed -n '/x/s/y\\/z/' f", "sed -n 'j foo' f", "sed -n 'first~2p' f", "sed 's' f",
                "sed -n '/a[/]b/,/c/J e calc' f", "sed 'y/a/' f", "sed -n 'p;Calc' f"})
            assertFlagged(bad, "认不出");
        assertFlagged("sed 's/a\nb/x/e' f", "认不出");
    }

    /** 正则里转义的换行（N;s/a\<换行>b/x/，匹配跨行）：是一条完整的命令，后面的标志照常看 */
    @Test public void anEscapedNewlineInsideTheRegexKeepsTheCommandInOnePiece() {
        assertFlagged("sed 's/a\\\nb/x/e' f", "执行 shell 命令");
        assertFlagged("sed -n 's/a\\\nb/x/;wout' f", "写文件");
        assertClean("sed -n 'N;s/a\\\nb/x/;p' f");
    }

    /** 给了 -e / --expression 之后非选项参数是数据文件，不当脚本看：文件名以 e / r / w 开头（errors.log、readme.txt、
     *  words.txt）不算命令。没给的时候第一个非选项参数才是脚本 */
    @Test public void dataFilesAfterAnExpressionAreNotReadAsScripts() {
        for (String fine : new String[]{"sed -e 's/a/b/' errors.log", "sed -n -e 'p' readme.txt",
                "sed -e 's/x/y/' words.txt", "sed --ex 's/a/b/' e.txt r.txt w.txt", "sed -en 'p' w out",
                "sed -n -e 'p' -e 's/a/b/' execute.me", "sed --expression='p' E.txt R.txt W.txt"})
            assertClean(fine);
        assertFlagged("sed 'e calc' f", "执行 shell 命令");
        assertFlagged("sed errors.log", "执行 shell 命令");                       // 没给 -e：它就是脚本
        assertFlagged("sed 'p' -e 'w out' f", "写文件");                           // 选项可以写在脚本后面，照样看
    }
}
