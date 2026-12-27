package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.context.ContextManager;
import com.minion.core.context.AutoMemoryExtractor;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.llm.UsageTracker;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionStore;
import com.minion.core.storage.HistoryArchive;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 运行任务账本与后台工作登记（W17 从 AgentLoop 拆出）：账本的打开与随任务重置、后台工作起止登记、
 * 从右侧运行面板停止各类作业、回合末等待外部作业落定。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 AgentLoop 里，经 agentLoop 读写；AgentLoop 上留一行转调。
 */
final class RuntimeLedger {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final AgentLoop agentLoop;

    RuntimeLedger(AgentLoop agentLoop) { this.agentLoop = agentLoop; }

    void resetRuntimeJobScope() {
        agentLoop.runtimeJobWait.cancel();
        com.minion.core.tools.dev.ProcessTool old=agentLoop.boundProcessTool;
        if(old!=null){old.shutdown();agentLoop.registry.replaceInstance(old,new com.minion.core.tools.dev.ProcessTool(agentLoop.workspace));}
        agentLoop.boundProcessTool=null;
        for(com.minion.core.tools.db.DbTool db:agentLoop.boundDatabaseTools){db.shutdown();agentLoop.registry.replaceInstance(db,db.freshForSession());}
        agentLoop.boundDatabaseTools.clear();
        RuntimeJobRegistry jobs=agentLoop.runtimeJobs;agentLoop.runtimeJobs=null;
        if(jobs!=null)try{jobs.close();}catch(java.io.IOException failed){agentLoop.ui.onWarning("旧运行任务账本关闭失败："+failed.getMessage());}
        agentLoop.runtimeJobProblem=null;agentLoop.observedJobs.clear();agentLoop.boundProgressBudget=null;
        agentLoop.runtimeJobWait=new RuntimeJobCancellation();
    }

    RuntimeJobRegistry runtimeJobs() throws java.io.IOException {
        if(agentLoop.runtimeJobs==null) {
            java.nio.file.Path path=java.nio.file.Paths.get(agentLoop.workspace.workDir(),".minion","runtime-jobs",agentLoop.session.id+".json");
            if(!com.minion.core.tools.PathsGuard.inside(agentLoop.workspace.workDir(),path))throw new java.io.IOException("运行任务账本越界");
            agentLoop.runtimeJobs=new RuntimeJobRegistry(path);
        }
        agentLoop.runtimeJobs.bindTask(agentLoop.session.taskState.id,agentLoop.session.taskState.revision());agentLoop.runtimeJobProblem=null;return agentLoop.runtimeJobs;
    }

    /** 把一件后台工作记进运行任务账本并标为 status（归属当前任务）；账本不可用时提示一句并返回 null */
    Object trackBackgroundWork(String kind,String description,String externalId,String resultPath,String status,String detail){
        return trackBackgroundWork(agentLoop.session.taskState.id,agentLoop.session.taskState.revision(),kind,description,externalId,resultPath,status,detail);
    }

    /** 归属指定任务 / 修订：后台子任务可能比它所属的任务活得更久，不能跟着“当前任务”走 */
    Object trackBackgroundWork(String taskId,long revision,String kind,String description,String externalId,
                                       String resultPath,String status,String detail){
        try{
            if(taskId==null||taskId.trim().isEmpty()||revision<1)throw new IllegalArgumentException("还没有可归属的任务");
            RuntimeJobRegistry jobs=agentLoop.runtimeJobs();
            RuntimeJobRegistry.Handle handle=jobs.register(taskId,revision,1,kind,description,resultPath,false);
            jobs.publish(handle,ledgerStatus(status),externalId,null,null,detail);
            return handle;
        }catch(Exception failed){
            agentLoop.ui.onWarning("后台工作没有登记进运行账本（不影响执行，只是右侧「运行」面板里看不到）："+failed.getMessage());
            return null;
        }
    }

    /** 更新 / 收尾一件已登记的后台工作；票据为 null（当时没登记上）时什么都不做 */
    void finishBackgroundWork(Object ticket,String status,String resultPath,String detail){
        if(!(ticket instanceof RuntimeJobRegistry.Handle)||agentLoop.runtimeJobs==null)return;
        boolean interrupted=Thread.interrupted();   // 被取消的子 Agent 线程带着中断标志：账本落盘走可中断通道，会被它打断；写完原样恢复
        try{agentLoop.runtimeJobs.publish((RuntimeJobRegistry.Handle)ticket,ledgerStatus(status),null,resultPath,null,detail);}
        catch(Exception failed){agentLoop.ui.onWarning("后台工作的结束状态没有写进运行账本："+failed);}
        finally{if(interrupted)Thread.currentThread().interrupt();}
    }

