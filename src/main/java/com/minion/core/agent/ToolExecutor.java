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
 * 工具执行与产物登记（W17 从 AgentLoop 拆出）：参数清洗与校验、工具批次调度与单次执行（含确认门、钩子、账本）、
 * 生成物登记、控制通知、SDK 直调工具、技能快照开关。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 AgentLoop 里，经 agentLoop 读写；AgentLoop 上留一行转调。
 */
final class ToolExecutor {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final AgentLoop agentLoop;

    ToolExecutor(AgentLoop agentLoop) { this.agentLoop = agentLoop; }

    public void setCanUseToolCallback(AgentLoop.CanUseToolCallback callback) {
        agentLoop.canUseToolCallback = callback;
    }

    JsonObject hookMetadata(){
        JsonObject out=new JsonObject();AgentLoop.ToolOwner owner=agentLoop.toolOwners.get();
        out.addProperty("sessionId",owner==null?agentLoop.session.id:owner.sessionId);
        out.addProperty("taskId",owner==null?agentLoop.session.taskState.id:owner.taskId);
        out.addProperty("revision",owner==null?agentLoop.session.taskState.revision():owner.revision);
        return out;
    }

    public void setToolProfileSupplier(java.util.function.Supplier<com.minion.core.llm.ModelCapabilityProfile> supplier) {
        agentLoop.toolProfileSupplier=supplier;agentLoop.toolSchedulingPolicy=ToolSchedulingPolicy.conservative();agentLoop.toolPolicyFingerprint=null;agentLoop.batchProtocolRejected=false;
    }

    com.minion.core.llm.ModelCapabilityProfile currentToolProfile() {
        try { return agentLoop.toolProfileSupplier==null?null:agentLoop.toolProfileSupplier.get(); }
        catch(RuntimeException unavailable){return null;}
    }

    /** 运行非工具类 Hook 事件；blocked 时返回原因（调用方决定是否中止），异常不外抛 */
    String runCcHook(String event, com.google.gson.JsonObject payload) {
        try {
            com.minion.core.hooks.HookSystem hs = agentLoop.ccHookSystem;
            if (hs == null || !hs.enabled() || !hs.matches(event, "")) return null;
            com.minion.core.hooks.HookSystem.Outcome o = hs.run(event, "", payload);
            return o.blocked ? (o.reason == null ? "Hook 阻断" : o.reason) : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Hook 被中断";
        } catch (Exception failed) {
            DiagnosticLog.warn("hooks", event + " 执行失败（忽略）: " + failed.getMessage());
            return null;
        }
    }

    /**
     * §4.7 二期通知类事件（切片 37a）：fire-and-forget——PermissionDenied/StopFailure/
     * TaskCreated/TaskCompleted/WorktreeCreate/WorktreeRemove/ConfigChange/TeammateIdle。
     * 通知不改变主流程（blocked 忽略——这些事件没有阻断语义位）；超时/失败按 §4.7 ask/deny
     * 由 HookSystem 内部处理（对通知类等效忽略）。
     */
    void notifyHook(String event, com.google.gson.JsonObject payload) {
        runCcHook(event, payload);
    }

    /** §4.7 二期 PermissionDenied 统一载荷 */
    void notifyPermissionDenied(String toolName, String reason) {
        com.google.gson.JsonObject p = new com.google.gson.JsonObject();
        p.addProperty("tool", toolName);
        p.addProperty("reason", reason == null ? "" : reason);
        notifyHook(com.minion.core.hooks.HookSystem.PERMISSION_DENIED, p);
    }

    /** 取工具参数里的 action（解析失败返回空串） */
    static String toolAction(ToolCall call) {
        if (call == null || call.arguments == null) return "";
        try {
            JsonObject args = JsonParser.parseString(call.arguments).getAsJsonObject();
            return args.has("action") && args.get("action").isJsonPrimitive()
                    ? args.get("action").getAsString().trim() : "";
        } catch (RuntimeException malformed) { return ""; }
    }

    /** 后台线程（Monitor、技能路径激活、后台子 Agent）投递控制消息的唯一入口：只入队，不碰 session.messages */
    public void queueControlNotice(Message notice) {
        if (notice != null) agentLoop.pendingControlNotices.add(notice);
    }

    /** 只在轮次安全点、由会话线程调用。内存队列改成「先写入会话、再出队」，所以同一时刻只允许一个排空者；
     *  另一个线程正在排空时直接返回，剩下的由下一个安全点处理。 */
    void drainControlNotices() {
        if(!agentLoop.noticeDraining.compareAndSet(false,true))return;
        try{drainControlNoticesNow();}
        finally{agentLoop.noticeDraining.set(false);}
    }

