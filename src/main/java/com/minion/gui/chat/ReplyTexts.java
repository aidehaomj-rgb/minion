package com.minion.gui.chat;

import com.minion.core.agent.AgentLoop;
import com.minion.core.llm.Message;
import com.minion.gui.session.SessionHandle;

/**
 * 显示正文与会话里保存的消息对齐用的取数工具。
 *
 * <p>聊天气泡的正文是流式增量拼起来的（{@code TranscriptModel.content} 里 {@code pendingReply.text += delta}）。
 * 增量一旦重复、丢失或错位（重试、长回复续接、工具轮之间切换都可能），界面上的正文就会和会话里存的对不上：
 * 表格行被并/拆，渲染成多列错位的畸形表格，而会话里的消息是完整的。
 * 定稿后用这里取到的最终消息回填一次，界面与会话/重启后的重放就一致了。</p>
 */
final class ReplyTexts {
    private ReplyTexts() { }

    /** 会话里最后一条有正文的 assistant 消息 = 本轮最终回复的真源；去掉完成标记与界面单独展示的完成时间行 */
    static String lastAssistantBody(SessionHandle handle) {
        if (handle == null || handle.session == null || handle.session.messages == null) return null;
        java.util.List<Message> messages = handle.session.messages;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            if (message == null || message.role != Message.Role.ASSISTANT || message.content == null) continue;
            String body = stripCompletion(message.content);
            if (!body.trim().isEmpty()) return body;
        }
        return null;
    }

    /** 完成标记与“完成时间：…”行在界面上由统计行单独展示，不能留在正文里 */
    static String stripCompletion(String content) {
        String s = content;
        int marker = s.lastIndexOf(AgentLoop.TASK_COMPLETE_MARKER);
        if (marker >= 0) s = s.substring(0, marker);
        String[] lines = s.split("\n", -1);
        int end = lines.length;
        while (end > 0 && lines[end - 1].trim().isEmpty()) end--;
        if (end > 0 && lines[end - 1].trim().startsWith("完成时间：")) end--;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < end; i++) {
            if (i > 0) out.append('\n');
            out.append(lines[i]);
        }
        return out.toString();
    }
}
