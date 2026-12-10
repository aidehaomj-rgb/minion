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
                "sed '\\#x#d' f", "sed '1,3d;5,7!p' f", "sed '/start/,/end/p' f", "sed 's/a/b/ ; p' f", "sed 'p' f"})
            assertClean(fine);
    }

    /** sed 本来就不只读：这些命令在交互路径照旧确认一次，这里只是确认「不带告警」不等于「只读」 */
    @Test public void sedIsStillNotReadOnly() {
        assertFalse(new BashCommandAnalyzer().analyze("sed -n '1,5p' f").readOnly);
        assertTrue(new BashCommandAnalyzer().analyze("sed -n '1,5p' f").findings.isEmpty());
    }
}
