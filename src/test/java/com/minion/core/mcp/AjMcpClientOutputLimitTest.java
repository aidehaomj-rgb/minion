package com.minion.core.mcp;

import org.junit.Test;
import static org.junit.Assert.*;

public class AjMcpClientOutputLimitTest {
    @Test public void normalAndErrorTextShareTheSameBound() throws Exception {
        String huge=repeated('x',AjMcpClient.MAX_TEXT_CHARS+100);
        assertEquals(AjMcpClient.MAX_TEXT_CHARS,AjMcpClient.resultText(huge,false,"tool").length());
        try { AjMcpClient.resultText(huge,true,"tool");fail("isError must throw"); }
        catch(McpException expected) { assertEquals(AjMcpClient.MAX_TEXT_CHARS,expected.getMessage().length()); }
    }
    @Test public void truncationNeverSplitsASurrogatePair() throws Exception {
        StringBuilder text=new StringBuilder();
        while(text.length()<AjMcpClient.MAX_TEXT_CHARS)text.append('a');
        text.setCharAt(AjMcpClient.MAX_TEXT_CHARS-20,'\ud83d');text.insert(AjMcpClient.MAX_TEXT_CHARS-19,'\ude00');
        String limited= AjMcpClient.resultText(text.toString(),false,"tool");
        assertFalse(Character.isHighSurrogate(limited.charAt(AjMcpClient.MAX_TEXT_CHARS-22)));
        assertTrue(limited.contains("已截断"));
    }
    @Test public void nullErrorTextHasGenericFailureInsteadOfNpe() throws Exception {
        assertNull(AjMcpClient.resultText(null,false,"tool"));
        try {AjMcpClient.resultText(null,true,"tool");fail("null error must still throw McpException");}
        catch(McpException expected){assertTrue(expected.getMessage().contains("tool"));}
    }
    private static String repeated(char c,int count){StringBuilder b=new StringBuilder(count);while(b.length()<count)b.append(c);return b.toString();}
}