    private void drainControlNoticesNow() {
        ParentNotificationStore store=agentLoop.childNotifications;
        if(store!=null)try{
            String taskId=agentLoop.session.taskState.id;long revision=agentLoop.session.taskState.revision();
            store.flush();   // 上一次 promoted / discarded 没写上盘：先补写，别让台账一直落后于对话
            store.discardStale(taskId,revision,"superseded_or_session_changed");
            List<ParentNotificationStore.Notice> pending=store.pending(taskId,revision);
            if(!pending.isEmpty()){
                int maxBatch="immediate".equalsIgnoreCase(agentLoop.childNoticeMode())?1:16;
                List<ParentNotificationStore.Notice> batch=new ArrayList<ParentNotificationStore.Notice>();
                StringBuilder text=new StringBuilder();
                for(ParentNotificationStore.Notice notice:pending){
                    if(batch.size()>=maxBatch)break;
                    if(text.length()>0)text.append("\n\n");
                    text.append(notice.text);batch.add(notice);
                }
                Message message=Message.taskControl(text.toString());
                // 逐条身份随消息写前日志：promoted 标记写不上盘时，重启后按它对账，不重复注入
                List<String> notificationIds=new ArrayList<String>(batch.size());
                for(ParentNotificationStore.Notice notice:batch)notificationIds.add(notice.id);
                message.noticeIds=java.util.Collections.unmodifiableList(notificationIds);
                try{
                    if(agentLoop.store!=null)agentLoop.store.appendMessage(agentLoop.session,message);
                    agentLoop.appendLive(message);
                }catch(Exception failed){
                    // 写前日志没成功：通知不在对话里，台账里仍是 admitted，下一个安全点重试
                    agentLoop.ui.onWarning("子Agent通知暂未注入，待处理记录仍保留: "+failed.getMessage());
                    return;
                }
                // 通知已经在对话里。台账写不上也不回退成 admitted（那会在下一个安全点再注入一遍）：内存里已是 promoted，待重写
                try{store.promoted(batch,message.eventId);}
                catch(Exception failed){agentLoop.ui.onWarning("子Agent通知已进入对话，但通知台账没能标记（"+failed.getMessage()+"）；不会重复注入");}
                com.minion.core.diagnostics.DiagnosticLog.info("child-notice","event=batch count="+batch.size()
                        +" message="+(message.eventId==null?"-":message.eventId.substring(0,8))
                        +" task="+(taskId==null||taskId.length()<8?String.valueOf(taskId):taskId.substring(0,8))+" revision="+revision);
            }
            String problem=store.unreportedWriteProblem();
            if(problem!=null)agentLoop.ui.onWarning("子Agent通知台账写不上（"+problem+"）：已进入对话的通知不会重复注入，"
                    +"状态暂存在内存里，能写盘后补记");
        }catch(Exception failed){agentLoop.ui.onWarning("子Agent通知暂未注入，待处理记录仍保留: "+failed.getMessage());}
        // 内存通道（技能路径激活、台账不可用时的兜底）：逐条提交。写盘失败会从 appendLive 抛出——
        // 这一条和排在它后面的都还在队列里，下一个安全点重试；不能先全部取走再逐条写（中途失败就丢了）
        for(Message notice:agentLoop.pendingControlNotices){
            agentLoop.appendLive(notice);
            agentLoop.pendingControlNotices.remove(notice);
        }
    }

    /** SDK tools/call entry point: exactly the same hooks, permission policy and execution guard as model calls. */
    public ToolResult executeSdkTool(String name, JsonObject arguments) {
        if (name == null || name.trim().isEmpty()) return ToolResult.errorWithoutSideEffects("缺少工具名称");
        ToolCall call = new ToolCall();
        call.id = "sdk-" + java.util.UUID.randomUUID().toString();
        call.name = name.trim();
        call.arguments = arguments == null ? "{}" : arguments.toString();
        try {
            return runOneTool(call, new AgentLoop.ToolOwner(agentLoop));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.errorWithoutSideEffects("工具调用已中断");
        } catch (Exception e) {
            return ToolResult.error("工具调用失败: " + e.getMessage());
        }
    }

    /** 清洗旧版本落盘的非法 tool arguments；否则服务端校验历史时会让会话永久 400。 */
    int scrubInvalidToolArguments() {
        List<String> invalidIds = new ArrayList<String>();
        for (int i = agentLoop.session.messages.size() - 1; i >= 0; i--) {
            Message m = agentLoop.session.messages.get(i);
            if (m.role != Message.Role.ASSISTANT || m.toolCalls == null) continue;
            List<ToolCall> valid = new ArrayList<ToolCall>();
            for (ToolCall tc : m.toolCalls) {
                if (normalizeAndValidateToolArguments(tc)) valid.add(tc);
                else if (tc != null && tc.id != null) invalidIds.add(tc.id);
            }
            m.toolCalls = valid.isEmpty() ? null : valid;
            if (!StreamRecoveryPolicy.hasVisibleText(m.content) && (m.toolCalls == null || m.toolCalls.isEmpty())) {
                agentLoop.session.messages.remove(i);
            }
        }
        for (int i = agentLoop.session.messages.size() - 1; i >= 0; i--) {
            Message m = agentLoop.session.messages.get(i);
            if (m.role == Message.Role.TOOL && invalidIds.contains(m.toolCallId)) agentLoop.session.messages.remove(i);
        }
        return invalidIds.size();
    }

