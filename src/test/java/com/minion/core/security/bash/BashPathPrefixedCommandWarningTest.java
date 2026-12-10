package com.minion.core.security.bash;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 2026-12-10 终审：带路径的命令名照样带告警。告警这段以前按「保留路径的首词」认程序，/usr/bin/sed、./rg、rg.exe 认不出来；
 * 后台子 Agent 只拦带告警的，这几类命令在那里零确认就执行了（/usr/bin/sed 'e calc' f、/usr/bin/rg --pre calc x）。
 * 同一段告警里的 find / git / awk 是一个口子，一起改。只读判定不去路径（见 BashCommandAnalyzer.commandWord），这里只看告警。
 */
public class BashPathPrefixedCommandWarningTest {

    private static boolean flagged(String command, String check) {
        for (BashChecks.Finding f : new BashCommandAnalyzer().analyze(command).findings)
            if (f.check.equals(check)) return true;
        return false;
    }

    private static void assertFlagged(String command, String check) {
        assertTrue(command + " 应带「" + check + "」告警", flagged(command, check));
        assertTrue(command + " 后台路径也要能拒", new BashCommandAnalyzer().analyze(command).asks());
    }

    @Test public void pathPrefixedSedGetsTheSameWarnings() {
        for (String sed : new String[]{"/usr/bin/sed 'e calc' f", "./sed 'e calc' f", "sed.exe 'e calc' f",
                "\"C:/Program Files/Git/usr/bin/sed.exe\" 'e calc' f", "/usr/bin/sed -n 'w.bashrc' f",
                "env A=1 /usr/bin/sed 'e calc' f"})
            assertFlagged(sed, "sed-mutating");
    }

    @Test public void pathPrefixedRgGetsTheSameWarnings() {
        for (String rg : new String[]{"/usr/bin/rg --pre calc x", "./rg --pre calc x", "rg.exe --pre calc x",
                "/usr/bin/rg -z pattern", "nice -n 10 /usr/bin/rg --pre calc x"})
            assertFlagged(rg, "external-effect");
    }

    @Test public void pathPrefixedFindGetsTheSameWarnings() {
        for (String find : new String[]{"/usr/bin/find . -exec calc ;", "C:/Git/usr/bin/find.exe . -delete"})
            assertFlagged(find, "find-mutating");
    }

    @Test public void pathPrefixedGitGetsTheSameWarnings() {
        for (String git : new String[]{"/usr/bin/git diff --output=x", "./git push", "/usr/bin/git status --help",
                "/usr/bin/git --git-dir=/tmp/fake status"})
            assertFlagged(git, "git-mutating");
    }

    @Test public void pathPrefixedAwkGetsTheSameWarnings() {
        for (String awk : new String[]{"/usr/bin/awk 'BEGIN{system(\"calc\")}'", "./gawk '{print | \"calc\"}'",
                "C:/Git/usr/bin/awk.exe -f prog.awk"})
            assertFlagged(awk, "awk-mutating");
    }

    /** 带路径的无害命令照样不带告警：去路径只是让告警认得出程序，不是把带路径的命令一概拦下 */
    @Test public void pathPrefixedHarmlessCommandsStayClean() {
        for (String fine : new String[]{"/usr/bin/sed -n '1,5p' f", "/usr/bin/rg pattern src", "/usr/bin/find . -name x",
                "/usr/bin/git status", "/usr/bin/awk '{print $1}' f", "./sed -i 's/a/b/g' f", "C:/Git/usr/bin/find.exe . -name x"})
            assertTrue(fine, new BashCommandAnalyzer().analyze(fine).findings.isEmpty());
        // 只读判定不去路径：带路径的 rg 仍然不算只读（和以前一样）
        assertFalse(new BashCommandAnalyzer().analyze("/usr/bin/rg pattern src").readOnly);
        assertFalse(new BashCommandAnalyzer().analyze("/usr/bin/find . -name x").readOnly);
    }
}
