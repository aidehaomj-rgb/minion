package com.minion.core.llm;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Lazily routes internal side queries to separately configured models.
 * The primary client remains responsible for the main Agent conversation. Role views share
 * this owner's lifecycle: closing a view is a no-op, closing the router closes every client.
 */
public final class RoleRoutedLlmClient implements LlmClient {
    public static final String TITLE = "title";
    public static final String COMPACTION = "compaction";
    public static final String REVIEW = "review";

    public interface RoleFactory { LlmClient create(); }

    private final LlmClient primary;
    private final Map<String, RoleFactory> routes;
    private final ConcurrentMap<String, LlmClient> clients =
            new ConcurrentHashMap<String, LlmClient>();
    private final Object creationLock = new Object();
    private volatile boolean closed;
    private volatile boolean suppressImages;
    private volatile int maxTokensOverride;

    public RoleRoutedLlmClient(LlmClient primary, Map<String, RoleFactory> routes) {
        if (primary == null) throw new IllegalArgumentException("primary client is required");
        this.primary = primary;
        this.routes = routes == null ? new LinkedHashMap<String, RoleFactory>()
                : new LinkedHashMap<String, RoleFactory>(routes);
    }

    @Override public LlmClient forRole(String role) {
        return role != null && routes.containsKey(role) ? new RoleView(this, role) : this;
    }

    @Override public String providerName() { return primary.providerName(); }

    /** Package-visible for integration assertions; does not instantiate a lazy role. */
    int instantiatedRoleCount() { return clients.size(); }

    private LlmClient roleClient(String role) {
        LlmClient existing = clients.get(role);
        if (existing != null) return existing;
        if (closed) return primary;
        RoleFactory factory = routes.get(role);
        if (factory == null) return primary;
        synchronized (creationLock) {
            existing = clients.get(role);
            if (existing != null) return existing;
            if (closed) return primary;
            try {
                LlmClient created = factory.create();
                if (created == null) throw new IllegalStateException("empty role client");
                created.setSuppressImages(suppressImages);
                created.setMaxTokensOverride(maxTokensOverride);
                clients.put(role, created);
                return created;
            } catch (RuntimeException failure) {
                DiagnosticLog.warn("model-role", "role=" + role + " 初始化失败，回退主模型: "
                        + failure.getClass().getSimpleName());
                return primary;
            }
        }
    }

    private void cancelRole(String role) {
        LlmClient existing = clients.get(role);
        if (existing != null) existing.cancel();
        else primary.cancel();
    }

    private void cancelStopReview(String role, Thread owner) {
        LlmClient existing = clients.get(role);
        if (existing != null) existing.cancelStopReview(owner);
        else primary.cancelStopReview(owner);
    }

    private void cancelStreamOf(String role, Thread owner) {
        LlmClient existing = clients.get(role);
        if (existing != null) existing.cancelStreamOf(owner);
        else primary.cancelStreamOf(owner);
    }

    @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                     StreamHandler handler) throws LlmException {
        primary.streamChat(messages, tools, handler);
    }
    @Override public void streamChatWithoutThinking(List<Message> messages, List<JsonObject> tools,
                                                    StreamHandler handler) throws LlmException {
        primary.streamChatWithoutThinking(messages, tools, handler);
    }
    @Override public void streamChatForAction(List<Message> messages, List<JsonObject> tools,
                                              StreamHandler handler) throws LlmException {
        primary.streamChatForAction(messages, tools, handler);
    }
    @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
        return primary.completeChat(messages, systemPrompt);
    }
    @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens,
                                          long timeoutMillis) throws LlmException {
        return primary.quickComplete(messages, systemPrompt, maxTokens, timeoutMillis);
    }
    @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
        return primary.reviewStop(input, systemPrompt);
    }
    @Override public void cancelStopReview(Thread owner) { primary.cancelStopReview(owner); }
    @Override public void cancelStreamOf(Thread owner) { primary.cancelStreamOf(owner); }
    @Override public void cancel() {
        primary.cancel();
        for (LlmClient client : clients.values()) client.cancel();
    }
    @Override public void setSuppressImages(boolean suppress) {
        suppressImages = suppress;
        primary.setSuppressImages(suppress);
        for (LlmClient client : clients.values()) client.setSuppressImages(suppress);
    }
    @Override public void setMaxTokensOverride(int override) {
        maxTokensOverride = override;
        primary.setMaxTokensOverride(override);
        for (LlmClient client : clients.values()) client.setMaxTokensOverride(override);
    }
    /** 组合 A P0-2：推理力度覆盖只给主对话客户端——标题 / 压缩 / 核验这些角色客户端沿用各自的模型配置 */
    @Override public void setReasoningEffortOverride(String effort) {
        primary.setReasoningEffortOverride(effort);
    }
    @Override public void close() {
        List<LlmClient> snapshot;
        synchronized (creationLock) {
            if (closed) return;
            closed = true;
            snapshot = new ArrayList<LlmClient>(clients.values());
            clients.clear();
        }
        primary.close();
        for (LlmClient client : snapshot) {
            try { client.close(); }
            catch (RuntimeException failure) {
                DiagnosticLog.warn("model-role", "关闭角色客户端失败: " + failure.getClass().getSimpleName());
            }
        }
    }

    private static final class RoleView implements LlmClient {
        private final RoleRoutedLlmClient owner;
        private final String role;
        private RoleView(RoleRoutedLlmClient owner, String role) { this.owner = owner; this.role = role; }
        private LlmClient client() { return owner.roleClient(role); }
        @Override public LlmClient forRole(String requested) {
            return role.equals(requested) ? this : owner.forRole(requested);
        }
        @Override public String providerName() { return client().providerName(); }
        @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                         StreamHandler handler) throws LlmException {
            client().streamChat(messages, tools, handler);
        }
        @Override public void streamChatWithoutThinking(List<Message> messages, List<JsonObject> tools,
                                                        StreamHandler handler) throws LlmException {
            client().streamChatWithoutThinking(messages, tools, handler);
        }
        @Override public void streamChatForAction(List<Message> messages, List<JsonObject> tools,
                                                  StreamHandler handler) throws LlmException {
            client().streamChatForAction(messages, tools, handler);
        }
        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return client().completeChat(messages, systemPrompt);
        }
        @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens,
                                              long timeoutMillis) throws LlmException {
            return client().quickComplete(messages, systemPrompt, maxTokens, timeoutMillis);
        }
        @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
            return client().reviewStop(input, systemPrompt);
        }
        @Override public void cancelStopReview(Thread thread) { owner.cancelStopReview(role, thread); }
        @Override public void cancelStreamOf(Thread thread) { owner.cancelStreamOf(role, thread); }
        @Override public void cancel() { owner.cancelRole(role); }
        @Override public void setSuppressImages(boolean suppress) { client().setSuppressImages(suppress); }
        @Override public void setMaxTokensOverride(int override) { client().setMaxTokensOverride(override); }
        @Override public void close() { /* Owned by the parent session router. */ }
    }
}