    static boolean normalizeAndValidateToolArguments(ToolCall tc) {
        if (tc == null) return false;
        if (tc.arguments == null || tc.arguments.trim().isEmpty()) {
            tc.arguments = "{}";
            return true;
        }
        try {
            return new JsonParser().parse(tc.arguments).isJsonObject();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 原地保留合法调用，返回被丢弃的损坏调用数；一个坏调用不再连带丢弃同批合法调用。 */
    static int removeInvalidToolCalls(List<ToolCall> calls) {
        if (calls == null) return 0;
        int removed = 0;
        for (int i = calls.size() - 1; i >= 0; i--) {
            if (!normalizeAndValidateToolArguments(calls.get(i))) {
                calls.remove(i);
                removed++;
            }
        }
        return removed;
    }

    static int widestWave(List<List<ToolCall>> waves) {
        int widest = 0;
        for (List<ToolCall> wave : waves) widest = Math.max(widest, wave.size());
        return widest;
    }

    /** 批次观测只做记录：单调用的批次不发；观测自身出错不能影响工具结果回填。 */
    void reportToolBatch(int calls, int widestWave, List<ToolResult> results) {
        if (calls < 2) return;
        boolean allOk = results.size() == calls;
        for (ToolResult result : results) if (result == null || !result.ok) allOk = false;
        try {
            agentLoop.ui.onToolBatch(new ToolBatchObservation(calls, widestWave, allOk, agentLoop.toolSchedulingPolicy.maxParallelReads));
        } catch (RuntimeException ignored) { }
    }

    /** Compatibility seam for existing isolated host tests; live batches capture ownership at dispatch. */
    ToolResult runOneTool(ToolCall call) throws Exception { return runOneTool(call,new AgentLoop.ToolOwner(agentLoop)); }

    ToolResult runOneTool(ToolCall call,AgentLoop.ToolOwner owner) throws Exception {
        AgentRunBudget budget=agentLoop.runBudget;
        // 主 Agent 自己的工具在等用户 = 它在等。团队成员的循环不重置根预算：它的工具在等用户按子 Agent 算——
        // 主 Agent 还在干活的那段时间墙钟照常走（AgentRunBudget.childWait，2026-12-10 审计 P1 #26）
        boolean rootLoop=agentLoop.resetRunBudgetOnRootTurn;
        return ConfirmGate.withUserWaitListener(started->{if(rootLoop)budget.userWait(started);else budget.childWait(started);},
                ()->runOneToolInScope(call,owner));
    }

    ToolResult runOneToolInScope(ToolCall call,AgentLoop.ToolOwner owner) throws Exception {
        if(!owner.current(agentLoop)||Thread.currentThread().isInterrupted())return ToolResult.errorWithoutSideEffects("任务已取消或修订改变，本工具未执行");
        agentLoop.toolOwners.set(owner);
        long started = System.nanoTime();
        try {
            Tool tool = agentLoop.registry.get(call.name);
            if(tool instanceof com.minion.core.tools.dev.ProcessTool && tool!=agentLoop.boundProcessTool) {
                ((com.minion.core.tools.dev.ProcessTool)tool).bind(agentLoop.runtimeJobs(),()->agentLoop.session.taskState.id,()->agentLoop.session.taskState.revision(),
                        (job,waiting)->{agentLoop.session.taskState.runtimePhase=waiting?"waiting_external":null;agentLoop.ui.onExternalWaitChanged(waiting,job.jobId);});
                agentLoop.boundProcessTool=(com.minion.core.tools.dev.ProcessTool)tool;
            }
            if(tool instanceof com.minion.core.tools.TaskStopTool) {
                ((com.minion.core.tools.TaskStopTool)tool).setSubAgentStopper(spec -> {
                    int nl = spec == null ? -1 : spec.indexOf('\n');
                    String id = nl >= 0 ? spec.substring(0, nl).trim() : (spec == null ? "" : spec.trim());
                    String note = nl >= 0 ? spec.substring(nl + 1).trim() : "TaskStop 主动终止子任务";
                    return agentLoop.childOrchestrationFacade.tryCancelSubAgent(id, note);
                });
            }
            if(tool instanceof com.minion.core.tools.db.DbTool&&!agentLoop.boundDatabaseTools.contains(tool)) {
                com.minion.core.tools.db.DbTool db=(com.minion.core.tools.db.DbTool)tool;
                db.bind(agentLoop.runtimeJobs(),()->agentLoop.session.taskState.id,()->agentLoop.session.taskState.revision());agentLoop.boundDatabaseTools.add(db);
            }
            if(tool instanceof com.minion.core.tools.browser.BrowserActionTool&&tool!=agentLoop.boundBrowserTool) {
                // W13：浏览器下载登记进运行任务账本；面板上停下载时经它发 Browser.cancelDownload
                agentLoop.boundBrowserTool=(com.minion.core.tools.browser.BrowserActionTool)tool;
                agentLoop.boundBrowserTool.bindBackgroundLedger(agentLoop.backgroundWorkLedger());
                agentLoop.browserDownloadCanceller=agentLoop.boundBrowserTool::requestDownloadCancel;
            }
            if(tool instanceof com.minion.core.tools.browser.BrowserBatchTool)
                // 内网浏览器方案 BR17：批量作业登记进运行任务账本（右侧「运行」面板看进度、一键停止）。绑的是同一个入口，每次绑都一样
                ((com.minion.core.tools.browser.BrowserBatchTool)tool).bindBackgroundLedger(agentLoop.backgroundWorkLedger());
            if (tool == null) {
                ToolResult result = ToolResult.error("工具不存在或已停用: " + call.name);
                DiagnosticLog.tool(call.name, elapsedMs(started), false, result.output);
                return result;
            }
            JsonObject args;
            try {
                args = ToolArguments.parseObject(call.arguments);
            } catch (Exception e) {
                ToolResult result = ToolResult.error("工具参数 JSON 解析失败: " + e.getMessage()
                        + "。请仅返回符合 schema 的 JSON 对象后重试，不要使用 Markdown 代码围栏");
                DiagnosticLog.tool(call.name, elapsedMs(started), false, result.output);
                return result;
            }
            args = com.minion.core.tools.ToolArgumentPreprocess.apply(tool, args,
                    agentLoop.confirmGate == null ? null : agentLoop.confirmGate.config());
            // §2.1 输入校验在权限门禁之前：参数不合声明的调用直接拒绝，不弹确认卡
            ToolResult invalidInput = invalidInput(tool, args);
            if (invalidInput != null) {
                DiagnosticLog.tool(call.name, elapsedMs(started), false, invalidInput.output);
                return invalidInput;
            }
            String externalKey=ExternalOpenPolicy.keyFor(call.name,args);
            boolean externalReserved=false;
            if(externalKey!=null){
                synchronized(agentLoop.externalOpenedThisTurn){
                    if(agentLoop.externalOpenedThisTurn.contains(externalKey)) {
                        ToolResult result=ToolResult.errorWithoutSideEffects(
                                "本轮已打开过该 URL，系统已阻止重复启动浏览器；请直接检查现有页面或使用 Browser 工具继续操作");
                        DiagnosticLog.tool(call.name, elapsedMs(started), false, result.output);
                        return result;
                    }
                    agentLoop.externalOpenedThisTurn.add(externalKey);externalReserved=true;
                }
            }
            // §4.7 PreToolUse：先于权限门禁——deny 阻断；updatedInput 替换 args 后由下方
            // confirmGate 重过完整确认管线；ask 在门禁后显式询问（只收紧不放宽）。
            // 这一段和下面的确认门抽成了方法：流程里的每一步（gateNestedToolCall）走的是同一段代码，内网浏览器方案 BR16
            final JsonObject[] admitted = { args };
            final ToolExecutionGuard.PreToolUseOutcome[] pre = new ToolExecutionGuard.PreToolUseOutcome[1];
            ToolResult preRefused = preToolUseGate(tool, admitted, pre);
            if (preRefused != null) {
                DiagnosticLog.tool(call.name, elapsedMs(started), false, preRefused.output);
                return preRefused;
            }
            args = admitted[0];
            ToolExecutionGuard.PreToolUseOutcome ccPre = pre[0];
            // 路线图 T16 GATE：待澄清期间，有副作用的工具在权限门禁之前返回可操作的错误
            if (agentLoop.intentGate.blocks(call.name, args)) {
                if(externalReserved)synchronized(agentLoop.externalOpenedThisTurn){agentLoop.externalOpenedThisTurn.remove(externalKey);}
                ToolResult result = ToolResult.errorWithoutSideEffects(agentLoop.intentGate.refusal());
                DiagnosticLog.tool(call.name, elapsedMs(started), false, result.output);
                return result;
            }
            ToolResult gateRefused = permissionGate(tool, call.name, call.id, admitted, ccPre, started);
            if (gateRefused != null) {
                if(externalReserved)synchronized(agentLoop.externalOpenedThisTurn){agentLoop.externalOpenedThisTurn.remove(externalKey);}
                return gateRefused;
            }
            args = admitted[0];
            agentLoop.ui.onToolCall(call.id, call.name, args);
            if(!owner.current(agentLoop)) {
                if(externalReserved)synchronized(agentLoop.externalOpenedThisTurn){agentLoop.externalOpenedThisTurn.remove(externalKey);}
                return ToolResult.errorWithoutSideEffects("任务归属已改变，确认后的工具未执行");
            }
            ToolResult result;
            boolean databaseWait=tool instanceof com.minion.core.tools.db.DbTool&&args.has("action")
                    &&args.get("action").isJsonPrimitive()
                    &&java.util.Arrays.asList("query","schema","describe","wait").contains(args.get("action").getAsString());
            long externalStarted=System.nanoTime();
            AgentRunBudget answerWaitBudget="AskUserQuestion".equals(call.name)?agentLoop.runBudget:null;
            if(databaseWait){agentLoop.session.taskState.runtimePhase="waiting_external";agentLoop.ui.onExternalWaitChanged(true,call.id);}
            if(answerWaitBudget!=null)answerWaitBudget.userWait(true);
            String p0LedgerAction = RecoverySupport.beforeToolExecution(agentLoop, tool, call, args, owner); // P0-A
            try {
                if (tool instanceof com.minion.core.tools.BashTool) com.minion.core.tools.BashTool.enterForegroundScope(agentLoop);
                owner.toolCwds.put(call,agentLoop.workspace.cwd());
                // 内网浏览器方案 BR16：是 BrowserAction（流程里的每一步要先过门禁）才把门禁记到这条线程上，跑完就清；别的工具原样执行
                // 内网浏览器方案 BR18：带浏览器授权的计划任务回合里，浏览器工具这一次调用按无人值守对待（危险点击不弹卡、不执行）
                final JsonObject runArgs = args;
                try (com.minion.core.tools.ToolOutput.Scope live =
                             com.minion.core.tools.ToolOutput.bind((chunk, stderr) ->
                                     agentLoop.ui.onToolOutput(call.id, call.name, chunk, stderr))) {
                    result = com.minion.core.tools.browser.BrowserUnattended.around(agentLoop.scheduledBrowser,
                            () -> com.minion.core.tools.browser.BrowserFlowStepGate.around(tool, this::gateNestedToolCall,
                                    () -> agentLoop.executionGuard.execute(tool,runArgs)));
                }
            } catch (Exception e) {
                result = ToolResult.error("工具执行异常: " + e.getClass().getSimpleName() + ": " + e.getMessage()
                        + "。请读取最新状态并调整参数后重试");
            } finally {
                com.minion.core.tools.BashTool.exitForegroundScope();
                if(answerWaitBudget!=null)answerWaitBudget.userWait(false);
                if(databaseWait){
                    agentLoop.phaseTimings.record(com.minion.core.llm.PhaseTimings.Phase.EXTERNAL_WAIT,elapsedMs(externalStarted));
                    if(owner.current(agentLoop)){agentLoop.session.taskState.runtimePhase=null;agentLoop.ui.onExternalWaitChanged(false,call.id);}
                }
            }
            RecoverySupport.afterToolExecution(agentLoop, p0LedgerAction, result); // P0-A：回执观察记账
            // 内网浏览器方案 BR18：没人看着的回合里，浏览器这一次没做成的原因要是「没有人就做不到」的那几类（起不来 / 停下来等人 /
            // 危险点击没人点头），记下来——回合结束时按失败记、通知用户。先记下的留着（最早的那个原因）；别的失败模型自己会想办法
            if(agentLoop.scheduledBrowser&&!result.ok&&com.minion.core.tools.browser.BrowserUnattended.browserTool(tool)){
                String blocked=com.minion.core.tools.browser.BrowserUnattended.blockerOf(result.output);
                if(blocked!=null&&agentLoop.scheduledBrowserBlocker==null)agentLoop.scheduledBrowserBlocker=blocked;
            }
            if(externalReserved&&!result.ok)synchronized(agentLoop.externalOpenedThisTurn){agentLoop.externalOpenedThisTurn.remove(externalKey);}
            agentLoop.intentGate.noteResult(call.name, result.ok);
            DiagnosticLog.tool(call.name, elapsedMs(started), result.ok, result.output);
            if(agentLoop.confirmGate!=null&&agentLoop.confirmGate.config()!=null&&agentLoop.confirmGate.config().diagnosticRingEnabled())com.minion.core.diagnostics.DiagnosticRingBuffer.global().record(call.name,elapsedMs(started),result.ok,result.output,agentLoop.session.id);
            List<FileEvidence> evidenceFiles=new ArrayList<FileEvidence>();
            List<java.nio.file.Path> evidenceTargets=new ArrayList<java.nio.file.Path>();
            if(result.ok) {
                // §4.7 二期通知：WorktreeCreate / WorktreeRemove（成功进出工作树）
                if ("EnterWorktree".equals(call.name) || "ExitWorktree".equals(call.name)) {
                    com.google.gson.JsonObject p = new com.google.gson.JsonObject();
                    p.addProperty("tool", call.name);
                    p.addProperty("input", args.toString());
                    notifyHook("ExitWorktree".equals(call.name)
                            ? com.minion.core.hooks.HookSystem.WORKTREE_REMOVE
                            : com.minion.core.hooks.HookSystem.WORKTREE_CREATE, p);
                }
                List<String> rawTargets=new ArrayList<String>(
                        com.minion.core.tools.TextEditTools.targetPaths(call.name,args));
                if(java.util.Arrays.asList("Read","ArtifactVerification").contains(call.name)
                        &&args.has("path")&&!args.get("path").isJsonNull())
                    rawTargets.add(args.get("path").getAsString());
                if("Artwork".equals(call.name)&&"template".equals(args.has("action")?args.get("action").getAsString():"")
                        &&args.has("path")&&!args.get("path").isJsonNull())
                    rawTargets.add(args.get("path").getAsString());
                if(StopGate.mutationEvidence(call.name,args)
                        &&java.util.Arrays.asList("Excel","Document","Database","Artwork","Chart").contains(call.name)
                        &&args.has("outputPath")&&!args.get("outputPath").isJsonNull())
                    rawTargets.add(args.get("outputPath").getAsString());
                java.util.LinkedHashSet<java.nio.file.Path> uniqueTargets=new java.util.LinkedHashSet<java.nio.file.Path>();
                for(String raw:rawTargets)if(raw!=null&&!raw.trim().isEmpty())try {
                    // 相对路径按文件所在的工作区算（coder 成员 = 它的 worktree），和工具自己的口径一致（2026-12-10 复核）
                    uniqueTargets.add(com.minion.core.tools.PathsGuard.resolve(agentLoop.fileWorkspace().cwd().toString(),raw));
                }catch(Exception ignored){ }
                for(java.nio.file.Path target:uniqueTargets)try {
                    if(agentLoop.evidencePathAllowed(target)&&java.nio.file.Files.exists(target)) {
                        evidenceFiles.add(FileEvidence.capture(target));
                        evidenceTargets.add(target);
                    }
                } catch(Exception ignored) { }
                // §7.1 paths 条件激活：Read/Write/Edit 成功触碰匹配文件 → 条件技能激活（含向上嵌套发现）
                if(agentLoop.skillPathActivation!=null&&agentLoop.skillsExtended
                        &&("Read".equals(call.name)||com.minion.core.tools.TextEditTools.isTextEdit(call.name))) {
                    for(java.nio.file.Path target:evidenceTargets)try {
                        agentLoop.promptAssembler.notifySkillActivation(target);
                    } catch(Exception ignored) { }
                }
            }
            synchronized(agentLoop.session.taskState) {
                if(owner.current(agentLoop)) {
                    if(!"task".equals(call.name)) {
                        if(evidenceFiles.isEmpty()) agentLoop.session.taskState.recordToolEvidence(call.name,result.ok,result.output,null,
                                StopGate.mutationEvidence(call.name,args),agentLoop::evidencePathAllowed);
                        else for(FileEvidence evidence:evidenceFiles)
                            agentLoop.session.taskState.recordToolEvidence(call.name,result.ok,result.output,evidence,
                                    StopGate.mutationEvidence(call.name,args),agentLoop::evidencePathAllowed);
                    }
                    agentLoop.session.taskState.observeToolProgress(call.name,args.toString(),result.ok,result.output,
                            evidenceFiles.isEmpty()?null:evidenceFiles.get(0));
                    agentLoop.schemaRouter.remember(call.name);
                } else {
                    DiagnosticLog.warn("late-tool-result","task="+owner.taskId+" revision="+owner.revision+" generation="+owner.generation+" tool="+call.name+"；仅保留原任务运行记录，不推进当前任务");
                }
            }
            return result;
        } catch (RuntimeException e) {
            // 防御：参数类型非法等 unchecked 异常不得穿透执行线程
            ToolResult result = ToolResult.error("工具执行异常: " + e.getMessage());
            DiagnosticLog.tool(call.name, elapsedMs(started), false, result.output);
            return result;
        } finally { agentLoop.toolOwners.remove();
        }
    }

    /** Only the ordered consumer adopts files, using ownership captured at batch dispatch.
     *  F2：owner 失效但会话未变 → 降级为迟到展示登记（late=true），不再整体丢弃；
     *  证据通道（stopReceipts :3120 的 owner.current 守卫）完全独立、逐字保留。 */
    void adoptToolArtifacts(ToolCall call,ToolResult result,AgentLoop.ToolOwner owner) {
        if(owner.sessionChanged(agentLoop)){
            DiagnosticLog.info("artifact-late-adopt","drop=session-changed tool="+call.name);return;
        }
        java.nio.file.Path cwd=owner.toolCwds.get(call);
        if(cwd==null)return; // A tool that never started cannot have generated a file.
        adoptArtifacts(owner,new GeneratedArtifactCollector(agentLoop::evidencePathAllowed)
                .fromTool(call,result,cwd,owner.taskId,owner.revision));
    }

    /** F4 手动扫描采纳（用户显式点击）：仅展示登记 late=true，不进证据通道；白名单不放宽。 */
    public void adoptScannedArtifact(java.nio.file.Path path) {
        if(path==null)return;
        java.nio.file.Path normalized=path.toAbsolutePath().normalize();
        if(!agentLoop.evidencePathAllowed(normalized)||!java.nio.file.Files.isRegularFile(normalized))return;
        GeneratedArtifact a=new GeneratedArtifact();
        a.path=normalized.toString();a.title=normalized.getFileName().toString();
        a.kind=GeneratedArtifact.DELIVERABLE;a.taskId=agentLoop.session.taskState.id;
        a.revision=agentLoop.session.taskState.revision();a.sourceTool="WorkspaceScan";a.late=true;
        try{a.size=java.nio.file.Files.size(normalized);}catch(java.io.IOException gone){return;}
        a.updatedAt=System.currentTimeMillis();
        adoptArtifacts(new AgentLoop.ToolOwner(agentLoop),java.util.Collections.singletonList(a));
    }

    void adoptArtifacts(AgentLoop.ToolOwner owner,List<GeneratedArtifact> artifacts) {
        if(owner.sessionChanged(agentLoop)){
            DiagnosticLog.info("artifact-late-adopt","drop=session-changed count="+artifacts.size());return;
        }
        boolean stale=!owner.current(agentLoop);
        List<GeneratedArtifact> registered=new ArrayList<GeneratedArtifact>();
        synchronized(agentLoop.session.taskState) {
            synchronized(agentLoop.artifactFence) {
                for(GeneratedArtifact artifact:artifacts) {
                    if(stale)artifact.late=true;
                    GeneratedArtifact receipt=agentLoop.session.registerArtifact(artifact);
                    if(receipt!=null)registered.add(receipt);
                }
            }
        }
        if(registered.isEmpty())return;
        if(stale)DiagnosticLog.info("artifact-late-adopt","adopted="+registered.size()
                +" generation="+owner.generation+" task="+owner.taskId);
        // Persist outside the task monitor (SessionStore has its own lock order), before UI events.
        agentLoop.persistSession();
        synchronized(agentLoop.session.taskState) {
            synchronized(agentLoop.artifactFence) {
                for(GeneratedArtifact receipt:registered) {
                    agentLoop.ui.onArtifactCreated(receipt.path);
                }
            }
        }
        // GUI resolves this unchanged path-only event against Session.artifactsSnapshot().
    }

    /**
     * §4.7 PreToolUse 钩子（模型直接调用和流程里的每一步共用）：deny 阻断；updatedInput 替换参数后重过输入校验。
     * 放行 = null（{@code argsInOut[0]} 可能已被钩子改写；{@code ccPreOut[0]} 是钩子的结论，后面问不问用户要看它）；拦下 = 没有副作用的结果
     */
    private ToolResult preToolUseGate(Tool tool, JsonObject[] argsInOut, ToolExecutionGuard.PreToolUseOutcome[] ccPreOut) throws InterruptedException {
        JsonObject args = argsInOut[0];
        ToolExecutionGuard.PreToolUseOutcome ccPre = agentLoop.executionGuard.runCcPreToolUse(tool, args);
        if (ccPre.blocked) {
            return ToolResult.errorWithoutSideEffects("Hook 阻断（PreToolUse）: " + ccPre.reason);
        }
        if (ccPre.updatedInput != null) {
            args = com.minion.core.tools.ToolArgumentPreprocess.apply(tool, ccPre.updatedInput,
                    agentLoop.confirmGate == null ? null : agentLoop.confirmGate.config());
            // Hook 改写过的参数同样要先过输入校验
            ToolResult rewrittenInvalid = invalidInput(tool, args);
            if (rewrittenInvalid != null) {
                return ToolResult.errorWithoutSideEffects("Hook 改写后的参数未通过校验，本次未执行: " + rewrittenInvalid.output);
            }
        }
        argsInOut[0] = args;
        ccPreOut[0] = ccPre;
        return null;
    }

    /**
     * 确认门（模型直接调用和流程里的每一步共用；顺序、话、诊断日志都和抽出之前一样）：SDK 宿主在场时是权限策略 + can_use_tool（§12.2），
     * 否则是计划任务白名单 + 确认门 + 钩子的 ask。放行 = null（{@code argsInOut[0]} 可能已被钩子 / 宿主改写）；拦下 = 没有副作用的结果
     */
    private ToolResult permissionGate(Tool tool, String callName, String callId, JsonObject[] argsInOut,
                                      ToolExecutionGuard.PreToolUseOutcome ccPre, long started) throws InterruptedException {
        JsonObject args = argsInOut[0];
        AgentLoop.CanUseToolCallback hostCallback = agentLoop.canUseToolCallback;
        if (hostCallback != null) {
            // §12.2 SDK 双向模式：完整复用 PreToolUse → PermissionEngine → can_use_tool →
            // updatedInput 重校验（PreToolUse + PermissionEngine）→ ToolExecutionGuard
            com.minion.core.security.permission.PermissionEngine.Verdict verdict =
                    agentLoop.confirmGate.evaluatePolicy(tool, args);
            if (verdict.denied()) {
                ToolResult result = ToolResult.errorWithoutSideEffects(
                        "权限策略拒绝该操作（" + callName + "）: " + verdict.reason);
                DiagnosticLog.tool(callName, elapsedMs(started), false, result.output);
                notifyPermissionDenied(callName, verdict.reason);   // §4.7 二期通知
                return result;
            }
            boolean needsHostCheck = verdict.needsAsk() || ccPre.ask || hostCallback.requireForAllTools();
            if (needsHostCheck) {
                AgentLoop.CanUseToolCallback.Decision hostDecision = hostCallback.check(callId, tool, args);
                if (hostDecision == null || !hostDecision.allow) {
                    String denyReason = (hostDecision != null && hostDecision.reason != null)
                            ? hostDecision.reason : "宿主拒绝或超时未响应";
                    ToolResult result = ToolResult.errorWithoutSideEffects(
                            "宿主拒绝执行工具（can_use_tool: " + callName + "）: " + denyReason);
                    DiagnosticLog.tool(callName, elapsedMs(started), false, result.output);
                    notifyPermissionDenied(callName, denyReason);   // §4.7 二期通知
                    return result;
                }
                if (hostDecision.permissionUpdates != null) {
                    agentLoop.confirmGate.applySessionPermissionUpdates(hostDecision.permissionUpdates);
                }
                if (hostDecision.updatedInput != null) {
                    args = hostDecision.updatedInput;
                    // updatedInput 必须重过 PreToolUse 与完整权限管线，不能借此绕过策略或提权
                    ToolExecutionGuard.PreToolUseOutcome rePre = agentLoop.executionGuard.runCcPreToolUse(tool, args);
                    if (rePre.blocked) {
                        ToolResult result = ToolResult.errorWithoutSideEffects(
                                "Hook 阻断（updatedInput 重校验）: " + rePre.reason);
                        DiagnosticLog.tool(callName, elapsedMs(started), false, result.output);
                        return result;
                    }
                    if (rePre.updatedInput != null) args = rePre.updatedInput;
                    com.minion.core.security.permission.PermissionEngine.Verdict reVerdict =
                            agentLoop.confirmGate.evaluatePolicy(tool, args);
                    if (reVerdict.denied() || (reVerdict.needsAsk() && !verdict.needsAsk()) || rePre.ask) {
                        ToolResult result = ToolResult.errorWithoutSideEffects(
                                "updatedInput 未通过权限重校验（" + callName + "）: " + reVerdict.reason);
                        DiagnosticLog.tool(callName, elapsedMs(started), false, result.output);
                        return result;
                    }
                }
            }
        } else {
            // W14：计划任务回合里反正会被只读限制拦下的调用，不先去问用户——问也是白问（批了也不执行），
            // 无人值守时还会把整个回合挂在确认卡上。直接把拦截原因告诉模型，让它换成授权范围内的做法
            ToolResult scheduledRefusal=agentLoop.scheduledTurn?agentLoop.executionGuard.scheduledRefusal(tool,args):null;
            if(scheduledRefusal!=null){
                DiagnosticLog.tool(callName,elapsedMs(started),false,scheduledRefusal.output);
                return scheduledRefusal;
            }
            if (!agentLoop.confirmGate.check(tool, args)) {
                String detail = args.has("command") ? args.get("command").getAsString()
                        : (args.has("path") ? args.get("path").getAsString() : args.toString());
                ToolResult result = ToolResult.error("用户拒绝了该操作（" + callName + " → " + detail + "），请调整方案");
                DiagnosticLog.tool(callName, elapsedMs(started), false, result.output);
                notifyPermissionDenied(callName, detail);   // §4.7 二期通知
                return result;
            }
            if (ccPre.ask && !agentLoop.confirmGate.hookAsk(tool, args)) {
                ToolResult result = ToolResult.errorWithoutSideEffects(
                        "Hook 要求确认该操作，用户未批准；请调整方案");
                DiagnosticLog.tool(callName, elapsedMs(started), false, result.output);
                notifyPermissionDenied(callName, "hook-ask 未批准");   // §4.7 二期通知
                return result;
            }
        }
        argsInOut[0] = args;
        return null;
    }

    /**
     * 流程里的每一步（内网浏览器方案 BR16，{@code BrowserFlowStepGate}）：流程是在 BrowserAction flow_run 这一次调用里面再调几次工具。
     * 模型直接调那一步要过的「看这一次参数」的门禁——输入校验、PreToolUse、待澄清闸、确认门——这里一步不少；
     * 回合一整轮级别的那些（浏览器锁、步骤台账、只读回合）外层那一次调用已经过过，不再重复，也不再进一层 ToolExecutionGuard
     * （它的检查点分组是单层的）。放行 = null（{@code argsInOut[0]} 可能被改写）；拦下 = 没有副作用的结果
     */
    ToolResult gateNestedToolCall(Tool tool, JsonObject[] argsInOut) {
        try {
            return admitNested(tool, argsInOut);
        } catch (InterruptedException interrupted) {
            // 和 executeSdkTool 一样：这一步是在等宿主 / 等确认的时候被停掉的，没有执行
            Thread.currentThread().interrupt();
            return ToolResult.errorWithoutSideEffects("工具调用已中断");
        }
    }

    private ToolResult admitNested(Tool tool, JsonObject[] argsInOut) throws InterruptedException {
        JsonObject args = com.minion.core.tools.ToolArgumentPreprocess.apply(tool, argsInOut[0],
                agentLoop.confirmGate == null ? null : agentLoop.confirmGate.config());
        argsInOut[0] = args;
        ToolResult invalid = invalidInput(tool, args);
        if (invalid != null) return invalid;
        final ToolExecutionGuard.PreToolUseOutcome[] pre = new ToolExecutionGuard.PreToolUseOutcome[1];
        ToolResult preRefused = preToolUseGate(tool, argsInOut, pre);
        if (preRefused != null) return preRefused;
        args = argsInOut[0];
        if (agentLoop.intentGate.blocks(tool.name(), args)) return ToolResult.errorWithoutSideEffects(agentLoop.intentGate.refusal());
        return permissionGate(tool, tool.name(), "nested-" + java.util.UUID.randomUUID(), argsInOut, pre[0], System.nanoTime());
    }

    static long elapsedMs(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    /** §2.1 工具输入校验（权限门禁之前；2026-12-07 W7 起才真正有调用方，此前 validateInput 没人调）：
     *  通过返回 null，不通过返回一条没有副作用的失败结果。校验器自己抛异常也按不通过处理。 */
    static ToolResult invalidInput(Tool tool, JsonObject args) {
        com.minion.core.tools.ValidationResult validation;
        try {
            validation = tool.validateInput(args);
        } catch (RuntimeException broken) {
            validation = com.minion.core.tools.ValidationResult.invalid(
                    broken.getClass().getSimpleName() + ": " + broken.getMessage());
        }
        return validation == null || validation.ok ? null
                : ToolResult.errorWithoutSideEffects(tool.name() + " 参数无效: " + validation.message);
    }

}
