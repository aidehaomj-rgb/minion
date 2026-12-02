package com.minion.core.tools.dev;

import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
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
    /** Java 文本块以前按普通字符串数引号：块里有一个落单的引号或一个撇号，后面的代码就全部数错；
     *  JS 里 return / case / typeof 后面的斜杠是正则不是除法 */
    @Test public void javaTextBlocksAndJsRegexAfterKeywordsAreNotFalsePositives()throws Exception{
        Path root=tmp.newFolder("blocks").toPath();Workspace ws=new Workspace(root.toString());
        Path block=Files.write(root.resolve("Block.java"),("class A {\n"
                +"    static String S = \"\"\"\n        say \"\n        \"\"\";\n"
                +"    static void f() { foo(\"(\"); }\n"
                +"    static String T = \"\"\"\n        He said \"don't\"\n        \"\"\";\n"
                +"    static String U = \"\"\"\n        ends with a quote\"\"\";\n"
                +"    static int g() { return (1 + 2) * 3; }\n"
                +"}\n").getBytes(StandardCharsets.UTF_8));
        assertEquals("",SyntaxDiagnostics.check(ws,block));
        Path kt=Files.write(root.resolve("Raw.kt"),"val s = \"\"\"a \"b\" c\"\"\"\nval n = (1 + 2)\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("",SyntaxDiagnostics.check(ws,kt));
        // 文本块之后真的少括号仍然要报
        Path broken=Files.write(root.resolve("Broken.java"),("class B {\n"
                +"    static String S = \"\"\"\n        say \"\n        \"\"\";\n    static void f() { foo(\"(\"; }\n}\n")
                .getBytes(StandardCharsets.UTF_8));
        assertTrue(SyntaxDiagnostics.check(ws,broken).contains("括号"));
        Path js=Files.write(root.resolve("re.js"),
                "function f(s){ switch (s) { case /[(]/: return 1; } return /[(]/.test(s); }\n"
                .getBytes(StandardCharsets.UTF_8));
        assertEquals("",SyntaxDiagnostics.check(ws,js));
        Path badJs=Files.write(root.resolve("bad.js"),"function f(s){ return (1 + 2; }\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(SyntaxDiagnostics.check(ws,badJs).contains("括号不匹配"));
    }
}