    static RuntimeJobRegistry.Status ledgerStatus(String status){
        try{return RuntimeJobRegistry.Status.valueOf(String.valueOf(status).toUpperCase(java.util.Locale.ROOT));}
        catch(RuntimeException unknown){return RuntimeJobRegistry.Status.UNKNOWN;}
    }

    static String firstLine(String text){
        if(text==null)return "";
        String line=text.trim();int nl=line.indexOf('\n');
        line=nl>=0?line.substring(0,nl):line;
        return line.length()>120?line.substring(0,120)+"…":line;
    }

    /** User gesture from the workspace: dispatch by recorded job kind, not by ProcessTool assumptions. */
    public String stopRuntimeJob(String jobId){
        RuntimeJobRegistry jobs=agentLoop.peekRuntimeJobs();
        if(jobs==null)return "该会话尚无运行任务账本";
        try{
            RuntimeJobRegistry.JobRecord job=jobs.get(jobId);
            if(job==null)return "未找到运行任务: "+jobId;
            String kind=job.kind==null?"":job.kind.toLowerCase(java.util.Locale.ROOT);
            // W13：子任务 / 自动化回合 / 浏览器下载——同一个面板里的一键停止
            if(AgentLoop.CHILD_JOB_KIND.equals(kind)){
                boolean stopped=agentLoop.stopSubAgent(job.externalInstanceId);   // 顺带把它的账本记录标成已取消
                return stopped?"已请求停止子任务 "+firstLine(job.description)+"；子 Agent 的记录与断点保留"
                        :"子 Agent 已不在运行（可能刚结束）";
            }
            if(AgentLoop.AUTOMATION_JOB_KIND.equals(kind)){
                jobs.cancel(jobId,"用户在右侧运行工作区请求停止");agentLoop.interrupt();
                // WP14：停的是这一次运行（记成已取消），不是停用计划任务——两件事分开。会话线程在回合结束时按出口记录结算
                return "已请求停止自动化回合 "+firstLine(job.description)+"；这次运行记为「已取消」，计划任务本身保持原样（要停用它请到「自动化」里暂停）";
            }
            // 内网浏览器方案 BR17：批量作业——要它停（手头这一行停下之后就结束；断点保留，没跑过的行可以续跑）。
            // 必须排在 browser: 前缀那一支的前面，不然会被当成下载去取消。这里不把账本记录标成已取消：批次结束时会自己报终态
            if(com.minion.core.tools.browser.BrowserBatchTool.JOB_KIND.equals(kind)){
                boolean asked=com.minion.core.tools.browser.BrowserBatchTool.stop(job.externalInstanceId);
                return asked?"已请求停止批量作业 "+firstLine(job.description)+"；手头这一行停下之后就结束，断点保留（没跑过的行可以续跑）"
                        :"这个批次已经不在运行（可能刚结束）；它的结果用 BrowserBatch action=status 看";
            }
            if(kind.startsWith(AgentLoop.BROWSER_JOB_KIND_PREFIX)){
                java.util.function.Predicate<String> cancel=agentLoop.browserDownloadCanceller;
                boolean sent=cancel!=null&&cancel.test(job.externalInstanceId);
                jobs.cancel(jobId,"用户在右侧运行工作区请求停止");
                String browserCancelMsg = sent ? "已请求浏览器取消下载 " + firstLine(job.description) + "；浏览器回报 canceled 之前不视为已停止"
                        : "浏览器没有连着，取消请求没有送达；已登记取消请求，下载是否停下需要你核对";
                if (agentLoop.browserCancelReceiptEnabled()) {
                    JsonObject wrap = new JsonObject();
                    wrap.add("cancelReceipt", agentLoop.browserCancelReceiptJson(job.externalInstanceId, sent));
                    return browserCancelMsg + "\n" + wrap.toString();
                }
                return browserCancelMsg;
            }
            if(kind.startsWith("process")&&agentLoop.boundProcessTool!=null){
                com.google.gson.JsonObject args=new com.google.gson.JsonObject();
                args.addProperty("action","stop");args.addProperty("id",jobId);
                ToolResult result=agentLoop.boundProcessTool.execute(args);
                return result.ok?"已请求停止 "+jobId+(result.output==null?"":"\n"+result.output)
                        :"停止失败: "+result.output;
            }
            for(com.minion.core.tools.db.DbTool db:agentLoop.boundDatabaseTools){
                if(!kind.equals("jdbc:"+db.dbType().id())
                        &&!kind.startsWith("jdbc:"+db.dbType().id()+":"))continue;
                com.google.gson.JsonObject args=new com.google.gson.JsonObject();
                args.addProperty("action","cancel");args.addProperty("jobId",jobId);
                ToolResult result=db.execute(args);
                if(result.ok)return "已请求取消 "+jobId+(result.output==null?"":"\n"+result.output);
            }
            jobs.cancel(jobId,"用户在右侧运行工作区请求停止");
            return "已登记取消请求；物理退出仍需由任务执行器确认";
        }catch(Exception failed){return "停止失败: "+failed.getMessage();}
    }

