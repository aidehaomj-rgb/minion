package com.minion.core.agent;

import com.minion.core.tools.ToolArguments;

import com.google.gson.*;
import com.minion.core.tools.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Lazy per-task/revision adapter. Coordinator decisions alone never count as parent verification.
 * No model, filesystem scan, timer or restored job is started until a structured task is requested. */
public final class ChildTaskHost implements AutoCloseable {
    /** 子任务的终态：状态同步时不能被旧快照里的 running / queued 拉回去 */
    private static final List<String> FINISHED=Arrays.asList("returned_needs_review","partial_needs_review","failed_or_interrupted","failed","cancelled");
    private final TaskState state;
    private final Path root;
    private final String sessionId;
    private final String taskId;
    private final long revision;
    private final ChildTaskCoordinator coordinator;
    private final Runnable save;
    private final Gson gson=new Gson();
    private boolean recovered, closed;

    public ChildTaskHost(Path root,String sessionId,TaskState state,int capacity,
                         ChildTaskCoordinator.Runner runner,Runnable save)throws Exception {
        this(root,sessionId,state,capacity,runner,save,null,null,null);
    }
    public ChildTaskHost(Path root,String sessionId,TaskState state,int capacity,
                         ChildTaskCoordinator.Runner runner,Runnable save,Runnable externalWake)throws Exception {
        this(root,sessionId,state,capacity,runner,save,externalWake,null,null);
    }
    /** @param structuredArtifacts 开关 agent.structuredArtifacts.enabled；null 表示开启
     *  @param partialResults 开关 agent.partialResults.enabled；null 表示开启 */
    public ChildTaskHost(Path root,String sessionId,TaskState state,int capacity,
                         ChildTaskCoordinator.Runner runner,Runnable save,Runnable externalWake,
                         java.util.function.BooleanSupplier structuredArtifacts,java.util.function.BooleanSupplier partialResults)throws Exception {
        this.state=state;this.taskId=state.id;this.revision=state.revision();this.save=save;this.root=root;this.sessionId=sessionId;
        coordinator=new ChildTaskCoordinator(root,taskId,revision,capacity,runner,externalWake,structuredArtifacts,partialResults);
        Path journal=root.resolve(".minion/child-coordination").resolve(component(sessionId))
                .resolve(component(taskId)+"-r"+revision+".json");
        try{if(Files.exists(journal)){coordinator.restoreFromFile(journal);recovered=true;}else coordinator.journal(journal);}
        catch(Exception e){coordinator.close();throw e;}
    }
    private static String component(String s)throws IOException {
        if(s==null||!s.matches("[A-Za-z0-9_-]{1,128}"))throw new IOException("协调记录ID非法");return s;
    }
    public ChildTaskCoordinator coordinator(){return coordinator;}
    public void wakeWaiters(){coordinator.wakeWaiters();}
    public boolean matches(){synchronized(state){return Objects.equals(taskId,state.id)&&revision==state.revision();}}
    /** 当前修订是否登记过协调子任务 */
    public boolean hasRecords(){return !coordinator.snapshot().records.isEmpty();}
    public ToolResult submit(JsonObject args){
        if(!matches()||closed)return ToolResult.errorWithoutSideEffects("子任务所属修订已失效，请重新读取当前要求");
        if(recovered)return ToolResult.errorWithoutSideEffects("已恢复协调记录，先child_status核对；child_resume_queue需明确旧执行已退出的依据，不自动重放");
        // 文案给出当前修订号：模型抄到旧修订号时能直接改成正确的值
        if(!args.has("revision")||args.get("revision").isJsonNull())return ToolResult.errorWithoutSideEffects("缺少 revision：当前任务修订号为 "+revision+"（任务状态里“指令修订: "+revision+"”）");
        if(args.get("revision").getAsLong()!=revision)return ToolResult.errorWithoutSideEffects("revision 已过期：当前任务修订号为 "+revision+"，收到 "+args.get("revision")
                +"。用户指令已变更，请按最新指令重新派发，不要把旧分工送入新指令");
        ToolResult result=coordinator.submit(args);sync();return result;
    }
    /** 批量登记：守卫与单条 submit 完全一致；整批原子，任一条非法整批不登记。 */
    public ToolResult submitBatch(JsonObject args){
        if(!matches()||closed)return ToolResult.errorWithoutSideEffects("子任务所属修订已失效，请重新读取当前要求");
        if(recovered)return ToolResult.errorWithoutSideEffects("已恢复协调记录，先child_status核对；child_resume_queue需明确旧执行已退出的依据，不自动重放");
        if(!args.has("revision")||args.get("revision").isJsonNull())return ToolResult.errorWithoutSideEffects("缺少 revision：当前任务修订号为 "+revision+"（任务状态里“指令修订: "+revision+"”）");
        if(args.get("revision").getAsLong()!=revision)return ToolResult.errorWithoutSideEffects("revision 已过期：当前任务修订号为 "+revision+"，收到 "+args.get("revision")
                +"。用户指令已变更，请按最新指令重新派发，不要把旧分工送入新指令");
        if(!args.has("assignments")||!args.get("assignments").isJsonArray())return ToolResult.errorWithoutSideEffects("批量登记需要 assignments 数组：每个元素是一条子任务分工");
        JsonArray items=args.getAsJsonArray("assignments");
        if(items.size()==0||items.size()>64)return ToolResult.errorWithoutSideEffects("assignments 须为 1..64 条分工，收到 "+items.size());
        List<JsonObject> parsed=new ArrayList<JsonObject>();
        for(JsonElement e:items){
            if(!e.isJsonObject())return ToolResult.errorWithoutSideEffects("assignments 元素必须是对象（含 stepId/description/scope/acceptance 等）");
            parsed.add(e.getAsJsonObject());
        }
        try{
            List<ChildTaskCoordinator.Record> records=coordinator.submitBatchArgs(parsed);
            sync();
            return ToolResult.success("已批量登记排队 "+records.size()+" 条（不是子任务完成），依赖就绪即并行执行，主Agent需复核：\n"+gson.toJson(records));
        }catch(Exception e){return ToolResult.errorWithoutSideEffects("子任务批量未登记: "+e.getMessage());}
    }
    public void sync(){
        ChildTaskCoordinator.Snapshot snapshot=coordinator.snapshot();
        synchronized(state){
            // 先按 id 建索引：以前每条记录都 state.child(id) 线性扫一遍 children（records × children）
            java.util.Map<String,TaskState.Child> byId=new java.util.HashMap<String,TaskState.Child>();
            for(TaskState.Child c:state.children)if(c.id!=null)byId.put(c.id,c);
            for(ChildTaskCoordinator.Record r:snapshot.records)if(r.childId!=null){
                TaskState.Child child=byId.get(r.childId);
                if(child==null){
                    child=new TaskState.Child();child.id=r.childId;child.taskId=r.taskId;child.revision=r.revision;
                    child.coordinatedStep=r.assignment.stepId;child.coordinatedAttempt=r.attempt;child.assignment=r.assignment.description;child.mode=r.assignment.mode;
                    child.allowedTools=r.assignment.allowedTools;child.model=r.resolvedModelName;child.isolatedOutput=r.assignment.isolatedOutput||r.assignment.requiresMerge;
                    child.outputDir=r.executionRoot;child.transcript=root.resolve(".minion/subagents").resolve(sessionId).resolve(r.childId+".json").toString();
                    List<TaskState.Child> next=new ArrayList<TaskState.Child>(state.children);next.add(child);state.children=next;
                }
                String status=r.status;
                // OutputMerge owns these states. Never turn a merge into a plain "reviewed" result.
                if("reviewed".equals(status)&&Arrays.asList("merged_needs_validation","validated","merge_failed_needs_review").contains(child.status))continue;
                // 快照取在加锁之前，可能早于子线程自己的收尾：已是终态的子任务不能被旧快照里的 running 拉回去——
                // 子线程收尾后会再读一次状态，被拉回去就会把自己判成失败（曾表现为协调用例偶发“未达到 returned_needs_review”）
                if(!closed&&("running".equals(status)||"queued".equals(status))&&FINISHED.contains(child.status))continue;
                if(r.resolvedModelName!=null)state.configureChild(r.childId,child.mode,child.allowedTools,r.resolvedModelName,child.transcript);
                state.setChildModelTier(r.childId,r.resolvedTier);
                state.setChildStatus(r.childId,closed?"superseded":status);
            }
        }
    }
    public JsonObject status(int offset,int limit){
        sync();ChildTaskCoordinator.Snapshot snapshot=coordinator.snapshot();JsonObject out=new JsonObject();
        out.addProperty("type","minion.child-coordination.v1");out.addProperty("taskId",taskId);out.addProperty("revision",revision);
        out.addProperty("currentRevision",state.revision());out.addProperty("recoveryHold",recovered);
        out.addProperty("activeExecutions",coordinator.activeExecutions());out.addProperty("total",snapshot.records.size());
        out.addProperty("capacity",coordinator.capacity());
        if(coordinator.controlError()!=null){out.addProperty("controlError",coordinator.controlError());
            out.addProperty("controlNote","协调记录落盘失败，派发已暂停并每 5 秒自动重试；已返回的可 child_review，失败的可 child_dismiss / child_retry");}
        if(coordinator.capacity()==0){int waiting=0;for(ChildTaskCoordinator.Record r:snapshot.records)if("queued".equals(r.status))waiting++;
            if(waiting>0)out.addProperty("note","容量为 0，"+waiting+" 个排队子任务不会启动；用 child_capacity(capacity=k) 恢复");}
        // 需要主 Agent 处理的记录一步说清该做什么：以前这些记录只在 blocking() 里拦住收尾，模型不知道该调哪个动作
        JsonArray attention=new JsonArray();
        for(ChildTaskCoordinator.Record r:snapshot.records){String hint=attentionHint(r);if(hint!=null)attention.add(hint);}
        if(attention.size()>0)out.add("needsAttention",attention);
        int start=Math.max(0,Math.min(offset,snapshot.records.size())),end=Math.min(snapshot.records.size(),start+Math.max(1,Math.min(16,limit)));
        JsonArray records=new JsonArray();for(ChildTaskCoordinator.Record r:snapshot.records.subList(start,end)){
            JsonObject item=new JsonObject();item.addProperty("stepId",r.assignment.stepId);item.addProperty("attempt",r.attempt);
            item.addProperty("childId",r.childId);item.addProperty("mode",r.assignment.mode);item.addProperty("status",r.status);
            item.addProperty("modelTier",r.resolvedTier);item.addProperty("resolvedModel",r.resolvedModelName);
            item.add("scope",gson.toJsonTree(r.assignment.scope));item.add("dependsOn",gson.toJsonTree(r.assignment.dependsOn));
            item.addProperty("acceptance",clip(r.assignment.acceptance,1200));item.addProperty("error",clip(r.error,1200));
            item.addProperty("executionRoot",r.executionRoot);item.addProperty("requiresMerge",r.assignment.requiresMerge);
            // 运行中的记录带上进展：主 Agent（和用户）据此判断谁卡住了，决定等待还是 child_cancel
            if(r.childId!=null&&r.startedAt>0)item.addProperty("runningSeconds",Math.max(0,(System.currentTimeMillis()-r.startedAt)/1000));
            if("queued".equals(r.status)||"running".equals(r.status)){
                long now=System.currentTimeMillis(),anchor="queued".equals(r.status)?r.submittedAt:r.startedAt;
                long timeoutLimit="queued".equals(r.status)?r.assignment.queueTimeoutMillis:r.assignment.timeoutMillis;
                if(anchor>0&&timeoutLimit>0){
                    long remaining=Math.max(0,anchor+timeoutLimit-now);
                    if("queued".equals(r.status))item.addProperty("queueSeconds",Math.max(0,(now-anchor)/1000));
                    item.addProperty("remainingTimeoutSeconds",remaining/1000);
                    if(remaining<=timeoutLimit/5)item.addProperty("timeoutWarning",true);
                }
            }
            if(r.childId!=null&&coordinator.executionAlive(r.assignment.stepId))
                item.addProperty("threadAlive",true);   // 记录已终态（超时/取消/失败）但线程还没退出：名额、写租约、写闸门仍被它占着
            if(coordinator.waitingForWriteLease(r.assignment.stepId))
                item.addProperty("waitingForWriteLease",true);   // 在等别的会话 / 旧 attempt 的同范围子任务释放写租约
            if("running".equals(r.status)&&r.childId!=null){
                TaskState.Child beat=state.child(r.childId);
                if(beat!=null&&beat.lastProgressAt>0){
                    long now=System.currentTimeMillis();
                    item.addProperty("idleSeconds",Math.max(0,(now-beat.lastProgressAt)/1000));
                    item.addProperty("emptyRounds",beat.emptyRounds);
                }
            }
            if(r.outcome!=null){item.addProperty("summary",clip(r.outcome.summary,2000));item.addProperty("acceptanceReport",clip(r.outcome.acceptanceReport,2000));item.add("evidencePaths",gson.toJsonTree(r.outcome.evidencePaths));}
            String artifactSummary=ChildResultPresenter.line(r);if(artifactSummary!=null)item.addProperty("artifactSummary",artifactSummary);
            if(r.partial){item.addProperty("partial",true);item.addProperty("partialAccepted",r.partialAccepted);}
            records.add(item);
        }out.add("records",records);out.addProperty("nextOffset",end);return out;
    }
    /** 需要主 Agent 处理的记录：一句话说清状态、原因和下一步该调的动作；不需要处理的返回 null */
    private String attentionHint(ChildTaskCoordinator.Record r){
        String step=r.assignment.stepId,status=r.status;
        if("returned_needs_review".equals(status))return step+" 已返回待复核：实际 Read 证据文件后 child_review(stepId="+step+",attempt="+r.attempt+",receiptIds=…,note=…)";
        if("partial_needs_review".equals(status))return step+" 已部分返回待复核（成果不完整，下游未放行也未取消）：实际 Read 证据并核对不完整范围后 child_review(stepId="+step+",attempt="+r.attempt+",receiptIds=…,note=写明接受的是哪部分不完整范围) 接受，或 child_reject(stepId="+step+",attempt="+r.attempt+",reason=…) 按失败处理";
        if("merged_needs_validation".equals(status))return step+" 已合并待联合验证";
        if(Arrays.asList("failed","timed_out","interrupted_needs_review").contains(status))
            return step+" ["+status+"] "+clip(r.error,200)+"："+(coordinator.executionAlive(step)?"旧执行线程尚未退出，先 child_wait 等它退出；":"")
                    +"核对副作用后 child_retry(stepId="+step+",attempt="+r.attempt+",sideEffectsChecked=true,note=…) 重试，或 child_dismiss(stepId="+step+",attempt="+r.attempt+",note=…) 放弃";
        if("cancelled".equals(status)&&r.error!=null&&r.error.startsWith("依赖未通过: "))
            return step+" 因上游 "+r.error.substring("依赖未通过: ".length())+" 失败被取消：上游处理完后 child_dismiss(stepId="+step+",attempt="+r.attempt+",note=…)，或上游重试成功后 child_retry";
        return null;
    }
    public String blocking(){
        if(!matches())return null;if(recovered)return "子任务协调记录重启后等待人工核对，不自动重放。依次：① child_status 核对；② 对 interrupted_needs_review / failed 的记录逐条 child_dismiss 或 child_retry(sideEffectsChecked=true)；③ 最后 child_resume_queue(note=旧进程已退出的依据) 恢复排队任务";
        if(coordinator.controlError()!=null)for(ChildTaskCoordinator.Record r:coordinator.snapshot().records)
            if("queued".equals(r.status)||"running".equals(r.status))
                return "子任务协调器故障: "+coordinator.controlError()+"（落盘每 5 秒自动重试；子线程结束后可 child_status 核对、child_dismiss / child_retry）";
        for(ChildTaskCoordinator.Record r:coordinator.snapshot().records){
            boolean explicitlyCancelled="cancelled".equals(r.status)
                    && r.error!=null && !r.error.startsWith("依赖未通过:") && !"协调器关闭".equals(r.error);
            if(!Arrays.asList("reviewed","validated").contains(r.status)&&!explicitlyCancelled)
                return "子任务 "+r.assignment.stepId+" ["+r.status+"]；使用AgentControl child_status/child_review/child_cancel/child_wait核对";
            if(!explicitlyCancelled&&r.assignment.requiresMerge&&!"validated".equals(r.status))
                return "子任务 "+r.assignment.stepId+" 尚未合并和联合验证";
        }return null;
    }
    /** Parent sleeps without billing model calls when all available work is physically executing.
     * Any result/failure needing review wakes the parent; blocked dependencies are not counted as running. */
    public boolean onlyExecuting(){
        return shouldWait("any");
    }
    private boolean shouldWait(String mode){
        if(recovered||closed)return false;
        List<ChildTaskCoordinator.Record> records=coordinator.snapshot().records;
        Map<String,ChildTaskCoordinator.Record> byId=new HashMap<String,ChildTaskCoordinator.Record>();
        for(ChildTaskCoordinator.Record r:records)byId.put(r.assignment.stepId,r);
        if("all".equals(mode)){
            for(ChildTaskCoordinator.Record r:records){
                boolean explicitlyCancelled=isExplicitlyCancelled(r);
                if(coordinator.executionAlive(r.assignment.stepId))return true;   // 线程还没退出（超时/取消后收尾中）：名额与写租约仍被占着，等它
                if(explicitlyCancelled)continue;
                if(r.assignment.requiresMerge&&"reviewed".equals(r.status))return false;
                if("running".equals(r.status))return true;
                if("queued".equals(r.status)&&coordinator.capacity()>0&&dependenciesReady(r,byId))return true;
            }
            return false;
        }
        boolean pending=false;
        for(ChildTaskCoordinator.Record r:records){
            if(coordinator.executionAlive(r.assignment.stepId)){pending=true;continue;}
            if(isExplicitlyCancelled(r))continue;
            // A result needing parent review wakes the parent immediately. Old reviewed/validated
            // records do not disable waiting for a newer concurrent batch.
            if(r.assignment.requiresMerge&&"reviewed".equals(r.status))return false;
            if(Arrays.asList("returned_needs_review","partial_needs_review","failed","timed_out",
                    "interrupted_needs_review","merged_needs_validation").contains(r.status))return false;
            if("running".equals(r.status))pending=true;
            if("queued".equals(r.status)&&coordinator.capacity()>0&&dependenciesReady(r,byId))pending=true;
        }
        return pending;
    }
    private static boolean isExplicitlyCancelled(ChildTaskCoordinator.Record r){
        return "cancelled".equals(r.status)&&r.error!=null
                &&!r.error.startsWith("依赖未通过:")&&!"协调器关闭".equals(r.error);
    }
    private static boolean dependenciesReady(ChildTaskCoordinator.Record r,
                                             Map<String,ChildTaskCoordinator.Record> byId){
        for(String dependency:r.assignment.dependsOn){
            ChildTaskCoordinator.Record dep=byId.get(dependency);
            if(dep==null)return false;
            if("validated".equals(dep.status))continue;
            if(!dep.assignment.requiresMerge&&"reviewed".equals(dep.status))continue;
            return false;
        }
        return true;
    }
    public boolean mutationsPending(){
        if(coordinator.activeWorkerExecutions()>0)return true;
        if(closed||recovered||coordinator.capacity()==0)return false;
        List<ChildTaskCoordinator.Record> records=coordinator.snapshot().records;
        Map<String,ChildTaskCoordinator.Record> byId=new HashMap<String,ChildTaskCoordinator.Record>();
        for(ChildTaskCoordinator.Record r:records)byId.put(r.assignment.stepId,r);
        for(ChildTaskCoordinator.Record r:records)
            if("worker".equals(r.assignment.mode)&&"running".equals(r.status))return true;
        for(ChildTaskCoordinator.Record r:records)if("worker".equals(r.assignment.mode)&&"queued".equals(r.status)){
            boolean ready=true;for(String dependency:r.assignment.dependsOn){ChildTaskCoordinator.Record dep=byId.get(dependency);
                if(dep==null||!("validated".equals(dep.status)||!dep.assignment.requiresMerge&&"reviewed".equals(dep.status)))ready=false;
            }if(ready)return true;
        }
        return false;
    }
    public ToolResult control(JsonObject args)throws Exception {
        if(!matches()||closed)return ToolResult.errorWithoutSideEffects("协调记录不属于当前指令修订");
        String action=text(args,"action"),step=text(args,"stepId"),note=text(args,"note");
        if("child_status".equals(action))return ToolResult.success(status(number(args,"offset",0),number(args,"limit",8)).toString());
        if("child_wait".equals(action)){
            int timeout=number(args,"timeoutMillis",10000);if(timeout<0||timeout>30000)return ToolResult.errorWithoutSideEffects("等待须为0..30000毫秒");
            String mode=text(args,"mode");
            if(mode==null||mode.trim().isEmpty())mode="any";
            mode=mode.trim().toLowerCase(Locale.ROOT);
            if(!Arrays.asList("any","all").contains(mode))
                return ToolResult.errorWithoutSideEffects("child_wait mode只支持any（任一返回/失败即醒）或all（所有执行静止后醒）");
            // 2026-12-13 WP13：条件等待，不再 50ms 轮询。子任务结束、线程退出、取消、容量变化时协调器会叫醒这里；
            // 参数和返回的 JSON 与以前相同（0ms 只查一次，上限 30 秒）
            final String waitMode=mode;
            coordinator.awaitCondition(()->shouldWait(waitMode),timeout);
            return ToolResult.success(status(number(args,"offset",0),number(args,"limit",8)).toString());
        }
        if(note.trim().isEmpty())return ToolResult.errorWithoutSideEffects("协调控制必须有note实际依据");
        if("child_resume_queue".equals(action)){coordinator.confirmRecoveryQuiescent(note);recovered=false;save.run();return ToolResult.success(status(0,8).toString());}
        if("child_capacity".equals(action)){
            // 缺省 = 保持当前容量，不能悄悄降到 2。越界在这里就说清上限，不让它变成一句“容量越界”
            int maximum=coordinator.maximum(),capacity=number(args,"capacity",coordinator.capacity());
            if(capacity<0||capacity>maximum)
                return ToolResult.errorWithoutSideEffects("容量越界：capacity 只能是 0.."+maximum+"（上限 = agent.childConcurrency="+maximum
                        +"，运行期只能在这个范围内调整；要调高请改 config.properties 的 agent.childConcurrency）");
            coordinator.setCapacity(capacity);return ToolResult.success(status(0,8).toString());
        }
        ChildTaskCoordinator.Record r=coordinator.record(step);if(r==null)return ToolResult.errorWithoutSideEffects("stepId未登记");
        int attempt=number(args,"attempt",0);if(attempt!=r.attempt)return ToolResult.errorWithoutSideEffects("需child_status中的当前attempt，防止过期控制");
        if("child_cancel".equals(action))coordinator.cancel(step,note);
        else if("child_dismiss".equals(action))coordinator.dismissFromParent(step,attempt,note);
        else if("child_retry".equals(action)){
            if(!args.has("sideEffectsChecked")||!args.get("sideEffectsChecked").getAsBoolean())return ToolResult.errorWithoutSideEffects("重试需sideEffectsChecked=true，先实际核对未知副作用；不自动重放");
            coordinator.retryFromParent(step,attempt,note,true);
        }else if("child_review".equals(action)){
            List<String> receipts=receipts(args);validateReview(r,receipts);
            coordinator.reviewFromParent(step,attempt,note,receipts);
            if(r.childId!=null)state.reviewChild(r.childId);
        }else if("child_reject".equals(action))coordinator.rejectFromParent(step,attempt,note);
        else return ToolResult.errorWithoutSideEffects("未知子任务控制动作");
        sync();save.run();return ToolResult.success(status(0,8).toString());
    }
    private void validateReview(ChildTaskCoordinator.Record r,List<String> ids)throws Exception {
        if(ids.isEmpty())throw new IOException("需主Agent实际读取/验证子结果后的receiptIds，不能以状态查询冒充复核");
        boolean fileRead=false;synchronized(state){for(String id:ids){TaskState.Evidence found=null;
            for(TaskState.Evidence e:state.evidence)if(id.equals(e.id)&&"root".equals(e.scope)&&e.success&&Objects.equals(taskId,e.taskId)&&e.time>=r.finishedAt&&!Arrays.asList("AgentControl","task","TodoWrite","TodoRead","Context","DiscoverTools").contains(e.tool))found=e;
            if(found==null)throw new IOException("回执不是子结果返回后的当前主任务实际成功动作: "+id);
            if(found.file!=null&&"unchanged".equals(found.file.verify()))for(FileEvidence expected:r.evidence)
                if(Objects.equals(expected.path,found.file.path)&&Objects.equals(expected.sha256,found.file.sha256))fileRead=true;
        }}String transcript=root.resolve(".minion/subagents").resolve(sessionId).resolve(r.childId+".json").toString();
        // 只读子任务（explore）的证据只有记录文件本身：没有改动的文件可核对，主任务的实际成功回执就够了
        boolean fileEvidence=false;for(FileEvidence expected:r.evidence)if(expected!=null&&expected.path!=null&&!expected.path.equals(transcript))fileEvidence=true;
        if(!fileRead&&fileEvidence)throw new IOException("至少实际Read/验证一个子任务返回的证据文件，再登记其主Agent回执ID");
    }
    /** Mirror existing OutputMerge facts; coordinator cannot invent a merge or accept stale tests. */
    public void refreshMerges(Workspace workspace,com.minion.core.checkpoint.CheckpointStore checkpoints)throws Exception {
        for(ChildTaskCoordinator.Record r:coordinator.snapshot().records){
            if(!r.assignment.requiresMerge||r.childId==null||!"reviewed".equals(r.status))continue;
            OutputMerge.MergeRecord merge=new OutputMerge(workspace,checkpoints).record(taskId,r.childId);
            if(merge==null||!"validated".equals(merge.status))continue;
            boolean fresh=true;
            for(OutputMerge.AppliedFile file:merge.files)if(!Objects.equals(file.afterHash,FileEvidence.digest(Paths.get(file.target))))fresh=false;
            synchronized(state){for(String id:merge.validationReceiptIds){boolean found=false;for(TaskState.Evidence e:state.evidence)
                if(id.equals(e.id)&&Objects.equals(taskId,e.taskId)&&"root".equals(e.scope))
                    for(String kind:Arrays.asList("test","build","command"))if(TaskValidation.passed(e,kind,p->PathsGuard.inside(workspace.workDir(),p)))found=true;
                if(!found)fresh=false;
            }}if(!fresh||merge.validationReceiptIds.isEmpty())continue;
            List<String> paths=new ArrayList<String>();for(OutputMerge.AppliedFile f:merge.files)paths.add(f.target);
            coordinator.markMerged(r.assignment.stepId,r.attempt,paths);
            coordinator.validateFromParent(r.assignment.stepId,r.attempt,true,merge.validationReport,merge.validationReceiptIds);
            // 合并已联合验证：这个 worktree 的使命结束，顺手清掉（Claude Code 的子 Agent 结束时同样 cleanupWorktreeIfNeeded）；
            // 清不掉（有改动 / 被占用）就留着，不影响已验证的状态
            if(r.childId!=null)try{new ChildTaskIsolation(root).remove("child-"+r.childId);}catch(Exception keep){/* 保留给用户 */}
            // 重试过的分工：之前各次尝试的 worktree 也一并清（干净的才清；有改动 / 仍占用的留给用户）——
            // 以前重试总是新建 worktree，旧的只有 dismiss 才清，重试后合并成功的那条会一直留着（2026-12-03）
            if(r.previousAttempts!=null)for(ChildTaskCoordinator.Attempt prior:r.previousAttempts)
                if(prior.isolation!=null)try{new ChildTaskIsolation(root).remove(prior.isolation.name);}catch(Exception keep){/* dirty / 仍占用：保留 */}
        }
    }
    public void cancelAll(String reason){try{coordinator.cancelAll(reason);}catch(Exception ignored){}sync();}
    @Override public void close(){closed=true;coordinator.close();sync();}
    /**
     * 修订退役时留给主 Agent 的旧回执（2026-12-03）：修订一变，协调记录按修订分文件、旧修订已结束的子任务又从任务状态里过滤掉，
     * 旧回执就从模型视野里消失，主 Agent 可能重复做已经做过的事。这里把已返回 / 已失败 / 已合并的记录各压成一行，
     * 由 AgentLoop 在退役时作为控制通知排空进历史。没有可交代的记录返回 null。
     */
    String retiredReceiptsNote(long currentRevision){
        List<ChildTaskCoordinator.Record> records=coordinator.snapshot().records;
        StringBuilder out=new StringBuilder();int lines=0,omitted=0;
        for(ChildTaskCoordinator.Record r:records){
            boolean terminal=Arrays.asList("returned_needs_review","partial_needs_review","reviewed","merged_needs_validation","validated","validation_failed",
                    "failed","timed_out","interrupted_needs_review","cancelled","failed_needs_review").contains(r.status==null?"":r.status);
            boolean hasOutcome=r.outcome!=null&&r.outcome.summary!=null&&!r.outcome.summary.trim().isEmpty();
            if(!terminal&&!hasOutcome)continue;
            if(lines>=8){omitted++;continue;}
            StringBuilder line=new StringBuilder("- ").append(r.assignment.stepId).append(" [").append(r.status).append("] attempt ").append(r.attempt);
            if(hasOutcome)line.append("：").append(clip(r.outcome.summary,400));
            if(r.error!=null)line.append("；错误: ").append(clip(r.error,200));
            if(r.outcome!=null&&r.outcome.evidencePaths!=null&&!r.outcome.evidencePaths.isEmpty()){
                line.append("；证据: ");int n=0;for(String p:r.outcome.evidencePaths){if(n++>=4){line.append("…");break;}if(n>1)line.append(", ");line.append(p);}
            }
            out.append('\n').append(line);lines++;
        }
        if(lines==0)return null;
        String head="[旧分工回执·修订 "+revision+"→"+currentRevision+"] 用户指令已修订，旧分工已停止、不自动重派。"
                +"以下是旧修订下已返回或已结束的子任务结果：已完成证据仍可核对，与最新指令冲突的要求和计划不得生成当前待办，"
                +"已做过的事不要重复做；完整记录在 .minion/child-coordination 下修订 "+revision+" 的文件里。";
        if(omitted>0)out.append('\n').append("（另有 ").append(omitted).append(" 条未列出，见完整记录）");
        return head+out;
    }
    private static String text(JsonObject o,String k){return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";}
    private static int number(JsonObject o,String k,int fallback){return ToolArguments.integer(o,k,fallback);}
    private static List<String> receipts(JsonObject args){List<String> out=new ArrayList<String>();for(String s:text(args,"receiptIds").split("[,;；\\s]+"))if(!s.isEmpty())out.add(s);return out;}
    private static String clip(String s,int n){return s==null?null:s.length()<=n?s:s.substring(0,n)+"…[见原记录]";}
}
