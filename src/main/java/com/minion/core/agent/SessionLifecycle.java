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
 * 会话的持久化 / 恢复 / 中断 / 补充消息（W17 从 AgentLoop 拆出）：落盘与队列持久化、恢复与新开会话、
 * worktree 范围恢复、中断与关闭、运行中补充与追问的回答。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 AgentLoop 里，经 agentLoop 读写；AgentLoop 上留一行转调。
 */
final class SessionLifecycle {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final AgentLoop agentLoop;

    SessionLifecycle(AgentLoop agentLoop) { this.agentLoop = agentLoop; }

    /** 运行时切换模型（GUI 弹窗切换模型时调用；下轮请求生效） */
    public void setLlm(LlmClient llm) {
        agentLoop.toolSchedulingPolicy=ToolSchedulingPolicy.conservative();agentLoop.toolPolicyFingerprint=null;agentLoop.batchProtocolRejected=false;
        for(SubAgentLoop child:agentLoop.activeChildren.values())child.interrupt();
        agentLoop.childOrchestrationFacade.cancelBackgroundChildren(job -> true, "主会话切换模型，旧子任务不跨模型继续");
        ChildTaskHost host=agentLoop.childHost;if(host!=null){host.cancelAll("主会话切换模型，旧子任务不跨模型继续");host.close();agentLoop.retiredChildHosts.add(host);agentLoop.childHost=null;}
        agentLoop.advanceExecutionGeneration();
        agentLoop.llm = llm;
        agentLoop.applyReasoningEffortOverride();   // 组合 A P0-2：换客户端后沿用会话级的推理力度覆盖
    }

    public void setMessageCheckpointTracking(boolean enabled) {
        agentLoop.messageCheckpointTracking = enabled;
        if (!enabled) { agentLoop.messageRewind = null; agentLoop.messageRewindSessionId = null; }
        else refreshMessageRewind();
    }

    com.minion.core.checkpoint.MessageRewindService refreshMessageRewind() {
        if (!agentLoop.messageCheckpointTracking) return null;
        String currentId = agentLoop.session.id;
        if (agentLoop.messageRewind == null || !java.util.Objects.equals(agentLoop.messageRewindSessionId, currentId)) {
            agentLoop.messageRewind = new com.minion.core.checkpoint.MessageRewindService(
                    java.nio.file.Paths.get(agentLoop.workspace.workDir()), currentId);
            agentLoop.messageRewindSessionId = currentId;
        }
        return agentLoop.messageRewind;
    }

    void appendLive(Message message) {
        if (message.taskId == null && agentLoop.session.taskState != null) message.taskId = agentLoop.session.taskState.id;
        if (message.taskRevision == null && agentLoop.session.taskState != null) message.taskRevision = agentLoop.session.taskState.revision();
        com.minion.core.checkpoint.MessageRewindService rewind = refreshMessageRewind();
        if (rewind != null && message.isUserInstruction()) {
            try { rewind.capture(message); }
            catch (java.io.IOException e) {
                agentLoop.ui.onWarning("用户消息回退水位记录失败，本条消息未提交: " + e.getMessage());
                throw new IllegalStateException("用户消息回退水位记录失败", e);
            }
        }
        if (agentLoop.store != null) {
            try { agentLoop.store.appendMessage(agentLoop.session, message); }
            catch (java.io.IOException e) {
                agentLoop.ui.onWarning("会话事件记录失败，本条消息未提交: " + e.getMessage());
                throw new IllegalStateException("会话事件记录失败", e);
            }
        }
        agentLoop.session.messages.add(message);
        if (message.role == Message.Role.TOOL && agentLoop.costLedgerEnabled()) agentLoop.session.costLedger().recordToolResult(message.content);
        if (message.role == Message.Role.TOOL && agentLoop.deliverableManifestEnabled()) agentLoop.session.deliverables().recordToolResult(message.content);
        if (message.role == Message.Role.ASSISTANT) agentLoop.lastAssistantAt = System.currentTimeMillis();   // §5.1 闲置判据
        if (message.hasUserAuthorization() && agentLoop.session.taskState != null) agentLoop.session.taskState.latestUserEventId=message.eventId;
    }

    /** 会话落盘（失败不阻断主流程，仅告警） */
    void saveSession() {
        synchronized(agentLoop.sessionSaveLock) {
            agentLoop.session.taskState.observedPhaseTimings=agentLoop.phaseTimings();
            if (agentLoop.store != null) {
                try { agentLoop.store.saveState(agentLoop.session); }
                catch (Exception e) { agentLoop.ui.onWarning("会话落盘失败: " + e.getMessage()); }
            }
        }
    }

