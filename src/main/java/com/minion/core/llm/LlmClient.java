package com.minion.core.llm;

import com.google.gson.JsonObject;

import java.util.List;

public interface LlmClient {
    /** 流式对话；handler 回调在调用线程。tools 为空列表/null 表示不带工具。 */
    void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
            throws LlmException;

    /** 恢复请求专用：临时关闭模型思考，强制产出正文/工具动作；默认实现保持兼容。 */
    default void streamChatWithoutThinking(List<Message> messages, List<JsonObject> tools,
                                           StreamHandler handler) throws LlmException {
        streamChat(messages, tools, handler);
    }

    /** 连续只说计划时的动作恢复；仅模型选择工具，不绕过工具确认与权限检查。 */
    default void streamChatForAction(List<Message> messages, List<JsonObject> tools,
                                     StreamHandler handler) throws LlmException {
        streamChatWithoutThinking(messages, tools, handler);
    }

    /** 非流式对话（压缩等内部请求），返回 content */
    String completeChat(List<Message> messages, String systemPrompt) throws LlmException;

    /** 预算化短问答（路线图 T16 意图守卫用）：关闭思考、限制输出、硬超时。默认实现只保证不超时
     *  （独立线程限时等待 completeChat），不保证 max_tokens 与思考开关；真实网络实现应覆写为
     *  非流式短调用。超时抛 LlmException(TIMEOUT)，调用方按“没有结论”处理，绝不阻塞主流程。 */
    default String quickComplete(List<Message> messages, String systemPrompt, int maxTokens, long timeoutMillis)
            throws LlmException {
        return QuickComplete.bounded(this, messages, systemPrompt, maxTokens, timeoutMillis);
    }

    /** 无工具、独立的拟结束核验；实际网络实现须限定该请求的时间与输出。 */
    default StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
        java.util.List<Message> request=java.util.Collections.singletonList(Message.user(input));
        String text=completeChat(request,systemPrompt);
        return new StopReviewResponse(text,Usage.estimate(request,text));
    }

    /** 只取消指定线程发起的结束检查，不影响共享客户端上的其他请求。 */
    default void cancelStopReview(Thread owner) { }

    /** 只取消指定线程当前在飞的主模型流式请求，不影响共享客户端上的子 Agent 等其他并发请求。
     *  默认实现为 no-op：不支持按线程定向取消时，宁可让当前流在下一安全点自然结束读引导，绝不回落全局
     *  {@link #cancel()} 误伤其它线程的流；只有支持按线程定向取消的实现类才覆写。 */
    default void cancelStreamOf(Thread owner) { }

    /** 返回指定内部角色使用的视图。普通客户端不区分角色，保持原行为。 */
    default LlmClient forRole(String role) { return this; }

    /** 模型供应商标识（如 deepseek / qwen / sfm-agent）；不支持报告的实现返回 null。 */
    default String providerName() { return null; }

    /** 中断进行中的请求（Ctrl+C / 用户打断） */
    default void cancel() { }

    /** 运行期图片抑制（上游拒绝图片输入时的自愈）：true 时后续请求把历史图片全部降级为纯文本。
     *  默认空实现——不支持视觉协议的客户端可忽略。 */
    default void setSuppressImages(boolean suppress) { }

    /** §1.4 长度升档：临时覆盖 max_tokens（正数生效，0=恢复配置值）；不支持升档的客户端可忽略 */
    default void setMaxTokensOverride(int override) { }

    /** 组合 A P0-2：会话级推理力度覆盖（low|medium|high|xhigh|max；null / 空串 = 继承模型配置）。
     *  只影响之后发出的请求，不打断在途的流；不支持该字段的客户端可忽略。 */
    default void setReasoningEffortOverride(String effort) { }

    /** 释放底层资源（HTTP 连接池/线程）；默认无操作。关闭后不可再发起请求 */
    default void close() { }
}
