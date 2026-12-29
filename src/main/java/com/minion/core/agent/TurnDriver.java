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
import com.minion.core.tools.system.SleepInhibitor;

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
 * 回合外围与完成判定依据（W17 从 AgentLoop 拆出）：回合开始前的任务上下文配置、执行代次推进、
 * 用户回合 / 定时回合 / 自动化 / 预算续写的入口、轮末记忆候选，以及判定是否收尾用到的依据
 * （停止快照、真实工作回执、任务完成标记、待办、检查点回执）。
 * 主循环的相位方法（runTurn / prepareTurn / admitUserInput / evaluateCompletionGate / finishTurn）
 * 由 AgentLoopPhaseContractTest 按源码核对，留在 AgentLoop。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 AgentLoop 里，经 agentLoop 读写；AgentLoop 上留一行转调。
 */
final class TurnDriver {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final AgentLoop agentLoop;

    TurnDriver(AgentLoop agentLoop) { this.agentLoop = agentLoop; }

    void advanceExecutionGeneration() {
        synchronized(agentLoop.artifactFence) { agentLoop.executionGeneration.incrementAndGet(); }
    }

    /**
     * §1.5 预算 nudge：未达 90% 注入 meta 提醒并继续；达 90%/收益递减/续写穷尽返回 false（正常停）。
     */
    boolean budgetNudgeWanted() {
        Long b = agentLoop.turnTokenBudget;
        if (b == null || b <= 0) return false;
        long budget = b;
        // 收益递减：已续写 ≥3 次且最近两轮增量都 <500 token
        if (agentLoop.budgetContinuations >= 3 && agentLoop.lastRoundTokens >= 0 && agentLoop.lastRoundTokens < 500
                && agentLoop.prevRoundTokens >= 0 && agentLoop.prevRoundTokens < 500) {
            DiagnosticLog.info("budget", "收益递减停止：两轮增量 " + agentLoop.prevRoundTokens + "/" + agentLoop.lastRoundTokens);
            return false;
        }
        if (agentLoop.turnUsedTokens >= budget * 9 / 10) return false;   // 达 90% 预算停止
        if (agentLoop.budgetContinuations >= 10) return false;           // nudge 熔断（防预算过大无限续写）
        agentLoop.budgetContinuations++;
        int pct = (int) (agentLoop.turnUsedTokens * 100 / budget);
        agentLoop.session.messages.add(Message.taskControl(
                "[预算提醒] 本轮 token 预算 " + budget + "，已用约 " + pct
                        + "%。继续完成剩余工作，不要总结、不要道歉；工作做完再交付。"));
        agentLoop.persistSession();
        return true;
    }

    void configureTaskContext() {
        agentLoop.retireOutdatedCoordination();
        if (agentLoop.contextManager != null) agentLoop.contextManager.setTaskScope(agentLoop.session.taskState.id, agentLoop.session.taskState.revision(),
                agentLoop.session.taskState.objective, agentLoop.session.taskState.latestRequirement());
    }

    public void runUserTurn(String input) { runUserTurn(input, null); }

    public void runUserTurn(String input, List<ImagePart> images) {
        runUserTurn(input, images, false);
    }

