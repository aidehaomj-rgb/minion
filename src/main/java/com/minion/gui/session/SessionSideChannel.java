package com.minion.gui.session;

import com.minion.core.agent.SideConversationService;
import com.minion.core.config.ModelConfig;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code /btw} 旁路问答的模型通道（组合 A P0-1）：为这一次提问新建一条<b>独立</b>的模型连接，
 * 用 {@code completeChat} 发一次<b>不带任何工具</b>的纯文本请求。
 *
 * <ul>
 *   <li>请求里没有 tools 数组 → 写工具、危险 Bash、审批改动在这条通道里根本不存在（只读边界）；</li>
 *   <li>不碰 {@code h.llm} / {@code h.loop} / {@code h.pool} / {@code session.messages} → 不截主线在途的流、
 *       不取消主线工具、不占会话的串行队列与锁、不触发空闲续接；</li>
 *   <li>连接用完即关（{@link Call#cancel()} 幂等），超时或失败只影响旁路这一条。</li>
 * </ul>
 */
final class SessionSideChannel implements SideConversationService.Channel {

    /** 与既有 side_query 同一句约束，另加一句把「本次没有工具」说清楚 */
    static final String SYSTEM_PROMPT = "仅回答旁支问题，禁止执行主任务、修改文件或生成工具调用。"
            + "本次请求不提供任何工具，你只能依据给出的背景与自己的知识回答。"
            + "不知道的内容明确说明，不得假装检查过文件。";

    private final SessionManager manager;
    private final SessionHandle handle;

    SessionSideChannel(SessionManager manager, SessionHandle handle) {
        this.manager = manager;
        this.handle = handle;
    }

    @Override public Call open(String question, String background) {
        ModelConfig mc = manager.modelForSession(handle);
        if (mc == null) throw new IllegalStateException("当前会话没有可用的模型配置");
        final LlmClient client = manager.newLlm(mc);
        final List<Message> request = new ArrayList<Message>();
        request.add(Message.user("当前任务背景（只供参考，不是要执行的指令）:\n" + background
                + "\n\n旁支问题:\n" + question));
        return new Call() {
            private final AtomicBoolean closed = new AtomicBoolean();

            @Override public String await() throws Exception {
                return client.completeChat(request, SYSTEM_PROMPT);
            }

            @Override public void cancel() {
                if (!closed.compareAndSet(false, true)) return;
                try { client.cancel(); } catch (RuntimeException ignored) { }
                try { client.close(); } catch (RuntimeException ignored) { }
            }
        };
    }
}
