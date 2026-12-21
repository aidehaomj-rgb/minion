package com.minion.core.security.powershell;

import org.junit.Test;
import static org.junit.Assert.*;

public class PowerShellCommandAnalyzerTest {
    private final PowerShellCommandAnalyzer analyzer=new PowerShellCommandAnalyzer();
    @Test public void encodedCommandAbbreviationsAreDangerous() {
        for(String flag:new String[]{"-e AAAA","-ec AAAA","-en AAAA","-enc AAAA","-encodedcommand AAAA"})
            assertTrue(flag,analyzer.analyze("powershell "+flag).dangerous);
    }
    @Test public void reflectionTypePatternsAreValidAndDetected() {
        assertTrue(analyzer.analyze("[System.Diagnostics.Process]::Start('cmd')").dangerous);
        assertTrue(analyzer.analyze("[Reflection.Assembly]::Load('x')").dangerous);
        assertTrue(analyzer.analyze("[Microsoft.PowerShell.Commands.X]::Run()").dangerous);
    }
    @Test public void generalRuntimesAreNotReadOnlyByName() {
        for(String command:new String[]{"java -version","python script.py","node app.js","git status","mvn test","npm test"})
            assertFalse(command,analyzer.analyze(command).readOnly);
        assertTrue(analyzer.analyze("Get-Process").readOnly);
    }
}
