package com.minion.core.security.cmd;

import org.junit.Test;
import static org.junit.Assert.*;

public class CmdCommandAnalyzerTest {
    private final CmdCommandAnalyzer analyzer=new CmdCommandAnalyzer();
    @Test public void caretObfuscationIsRemovedBeforeDangerousMatching() {
        assertTrue(analyzer.analyze("p^o^w^e^r^s^h^e^l^l -enc AAAA").dangerous);
        assertTrue(analyzer.analyze("c^md /c whoami").dangerous);
        assertTrue(analyzer.analyze("d^e^l important.txt").dangerous);
    }
    @Test public void generalRuntimesAreNotReadOnlyByName() {
        for(String command:new String[]{"java -version","python script.py","node app.js","git status","mvn test","npm test"})
            assertFalse(command,analyzer.analyze(command).readOnly);
        assertTrue(analyzer.analyze("dir").readOnly);
    }
}
