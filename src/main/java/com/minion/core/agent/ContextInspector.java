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
 * 上下文 / 成本视图与任务预算（W17 从 AgentLoop 拆出）：上下文统计视图、固定到上下文的文件、折叠过大的工具输出、
 * 成本报告、任务预算的配置与用量刷新、上下文统计推送。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 AgentLoop 里，经 agentLoop 读写；AgentLoop 上留一行转调。
 */
final class ContextInspector {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final AgentLoop agentLoop;

    ContextInspector(AgentLoop agentLoop) { this.agentLoop = agentLoop; }

    public boolean evidencePathAllowed(java.nio.file.Path p) {
        return com.minion.core.tools.PathsGuard.inside(agentLoop.workspace.workDir(),p)
                ||com.minion.core.tools.PathsGuard.insideExtra(agentLoop.workspace,p)
                ||com.minion.core.tools.PathsGuard.inside(agentLoop.promptBuilder.tempDir(),p);
    }

    public void configureTaskBudget(int windows, long tokens) {
        if (windows < 1 || windows > 10000 || tokens < 0) throw new IllegalArgumentException("Invalid task budget");
        agentLoop.taskWindowLimit = windows; agentLoop.taskTokenLimit = tokens;
        if(agentLoop.session.taskState.continuationBudget!=null)agentLoop.session.taskState.continuationBudget.configure(windows,tokens);
    }

    void bindProgressBudget() {
        ContinuationBudget budget = agentLoop.session.taskState.continuationBudget;
        if (budget == null) budget = agentLoop.session.taskState.continuationBudget = new ContinuationBudget();
        if (agentLoop.taskWindowLimit > 0) budget.configure(agentLoop.taskWindowLimit, agentLoop.taskTokenLimit);
        if (budget != agentLoop.boundProgressBudget && agentLoop.session.taskState.id != null) {
            try {
                budget.bindLedger(new ProgressReceiptLedger(java.nio.file.Paths.get(agentLoop.workspace.workDir()), agentLoop.session.id, agentLoop.session.taskState.id));
                agentLoop.boundProgressBudget = budget;
            } catch (java.io.IOException problem) {
                budget.ledgerError = problem.getMessage();
                agentLoop.ui.onWarning("进展去重记录暂不可用；不会重跑副作用或据此判完成：" + problem.getMessage());
            }
        }
        refreshTaskBudgetUsage();
    }

    void refreshTaskBudgetUsage() {
        if (agentLoop.session.taskState.continuationBudget == null) return;
        long input = agentLoop.session.taskState.taskInputBaseline == null ? 0 : agentLoop.session.taskState.taskInputBaseline;
        long output = agentLoop.session.taskState.taskOutputBaseline == null ? 0 : agentLoop.session.taskState.taskOutputBaseline;
        agentLoop.session.taskState.continuationBudget.usage(Math.max(0, (long)agentLoop.session.usage.sessionInput() - input)
                + Math.max(0, (long)agentLoop.session.usage.sessionOutput() - output));
    }

    /** 推送上下文统计（GUI 环形进度圈）：contextManager 未启用时不推送 */
    void pushContextStats() {
        if (agentLoop.contextManager == null) return;
        agentLoop.contextManager.setTaskAnchorTokens(TokenCounter.estimate(agentLoop.session.taskState.render(agentLoop.session.todos)));
        agentLoop.ui.onContextStats(agentLoop.contextManager.estimate(agentLoop.session.messages), agentLoop.contextManager.maxTokens());
    }

