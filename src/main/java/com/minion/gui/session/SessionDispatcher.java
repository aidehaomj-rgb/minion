package com.minion.gui.session;

import com.google.gson.Gson;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentRuntime;
import com.minion.core.agent.TaskState;
import com.minion.core.agent.RetryProgress;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.agent.TitleGenerator;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceConfig;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.config.WorkspacePaths;
import com.minion.core.context.ContextManager;
import com.minion.core.context.TokenCounter;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpToolInfo;
import com.minion.core.security.SecretStore;
import com.minion.core.tools.mcp.McpProxyTool;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillSet;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.ApplyPatchTool;
import com.minion.core.tools.EditTool;
import com.minion.core.tools.GlobTool;
import com.minion.core.tools.GrepTool;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.MultiEditTool;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.WebFetchTool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.WriteTool;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.checkpoint.CheckpointTool;
import com.minion.core.tools.data.ExcelTool;
import com.minion.core.tools.data.DatabaseTool;
import com.minion.core.tools.data.DocumentTool;
import com.minion.core.tools.data.TextProcessTool;
import com.minion.core.tools.data.SqliteTool;
import com.minion.core.tools.dev.BuildTool;
import com.minion.core.tools.dev.FilesTool;
import com.minion.core.tools.dev.GitTool;
import com.minion.core.tools.dev.ProcessTool;
import com.minion.core.tools.dev.ProjectTool;
import com.minion.core.tools.knowledge.KnowledgeTool;
import com.minion.core.tools.context.ContextTool;
import com.minion.core.tools.context.MemoryTool;
import com.minion.core.tools.python.PythonRuntime;
import com.minion.core.tools.python.PythonTool;
import com.minion.core.tools.system.DiagnosticsTool;
import com.minion.core.tools.system.LogsTool;
import com.minion.core.tools.system.OpenUrlTool;
import com.minion.core.tools.system.UpdateTool;
import com.minion.core.tools.security.PermissionTool;
import com.minion.core.tools.security.SecretsTool;
import com.minion.core.tools.skills.SkillAdminTool;
import com.minion.gui.command.CommandDispatcher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 消息与命令派发（W17 从 SessionManager 拆出）：用户输入的发送与排队、引导的暂存 / 提升 / 丢弃、补充与回答、
 * 思考与权限模式切换、键位、上下文固定与折叠、斜杠命令与直通命令、IDE 桥命令、侧问、队列任务编辑。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 SessionManager 里，经 manager 读写；SessionManager 上留一行转调。
 */
final class SessionDispatcher {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final SessionManager manager;

    SessionDispatcher(SessionManager manager) { this.manager = manager; }

    /** 发送：新会话（titlePending）先本地置标题，再跑正式任务 */
    public void send(final SessionHandle h, final String text) { send(h, text, null); }

    /** 发送（带图）：图片随消息以 OpenAI 视觉 content 数组传给模型 */
    public void send(final SessionHandle h, final String text, final List<ImagePart> images) {
        send(h, text, images, false);
    }

    /**
     * 输入框手动发送（运行中「补充指令…」回车/按钮、空闲发送、纯文本或带图）：steer.immediateDelivery 开启且当前有回合在跑时，
     * 立即作为引导注入当前任务并触发硬打断，不往串行池排一个新的 runUserTurn；开关关闭、空闲或用户已点停止时回落原 send。
     * 与 send 回合尾放下 running 的交接块共用 synchronized(h)，保证「判 running + offerSteering」与「转空闲」互斥。
     */
    public void sendUserInput(final SessionHandle h, final String text, final List<ImagePart> images) {
        if (h == null || h.deleted) return;
        if ((text == null || text.trim().isEmpty()) && (images == null || images.isEmpty())) return;
        if (!manager.ensureLoaded(h)) return;
        boolean steered = false;
        AgentLoop loop = h.loop;
        if (loop != null && loop.steerDeliveredImmediately()) {
            synchronized (h) {
                loop = h.loop;
                if (h.running && !h.deleted && loop != null && loop.steerDeliveredImmediately() && !loop.wasInterrupted()) {
                    steered = loop.offerSteering(text, images) != null;
                }
            }
        }
        if (steered) {
            manager.sessionLoader.promoteSession(h);
            h.controller.onSystem("已打断当前执行，优先处理你的引导");
            return;
        }
        send(h, text, images, false);
    }

    void send(final SessionHandle h, final String text, final List<ImagePart> images, final boolean queuedTask) {
        send(h,text,images,queuedTask,null);
    }

    /** WP14：调度器把一次自动化运行交给会话的串行队列。true = 已经排进去（宿主接受了，回执随后由会话线程补上）；false = 会话已经不在了 */
    boolean sendScheduled(final SessionHandle h, final String text, final com.minion.core.agent.LocalJobs.Job scheduledJob) {
        return send(h,text,null,true,scheduledJob);
    }

