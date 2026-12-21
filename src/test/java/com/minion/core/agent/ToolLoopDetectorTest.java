package com.minion.core.agent;

import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolResult;
import org.junit.Test;
import static org.junit.Assert.*;

public class ToolLoopDetectorTest {
    private static ToolCall call(String name,String args){ToolCall c=new ToolCall();c.name=name;c.arguments=args;return c;}
    @Test public void repeatedFailureWarnsThenBreaks() {
        ToolLoopDetector d=new ToolLoopDetector();
        ToolCall c=call("Read","{\"path\":\"a.txt\"}");
        assertEquals(ToolLoopDetector.Level.NONE,d.observe(c,ToolResult.error("missing")).level);
        assertEquals(ToolLoopDetector.Level.NONE,d.observe(c,ToolResult.error("missing")).level);
        assertEquals(ToolLoopDetector.Level.WARN,d.observe(c,ToolResult.error("missing")).level);
        assertEquals(ToolLoopDetector.Level.BREAK,d.observe(c,ToolResult.error("missing")).level);
    }
    @Test public void sameCallWithChangingErrorsStillBreaksAndJsonOrderIsNormalized() {
        ToolLoopDetector d=new ToolLoopDetector();
        d.observe(call("Read","{\"path\":\"a.txt\",\"offset\":1}"),ToolResult.error("one"));
        d.observe(call("Read","{\"offset\":1,\"path\":\"a.txt\"}"),ToolResult.error("two"));
        assertEquals(ToolLoopDetector.Level.WARN,d.observe(call("Read","{\"path\":\"a.txt\",\"offset\":1}"),ToolResult.error("three")).level);
        assertEquals(ToolLoopDetector.Level.BREAK,d.observe(call("Read","{\"path\":\"a.txt\",\"offset\":1}"),ToolResult.error("four")).level);
    }
    @Test public void repeatedSuccessfulReadWarnsAtFourAndBreaksAtFive() {
        ToolLoopDetector d=new ToolLoopDetector();ToolCall c=call("Read","{\"path\":\"a.txt\"}");
        for(int i=0;i<3;i++)assertEquals(ToolLoopDetector.Level.NONE,d.observe(c,ToolResult.success("same")).level);
        assertEquals(ToolLoopDetector.Level.WARN,d.observe(c,ToolResult.success("same")).level);
        assertEquals(ToolLoopDetector.Level.BREAK,d.observe(c,ToolResult.success("same")).level);
    }
    @Test public void successfulPollingIsExemptButFailedPollingIsNot() {
        ToolLoopDetector d=new ToolLoopDetector();ToolCall c=call("Process","{\"action\":\"wait\",\"id\":\"p\"}");
        for(int i=0;i<8;i++)assertEquals(ToolLoopDetector.Level.NONE,d.observe(c,ToolResult.success("running")).level);
        d.observe(c,ToolResult.error("failed"));d.observe(c,ToolResult.error("failed"));
        assertEquals(ToolLoopDetector.Level.WARN,d.observe(c,ToolResult.error("failed")).level);
        assertEquals(ToolLoopDetector.Level.BREAK,d.observe(c,ToolResult.error("failed")).level);
    }
    @Test public void successfulMutationSeparatesReadOnlyRuns() {
        ToolLoopDetector d=new ToolLoopDetector();ToolCall read=call("Read","{\"path\":\"a.txt\"}");
        for(int i=0;i<3;i++)d.observe(read,ToolResult.success("same"));
        d.observe(call("Write","{\"path\":\"a.txt\",\"content\":\"x\"}"),ToolResult.success("written"));
        for(int i=0;i<3;i++)assertEquals(ToolLoopDetector.Level.NONE,d.observe(read,ToolResult.success("same")).level);
        assertEquals(ToolLoopDetector.Level.WARN,d.observe(read,ToolResult.success("same")).level);
    }
}
