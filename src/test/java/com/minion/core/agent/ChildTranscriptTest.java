package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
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

    /** 条数不变、内容被原地改掉（替换工具结果 / 条数恰好不变的压缩）：必须写新快照，崩溃恢复不能回到旧内容。
     *  2026-12-04 审查：游标以前只数条数，这类修改既不生成事件也不写快照 */
    @Test public void sameCountInPlaceEditsArePersisted()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=new ChildTranscript(snapshot,1000);   // 快照节奏调大：不靠“每 N 条事件”碰巧写快照
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));messages.add(Message.user("一"));messages.add(Message.user("二"));
        log.save("running",messages,fields());

        messages.get(1).content="改过的工具结果";
        log.save("running",messages,fields());
        ChildTranscript.Restored restored=transcript(snapshot).restore();
        assertEquals("改过的工具结果",restored.messages.get(1).content);
        assertEquals("二",restored.messages.get(2).content);

        List<Message> compacted=new ArrayList<Message>();   // 压缩后条数恰好相同
        compacted.add(messages.get(0));compacted.add(Message.user("摘要"));compacted.add(Message.user("最近一轮"));
        log.save("running",compacted,fields());
        restored=transcript(snapshot).restore();
        assertEquals(3,restored.messages.size());
        assertEquals("摘要",restored.messages.get(1).content);
        assertEquals("最近一轮",restored.messages.get(2).content);
    }

    /** 内容没变的常规保存不写快照：指纹比对不能把增量层退化回“每次全量重写” */
    @Test public void unchangedMessagesDoNotTriggerSnapshots()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=new ChildTranscript(snapshot,1000);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));messages.add(Message.user("一"));
        log.save("running",messages,fields());
        byte[] before=Files.readAllBytes(snapshot);
        messages.add(Message.user("二"));messages.add(Message.toolResult("c1","Read","结果"));
        log.save("running",messages,fields());
        assertArrayEquals("没有原地修改就不该重写快照",before,Files.readAllBytes(snapshot));
        // 只是对象换了、内容没变：字符串重新创建了一份 / 整条消息做了浅拷贝 —— 同样不算修改
        messages.get(1).content=new String(messages.get(1).content);
        messages.set(2,messages.get(2).copyForRequest());
        log.save("running",messages,fields());
        assertArrayEquals("内容相同的对象替换不该重写快照",before,Files.readAllBytes(snapshot));
        assertEquals(4,transcript(snapshot).restore().messages.size());
    }

    /** 身份签名要能看出各种原地修改：正文字符串、嵌在工具调用里的参数、工具名、布尔标记、时间戳、列表增删 */
    @Test public void everyKindOfInPlaceEditRewritesTheSnapshot()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=new ChildTranscript(snapshot,1000);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));
        Message call=Message.assistant(null);
        ToolCall toolCall=new ToolCall();toolCall.id="c1";toolCall.name="Read";toolCall.arguments="{}";
        call.toolCalls=new ArrayList<ToolCall>(java.util.Collections.singletonList(toolCall));
        messages.add(call);
        Message result=Message.toolResult("c1","Read","结果");
        messages.add(result);
        log.save("running",messages,fields());

        toolCall.arguments="{\"path\":\"改过的参数\"}";       // 嵌套对象里的字段
        assertSnapshotRewritten(log,snapshot,messages);
        result.name="Write";                                 // 字符串字段
        assertSnapshotRewritten(log,snapshot,messages);
        result.ts=123456789L;                                // 基本类型（时间戳）
        assertSnapshotRewritten(log,snapshot,messages);
        result.summary=true;                                 // 布尔标记
        assertSnapshotRewritten(log,snapshot,messages);
        ToolCall second=new ToolCall();second.id="c2";second.name="Grep";second.arguments="{}";
        call.toolCalls.add(second);                          // 列表增删
        assertSnapshotRewritten(log,snapshot,messages);
        call.toolCalls.clear();
        assertSnapshotRewritten(log,snapshot,messages);
        ChildTranscript.Restored restored=transcript(snapshot).restore();
        assertEquals(3,restored.messages.size());
        assertTrue(restored.messages.get(1).toolCalls.isEmpty());
        assertEquals("Write",restored.messages.get(2).name);
        assertTrue(restored.messages.get(2).summary);
        assertEquals(123456789L,restored.messages.get(2).ts);
    }

    private void assertSnapshotRewritten(ChildTranscript log,Path snapshot,List<Message> messages)throws Exception{
        byte[] before=Files.readAllBytes(snapshot);
        log.save("running",messages,fields());
        assertFalse("原地修改之后必须写新快照",java.util.Arrays.equals(before,Files.readAllBytes(snapshot)));
    }

    /** 日志归档后事件从 seq 1 重新记：磁盘上的旧快照必须马上换掉。
     *  否则新事件 seq 比旧快照的 lastEventSeq 小，下次恢复时整段被跳过（恢复续跑后的头几条消息悄悄丢失） */
    @Test public void archivedLogForcesAFreshSnapshotSoNewEventsAreNotSkippedOnRestore()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        long previous=ChildTranscript.ownerLeaseMillis;
        ChildTranscript.ownerLeaseMillis=0L;   // 第二个转录对象就是“换了进程的续跑者”：这里不测写租约
        try{
            List<Message> messages=new ArrayList<Message>();
            messages.add(Message.system("system"));messages.add(Message.user("一"));
            ChildTranscript first=new ChildTranscript(snapshot,1000);
            first.save("running",messages,fields());          // 快照 lastEventSeq=2
            messages.add(Message.user("二"));messages.add(Message.user("三"));
            first.save("running",messages,fields());          // 事件 seq 3、4，没有新快照

            ChildTranscript resumed=new ChildTranscript(snapshot,1000);
            resumed.restore();
            resumed.rotateLog("retry");
            List<Message> after=new ArrayList<Message>(messages);after.add(Message.user("恢复后继续"));
            resumed.save("running",after,fields());           // 新日志里只有 seq 1 这一条事件

            ChildTranscript.Restored restored=transcript(snapshot).restore();
            assertEquals(5,restored.messages.size());
            assertEquals("恢复后继续",restored.messages.get(4).content);
        }finally{
            ChildTranscript.ownerLeaseMillis=previous;
        }
    }

    /** 重试 = 在同一条记录上从零开始一轮新的运行：旧记录归档后，崩溃恢复不能恢复成上一轮的内容 */
    @Test public void retryOverAnExistingRecordDoesNotRestoreThePreviousRun()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        long previous=ChildTranscript.ownerLeaseMillis;
        ChildTranscript.ownerLeaseMillis=0L;
        try{
            List<Message> previousRun=new ArrayList<Message>();
            previousRun.add(Message.system("system"));previousRun.add(Message.user("上一轮的任务"));previousRun.add(Message.user("上一轮做到一半"));
            new ChildTranscript(snapshot,1000).save("running",previousRun,fields());   // 上一轮的快照（3 条事件）

            ChildTranscript retry=new ChildTranscript(snapshot,1000);               // 新一轮运行：全新的转录对象
            retry.rotateLog("retry");
            List<Message> fresh=new ArrayList<Message>();
            fresh.add(Message.system("system"));fresh.add(Message.user("这一轮的任务"));
            retry.save("running",fresh,fields());                                   // 新日志只有 seq 1、2

            ChildTranscript.Restored restored=transcript(snapshot).restore();
            assertEquals(2,restored.messages.size());
            assertEquals("这一轮的任务",restored.messages.get(1).content);
        }finally{
            ChildTranscript.ownerLeaseMillis=previous;
        }
    }

    /** 快照里的大正文按内容寻址：与事件引用同一个文件，反复写快照不再成倍占盘 */
    @Test public void snapshotsReuseContentAddressedBlobs()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=new ChildTranscript(snapshot,1000);
        char[] chars=new char[70000];java.util.Arrays.fill(chars,'z');
        String big=new String(chars);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));messages.add(Message.user(big));
        log.save("running",messages,fields());            // 事件外置
        messages.add(Message.user("二"));
        log.save("paused",messages,fields());             // 快照外置
        log.save("failed_or_interrupted",messages,fields());
        try(java.util.stream.Stream<Path> files=Files.list(log.blobDir())) {
            assertEquals("同一份大正文只能有一个外置文件",1,files.count());
        }
        assertTrue(new String(Files.readAllBytes(snapshot),StandardCharsets.UTF_8).contains("\"messageRef\""));
        ChildTranscript.Restored restored=transcript(snapshot).restore();
        assertEquals(3,restored.messages.size());
        assertEquals(big,restored.messages.get(1).content);
        assertEquals("二",restored.messages.get(2).content);
    }

    // ==================== 2026-12-05 审查：恢复之后的第一次原地修改会丢 ====================

    /** 换一个转录对象 = 换了“续跑 / 重试的那个人”。同一个 JVM 里的两个对象不靠进程存活判断接管，这里只把写租约关掉 */
    private void withoutLease(Block block)throws Exception{
        long previous=ChildTranscript.ownerLeaseMillis;
        ChildTranscript.ownerLeaseMillis=0L;
        try{block.run();}finally{ChildTranscript.ownerLeaseMillis=previous;}
    }
    private interface Block{void run()throws Exception;}

    private static long lastEventSeqOf(Path snapshot)throws Exception{
        return new com.google.gson.JsonParser().parse(new String(Files.readAllBytes(snapshot),StandardCharsets.UTF_8))
                .getAsJsonObject().get("lastEventSeq").getAsLong();
    }

    /** 恢复出来的消息以前只登记签名、指纹留空，而比对只在旧指纹非空时才判改动：
     *  恢复后第一次原地修改既不生成事件也不写快照，再恢复还是旧内容 */
    @Test public void inPlaceEditRightAfterRestoreIsPersisted()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        withoutLease(()->{
            List<Message> messages=new ArrayList<Message>();
            messages.add(Message.assistant("a1"));messages.add(Message.assistant("a2"));messages.add(Message.assistant("a3"));
            new ChildTranscript(snapshot,1000).save("running",messages,fields());

            ChildTranscript resumed=new ChildTranscript(snapshot,1000);
            List<Message> restored=resumed.restore().messages;
            restored.get(1).content="改过的工具结果";
            restored.add(Message.user("u4"));
            resumed.save("running",restored,fields());

            ChildTranscript.Restored after=transcript(snapshot).restore();
            assertEquals(4,after.messages.size());
            assertEquals("恢复后的第一次原地修改必须落盘","改过的工具结果",after.messages.get(1).content);
            assertEquals("u4",after.messages.get(3).content);
        });
    }

    /** 恢复之后只是换了对象、内容没变（会话重新装载等）：不能因此每次都重写整份快照 */
    @Test public void equalContentReplacementAfterRestoreDoesNotRewriteTheSnapshot()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        withoutLease(()->{
            List<Message> messages=new ArrayList<Message>();
            messages.add(Message.system("system"));messages.add(Message.toolResult("c1","Read","结果"));messages.add(Message.user("二"));
            new ChildTranscript(snapshot,1000).save("running",messages,fields());
            long snapshotSeq=lastEventSeqOf(snapshot);

            ChildTranscript resumed=new ChildTranscript(snapshot,1000);
            List<Message> restored=resumed.restore().messages;
            Message equal=new Message();
            equal.role=restored.get(1).role;equal.content=new String(restored.get(1).content);equal.toolCallId=new String("c1");
            equal.name=new String("Read");equal.ts=restored.get(1).ts;equal.origin=restored.get(1).origin;equal.eventId=restored.get(1).eventId;
            restored.set(1,equal);
            restored.add(Message.user("三"));
            resumed.save("running",restored,fields());

            assertEquals("内容相同的对象替换不该重写快照",snapshotSeq,lastEventSeqOf(snapshot));
            ChildTranscript.Restored after=transcript(snapshot).restore();
            assertEquals(4,after.messages.size());
            assertEquals("三",after.messages.get(3).content);
        });
    }

    /** 快照没写成（磁盘满 / 目录只读）：跟踪项不能提前记成“新内容已在磁盘上”，否则之后的保存再也发现不了这处修改 */
    @Test public void failedSnapshotLeavesTheEditPendingUntilItIsWritten()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        ChildTranscript log=new ChildTranscript(snapshot,1000);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));messages.add(Message.user("一"));messages.add(Message.user("二"));
        log.save("running",messages,fields());

        messages.get(1).content="改过的工具结果";
        Path temp=snapshot.resolveSibling(snapshot.getFileName()+".tmp");
        Files.createDirectory(temp);                      // 占住快照临时文件的位置，让写快照失败
        try{log.save("running",messages,fields());fail("快照写不进去必须报错");}
        catch(java.io.IOException expected){/* 磁盘问题如实上抛 */}
        Files.delete(temp);

        log.save("running",messages,fields());            // 下一次保存必须仍然发现这处修改并补写快照
        assertEquals("写失败的那次修改不能就此丢失","改过的工具结果",transcript(snapshot).restore().messages.get(1).content);
    }

    /** 磁盘上只有快照、没有事件日志（升级前的记录 / 日志被人工清掉）：新事件要接着快照的序号往后记。
     *  以前序号从 1 记起，比快照的 lastEventSeq 小，下次恢复时整段被跳过 */
    @Test public void restoreWithoutALogContinuesTheSequenceAfterTheSnapshot()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        withoutLease(()->{
            ChildTranscript first=new ChildTranscript(snapshot,1000);
            List<Message> messages=new ArrayList<Message>();
            messages.add(Message.system("system"));messages.add(Message.user("一"));messages.add(Message.user("二"));
            first.save("running",messages,fields());      // 快照 lastEventSeq=3，日志里 3 条事件
            Files.delete(first.logFile());

            ChildTranscript resumed=new ChildTranscript(snapshot,1000);
            List<Message> restored=resumed.restore().messages;
            restored.add(Message.user("日志不在了之后的新消息"));
            resumed.save("running",restored,fields());

            ChildTranscript.Restored after=transcript(snapshot).restore();
            assertEquals(4,after.messages.size());
            assertEquals("日志不在了之后的新消息",after.messages.get(3).content);
        });
    }

    /** 没有事件日志的旧记录上重试：以前归档时因为没有日志可挪就直接返回，旧快照不作废，
     *  新一轮的快照要等到下一次周期快照才换掉——在那之前恢复出来的是上一轮的内容 */
    @Test public void archivingARecordWithoutALogStillForcesAFreshSnapshot()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        withoutLease(()->{
            List<Message> previousRun=new ArrayList<Message>();
            previousRun.add(Message.system("system"));previousRun.add(Message.user("上一轮的任务"));previousRun.add(Message.user("上一轮做到一半"));
            ChildTranscript first=new ChildTranscript(snapshot,1000);
            first.save("running",previousRun,fields());
            Files.delete(first.logFile());                // 升级前（只写整份 JSON）留下的记录

            ChildTranscript retry=new ChildTranscript(snapshot,1000);
            retry.rotateLog("retry");
            List<Message> fresh=new ArrayList<Message>();
            fresh.add(Message.system("system"));fresh.add(Message.user("这一轮的任务"));
            retry.save("running",fresh,fields());

            ChildTranscript.Restored restored=transcript(snapshot).restore();
            assertEquals(2,restored.messages.size());
            assertEquals("这一轮的任务",restored.messages.get(1).content);
        });
    }

    /** 没恢复、也没归档就直接往已有记录上写（新的调用路径 / 测试里很容易这么写）：
     *  旧日志必须挪到一边。否则新旧事件序号重复，下次恢复被判成“seq 缺口”而拒绝自动恢复 */
    @Test public void savingOverAnExistingRecordWithoutRestoringDoesNotCorruptIt()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        withoutLease(()->{
            List<Message> previousRun=new ArrayList<Message>();
            previousRun.add(Message.system("system"));previousRun.add(Message.user("上一轮"));
            new ChildTranscript(snapshot,1000).save("running",previousRun,fields());

            List<Message> currentRun=new ArrayList<Message>();
            currentRun.add(Message.system("system"));currentRun.add(Message.user("这一轮"));
            new ChildTranscript(snapshot,1000).save("running",currentRun,fields());

            ChildTranscript.Restored restored=transcript(snapshot).restore();
            assertEquals(2,restored.messages.size());
            assertEquals("这一轮",restored.messages.get(1).content);
            try(java.util.stream.Stream<Path> files=Files.list(snapshot.getParent())){
                assertTrue("旧日志要挪到一边，不能丢",files.anyMatch(p->p.getFileName().toString().contains(".superseded-")));
            }
        });
    }

    /** 结束时的保存（快照）失败了也不该继续占着写租约：这一次运行已经不会再写了 */
    @Test public void finishingRunReleasesTheLeaseEvenWhenItsLastSnapshotFails()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        Path owner=snapshot.resolveSibling("child.transcript.owner.json");
        ChildTranscript log=new ChildTranscript(snapshot,1000);
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));messages.add(Message.user("一"));
        log.save("running",messages,fields());
        assertTrue(Files.isRegularFile(owner));
        Path temp=snapshot.resolveSibling(snapshot.getFileName()+".tmp");
        Files.createDirectory(temp);
        try{log.save("failed_or_interrupted",messages,fields());fail("快照写不进去必须报错");}
        catch(java.io.IOException expected){/* 磁盘问题如实上抛 */}
        Files.delete(temp);
        assertFalse("结束后的写租约必须释放",Files.exists(owner));
    }

    /** 身份签名必须看得出任何一种持久化内容的原地修改：深层嵌套（以前深度封顶 4）、Map 的值、Set 的元素、
     *  父类字段、基本类型数组；transient 字段 Gson 不写，改了也不该触发重写 */
    @Test public void identitySignatureSeesEveryKindOfMutableState(){
        Node deep=new Node();Node current=deep;
        for(int i=0;i<9;i++){current.next=new Node();current=current.next;}
        current.leaf=new String("叶子");
        long before=ChildTranscript.identitySignature(deep,64,17L);
        current.leaf=new String("改过的叶子");
        assertTrue("深层容器里的原地修改必须改变签名",before!=ChildTranscript.identitySignature(deep,64,17L));

        State state=new State();
        state.values.put("k",new String("一"));state.tags.add("a");state.inherited=new String("父类");state.bytes=new byte[]{1,2};
        before=ChildTranscript.identitySignature(state,64,17L);
        state.ignored.append("不算数");
        assertTrue(before==ChildTranscript.identitySignature(state,64,17L));
        state.values.put("k",new String("二"));
        assertTrue("Map 里的值换了",before!=ChildTranscript.identitySignature(state,64,17L));
        before=ChildTranscript.identitySignature(state,64,17L);
        state.tags.add("b");
        assertTrue("集合增删",before!=ChildTranscript.identitySignature(state,64,17L));
        before=ChildTranscript.identitySignature(state,64,17L);
        state.inherited=new String("父类改了");
        assertTrue("父类字段",before!=ChildTranscript.identitySignature(state,64,17L));
        before=ChildTranscript.identitySignature(state,64,17L);
        state.bytes[1]=9;
        assertTrue("基本类型数组按内容",before!=ChildTranscript.identitySignature(state,64,17L));
    }
    private static class Node{Node next;String leaf;}
    private static class Parent{String inherited;}
    private static class State extends Parent{
        java.util.Map<String,Object> values=new java.util.HashMap<String,Object>();
        java.util.Set<String> tags=new java.util.HashSet<String>();
        byte[] bytes;
        transient StringBuilder ignored=new StringBuilder();
    }

    /** 身份签名成立的前提，Message 模型以后变动时在这里拦住：
     *  ① 不带自定义 JsonAdapter（适配器写出的内容不一定来自字段，签名看不到；枚举按常量身份比对，不受影响）；
     *  ② 不出现 Gson 从 transient 状态写出内容的类型（如 Calendar） */
    @Test public void messageModelKeepsTheIdentitySignatureSound(){
        java.util.Set<Class<?>> seen=new java.util.HashSet<Class<?>>();
        assertCovered(Message.class,seen);
    }
    private static void assertCovered(Class<?> type,java.util.Set<Class<?>> seen){
        if(!seen.add(type))return;
        for(Class<?> current=type;current!=null&&current!=Object.class;current=current.getSuperclass())
            for(java.lang.reflect.Field field:current.getDeclaredFields()){
                if(java.lang.reflect.Modifier.isStatic(field.getModifiers())||java.lang.reflect.Modifier.isTransient(field.getModifiers())
                        ||field.isSynthetic())continue;
                Class<?> t=field.getType();
                if(!t.isEnum())assertTrue("字段 "+field+" 带自定义 JsonAdapter：签名看不到适配器写出的内容，先扩展 ChildTranscript.identitySignature",
                        !field.isAnnotationPresent(com.google.gson.annotations.JsonAdapter.class));
                assertTrue("字段 "+field+" 的类型 Gson 从 transient 状态写出内容，身份签名覆盖不了",
                        !java.util.Calendar.class.isAssignableFrom(t));
                if(t.isPrimitive()||t==String.class||Number.class.isAssignableFrom(t)||t==Boolean.class||t==Character.class||t.isEnum())continue;
                if(t.isArray()){if(!t.getComponentType().isPrimitive())assertCovered(t.getComponentType(),seen);continue;}
                if(java.util.Collection.class.isAssignableFrom(t)||java.util.Map.class.isAssignableFrom(t))continue;
                assertCovered(t,seen);
            }
    }

    // ==================== 2026-12-05 审查：写租约不看原写入进程还在不在 ====================

    private static String runtimeName(){return java.lang.management.ManagementFactory.getRuntimeMXBean().getName();}
    private static String hostOf(String runtimeName){int at=runtimeName.indexOf('@');return at<0?"":runtimeName.substring(at+1);}
    private static void writeLease(Path snapshot,String process)throws Exception{
        JsonObject lease=new JsonObject();
        lease.addProperty("token","previous-owner");
        lease.addProperty("process",process);
        lease.addProperty("updatedAt",System.currentTimeMillis());
        String name=snapshot.getFileName().toString().replaceFirst("\\.json$","");
        Files.write(snapshot.resolveSibling(name+".transcript.owner.json"),new Gson().toJson(lease).getBytes(StandardCharsets.UTF_8));
    }
    private static boolean windows(){return System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).startsWith("windows");}

    /** 同机上一个已经退出的进程号：相当于崩溃 / 被杀 / 已关闭的那个 Minion */
    private static long exitedPid()throws Exception{
        org.junit.Assume.assumeTrue(windows());
        Process exited=new ProcessBuilder("cmd","/c","exit","0").start();
        long pid=-1;
        try{pid=com.minion.core.tools.ProcessCleanup.pidOf(exited);}
        finally{exited.waitFor();exited.getInputStream().close();exited.getErrorStream().close();}
        org.junit.Assume.assumeTrue(pid>0);
        return pid;
    }

    @Test public void freshLeaseOfAnExitedProcessIsTakenOverImmediately()throws Exception{
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        writeLease(snapshot,exitedPid()+"@"+hostOf(runtimeName()));
        List<Message> messages=new ArrayList<Message>();
        messages.add(Message.system("system"));messages.add(Message.user("一"));
        transcript(snapshot).save("completed",messages,fields());     // 以前：崩溃后 30 分钟内连收尾保存都被拒
        assertFalse("接管后租约归新的写入者，结束时照常释放",Files.exists(snapshot.resolveSibling("child.transcript.owner.json")));
        assertEquals(2,transcript(snapshot).restore().messages.size());
    }

    @Test public void freshLeaseOfALiveProcessIsStillHonoured()throws Exception{
        org.junit.Assume.assumeTrue(windows());
        Path snapshot=tmp.getRoot().toPath().resolve("child.json");
        Process alive=new ProcessBuilder("ping","-n","30","127.0.0.1").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(tmp.newFile("ping.log"))).start();
        try{
            long pid=com.minion.core.tools.ProcessCleanup.pidOf(alive);
            org.junit.Assume.assumeTrue(pid>0);
            writeLease(snapshot,pid+"@"+hostOf(runtimeName()));
            List<Message> messages=new ArrayList<Message>();
            messages.add(Message.system("system"));messages.add(Message.user("一"));
            try{transcript(snapshot).save("completed",messages,fields());fail("原写入进程还活着（或进程号被别的新进程复用），不能接管");}
            catch(java.io.IOException expected){assertTrue(expected.getMessage(),expected.getMessage().contains("另一个进程"));}
        }finally{alive.destroyForcibly();}
    }

    @Test public void leaseOfAnotherHostOrWithoutProcessIsStillHonoured()throws Exception{
        String[] processes={"12345@not-this-host","nonsense","",null};
        for(int i=0;i<processes.length;i++){
            Path snapshot=tmp.getRoot().toPath().resolve("lease-"+i+".json");
            writeLease(snapshot,processes[i]);
            List<Message> messages=new ArrayList<Message>();
            messages.add(Message.system("system"));messages.add(Message.user("一"));
            try{transcript(snapshot).save("running",messages,fields());fail("查不清原进程在不在的租约（"+processes[i]+"）不能接管");}
            catch(java.io.IOException expected){assertTrue(expected.getMessage(),expected.getMessage().contains("另一个进程"));}
        }
    }
}
