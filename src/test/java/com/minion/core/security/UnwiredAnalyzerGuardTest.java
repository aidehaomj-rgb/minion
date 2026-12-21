package com.minion.core.security;

import org.junit.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import static org.junit.Assert.*;

/** CMD/PowerShell 分析器只允许在命令执行与风险说明的审计接线点使用。 */
public class UnwiredAnalyzerGuardTest {
    private static final String ROOT="src/main/java/";
    private static final List<String> ALLOWED=Arrays.asList(
            ROOT+"com/minion/core/security/cmd/CmdCommandAnalyzer.java",
            ROOT+"com/minion/core/security/powershell/PowerShellCommandAnalyzer.java",
            ROOT+"com/minion/core/tools/BashTool.java",
            ROOT+"com/minion/core/tools/dev/ProcessTool.java");
    @Test public void analyzersAreWiredOnlyAtAuditedCommandBoundaries() throws IOException {
        StringBuilder unexpected=new StringBuilder();int wiring=0;
        try(java.util.stream.Stream<Path> files=Files.walk(Paths.get(ROOT))) {
            for(Path file:(Iterable<Path>)files::iterator) {
                String path=file.toString().replace('\\','/');
                if(!path.endsWith(".java"))continue;
                String source=new String(Files.readAllBytes(file),StandardCharsets.UTF_8);
                boolean hit=source.contains("CmdCommandAnalyzer")||source.contains("PowerShellCommandAnalyzer");
                if(hit&&!ALLOWED.contains(path))unexpected.append(path).append('\n');
                if(hit&&(path.endsWith("BashTool.java")||path.endsWith("ProcessTool.java")))wiring++;
            }
        }
        assertEquals(unexpected.toString(),2,wiring);
        assertEquals("",unexpected.toString());
    }
}