    /**
     * 落盘当前会话:先快照当前工作区 cwd 到会话再保存。
     * 此前会话文件 cwd 恒为 null,/resume 后 cd 跨会话持久化静默失效;
     * 所有保存入口(自动落盘/退出保存//new 预保存)统一走本方法。
     */
    public void persistSession() {
        agentLoop.session.cwd = agentLoop.workspace.cwd().toString();
        // 只记本会话自己切入的 worktree（EnterWorktree 写入 session.worktree）：重启后恢复到同一个 worktree，相对路径不会悄悄落回主目录。
        // 作用域挂在同项目会话共用的工作区上，别的会话切入的不认领；作用域已经被退出（谁退的都一样）时把自己的记录也清掉
        if (agentLoop.session.worktree != null && (!agentLoop.workspace.inWorktree()
                || !com.minion.core.tools.PathIdentity.canonicalOrNormalized(java.nio.file.Paths.get(agentLoop.session.worktree))
                        .equals(com.minion.core.tools.PathIdentity.canonicalOrNormalized(agentLoop.workspace.worktreeRoot())))) agentLoop.session.worktree = null;
        if (agentLoop.costTrackingEnabled) agentLoop.session.costJson = agentLoop.costTracker.persistJson();   // §1.1 成本快照随会话落盘
        saveSession();
    }

    /** 强落盘：失败时抛出 IOException，供需要回滚内存状态的控制路径（如 SDK set_model）使用 */
    public void persistSessionOrThrow() throws java.io.IOException {
        agentLoop.session.cwd = agentLoop.workspace.cwd().toString();
        if (agentLoop.session.worktree != null && (!agentLoop.workspace.inWorktree()
                || !com.minion.core.tools.PathIdentity.canonicalOrNormalized(java.nio.file.Paths.get(agentLoop.session.worktree))
                        .equals(com.minion.core.tools.PathIdentity.canonicalOrNormalized(agentLoop.workspace.worktreeRoot())))) agentLoop.session.worktree = null;
        if (agentLoop.costTrackingEnabled) agentLoop.session.costJson = agentLoop.costTracker.persistJson();
        synchronized(agentLoop.sessionSaveLock) {
            agentLoop.session.taskState.observedPhaseTimings=agentLoop.phaseTimings();
            if (agentLoop.store != null) agentLoop.store.saveState(agentLoop.session);
        }
    }

    public void persistQueue() {
        if(agentLoop.store!=null) try { agentLoop.store.saveQueue(agentLoop.session); }
        catch(Exception e) { agentLoop.ui.onWarning("队列保存失败: " + e.getMessage()); }
    }

    /** 回答 AskUserQuestion（SessionManager.sendAnswer 转发）；无挂起时忽略 */
    public boolean answerAskUser(String answer) {
        return answerAskUser(answer, null);
    }

    /** 图片是当前提问的回答资料，不创建新任务或伪造用户续接指令。 */
    public boolean answerAskUser(String answer, List<ImagePart> images) {
        boolean answered = agentLoop.askUserTool.complete(answer, images);
        if (answered) agentLoop.intentGate.clarified();   // 路线图 T16 GATE：用户已澄清
        return answered;
    }

    public boolean answerAskUser(String answer, List<ImagePart> images, String expectedQuestionId) {
        boolean answered = agentLoop.askUserTool.complete(answer, images, expectedQuestionId);
        if (answered) agentLoop.intentGate.clarified();   // 路线图 T16 GATE：用户已澄清
        return answered;
    }

    /** D4 问题台账：接到 TaskState.qaLedger（会话级持久化、随 render 进压缩摘要）；dedupe=false 仅记录 */
    public void configureQaLedger(boolean dedupe) {
        agentLoop.askUserTool.setQaLedger(new com.minion.core.tools.AskUserQuestionTool.QaLedger() {
            @Override public String answered(String question) {
                TaskState.QaEntry e = agentLoop.session.taskState.findAnswered(question);
                return e == null ? null : e.answer;
            }
            @Override public void record(String question, String answer, String questionId) {
                agentLoop.session.taskState.recordQa(question, answer, questionId);
            }
        }, dedupe);
    }