    /** §5.5 /context 视图：各段 token 占用文本表（system/schema/消息分角色/汇总与压缩线） */
    public String contextView() {
        StringBuilder sb = new StringBuilder("上下文占用（4/3 保守口径估算）\n");
        int systemTokens = TokenCounter.estimate(agentLoop.promptBuilder.buildStable(agentLoop.toolSchedulingPolicy));
        sb.append(String.format("%n%-28s %8d token", "system 提示（稳定段）", systemTokens));
        int schemaTokens = agentLoop.lastRequestSchemaTokens;
        sb.append(String.format("%n%-28s %8d token", "工具 schema（最近请求）", schemaTokens));
        long user = 0, assistant = 0, tool = 0, other = 0;
        if (agentLoop.session.messages != null)
            for (Message m : agentLoop.session.messages) {
                int t = TokenCounter.estimateMessages(java.util.Collections.singletonList(m));
                if (m.role == Message.Role.USER || m.role == Message.Role.SYSTEM) user += t;
                else if (m.role == Message.Role.ASSISTANT) assistant += t;
                else if (m.role == Message.Role.TOOL) tool += t;
                else other += t;
            }
        sb.append(String.format("%n%-28s %8d token", "用户/系统消息", user));
        sb.append(String.format("%n%-28s %8d token", "assistant 消息", assistant));
        sb.append(String.format("%n%-28s %8d token", "工具结果", tool));
        if (other > 0) sb.append(String.format("%n%-28s %8d token", "其他（控制/召回）", other));
        int messages = agentLoop.contextManager == null ? TokenCounter.estimateMessages(agentLoop.session.messages)
                : agentLoop.contextManager.estimate(agentLoop.session.messages);
        sb.append(String.format("%n%-28s %8d token", "消息合计", messages));
        int window = agentLoop.contextManager == null ? 0 : agentLoop.contextManager.maxTokens();
        int trigger = agentLoop.contextManager == null ? 0 : agentLoop.contextManager.autoCompressAtTokens();
        sb.append(String.format("%n%n窗口 %d / 压缩触发线 %d / 已用 %.1f%%",
                window, trigger, window > 0 ? messages * 100.0 / window : 0));
        if (agentLoop.contextManager != null && agentLoop.contextManager.autoCompressTripped())
            sb.append("\n[熔断] 自动压缩已连续 3 次失败停用；请手动 /compact");
        List<String> pinned = agentLoop.pinnedFiles();
        sb.append(String.format("%n%n固定到上下文的文件（%d/%d）", pinned.size(), AgentLoop.MAX_PINNED_FILES));
        if (pinned.isEmpty()) sb.append("：无（成果列表里右键文件 → 固定到上下文，或 /pin <路径>）");
        else for (String path : pinned) sb.append("\n  · ").append(path);
        List<Object[]> largest = largestToolOutputs(3);
        sb.append("\n最大的工具输出");
        if (largest.isEmpty()) sb.append("：无");
        else for (Object[] item : largest)
            sb.append(String.format("%n  · %s  %s  %d 字符", item[0], item[1], item[2]));
        if (!largest.isEmpty()) sb.append("\n（时间轴里右键工具行可折叠该条输出释放上下文）");
        return sb.toString();
    }

    /** 这个文件是否已固定（成果列表的右键菜单据此显示“固定 / 取消固定”）。 */
    public boolean isPinned(String raw) {
        List<String> pinned = agentLoop.session.pinnedFiles;
        if (pinned == null || pinned.isEmpty()) return false;
        return pinned.contains(pinnedKey(com.minion.core.tools.PathsGuard.resolve(agentLoop.workspace.cwd().toString(), raw == null ? "" : raw).toAbsolutePath().normalize()));
    }

    /** 把一个工作区内的普通文件固定到上下文。已经固定过返回 false；越界或不存在抛 IllegalArgumentException。 */
    public boolean pinFile(String raw) {
        java.nio.file.Path file = com.minion.core.tools.PathsGuard.resolve(agentLoop.workspace.cwd().toString(), raw == null ? "" : raw).toAbsolutePath().normalize();
        if (!com.minion.core.tools.PathsGuard.inside(agentLoop.workspace.workDir(), file) || !java.nio.file.Files.isRegularFile(file))
            throw new IllegalArgumentException("只能固定工作区内的普通文件: " + raw);
        String key = pinnedKey(file);
        List<String> pinned = agentLoop.session.pinnedFiles;
        if (pinned == null) pinned = agentLoop.session.pinnedFiles = new ArrayList<String>();
        if (pinned.contains(key)) return false;
        if (pinned.size() >= AgentLoop.MAX_PINNED_FILES) throw new IllegalArgumentException("最多固定 " + AgentLoop.MAX_PINNED_FILES + " 个文件，先取消固定一个");
        pinned.add(key);
        agentLoop.persistSession();
        return true;
    }

    /** 取消固定；这个文件没有固定过返回 false。 */
    public boolean unpinFile(String raw) {
        List<String> pinned = agentLoop.session.pinnedFiles;
        if (pinned == null || pinned.isEmpty()) return false;
        java.nio.file.Path file = com.minion.core.tools.PathsGuard.resolve(agentLoop.workspace.cwd().toString(), raw == null ? "" : raw).toAbsolutePath().normalize();
        if (!pinned.remove(pinnedKey(file))) return false;
        agentLoop.persistSession();
        return true;
    }

    String pinnedKey(java.nio.file.Path absolute) {
        return java.nio.file.Paths.get(agentLoop.workspace.workDir()).toAbsolutePath().normalize().relativize(absolute).toString().replace('\\', '/');
    }

    /** 历史里最大的几条工具结果（只列大到值得折叠的）：{工具名, callId, 字符数}，已折叠的不算。 */
    public List<Object[]> largestToolOutputs(int limit) {
        return largestToolOutputs(agentLoop.session.messages, limit);
    }