    /** Queued inputs explicitly start a new task, even when their text says "continue". */
    public void runUserTurn(String input, List<ImagePart> images, boolean forceNewTask) {
        agentLoop.childOrchestrationFacade.refreshPluginSnapshot();   // 插件启用 / 停用 / 重载：本轮起生效（W8）
        // WP21 §10.5：根任务额度只由「新根任务」或用户发消息续跑重置。自动化回合接着同一个任务跑时不重置——否则一个永远
        // 做不完的计划任务每次触发都重新拿到 24 小时 / 400 请求；但它开的是新任务时照常重置：那是另一个根任务，不该背着
        // 上一个任务的用量（同一个会话里的日报、周报会一直累计，直到有人来发一条消息）。自动续接 / 通知续接 / SDK 控制消息
        // 不走这里，本来就不重置。
        if (agentLoop.resetRunBudgetOnRootTurn
                && (!agentLoop.scheduledTurn || !agentLoop.session.taskState.keepsTask(input, forceNewTask))) {
            agentLoop.runBudget.beginRootRun();
            agentLoop.session.taskState.budgetNotice = null;
        }
        // §1.2/§1.4/§1.5 每轮状态重置：过载计数、升档标记、token 预算
        agentLoop.consecutiveOverloads = 0;
        agentLoop.lengthEscalationUsed = false;
        agentLoop.turnTokenBudget = agentLoop.budgetEnabled ? TokenBudget.parse(input) : null;
        agentLoop.turnUsedTokens = 0;
        agentLoop.lastRoundTokens = -1;
        agentLoop.prevRoundTokens = -1;
        agentLoop.budgetContinuations = 0;
        // §4.7 生命周期事件：SessionStart（首条用户输入）与 UserPromptSubmit（阻断=丢弃本轮输入）
        if (!agentLoop.ccSessionStarted) {
            agentLoop.ccSessionStarted = true;
            agentLoop.runCcHook(com.minion.core.hooks.HookSystem.SESSION_START, new com.google.gson.JsonObject());
        }
        com.google.gson.JsonObject promptPayload = new com.google.gson.JsonObject();
        promptPayload.addProperty("prompt", input);
        String promptBlocked = agentLoop.runCcHook(com.minion.core.hooks.HookSystem.USER_PROMPT_SUBMIT, promptPayload);
        if (promptBlocked != null) {
            // WP21：这一轮没有真正开始——也记一份出口记录，lastTurnSucceeded 由它推导（任务状态不动）
            agentLoop.recordAbortedTurn("prompt_blocked", "UserPromptSubmit Hook 阻断，本轮输入未执行: " + promptBlocked);
            agentLoop.ui.onError("UserPromptSubmit Hook 阻断，本轮输入未执行: " + promptBlocked);
            return;
        }
        // 路线图 T16：异步发起意图检查（默认 OFF 时只推进回合序号）；结论只在 prepareTurn 里、确认是交互式新任务时才采纳
        agentLoop.intentGate.beginTurn(input, images, agentLoop.llm, agentLoop.scheduledTurn, agentLoop.session.taskState.keepsTask(input, forceNewTask));
        inRootTurn(() -> agentLoop.runTurnForCollaborator(input,images,forceNewTask,false));
    }

    /**
     * 根回合的前后给根任务预算打个标记（AgentRunBudget.rootTurn）：根回合在跑的这段时间里，子 Agent / 团队成员等用户
     * 不再暂停根任务的墙钟——主 Agent 还在干活，时间是实实在在在消耗的。只有重置根预算的循环（主 Agent 自己）才算根回合
     * （2026-12-10 审计 P1 #26）。
     */
    private void inRootTurn(Runnable body){
        if(!agentLoop.resetRunBudgetOnRootTurn){body.run();return;}
        agentLoop.runBudget.rootTurn(true);
        try{body.run();}
        catch(RuntimeException|Error escaped){
            // WP21：这一轮没走到收尾就抛出去了（准备阶段的意外错误、宿主回调抛异常等）——同样留一份出口记录。不然任务状态里
            // 留着的是上一轮的记录（可能写着「已完成」），SDK 的 result 帧、面板会把它当成这一轮的结果。记完照原样抛出
            try{agentLoop.recordAbortedTurn("exception","回合异常终止: "+escaped);}
            catch(RuntimeException|Error notRecorded){com.minion.core.diagnostics.DiagnosticLog.warn("agent-exit","exit-record-failed problem="+notRecorded);}
            throw escaped;
        }
        finally{agentLoop.runBudget.rootTurn(false);}
    }

    /** A timer/file-triggered turn cannot silently acquire write, shell or child-agent permissions. */
    public void runScheduledTurn(String input,boolean forceNewTask,java.util.Set<String> allowedTools){
        runScheduledTurn(input,forceNewTask,allowedTools,null,null);
    }

    /** automation = {计划任务 id, 任务名}：这一回合代表它执行，登记进运行任务账本（面板上看得到、停得下） */
    public void runScheduledTurn(String input,boolean forceNewTask,java.util.Set<String> allowedTools,String[] automation){
        runScheduledTurn(input,forceNewTask,allowedTools,automation,null);
    }