    public void interrupt() {
        agentLoop.sessionHooks.cancelRunning();
        DiagnosticLog.info("agent-interrupt", "source=explicit_interrupt task=" + agentLoop.session.taskState.id);
        agentLoop.interrupted = true;
        agentLoop.advanceExecutionGeneration();
        Tool desktopControl = agentLoop.registry().get("ComputerControl");
        if (desktopControl instanceof com.minion.core.tools.computeruse.ComputerControl)
            ((com.minion.core.tools.computeruse.ComputerControl) desktopControl).emergencyStop();
        agentLoop.runtimeJobWait.cancel();
        agentLoop.wakeChildWaiters();
        com.minion.core.tools.dev.ProcessTool process=agentLoop.boundProcessTool;
        if(process!=null)process.cancelForeground(agentLoop.session.taskState.id,agentLoop.session.taskState.revision(),"用户明确停止主任务");
        for(com.minion.core.tools.db.DbTool db:agentLoop.boundDatabaseTools){
            db.cancelForeground(agentLoop.session.taskState.id,agentLoop.session.taskState.revision(),"用户明确停止主任务");
            db.cancelSynchronousQueries();
        }
        ChildTaskHost host=agentLoop.childHost;if(host!=null)host.cancelAll("用户停止主任务，取消传播至子任务");
        agentLoop.childOrchestrationFacade.cancelBackgroundChildren(job -> true, "用户停止主任务");
        for(SubAgentLoop child:agentLoop.activeChildren.values()) child.interrupt();
        agentLoop.intentGate.discard();   // 还没被采纳的意图检查不再有用
        agentLoop.llm.cancel(); // 中断进行中的流式请求
        List<Future<ToolResult>> cancelThese;
        synchronized (agentLoop.inFlight) {
            cancelThese = new ArrayList<Future<ToolResult>>(agentLoop.inFlight);
        }
        for (Future<ToolResult> f : cancelThese) {
            f.cancel(true); // 中断执行中的工具，避免等待全部 in-flight 完成
        }
    }

    /**
     * 运行中引导硬打断：只取消主循环当前前台作业与同步 JDBC 查询，不置 interrupted、不停子 Agent、不做桌面急停、
     * 不用 llm.cancel() 全局取消。仅在 steer.immediateDelivery 开且非用户停止态时由 cutForSteer 调用（等用户决策时由外层守卫跳过）。
     * revision 说明：offerSteering 的 advanceExecutionGeneration 只推进 executionGeneration，不改 taskState.revision()；
     * cutForSteer 又在 drainSupplements（addGuidance 推进 instructionRevision）之前执行，因此这里读到的 taskId/revision
     * 与当前前台进程/作业登记时绑定的值一致。所有取消入口均异步/非阻塞，可直接在 UI 线程触发。
     */
    void hardCancelForegroundWorkForSteer() {
        if (!agentLoop.steerDeliveredImmediately() || agentLoop.interrupted) return;
        String taskId = agentLoop.session.taskState.id;
        long revision = agentLoop.session.taskState.revision();
        String reason = "运行中引导立即送达，取消当前前台执行";
        com.minion.core.tools.dev.ProcessTool process = agentLoop.boundProcessTool;
        if (process != null) process.cancelForeground(taskId, revision, reason);
        for (com.minion.core.tools.db.DbTool db :
                new ArrayList<com.minion.core.tools.db.DbTool>(agentLoop.boundDatabaseTools)) {
            db.cancelForeground(taskId, revision, reason);
            db.cancelSynchronousQueries();
        }
        if (agentLoop.registry != null) {
            for (com.minion.core.tools.Tool tool : agentLoop.registry.all()) {
                if (tool instanceof com.minion.core.tools.BashTool)
                    ((com.minion.core.tools.BashTool) tool).cancelForegroundForScope(agentLoop, reason);
            }
        }
    }

    /** 运行中补充：入挂起队列（随会话落盘），检查点或下次发送时入历史 */
    public void offerSupplement(String text) { offerSupplement(text, null); }

    /** 运行中补充（带图）：文本与图片同步入挂起队列（随会话落盘） */
    public void offerSupplement(String text, List<ImagePart> images) {
        offerSteering(text,images);
    }

    public String offerSteering(String text,List<ImagePart> images) {
        if((text==null||text.trim().isEmpty())&&(images==null||images.isEmpty()))return null;
        agentLoop.intentGate.clarified();   // 路线图 T16 GATE：运行中用户发来的任何补充都算澄清
        if(text==null)text="";
        String id=java.util.UUID.randomUUID().toString(),sessionId;
        String taskId=agentLoop.session.taskState.id;Long revision=agentLoop.session.taskState.revision();
        long epoch;SteeringReceipt receipt;
        synchronized(agentLoop.sessionSaveLock) { synchronized(agentLoop.steeringFence) {
            sessionId=agentLoop.session.id;epoch=agentLoop.steeringEpoch;
            synchronized(agentLoop.session.pendingSupplements) {
                SteeringTracker.alignPending(agentLoop.session);
                agentLoop.session.pendingSupplements.add(text);
                agentLoop.session.pendingSupplementImages.add(images==null?new ArrayList<ImagePart>():new ArrayList<ImagePart>(images));
                agentLoop.session.pendingSteeringIds.add(id);
                receipt=SteeringTracker.create(agentLoop.session,id,ImagePart.displayText(images,text),taskId,revision);
            }
        } }
        agentLoop.advanceExecutionGeneration(); // Queued newer instructions fence not-yet-started stages immediately.
        agentLoop.session.todos.guidancePending();   // WP20 §9.3：引导一被接受就标「待确认」并发事件；业务状态一项不改
        agentLoop.runtimeJobWait.cancel(); // Publish input before wakeup; the waiter cannot miss the queued correction.
        agentLoop.wakeChildWaiters();
        if (agentLoop.steerDeliveredImmediately()) agentLoop.cutForSteer(); // 2.4.38 起默认开：不等当前这一步做完，立刻让模型读到
        publishSteering(java.util.Collections.singletonList(receipt),sessionId,epoch);
        return id;
    }

