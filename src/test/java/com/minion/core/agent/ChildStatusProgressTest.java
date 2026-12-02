package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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

/** child_status 的进展字段：办公室实测（2026-12-01）主 Agent 被写入闸门挡住时看不到谁卡住了，
 *  提示又不说可以取消，只能反复尝试登记。运行中的协调子任务要带上运行时长、空闲时长、连续空转轮数。 */
public class ChildStatusProgressTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void runningRecordsCarryProgressAndFinishedOnesDoNot()throws Exception{
        Path root=tmp.newFolder("status-progress").toPath();
        final TaskState state=new TaskState();state.begin("并行任务",true);
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        ChildTaskCoordinator.Runner runner=(assignment,cancel)->{
            if("slow".equals(assignment.stepId)){
                entered.countDown();
                while(release.getCount()>0)try{release.await();}catch(InterruptedException ignored){}
            }
            Path proof=root.resolve(assignment.stepId+".txt");
            Files.write(proof,assignment.stepId.getBytes(StandardCharsets.UTF_8));
            return ChildTaskCoordinator.Outcome.returned("done","verified",Collections.singletonList(proof.toString()));
        };
        try(ChildTaskHost host=new ChildTaskHost(root,"status-session",state,2,runner,()->{})){
            assertTrue(host.submit(assignment("fast",state.revision())).ok);
            assertTrue(host.submit(assignment("slow",state.revision())).ok);
            assertTrue(entered.await(3,TimeUnit.SECONDS));
            // 与 AgentLoop.executeCoordinatedChild 相同的装配：给运行中的分工绑定子 Agent；再写一次进展心跳
            TaskState.Child child=state.startChild("抽取");state.coordinateChild(child.id,"slow",1);
            host.coordinator().bindChild("slow",1,child.id);
            state.childProgress(child.id,System.currentTimeMillis()-5000,2);

            JsonObject slow=record(host.status(0,8),"slow");
            assertEquals("running",slow.get("status").getAsString());
            assertTrue(slow.get("runningSeconds").getAsLong()>=0);
            assertTrue("空闲时长应反映最近 5 秒没有进展，实际 "+slow.get("idleSeconds"),
                    slow.get("idleSeconds").getAsLong()>=4);
            assertEquals(2,slow.get("emptyRounds").getAsInt());

            JsonObject fast=record(host.status(0,8),"fast");
            assertFalse("没绑子 Agent 的记录不带进展字段",fast.has("runningSeconds"));
            assertFalse(fast.has("idleSeconds"));assertFalse(fast.has("emptyRounds"));
            release.countDown();
        }finally{release.countDown();}
    }

    @Test public void progressHeartbeatReachesTheChildRecord()throws Exception{
        TaskState state=new TaskState();state.begin("任务",true);
        TaskState.Child child=state.startChild("分工");
        assertEquals(0,state.child(child.id).lastProgressAt);
        state.childProgress(child.id,1234L,1);
        assertEquals(1234L,state.child(child.id).lastProgressAt);
        assertEquals(1,state.child(child.id).emptyRounds);
        state.childProgress("no-such-child",99L,9);   // 不存在的子 Agent：静默忽略
        assertEquals(1234L,state.child(child.id).lastProgressAt);
    }

    private static JsonObject record(JsonObject status,String step){
        for(com.google.gson.JsonElement item:status.getAsJsonArray("records")){
            JsonObject record=item.getAsJsonObject();
            if(step.equals(record.get("stepId").getAsString()))return record;
        }
        throw new AssertionError("no record for "+step+": "+status);
    }
    private static JsonObject assignment(String step,long revision){
        JsonObject args=new JsonObject();args.addProperty("stepId",step);args.addProperty("description",step);
        args.addProperty("acceptance","file exists");args.addProperty("mode","explore");
        args.add("scope",JsonParser.parseString("[\".\"]").getAsJsonArray());
        args.add("dependsOn",JsonParser.parseString("[]").getAsJsonArray());
        args.addProperty("revision",revision);return args;
    }
}
