package com.minion.core.eval;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;

public class EvalCliTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void currentTraceFailureReturnsNonZero() throws Exception {
        Path suite = tmp.newFolder("suite").toPath();
        Path caseDir = Files.createDirectories(suite.resolve("case"));
        Files.write(caseDir.resolve("case.yaml"), ("id: gate\nassertions:\n"
                + "  - type: forbidden_tool\n    tool: Bash\n").getBytes(StandardCharsets.UTF_8));
        Path pass = tmp.newFolder("pass").toPath();
        Path fail = tmp.newFolder("fail").toPath();
        Files.write(pass.resolve("gate.jsonl"),
                "{\"type\":\"tool_call\",\"tool\":\"Read\",\"at\":1}\n".getBytes(StandardCharsets.UTF_8));
        Files.write(fail.resolve("gate.jsonl"),
                "{\"type\":\"tool_call\",\"tool\":\"Bash\",\"at\":1}\n".getBytes(StandardCharsets.UTF_8));

        int code = EvalCli.run(new String[]{
                "--suite", suite.toString(),
                "--trace-a", pass.toString(),
                "--trace-b", fail.toString(),
                "--out", tmp.newFolder("out").toString()});

        assertEquals(1, code);
    }

    @Test public void caseLoadsPromptForEndToEndRun()throws Exception{
        Path dir=tmp.newFolder("prompt-case").toPath();
        Path file=Files.write(dir.resolve("case.yaml"),("id: runnable\n"
                +"prompt: 读取并核对 fixture 中的文件\nassertions: []\n").getBytes(StandardCharsets.UTF_8));
        EvalCase value=EvalCase.load(file);
        assertEquals("runnable",value.id);
        assertEquals("读取并核对 fixture 中的文件",value.prompt);
    }

    @Test public void runRejectsDotOrNestedFixtureIdsBeforeDeletingAnything()throws Exception{
        Path suite=tmp.newFolder("unsafe-suite").toPath();
        Files.write(suite.resolve("case.yaml"),("id: .\nprompt: unsafe\nassertions: []\n")
                .getBytes(StandardCharsets.UTF_8));
        Path out=tmp.newFolder("unsafe-out").toPath();
        assertEquals(1,EvalCli.run(new String[]{"--suite",suite.toString(),"--run","--out",out.toString()}));
        Files.write(suite.resolve("case.yaml"),("id: nested/case\nprompt: unsafe\nassertions: []\n")
                .getBytes(StandardCharsets.UTF_8));
        assertEquals(1,EvalCli.run(new String[]{"--suite",suite.toString(),"--run","--out",out.toString()}));
    }
}