    /** job = 这一回合代表的那项计划任务：带着用户在工作台授予的扩展授权（AutomationGrants）。授权只在本回合有效——
     *  执行守卫与确认门各认一次（守卫决定计划任务回合里能不能调，确认门决定要不要问用户），回合结束两边都清掉 */
    public void runScheduledTurn(String input,boolean forceNewTask,java.util.Set<String> allowedTools,String[] automation,
                                 com.minion.core.agent.LocalJobs.Job job){
        agentLoop.scheduledTurn=true;
        agentLoop.executionGuard.scheduledReadOnly(allowedTools);
        // 相对路径的基准（2026-12-10 审计 P1 #28）：交付目录从项目根算起，和账本里的检查（LocalJobs.deliverDirectory）一个口径——
        // 用户授予的就是那一个目录，不随这个对话当前切到哪个目录、有没有切进 worktree 而挪地方；模型给的 outputPath 按文档
        // 工具自己的算法解析，也就是相对当前目录。以前交付目录按当前目录算、产出路径按项目根算，对话 cd 过之后验的和写的不是一个目录
        final java.nio.file.Path workspaceRoot=agentLoop.workspace.cwd().toAbsolutePath().normalize();
        java.nio.file.Path deliverDir=null;
        if(job!=null&&job.grants!=null&&!job.grants.isEmpty()){
            if(AutomationGrants.has(job.grants,AutomationGrants.DELIVER)&&job.deliverDir!=null&&!job.deliverDir.trim().isEmpty())
                deliverDir=com.minion.core.tools.PathsGuard.resolve(agentLoop.workspace.workDir(),job.deliverDir).toAbsolutePath().normalize();
            final java.nio.file.Path delivery=deliverDir;
            agentLoop.executionGuard.scheduledGrant(job.grants,deliverDir,workspaceRoot);
            if(agentLoop.confirmGate!=null)agentLoop.confirmGate.setScheduledGrant((name,args)->AutomationGrants.covers(job.grants,delivery,workspaceRoot,name,args));
        }
        // 内网浏览器方案 BR18：带浏览器授权的计划任务没有人看着。浏览器工具的调用按无人值守对待（不弹确认卡）；中途起不来、
        // 危险点击没人点头，或者回合结束时浏览器还停在「等人」上，这一轮按失败记（见 finishAutomation）。不带浏览器授权的回合一切照旧
        agentLoop.scheduledBrowserBlocker=null;
        agentLoop.scheduledBrowser=job!=null&&job.grants!=null
                &&(AutomationGrants.has(job.grants,AutomationGrants.BROWSER_READ)||AutomationGrants.has(job.grants,AutomationGrants.BROWSER_WRITE));
        agentLoop.pendingAutomation=automation;
        SleepInhibitor.Lease sleepLease = SleepInhibitor.shared().lease();
        try{runUserTurn(input,null,forceNewTask);}
        finally{
            sleepLease.close();
            agentLoop.executionGuard.clearScheduled();agentLoop.scheduledTurn=false;agentLoop.pendingAutomation=null;
            if(agentLoop.confirmGate!=null)agentLoop.confirmGate.setScheduledGrant(null);
            if(agentLoop.scheduledBrowser&&agentLoop.scheduledBrowserBlocker==null&&agentLoop.boundBrowserTool!=null){
                String waiting=agentLoop.boundBrowserTool.latchProblem();   // 只看内存里的状态，不连浏览器
                if(waiting!=null)agentLoop.scheduledBrowserBlocker=waiting;
            }
            agentLoop.scheduledBrowser=false;
            finishAutomation();
        }
    }

    void startAutomationIfPending(){
        String[] automation=agentLoop.pendingAutomation;if(automation==null)return;agentLoop.pendingAutomation=null;
        agentLoop.automationTicket=agentLoop.runtimeLedger.trackBackgroundWork(AgentLoop.AUTOMATION_JOB_KIND,"自动化："+AgentLoop.firstLine(automation.length>1?automation[1]:""),
                automation.length>0?automation[0]:null,null,com.minion.core.tools.BackgroundWorkLedger.RUNNING,null);
    }

    void finishAutomation(){
        Object ticket=agentLoop.automationTicket;agentLoop.automationTicket=null;if(ticket==null)return;
        // 内网浏览器方案 BR18：浏览器把它挡住了（没有人就做不到）——模型也许只是说了句做不了，账本不能记成跑完
        String blocked=agentLoop.scheduledBrowserBlocker;
        boolean ok=agentLoop.lastTurnSucceeded()&&blocked==null;
        agentLoop.finishBackgroundWork(ticket,ok?com.minion.core.tools.BackgroundWorkLedger.COMPLETED
                :agentLoop.interrupted?com.minion.core.tools.BackgroundWorkLedger.CANCELLED:com.minion.core.tools.BackgroundWorkLedger.FAILED,null,
                ok?"自动化回合结束；是否达成以会话记录为准，这里不替计划任务下结论"
                        :agentLoop.interrupted?"用户停止了自动化回合；计划任务转为暂停，等待人工处理"
                        :blocked!=null?"自动化回合没有完成：浏览器要人工处理——"+blocked+"；计划任务转为暂停，等待人工处理"
                        :unfinishedAutomationDetail());
    }

