package com.minion.gui.chat;

import com.minion.core.agent.SteeringReceipt;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 新对话界面的纯逻辑模型：按顺序消费会话事件，维护顶层块序列。不依赖 JavaFX，可单测。
 *
 * <p>块序反映“一次任务从输入到交付”的脉络：用户块 → 执行时间轴（思考、工具、过程说明、提示）→
 * 最终回复 → 交付物；错误与命令结果始终是独立的系统行，不折叠。子 agent 的活动聚到矩阵卡里，
 * 不再平铺进主对话流。
 *
 * <p>回复的定性沿用 classic 的判定：一轮内最后一条回复是最终回复；它之后如果模型又思考、
 * 输出正文或调用工具，说明循环还在继续，这条回复其实是过程说明，降级进时间轴。
 * 每个事件处理完后由 {@link #drain()} 取出变动，视图据此增量渲染。
 */
final class TranscriptModel {

    enum BlockKind { USER, SYSTEM, TIMELINE, REPLY, DELIVERABLE, AGENTS, ASK }

    abstract static class Block {
        final BlockKind kind;
        Block(BlockKind kind) { this.kind = kind; }
    }

    /** 用户输入 / 运行中补充 / 对提问的回答 */
    static final class UserBlock extends Block {
        String text;
        /** 引导回执 ID：STEERING_UPDATE 事件按它找到原行并原地刷新 */
        String steeringId;
        /** 运行中补充（不是新任务） */
        boolean supplement;
        /** 对 AskUserQuestion 的回答 */
        boolean answer;
        /** 内核控制消息（技能激活提示等），只在重放历史时出现，不是用户输入 */
        boolean control;
        UserBlock() { super(BlockKind.USER); }
    }

    /** 独立的系统行：错误、命令结果、提示 */
    static final class SystemBlock extends Block {
        String text;
        boolean error;
        boolean warning;
        SystemBlock() { super(BlockKind.SYSTEM); }
    }

    /** 时间轴里的一步 */
    abstract static class Step { }

    /** 一次工具调用：发起与返回合并 */
    static final class ToolStep extends Step {
        String callId, name, args, output;
        final StringBuilder liveOutput = new StringBuilder();
        /** null=尚未返回 */
        Boolean ok;
        long startedAt, endedAt;
        boolean returned() { return ok != null; }
    }

    /** 思考或过程说明（降级的回复），流式累积 */
    static final class TextStep extends Step {
        final boolean thinking;
        final StringBuilder text = new StringBuilder();
        TextStep(boolean thinking) { this.thinking = thinking; }
    }

    /** 提示/警告 */
    static final class NoteStep extends Step {
        final String text;
        final boolean warning;
        NoteStep(String text, boolean warning) { this.text = text; this.warning = warning; }
    }

    /** 执行时间轴：一轮里位于最终回复之前的全部过程 */
    static final class TimelineBlock extends Block {
        final List<Step> steps = new ArrayList<Step>();
        /** true=展开（运行中默认展开，最终回复定稿后折叠） */
        boolean expanded;
        long startedAt, endedAt;
        TimelineBlock() { super(BlockKind.TIMELINE); }

        int toolCount() {
            int n = 0;
            for (Step s : steps) if (s instanceof ToolStep) n++;
            return n;
        }

        int failedCount() {
            int n = 0;
            for (Step s : steps) if (s instanceof ToolStep && Boolean.FALSE.equals(((ToolStep) s).ok)) n++;
            return n;
        }

        long startedAt() {
            if (startedAt > 0) return startedAt;
            for (Step s : steps) {
                long at = startOf(s);
                if (at > 0) return at;
            }
            return 0;
        }

        /** 最近一步的结束时间；仍在进行的一步不算结束 */
        long endedAt() {
            long end = endedAt;
            for (Step s : steps) {
                if (s instanceof ToolStep) {
                    ToolStep tool = (ToolStep) s;
                    if (tool.endedAt > end) end = tool.endedAt;
                }
            }
            return end;
        }

        private static long startOf(Step s) {
            return s instanceof ToolStep ? ((ToolStep) s).startedAt : 0;
        }
    }

    /** 最终回复（流式阶段即创建，RESPONSE_END 定稿） */
    static final class ReplyBlock extends Block {
        String text = "";
        boolean finalized;
        /** 本轮用量统计行（Token/耗时），显示在回复下方 */
        String stats;
        /** 本轮窗口：用户下达这一任务的时刻 → 这条回复定稿的时刻（毫秒；0 = 重放时拿不到） */
        long turnStartedAt, turnEndedAt;
        /** 本轮写过的文件（路线图 T08）：null = 还没取数，空 = 本轮没有文件变更 */
        List<com.minion.core.checkpoint.TurnChanges.FileChange> changes;
        ReplyBlock() { super(BlockKind.REPLY); }
    }

    /** 交付物：连续的多条合并成一块 */
    static final class DeliverableBlock extends Block {
        final List<String> paths = new ArrayList<String>();
        DeliverableBlock() { super(BlockKind.DELIVERABLE); }
    }

    static final class AgentCell {
        final String id;
        String label = "";
        boolean running;
        /** 正在执行的工具名 */
        String currentTool;
        /** 当前工具的最后 1–2 行实时输出（只用于子任务卡片，不进入完整正文） */
        String liveToolLine;
        /** 实时输出（只保留尾部） */
        final StringBuilder text = new StringBuilder();
        /** 工具记录（按时间）：调用时先记“正在…”，返回后原地改成结果 */
        final List<String> toolLog = new ArrayList<String>();
        /** toolLog 里尚未返回的那一项；-1=没有在途的工具 */
        int pendingToolIndex = -1;
        String pendingToolArgs;
        long startedAt, endedAt;
        AgentCell(String id) { this.id = id; }
    }

    /** 子 Agent 矩阵卡：全部返回后定格；之后再有新的子 agent 启动则另开一张 */
    static final class AgentsBlock extends Block {
        final Map<String, AgentCell> cells = new LinkedHashMap<String, AgentCell>();
        boolean live = true;
        AgentsBlock() { super(BlockKind.AGENTS); }

        int runningCount() {
            int n = 0;
            for (AgentCell c : cells.values()) if (c.running) n++;
            return n;
        }
    }

    /** 模型的提问：始终可见，不进折叠区 */
    static final class AskBlock extends Block {
        String callId;
        String arguments;
        /** 工具已返回（回答已提交或提问被终止） */
        boolean answered;
        AskBlock() { super(BlockKind.ASK); }
    }

    enum ChangeType { ADD, UPDATE, REMOVE }

    static final class Change {
        final ChangeType type;
        final Block block;
        Change(ChangeType type, Block block) { this.type = type; this.block = block; }
    }

    /** 子 agent 实时输出在单元格里只保留尾部这么多字符 */
    static final int CELL_TEXT_MAX = 4000;
    static final int CELL_TOOLS_MAX = 200;

    private final List<Block> blocks = new ArrayList<Block>();
    private final ArrayDeque<Change> changes = new ArrayDeque<Change>();
    private final Map<String, ToolStep> calls = new LinkedHashMap<String, ToolStep>();
    /** 正在流式输出、或刚定稿但还没被后续过程降级的回复 */
    private ReplyBlock pendingReply;
    /** 当前这一轮的开始时刻（最近一条真正的新任务；运行中补充与对提问的回答不另起一轮） */
    private long turnStartedAt;

    List<Block> blocks() { return Collections.unmodifiableList(blocks); }

    void reset() {
        blocks.clear();
        changes.clear();
        calls.clear();
        pendingReply = null;
        turnStartedAt = 0;
    }

    /** 取出自上次以来的变动（ADD 恒为追加到末尾） */
    List<Change> drain() {
        List<Change> out = new ArrayList<Change>(changes);
        changes.clear();
        return out;
    }

    void accept(Ev e) {
        if (e.subAgentId != null) { child(e); return; }
        switch (e.kind) {
            case USER_MESSAGE: user(e, false); break;
            case USER_SUPPLEMENT: user(e, true); break;
            case THINKING: thinking(e.text, e.at); break;
            case CONTENT: content(e.text); break;
            case TOOL_CALL: toolCall(e); break;
            case TOOL_OUTPUT: toolOutput(e); break;
            case TOOL_RESULT: toolResult(e); break;
            case RESPONSE_END: responseEnd(e.at); break;
            case ARTIFACT: artifact(e.text); break;
            case ERROR: system(e.text, true, false); break;
            case WARNING: warning(e.text); break;
            case STATS: stats(e.text); break;
            case SYSTEM: system(e.text, false, false); break;
            case STEERING_UPDATE: steering(e); break;
            case SUB_AGENT_START:
                if (e.text != null && !e.text.trim().isEmpty()) note("子任务已启动: " + ChatView.subAgentStartSummary(e.text), false);
                break;
            case SUB_AGENT_DONE:
                if (e.text != null && !e.text.trim().isEmpty()) note("子任务已返回: " + firstLine(e.text), false);
                break;
            default:    // SUB_AGENT_DELTA 是重放时的合并输出；ARTIFACT_ARCHIVE 由视图直接计数
                break;
        }
    }

    /** 重放收尾：折叠已完成时间轴；每条用户输入或运行中补充各自的分段都至少保留一条非空顶层回复可见 */
    void finishReplay(boolean turnRunning) {
        Block last = blocks.isEmpty() ? null : blocks.get(blocks.size() - 1);
        for (Block b : blocks) {
            if (!(b instanceof TimelineBlock)) continue;
            TimelineBlock t = (TimelineBlock) b;
            boolean liveTail = turnRunning && b == last && t.expanded;
            if (t.expanded && !liveTail) {
                t.expanded = false;
            }
        }
        restoreTurnReplies();
        changes.clear();   // 视图在收尾后按 blocks 全量挂载，重放期的增量 Change 不再留到下一次 drain
    }

    private void restoreTurnReplies() {
        int segmentStart = 0;
        for (int i = 0; i <= blocks.size(); i++) {
            if (i < blocks.size() && !isTurnStart(blocks.get(i))) continue;
            keepTurnReplyVisible(blocks, segmentStart, i);
            segmentStart = i + 1;
        }
    }

    /** 回放回复保留的分段边界：真实用户输入与运行中补充都算（补充也是用户说的话，后面对应的助手说明不能全被折进时间轴）；系统控制与提问回答不切段 */
    private static boolean isTurnStart(Block b) {
        return b instanceof UserBlock && !((UserBlock) b).control && !((UserBlock) b).answer;
    }

    private static void keepTurnReplyVisible(List<Block> list, int from, int to) {
        for (int i = from; i < to; i++) {
            Block b = list.get(i);
            if (b instanceof ReplyBlock && ((ReplyBlock) b).text != null && !((ReplyBlock) b).text.trim().isEmpty()) return;
        }
        for (int i = to - 1; i >= from; i--) {
            if (!(list.get(i) instanceof TimelineBlock)) continue;
            TimelineBlock timeline = (TimelineBlock) list.get(i);
            for (int j = timeline.steps.size() - 1; j >= 0; j--) {
                Step step = timeline.steps.get(j);
                if (!(step instanceof TextStep)) continue;
                TextStep textStep = (TextStep) step;
                if (textStep.thinking || textStep.text.toString().trim().isEmpty()) continue;
                timeline.steps.remove(j);
                ReplyBlock restored = new ReplyBlock();
                restored.text = textStep.text.toString();
                restored.finalized = true;
                if (timeline.steps.isEmpty()) {
                    list.remove(i);
                    list.add(i, restored);
                } else {
                    list.add(i + 1, restored);
                }
                return;
            }
        }
    }

    // ==================== 主 agent 事件 ====================

    private void user(Ev e, boolean supplement) {
        if (pendingReply != null) {   // 用户插话时已经输出的回复保持为最终回复
            pendingReply.finalized = true;
            pendingReply = null;
        }
        collapseTimelines();
        // 只有新任务才算新一轮：运行中补充、对提问的回答都不打断仍在跑的子 agent
        if (!supplement) closeBoards();
        UserBlock user = new UserBlock();
        user.text = e.text;
        user.supplement = supplement;
        user.control = e.control;
        // 只有用户真正下达新任务才另起一轮（内核控制消息只是重放出来的登记，不算）
        if (!supplement && !user.control && e.at > 0) turnStartedAt = e.at;
        if (e.data instanceof SteeringReceipt) user.steeringId = ((SteeringReceipt) e.data).id;
        else user.answer = supplement && !blocks.isEmpty()
                && blocks.get(blocks.size() - 1) instanceof AskBlock;
        add(user);
    }

    private void thinking(String delta, long at) {
        if (delta == null || delta.isEmpty()) return;
        demotePending();
        TimelineBlock timeline = activeTimeline(true, at);
        TextStep step = null;
        if (!timeline.steps.isEmpty()) {
            Step last = timeline.steps.get(timeline.steps.size() - 1);
            if (last instanceof TextStep && ((TextStep) last).thinking) step = (TextStep) last;
        }
        if (step == null) {
            step = new TextStep(true);
            timeline.steps.add(step);
        }
        step.text.append(delta);
        timeline.expanded = true;
        touch(timeline);
    }

    private void content(String delta) {
        if (delta == null) return;
        if (pendingReply == null) {
            if (delta.trim().isEmpty()) return;   // 首个增量只是空白：不建空回复
            pendingReply = new ReplyBlock();
            pendingReply.turnStartedAt = turnStartedAt;
            add(pendingReply);
        } else if (pendingReply.finalized) {
            demotePending();   // 回复定稿后循环仍在继续：它是过程说明
            pendingReply = new ReplyBlock();
            pendingReply.turnStartedAt = turnStartedAt;
            add(pendingReply);
        }
        pendingReply.text += delta;
        touch(pendingReply);
    }

    private void toolCall(Ev e) {
        if ("AskUserQuestion".equals(e.text)) {
            AskBlock ask = new AskBlock();
            ask.callId = e.toolCallId;
            ask.arguments = e.data == null ? "{}" : e.data.toString();
            add(ask);
            return;
        }
        demotePending();
        TimelineBlock timeline = activeTimeline(true, e.at);
        ToolStep step = new ToolStep();
        step.callId = e.toolCallId;
        step.name = e.text;
        step.args = e.data == null ? "{}" : e.data.toString();
        step.startedAt = e.at;
        if (step.callId != null) calls.put(step.callId, step);
        timeline.steps.add(step);
        timeline.expanded = true;
        touch(timeline);
    }

    private void toolResult(Ev e) {
        String data = e.data == null ? "" : e.data.toString();
        boolean ok = data.startsWith("ok");
        if ("AskUserQuestion".equals(e.text)) {
            for (int i = blocks.size() - 1; i >= 0; i--) {
                if (!(blocks.get(i) instanceof AskBlock)) continue;
                AskBlock ask = (AskBlock) blocks.get(i);
                if (ask.callId == null || e.toolCallId == null || ask.callId.equals(e.toolCallId)) {
                    ask.answered = ok;
                    touch(ask);
                }
                break;
            }
            return;
        }
        TimelineBlock timeline;
        ToolStep step = e.toolCallId != null ? calls.get(e.toolCallId) : null;
        if (step == null) step = findPendingByName(e.text);
        if (step != null) {
            timeline = owner(step);
        } else {   // 没有对应的发起行（例如权限拦截在通知之前）：直接记为已返回的一步
            timeline = activeTimeline(true, e.at);
            step = new ToolStep();
            step.callId = e.toolCallId;
            step.name = e.text;
            timeline.steps.add(step);
        }
        if (step.startedAt == 0) step.startedAt = e.at;
        step.ok = ok;
        step.output = ChatView.toolResultBody(data);
        step.endedAt = e.at;
        touch(timeline);
    }

    private void toolOutput(Ev e) {
        if (e.text == null || e.text.isEmpty()) return;
        ToolStep step = e.toolCallId == null ? null : calls.get(e.toolCallId);
        if (step == null || step.returned()) return;
        step.liveOutput.append(e.text);
        if (step.liveOutput.length() > 12000) {
            step.liveOutput.delete(0, step.liveOutput.length() - 10000);
        }
        TimelineBlock timeline = owner(step);
        if (timeline != null) touch(timeline);
    }

    private void responseEnd(long at) {
        if (pendingReply != null) {
            pendingReply.finalized = true;
            if (at > pendingReply.turnEndedAt) pendingReply.turnEndedAt = at;
            touch(pendingReply);
        }
        collapseTimelines(at);
    }

    /** 定稿回填：用会话里保存的最终消息覆盖显示正文。流式增量可能重复 / 丢失 / 错位（重试、续接、工具轮），
     *  而会话里存的是完整消息；不覆盖的话表格会被解析成畸形结构（2026-12-11 用户实测）。
     *  只在实时事件上调用：重放本来就是整条消息，不需要。 */
    void reconcileLatestReply(String finalBody) {
        if (finalBody == null || finalBody.isEmpty()) return;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            if (!(blocks.get(i) instanceof ReplyBlock)) continue;
            ReplyBlock reply = (ReplyBlock) blocks.get(i);
            if (!finalBody.equals(reply.text)) {
                reply.text = finalBody;
                touch(reply);
            }
            return;
        }
    }

    private void artifact(String path) {
        if (path == null || path.trim().isEmpty()) return;
        DeliverableBlock block;
        Block last = blocks.isEmpty() ? null : blocks.get(blocks.size() - 1);
        if (last instanceof DeliverableBlock) block = (DeliverableBlock) last;
        else {
            block = new DeliverableBlock();
            add(block);
        }
        if (!block.paths.contains(path)) block.paths.add(path);
        touch(block);
    }

    private void system(String text, boolean error, boolean warning) {
        if (text == null) return;
        SystemBlock block = new SystemBlock();
        block.text = text;
        block.error = error;
        block.warning = warning;
        add(block);
    }

    private void warning(String text) {
        if (text == null || text.trim().isEmpty()) return;
        TimelineBlock timeline = activeTimeline(false, 0);
        if (timeline != null) {
            timeline.steps.add(new NoteStep(text, true));
            touch(timeline);
        } else {
            system(text, false, true);
        }
    }

    private void note(String text, boolean warning) {
        TimelineBlock timeline = activeTimeline(true, 0);
        timeline.steps.add(new NoteStep(text, warning));
        touch(timeline);
    }

    /** 用量统计挂在最近一条回复下面（回复后面可能还跟着交付物）；没有回复时才单独成行 */
    private void stats(String line) {
        if (line == null || line.trim().isEmpty()) return;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            if (blocks.get(i) instanceof ReplyBlock) {
                ReplyBlock reply = (ReplyBlock) blocks.get(i);
                reply.stats = line;
                touch(reply);
                return;
            }
        }
        system(line, false, false);
    }

    private void steering(Ev e) {
        if (!(e.data instanceof SteeringReceipt)) return;
        String id = ((SteeringReceipt) e.data).id;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            if (!(blocks.get(i) instanceof UserBlock)) continue;
            UserBlock user = (UserBlock) blocks.get(i);
            if (id != null && id.equals(user.steeringId)) { touch(user); return; }
        }
    }

    // ==================== 子 agent 事件 ====================

    private void child(Ev e) {
        AgentsBlock board = liveBoard();
        AgentCell cell = board.cells.get(e.subAgentId);
        if (cell == null) {
            cell = new AgentCell(e.subAgentId);
            board.cells.put(e.subAgentId, cell);
        }
        switch (e.kind) {
            case SUB_AGENT_START:
                cell.running = true;
                cell.label = ChatView.subAgentStartSummary(e.text);
                cell.startedAt = e.at;
                break;
            case CONTENT:
                if (e.text != null && !e.text.isEmpty()) appendClipped(cell.text, e.text, CELL_TEXT_MAX);
                break;
            case TOOL_CALL:
                cell.currentTool = e.text;
                cell.pendingToolArgs = e.data == null ? null : e.data.toString();
                if (cell.toolLog.size() < CELL_TOOLS_MAX) {
                    cell.pendingToolIndex = cell.toolLog.size();
                    cell.toolLog.add(ToolLabels.summary(e.text, cell.pendingToolArgs, false, true));
                }
                break;
            case TOOL_RESULT:
                settleTool(cell, e.text, e.data != null && e.data.toString().startsWith("ok"));
                cell.currentTool = null;
                cell.liveToolLine = null;
                break;
            case TOOL_OUTPUT:
                if (e.text != null && !e.text.trim().isEmpty()) cell.liveToolLine = lastLines(e.text, 2);
                break;
            case SUB_AGENT_DONE:
                settleTool(cell, null, true);   // 仍在途的工具随子 agent 结束而中断
                cell.running = false;
                cell.endedAt = e.at;
                cell.currentTool = null;
                cell.liveToolLine = null;
                board.live = board.runningCount() > 0;
                break;
            case WARNING:
            case ERROR:
                if (e.text != null && !e.text.trim().isEmpty())
                    appendClipped(cell.text, "\n" + (e.kind == Kind.WARNING ? "[提示] " : "[错误] ") + firstLine(e.text) + "\n", CELL_TEXT_MAX);
                break;
            default:    // 子 agent 的思考与响应结束不进卡片
                break;
        }
        touch(board);
    }

    /** 在途的工具有了结果（或被中断）：把记录里的“正在…”换成最终状态 */
    private static void settleTool(AgentCell cell, String name, boolean ok) {
        if (cell.pendingToolIndex < 0 || cell.pendingToolIndex >= cell.toolLog.size()) {
            cell.pendingToolIndex = -1;
            cell.pendingToolArgs = null;
            return;
        }
        if (name == null) {   
            // 子 agent 结束时这一步还没返回：保留“正在…”并标明被中断，不能记成成功
            cell.toolLog.set(cell.pendingToolIndex, ToolLabels.summary(cell.currentTool, cell.pendingToolArgs, false, true) + "（已中断）");
        } else {
            cell.toolLog.set(cell.pendingToolIndex, ToolLabels.summary(name, cell.pendingToolArgs, true, ok));
        }
        cell.pendingToolIndex = -1;
        cell.pendingToolArgs = null;
    }

    private static String lastLines(String text, int count) {
        String[] lines = text.replace("\r\n", "\n").split("\n", -1);
        int end = lines.length;
        while (end > 0 && lines[end - 1].isEmpty()) end--;
        int start = Math.max(0, end - Math.max(1, count));
        StringBuilder out = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (out.length() > 0) out.append('\n');
            out.append(lines[i].length() > 240 ? lines[i].substring(0, 240) + "…" : lines[i]);
        }
        return out.toString();
    }

    // ==================== 块的增删与时间轴定位 ====================

    private void add(Block block) {
        blocks.add(block);
        changes.add(new Change(ChangeType.ADD, block));
    }

    /** 标记块有变动。紧跟着同一块的 ADD/UPDATE 不重复登记（视图在 ADD 时本来就会渲染一次） */
    private void touch(Block block) {
        Change last = changes.peekLast();
        if (last != null && last.block == block) return;
        changes.add(new Change(ChangeType.UPDATE, block));
    }

    private void remove(Block block) {
        blocks.remove(block);
        changes.add(new Change(ChangeType.REMOVE, block));
    }

    /** 把当前回复降级为时间轴里的过程说明：时间轴取紧挨在它前面的那一个，中间隔了别的块就新开一个 */
    private void demotePending() {
        ReplyBlock reply = pendingReply;
        if (reply == null) return;
        pendingReply = null;
        remove(reply);
        TimelineBlock timeline = null;
        int index = blocks.size() - 1;
        if (index >= 0 && blocks.get(index) instanceof TimelineBlock) timeline = (TimelineBlock) blocks.get(index);
        if (timeline == null) {
            timeline = new TimelineBlock();
            add(timeline);
        }
        if (reply.text != null && !reply.text.trim().isEmpty()) {
            TextStep step = new TextStep(false);
            step.text.append(ChatView.stripTaskMarker(reply.text));
            timeline.steps.add(step);
        }
        timeline.expanded = true;
        touch(timeline);
    }

    /** 末尾的时间轴；没有时按 create 决定是否新建 */
    private TimelineBlock activeTimeline(boolean create, long at) {
        Block last = blocks.isEmpty() ? null : blocks.get(blocks.size() - 1);
        if (last instanceof TimelineBlock) return (TimelineBlock) last;
        if (!create) return null;
        TimelineBlock timeline = new TimelineBlock();
        timeline.startedAt = at;
        add(timeline);
        return timeline;
    }

    private void collapseTimelines(long at) {
        for (Block b : blocks) {
            if (!(b instanceof TimelineBlock)) continue;
            TimelineBlock timeline = (TimelineBlock) b;
            if (!timeline.expanded) continue;
            timeline.expanded = false;
            if (at > 0) timeline.endedAt = at;
            touch(timeline);
        }
    }

    private void collapseTimelines() { collapseTimelines(0); }

    /** 没有调用 ID 时按工具名配对：工具按调用顺序串行执行，所以先返回的结果对应最早那条未返回的调用 */
    private ToolStep findPendingByName(String name) {
        for (Block b : blocks) {
            if (!(b instanceof TimelineBlock)) continue;
            for (Step candidate : ((TimelineBlock) b).steps) {
                if (!(candidate instanceof ToolStep)) continue;
                ToolStep step = (ToolStep) candidate;
                if (!step.returned() && (step.name == null ? name == null : step.name.equals(name))) return step;
            }
        }
        return null;
    }

    private TimelineBlock owner(Step step) {
        for (int i = blocks.size() - 1; i >= 0; i--) {
            if (!(blocks.get(i) instanceof TimelineBlock)) continue;
            if (((TimelineBlock) blocks.get(i)).steps.contains(step)) return (TimelineBlock) blocks.get(i);
        }
        throw new IllegalStateException("工具步骤不属于任何时间轴");
    }

    /** 仍在进行中的矩阵卡（不一定在末尾：主 agent 可以在子 agent 运行期间继续调用工具）；没有就新开一张 */
    private AgentsBlock liveBoard() {
        for (int i = blocks.size() - 1; i >= 0; i--) {
            if (blocks.get(i) instanceof AgentsBlock && ((AgentsBlock) blocks.get(i)).live) return (AgentsBlock) blocks.get(i);
        }
        AgentsBlock board = new AgentsBlock();
        add(board);
        return board;
    }

    /** 新一轮开始：上一轮没等到 DONE 的子 agent 卡片定格（被中断的子任务不会再返回） */
    private void closeBoards() {
        for (Block b : blocks) {
            if (!(b instanceof AgentsBlock)) continue;
            AgentsBlock board = (AgentsBlock) b;
            if (!board.live) continue;
            board.live = false;
            for (AgentCell cell : board.cells.values()) {
                cell.running = false;
                cell.currentTool = null;
            }
            touch(board);
        }
    }

    private static void appendClipped(StringBuilder buffer, String text, int max) {
        buffer.append(text);
        if (buffer.length() > max) buffer.delete(0, buffer.length() - max);
    }

    private static String firstLine(String text) {
        int line = text.indexOf('\n');
        return line < 0 ? text : text.substring(0, line);
    }

    /** 调试与测试用：按类型列出块 */
    List<BlockKind> shape() {
        List<BlockKind> out = new ArrayList<BlockKind>();
        for (Block b : blocks) out.add(b.kind);
        return out;
    }

    Iterator<Block> iterator() { return blocks.iterator(); }
}
