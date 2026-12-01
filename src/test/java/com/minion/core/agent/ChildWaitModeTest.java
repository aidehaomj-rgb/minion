package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class ChildWaitModeTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void waitAllDoesNotWakeOnOneFinishedSiblingWhileAnotherStillRuns()throws Exception{
        Path root=tmp.newFolder("wait-all").toPath();
        TaskState state=new TaskState();state.begin("并行任务",true);
        CountDownLatch slowEntered=new CountDownLatch(1),release=new CountDownLatch(1);
        ChildTaskCoordinator.Runner runner=(assignment,cancel)->{
            if("slow".equals(assignment.stepId)){
                slowEntered.countDown();
                while(release.getCount()>0)try{release.await();}catch(InterruptedException ignored){}
            }
            Path proof=root.resolve(assignment.stepId+".txt");
            Files.write(proof,assignment.stepId.getBytes(StandardCharsets.UTF_8));
            return ChildTaskCoordinator.Outcome.returned("done","verified",Collections.singletonList(proof.toString()));
        };
        try(ChildTaskHost host=new ChildTaskHost(root,"wait-session",state,2,runner,()->{})){
            assertTrue(host.submit(assignment("fast",state.revision())).ok);
            assertTrue(host.submit(assignment("slow",state.revision())).ok);
            assertTrue(slowEntered.await(3,TimeUnit.SECONDS));
            awaitStatus(host,"fast","returned_needs_review");

            long started=System.nanoTime();
            ToolResult waited=host.control(wait(150,"all"));
            long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
            assertTrue(waited.output,waited.ok);
            assertTrue("wait all should keep waiting for the slow sibling, elapsed="+elapsed,elapsed>=100);
            assertTrue(waited.output.contains("\"stepId\":\"slow\""));
            assertTrue(waited.output.contains("\"status\":\"running\""));

            release.countDown();
            awaitStatus(host,"slow","returned_needs_review");
            ToolResult done=host.control(wait(1000,"all"));
            assertTrue(done.output,done.ok);
            assertTrue(done.output.contains("\"status\":\"returned_needs_review\""));
        }finally{release.countDown();}
    }

    private static JsonObject assignment(String step,long revision){
        JsonObject args=new JsonObject();args.addProperty("stepId",step);args.addProperty("description",step);
        args.addProperty("acceptance","file exists");args.addProperty("mode","explore");
        args.add("scope",JsonParser.parseString("[\".\"]").getAsJsonArray());
        args.add("dependsOn",JsonParser.parseString("[]").getAsJsonArray());
        args.addProperty("revision",revision);return args;
    }
    private static JsonObject wait(int timeout,String mode){
        JsonObject args=new JsonObject();args.addProperty("action","child_wait");
        args.addProperty("timeoutMillis",timeout);args.addProperty("mode",mode);return args;
    }
    private static void awaitStatus(ChildTaskHost host,String step,String status)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(System.nanoTime()<end){
            JsonObject value=host.status(0,8);
            for(com.google.gson.JsonElement item:value.getAsJsonArray("records")){
                JsonObject record=item.getAsJsonObject();
                if(step.equals(record.get("stepId").getAsString())
                        &&status.equals(record.get("status").getAsString()))return;
            }
            Thread.sleep(25);
        }
        fail("child did not reach "+status+": "+host.status(0,8));
    }
}