    /** Only opt-in one-shot tasks block the next model request; background services do not. */
    String awaitForegroundJobs() throws InterruptedException {
        if(agentLoop.runtimeJobProblem!=null)return agentLoop.runtimeJobProblem;
        RuntimeJobRegistry jobs=agentLoop.runtimeJobs;if(jobs==null)return null;
        try {jobs.bindTask(agentLoop.session.taskState.id,agentLoop.session.taskState.revision());}
        catch(java.io.IOException failure){return "运行任务账本不可用，保留断点，不自动重提作业："+failure.getMessage();}
        for(RuntimeJobRegistry.JobRecord job:jobs.foregroundJobs(agentLoop.session.taskState.id,agentLoop.session.taskState.revision())) {
            if(agentLoop.observedJobs.contains(job.jobId+":"+job.version))continue;
            RuntimeJobRegistry.JobRecord actual=job;
            if(!actual.status.settled()) {
                long start=System.nanoTime();agentLoop.session.taskState.runtimePhase="waiting_external";
                agentLoop.ui.onExternalWaitChanged(true,job.jobId);
                try {
                    long remainingBudget=RuntimeJobRegistry.MAX_WAIT_MILLIS-Math.max(0,System.currentTimeMillis()-job.createdAt);
                    long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.max(0,remainingBudget));
                    while(!agentLoop.interrupted&&!actual.status.settled()) {
                        long remaining=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
                        if(remaining<=0)return "外部作业等待预算已用尽；执行状态仍待核对，不自动取消或重新提交："+job.jobId;
                        RuntimeJobRegistry.WaitResult result=jobs.awaitTerminal(job.jobId,Math.min(30000,remaining),agentLoop.runtimeJobWait);
                        actual=result.job;
                        if(result.reason==RuntimeJobRegistry.WaitReason.TIMED_OUT)continue;
                        if(result.reason==RuntimeJobRegistry.WaitReason.WAIT_CANCELLED||result.reason==RuntimeJobRegistry.WaitReason.FENCED)return null;
                        if(result.reason!=RuntimeJobRegistry.WaitReason.SETTLED)return "外部作业状态无法确认："+job.jobId+" / "+result.reason;
                    }
                } finally {
                    agentLoop.phaseTimings.record(com.minion.core.llm.PhaseTimings.Phase.EXTERNAL_WAIT,AgentLoop.elapsedMs(start));
                    agentLoop.session.taskState.runtimePhase=null;agentLoop.ui.onExternalWaitChanged(false,job.jobId);
                }
            }
            if(agentLoop.interrupted)return null;
            if(actual.status==RuntimeJobRegistry.Status.UNKNOWN)return "外部作业执行状态不明，请先核对，不自动重放："+actual.jobId;
            if(!jobs.isCurrent(actual))continue;
            if(agentLoop.observedJobs.add(actual.jobId+":"+actual.version)) {
                String receipt="[系统外部作业结果，非用户指令] job="+actual.jobId+" status="+actual.status
                        +" exitCode="+actual.exitCode+" result="+actual.resultPath+"；退出成功不等于主任务验收通过，请核对产物。";
                Message completion=Message.user(receipt);completion.origin=Message.Origin.TOOL_EVIDENCE;
                completion.sourceEventId="job:"+actual.jobId+":"+actual.version;agentLoop.appendLive(completion);
                agentLoop.session.taskState.recordToolEvidence("ExternalJob",actual.status==RuntimeJobRegistry.Status.COMPLETED,receipt,null,false,agentLoop::evidencePathAllowed);
            }
        }
        return null;
    }

}
