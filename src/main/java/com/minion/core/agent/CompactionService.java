package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.context.ContextManager;
import com.minion.core.context.StructuredCheckpoint;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;

import java.util.ArrayList;
import java.util.List;

/** 压缩服务（路线图 T14-A2 / 第三批 A2）：从 AgentLoop 与 runTurn 原样搬出的压缩围栏三件套
 *  （围栏票 / 压缩快照 / 采纳压缩）、自动压缩决策（原 P3）与手动压缩。
 *  方法体逐字搬移，仅把对 AgentLoop 成员的访问改为经 CompactionHost；围栏校验、Hook 时序与熔断计数零修改。 */
final class CompactionService {

    private final CompactionHost host;

    /** 组合 A P0-3：自动压缩「刚压完又被撑满」保护（纯逻辑；会话级，一个 CompactionService 一份） */
    private final com.minion.core.context.CompactionRefillGuard refillGuard =
            new com.minion.core.context.CompactionRefillGuard();
    /** 会话级的自动压缩决策计数：每次 maybeAutoCompact +1（一个模型轮次一次），作为 refillGuard 的 turnCounter */
    private long autoCompactTurn;

    CompactionService(CompactionHost host) { this.host = host; }

    /** Commit only after originals are durable; a failed archive leaves the live history intact. */
    private final ThreadLocal<CompactionTicket> compactionTicket=new ThreadLocal<CompactionTicket>();
    private static final class CompactionTicket {
        final Object owner;final ContextManager context;final LlmClient model;final List<Message> history;final int size;
        CompactionTicket(CompactionHost host,List<Message> history){owner=host.newFenceToken();context=host.contextManager();model=host.llmClient();this.history=history;size=history.size();}
        boolean current(CompactionHost host){return host.fenceTokenMatches(owner)&&context==host.contextManager()&&model==host.llmClient()
                &&history==host.session().messages&&history.size()==size;}
    }
    List<Message> compressSnapshot(List<Message> history,boolean recovery){
        CompactionTicket ticket=new CompactionTicket(host,history);compactionTicket.set(ticket);
        String state=host.session().taskState.render(host.session().todos),objective=host.session().taskState.objective;
        // 分层压缩按阈值判定：微压缩后仍达到完整摘要线才升级完整摘要，否则保留全部消息只外置旧的大结果
        if(!recovery&&ticket.context.layeredCompactionEnabled())
            return ticket.context.compressLayered(history,state,objective,false);
        return recovery?ticket.context.compressForRecovery(history,state,objective):ticket.context.compress(history,state,objective);
    }
    /** 自动恢复压缩（服务端超限 / 反复首 token 超时）：只概括最新的一段历史，一次请求；更早的随采纳归档。
     *  手动 /compact 仍走 {@link #compressSnapshot(history, true)} 的完整摘要。 */
    List<Message> compressForOverflow(List<Message> history){
        CompactionTicket ticket=new CompactionTicket(host,history);compactionTicket.set(ticket);
        String state=host.session().taskState.render(host.session().todos),objective=host.session().taskState.objective;
        return ticket.context.compressNewestForRecovery(history,state,objective);
    }