    /** 所有发送的公共入口。返回 false = 会话 / 工作空间已经不在了，或者加载不出来：什么都没排进队列 */
    private boolean send(final SessionHandle h, final String text, final List<ImagePart> images, final boolean queuedTask,
                         final com.minion.core.agent.LocalJobs.Job scheduledJob) {
        if (h == null) return false;
        final SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(h.workspaceName);
        if (ctx == null) return false;
        if (!manager.ensureLoaded(h)) return false;
        // 开始一轮之前先让共用的工作区回到本会话自己的 worktree 作用域（没有会话在跑时）：
        // 用户切看过别的会话之后，“当前目录”可能已经不是本会话切入的 worktree 了
        if (!SessionManager.anyRunning(ctx)) h.loop.restoreWorktreeScope();
        final long dispatchGeneration = h.beginDispatch();
        final long submittedAtNanos=System.nanoTime();
        manager.sessionLoader.promoteSession(h);
        try {                                   // WP14：线程池已经关了（会话正在关）就别把 running 留在「真」，也要让调用方知道没排进去
        h.pool.submit(new Runnable() {
            @Override public void run() {
                final long dispatchQueueMillis=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-submittedAtNanos);
                boolean dispatchTimingRecorded=false;
                try {
                    if (h.deleted) return; // 队列积压期间被删除
                    if (!manager.ensureLoaded(h)) { h.finishDispatch(dispatchGeneration); return; }
                    if (h.titlePending) {
                        h.title = TitleGenerator.localTitle(text); // 本地截取，不再走 LLM 摘要
                        if (h.deleted) return; // 摘要期间被删除：不再落盘/通知
                        h.titlePending = false;
                        h.session.title = h.title;
                        manager.sessionLoader.persist(h);
                        manager.notifyTitleChanged(h);
                        // §6.3 LLM 标题升级：SideQuery 异步（≤8 字；失败静默保留本地标题，不阻塞首轮）
                        final String titleSource = text;
                        h.pool.submit(() -> {
                            try {
                                String upgraded = TitleGenerator.llmTitle(
                                        h.llm.forRole(com.minion.core.llm.RoleRoutedLlmClient.TITLE), titleSource);
                                if (upgraded == null || h.deleted || h.titlePending) return;
                                h.title = upgraded;
                                h.session.title = upgraded;
                                manager.sessionLoader.persist(h);
                                manager.notifyTitleChanged(h);
                            } catch (Exception ignored) { /* 标题升级失败保留本地截取 */ }
                        });
                    }
                    h.running = true;
                    manager.notifyRunningChanged(h, true);
                    try {
                        String currentText = text;
                        List<ImagePart> currentImages = images;
                        boolean forceNew = queuedTask;
                        boolean scheduledTurn = scheduledJob != null;
                        boolean automaticContinuation = false;
                        int steerTailRescues = 0;
                        while (!h.deleted) {
                            boolean continueLoop = false;
                            boolean exitRequested = false;
                            SessionHandle.QueuedMessage queued = null;
                            loopBody: {
                            if(automaticContinuation) {
                                automaticContinuation=false;
                                if(!h.loop.runContinuationTurn()) { exitRequested = true; break loopBody; }
                            }
                            // W13：带上计划任务 id / 名称，这一回合登记进运行任务账本（右侧「运行」面板看得到、停得下）
                            // W14：任务自带的扩展授权只在本回合有效
                            else if(scheduledTurn){
                                // WP14：真正开始之前先向调度器回报——排队期间被用户取消的，这里就不跑了
                                if(!manager.runtimeConfigurer.scheduledTurnStarting(h,scheduledJob)){ exitRequested = true; break loopBody; }
                                try{h.loop.runScheduledTurn(currentText,forceNew,new java.util.HashSet<String>(scheduledJob.allowedTools),
                                        new String[]{scheduledJob.id,scheduledJob.title},scheduledJob);}
                                finally{manager.runtimeConfigurer.scheduledTurnOver(h);}
                            }
                            else h.loop.runUserTurn(currentText, currentImages, forceNew);
                            if(!dispatchTimingRecorded){h.loop.recordQueueWait(dispatchQueueMillis);dispatchTimingRecorded=true;}
                            synchronized(h) {
                                synchronized(h.session.pendingSupplements) {
                                    if(h.loop.lastTurnSucceeded() && !h.session.pendingSupplements.isEmpty()) {
                                        currentText="继续当前任务，先处理刚收到的补充要求";
                                        currentImages=null; forceNew=false;
                                        continueLoop = true;
                                        break loopBody;
                                    }
                                }
                            }
                            // 内网浏览器方案 BR18：浏览器把它挡住了（没有人就做不到的那几类）也算没完成——按失败结算、通知用户
                            if(scheduledTurn)manager.runtimeConfigurer.settleScheduled(h,scheduledJob,
                                    h.loop.lastTurnSucceeded()&&!h.loop.scheduledTurnBlocked(),interrupted(h));
                            if (!h.loop.lastTurnSucceeded()) {
                                // Resume only an ordinary task stopped by the tool-round boundary.
                                // A queued user instruction, interruption, scheduled read-only job,
                                // or tool-free turn must never trigger unattended extra work.
                                boolean noSupplements;
                                synchronized(h.session.pendingSupplements) {noSupplements=h.session.pendingSupplements.isEmpty();}
                                if(!scheduledTurn && !h.deleted && !h.loop.wasInterrupted()
                                        && h.loop.lastTurnToolRounds()>0 && noSupplements
                                        && h.queuedSnapshot().isEmpty()
                                        && "paused".equals(h.session.taskState.status)
                                        && "round_limit".equals(h.session.taskState.pauseCode)
                                        && h.session.taskState.canAutomaticallyContinue()) {
                                    h.controller.onSystem("工具轮次边界已保存，正在自动续接未完成任务（第 "
                                            + (h.session.taskState.automaticContinuations + 1) + " 次；有界且不重放用户指令）");
                                    automaticContinuation=true;
                                    continueLoop = true;
                                    break loopBody;
                                }
                                if (!h.queuedSnapshot().isEmpty()) h.controller.onSystem("当前任务暂停/失败，后续队列保留，不会自动执行");
                                else if("round_limit".equals(h.session.taskState.pauseCode)
                                        && !h.session.taskState.canAutomaticallyContinue())
                                    h.controller.onSystem("自动续接预算已用尽，任务仍未完成；断点已保存，请人工检查后继续");
                                exitRequested = true;
                                break loopBody;
                            }
                            } // loopBody

                            // 与 sendUserInput 的「synchronized(h) 内判 running + offerSteering」用同一把锁互斥：
                            // 判 running 投进来的引导若恰好落在本轮最后一次 drain 之后，这里在放下 running 之前一定看得到并续跑消费；
                            // 若这里先判空并放下 running，后到的 sendUserInput 在锁内看到 running=false 会直接开新轮，绝不丢在 pendingSupplements。
                            boolean again = continueLoop;
                            synchronized (h) {
                                if (!continueLoop && !exitRequested) {
                                    queued = h.pollQueued();
                                    if (queued != null) again = true;
                                    else if (hasPendingSupplements(h)) {
                                        currentText="继续当前任务，先处理刚收到的补充要求";
                                        currentImages=null; forceNew=false;
                                        again = true;
                                    } else h.running=false; // Atomic handoff with stage/promote/sendUserInput.
                                } else if (!continueLoop && exitRequested) {
                                    if (!hasPendingSupplements(h)) steerTailRescues = 0;
                                    if (!scheduledTurn && !h.deleted && !h.loop.wasInterrupted()
                                            && steerTailRescues < 3 && hasPendingSupplements(h)) {
                                        // 回合已决定收尾/退出、lastTurnSucceeded 为 false 时也绝不把用户刚发的引导留在挂起队列里没人读；
                                        // 用户点过停止（wasInterrupted）绝不续跑，有界重试防落盘持续失败死循环。
                                        steerTailRescues++;
                                        currentText="继续当前任务，先处理刚收到的补充要求";
                                        currentImages=null; forceNew=false;
                                        scheduledTurn=false;
                                        again = true;
                                    } else if (h.currentDispatchGeneration() == dispatchGeneration) h.running=false;
                                }
                            }
                            if (!again) break;
                            if (queued != null) {
                                manager.persistQueue(h);
                                h.controller.onSystem("开始执行队列中的下一项任务");
                                currentText = queued.text;
                                currentImages = queued.images;
                                forceNew = true;
                                scheduledTurn = false;
                            }
                        }
                    } finally {
                        // 回执幂等：这一轮已经结算过（包括排队时就被取消）的不会再写
                        if(scheduledJob!=null)manager.runtimeConfigurer.settleScheduled(h,scheduledJob,false,interrupted(h));
                        if (h.deleted) {
                            // 运行中被删除：runUserTurn 退出路径已把文件写回（deleted 对 AgentLoop 不可见），
                            // 此处补删，防重启后 restore 复活
                            try { ctx.store.delete(h.id); }
                            catch (Exception e) { manager.notifyError("删除会话文件失败: " + e.getMessage()); }
                        }
                        boolean idle = h.finishDispatch(dispatchGeneration);
                        if (idle) {
                            if (h.askPending) { // 中断路径 onAskUserDone 不回调，此处兜底复位
                                h.askPending = false;
                                h.askQuestion = null;
                                manager.notifyAskChanged(h, false);
                            }
                            manager.notifyRunningChanged(h, false);
                        }
                        retryParentResumeAfterIdle(h, idle);
                    }
                } catch (Exception e) {
                    if(scheduledJob!=null)manager.runtimeConfigurer.settleScheduled(h,scheduledJob,false,interrupted(h));
                    boolean idle = h.finishDispatch(dispatchGeneration);
                    if (idle) {
                        if (h.askPending) { // 中断路径 onAskUserDone 不回调，此处兜底复位
                            h.askPending = false;
                            h.askQuestion = null;
                            manager.notifyAskChanged(h, false);
                        }
                        manager.notifyRunningChanged(h, false);
                    }
                    manager.notifyError("任务执行异常: " + e.getMessage());
                    retryParentResumeAfterIdle(h, idle);
                }
            }
        });
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            h.finishDispatch(dispatchGeneration);
            return false;
        }
        return true;
    }

    private static boolean interrupted(SessionHandle h){return h.loop!=null&&h.loop.wasInterrupted();}

    private static boolean hasPendingSupplements(SessionHandle h) {
        synchronized (h.session.pendingSupplements) { return !h.session.pendingSupplements.isEmpty(); }
    }

    public void stop(SessionHandle h) {
        if (h != null && h.running) {
            com.minion.core.diagnostics.DiagnosticLog.info("session-stop", "source=stop_action session=" + h.id);
            h.loop.interrupt(); // 只取消当前客户端；换模型后 in-flight 请求在旧（已退役）客户端上
            h.closeRetired();   // 一并取消旧客户端的流式请求，防「终止」失效等旧流自然结束（数分钟）
        }
    }

    /** 路线图 T16：停掉当前回合，把原请求以计划模式重新发一次（只读探索、产出计划供审批）。按钮文字已明说会停止，
     *  这是用户的显式决定。会话线程是单线程的：重发排在被中断的回合之后；执行模式只对这一条新任务生效。 */
    public void restartInPlanMode(SessionHandle h, com.minion.core.agent.IntentGuardNotice notice) {
        if (h == null || h.deleted || notice == null || !h.running) return;   // 回合已结束：没有可停止的东西，不重跑
        if (!manager.ensureLoaded(h)) return;
        stop(h);
        h.loop.requestExecutionMode(com.minion.core.agent.ExecutionMode.PLAN);
        h.controller.onSystem("已停止当前执行，改为以计划模式重新开始这条请求（只读探索，产出计划供你审批）");
        send(h, notice.input, notice.images.isEmpty() ? null : new ArrayList<>(notice.images), true);
    }

    /** Default is queue; only an explicit promotion steers the running task. */
    public void stageGuidance(SessionHandle h, String text, List<ImagePart> images) {
        if(h==null || h.deleted) return;
        if(!manager.ensureLoaded(h)) return;
        synchronized(h) {
            h.enqueue(text,images,true);
            manager.persistQueue(h);
            if(!h.running) {
                SessionHandle.QueuedMessage next=h.pollQueued();
                manager.persistQueue(h);
                if(next!=null) send(h,next.text,next.images,true);
            }
        }
    }

    public void promoteGuidance(SessionHandle h) {
        if(h==null || h.deleted) return;
        if(!manager.ensureLoaded(h)) return;
        synchronized(h) {
            SessionHandle.QueuedMessage task=h.takeGuide();
            if(task==null) return;
            if(h.running) h.loop.offerSteering(task.text,task.images);
            else send(h,task.text,task.images,true);
            manager.persistQueue(h);
        }
    }

    public void discardGuidance(SessionHandle h) {
        if(manager.ensureLoaded(h)) { h.takeGuide(); manager.persistQueue(h); }
    }

    /**
     * §2.3 三档优先发送：now=运行中则中断在途工具（loop.interrupt：已完成结果保留、
     * 未执行 tool_use 由既有中断路径补 interrupted 结果）并以队首任务续跑；
     * next=插队首（当前工具结束后优先）；later=队尾（既有语义）。空闲会话立即派发。
     */
    public String sendPrioritized(final SessionHandle h, final String text, final String priority) {
        if (h == null || text == null || text.trim().isEmpty()) return "消息为空";
        if (!manager.ensureLoaded(h)) return "会话不可用";
        if ("now".equals(priority) && h.running && h.loop != null) {
            h.loop.interrupt();
            h.controller.onWarning("已请求中断当前任务（now 优先级），队列任务将接续执行");
        }
        int position = h.enqueue(text, null, false, priority);
        h.loop.persistQueue();
        if (!h.running) dispatchQueuedIfIdle(h);
        return "已按 " + priority + " 优先级入队，位置 " + position;
    }

    /** 空闲且有队列时立即派发队首（now/next 直达；失败保留在队列） */
    void dispatchQueuedIfIdle(SessionHandle h) {
        try {
            SessionHandle.QueuedMessage next = h.pollQueued();
            if (next != null) {
                h.loop.persistQueue();
                send(h, next.text, next.images, true);
            }
        } catch (Exception ignored) { }
    }

    /**
     * WP13：子 Agent 返回时主 Agent 空闲——在本会话的串行队列上续接没做完的任务，不并发重入（开关默认关）。
     * fence 是 {@link SessionHandle#running} 与派发代际：正在跑的回合由它自己在安全点取通知；队列里有用户更新的指令时只留痕、
     * 不抢跑；会话已删除或已被替换时不动。开轮前先把 running 置上，和 {@link #send} 的队尾交接用同一把锁。
     * 返回接没接下（2026-12-17 审计 P1-2）：核心据此决定要不要把这一代记成「已请求」。
     * 没接下的那几种里，「这一轮还在收尾」会由本会话收尾转空闲时补问一次（{@link #retryParentResumeAfterIdle}）；
     * 用户排队、会话已删除等由下一次子 Agent 返回或用户动作再触发。 */
    boolean requestParentResume(final SessionHandle h, final String sessionId, final long generation) {
        if (h == null || h.deleted || !h.isLoaded() || !h.id.equals(sessionId)) return false;
        final SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(h.workspaceName);
        if (ctx == null) return false;
        // 与 send 同一个口径：开始一轮之前，没有会话在跑时让共用的工作区回到本会话自己的 worktree 作用域
        if (!h.running && !SessionManager.anyRunning(ctx)) h.loop.restoreWorktreeScope();
        final long dispatch;
        synchronized (h) {
            if (h.running) return false;   // 活动回合：通知由它自己在安全点取，不另开并行根回合
            if (!h.queuedSnapshot().isEmpty()) {
                if (h.resumeDeferralNotYetNoted(generation))
                    h.controller.onSystem("后台子 Agent 已返回，结果已保留；队列里有你的指令，未自动续接");
                return false;
            }
            if (!h.loop.notificationContinuationAvailable()) return false;
            dispatch = h.beginDispatch();   // 原子占位：running=true、派发代际 +1
        }
        try {
            h.pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        // 排到之前用户又发了消息（派发代际变了）：用户新输入优先于旧通知，这一轮不开
                        if (h.deleted || dispatch != h.currentDispatchGeneration()
                                || !h.loop.notificationContinuationAvailable()) return;
                        h.controller.onSystem("后台子 Agent 已返回，正在续接未完成的任务（有界，不重放用户指令）");
                        h.loop.runNotificationContinuationTurn(generation);
                    } catch (RuntimeException failed) {
                        manager.notifyError("续接未完成任务时出错: " + failed.getMessage());
                    } finally {
                        boolean idle = h.finishDispatch(dispatch);
                        if (idle) {
                            // 续接成功且期间用户排了队：和用户回合结束时一样接着派发队首（由接手的那个派发负责收尾状态）；
                            // 失败 / 暂停则保留队列，不自动执行
                            boolean handedOver = false;
                            if (h.loop.lastTurnSucceeded() && !h.queuedSnapshot().isEmpty()) {
                                dispatchQueuedIfIdle(h);
                                handedOver = h.running;
                            }
                            if (!handedOver) manager.notifyRunningChanged(h, false);
                        }
                        retryParentResumeAfterIdle(h, idle);
                    }
                }
            });
            manager.notifyRunningChanged(h, true);
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            // 会话正在关闭（线程池已停）：这一轮不续接，通知留在台账里，下次打开会话时处理
            h.finishDispatch(dispatch);
            return false;
        }
        return true;
    }

    /** P2-5：immediate 模式下子 Agent 完成入账时主 Agent 空闲——在本会话的串行队列上只做一次通知排空，不开模型轮。
     *  完成回调线程不碰会话消息。有回合在跑时也接：任务排在它后面，通知由那个回合的安全点先取，这一趟多半是空转。
     *  会话已删除、循环已被替换时不动（那个循环不再使用）；线程池已停说明会话正在关闭，通知留在台账里。 */
    boolean requestNoticeDrain(final SessionHandle h, final String sessionId) {
        if (h == null || h.deleted || !h.isLoaded() || !h.id.equals(sessionId)) return false;
        final AgentLoop loop = h.loop;
        try {
            h.pool.execute(new Runnable() {
                @Override public void run() {
                    if (h.deleted || h.loop != loop) return;
                    try { loop.drainControlNoticesWhenIdle(); }
                    catch (RuntimeException failed) { manager.notifyError("注入后台子 Agent 通知时出错: " + failed.getMessage()); }
                }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            return false;
        }
    }

    /** 2026-12-17 审计 P1-2：核心在回合的 finally 里补问续接时，这一轮在界面这边还没收完（running 还没放下），只能先不接；
     *  这里是它真正转空闲的地方——由这一轮的收尾把会话切回空闲的，补问一次。同一个执行代际核心只接一次，接过的这里等于没问；
     *  会话已删除、或收尾时已交给别的派发（队列交接）的不问。 */
    private void retryParentResumeAfterIdle(final SessionHandle h, boolean turnedIdle) {
        if (!turnedIdle || h.deleted || h.loop == null || h.running) return;
        try { h.loop.retryParentResumeAfterIdle(); }
        catch (RuntimeException failed) { manager.notifyError("补问续接时出错: " + failed.getMessage()); }
    }

    /** 运行中补充：入 AgentLoop 挂起队列 + 发聊天标识事件（UI 事件仅在点击时发一次，注入不重发） */
    public void sendSupplement(final SessionHandle h, final String text) { sendSupplement(h, text, null); }

    /** 运行中补充（带图）：图片占位并入聊天标识事件（聊天区不渲染图片本体） */
    public void sendSupplement(final SessionHandle h, final String text, final List<ImagePart> images) {
        if (h == null || ((text == null || text.trim().isEmpty())&&(images==null||images.isEmpty()))) return;
        if (!manager.ensureLoaded(h)) return;
        h.loop.offerSteering(text, images);
    }

    /** 回答 AskUserQuestion：完成挂起的等待（未挂起时忽略）；回答作为工具结果回传继续本轮 */
    public void sendAnswer(final SessionHandle h, final String text) {
        sendAnswer(h, text, null);
    }

    /** 返回是否接收；失败时输入框保留草稿，不转成新任务或运行中补充。 */
    public boolean sendAnswer(final SessionHandle h, final String text, final List<ImagePart> images) {
        boolean accepted=h!=null&&!h.deleted&&h.running&&h.loop!=null&&h.loop.answerAskUser(text,images);
        if(accepted)manager.sessionLoader.promoteSession(h);return accepted;
    }

    public boolean sendAnswer(final SessionHandle h, final String text, final List<ImagePart> images, final String expectedQuestionId) {
        boolean accepted=h!=null&&!h.deleted&&h.running&&h.loop!=null&&h.loop.answerAskUser(text,images,expectedQuestionId);
        if(accepted)manager.sessionLoader.promoteSession(h);return accepted;
    }

    /** §10.1 Alt+T：会话思考开关（model.thinking 翻转；下一轮请求生效） */
    public void toggleThinking() {
        boolean next = !Boolean.parseBoolean(manager.config.get("model.thinking", "true"));
        manager.config.set("model.thinking", String.valueOf(next));
        manager.workspaceRegistry.notifyConfigChange("model.thinking", String.valueOf(next));
        SessionHandle h = manager.currentSession;
        if (h != null && h.controller != null)
            h.controller.onSystem("思考模式已" + (next ? "开启" : "关闭") + "（下一轮请求生效）");
    }

    /** §10.1 Shift+Tab：权限模式循环 read-only → workspace-write → full（会话内即时生效） */
    public String cyclePermissionMode() {
        String current = manager.config.permissionMode();
        String next = "read-only".equals(current) ? "workspace-write"
                : "workspace-write".equals(current) ? "full" : "read-only";
        manager.config.set("permission.mode", next);
        manager.workspaceRegistry.notifyConfigChange("permission.mode", next);
        return current + " → " + next;
    }

    public com.minion.core.ui.keybindings.KeyBindingRegistry keyBindings() {
        com.minion.core.ui.keybindings.KeyBindingRegistry k = manager.keyBindings;
        if (k == null) {
            synchronized (manager) {
                if (manager.keyBindings == null)
                    manager.keyBindings = new com.minion.core.ui.keybindings.KeyBindingRegistry()
                            .loadOverrides(manager.jarDir.resolve(".minion").resolve("keybindings.json"));
                k = manager.keyBindings;
            }
        }
        return k;
    }

    /** 路线图 T17：把文件固定到上下文 / 取消固定（成果列表的右键菜单用）。落盘在会话线程，结果回系统行。 */
    public void pinFile(final SessionHandle h, final String path, final boolean pin) {
        if (!manager.ensureLoaded(h) || h.loop == null) return;
        h.pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    boolean changed = pin ? h.loop.pinFile(path) : h.loop.unpinFile(path);
                    h.controller.onSystem(changed ? (pin ? "已固定到上下文：" : "已取消固定：") + path + "（下一次压缩后"
                            + (pin ? "会优先重读" : "不再重读") + "）" : (pin ? "这个文件已经固定过了：" : "这个文件没有固定过：") + path);
                } catch (IllegalArgumentException invalid) {
                    h.controller.onSystem((pin ? "固定失败：" : "取消固定失败：") + invalid.getMessage());
                }
                notifyContextPrunablesChanged(h);
            }
        });
    }

    /** 路线图 T17：折叠一条历史工具输出（只在回合结束后）。成功后重放历史，时间轴那一行随即显示存根。 */
    public void pruneToolOutput(final SessionHandle h, final String callId) {
        if (!manager.ensureLoaded(h) || h.loop == null) return;
        if (h.running) { h.controller.onSystem("任务运行中不能折叠工具输出，等本轮结束再操作"); return; }
        h.pool.execute(new Runnable() {
            @Override public void run() {
                com.minion.core.tools.ToolResult result = h.loop.pruneToolOutput(callId);
                h.controller.onSystem(result.output);
                if (result.ok) {
                    h.controller.replayHistory(h.session.messages);
                    notifyContextPrunablesChanged(h);
                }
            }
        });
    }

    void notifyContextPrunablesChanged(SessionHandle h) {
        for (SessionManager.Listener l : manager.listenersForCollaborator()) l.onContextItemsChanged(h);
    }

    /** 最大的几条工具输出与已固定的文件（上下文浮层、时间轴右键菜单据此显示可折叠项）。 */
    public java.util.List<Object[]> largestToolOutputs(SessionHandle h, int limit) {
        return h == null || h.loop == null ? java.util.Collections.<Object[]>emptyList() : h.loop.largestToolOutputs(limit);
    }

    /** 斜杠命令本地分发：命中 → 聊天区回显命令 + 系统行结果（不入 LLM 历史）；未命中 → 按普通消息发送 */
    public void dispatchCommand(SessionHandle h, String text) {
        if (!manager.ensureLoaded(h)) return;
        // §10.1 前缀模式：! = Bash 直执（不经过模型；输出经 taskControl 入上下文）；
        // & = 后台执行（立即返回任务 id，输出见 /tasks 任务面板）
        String trimmedPrefix = text == null ? "" : text.trim();
        if (trimmedPrefix.length() > 1 && trimmedPrefix.startsWith("!")) {
            h.controller.onUserMessage(text);
            // 放后台线程：确认卡要靠界面线程弹出，在界面线程上同步等确认会永久卡死（!git push、含 $() 的命令）；
            // 命令本身也可能跑很久（Bash 默认超时 120 秒），同步执行期间整个界面没有响应
            final SessionHandle target = h;
            final String command = trimmedPrefix.substring(1);
            if (!background(() -> target.controller.onSystem(bashDirect(target, command))))
                h.controller.onSystem("已拒绝：Minion 正在关闭");
            return;
        }
        if (trimmedPrefix.length() > 1 && trimmedPrefix.startsWith("&")) {
            h.controller.onUserMessage(text);
            h.controller.onSystem(backgroundDirect(h, trimmedPrefix.substring(1)));
            return;
        }
        String sessionResult = dispatchSessionCommand(h, text);
        if (sessionResult != null) {
            h.controller.onUserMessage(text);
            h.controller.onSystem(sessionResult);
            return;
        }
        String result = manager.dispatcher.dispatch(h, text);
        if (result == null) { sendUserInput(h, text, null); return; }
        // /new 会切到新打开的对话：回显与结果写到用户此刻看着的那个对话里（旧对话的事件列表已停用，写进去也看不到）
        SessionHandle view = manager.currentSession != null && manager.currentSession != h ? manager.currentSession : h;
        view.controller.onUserMessage(text); // 仅展示回显，不注入 LLM 历史
        view.controller.onSystem(result);
    }

    /** §10.1 ! 前缀：Bash 直执（过 ConfirmGate 权限门；结果入上下文，不入模型往返） */
    String bashDirect(SessionHandle h, String command) {
        try {
            SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(h.workspaceName);
            if (ctx == null) return "无工作空间上下文";
            com.minion.core.tools.BashTool bash =
                    new com.minion.core.tools.BashTool(ctx.workspace, null, manager.config);
            com.google.gson.JsonObject args = new com.google.gson.JsonObject();
            args.addProperty("command", command);
            if (!ctx.gateFor(h.id).check(bash, args)) return "已拒绝（权限确认未通过）";
            com.minion.core.tools.ToolResult r = bash.execute(args);
            String output = (r.output == null ? "" : r.output);
            String summary = "[! 直接执行] " + command + "\n" + (output.isEmpty() ? "（无输出）" : output);
            h.session.messages.add(com.minion.core.llm.Message.taskControl(summary));
            manager.sessionLoader.persist(h);
            return output.isEmpty() ? "（无输出，exit " + (r.ok ? 0 : "非零") + "）" : output;
        } catch (Exception e) {
            return "执行失败: " + e.getMessage();
        }
    }

    /** §10.1 & 前缀：后台执行（ProcessTool 唯一真源；实时输出与停止见 /tasks） */
    String backgroundDirect(SessionHandle h, String command) {
        try {
            com.minion.core.tools.dev.ProcessTool process = manager.processBySession.get(h.id);
            if (process == null) return "会话后台任务机制未初始化";
            com.google.gson.JsonObject args = new com.google.gson.JsonObject();
            args.addProperty("action", "start");
            args.addProperty("command", command);
            com.minion.core.tools.ToolResult r = process.execute(args);
            return r.ok ? "已转后台: " + (r.output == null ? command : r.output)
                    : "后台启动失败: " + r.output;
        } catch (Exception e) {
            return "后台启动失败: " + e.getMessage();
        }
    }

    /** 会话目录需要访问 manager/store，因此在通用 CommandDispatcher 之前本地处理。 */
    String dispatchSessionCommand(SessionHandle h, String input) {
        if (input == null) return null;
        String trimmed = input.trim();
        if("/vim".equalsIgnoreCase(trimmed)) {   // §10.1 Vim 模式开关（默认关；不干扰普通输入）
            manager.vimEnabled = !manager.vimEnabled;
            manager.vim = manager.vimEnabled ? com.minion.core.ui.vim.VimMachine.create() : null;
            return "Vim 模式已" + (manager.vimEnabled ? "开启（NORMAL；i 插入、Esc 返回；键位见 core/ui/vim）" : "关闭");
        }
        if("/keybindings".equalsIgnoreCase(trimmed) || "/键位".equalsIgnoreCase(trimmed))
            return keyBindings().describe();   // §10.1 快捷键注册表（keybindings.json 可覆盖）
        if("/verbose".equalsIgnoreCase(trimmed) || "/转录".equalsIgnoreCase(trimmed))
            return manager.workspaceRegistry.transcriptOf(h);           // §10.10 转录模式：全量消息含完整工具输入输出
        if("/budget".equalsIgnoreCase(trimmed)) return h.loop.contextBudget();
        if("/agents".equalsIgnoreCase(trimmed)) return h.session.taskState.render(null);
        if(trimmed.toLowerCase(java.util.Locale.ROOT).startsWith("/agent ")) {
            String[] control=trimmed.split("\\s+",3);
            return control.length<3?"用法: /agent stop|resume|retry <完整子AgentID>":manager.controlSubAgent(h,control[2],control[1]);
        }
        if (!(trimmed.equalsIgnoreCase("/sessions") || trimmed.toLowerCase().startsWith("/sessions ")
                || trimmed.equalsIgnoreCase("/session") || trimmed.toLowerCase().startsWith("/session "))) return null;
        String[] parts = trimmed.split("\\s+", 3);
        if ("/sessions".equalsIgnoreCase(parts[0])) {
            String query = parts.length > 1 ? trimmed.substring(trimmed.indexOf(' ') + 1).trim() : "";
            boolean archivedOnly = "archived".equalsIgnoreCase(query), all = "all".equalsIgnoreCase(query);
            SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(h.workspaceName); if (ctx == null) return "工作空间不存在";
            StringBuilder out = new StringBuilder("会话目录："); int count=0;
            for (SessionHandle item : ctx.sessions) {
                String hay=(item.title==null?"":item.title)+" "+item.preview()+" "+item.id;
                if(archivedOnly&&!item.session.archived)continue;
                if(!all&&!archivedOnly&&!query.isEmpty()&&!hay.toLowerCase().contains(query.toLowerCase()))continue;
                if(!all&&!archivedOnly&&query.isEmpty()&&item.session.archived)continue;
                out.append('\n').append(item.session.pinned?"[置顶] ":"").append(item.session.archived?"[归档] ":"")
                        .append(item.id).append("  ").append(item.title==null?"(新会话)":item.title).append(" — ").append(item.preview());count++;
            }
            return count==0?"未找到会话":out.append("\n共 ").append(count).append(" 个").toString();
        }
        if(parts.length<2)return "用法: /session pin|unpin|archive|unarchive|fork|export [路径]|import <路径>";
        String action=parts[1].toLowerCase();
        if("pin".equals(action)||"unpin".equals(action)){manager.setPinned(h,"pin".equals(action));return h.session.pinned?"会话已置顶":"已取消置顶";}
        if("archive".equals(action)||"unarchive".equals(action)){h.session.archived="archive".equals(action);manager.sessionLoader.persist(h);manager.notifyTitleChanged(h);return h.session.archived?"会话已归档（/sessions archived 查看）":"会话已恢复";}
        if("fork".equals(action))return manager.sessionLoader.forkSession(h);
        if("export".equals(action))return manager.sessionLoader.exportSession(h,parts.length>2?parts[2]:"");
        if("import".equals(action))return manager.sessionLoader.importSession(parts.length>2?parts[2]:"");
        return "未知会话操作: "+action;
    }

    /** 关闭：终止所有运行中会话（窗口关闭时调用）。
     *  interrupt 后必须等工具池清理完（awaitToolsTerminated）：Bash 工具中断时
     *  killTree 清杀子进程需要时间，工具池是 daemon 线程，JVM 退出不等它——
     *  不等就退出会让 killTree 没跑完，bash 子进程变孤儿继续占 CPU（关窗残留实测根因）。
     *  工具任务中断后最多 killTree(5s)+join(5s) 结束，等 8s 足够；杀不掉的极端情况限时返回。 */
    /** §12.3 本地 IDE 桥接命令（/ide [status|start|stop|selection|diagnostics|open <file> [line]]） */
    public String ideCommand(SessionHandle h, String[] parts) {
        SessionManager.WorkspaceCtx curCtx = manager.ctxByName.get(manager.currentWorkspaceName);
        String workDir = (h != null && h.session != null && h.session.workDir != null && !h.session.workDir.isEmpty())
                ? h.session.workDir
                : (curCtx != null ? curCtx.workspace.workDir() : manager.jarDir.toString());
        Path wsPath = Paths.get(workDir);
        String wsKey = ideBridgeKey(wsPath);
        String sub = parts.length >= 2 ? parts[1].toLowerCase(java.util.Locale.ROOT) : "status";

        if ("stop".equals(sub) || "disconnect".equals(sub) || "关闭".equals(sub)) {
            com.minion.core.bridge.IdeBridge existing = manager.ideBridgesForCollaborator().remove(wsKey);
            if (existing == null) return "当前工作区未启动本地 IDE 桥接。";
            existing.close();
            return "已关闭当前工作区的本地 IDE 桥接（锁文件已清理）。";
        }
        if ("start".equals(sub) || "connect".equals(sub) || "启动".equals(sub)) {
            try {
                com.minion.core.bridge.IdeBridge bridge = ensureIdeBridge(wsPath, wsKey);
                return bridge.statusText();
            } catch (Exception e) {
                return "启动本地 IDE 桥接失败: " + e.getMessage();
            }
        }
        if ("status".equals(sub) || "状态".equals(sub)) {
            com.minion.core.bridge.IdeBridge existing = manager.ideBridgesForCollaborator().get(wsKey);
            if (existing == null && manager.config.ideBridgeEnabled()) {
                try { existing = ensureIdeBridge(wsPath, wsKey); }
                catch (Exception e) { return "启动本地 IDE 桥接失败: " + e.getMessage(); }
            }
            if (existing == null) {
                return "本地 IDE 桥接未启动（ide.bridge.enabled=" + manager.config.ideBridgeEnabled() + "）。\n"
                        + "  - 输入 /ide start 立即启动回环监听（127.0.0.1）\n"
                        + "  - 或在配置中设置 ide.bridge.enabled=true 后自动监听\n"
                        + "  - 离线 VS Code 1.70+ 插件源码位于 tools/vscode-minion-bridge/";
            }
            return existing.statusText();
        }
        com.minion.core.bridge.IdeBridge bridge = manager.ideBridgesForCollaborator().get(wsKey);
        if (bridge == null || !bridge.isConnected()) {
            return "IDE 尚未连接，请先执行 /ide start 并在 VS Code 中连接 Minion IDE Bridge。";
        }
        try {
            if ("selection".equals(sub) || "选区".equals(sub)) {
                com.minion.core.bridge.IdeBridge.Selection sel = bridge.getSelection();
                if (sel.isEmpty()) return "IDE 当前无选区。";
                return "IDE 选区：" + sel.file + " (" + sel.startLine + ":" + sel.startColumn
                        + " - " + sel.endLine + ":" + sel.endColumn + ")\n" + sel.text;
            }
            if ("diagnostics".equals(sub) || "诊断".equals(sub)) {
                Path target = parts.length >= 3 ? Paths.get(parts[2]) : null;
                List<com.minion.core.bridge.IdeBridge.DiagnosticItem> items = bridge.getDiagnostics(target);
                if (items.isEmpty()) return "IDE 当前无诊断信息。";
                StringBuilder sb = new StringBuilder("IDE 诊断（共 " + items.size() + " 条）：");
                int limit = Math.min(items.size(), 30);
                for (int i = 0; i < limit; i++) {
                    com.minion.core.bridge.IdeBridge.DiagnosticItem d = items.get(i);
                    sb.append("\n  [").append(d.severity).append("] ").append(d.file)
                            .append(':').append(d.line).append(':').append(d.column)
                            .append(" — ").append(d.message);
                }
                if (items.size() > limit) sb.append("\n  … 其余 ").append(items.size() - limit).append(" 条已省略");
                return sb.toString();
            }
            if ("open".equals(sub) || "打开".equals(sub)) {
                if (parts.length < 3) return "用法：/ide open <工作区内文件路径> [行号]";
                int line = 1;
                if (parts.length >= 4) {
                    try { line = Math.max(1, Integer.parseInt(parts[3])); } catch (NumberFormatException ignored) { }
                }
                bridge.openFile(Paths.get(parts[2]), line, 1);
                return "已在 IDE 打开文件：" + parts[2] + "（第 " + line + " 行）";
            }
            return "用法：/ide [status | start | stop | selection | diagnostics [file] | open <file> [line]]";
        } catch (Exception e) {
            return "IDE 桥接操作失败: " + e.getMessage();
        }
    }

    /** ide.bridge.enabled=true 时打开工作区即自动监听（以前要手动 /ide start，状态灯永远是灰的）；默认关，零行为变化。 */
    public void autoStartIdeBridge() {
        if (!manager.config.ideBridgeEnabled()) return;
        try {
            Path dir = manager.workspaceRegistry.currentWorkspacePath();
            if (dir != null) ensureIdeBridge(dir, ideBridgeKey(dir));
        } catch (Exception unavailable) {
            DiagnosticLog.warn("ide", "IDE 桥接自动启动失败（可 /ide start 重试）: " + unavailable.getMessage());
        }
    }

    com.minion.core.bridge.IdeBridge currentIdeBridge() {
        Path dir = manager.workspaceRegistry.currentWorkspacePath();
        return dir == null ? null : manager.ideBridgesForCollaborator().get(ideBridgeKey(dir));
    }

    com.minion.core.bridge.IdeBridge ensureIdeBridge(Path wsPath, String wsKey) throws IOException {
        com.minion.core.bridge.IdeBridge existing = manager.ideBridgesForCollaborator().get(wsKey);
        if (existing != null && existing.isRunning()) return existing;
        // 与 MCP 闸门、插件批准共用同一个信任库实例（同一份 trust.json 各持一份内存副本时会互相覆盖批准）
        com.minion.core.security.ProjectTrustStore trustStore = manager.config.trustStoreEnabled()
                ? com.minion.core.security.ProjectTrustStore.shared(manager.jarDir) : null;
        com.minion.core.bridge.IdeBridge.PluginTrustApprover approver = trustStore == null ? null
                : (spec, check) -> manager.confirmUiForCollaborator().ask("本地 IDE 插件信任确认（§10.9 / §12.3）\n插件: " + spec.preview()
                        + "\n原因: " + check.reason
                        + "\n指纹: " + check.actual
                        + "\n\n批准后此指纹持久生效，插件升级或改动后须重新批准。是否允许连接？")
                        == ConfirmUi.Decision.APPROVE;
        com.minion.core.bridge.IdeBridge created = new com.minion.core.bridge.IdeBridge(
                wsPath, com.minion.core.bridge.IdeBridge.defaultLockDir(), trustStore, approver).start();
        created.addListener(manager.ideEvents);   // 路线图 T22：连接状态与选区推送给界面监听者
        com.minion.core.bridge.IdeBridge raced = manager.ideBridgesForCollaborator().putIfAbsent(wsKey, created);
        if (raced != null && raced.isRunning()) {
            created.close();
            return raced;
        }
        manager.ideBridgesForCollaborator().put(wsKey, created);
        return created;
    }

    public boolean ideBridgeEnabled() { return manager.config.ideBridgeEnabled(); }

    /** 桥接表键：工作区目录 realpath（取不到时退回归一化绝对路径） */
    static String ideBridgeKey(Path wsPath) {
        try { return wsPath.toRealPath().toString(); }
        catch (Exception e) { return wsPath.toAbsolutePath().normalize().toString(); }
    }

    public String ideClientName() {
        com.minion.core.bridge.IdeBridge bridge = currentIdeBridge();
        return bridge != null && bridge.isConnected() && bridge.connectedClient() != null ? bridge.connectedClient().ideName : "";
    }

    /** 当前工作区的 IDE 桥接是否已连上 VS Code（路线图 T22，顶栏状态灯用）。 */
    public boolean ideConnected() {
        com.minion.core.bridge.IdeBridge bridge = currentIdeBridge();
        return bridge != null && bridge.isConnected();
    }

    /** 在 VS Code 里打开工作区内的文件并定位到某一行（路线图 T22：点对话里的“路径:行号”）。 */
    public void ideOpenFile(final SessionHandle h, final Path file, final int line) {
        final com.minion.core.bridge.IdeBridge bridge = currentIdeBridge();
        if (h == null || bridge == null || !bridge.isConnected() || file == null) return;
        h.pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    bridge.openFile(file, Math.max(1, line), 1);
                    h.controller.onSystem("已在 VS Code 打开 " + file.getFileName() + " 第 " + Math.max(1, line) + " 行");
                } catch (Exception failed) {
                    h.controller.onSystem("VS Code 打开失败（" + failed.getMessage() + "），可点“打开文件”用系统默认程序打开");
                }
            }
        });
    }

    /** 取 IDE 当前选区（最多等 5 秒，放会话线程；拿不到时回调 null）。 */
    public void ideSelection(final SessionHandle h, final java.util.function.Consumer<com.minion.core.bridge.IdeBridge.Selection> done) {
        final com.minion.core.bridge.IdeBridge bridge = currentIdeBridge();
        if (h == null || bridge == null || !bridge.isConnected()) { done.accept(null); return; }
        h.pool.execute(new Runnable() {
            @Override public void run() {
                try { done.accept(bridge.getSelection()); }
                catch (Exception unavailable) { done.accept(null); }
            }
        });
    }

    public void askSideQuestion(SessionHandle h,String question,String model,java.util.function.Consumer<SessionManager.SideQuestion> done) {
        if(h==null||h.deleted||question==null||question.trim().isEmpty()) throw new IllegalArgumentException("请输入旁支问题");
        if(!manager.ensureLoaded(h)) throw new IllegalStateException("会话加载失败");
        if(question.length()>12000) throw new IllegalArgumentException("旁支问题限12000字符");
        String state=h.session.taskState.render(null);
        final String background=state.length()>6000?state.substring(0,6000):state;
        manager.branches.submit(() -> {
            SessionManager.SideQuestion q=new SessionManager.SideQuestion(); q.question=question; q.model=model==null?manager.modelForSession(h).displayName:model; q.time=System.currentTimeMillis();
            try {
                q.answer=h.loop.askSideQuestion(question,model,background);
                Path file=Paths.get(h.session.workDir,".minion","side-questions",h.id,q.time+"-"+java.util.UUID.randomUUID()+".json");
                Files.createDirectories(file.getParent()); q.record=file.toAbsolutePath().toString();
                Files.write(file,new Gson().toJson(q).getBytes(StandardCharsets.UTF_8));
            } catch(Exception e) { q.answer="旁支提问失败: "+e.getMessage(); }
            done.accept(q);
        });
    }

    public List<SessionManager.SideQuestion> sideQuestionHistory(SessionHandle h) {
        List<SessionManager.SideQuestion> result=new ArrayList<SessionManager.SideQuestion>();
        Path dir=Paths.get(h.session.workDir,".minion","side-questions",h.id);
        if(!Files.isDirectory(dir)) return result;
        try(Stream<Path> paths=Files.list(dir)) {
            paths.filter(p -> p.getFileName().toString().endsWith(".json")).sorted(Comparator.reverseOrder()).limit(50).forEach(p -> {
                try { if(Files.size(p)<2*1024*1024) result.add(new Gson().fromJson(new String(Files.readAllBytes(p),StandardCharsets.UTF_8),SessionManager.SideQuestion.class)); } catch(Exception ignored) { }
            });
        } catch(IOException ignored) { }
        return result;
    }

    public boolean cancelQueued(SessionHandle h,int index) {
        if(!manager.ensureLoaded(h)) return false;
        if(h==null||!h.removeQueued(index)) return false;
        manager.persistQueue(h); return true;
    }

    public void cancelQueuedTask(SessionHandle h,SessionHandle.QueuedMessage expected) {
        if(!manager.ensureLoaded(h)) throw new IllegalArgumentException("会话加载失败");
        synchronized(h) {
            if(h.removeQueued(expected.id,expected.revision)){manager.persistQueue(h);return;}
        }
        throw new IllegalArgumentException("队列已变化，任务可能已开始；未取消其他任务");
    }

    public void editQueuedTask(SessionHandle h,SessionHandle.QueuedMessage expected,String text) {
        if(h==null||h.deleted)throw new IllegalArgumentException("会话已删除");
        if(!manager.ensureLoaded(h)) throw new IllegalArgumentException("会话加载失败");
        synchronized(h){
            if(!h.editQueued(expected.id,expected.revision,text))throw new IllegalArgumentException("队列条目已开始、被取消或被修改；未覆盖当前任务，请刷新后检查");
            SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(h.workspaceName);
            try {if(ctx==null)throw new java.io.IOException("工作空间不存在");ctx.store.saveQueue(h.session);}
            catch(Exception e){h.rollbackQueuedEdit(expected.id,expected.revision+1,expected.text);throw new IllegalStateException("队列保存失败，已撤回文字修改: "+e.getMessage(),e);}
            for(SessionManager.Listener l:manager.listenersForCollaborator())l.onSessionQueueChanged(h);
        }
    }

    public boolean background(Runnable work) {
        try { manager.branches.submit(work); return true; }
        catch (java.util.concurrent.RejectedExecutionException closed) { return false; }
    }

    public void saveSettings(SessionHandle h) { if(manager.ensureLoaded(h)&&!h.running) manager.sessionLoader.persist(h); }

    public com.minion.core.ui.vim.VimMachine vim() { return manager.vim; }

    public boolean vimEnabled() { return manager.vimEnabled; }

}