    /** 输入框的上下文浮层在界面线程上读，工作线程同时往会话消息里追加：按迭代器直接遍历活表会抛
     *  ConcurrentModificationException（内网日志里实测到过）。先在表的监视器上拷一份快照再遍历；追加大多不持锁，
     *  快照不保证是某一时刻的完整状态，这里只做展示，读到 null 条目跳过 */
    static List<Object[]> largestToolOutputs(List<Message> messages, int limit) {
        List<Object[]> all = new ArrayList<Object[]>();
        if (messages == null) return all;
        Message[] snapshot;
        synchronized (messages) { snapshot = messages.toArray(new Message[0]); }
        for (Message m : snapshot)
            if (m != null && m.role == Message.Role.TOOL && m.content != null && !m.content.startsWith(AgentLoop.PRUNED_PREFIX) && m.content.length() >= AgentLoop.MIN_PRUNE_CHARS)
                all.add(new Object[] {m.name == null ? "工具" : m.name, m.toolCallId == null ? "" : m.toolCallId, m.content.length()});
        java.util.Collections.sort(all, new java.util.Comparator<Object[]>() {
            @Override public int compare(Object[] a, Object[] b) { return Integer.compare((Integer) b[2], (Integer) a[2]); }
        });
        return all.size() > limit ? new ArrayList<Object[]>(all.subList(0, limit)) : all;
    }

    /** 把一条历史工具结果换成存根，原文落盘（可再用 Read 读取）。只动这一条消息：角色、toolCallId、事件 id 都不变，
     *  工具调用与结果仍然配对，时间轴重放后那一行显示存根。 */
    public ToolResult pruneToolOutput(String callId) {
        if (callId == null || callId.trim().isEmpty()) return ToolResult.error("需要工具调用 id（callId）");
        Message[] found = new Message[1];
        int[] at = {-1};
        synchronized (agentLoop.artifactFence) {
            for (int i = 0; i < agentLoop.session.messages.size(); i++) {
                Message m = agentLoop.session.messages.get(i);
                if (m.role == Message.Role.TOOL && callId.equals(m.toolCallId)) { found[0] = m; at[0] = i; break; }
            }
        }
        Message message = found[0];
        if (message == null) return ToolResult.error("没有找到这条工具结果: " + callId);
        String original = message.content == null ? "" : message.content;
        if (original.startsWith(AgentLoop.PRUNED_PREFIX)) return ToolResult.success("这条输出已经折叠过了");
        if (original.length() < AgentLoop.MIN_PRUNE_CHARS) return ToolResult.error("这条输出只有 " + original.length() + " 字符，折叠没有意义");
        String relative = ".minion/tool-results/" + agentLoop.session.id.replaceAll("[^a-zA-Z0-9_-]", "_")
                + "/pruned-" + callId.replaceAll("[^a-zA-Z0-9_-]", "_") + ".txt";
        try {
            com.minion.core.tools.AtomicFiles.writeText(java.nio.file.Paths.get(agentLoop.workspace.workDir()).resolve(relative), original,
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            return ToolResult.error("原文落盘失败，未折叠: " + e.getMessage());
        }
        Message stub = Message.toolResult(message.toolCallId, message.name, AgentLoop.PRUNED_PREFIX + "原输出 " + original.length() + " 字符；全文见 " + relative + "]");
        stub.eventId = message.eventId;
        stub.ts = message.ts;
        stub.taskId = message.taskId;
        stub.taskRevision = message.taskRevision;
        stub.toolSucceeded = message.toolSucceeded;
        synchronized (agentLoop.artifactFence) { agentLoop.session.messages.set(at[0], stub); }
        if(agentLoop.session.readState!=null)agentLoop.session.readState.contextLedger().invalidateAll();
        if(agentLoop.contextManager!=null)agentLoop.contextManager.clearObservedRequestTokens();
        agentLoop.cacheBreakDetector.expectBreak();
        agentLoop.persistSession();
        pushContextStats();
        return ToolResult.success("已折叠工具输出（" + message.name + "）：约释放 "
                + (TokenCounter.estimate(original) - TokenCounter.estimate(stub.content)) + " token；原文在 " + relative);
    }

    /** /cost 展示：费用/时长/模型明细 + 缓存打破事件 */
    public String costReport() {        StringBuilder sb = new StringBuilder(agentLoop.costTracker.render());
        java.util.List<com.minion.core.llm.PromptCacheBreakDetector.Break> breaks =
                agentLoop.cacheBreakDetector.breaks();
        if (!breaks.isEmpty()) {
            sb.append("\n\n缓存打破事件（").append(breaks.size()).append(" 次）:");
            for (com.minion.core.llm.PromptCacheBreakDetector.Break b : breaks)
                sb.append("\n  ").append(new java.text.SimpleDateFormat("HH:mm:ss")
                                .format(new java.util.Date(b.at)))
                        .append(" hit ").append(b.prevHit).append("→").append(b.hit)
                        .append("（").append(b.cause).append("）");
        } else {
            sb.append("\n缓存打破：无（或字段未上报 unknown）");
        }
        return sb.toString();
    }

}
