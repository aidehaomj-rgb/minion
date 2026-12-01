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
}