    /** WP21 §10.2：自动化回合没完成的，账本说明里写清是怎么停的、怎么继续。账本状态仍是完成 / 取消 / 失败三值
     *  （调度器按「已收束」处理，这里不改口径，WP14 再细化）——以前等用户、额度用尽、模型故障在账本里是同一句
     *  「失败 / 被阻断」。 */
    private String unfinishedAutomationDetail(){
        TerminalDecision terminal=agentLoop.terminalDecision();
        if(terminal==null||terminal.completed())
            return "自动化回合没有完成（失败 / 被阻断）；计划任务转为暂停，等待人工处理";
        return "自动化回合没有完成："+TerminalDecision.label(terminal.terminalState)+"（"+terminal.reasonCode+"）；"
                +terminal.nextAction+"；计划任务转为暂停，等待人工处理";
    }

    /** Internal safe-boundary continuation; no fabricated user message or new task. */
    public boolean runContinuationTurn() {
        agentLoop.childOrchestrationFacade.refreshPluginSnapshot();   // 续跑的轮次同样按当前插件快照走（W8）
        agentLoop.refreshTaskBudgetUsage();
        if(agentLoop.interrupted || Thread.currentThread().isInterrupted()
                || !agentLoop.session.taskState.beginAutomaticContinuation()) return false;
        inRootTurn(() -> agentLoop.runTurnForCollaborator(null,null,false,true));
        return true;
    }

    /** 子 Agent 返回后的续接（WP13）：各道 fence 由 {@link AgentLoop#runNotificationContinuationTurn} 核过，
     *  这里做有副作用的准入并开轮。同样不带用户输入；通知在开轮的安全点合批进入对话。 */
    boolean runNotificationContinuation() {
        if(agentLoop.interrupted || Thread.currentThread().isInterrupted()
                || !agentLoop.session.taskState.beginNotificationContinuation()) return false;
        agentLoop.childOrchestrationFacade.refreshPluginSnapshot();
        agentLoop.refreshTaskBudgetUsage();
        inRootTurn(() -> agentLoop.runTurnForCollaborator(null,null,false,true));
        return true;
    }

    /**
     * Turn-end memory extraction is deterministic and on unless the project turned it off. It never consumes a model call and
     * never verifies a candidate; the memory pane remains the only approval surface.
     */
    void extractTurnMemoryCandidates(boolean taskCompleted, int rounds, boolean automatic,
                                             long turnStartedAt, String taskId) {
        if (automatic) return;
        try {
            ProjectMemoryStore store = new ProjectMemoryStore(java.nio.file.Paths.get(agentLoop.workspace.workDir()));
            if (!store.autoExtractEnabled()) return;
            AutoMemoryExtractor.Turn turn = new AutoMemoryExtractor.Turn();
            turn.completed = taskCompleted && agentLoop.lastTurnSucceeded && "completed".equals(agentLoop.session.taskState.status);
            turn.automatic = automatic;
            turn.rounds = rounds;
            turn.latestRequirement = null;
            synchronized (agentLoop.session.messages) {
                for (int i = agentLoop.session.messages.size() - 1; i >= 0; i--) {
                    Message message = agentLoop.session.messages.get(i);
                    if (message == null || message.ts < turnStartedAt || !message.isUserInstruction()) continue;
                    turn.latestRequirement = message.content;
                    break;
                }
            }
            synchronized (agentLoop.session.taskState) {
                turn.objective = agentLoop.session.taskState.objective;
                if (agentLoop.session.taskState.evidence != null) for (TaskState.Evidence evidence : agentLoop.session.taskState.evidence) {
                    if (evidence == null || evidence.time < turnStartedAt) continue;
                    AutoMemoryExtractor.Signal signal = new AutoMemoryExtractor.Signal();
                    signal.tool = evidence.tool;
                    signal.success = evidence.success;
                    signal.result = evidence.result;
                    signal.time = evidence.time;
                    turn.evidence.add(signal);
                }
            }
            for (GeneratedArtifact artifact : agentLoop.session.artifactsSnapshot()) {
                if (artifact != null && GeneratedArtifact.DELIVERABLE.equals(artifact.kind)
                        && artifact.path != null && java.util.Objects.equals(taskId, artifact.taskId))
                    turn.artifacts.add(artifact.path);
            }
            for (AutoMemoryExtractor.Candidate candidate : new AutoMemoryExtractor().extract(turn))
                store.proposeCandidate(candidate, agentLoop.session.id);
        } catch (Exception failed) {
            DiagnosticLog.warn("memory", "turn-candidate-failed task=" + agentLoop.session.taskState.id
                    + " cause=" + failed.getClass().getSimpleName() + ": " + failed.getMessage());
        }
    }

