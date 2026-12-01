package com.minion.core.tools.dev;

import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class SyntaxDiagnosticsTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void malformedJsonAndUnclosedBracesAreReportedWithoutExecuting()throws Exception{
        Path root=tmp.newFolder("root").toPath();Workspace ws=new Workspace(root.toString());
        Path json=Files.write(root.resolve("bad.json"),"{\"a\":".getBytes("UTF-8"));
        Path java=Files.write(root.resolve("Bad.java"),"class Bad { void x() {".getBytes("UTF-8"));
        assertTrue(SyntaxDiagnostics.check(ws,json).contains("JSON"));
        assertTrue(SyntaxDiagnostics.check(ws,java).contains("未闭合"));
    }
    @Test public void pythonFloorDivisionAndAnyHashCommentDoNotCorruptBrackets()throws Exception{
        Path root=tmp.newFolder("python").toPath();Workspace ws=new Workspace(root.toString());
        Path py=Files.write(root.resolve("ok.py"),
                "x = (10 // 3)\n# don't treat this as an unterminated quote\nprint((x))\n".getBytes("UTF-8"));
        assertEquals("",SyntaxDiagnostics.check(ws,py));
    }
    @Test public void rustLifetimeAndMultiDocumentYamlAreNotFalsePositives()throws Exception{
        Path root=tmp.newFolder("syntax").toPath();Workspace ws=new Workspace(root.toString());
        Path rs=Files.write(root.resolve("ok.rs"),
                "fn take<'a>(x: &'a str) -> &'a str { x }\n".getBytes("UTF-8"));
        Path yml=Files.write(root.resolve("ok.yaml"),
                "a: 1\n---\nb: 2\n".getBytes("UTF-8"));
        assertEquals("",SyntaxDiagnostics.check(ws,rs));
        assertEquals("",SyntaxDiagnostics.check(ws,yml));
    }
}
