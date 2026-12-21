package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

public class BackgroundChildWaitModeTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private AgentLoop loop() throws Exception {
        AgentLoop loop=new AgentLoop(null,new ToolRegistry(),new SystemPromptBuilder(null),null,new RecordingUi(),null,
                new Workspace(tmp.getRoot().toString()),Session.create(tmp.getRoot().toString(),"fake"));
        loop.session().taskState.begin("wait",false);return loop;
    }
    private static void add(AgentLoop loop,String id) {
        String task=loop.session().taskState.id;
        synchronized(loop.backgroundLock){loop.backgroundChildren.put(id,new AgentLoop.BackgroundChild(id,task,loop.session().taskState.revision(),"explore",10000));}
    }
    private static void remove(AgentLoop loop,String id){synchronized(loop.backgroundLock){loop.backgroundChildren.remove(id);loop.backgroundLock.notifyAll();}}
    private static FutureTask<Void> wait(AgentLoop loop,String mode) throws Exception {
        FutureTask<Void> task=new FutureTask<>(()->{loop.childOrchestrationFacade.waitBackgroundChildren(3000,mode);return null;});
        Thread thread=new Thread(task,"test-child-wait-"+mode);thread.start();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(thread.getState()!=Thread.State.TIMED_WAITING&&System.nanoTime()<deadline)Thread.yield();
        assertEquals(Thread.State.TIMED_WAITING,thread.getState());return task;
    }
    @Test public void allDoesNotReturnWhenOnlyTheFirstChildCompletes() throws Exception {
        AgentLoop loop=loop();add(loop,"a");add(loop,"b");
        try {
            FutureTask<Void> waiting=wait(loop,"all");remove(loop,"a");
            assertFalse("另一个后台子任务仍在运行，all 不得早退",waiting.isDone());
            remove(loop,"b");waiting.get(2,TimeUnit.SECONDS);assertTrue(waiting.isDone());
        } finally {loop.shutdown();}
    }
    @Test public void anyRetainsTheLegacyEarlyReturn() throws Exception {
        AgentLoop loop=loop();add(loop,"a");add(loop,"b");
        try {FutureTask<Void> waiting=wait(loop,"any");remove(loop,"a");waiting.get(2,TimeUnit.SECONDS);assertTrue(waiting.isDone());}
        finally {loop.shutdown();}
    }
    @Test public void onlyAnyModeReturnsAfterOneOfSeveralChildrenLeaves() {
        assertTrue(ChildOrchestrationFacade.returnAfterBackgroundChildChange("any",true,false));
        assertFalse(ChildOrchestrationFacade.returnAfterBackgroundChildChange("all",true,false));
        assertFalse(ChildOrchestrationFacade.returnAfterBackgroundChildChange("any",true,true));
    }
    @Test public void invalidModeIsRejectedWithoutCoordinationSideEffects() throws Exception {
        AgentLoop loop=loop();
        try {JsonObject args=new JsonObject();args.addProperty("action","child_wait");args.addProperty("mode","first");
            ToolResult result=loop.controlChildren(args);assertFalse(result.ok);assertTrue(result.noSideEffect);assertTrue(result.output.contains("any/all"));}
        finally {loop.shutdown();}
    }
    @Test public void waitModeRejectsSingleElementArrayWithoutSideEffects() throws Exception {
        AgentLoop loop=loop();
        try {JsonObject args=new JsonObject();args.addProperty("action","child_wait");com.google.gson.JsonArray mode=new com.google.gson.JsonArray();mode.add("all");args.add("mode",mode);
            ToolResult result=loop.controlChildren(args);assertFalse(result.ok);assertTrue(result.noSideEffect);assertTrue(result.output.contains("标量"));}
        finally {loop.shutdown();}
    }
}