    ModelRequestAdmission admission(){
        ModelRequestAdmission gate=agentLoop.admission;
        if(gate==null)synchronized(agentLoop){
            if(agentLoop.admission==null)agentLoop.admission=ModelRequestAdmission.forEndpoint(agentLoop.session.runtimeModelConfig==null?null:agentLoop.session.runtimeModelConfig.url);
            gate=agentLoop.admission;
        }
        // W13：并发窗口的上限就是配置的并发子 Agent 数（agent.childConcurrency，运行期 child_capacity 覆盖）
        gate.concurrencyLimit(agentLoop.childConcurrency);
        return gate;
    }

    /** 仅用于识别有明确下一步却无工具调用的阶段性回复；不能据此批准完成。 */
    static boolean looksLikeInterimAnswer(String text) {
        return ReplyHeuristics.looksLikeInterimAnswer(text);
    }

    /** 旧措辞诊断与测试兼容；生产waiting_user由统一结束核验决定。 */
    static boolean looksLikeUserBlock(String text) {
        return ReplyHeuristics.looksLikeUserBlock(text);
    }

    static boolean hasConcreteHumanDependency(String text,String blocking) {
        return ReplyHeuristics.hasConcreteHumanDependency(text, blocking);
    }

    boolean hasStructuredWork() {
        return agentLoop.stopAdjudicator.hasStructuredWork();
    }

    StopGate.Snapshot stopSnapshot(String candidate,List<StopGate.Receipt> current,int historicalCount,int fromIndex) {
        return agentLoop.stopAdjudicator.snapshot(candidate,current,historicalCount,fromIndex,
                new StopAdjudicator.StopContext(agentLoop.childHost,agentLoop.runtimeJobs,agentLoop.runtimeJobProblem,agentLoop.turnDriver::hasPendingTodos));
    }

    public String authorizedCheckpointStatus() {
        StringBuilder b=new StringBuilder();List<FileEvidence> files;
        synchronized(agentLoop.session.taskState){b.append("处理范围: ").append(agentLoop.session.taskState.processedRange).append("\n下一步: ").append(agentLoop.session.taskState.currentNextStep()==null?"旧计划已失效或未登记，按最新要求判断":agentLoop.session.taskState.currentNextStep());files=new ArrayList<FileEvidence>(agentLoop.session.taskState.checkpointFiles);}
        for(FileEvidence file:files) {
            String status="permission_denied";
            try{if(agentLoop.evidencePathAllowed(java.nio.file.Paths.get(file.path)))status=file.verify();}catch(Exception ignored){}
            b.append("\n文件 [").append(status).append("] ").append(file.path).append(" | ").append(file.size).append(" bytes | SHA256 ").append(file.sha256);
        }
        return b.toString();
    }

    static boolean isChecklistOrControlTool(String tool, String args) {
        if (ProgressEvidencePolicy.controlOnly(tool, args)) return true;
        return java.util.Arrays.asList("TaskCreate", "TaskUpdate", "TaskGet", "TaskList").contains(tool);
    }

    static boolean hasRealWorkReceipt(List<StopGate.Receipt> receipts) {
        if (receipts == null) return false;
        for (StopGate.Receipt r : receipts) {
            if (r != null && !isChecklistOrControlTool(r.tool, r.args)) return true;
        }
        return false;
    }

    static boolean hasSuccessfulRealWorkReceipt(List<StopGate.Receipt> receipts) {
        if (receipts == null) return false;
        for (StopGate.Receipt r : receipts) {
            if (r != null && r.ok && !isChecklistOrControlTool(r.tool, r.args)) return true;
        }
        return false;
    }