    /** 挂起补充全部入历史并清空队列（UI 事件在点击时已发，此处不再发） */
    void drainSupplements() {
        try {
            drainSupplementsIntoHistory();
        } finally {
            // WP20 §9.3：排空之后修订已成事实，清单立即跟上——修订变了旧项转「待重规划」，没变就解除「待确认」。
            // 排空中途执行代际变了（用户又发了新指令 / 停止）这次就没排成，补充还在队列里：引导还挂着，不能解「待确认」
            boolean stillQueued;
            synchronized (agentLoop.session.pendingSupplements) { stillQueued = !agentLoop.session.pendingSupplements.isEmpty(); }
            agentLoop.session.todos.sync(stillQueued);
        }
    }

    private void drainSupplementsIntoHistory() {
        List<String> texts;
        List<List<ImagePart>> imgs;
        List<String> ids;String sessionId=agentLoop.session.id;long epoch;
        synchronized(agentLoop.steeringFence){epoch=agentLoop.steeringEpoch;}
        synchronized (agentLoop.session.pendingSupplements) {
            if (agentLoop.session.pendingSupplements.isEmpty()) return;
            SteeringTracker.alignPending(agentLoop.session);
            texts = new ArrayList<String>(agentLoop.session.pendingSupplements);
            imgs = new ArrayList<List<ImagePart>>(agentLoop.session.pendingSupplementImages);
            ids = new ArrayList<String>(agentLoop.session.pendingSteeringIds);
        }
        for (int i = 0; i < texts.size(); i++) {
            synchronized(agentLoop.steeringFence){if(epoch!=agentLoop.steeringEpoch||!java.util.Objects.equals(sessionId,agentLoop.session.id))return;}
            String id=ids.get(i);
            if(id==null) {
                id=java.util.UUID.randomUUID().toString();
                SteeringReceipt legacy=SteeringTracker.create(agentLoop.session,id,texts.get(i),agentLoop.session.taskState.id,agentLoop.session.taskState.revision());
                synchronized(agentLoop.session.pendingSupplements){if(!agentLoop.session.pendingSteeringIds.isEmpty())agentLoop.session.pendingSteeringIds.set(0,id);}
                publishSteering(java.util.Collections.singletonList(legacy),sessionId,epoch);
            }
            List<ImagePart> images = i < imgs.size() ? imgs.get(i) : null;
            Message supplement=null;
            // A journal tail may already contain this insertion while the older checkpoint still has its pending queue.
            for(Message existing:agentLoop.session.messages)if(id.equals(existing.steeringId)){supplement=existing;break;}
            if(supplement==null) {
                supplement=Message.userSupplement(texts.get(i), images);
                supplement.steeringId=id; // Set BEFORE the immutable write-ahead event, never patched afterwards.
                supplement.userAuthored=true;supplement.origin=Message.Origin.REAL_USER;
                agentLoop.session.taskState.addGuidance(texts.get(i));
                appendLive(supplement);
            }
            SteeringReceipt inserted;
            synchronized(agentLoop.steeringFence) {
                if(epoch!=agentLoop.steeringEpoch||!java.util.Objects.equals(sessionId,agentLoop.session.id))return;
                inserted=SteeringTracker.inserted(agentLoop.session,supplement);
            }
            agentLoop.recallUserText = texts.get(i);
            agentLoop.historyRetrievalPending = true;
            agentLoop.memoryRecallPending = true;
            agentLoop.recallSameTaskOnly = true;
            agentLoop.recallHistoryEnabled = true;
            agentLoop.configureTaskContext();
            synchronized(agentLoop.sessionSaveLock) { synchronized (agentLoop.session.pendingSupplements) {
                if (!agentLoop.session.pendingSupplements.isEmpty()) agentLoop.session.pendingSupplements.remove(0);
                if (!agentLoop.session.pendingSupplementImages.isEmpty()) agentLoop.session.pendingSupplementImages.remove(0);
                if (agentLoop.session.pendingSteeringIds!=null&&!agentLoop.session.pendingSteeringIds.isEmpty()) agentLoop.session.pendingSteeringIds.remove(0);
            } }
            if(inserted!=null)publishSteering(java.util.Collections.singletonList(inserted),sessionId,epoch);
        }
    }