    boolean adoptCompaction(List<Message> before, List<Message> compacted) {
        if (before == compacted || host.contextManager() == null) return false;
        CompactionTicket ticket=compactionTicket.get();
        if(ticket!=null&&!ticket.current(host)){host.ui().onWarning("压缩期间任务、模型或输入改变，旧摘要已放弃；继续最新要求");return false;}
        compacted=SteeringTracker.protect(host.session(),before,compacted);
        String checkpointError = StructuredCheckpoint.validate(compacted);
        if (checkpointError != null) {
            host.ui().onWarning(checkpointError + "；原始历史未替换");
            return false;
        }
        // The newest real user instruction is a control-plane anchor, not historical summary.
        // Keep it verbatim if emergency compaction consumed its chain.
        Message latestUser = null;
        for (int i = before.size() - 1; i >= 0; i--) {
            Message m = before.get(i);
            if (m.isUserInstruction()
                    && (m.taskId == null || m.taskId.equals(host.session().taskState.id))) { latestUser = m; break; }
        }
        if (latestUser != null && !compacted.contains(latestUser)) {
            boolean exactInTaskState=latestUser.content.equals(host.session().taskState.objective)
                    || host.session().taskState.guidance!=null&&host.session().taskState.guidance.contains(latestUser.content);
            if(latestUser.content.length()<=12000 || !exactInTaskState) {
                compacted = new ArrayList<Message>(compacted);
                int anchorAt=0;
                while(anchorAt<compacted.size() && (compacted.get(anchorAt).summary || compacted.get(anchorAt).pinned
                        || compacted.get(anchorAt).role==Message.Role.SYSTEM)) anchorAt++;
                compacted.add(anchorAt,latestUser); // 原话在近期工具回执之前，不能伪装成工具完成后的新一次重做要求。
            }
            // An enormous latest instruction remains exact in TaskState and the
            // immutable journal, accessible through Memory.read_task; reattaching
            // it here would immediately undo the compression.
        }
        if (host.session().taskState.objective != null && !host.session().taskState.objective.trim().isEmpty()) {
            String anchor = host.session().taskState.objective.trim();
            String prefix = anchor.substring(0, Math.min(anchor.length(), 100));
            boolean present = false;
            for (Message m : compacted) {
                if (m.content != null && m.content.contains(prefix)) { present = true; break; }
            }
            if (!present) {
                host.ui().onWarning("压缩结果未保留当前任务锚点，已放弃本次压缩");
                return false;
            }
        }
        if (host.session().taskState.guidance != null && !host.session().taskState.guidance.isEmpty()) {
            String latest = host.session().taskState.guidance.get(host.session().taskState.guidance.size() - 1);
            String prefix = latest.substring(0, Math.min(latest.length(), 80));
            boolean present = false;
            for (Message m : compacted) {
                if (m.content != null && m.content.contains(prefix)) { present = true; break; }
            }
            if (!present) {
                host.ui().onWarning("压缩结果未保留最新用户补充，已放弃本次压缩");
                return false;
            }
        }
        synchronized(host.artifactFence()){
            if(ticket!=null&&!ticket.current(host)){host.ui().onWarning("压缩提交时归属改变，原历史保留");return false;}
            if (host.store() != null) {
                try {
                    host.store().archiveCompacted(host.session(), before, compacted);
                    host.store().recordCompactionTransition(host.session(), compacted);
                }
                catch (Exception e) {
                    host.ui().onWarning("历史原文归档失败，已放弃本次压缩: " + e.getMessage());
                    return false;
                }
            }
            host.session().messages = compacted;
        }
        host.onCompactionAdopted();
        // §5.3 压缩后恢复（compact.restore.enabled 默认 true）：按读状态重读最近 ≤5 个文件注入尾部
        // 路线图 T17：固定到上下文的文件排在最近文件之前，同一份预算；关掉“恢复最近文件”也照样重读固定的文件
        List<String> pinnedFiles = new ArrayList<String>();
        for (String relative : host.session().pinnedFilesSnapshot())
            pinnedFiles.add(java.nio.file.Paths.get(host.workspace().workDir()).resolve(relative).toAbsolutePath().normalize().toString());
        boolean recent = host.compactRestoreEnabled() && host.session().readState != null;
        if (recent || !pinnedFiles.isEmpty()) {
            try {
                // 重读预算随压缩线收缩：否则压缩线不大的会话压缩后立刻又被重读内容顶过线，每轮再压缩一次
                int recentBudget = com.minion.core.context.CompactionRestore.budgetFor(
                        host.contextManager().autoCompressAtTokens(), host.contextManager().estimate(host.session().messages));
                java.util.List<Message> restored = com.minion.core.context.CompactionRestore
                        .restoreRecentFiles(recent ? host.session().readState : null, host.session().messages, pinnedFiles, recentBudget);
                if (!restored.isEmpty()) {
                    host.session().messages.addAll(restored);
                    host.ui().onWarning(pinnedFiles.isEmpty() ? "压缩完成，已重读最近工作文件恢复上下文"
                            : "压缩完成，已重读固定到上下文的文件与最近工作文件");
                }
            } catch (Exception restoreFailure) {
                DiagnosticLog.warn("compact", "压缩后文件重读失败（不影响压缩结果）: " + restoreFailure.getMessage());
            }
        }
        // §4.7 PostCompact（压缩采纳成功后）
        {
            com.google.gson.JsonObject post = new com.google.gson.JsonObject();
            post.addProperty("messages", host.session().messages.size());
            host.runCcHook(com.minion.core.hooks.HookSystem.POST_COMPACT, post);
        }
        // §4.5 ContextReadLedger：压缩清理正文后，"仍在上下文"账本整体失效——
        // Read 去重不能再凭旧账本回 stub，必须重新注入正文
        if(host.session().readState!=null)host.session().readState.contextLedger().invalidateAll();
        compactionTicket.remove();
        // 运行中压缩只交接工作状态，不自动回读历史。仅保留用户明确追问原文的检索。
        host.setHistoryRetrievalPending(host.historyRetrievalPending() && host.explicitHistoryRecall(host.recallUserText()));
        host.setMemoryRecallPending(true);
        host.setCompactionHandoffPending(true);
        // 保留本轮的召回权限；压缩不是用户授权，不能重新打开被新任务关闭的历史检索。
        host.persistSession();
        if(!host.scheduledTurn()&&!host.interrupted()&&!host.hasPendingSupplements()&&host.sessionHooks().matches("after_compact","",new JsonObject()))try {
            JsonObject result=host.sessionHooks().run("after_compact","",new JsonObject(),host.hookMetadata());
            if(!ToolInvocationPipeline.passed(result)){
                host.appendLive(Message.taskControl("压缩已生效；压缩后Hook失败，需核对，不重跑旧任务："+result));
                host.ui().onWarning("压缩后Hook失败，保留当前任务与原文记录");host.persistSession();
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();host.ui().onWarning("压缩后Hook被中断，压缩结果已保存");}
        return true;
    }

    /** 自动压缩决策（原 runTurn P3）。返回 true=压缩期间围栏票已失效，调用方应重进本轮（原 continue）；
     *  false=没到阈值或已处理完（采纳 / 记为无效），照常往下走。 */
    boolean maybeAutoCompact(int currentTokens) {
        if (host.contextManager() != null) {
            String reset = host.contextManager().takeAutoCompressResetNotice();
            if (reset != null) host.ui().onWarning(reset);
        }
        final long turn = ++autoCompactTurn;
        final boolean guardOn = host.refillGuardEnabled();
        if (guardOn) {
            // 已挂起：只跳过自动压缩——不碰历史、不碰压缩前归档、不挡这一轮的模型请求；手动 /compact 照常可用
            if (refillGuard.suspended()) return false;
            refillGuard.onRoundWithoutCompaction(turn);
        }
        if (host.contextManager() != null && host.contextManager().shouldCompress(host.session().messages)
                && (host.lastIneffectiveAutoCompressTokens() < 0
                || currentTokens >= host.lastIneffectiveAutoCompressTokens() + 1024)) {
            host.notifyCompressing(true);
            // §4.7 PreCompact（压缩前；payload 带触发词与当前 token）
            {
                com.google.gson.JsonObject pre = new com.google.gson.JsonObject();
                pre.addProperty("trigger", "auto");
                pre.addProperty("tokens", currentTokens);
                host.runCcHook(com.minion.core.hooks.HookSystem.PRE_COMPACT, pre);
            }
            try {
                int beforeTokens = currentTokens;
                List<Message> beforeMessages = host.session().messages;
                host.ui().onWarning("上下文达到本地稳定性软阈值，正在自动压缩（" + beforeTokens + "/"
                        + host.contextManager().autoCompressAtTokens() + " token；当前安全窗口 " + host.contextManager().maxTokens() + "）");
                List<Message> compacted;
                int memoryReuseCutoff=0;
                // §5.7 会话记忆辅助压缩（compact.sessionMemory.enabled 默认 false）：
                // 三条件复用缓存（覆盖范围/来源哈希/任务锚点）——缓存摘要替换被压缩前缀，
                // 保留最近上下文尾窗；否则回退完整压缩
                if (host.sessionMemoryCompactEnabled()) {
                    com.minion.core.context.SessionMemoryCompact memory =
                            new com.minion.core.context.SessionMemoryCompact(host.workspace().workDir());
                    com.minion.core.context.SessionMemoryCompact.Cached cached = memory.load();
                    int keep=host.contextManager()==null?10:host.contextManager().keepRecentWindow();
                    com.minion.core.context.SessionMemoryCompact.Tail tail=
                            com.minion.core.context.SessionMemoryCompact.safeTail(beforeMessages,keep);
                    int compactedCount=tail.keepFrom;
                    if (compactedCount>0&&memory.reusable(cached, host.session(), compactedCount,beforeMessages)) {
                        memoryReuseCutoff=compactedCount;
                        compacted = new ArrayList<Message>();
                        for(Message system:beforeMessages)if(system.role==Message.Role.SYSTEM)compacted.add(system);
                        Message memorySummary = Message.taskControl(cached.summary);
                        memorySummary.summary = true;   // 摘要消息不再参与后续压缩
                        compacted.add(memorySummary);
                        for(Message tailMessage:tail.messages)
                            if(tailMessage.role!=Message.Role.SYSTEM)compacted.add(tailMessage);
                        DiagnosticLog.info("session-memory", "复用缓存记忆（覆盖 "
                                + cached.coversMessages + " 条，保留尾窗 " + (beforeMessages.size()-compactedCount) + " 条）");
                    } else {
                        compacted = null;   // 走完整压缩
                    }
                } else {
                    compacted = null;
                }
                if (compacted == null) compacted = compressSnapshot(beforeMessages,false);
                if(compactionTicket.get()==null)compactionTicket.set(new CompactionTicket(host,beforeMessages));
                CompactionTicket ticket=compactionTicket.get();
                if(ticket!=null&&!ticket.current(host)){return true;}
                int afterTokens = host.contextManager().estimate(compacted);
                if (afterTokens >= host.contextManager().autoCompressAtTokens() && afterTokens >= beforeTokens) {
                    // Recent chains alone can exceed the practical limit; try a smaller
                    // recovery keep-window before sending another very large prompt.
                    memoryReuseCutoff=0;
                    compactionTicket.remove();
                    compacted = compressForOverflow(beforeMessages);
                    afterTokens = host.contextManager().estimate(compacted);
                }
                if (afterTokens < beforeTokens && adoptCompaction(beforeMessages, compacted)) {
                    DiagnosticLog.info("context-compact","task="+host.session().taskState.id
                            +" accepted=true beforeTokens="+beforeTokens+" afterTokens="+afterTokens);
                    host.setLastIneffectiveAutoCompressTokens(-1);
                    host.contextManager().noteAutoCompressOutcome(true);   // §5.2 熔断计数清零
                    // 组合 A P0-3：只在「被采纳」之后记账；失败 / 限流（429/529）不走这里，既不算快速回填也不动计数
                    if (guardOn && refillGuard.onAutoCompactionAccepted(turn, afterTokens)) {
                        host.ui().onWarning(com.minion.core.context.CompactionRefillGuard.ADVICE);
                        DiagnosticLog.info("context-compact", "task=" + host.session().taskState.id
                                + " refillGuard=suspended turn=" + turn + " afterTokens=" + afterTokens);
                    }
                    int pct = (int) (afterTokens * 100
                            / host.contextManager().maxTokens());
                    host.pushContextStats(); // 压缩完成：进度圈回落
                    if(host.sessionMemoryCompactEnabled())try{
                        int cutoff=memoryReuseCutoff>0?memoryReuseCutoff:host.contextManager().lastCompressedPrefixCount();
                        if(cutoff<=0){
                            int keep=host.contextManager().keepRecentWindow();
                            cutoff=com.minion.core.context.SessionMemoryCompact.safeTail(beforeMessages,keep).keepFrom;
                        }
                        StringBuilder summary=new StringBuilder();
                        for(Message message:compacted){
                            if(!message.summary)continue;
                            if(summary.length()>0)summary.append('\n');
                            summary.append(message.content==null?"":message.content);
                            if(summary.length()>=12000)break;
                        }
                        if(summary.length()>0)new com.minion.core.context.SessionMemoryCompact(
                                host.workspace().workDir()).store(summary.toString(),
                                com.minion.core.context.SessionMemoryCompact.hashOf(beforeMessages,cutoff),
                                cutoff,host.session().taskState.objective,host.session().id);
                    }catch(RuntimeException ignored){ }
                } else {
                    DiagnosticLog.info("context-compact","task="+host.session().taskState.id
                            +" accepted=false beforeTokens="+beforeTokens+" afterTokens="+afterTokens
                            +(host.contextManager().lastCompressRateLimited()?" rateLimited=true":""));
                    host.setLastIneffectiveAutoCompressTokens(beforeTokens);
                    if (host.contextManager().lastCompressRateLimited()) {
                        // 限流/过载（429/529）导致的失败不计入熔断：内网限流时压缩会无故熔断整个会话（2026-12-03）。
                        // 上下文再增长 1024 token 后会再试；主请求此刻同样在被限流
                        host.ui().onWarning("自动压缩遇到模型限流/过载，本次未执行（不计入熔断）；"
                                + "上下文继续增长后会再试，或稍后手动 /compact");
                    } else {
                    host.contextManager().noteAutoCompressOutcome(false);   // §5.2 熔断计数
                    if (host.contextManager().autoCompressTripped())
                        host.ui().onWarning("自动压缩已连续 3 次未成功，本会话已停用自动压缩（熔断）；"
                                + "请手动 /compact 或清理上下文后继续");
                    host.ui().onWarning(host.contextManager().lastCompressAttempted()
                            ? "自动压缩本次未成功，将在上下文继续增长后重试"
                            : "近期消息需要保留，暂时没有可自动压缩的历史");
                    }
                }
            } finally {
                compactionTicket.remove();
                host.notifyCompressing(false);
            }
        }
        return false;
    }

    void compactNow() {
        host.configureTaskContext();
        if (host.contextManager() == null) {
            host.ui().onWarning("未启用上下文压缩");
            return;
        }
        host.notifyCompressing(true);
        try {
            int beforeTokens = host.contextManager().estimate(host.session().messages);
            List<Message> beforeMessages = host.session().messages;
            // 用户主动 /compact 不受自动阈值限制；配置窗口可能大于服务端真实窗口，
            // 即使界面仅显示 39%，也必须能强制缩减当前活跃工具链。
            List<Message> compacted = compressSnapshot(beforeMessages,true);
            int afterTokens = host.contextManager().estimate(compacted);
            if (adoptCompaction(beforeMessages, compacted)) {
                // 手动压缩成功 = 压缩链路可用：自动压缩熔断一并复位（手动失败仍不计入熔断）
                host.contextManager().noteAutoCompressOutcome(true);
                // 组合 A P0-3：用户显式 /compact 成功 = 显式重置「刚压完又被撑满」保护（解除挂起、清空连续计数）
                refillGuard.reset();
                host.ui().onWarning("已压缩上下文（" + beforeTokens + " → " + afterTokens + " token，历史摘要已置前）");
            } else if (host.contextManager().lastCompressAttempted()) {
                // take>0 但压缩 LLM 调用失败（网络/超窗）原样返回：与"无可压缩"区分开，避免误导
                host.ui().onWarning("压缩失败（模型调用异常），请稍后重试");
            } else {
                host.ui().onWarning("暂无可压缩内容");
            }
        } finally {
            compactionTicket.remove();
            host.notifyCompressing(false);
        }
        host.pushContextStats();
    }

    void discardTicket() { compactionTicket.remove(); }

}

