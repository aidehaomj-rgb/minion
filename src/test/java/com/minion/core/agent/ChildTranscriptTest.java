package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.minion.core.llm.Message;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class ChildTranscriptTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private ChildTranscript transcript(Path snapshot) { return new ChildTranscript(snapshot,2); }
    private JsonObject fields(){JsonObject f=new JsonObject();f.addProperty("assignment","任务");return f;}

    @Test public void appendsIncrementallyExternalizesLargeMessageAndRestores()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=transcript(snapshot);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));
        messages.add(Message.user("第一轮"));
        log.save("running",messages,fields());

        char[] chars=new char[70000];java.util.Arrays.fill(chars,'x');
        messages.add(Message.user(new String(chars)));
        log.save("running",messages,fields());

        String jsonl=new String(Files.readAllBytes(log.logFile()),StandardCharsets.UTF_8);
        assertTrue(jsonl.contains("\"payloadRef\""));
        assertFalse(jsonl.contains(new String(chars)));
        assertTrue(Files.isDirectory(log.blobDir()));
        assertEquals(1,Files.list(log.blobDir()).count());

        ChildTranscript.Restored restored=transcript(snapshot).restore();
        assertEquals(3,restored.messages.size());
        assertEquals("任务",restored.fields.get("assignment").getAsString());
        assertEquals(new String(chars),restored.messages.get(2).content);
    }

    @Test public void snapshotExternalizesLargeMessagesAndRestoresByHash()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("snapshot-ref.json");
        ChildTranscript log=transcript(snapshot);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));
        messages.add(Message.user("第一轮"));
        log.save("running",messages,fields());
        char[] chars=new char[70000];java.util.Arrays.fill(chars,'y');
        messages.add(Message.user(new String(chars)));
        log.save("paused",messages,fields());

        String snapshotJson=new String(Files.readAllBytes(snapshot),StandardCharsets.UTF_8);
        assertTrue("快照里的大正文必须是外置引用",snapshotJson.contains("\"messageRef\""));
        assertFalse("快照文件不能再次内嵌 70KB 正文",snapshotJson.contains(new String(chars)));
        ChildTranscript.Restored restored=transcript(snapshot).restore();
        assertEquals(3,restored.messages.size());
        assertEquals(new String(chars),restored.messages.get(2).content);
    }

    @Test public void anotherLiveWriterCannotInterleaveTheSameTranscript()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("writer.json");
        long previous=ChildTranscript.ownerLeaseMillis;
        ChildTranscript.ownerLeaseMillis=60_000L;
        try{
            List<Message> messages=new ArrayList<Message>();
            messages.add(Message.system("system"));messages.add(Message.user("一"));
            transcript(snapshot).save("running",messages,fields());
            try{
                transcript(snapshot).save("running",messages,fields());
                fail("另一个新鲜写租约持有者必须被拒绝");
            }catch(java.io.IOException expected){
                assertTrue(expected.getMessage(),expected.getMessage().contains("另一个进程"));
            }
            ChildTranscript.ownerLeaseMillis=0L;
            transcript(snapshot).save("paused",messages,fields());
        }finally{
            ChildTranscript.ownerLeaseMillis=previous;
        }
    }

    @Test public void shrinkingMessagesAfterCompactionResetsTranscriptCursor()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=transcript(snapshot);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));
        messages.add(Message.user("一"));
        messages.add(Message.user("二"));
        log.save("running",messages,fields());

        List<Message> compacted=new ArrayList<Message>();
        compacted.add(messages.get(0));compacted.add(messages.get(1));
        log.save("running",compacted,fields());
        compacted.add(Message.user("压缩后新消息"));
        log.save("running",compacted,fields());

        ChildTranscript.Restored restored=transcript(snapshot).restore();
        assertEquals(3,restored.messages.size());
        assertEquals("一",restored.messages.get(1).content);
        assertEquals("压缩后新消息",restored.messages.get(2).content);
    }

    @Test public void tornEventLineStopsRecoveryAndQuarantinesLog()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=transcript(snapshot);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));messages.add(Message.user("一"));
        log.save("running",messages,fields());
        Files.write(log.logFile(),"{\"schemaVersion\":1".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        try {
            transcript(snapshot).restore();
            fail("半行必须停止自动恢复");
        }catch(java.io.IOException expected){
            assertTrue(expected.getMessage().contains("半行或损坏"));
        }
        try(java.util.stream.Stream<Path> files=Files.list(snapshot.getParent())){
            assertTrue(files.anyMatch(p->p.getFileName().toString().contains(".corrupt-")));
        }
    }

    @Test public void eventSequenceGapStopsRecovery()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=transcript(snapshot);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));messages.add(Message.user("一"));
        log.save("running",messages,fields());

        JsonObject event=new JsonObject();
        event.addProperty("schemaVersion",1);event.addProperty("eventId","gap");event.addProperty("seq",5);
        event.addProperty("timestamp",1L);event.addProperty("type","message");
        event.add("payload",new Gson().toJsonTree(Message.user("跳号")));
        Files.write(log.logFile(),(event+"\n").getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        try {
            transcript(snapshot).restore();
            fail("seq 缺口必须停止自动恢复");
        }catch(java.io.IOException expected){
            assertTrue(expected.getMessage().contains("seq 缺口"));
        }
    }

    @Test public void unknownSnapshotSchemaStopsRecovery()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        Files.write(snapshot,("{\"schemaVersion\":99,\"status\":\"running\",\"lastEventSeq\":0,\"messages\":[]}")
                .getBytes(StandardCharsets.UTF_8));
        try {
            transcript(snapshot).restore();
            fail("未知快照版本必须停止自动恢复");
        }catch(java.io.IOException expected){
            assertTrue(expected.getMessage().contains("快照主版本未知"));
        }
    }

    @Test public void legacyJsonOver32MbRestoresByStreaming()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("legacy-big.json");
        int targetBytes=33*1024*1024;
        char[] chunk=new char[8192];java.util.Arrays.fill(chunk,'x');
        try(java.io.BufferedWriter writer=Files.newBufferedWriter(snapshot,StandardCharsets.UTF_8)){
            writer.write("{\"assignment\":\"旧任务\",\"messages\":[{\"role\":\"USER\",\"content\":\"");
            int written=0;
            while(written<targetBytes){writer.write(chunk);written+=chunk.length;}
            writer.write("\"}]}");
        }
        ChildTranscript.Restored restored=transcript(snapshot).restore();
        assertEquals(1,restored.messages.size());
        assertEquals("USER",restored.messages.get(0).role.name());
        assertTrue(restored.messages.get(0).content.length()>=targetBytes);
    }
}