    /** 关闭工具执行池（会话删除/应用退出时调用；daemon 线程，shutdownNow 不等任务完成） */
    public void shutdown() {
        // WP13：关闭一开始就落下 fence——之后不再请求空闲续接、不再发无进展提醒；排在会话队列上的续接开轮前会看到 backgroundClosed
        agentLoop.parentResumeRequester = null;
        agentLoop.stopNoProgressReminder();
        agentLoop.backgroundClosed = true;
        agentLoop.sessionHooks.disable();
        if (agentLoop.session.controlNoticeSink == agentLoop.controlNoticeSink) agentLoop.session.controlNoticeSink = null;   // 之后后台投递直接丢弃
        agentLoop.runtimeJobWait.cancel();
        for(com.minion.core.tools.db.DbTool db:agentLoop.boundDatabaseTools)db.shutdown();
        RuntimeJobRegistry jobs=agentLoop.runtimeJobs;if(jobs!=null)try{jobs.close();}catch(java.io.IOException ignored){}
        ChildTaskHost host=agentLoop.childHost;if(host!=null)host.close();for(ChildTaskHost retired:agentLoop.retiredChildHosts)retired.close();
        // §8.1 后台子Agent：停止接收、取消排队/运行中的子任务并关闭后台池（守护线程，不等长任务）
        agentLoop.backgroundClosed=true;
        agentLoop.childOrchestrationFacade.cancelBackgroundChildren(job -> true, "会话关闭");
        agentLoop.wakeChildWaiters();
        for(SubAgentLoop child:agentLoop.activeChildren.values()) child.interrupt();
        ExecutorService background=agentLoop.backgroundPool;if(background!=null)background.shutdownNow();
        agentLoop.intentGate.close();
        agentLoop.pool.shutdownNow();
        agentLoop.taskBoardEvents.clear();   // WP20 §9.4.5：会话关了就摘掉清单事件的全部监听
        // §3.1 LSP：会话关了，它的语言服务器也收掉（工具池先停，免得还有查询在途）。以前全库没有人调 shutdown——
        // 每装载一个会话就多留一个 server 进程，一直到 JVM 退出（2026-12-10 审计 P1 #30）
        com.minion.core.tools.Tool lsp=agentLoop.registry.get("LSP");
        if(lsp instanceof com.minion.core.tools.dev.LspTool)((com.minion.core.tools.dev.LspTool)lsp).shutdown();
    }

