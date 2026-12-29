package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.Message;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.PathsGuard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Durable notification projection. Child/TaskState remains the execution authority.
 *
 *  <p>写盘失败的两种处理（WP13）：
 *  <ul>
 *    <li>admitted 写不上：这条通知没有交付，内存记录一并撤回，调用方退回内存通道——不得宣称通知已可靠入账；</li>
 *    <li>promoted / discarded 写不上：内存状态<b>不回退</b>。会话里已经有那条控制消息，回退成 admitted 会在下一个安全点
 *        再注入一遍；改为记下「待重写」，下一次 flush 或任何写盘补上。进程若在补写前退出，重启后由
 *        {@link #reconcile} 按控制消息里的通知 ID 对账。</li>
 *  </ul>
 */
final class ParentNotificationStore {
    static final String ADMITTED="admitted",PROMOTED="promoted",DISCARDED="discarded";
    private static final int MAX_RECORDS=512,MAX_TEXT=4000,MAX_FILE_BYTES=4*1024*1024;

    static final class Notice {
        String id,executionId,childId,taskId,status,text,transcript,state,reason,promotedMessageId;
        long revision,createdAt;
        /** 可选：子任务返回的真实证据路径与已核对的结构化成果清单；旧台账记录没有这两个字段，读出来是 null。 */
        List<String> evidencePaths;
        ChildArtifactManifest artifactManifest;
        Notice copy(){Notice n=new Notice();n.id=id;n.executionId=executionId;n.childId=childId;n.taskId=taskId;n.status=status;
            n.text=text;n.transcript=transcript;n.state=state;n.reason=reason;n.promotedMessageId=promotedMessageId;
            n.revision=revision;n.createdAt=createdAt;
            n.evidencePaths=evidencePaths==null?null:new ArrayList<String>(evidencePaths);
            n.artifactManifest=artifactManifest==null?null:artifactManifest.copy();return n;}
    }

    private final Path root,file;
    private final Gson gson=new GsonBuilder().setPrettyPrinting().create();
    private final List<Notice> records=new ArrayList<Notice>();
    /** 有状态迁移没写上盘：内存里的状态为准，下一次写盘补上 */
    private boolean dirty;
    private String lastWriteProblem,reportedProblem;

    ParentNotificationStore(Path root,String sessionId)throws IOException{
        this.root=root.toAbsolutePath().normalize();
        if(sessionId==null||!sessionId.matches("[A-Za-z0-9_-]{1,128}"))throw new IOException("会话ID不能用于通知台账");
        file=this.root.resolve(".minion/control-notices").resolve(sessionId+".json");
        if(!PathsGuard.inside(this.root.toString(),file))throw new IOException("通知台账越界");
        load();
    }

    private void load()throws IOException{
        if(!Files.exists(file))return;
        if(!Files.isRegularFile(file)||Files.size(file)>MAX_FILE_BYTES)throw new IOException("通知台账不存在/过大");
        Notice[] saved;
        try{saved=gson.fromJson(new String(Files.readAllBytes(file),StandardCharsets.UTF_8),Notice[].class);}
        catch(RuntimeException broken){throw new IOException("通知台账损坏，原文件未改动",broken);}
        if(saved==null||saved.length>MAX_RECORDS)throw new IOException("通知台账记录数非法");
        for(Notice n:saved)if(n==null||invalid(n.id)||invalid(n.taskId)||n.revision<1
                ||!Arrays.asList(ADMITTED,PROMOTED,DISCARDED).contains(n.state))throw new IOException("通知台账字段非法");
        records.addAll(Arrays.asList(saved));
    }

    synchronized Notice publish(String taskId,long revision,String executionId,String childId,String status,
                                String text,String transcript,String currentTaskId,long currentRevision)throws IOException{
        return publish(taskId,revision,executionId,childId,status,text,transcript,currentTaskId,currentRevision,null,null);
    }
    /** 带证据范围与成果清单的发布；两者都可为 null（无清单的子任务、开关关闭时与旧口径完全一致）。 */
    synchronized Notice publish(String taskId,long revision,String executionId,String childId,String status,
                                String text,String transcript,String currentTaskId,long currentRevision,
                                List<String> evidencePaths,ChildArtifactManifest artifactManifest)throws IOException{
        for(Notice old:records)if(Objects.equals(taskId,old.taskId)&&revision==old.revision
                &&Objects.equals(executionId,old.executionId))return null;
        Notice n=new Notice();n.id=UUID.randomUUID().toString();n.taskId=required(taskId);n.revision=revision;
        n.executionId=required(executionId);n.childId=childId;n.status=required(status);n.text=clip(text);n.transcript=transcript;
        n.createdAt=System.currentTimeMillis();
        n.evidencePaths=evidencePaths==null?null:new ArrayList<String>(evidencePaths);
        n.artifactManifest=artifactManifest==null?null:artifactManifest.copy();
        boolean current=Objects.equals(taskId,currentTaskId)&&revision==currentRevision;
        n.state=current?ADMITTED:DISCARDED;n.reason=current?null:"stale_revision";
        records.add(n);
        try{trim();save();trace(n);return n.copy();}catch(IOException|RuntimeException failed){records.remove(n);throw failed;}
    }

    synchronized List<Notice> pending(String taskId,long revision){
        List<Notice> out=new ArrayList<Notice>();
        for(Notice n:records)if(ADMITTED.equals(n.state)&&Objects.equals(taskId,n.taskId)&&revision==n.revision)out.add(n.copy());
        return out;
    }

    /** 把一批已经进入对话的通知标成 promoted。内存状态先推进；写盘失败不回退，只返回 false（已记为待重写）。
     *  返回 true = 台账与内存一致；false = 这一次迁移还没写上盘，{@link #flush()} 或下一次写盘会补。 */
    synchronized boolean promoted(List<Notice> batch,String messageId)throws IOException{
        if(batch==null||batch.isEmpty())return true;
        String id=required(messageId);
        boolean changed=false;
        for(Notice expected:batch){
            Notice actual=find(expected.id);
            if(actual==null||!ADMITTED.equals(actual.state))continue;
            actual.state=PROMOTED;actual.promotedMessageId=id;changed=true;trace(actual);
        }
        return !changed||persist();
    }

    synchronized boolean discardStale(String taskId,long revision,String reason)throws IOException{
        String why=required(reason);
        boolean changed=false;
        for(Notice n:records)if(ADMITTED.equals(n.state)&&(!Objects.equals(taskId,n.taskId)||revision!=n.revision)){
            n.state=DISCARDED;n.reason=why;changed=true;trace(n);
        }
        return !changed||persist();
    }

    /** 把上一次没写成的状态迁移补写出去。返回 true = 台账与内存一致。 */
    synchronized boolean flush(){return !dirty||persist();}

    /** 有没有状态迁移还没写上盘 */
    synchronized boolean dirty(){return dirty;}
    /** 最近一次写盘失败的原因（没有失败过为 null） */
    synchronized String lastWriteProblem(){return lastWriteProblem;}
    /** 还没告诉过用户的那一次写盘失败：同一种故障只报一次，写盘恢复后清零。没有就返回 null。 */
    synchronized String unreportedWriteProblem(){
        if(!dirty||Objects.equals(reportedProblem,lastWriteProblem))return null;
        reportedProblem=lastWriteProblem;return lastWriteProblem;
    }

    /** 重启对账：台账里还是 admitted、而对话里已经有带着它 ID 的控制消息（上次 promoted 没写上盘就退出了），
     *  按那条控制消息补记 promoted，不再注入第二遍。返回补记的条数；不自动开模型轮。 */
    synchronized int reconcile(Iterable<Message> delivered){
        Map<String,String> owners=new HashMap<String,String>();
        for(Message message:delivered){
            if(message==null||message.noticeIds==null)continue;
            String messageId=message.eventId==null?"":message.eventId;
            for(String notificationId:message.noticeIds)if(notificationId!=null&&!owners.containsKey(notificationId))
                owners.put(notificationId,messageId);
        }
        int settled=0;
        for(Notice n:records)if(ADMITTED.equals(n.state)&&n.id!=null&&owners.containsKey(n.id)){
            n.state=PROMOTED;n.promotedMessageId=owners.get(n.id);n.reason=null;settled++;
        }
        boolean consistent=settled==0?flush():persist();
        DiagnosticLog.info("child-notice","event=reconcile settled="+settled+" admitted="+count(ADMITTED)
                +" promoted="+count(PROMOTED)+" discarded="+count(DISCARDED)+" ledgerConsistent="+consistent);
        return settled;
    }

    synchronized int count(String state){int n=0;for(Notice record:records)if(Objects.equals(state,record.state))n++;return n;}
    synchronized List<Notice> snapshot(){List<Notice> out=new ArrayList<Notice>();for(Notice n:records)out.add(n.copy());return out;}
    Path file(){return file;}

    /** 写盘。失败时内存状态原样保留并记为待重写——这里的状态迁移（已进入对话 / 已作废）不会因为写不上盘而变得不成立。 */
    private boolean persist(){
        try{save();dirty=false;lastWriteProblem=null;reportedProblem=null;return true;}
        catch(IOException|RuntimeException failed){
            boolean first=!dirty||!Objects.equals(lastWriteProblem,String.valueOf(failed.getMessage()));
            dirty=true;lastWriteProblem=String.valueOf(failed.getMessage()==null?failed.getClass().getSimpleName():failed.getMessage());
            // 每个安全点都会来补写一次：同一种故障只记一行，不刷屏
            if(first)DiagnosticLog.warn("child-notice","ledger-write-failed state-kept-in-memory problem="+lastWriteProblem);
            return false;
        }
    }

    private void trace(Notice n){
        DiagnosticLog.info("child-notice","state="+n.state+" notification="+shortId(n.id)+" execution="+shortId(n.executionId)
                +" child="+shortId(n.childId)+" task="+shortId(n.taskId)+" revision="+n.revision
                +(n.promotedMessageId==null?"":" message="+shortId(n.promotedMessageId))
                +(n.reason==null?"":" reason="+n.reason));
    }
    private static String shortId(String value){return value==null?"-":value.length()<=8?value:value.substring(0,8);}

    private Notice find(String id){for(Notice n:records)if(n.id.equals(id))return n;return null;}
    private void trim(){
        while(records.size()>MAX_RECORDS){
            int remove=-1;for(int i=0;i<records.size();i++)if(!ADMITTED.equals(records.get(i).state)){remove=i;break;}
            if(remove<0)throw new IllegalStateException("待处理通知过多，请先恢复主会话");
            records.remove(remove);
        }
    }
    private void save()throws IOException{AtomicFiles.writeText(file,gson.toJson(records),StandardCharsets.UTF_8);}
    private static String required(String value)throws IOException{if(value==null||value.trim().isEmpty())throw new IOException("通知身份缺失");return value;}
    private static boolean invalid(String value){return value==null||value.trim().isEmpty();}
    private static String clip(String text){if(text==null)return "";return text.length()<=MAX_TEXT?text:text.substring(0,MAX_TEXT)+"…";}
}