    boolean taskHasCurrentRevisionEvidence(long revision, boolean requireMutation) {
        synchronized (agentLoop.session.taskState) {
            String taskId = agentLoop.session.taskState.id;
            if (taskId == null) return false;
            for (int i = agentLoop.session.taskState.evidence.size() - 1; i >= 0; i--) {
                TaskState.Evidence e = agentLoop.session.taskState.evidence.get(i);
                if (e == null || !e.success || !taskId.equals(e.taskId) || !"root".equals(e.scope)) continue;
                if (e.revision != null && e.revision.longValue() != revision) continue;
                if (isChecklistOrControlTool(e.tool, "")) continue;
                if (!requireMutation || Boolean.TRUE.equals(e.mutation)) return true;
            }
        }
        return false;
    }

    /** Converts a repeated terminal checkpoint into a deterministic delivery once files are verified. */
    String checkpointLoopDeliveryReply(){
        List<FileEvidence> candidates=new ArrayList<FileEvidence>();
        String range;
        synchronized(agentLoop.session.taskState){
            range=agentLoop.session.taskState.processedRange;
            for(FileEvidence file:agentLoop.session.taskState.checkpointFiles){
                if(file==null||file.path==null||!AgentLoop.userFacingDelivery(file.path))continue;
                if(file.path.replace('\\','/').contains("/.session/tmp/"))continue;
                if("unchanged".equals(file.verify()))candidates.add(file);
            }
            if(candidates.isEmpty()||range==null||range.trim().isEmpty())return null;
            agentLoop.session.taskState.checkpoint("",range,candidates);
        }
        StringBuilder reply=new StringBuilder("任务已完成并生成以下成果：\n\n");
        for(FileEvidence file:candidates){
            java.nio.file.Path path=java.nio.file.Paths.get(file.path);
            String title=path.getFileName().toString().replace("\\","\\\\")
                    .replace("[","\\[").replace("]","\\]");
            reply.append("- [").append(title).append("](<").append(path.toUri().toASCIIString()).append(">)")
                    .append(" — ").append(file.size).append(" bytes\n");
        }
        reply.append("\n交付文件已通过存在性、稳定性和 SHA256 版本核验。\n\n")
                .append(AgentLoop.TASK_COMPLETE_MARKER);
        return reply.toString();
    }

    /** 程序生成完成时间，不让模型猜测；历史中保留末尾完成标记。 */
    void appendCompletionTime(java.time.Clock clock) {
        if (agentLoop.session.messages.isEmpty()) return;
        Message reply = agentLoop.session.messages.get(agentLoop.session.messages.size() - 1);
        if (reply.role != Message.Role.ASSISTANT || reply.content==null) return;
        String line = completionTimeLine(clock);
        String body = reply.content.trim();
        if(hasTaskCompleteMarker(body)) body = body.substring(0, body.length() - AgentLoop.TASK_COMPLETE_MARKER.length()).trim();
        reply.content = body + "\n\n" + line + "\n\n" + AgentLoop.TASK_COMPLETE_MARKER;
        agentLoop.session.taskState.progress(reply.content);
        agentLoop.ui.onTaskCompletionTime(line);
    }

    static String completionTimeLine(java.time.Clock clock) {
        return "完成时间：" + java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(java.time.ZoneId.of("Asia/Shanghai")).format(clock.instant()) + "（北京时间）";
    }

    static boolean hasTaskCompleteMarker(String text) {
        return ReplyHeuristics.hasTaskCompleteMarker(text);
    }

    boolean hasPendingTodos() {
        return agentLoop.session.todos.hasOpenItems();   // WP20：以 status 为准；待重规划时当前清单为空，被取代的旧项不算欠账
    }

    StopGate.Decision evaluateStop(StopGate.Snapshot snapshot) {
        StopGate.Decision p0Routed = StopGateCapabilitySupport.routeRootReview(agentLoop, snapshot); // P0-A：capability 三路由
        if (p0Routed != null) return p0Routed;
        agentLoop.ui.onPhase(AgentLoop.PHASE_VERIFYING);   // 仅界面遥测：完成度门禁核验中
        try(com.minion.core.llm.PhaseTimings.Span span=agentLoop.phaseTimings.begin(com.minion.core.llm.PhaseTimings.Phase.FINAL_VERIFICATION)) {
            return StopGate.evaluate(agentLoop.llm.forRole(com.minion.core.llm.RoleRoutedLlmClient.REVIEW),
                    snapshot,agentLoop.session.usage::record,()->agentLoop.interrupted||Thread.currentThread().isInterrupted());
        } finally { agentLoop.ui.onPhase(null); }
    }

}
