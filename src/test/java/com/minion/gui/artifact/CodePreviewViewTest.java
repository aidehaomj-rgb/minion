package com.minion.gui.artifact;

import com.minion.gui.chat.CodeHighlighter;
import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.Assert.*;

public class CodePreviewViewTest {
    @Test public void tokenClassesUseExistingWorkbenchThemeTokens(){
        assertEquals("md-token-keyword",CodePreviewView.tokenClass(CodeHighlighter.Kind.KEYWORD));
    }
    @Test public void codeRowsResetGlobalCellPaddingAndUseExistingSelectionToken()throws Exception{
        String css=new String(Files.readAllBytes(Paths.get("src/resource/theme/workbench.css")),StandardCharsets.UTF_8);
        assertTrue(css.contains(".minion-workbench .code-preview .list-cell"));
        assertTrue(css.contains("-fx-padding: 0 8;"));
        assertTrue(css.contains("-wb-select"));
        assertFalse(css.contains("-wb-selection"));
    }
    /** 超过 10000 行的部分、超长行只显示开头：都要明说（以前行数上限是悄悄砍掉的） */
    @Test public void truncatedAndOverlongLinesAreAnnounced()throws Exception{
        new javafx.embed.swing.JFXPanel();
        StringBuilder many=new StringBuilder();
        for(int i=0;i<10005;i++)many.append('x').append('\n');
        String capped=noticeFor(many.toString());
        assertTrue(capped,capped.contains("只显示前 10000 行"));
        assertTrue(capped,capped.contains("10005"));
        StringBuilder longLine=new StringBuilder("short\n");
        for(int i=0;i<5000;i++)longLine.append('字');
        String overlong=noticeFor(longLine.toString());
        assertTrue(overlong,overlong.contains("1 行超长"));
        assertEquals("小文件没有提示", "", noticeFor("a\nb\nc\n"));
    }
    private static String noticeFor(String source)throws Exception{
        java.util.concurrent.FutureTask<String> task=new java.util.concurrent.FutureTask<String>(
                ()->new CodePreviewView(source,"txt").noticeText());
        javafx.application.Platform.runLater(task);
        return task.get(15,java.util.concurrent.TimeUnit.SECONDS);
    }
}
