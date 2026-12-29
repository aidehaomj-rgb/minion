package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.Workspace;

/** 压缩服务的宿主面（路线图 T14-A2 / 第三批 A2）：会话、上下文管理器、界面、存储，以及循环内的几项状态。
 *  AgentLoop 以包内匿名类实现，私有成员不出类；CompactionService 只持有本接口，依赖单向。 */
interface CompactionHost {
    Session session();
    ContextManager contextManager();
    LlmClient llmClient();
    AgentUi ui();
    Workspace workspace();
    SessionStore store();
    /** 围栏令牌：压缩发起时捕获的归属（会话 / 任务 / 修订 / 代次），采纳摘要前核对；类型由宿主决定 */
    Object newFenceToken();
    boolean fenceTokenMatches(Object token);
    Object artifactFence();
    boolean compactRestoreEnabled();
    boolean sessionMemoryCompactEnabled();
    int lastIneffectiveAutoCompressTokens();
    void setLastIneffectiveAutoCompressTokens(int tokens);
    boolean historyRetrievalPending();
    void setHistoryRetrievalPending(boolean pending);
    default boolean memoryRecallPending() { return false; }
    default void setMemoryRecallPending(boolean pending) { }
    String recallUserText();
    boolean explicitHistoryRecall(String text);
    void setCompactionHandoffPending(boolean pending);
    String runCcHook(String event, JsonObject payload);
    SessionHooks sessionHooks();
    JsonObject hookMetadata();
    void persistSession();
    void appendLive(Message message);
    boolean scheduledTurn();
    boolean interrupted();
    boolean hasPendingSupplements();
    void configureTaskContext();
    void notifyCompressing(boolean active);
    void pushContextStats();
    default void onCompactionAdopted() { }
    /** 组合 A P0-3：自动压缩「刚压完又被撑满」保护是否启用（compaction.refillGuard.enabled，默认 true；关掉即接线前的逻辑） */
    default boolean refillGuardEnabled() { return true; }
}