    /**
     * 等工具池清理完成（应用退出收口用）：interrupt 后正在执行的 Bash 工具会走
     * killTree 清杀子进程，但工具池是 daemon 线程——JVM 不等 daemon 线程，若此处
     * 不等待，JVM 退出时 killTree 可能没执行完，bash 子进程变孤儿继续占 CPU
     * （关窗残留实测根因）。中断后工具任务最多 killTree(5s) + join(5s) 即结束，
     * 限时等待足够；杀不掉的极端情况限时返回，不拖死退出流程。
     */
    public void awaitToolsTerminated(long timeoutMs) {
        try {
            agentLoop.pool.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // §8.1 后台子Agent池同样限时等待：子 agent 的 LLM 客户端/线程随 executeChild 收尾释放
        ExecutorService background=agentLoop.backgroundPool;
        if(background!=null)try{background.awaitTermination(Math.min(timeoutMs,5000),TimeUnit.MILLISECONDS);}
        catch(InterruptedException e){Thread.currentThread().interrupt();}
    }

    /** 恢复历史会话（Task 21 /resume、-r）：消息引用直接复用；
     *  todo/usage 必须原地装载而非换新实例：Main 注册 TodoWriteTool 时捕获的是
     *  session.todos 实例引用，换实例会让工具继续写已废弃清单（任务状态丢失，同 /new 修复）。 */
    public void restoreSession(Session s) {
        agentLoop.sessionHooks.disable();
        synchronized(agentLoop.steeringFence){agentLoop.steeringEpoch++;}
        agentLoop.advanceExecutionGeneration();
        if(!java.util.Objects.equals(agentLoop.session.id,s.id))agentLoop.runtimeLedger.resetRuntimeJobScope();
        String previousSessionId=agentLoop.session.id;
        agentLoop.historyRetrievalPending = true;
        agentLoop.memoryRecallPending = true;
        agentLoop.recallSameTaskOnly = true;
        agentLoop.recallHistoryEnabled = true;
        agentLoop.clearFixedRecall();
        agentLoop.session.messages = s.messages;
        agentLoop.session.id = s.id;
        if(!java.util.Objects.equals(previousSessionId,agentLoop.session.id))agentLoop.bindLayeredSessionScope();   // 换了会话：外置目录与读回作用域跟着切
        agentLoop.reloadChildNotifications();
        agentLoop.session.createdAt = s.createdAt;
        agentLoop.session.workDir = s.workDir;
        agentLoop.session.modelName = s.modelName;
        agentLoop.session.modelDisplayName = s.modelDisplayName;
        agentLoop.session.runtimeModelConfig=s.runtimeModelConfig;
        agentLoop.session.subAgentModelName=null; agentLoop.session.subAgentMode=s.subAgentMode;
        agentLoop.session.subAgentTools=s.subAgentTools; agentLoop.session.contextProfile=s.contextProfile;
        agentLoop.session.preferredContextLimit=s.preferredContextLimit;
        agentLoop.session.observedContextLimit=s.observedContextLimit;
        agentLoop.session.context150kMigrationVersion=s.context150kMigrationVersion;
        agentLoop.session.title = s.title;
        agentLoop.session.taskState = s.taskState != null ? s.taskState : new TaskState();
        agentLoop.session.taskState.restoreFromHistory(agentLoop.session.messages);
        agentLoop.session.taskState.recoverAfterRestart();
        synchronized(agentLoop.session){
            agentLoop.session.pinnedFiles=s.pinnedFiles==null?null:new ArrayList<String>(s.pinnedFiles);
        }
        agentLoop.lastAssistantAt=0;
        for(int i=agentLoop.session.messages.size()-1;i>=0;i--){
            Message message=agentLoop.session.messages.get(i);
            if(message!=null&&message.role==Message.Role.ASSISTANT&&message.ts>0){
                agentLoop.lastAssistantAt=message.ts;break;
            }
        }
        agentLoop.session.queuedTasks = s.queuedTasks != null ? s.queuedTasks : new ArrayList<Session.QueuedTask>();
        synchronized(agentLoop.session) { agentLoop.session.artifacts = s.artifacts == null ? null : s.artifactsSnapshot(); }
        scrubHalfTurn(); // 恢复历史同样清洗半轮残留（外部/旧格式文件可能含残缺 toolCalls）
        agentLoop.scrubInvalidToolArguments();
        // 原地装载：连任务、修订、清单版本和历史一起认过来（WP20 §9.3），不把当前内存里的清单串到别的会话上。
        // 历史重建换了任务 ID：清单改认恢复出来的任务与修订——同一个任务，修订没变就还是同一份清单
        if (s.todos != null) {
            agentLoop.session.todos.adopt(s.todos);
            agentLoop.session.todos.rebind(agentLoop.session.taskState.id, agentLoop.session.taskState.revision());
        }
        if (s.usage != null) agentLoop.session.usage.restore(s.usage);
        restoreWorktreeScope(s);   // cwd 恢复（原有契约）+ 本会话切入的 worktree 作用域；装载期间若抽走了正在跑的会话的目录，SessionManager 会放回去
        if(agentLoop.contextManager!=null)agentLoop.contextManager.clearObservedRequestTokens();
        if (recoverLinkedArtifacts() > 0) persistSession();
        // 挂起补充随会话恢复（旧文件缺字段时 Gson 初始化器已兜底，此处再防御一次）
        agentLoop.session.pendingSupplements = s.pendingSupplements != null
                ? s.pendingSupplements : new ArrayList<String>();
        agentLoop.session.pendingSupplementImages = s.pendingSupplementImages != null
                ? s.pendingSupplementImages : new ArrayList<List<ImagePart>>();
        List<SteeringReceipt> receipts=s.steeringReceipts==null?null:s.steeringSnapshot();
        synchronized(agentLoop.session){agentLoop.session.steeringReceipts=receipts;}
        agentLoop.session.pendingSteeringIds=s.pendingSteeringIds==null?null:new ArrayList<String>(s.pendingSteeringIds);
        List<SteeringReceipt> recovered=SteeringTracker.recover(agentLoop.session);
        long epoch; synchronized(agentLoop.steeringFence){epoch=agentLoop.steeringEpoch;}
        publishSteering(recovered,agentLoop.session.id,epoch);
    }

    /**
     * Old sessions may contain a delivered local-file link without its artifact receipt.
     * Recover those user-visible links once on load so the workspace remains useful after upgrade.
     */
    int recoverLinkedArtifacts() {
        Map<String, GeneratedArtifact> candidates = new LinkedHashMap<String, GeneratedArtifact>();
        GeneratedArtifactCollector collector = new GeneratedArtifactCollector(agentLoop::evidencePathAllowed);
        for (Message message : agentLoop.session.messages) {
            if (message == null || message.role != Message.Role.ASSISTANT
                    || message.content == null || message.content.indexOf("](") < 0) continue;
            String taskId = message.taskId == null ? agentLoop.session.taskState.id : message.taskId;
            long revision = message.taskRevision == null ? agentLoop.session.taskState.revision() : message.taskRevision;
            for (GeneratedArtifact artifact : collector.references(
                    message.content, agentLoop.workspace.cwd(), taskId, revision)) {
                candidates.put(artifact.path, artifact);
            }
        }
        if (candidates.isEmpty()) return 0;
        int added = 0;
        synchronized (agentLoop.session.taskState) {
            synchronized (agentLoop.artifactFence) {
                for (GeneratedArtifact artifact : candidates.values()) {
                    if (agentLoop.session.registerArtifact(artifact) != null) added++;
                }
            }
        }
        return added;
    }

    /** /new:清空当前会话内容并回到工作区根。
     *  todo/usage 必须原地清空而非换新实例：Main 注册 TodoWriteTool 时捕获的是 session.todos
     *  的实例引用，换新实例会让工具继续写已废弃的空清单（任务状态丢失）。
     *  id/createdAt 必须重新生成：旧 id 会话已随 /new 落盘，沿用旧 id 会让新会话的
     *  自动落盘覆盖上一个会话文件。 */
    public void startNewSession() {
        agentLoop.sessionHooks.disable();
        synchronized(agentLoop.steeringFence){agentLoop.steeringEpoch++;}
        agentLoop.advanceExecutionGeneration();
        agentLoop.runtimeLedger.resetRuntimeJobScope();
        agentLoop.compactionHandoffPending = false;
        agentLoop.historyRetrievalPending = false;
        agentLoop.recallHistoryEnabled = false;
        agentLoop.recallUserText = null;
        agentLoop.clearFixedRecall();
        agentLoop.session.messages.clear();
        synchronized(agentLoop.session) { agentLoop.session.artifacts = null; }
        synchronized(agentLoop.session) { agentLoop.session.steeringReceipts=null; }
        synchronized(agentLoop.session) { if(agentLoop.session.pinnedFiles!=null)agentLoop.session.pinnedFiles.clear(); }
        if(agentLoop.session.readState!=null)agentLoop.session.readState.contextLedger().invalidateAll();
        agentLoop.lastAssistantAt=0;
        agentLoop.session.pendingSteeringIds=null;
        agentLoop.session.pendingSupplements.clear();
        agentLoop.session.pendingSupplementImages.clear();
        agentLoop.session.todos.clear();
        agentLoop.session.taskState = new TaskState();
        agentLoop.session.queuedTasks.clear();
        agentLoop.session.usage.reset();
        agentLoop.session.regenerateId();
        agentLoop.bindLayeredSessionScope();   // 会话号换了：外置目录与读回作用域跟着切到新会话
        agentLoop.reloadChildNotifications();
        agentLoop.workspace.resetCwd();   // 同时退出切入的 worktree
        agentLoop.session.worktree = null;
        if (agentLoop.confirmGate != null) agentLoop.confirmGate.setSessionWorktreeRoot(null);
        if(agentLoop.contextManager!=null)agentLoop.contextManager.clearObservedRequestTokens();
    }

    /**
     * 本会话被激活或开始一轮时，恢复它自己的 worktree 作用域：同一项目的会话共用一个工作区（当前目录是共用的），
     * 没有会话在跑时由要看 / 要跑的这个会话决定“当前目录”是不是它切入的 worktree，别的会话的 worktree 不会带过来。
     * 有会话在跑时它还在用共用的工作区，调用方这时不调。
     */
    public void restoreWorktreeScope() { restoreWorktreeScope(agentLoop.session); }

    /** 先清掉上一个会话可能留下的 worktree 作用域，再按本会话的记录恢复；worktree 已被清理就回到项目根 */
    void restoreWorktreeScope(Session s) {
        agentLoop.workspace.exitWorktree();
        if (s.worktree != null && !s.worktree.trim().isEmpty()
                && agentLoop.workspace.enterWorktree(java.nio.file.Paths.get(s.worktree)) == null) s.worktree = null;
        // 没切入 worktree 的会话，落盘时的 cwd 可能是别的会话的 worktree 目录（共用工作区带过来的）：不恢复到别人的 worktree 里
        java.nio.file.Path saved = s.cwd == null || s.cwd.trim().isEmpty() ? null
                : com.minion.core.tools.PathIdentity.canonicalOrNormalized(java.nio.file.Paths.get(s.cwd));
        java.nio.file.Path worktrees = com.minion.core.tools.PathIdentity.canonicalOrNormalized(
                java.nio.file.Paths.get(agentLoop.workspace.workDir()).resolve(".minion").resolve("git-worktrees"));
        boolean foreign = !agentLoop.workspace.inWorktree() && saved != null && saved.startsWith(worktrees);
        if (!foreign) agentLoop.workspace.restore(s.cwd);
        agentLoop.session.worktree = s.worktree;
        if (agentLoop.confirmGate != null) agentLoop.confirmGate.setSessionWorktreeRoot(agentLoop.workspace.inWorktree() ? agentLoop.workspace.worktreeRoot() : null);
    }

    /**
     * 半轮残留清洗：最近一条 assistant 消息带 toolCalls 但后续 TOOL 结果不完整（工具阶段中断/损坏历史），
     * 剥离其 toolCalls；残缺的 tool 结果一并移除；纯工具调用空壳消息整条移除。
     * 否则下轮请求发出「assistant 含 tool_calls 无对应 tool 结果」→ API 400 且非重试。
     * 空壳判定只看 content：仅思考无正文的 assistant 同样必须移除（DeepSeek 思考模式硬性要求
     * assistant 消息带 content 或 tool_calls，仅 reasoning_content 回传会 400）。
     */
    void scrubHalfTurn() {
        RecoverySupport.beforeScrubHalfTurn(agentLoop); // P0-A：清洗半轮前捕获宿主中断事实，不改变下方 wire 清洗规则
        for (int i = agentLoop.session.messages.size() - 1; i >= 0; i--) {
            Message m = agentLoop.session.messages.get(i);
            if (m.role != Message.Role.ASSISTANT) continue;
            int need = m.toolCalls == null ? 0 : m.toolCalls.size();
            int have = 0;
            for (int j = i + 1; j < agentLoop.session.messages.size(); j++) {
                if (agentLoop.session.messages.get(j).role == Message.Role.TOOL) have++;
            }
            if (need > 0 && have < need) {
                m.toolCalls = null;
                // 其后不完整的 tool 结果与剥离后的消息不对应，一并移除
                while (agentLoop.session.messages.size() > i + 1) {
                    agentLoop.session.messages.remove(agentLoop.session.messages.size() - 1);
                }
            }
            // 空壳 assistant 整条移除（无正文且无工具调用——含仅思考消息与旧格式残留），避免空消息进请求
            if (m.content == null && (m.toolCalls == null || m.toolCalls.isEmpty())) {
                agentLoop.session.messages.remove(i);
            }
            break; // 只需检查最近一条 assistant
        }
    }

    void steeringFeedback(SteeringTracker.Request request,boolean feedback) {
        List<SteeringReceipt> changed;
        synchronized(agentLoop.steeringFence) {
            if(request.epoch!=agentLoop.steeringEpoch||!java.util.Objects.equals(request.sessionId,agentLoop.session.id)
                    ||!java.util.Objects.equals(request.taskId,agentLoop.session.taskState.id))return;
            if(request.ids.isEmpty()||feedback&&request.feedback)return;
            if(feedback&&agentLoop.interrupted)return; // No late/cancel-only feedback can invent delivery; a prior read is retained.
            changed=feedback?SteeringTracker.feedback(agentLoop.session,request):SteeringTracker.failed(agentLoop.session,request);
        }
        publishSteering(changed,request.sessionId,request.epoch);
    }

    void publishSteering(List<SteeringReceipt> changed,String sessionId,long epoch) {
        if(changed.isEmpty())return;
        persistSession();
        synchronized(agentLoop.steeringFence) {
            if(epoch!=agentLoop.steeringEpoch||!java.util.Objects.equals(sessionId,agentLoop.session.id))return;
            for(SteeringReceipt receipt:changed)for(SteeringReceipt current:agentLoop.session.steeringSnapshot())
                if(java.util.Objects.equals(receipt.id,current.id)&&receipt.updatedAt==current.updatedAt)
                    agentLoop.ui.onSteeringReceipt(current.copy());
        }
    }

    boolean hasPendingSupplements() {
        synchronized(agentLoop.session.pendingSupplements){return !agentLoop.session.pendingSupplements.isEmpty();}
    }

    /** No history/messages/todos mutation. A branch question is text-only and uses its own connection. */
    public String askSideQuestion(String question,String model,String background) throws Exception {
        try(AgentRuntime runtime=agentLoop.childRuntime(model,"side-"+java.util.UUID.randomUUID())) {
            List<Message> request=new ArrayList<Message>();
            request.add(Message.user(SideConversationService.buildUserPrompt(background, question)));
            return runtime.client.completeChat(request,"仅回答旁支问题，禁止执行主任务、修改文件或生成工具调用。不知道的内容明确说明，不得假装检查过文件。");
        }
    }

}
