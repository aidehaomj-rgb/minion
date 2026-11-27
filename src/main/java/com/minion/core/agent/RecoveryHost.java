package com.minion.core.agent;

import com.minion.core.context.ContextManager;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;

import java.util.List;

/** 流恢复策略的宿主面（路线图 T14-A1 / 第三批 A1）：只暴露恢复逻辑真正用得到的协作面。
 *  AgentLoop 以包内匿名类实现，私有成员不出类；StreamRecoveryPolicy 只持有本接口，依赖单向。 */
interface RecoveryHost {
    Session session();
    ContextManager contextManager();
    LlmClient llmClient();
    AgentUi ui();
    void appendLive(Message message);
    java.util.function.Consumer<Boolean> visionRejectionSink();
    int llmDefaultMaxTokensCap();
    int llmEscalatedMaxTokens();
    void markLengthEscalationUsed();
    void notifyCompressing(boolean active);
    List<Message> compressSnapshot(List<Message> history, boolean recovery);
    boolean adoptCompaction(List<Message> before, List<Message> compacted);
    void pushContextStats();
    void discardCompactionTicket();
}
