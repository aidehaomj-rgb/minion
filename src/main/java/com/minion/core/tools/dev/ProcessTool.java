package com.minion.core.tools.dev;

import com.minion.core.tools.ToolArguments;

import com.google.gson.JsonObject;
import com.minion.core.agent.RuntimeJobCancellation;
import com.minion.core.agent.RuntimeJobRegistry;
import com.minion.core.agent.RuntimeJobRegistry.Handle;
import com.minion.core.agent.RuntimeJobRegistry.JobRecord;
import com.minion.core.agent.RuntimeJobRegistry.Status;
import com.minion.core.agent.RuntimeJobRegistry.WaitResult;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Session-local live handles, backed by the unified durable runtime-job ledger. */
public final class ProcessTool implements Tool {
    private static final int MAX_OUTPUT=120_000;
    private static final int MAX_LIVE_PROCESSES=32;
    private static final ThreadPoolExecutor CANCELLATIONS=new ThreadPoolExecutor(2,2,0L,TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(128),r->{Thread t=new Thread(r,"minion-process-cancel");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    /** Called outside tool/registry locks; must be short/non-blocking, e.g. enqueue a UI update. */
    public interface WaitObserver { void onWait(JobRecord job,boolean waiting); }
    private final Workspace workspace;
    private final Object lifecycle=new Object();
    private final Map<String,Managed> processes=new LinkedHashMap<String,Managed>();
    private final String legacyScope=UUID.randomUUID().toString();
    private RuntimeJobRegistry registry;
    private Path explicitLedger;
    private boolean ownsRegistry,closed;
    private Supplier<String> taskId=()->"legacy-process-"+legacyScope;
    private LongSupplier revision=()->1L;
    private int attempt=1;
    private volatile WaitObserver waitObserver;
    private volatile String controlError;
    private final ProcessSessionManager sessions;

    /** Compatible legacy constructor. Creates a unique durable ledger lazily, never overwrites another session. */
    public ProcessTool(Workspace workspace){this.workspace=workspace;this.sessions=new ProcessSessionManager(workspace);}
    /** Explicit stable session path enables reopening/recovery; no execution is reattached. */
    public ProcessTool(Workspace workspace,Path ledger){this(workspace);explicitLedger=ledger;}
    public ProcessTool(Workspace workspace,RuntimeJobRegistry registry){this(workspace);this.registry=registry;}

    /** P1-A：注入会话游标/stdin/缓冲配置（不注入时取 SessionContextConfig 默认值，不触发磁盘配置文件读写）。 */
    public void setSessionContextConfig(com.minion.core.config.SessionContextConfig cfg) { sessions.setConfig(cfg); }

    private volatile boolean cancelReceiptEnabled = false;
    /** P1-4：实例级取消回执开关（默认关，不串会话）；生产由 ToolAssembler 从 BrowserConfig.cancelReceiptEnabled 注入。 */
    public void setCancelReceiptEnabled(boolean enabled) { this.cancelReceiptEnabled = enabled; }
    private boolean cancelReceiptEnabled() { return cancelReceiptEnabled; }
    public com.minion.core.config.SessionContextConfig sessionContextConfig() { return sessions.config(); }
    /** P1-A：关联宿主会话标识，用于 runId 追踪记录；actionId 缺省时按 sessionId+taskId+runId 确定性派生。 */
    public void setSessionScope(String sessionId) { sessions.setSessionScope(sessionId); }
    /** 本实例仍存活的会话句柄（runId/jobId）列表，可提供给 ActionLedger.RunningProcessProvider。 */
    public List<String> runningSessionHandles() { return sessions.liveRunIds(true); }
    public List<String> allSessionRunIds() { return sessions.liveRunIds(false); }

    /**
     * Bind before the first start. Suppliers are sampled only when submitting, not when receiving
     * an exit event. The main loop must also call registry.bindTask on a new user revision, even
     * if it does not submit another process. The injected registry remains owned by its caller.
     */
    public void bind(RuntimeJobRegistry registry,Supplier<String> taskId,LongSupplier revision,WaitObserver observer) {
        if(registry==null||taskId==null||revision==null)throw new NullPointerException("registry/taskId/revision");
        synchronized(lifecycle) {
            if(closed||this.registry!=null&&this.registry!=registry||!processes.isEmpty())throw new IllegalStateException("bind before process use");
            this.registry=registry;this.ownsRegistry=false;this.taskId=taskId;this.revision=revision;this.waitObserver=observer;
        }
    }

    /** Fixed-snapshot convenience for standalone callers/tests; no retry or restart is performed. */
    public void bindTask(String taskId,long revision) throws IOException {bindTask(taskId,revision,1);}
    public void bindTask(final String taskId,final long revision,int attempt) throws IOException {
        if(attempt<1)throw new IllegalArgumentException("attempt must be >=1");
        synchronized(lifecycle) {
            ensureOpen();runtimeJobs().bindTask(taskId,revision);
            this.taskId=()->taskId;this.revision=()->revision;this.attempt=attempt;
        }
    }

    public RuntimeJobRegistry runtimeJobs() throws IOException {
        synchronized(lifecycle) {
            ensureOpen();
            if(registry==null) {
                Path root=Paths.get(workspace.workDir()).toAbsolutePath().normalize();
                Path path=explicitLedger==null?root.resolve(".minion/runtime-jobs/process-"+legacyScope+".json"):explicitLedger.toAbsolutePath().normalize();
                if(!PathsGuard.inside(root.toString(),path))throw new IOException("runtime ledger outside workspace");
                registry=new RuntimeJobRegistry(path);ownsRegistry=true;
            }
            return registry;
        }
    }

    public String controlError(){return controlError;}

    /**
     * Non-blocking UI stop propagation: no registry I/O or killtree on the calling thread.
     * Only pending/live one-shot handles of this exact task/revision are targeted; default background
     * services and recovered PIDs are untouched. Future completion is control cleanup, NOT
     * deliverable success. Caller should cancel its wait token/fence the task immediately too.
     */
    public CompletableFuture<Integer> cancelForeground(final String taskId,final long revision,final String reason) {
        final CompletableFuture<Integer> result=new CompletableFuture<Integer>();
        if(taskId==null||revision<1){result.completeExceptionally(new IllegalArgumentException("taskId/revision"));return result;}
        try {CANCELLATIONS.execute(()->{
            List<Managed> victims=new ArrayList<Managed>();IOException failure=null;
            try {
                synchronized(lifecycle) {
                    if(registry!=null)for(Managed m:processes.values()) {
                        JobRecord r=registry.get(m.handle.jobId);
                        // A just-exited process may still be draining output: fence its pending
                        // receipt too, rather than losing the user's stop in that small window.
                        if(r.waitForCompletion&&taskId.equals(r.taskId)&&revision==r.revision&&(!r.status.settled()||m.process.isAlive()))victims.add(m);
                    }
                    // Fence every victim before any potentially slow OS termination.
                    for(Managed m:victims)try{m.jobs.cancel(m.handle.jobId,reason);}catch(IOException e){controlError=e.toString();failure=e;}
                }
                for(Managed m:victims)if(m.process.isAlive())ProcessCleanup.terminate(m.process);
                if(failure==null)result.complete(victims.size());else result.completeExceptionally(failure);
            } catch(Throwable e){controlError=e.toString();result.completeExceptionally(e);}
        });} catch(RejectedExecutionException e){controlError="process cancel queue full: "+e;result.completeExceptionally(e);}
        return result;
    }
    @Override public String name(){return "Process";}
    @Override public String description(){return "start/list/status/output/wait/stop/clean；会话 session_start/session_read/write_stdin/session_wait/session_status/session_stop(runId/id,stdoutCursor/stderrCursor,input,maxBytes,waitMillis,writeTimeoutMillis,closeStdin)；start 加 session:true 进会话，读会话只读，help 全参。不自动重启。";}
    @Override public JsonObject schema(){
        // schema 键集保持 2.4.32 基线原样（R2SchemaSlimmingTest 的 87 工具预算上限）；
        // 新会话动作与参数经字符串 action、description 精简说明与 help 动作 JSON 给出。
        JsonObject schema=SchemaGenerator.objectSchema("进程管理；id 为 jobId；wait timeoutMillis 默认30000",
                new String[]{"action","command","cwd","id","offset","limit","timeoutMillis","waitForCompletion"},new String[]{"action"});
        schema.getAsJsonObject("properties").getAsJsonObject("waitForCompletion").addProperty("type","boolean");
        schema.getAsJsonObject("properties").getAsJsonObject("waitForCompletion").addProperty("description","显式前台 one-shot；默认 false，不自动重试/重启");
        return schema;
    }
    /** 只读动作（入参是转成小写的 action）：查进程列表 / 状态 / 输出、等结束，以及会话模式下的读动作。工具自己、轮次守卫和
     *  StopGate 的变更证据判定共用这一份。 */
    public static boolean readOnlyAction(String action){
        return "list".equals(action)||"status".equals(action)||"output".equals(action)||"wait".equals(action)
                ||"session_read".equals(action)||"session_output".equals(action)||"session_wait".equals(action)
                ||"session_status".equals(action)||"help".equals(action);
    }
    @Override public boolean isReadOnly(JsonObject args){
        if(args==null||(args.has("action")&&!args.get("action").isJsonPrimitive()))return false;
        return readOnlyAction(text(args,"action").toLowerCase(Locale.ROOT));
    }
    @Override public boolean isHighRisk(JsonObject args){
        if(args==null)return false;
        if(args.has("action")&&!args.get("action").isJsonPrimitive())return true;
        String a=text(args,"action").toLowerCase(Locale.ROOT);
        if("start".equals(a)&&args.has("command")&&!args.get("command").isJsonPrimitive())return true;
        return "start".equals(a)||"session_start".equals(a)||"write_stdin".equals(a)||"session_write".equals(a)
                ||"session_stop".equals(a)||"stop".equals(a)||"clean".equals(a);
    }
    @Override public String riskDetail(JsonObject args){
        if(!isHighRisk(args))return null;
        String action=text(args,"action");
        if(!"start".equals(action))return "进程 "+action+" 会改变本机运行状态";
        if(args.has("command")&&!args.get("command").isJsonPrimitive())return "command 必须是标量，已按高危处理";
        String command=text(args,"command");
        java.util.LinkedHashSet<String> reasons=new java.util.LinkedHashSet<String>();
        if(com.minion.core.tools.DangerousCommands.isDangerous(command))reasons.add("命中危险命令清单");
        if(isWindows()) {
            reasons.addAll(new com.minion.core.security.cmd.CmdCommandAnalyzer().analyze(command).reasons);
            String lower=command.toLowerCase(Locale.ROOT);
            if(lower.contains("powershell")||lower.contains("pwsh"))
                reasons.addAll(new com.minion.core.security.powershell.PowerShellCommandAnalyzer().analyze(command).reasons);
        }
        return reasons.isEmpty()?"启动本机后台进程":"启动后台进程："+String.join("；",reasons);
    }

    // Intentionally NOT synchronized: a wait must never prevent status/stop/revision events.
    @Override public ToolResult execute(JsonObject args) throws Exception {
        String action=text(args,"action").toLowerCase(Locale.ROOT);
        if("help".equals(action))return sessionHelp();
        if("start".equals(action)) {
            if (bool(args,"session",false))
                return sessions.start(args, runtimeJobs(), taskId, revision, attempt, liveLegacyCount(), MAX_LIVE_PROCESSES);
            return start(text(args,"command"),text(args,"cwd"),bool(args,"waitForCompletion",false));
        }
        if("session_start".equals(action))
            return sessions.start(args, runtimeJobs(), taskId, revision, attempt, liveLegacyCount(), MAX_LIVE_PROCESSES);
        if("session_read".equals(action)||"session_output".equals(action)) {
            Long oc=optCursor(args,"stdoutCursor","stdoutOffset"), ec=optCursor(args,"stderrCursor","stderrOffset");
            long wait=longValue(args,"waitMillis",longValue(args,"timeoutMillis",0L));
            int maxB=integer(args,"maxBytes",integer(args,"limit",60_000));
            try {
                JsonObject r=sessions.read(sessionKey(args),oc,ec,maxB,Math.max(0L,Math.min(wait,600_000L)),runtimeJobs());
                return r.get("ok").getAsBoolean()?ToolResult.success(r.toString()):ToolResult.errorWithoutSideEffects(r.toString());
            } catch(InterruptedException e){Thread.currentThread().interrupt();throw e;}
        }
        if("session_wait".equals(action)) {
            Long oc=optCursor(args,"stdoutCursor","stdoutOffset"), ec=optCursor(args,"stderrCursor","stderrOffset");
            long wait=longValue(args,"waitMillis",longValue(args,"timeoutMillis",30_000L));
            int maxB=integer(args,"maxBytes",60_000);
            try {
                JsonObject r=sessions.read(sessionKey(args),oc,ec,maxB,Math.max(0L,Math.min(wait,600_000L)),runtimeJobs());
                return r.get("ok").getAsBoolean()?ToolResult.success(r.toString()):ToolResult.errorWithoutSideEffects(r.toString());
            } catch(InterruptedException e){Thread.currentThread().interrupt();throw e;}
        }
        if("write_stdin".equals(action)||"session_write".equals(action)) {
            if(!args.has("input")||args.get("input").isJsonNull()||!args.get("input").isJsonPrimitive())
                return ToolResult.errorWithoutSideEffects("{\"ok\":false,\"category\":\"INVALID_PARAM\",\"errorCategory\":\"INVALID_PARAM\",\"message\":\"write_stdin 需要标量字符串 input\"}");
            boolean close=bool(args,"closeStdin",false);
            JsonObject r=sessions.writeStdin(sessionKey(args),args.get("input").getAsString(),longValue(args,"writeTimeoutMillis",longValue(args,"timeoutMillis",0L)),close,runtimeJobs());
            if(r.get("ok").getAsBoolean())return ToolResult.success(r.toString());
            boolean partial=r.has("partialWriteUnknown")&&r.get("partialWriteUnknown").getAsBoolean();
            return partial?ToolResult.error(r.toString()):ToolResult.errorWithoutSideEffects(r.toString());
        }
        if("session_status".equals(action)) {
            String key=sessionKey(args);
            JsonObject r=sessions.status(key,runtimeJobs());
            if(cancelReceiptEnabled())r.add("cancelReceipt",withCancelHint(com.minion.core.tools.CancellationReceiptMapper.forProcessSession(r,sessions.descendantPossible(key))));
            return r.get("ok").getAsBoolean()?ToolResult.success(r.toString()):ToolResult.errorWithoutSideEffects(r.toString());
        }
        if("session_stop".equals(action)) {
            String key=sessionKey(args);
            JsonObject r=sessions.stop(key,runtimeJobs());
            if(cancelReceiptEnabled())r.add("cancelReceipt",withCancelHint(com.minion.core.tools.CancellationReceiptMapper.forProcessSession(r,sessions.descendantPossible(key))));
            return r.get("ok").getAsBoolean()?ToolResult.success(r.toString()):ToolResult.errorWithoutSideEffects(r.toString());
        }
        if("list".equals(action))return list();
        if("status".equals(action)){ToolResult r=status(text(args,"id"));return cancelReceiptEnabled()?withLegacyCancelReceipt(r,text(args,"id")):r;}
        if("output".equals(action))return output(text(args,"id"),integer(args,"offset",0),integer(args,"limit",30_000));
        if("wait".equals(action)) {
            try {
                WaitResult result=await(text(args,"id"),longValue(args,"timeoutMillis",30_000),null);
                return ToolResult.success("等待结果: "+result.reason+"（超时/中断等待不会重提进程）\n"+render(result.job)
                        +(result.error==null?"":"\n账本错误: "+result.error));
            } catch(InterruptedException e){Thread.currentThread().interrupt();throw e;}
        }
        if("stop".equals(action)) {
            ToolResult sr=sessions.legacyStop(text(args,"id"),runtimeJobs());
            ToolResult out=sr!=null?sr:stop(text(args,"id"));
            return cancelReceiptEnabled()?withLegacyCancelReceipt(out,text(args,"id")):out;
        }
        if("clean".equals(action))return clean();
        return ToolResult.errorWithoutSideEffects("未知 action: "+action+"（支持 start/list/status/output/wait/stop/clean 与 session_start/session_read/session_wait/write_stdin/session_status/session_stop/help）");
    }

    private static ToolResult sessionHelp(){
        JsonObject o=new JsonObject();
        o.addProperty("ok",true);
        o.addProperty("routing","持久会话用 action=session_start（或旧 start 显式加 session:true）；仅带 tty/runId 键的 start 仍走旧路径；tty:true 在会话模式明确返回 UNSUPPORTED_TTY");
        o.addProperty("startParams","command 或 argv（argv 仅 session_start）、cwd、runId、tty（仅支持 false 管道）、waitForCompletion、processTimeoutMillis");
        o.addProperty("readActions","session_read（别名 session_output）/session_wait：runId 或 id，可选 stdoutCursor/stderrCursor（别名 stdoutOffset/stderrOffset）显式游标、maxBytes、waitMillis；不传游标按已交付游标消费；返回 nextStdoutCursor/nextStderrCursor 供续读");
        o.addProperty("writeAction","write_stdin（别名 session_write）：runId 或 id、input（字符串，超 stdinMaxBytes 整块拒写）、closeStdin、writeTimeoutMillis；0 字节拒写返回 partialWriteUnknown:false");
        o.addProperty("otherActions","session_status、session_stop（runId/id）；help；只读 action：list/status/output/wait/session_read/session_output/session_wait/session_status/help");
        o.addProperty("cancelReceipt","开关 cancelReceiptEnabled=true 时 stop/session_stop/status/session_status 附 cancelReceipt：state 五档 requested/driverAck/localExited/remoteConfirmed/unknown，descendantPossible=true 时 localExited 也不代表子进程已停，serverStoppedConfirmed 默认 false（localExited 不等于服务端业务停止）");
        return ToolResult.success(o.toString());
    }

    /** A cancellable, bounded event wait; cancelling this wait alone never stops/restarts the job. */
    public WaitResult await(String id,long timeoutMillis,RuntimeJobCancellation cancellation) throws IOException,InterruptedException {
        RuntimeJobRegistry jobs=runtimeJobs();JobRecord job=processRecord(jobs,id);WaitObserver observer=waitObserver;
        try {
            if(observer!=null)observer.onWait(job,true);
            return jobs.awaitTerminal(id,timeoutMillis,cancellation);
        } finally {if(observer!=null)observer.onWait(jobs.get(id),false);}
    }

    private ToolResult start(String command,String cwdText,boolean foreground) throws Exception {
        if(command.trim().isEmpty())return ToolResult.errorWithoutSideEffects("start 缺少 command");
        synchronized(lifecycle) {
            ensureOpen();
            if(Thread.currentThread().isInterrupted())throw new InterruptedException("process start cancelled");
            Path cwd=cwdText.trim().isEmpty()?workspace.cwd():workspace.cwd().resolve(cwdText).normalize().toAbsolutePath();
            ToolResult guard=PathsGuard.errorIfOutside(workspace.workDir(),cwd);if(guard!=null)return guard;
            if(!Files.isDirectory(cwd))return ToolResult.errorWithoutSideEffects("工作目录不存在: "+cwd);
            int live=0;for(Managed m:processes.values())if(m.process.isAlive())live++;
            if(live>=MAX_LIVE_PROCESSES)return ToolResult.errorWithoutSideEffects("运行中进程已达32个，请先停止不需要的服务");
            RuntimeJobRegistry jobs=runtimeJobs();
            String task=taskId.get();long rev=revision.getAsLong();
            if(task==null||!task.equals(taskId.get()))return ToolResult.errorWithoutSideEffects("任务绑定正在变化，进程未启动");
            Path outputDir=jobs.ledgerPath().getParent().resolve("process-output");
            if(!PathsGuard.inside(workspace.workDir(),outputDir))return ToolResult.errorWithoutSideEffects("进程结果路径越界");
            Files.createDirectories(outputDir);
            Path result=outputDir.resolve(UUID.randomUUID().toString()+".log");
            // CREATE_NEW plus a random name never overwrites an earlier result.
            Files.write(result,new byte[0],StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
            Handle handle=jobs.register(task,rev,attempt,"process",command+"\n目录: "+cwd,result.toString(),foreground);
            List<String> invocation=new ArrayList<String>();
            if(isWindows()){invocation.add("cmd.exe");invocation.add("/d");invocation.add("/s");invocation.add("/c");invocation.add(com.minion.core.tools.WindowsShell.frame(command));}
            else{invocation.add("sh");invocation.add("-lc");invocation.add(command);}
            Process process=null;
            try {
                ProcessBuilder pb=new ProcessBuilder(invocation).directory(cwd.toFile()).redirectErrorStream(true);
                pb.environment().put("PYTHONIOENCODING","utf-8");
                // 命令可能跑插件里的 Python 脚本：不写字节码缓存（2026-12-09 审计 P0-2，见 PythonRuntime.NO_BYTECODE_ENV）
                pb.environment().put(com.minion.core.tools.python.PythonRuntime.NO_BYTECODE_ENV,"1");
                // 评测子进程里：配置覆盖项（可能有明文 model.key）不交给它起的进程（2026-12-10 复核）
                com.minion.core.config.ConfigOverrides.hideFromChildren(pb);
                // Final pre-submit check after the durable reservation; no implicit resubmission.
                if(Thread.currentThread().isInterrupted()){jobs.cancel(handle.jobId,"interrupted before process launch");throw new InterruptedException("process start cancelled");}
                if(!jobs.isCurrent(jobs.get(handle.jobId)))return ToolResult.errorWithoutSideEffects("任务版本已变化，登记已归档，进程未启动: "+handle.jobId);
                process=pb.start();
                ProcessCleanup.track(process);
                Managed managed=new Managed(handle,process,result,jobs);
                processes.put(handle.jobId,managed);
                // Begin draining before any further disk I/O; terminal notification waits for it.
                managed.reader.start();
                long pid=ProcessCleanup.pidOf(process);
                jobs.publish(handle,Status.RUNNING,pid>0?"local-pid:"+pid:"local-handle:"+handle.jobId,result.toString(),null,"local process started; PID is not reconnect authority");
                managed.watcher.start();
                return ToolResult.success("已启动后台进程 "+handle.jobId+"\n"+render(jobs.get(handle.jobId))
                        +"\nwaitForCompletion="+foreground+"（不是任务已完成；不自动重试/重启）");
            } catch(Exception|LinkageError e) {
                if(process!=null)ProcessCleanup.terminate(process);
                try{jobs.publish(handle,process==null?Status.FAILED:Status.UNKNOWN,null,result.toString(),null,"launch/control failure: "+e);}catch(IOException failure){controlError=failure.toString();}
                throw e;
            }
        }
    }

    private ToolResult list() throws IOException {
        StringBuilder out=new StringBuilder();
        for(JobRecord r:runtimeJobs().list())if("process".equals(r.kind))out.append(render(r)).append('\n');
        return ToolResult.success(out.length()==0?"没有后台进程":out.toString().trim());
    }
    private ToolResult status(String id) throws IOException {return ToolResult.success(render(processRecord(runtimeJobs(),id)));}
    private ToolResult output(String id,int offset,int limit) throws IOException {
        JobRecord r=processRecord(runtimeJobs(),id);
        if(r.resultPath==null)return ToolResult.error("无结果路径: "+id);
        Path path=Paths.get(r.resultPath);
        if(!PathsGuard.inside(workspace.workDir(),path))return ToolResult.errorWithoutSideEffects("历史结果路径不在当前工作区: "+path);
        // Bounded read even if an external editor has replaced/enlarged the result file.
        StringBuilder all=new StringBuilder();char[] chars=new char[4096];
        try(Reader reader=new InputStreamReader(Files.newInputStream(path),StandardCharsets.UTF_8)) {
            int n;while(all.length()<MAX_OUTPUT&&(n=reader.read(chars,0,Math.min(chars.length,MAX_OUTPUT-all.length())))!=-1)all.append(chars,0,n);
        }
        int from=Math.max(0,Math.min(offset,all.length()));int to=Math.min(all.length(),from+Math.max(1,Math.min(limit,60_000)));
        return ToolResult.success(render(r)+"\n输出范围: "+from+"-"+to+" / "+all.length()+"（最多保留120000字符）\n"+all.substring(from,to));
    }

    private ToolResult stop(String id) throws IOException {
        Managed managed;RuntimeJobRegistry jobs=runtimeJobs();
        synchronized(lifecycle) {
            JobRecord record=processRecord(jobs,id);managed=processes.get(id);
            if(managed==null) {
                if(record.status==Status.COMPLETED||record.status==Status.FAILED||record.status==Status.CANCELLED)return ToolResult.success("进程已结算；未重启\n"+render(record));
                return ToolResult.errorWithoutSideEffects("无本次运行的进程句柄，物理停止未确认；不会按旧PID结束、重连或重提\n"+render(record));
            }
            // Durable cancel fence precedes physical termination, so a racing success is archival.
            jobs.cancel(id,"Process stop requested by user");
        }
        if(managed.process.isAlive())ProcessCleanup.terminate(managed.process);
        return ToolResult.success("已请求停止进程 "+id+"；进程退出仍以回执为准，不自动重启\n"+render(jobs.get(id)));
    }

    /** P1-4：旧 status/stop 原文保留在 processReport，开关开启时包成带 cancelReceipt 的 JSON；关时上面原样返回。 */
    private static com.google.gson.JsonObject withCancelHint(com.google.gson.JsonObject cr) {
        cr.addProperty("hint", "五档 state：requested=仅发出取消请求未获确认；driverAck=驱动/宿主已执行 kill/stop 但本地进程仍退出中；localExited=本地进程已退出（descendantPossible=true 表示输出管道未关、子进程可能仍在跑）；remoteConfirmed=外部只读核验确认服务端已停止（默认不返回）；unknown=状态未知/超时/断线。localExited 不等于远端服务端任务已停止。");
        return cr;
    }

    private ToolResult withLegacyCancelReceipt(ToolResult original,String id) {
        if(original==null)return null;
        String txt=original.output==null?"":original.output;
        String status=txt.contains(" CANCELLED")?"CANCELLED":txt.contains(" COMPLETED")?"COMPLETED":txt.contains(" FAILED")?"FAILED":txt.contains(" UNKNOWN")?"UNKNOWN":txt.contains(" RUNNING")?"RUNNING":"unknown";
        Managed m=processes.get(id);
        boolean alive=m!=null&&m.process.isAlive();
        boolean cancelRequested=txt.contains("cancelRequested=true")||"CANCELLED".equals(status);
        boolean desc=m!=null&&!alive&&m.reader.isAlive();
        JsonObject wrap=new JsonObject();
        wrap.addProperty("processReport",txt);
        wrap.add("cancelReceipt",withCancelHint(com.minion.core.tools.CancellationReceiptMapper.map(status,cancelRequested,alive,desc,false)));
        return original.ok?ToolResult.success(wrap.toString()):ToolResult.errorWithoutSideEffects(wrap.toString());
    }

    private ToolResult clean() throws IOException {
        List<String> ids; synchronized(lifecycle){ensureOpen();ids=new ArrayList<String>(processes.keySet());}
        for(String id:ids)stop(id);
        // Do not erase durable history or discard handles before shutdown can kill a failed stop.
        return ToolResult.success("已请求清理 "+ids.size()+" 个本次进程；账本、结果和取消围栏保留，不重启任何进程");
    }

    /** Permanently closes this tool; calling start after window/session shutdown is rejected. */
    public void shutdown() {
        List<Managed> active;RuntimeJobRegistry jobs;boolean own;
        synchronized(lifecycle) {
            if(closed)return;closed=true;active=new ArrayList<Managed>(processes.values());jobs=registry;own=ownsRegistry;
            for(Managed m:active)try{jobs.cancel(m.handle.jobId,"Process window/session shutdown");}catch(IOException e){controlError=e.toString();}
        }
        // Still terminate live handles if persistence failed; never use recovered PIDs.
        for(Managed m:active)if(m.process.isAlive())ProcessCleanup.terminate(m.process);
        boolean interrupted=Thread.interrupted();long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        for(Managed m:active)try{long left=end-System.nanoTime();if(left>0)TimeUnit.NANOSECONDS.timedJoin(m.watcher,left);}catch(InterruptedException e){interrupted=true;break;}
        sessions.shutdown();
        if(own&&jobs!=null)try{jobs.close();}catch(IOException e){controlError=e.toString();}
        if(interrupted)Thread.currentThread().interrupt();
    }

    private void ensureOpen() throws IOException {if(closed)throw new IOException("Process tool closed; user-stopped window/session is never restarted");}
    private int liveLegacyCount(){int live=0;for(Managed m:processes.values())if(m.process.isAlive())live++;return live;}
    private static String sessionKey(JsonObject o){String id=text(o,"runId");return id.trim().isEmpty()?text(o,"id"):id;}
    private static Long optCursor(JsonObject o,String k1,String k2){
        if(o!=null&&o.has(k1)&&o.get(k1).isJsonPrimitive())return ToolArguments.longVal(o,k1,0L);
        if(o!=null&&o.has(k2)&&o.get(k2).isJsonPrimitive())return ToolArguments.longVal(o,k2,0L);
        return null;
    }
    private static JobRecord processRecord(RuntimeJobRegistry jobs,String id){JobRecord r=jobs.get(id);if(!"process".equals(r.kind))throw new IllegalArgumentException("not a process job: "+id);return r;}
    private static String render(JobRecord r){
        return "进程 "+r.jobId+" "+r.status+(r.exitCode==null?"":" EXIT "+r.exitCode)
                +"\ntaskId="+r.taskId+" revision="+r.revision+" attempt="+r.attempt+" waitForCompletion="+r.waitForCompletion
                +"\nexternalInstanceId="+r.externalInstanceId+" resultPath="+r.resultPath
                +(r.fenced?"\nFENCED: "+r.fenceReason:"")+(r.cancelRequested?"\ncancelRequested=true（不等于物理退出）":"")
                +(r.lateResult?"\n归档观察: "+r.observedStatus+" exit="+r.observedExitCode:"")
                +(r.detail==null?"":"\n"+r.detail)+"\n"+r.description;
    }
    private static boolean isWindows(){return System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("win");}
    private static String text(JsonObject o,String k){return o!=null&&o.has(k)&&o.get(k).isJsonPrimitive()?o.get(k).getAsString():"";}
    private static int integer(JsonObject o,String k,int d){return ToolArguments.integer(o,k,d);}
    private static long longValue(JsonObject o,String k,long d){return ToolArguments.longVal(o,k,d);}
    private static boolean bool(JsonObject o,String k,boolean d){
        if(!o.has(k))return d;String value=o.get(k).getAsString();
        if(!"true".equalsIgnoreCase(value)&&!"false".equalsIgnoreCase(value))throw new IllegalArgumentException(k+" must be true/false");
        return Boolean.parseBoolean(value);
    }

    private final class Managed {
        final Handle handle;final Process process;final Path result;final RuntimeJobRegistry jobs;final Thread reader,watcher;
        volatile String outputError;
        Managed(Handle handle,Process process,Path result,RuntimeJobRegistry jobs) {
            this.handle=handle;this.process=process;this.result=result;this.jobs=jobs;
            reader=new Thread(this::readOutput,"minion-process-output-"+handle.jobId);reader.setDaemon(true);
            watcher=new Thread(this::watchExit,"minion-process-exit-"+handle.jobId);watcher.setDaemon(true);
        }
        private void readOutput() {
            // Chunked rather than readLine(): one giant line cannot exhaust memory or bypass cap.
            try(Reader in=new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8);
                Writer out=Files.newBufferedWriter(result,StandardCharsets.UTF_8,StandardOpenOption.APPEND)) {
                char[] buffer=new char[4096];int n,total=0;
                while((n=in.read(buffer))!=-1) {
                    int keep=Math.min(n,MAX_OUTPUT-total);if(keep>0){out.write(buffer,0,keep);out.flush();total+=keep;}
                    // Continue draining discarded bytes: a full pipe must not deadlock the child.
                }
            } catch(Exception e){outputError=e.toString();}
        }
        private void watchExit() {
            try {
                int code=process.waitFor();reader.join(2000);
                Status end=outputError!=null||reader.isAlive()?Status.UNKNOWN:code==0?Status.COMPLETED:Status.FAILED;
                String detail=reader.isAlive()?"process exited but output pipe remains open; descendant may still be running"
                        :outputError==null?"local process exited; this is not parent deliverable acceptance":"output persistence failed: "+outputError;
                jobs.publish(handle,end,null,result.toString(),code,detail);
            } catch(InterruptedException e){Thread.currentThread().interrupt();controlError="process exit observer interrupted (not resubmitted)";}
            catch(IOException e){controlError=e.toString();}
            finally {ProcessCleanup.release(process);}
        }
    }
}
