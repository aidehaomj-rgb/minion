package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.google.gson.JsonObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.Assert.*;

/**
 * T14-A1：流恢复策略从 AgentLoop 原样搬出后的独立单测——假宿主即可驱动恢复逻辑，
 * 并核对 AgentLoop 留下的同签名委托与静态方法确实落到同一个实现上。
 */
public class StreamRecoveryPolicyTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 只做判定的实例方法不碰宿主，用一个没有宿主的策略实例即可。 */
    private static final StreamRecoveryPolicy STATELESS = new StreamRecoveryPolicy(null);

    /** 记录型模型客户端：只关心恢复逻辑对它下过的两条指令。 */
    private static final class RecordingLlm implements LlmClient {
        Boolean suppressImages;
        int maxTokensOverride;
        @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) {
            throw new UnsupportedOperationException();
        }
        @Override public String completeChat(List<Message> messages, String systemPrompt) { return ""; }
        @Override public void setSuppressImages(boolean suppress) { suppressImages = suppress; }
        @Override public void setMaxTokensOverride(int override) { maxTokensOverride = override; }
    }

    /** 假宿主：记下策略经宿主做过的每件事；压缩采纳的结果由测试指定。 */
    private static final class FakeHost implements RecoveryHost {
        final Session session;
        ContextManager contextManager;
        final RecordingLlm llm = new RecordingLlm();
        final List<String> warnings = new ArrayList<String>();
        final List<Message> appended = new ArrayList<Message>();
        final List<Boolean> compressing = new ArrayList<Boolean>();
        Consumer<Boolean> sink;
        int sinkCalls;
        boolean sinkValue;
        boolean lengthEscalationUsed;
        int defaultCap = 8192, escalated = 64000;
        List<Message> compacted;
        Boolean lastRecoveryFlag;
        boolean adopt = true;
        int adoptCalls, statsPushed, ticketDiscarded;
        FakeHost(String workDir) { session = Session.create(workDir, "m"); }
        @Override public Session session() { return session; }
        @Override public ContextManager contextManager() { return contextManager; }
        @Override public LlmClient llmClient() { return llm; }
        @Override public AgentUi ui() {
            return new AgentUi() { @Override public void onWarning(String message) { warnings.add(message); } };
        }
        @Override public void appendLive(Message message) { appended.add(message); }
        @Override public Consumer<Boolean> visionRejectionSink() { return sink; }
        @Override public int llmDefaultMaxTokensCap() { return defaultCap; }
        @Override public int llmEscalatedMaxTokens() { return escalated; }
        @Override public void markLengthEscalationUsed() { lengthEscalationUsed = true; }
        @Override public void notifyCompressing(boolean active) { compressing.add(active); }
        @Override public List<Message> compressSnapshot(List<Message> history, boolean recovery) {
            lastRecoveryFlag = recovery;
            return compacted;
        }
        @Override public boolean adoptCompaction(List<Message> before, List<Message> compacted) {
            adoptCalls++; return adopt;
        }
        @Override public void pushContextStats() { statsPushed++; }
        @Override public void discardCompactionTicket() { ticketDiscarded++; }
    }

    private FakeHost host() { return new FakeHost(tmp.getRoot().getPath()); }
    private static StreamRecoveryPolicy policy(FakeHost host) { return new StreamRecoveryPolicy(host); }
    private static LlmException error(LlmException.Type type, String message, int httpCode, String body) {
        return new LlmException(type, message, false, httpCode, body);
    }
    private static String longText() {
        char[] c = new char[40000]; Arrays.fill(c, '字'); return new String(c);
    }
    /** 一段足够长的历史 + 上下文管理器（估算 token 用），返回原历史的估算值。 */
    private static int withLongHistory(FakeHost h) {
        h.contextManager = new ContextManager(150000, 0.8, 10, h.llm, 0);
        for (int i = 0; i < 8; i++) h.session.messages.add(Message.user(longText()));
        h.compacted = new ArrayList<Message>(Arrays.asList(Message.user("压缩后的摘要")));
        return h.contextManager.estimate(h.session.messages);
    }

    // ---------- 静态判定 ----------

    @Test public void imageRejectionNeeds400AndKnownText() {
        assertTrue(StreamRecoveryPolicy.isImageRejection(error(LlmException.Type.BAD_REQUEST, "图片输入格式错误", 400, "")));
        assertTrue(StreamRecoveryPolicy.isImageRejection(error(LlmException.Type.BAD_REQUEST, "bad", 400, "{\"code\":1210}")));
        assertFalse(StreamRecoveryPolicy.isImageRejection(error(LlmException.Type.BAD_REQUEST, "图片输入格式错误", 500, "")));
        assertFalse(StreamRecoveryPolicy.isImageRejection(error(LlmException.Type.BAD_REQUEST, "other", 400, "")));
        assertFalse(StreamRecoveryPolicy.isImageRejection(null));
    }

    @Test public void overloadIs529OrOverloadedBody() {
        assertTrue(StreamRecoveryPolicy.isOverload(error(LlmException.Type.OTHER, "busy", 529, "")));
        assertTrue(StreamRecoveryPolicy.isOverload(error(LlmException.Type.OTHER, "upstream overloaded_error", 500, "")));
        assertFalse(StreamRecoveryPolicy.isOverload(error(LlmException.Type.OTHER, "boom", 500, "")));
        assertFalse(StreamRecoveryPolicy.isOverload(error(LlmException.Type.OTHER, "busy", 503, "")));
    }

    @Test public void contextOverflowRecognizesServerWordings() {
        assertTrue(STATELESS.isContextOverflow(error(LlmException.Type.BAD_REQUEST, "This model's maximum context length is 32768 tokens", 400, "")));
        assertTrue(STATELESS.isContextOverflow(error(LlmException.Type.BAD_REQUEST, "too large", 413, "请求体超过 token limit")));
        assertTrue(STATELESS.isContextOverflow(error(LlmException.Type.BAD_REQUEST, "上下文长度超限", 400, "")));
        assertFalse(STATELESS.isContextOverflow(error(LlmException.Type.BAD_REQUEST, "context length exceeded", 500, "")));
        assertFalse(STATELESS.isContextOverflow(error(LlmException.Type.BAD_REQUEST, "上下文", 400, "")));
        assertFalse(STATELESS.isContextOverflow(null));
    }

    @Test public void visibleTextIgnoresWhitespaceAndZeroWidth() {
        assertFalse(StreamRecoveryPolicy.hasVisibleText(""));
        assertFalse(StreamRecoveryPolicy.hasVisibleText(" \n\t\u200B\uFEFF"));
        assertTrue(StreamRecoveryPolicy.hasVisibleText("a"));
        assertFalse(StreamRecoveryPolicy.hasVisibleText(null));
    }

    @Test public void transientAndNoOutputStaySharedSemantics() {
        FakeHost h = host();
        LlmException limited = error(LlmException.Type.RATE_LIMIT, "slow down", 429, "");
        LlmException auth = error(LlmException.Type.AUTH, "no key", 401, "");
        assertEquals(TurnSemantics.transientFailure(limited), policy(h).isTransientError(limited));
        assertEquals(TurnSemantics.transientFailure(auth), policy(h).isTransientError(auth));
        assertTrue(policy(h).isTransientError(limited));
        assertFalse(policy(h).isTransientError(auth));
        StringBuilder content = new StringBuilder(" \uFEFF"), thinking = new StringBuilder("想了想");
        assertEquals(TurnSemantics.noOutput(content, thinking), policy(h).noOutputYet(content, thinking));
        assertFalse(policy(h).noOutputYet(content, thinking));
        assertTrue(policy(h).noOutputYet(new StringBuilder(), new StringBuilder()));
    }

    // ---------- 控制循环指纹与纠偏文案 ----------

    private static ToolCall call(String name, String arguments) {
        ToolCall c = new ToolCall(); c.name = name; c.arguments = arguments; return c;
    }

    @Test public void repeatedControlActionFingerprint() {
        assertEquals("AgentControl:status", StreamRecoveryPolicy.repeatedControlAction(call("AgentControl", "{\"action\":\"status\"}")));
        assertEquals("AgentControl:hooks_status", StreamRecoveryPolicy.repeatedControlAction(call("agentcontrol", "{\"action\":\"hooks_status\"}")));
        assertNull(StreamRecoveryPolicy.repeatedControlAction(call("AgentControl", "{\"action\":\"child_wait\",\"childId\":\"c1\"}")));
        String digest = StreamRecoveryPolicy.repeatedControlAction(call("AgentControl", "{\"action\":\"plan_steps\",\"steps\":[1]}"));
        assertEquals("AgentControl:plan_steps#" + StopGate.digest("{\"action\":\"plan_steps\",\"steps\":[1]}"), digest);
        assertEquals(digest, StreamRecoveryPolicy.repeatedControlAction(
                call("AgentControl", "{\"steps\":[1],\"action\":\"plan_steps\"}")));   // 键序不同、参数相同 → 同一指纹
        String other = StreamRecoveryPolicy.repeatedControlAction(
                call("AgentControl", "{\"action\":\"plan_steps\",\"steps\":[2]}"));   // 参数不同 → 不算重复
        assertFalse(digest.equals(other));
        assertEquals("AgentControl:malformed", StreamRecoveryPolicy.repeatedControlAction(call("AgentControl", "{not json")));
        String todo = StreamRecoveryPolicy.repeatedControlAction(call("TodoWrite", "{\"todos\":[{\"id\":1,\"done\":true}]}"));
        assertEquals(todo, StreamRecoveryPolicy.repeatedControlAction(call("TodoWrite", "{\"todos\":[{\"done\":true,\"id\":1}]}")));
        assertEquals("TodoWrite#{oops", StreamRecoveryPolicy.repeatedControlAction(call("TodoWrite", "{oops")));
        assertNull(StreamRecoveryPolicy.repeatedControlAction(call("Write", "{\"path\":\"a\"}")));
        assertNull(StreamRecoveryPolicy.repeatedControlAction(call(null, "{}")));
    }

    @Test public void recoveryHintsEscalateWithAttempts() {
        String soft = StreamRecoveryPolicy.buildNoActionRecoveryHint(1, true);
        assertTrue(soft.startsWith("/no_think\n[系统完成性检查] "));
        assertTrue(soft.contains("没有给出正文或工具调用"));
        String noThink = StreamRecoveryPolicy.buildNoActionRecoveryHint(1, false);
        assertTrue(noThink.startsWith("[系统完成性检查] 上一轮关闭思考后"));
        assertTrue(StreamRecoveryPolicy.buildNoActionRecoveryHint(3, true).contains("这是第 3 次纠偏"));
        assertTrue(StreamRecoveryPolicy.buildNoActionRecoveryHint(3, true).contains("禁止解释计划"));
        String malformed = StreamRecoveryPolicy.buildMalformedToolRecoveryHint(2);
        assertTrue(malformed.startsWith("/no_think\n[系统工具调用修复] 第 2 次"));
        assertTrue(malformed.contains("Write(mode=overwrite)"));
    }

    // ---------- 图片降级 ----------

    @Test public void imageRejectionRecoverySwitchesToTextAndNotifiesModel() {
        FakeHost h = host();
        h.sink = value -> { h.sinkCalls++; h.sinkValue = value; };
        h.session.messages.add(Message.user("看看这张图"));
        assertTrue(policy(h).recoverFromImageRejection());
        assertEquals(Boolean.TRUE, h.llm.suppressImages);
        assertEquals(1, h.sinkCalls);
        assertTrue(h.sinkValue);
        assertEquals(1, h.warnings.size());
        assertTrue(h.warnings.get(0).contains("纯文本模式"));
        assertEquals(1, h.appended.size());
        assertEquals(Message.Role.USER, h.appended.get(0).role);
        assertTrue(h.appended.get(0).content.contains("[系统提示]"));
    }

    @Test public void visionMarkerToleratesMissingOrThrowingSink() {
        FakeHost h = host();
        policy(h).markVisionUnsupported();                                   // 没有接收方
        assertEquals(0, h.sinkCalls);
        h.sink = value -> { throw new IllegalStateException("界面已关闭"); };
        policy(h).markVisionUnsupported();                                   // 接收方抛错不影响恢复
        assertFalse(policy(h).historyHasImages());
        Message withImage = Message.user("图");
        withImage.images = new ArrayList<ImagePart>(Collections.singletonList(new ImagePart()));
        h.session.messages.add(Message.assistant("回复"));
        assertFalse(policy(h).historyHasImages());
        h.session.messages.add(withImage);
        assertTrue(policy(h).historyHasImages());
    }

    @Test public void imageRequestErrorKeepsOriginalImageWhenModelRejectsVision() {
        FakeHost h = host();
        LlmException rejected = error(LlmException.Type.BAD_REQUEST, "image_url is invalid", 400, "");
        assertEquals("image_url is invalid", policy(h).imageRequestError(rejected));   // 历史里没有图：原样返回
        Message withImage = Message.user("图");
        withImage.images = new ArrayList<ImagePart>(Collections.singletonList(new ImagePart()));
        h.session.messages.add(withImage);
        String kept = policy(h).imageRequestError(rejected);
        assertTrue(kept.contains("原图已保留"));
        assertTrue(kept.endsWith("原错误: image_url is invalid"));
        assertEquals("boom", policy(h).imageRequestError(error(LlmException.Type.OTHER, "boom", 500, "")));
    }

    // ---------- 升档 ----------

    @Test public void escalationOnlyFromDefaultOutputTier() {
        FakeHost h = host();
        assertFalse(policy(h).escalateMaxTokens());                           // 无模型配置：保持原续写路径
        assertEquals(0, h.llm.maxTokensOverride);
        ModelConfig mc = new ModelConfig();
        mc.displayName = "test"; mc.modelName = "test-model";
        h.session.runtimeModelConfig = mc;
        assertTrue(policy(h).escalateMaxTokens());                            // 未配置输出档 → 按默认档升到 64000
        assertEquals(64000, h.llm.maxTokensOverride);
        assertTrue(h.lengthEscalationUsed);
        assertEquals(1, h.warnings.size());
        assertTrue(h.warnings.get(0).contains("max_tokens=64000"));
    }

    @Test public void explicitLargeOutputTierIsRespected() {
        FakeHost h = host();
        ModelConfig mc = new ModelConfig();
        mc.displayName = "test"; mc.modelName = "test-model"; mc.maxOutputTokens = 20000;
        h.session.runtimeModelConfig = mc;
        assertFalse(policy(h).escalateMaxTokens());
        assertEquals(0, h.llm.maxTokensOverride);
        assertFalse(h.lengthEscalationUsed);
        assertTrue(h.warnings.isEmpty());
    }

    @Test public void escalationNeverExceedsHardCeiling() {
        FakeHost h = host();
        ModelConfig mc = new ModelConfig();
        mc.displayName = "test"; mc.modelName = "test-model"; mc.maxOutputTokens = 60000;
        h.session.runtimeModelConfig = mc;
        h.defaultCap = 65536; h.escalated = 999999;
        assertTrue(policy(h).escalateMaxTokens());
        assertEquals(65536, h.llm.maxTokensOverride);
    }

    // ---------- 上下文超限 / 空响应 / 长上下文空转 ----------

    @Test public void overflowRecoveryCompactsOnceAndLearnsTheRealLimit() {
        FakeHost h = host();
        assertFalse(policy(h).recoverFromContextOverflow(0));                 // 没有上下文管理器：不恢复
        int before = withLongHistory(h);
        assertTrue(policy(h).recoverFromContextOverflow(0));
        assertEquals(Boolean.TRUE, h.lastRecoveryFlag);                       // 走恢复压缩
        assertEquals(h.contextManager.maxTokens(), h.session.observedContextLimit);   // 记下学习后的真实窗口
        assertTrue(h.session.observedContextLimit >= 8192);
        assertEquals(Arrays.asList(true, false), h.compressing);              // 压缩提示先开后关
        assertEquals(1, h.adoptCalls);
        assertEquals(1, h.statsPushed);
        assertEquals(1, h.ticketDiscarded);                                   // finally 里丢弃围栏票
        assertTrue(h.warnings.get(h.warnings.size() - 1).contains("强制压缩完成"));
        assertTrue(before > h.contextManager.estimate(h.compacted));
    }

    @Test public void overflowRecoveryGivesUpWhenCompactionFreesNothing() {
        FakeHost h = host();
        withLongHistory(h);
        h.compacted = new ArrayList<Message>(h.session.messages);            // 压缩没减少
        assertFalse(policy(h).recoverFromContextOverflow(0));
        assertEquals(0, h.adoptCalls);
        assertEquals(0, h.statsPushed);
        assertEquals(Arrays.asList(true, false), h.compressing);
        assertEquals(1, h.ticketDiscarded);
        assertTrue(h.warnings.get(h.warnings.size() - 1).contains("无法自动恢复"));
        h.compacted = new ArrayList<Message>(Arrays.asList(Message.user("短")));
        h.adopt = false;                                                     // 压缩成功但采纳被围栏否决
        assertFalse(policy(h).recoverFromContextOverflow(1));
        assertEquals(2, h.ticketDiscarded);
    }

    @Test public void overflowRecoveryIsCappedAtTwoAttempts() {
        FakeHost h = host();
        withLongHistory(h);
        assertFalse(policy(h).recoverFromContextOverflow(2));
        assertNull(h.lastRecoveryFlag);
        assertTrue(h.compressing.isEmpty());
    }

    @Test public void silentResponseRecoveryCompactsAndReports() {
        FakeHost h = host();
        int before = withLongHistory(h);
        assertTrue(policy(h).recoverFromSilentResponses("连续返回空响应"));
        assertEquals(Boolean.TRUE, h.lastRecoveryFlag);
        assertEquals(1, h.statsPushed);
        assertEquals(1, h.ticketDiscarded);
        assertEquals(Arrays.asList(true, false), h.compressing);
        assertTrue(h.warnings.get(0).startsWith("模型连续返回空响应，正在强制压缩上下文"));
        assertTrue(h.warnings.get(0).contains(String.valueOf(before)));
        assertTrue(h.warnings.get(1).contains("空响应恢复压缩完成"));
    }

    @Test public void silentResponseRecoveryFailsClosedWhenCompactionIsRejected() {
        FakeHost h = host();
        withLongHistory(h);
        h.adopt = false;
        assertFalse(policy(h).recoverFromSilentResponses("超时"));
        assertEquals(0, h.statsPushed);
        assertEquals(1, h.ticketDiscarded);
        assertEquals(Arrays.asList(true, false), h.compressing);
        assertTrue(h.warnings.get(h.warnings.size() - 1).contains("未成功"));
    }

    @Test public void silentResponseRecoveryWithoutContextManagerGivesUpCleanly() {
        FakeHost h = host();                                                   // 没有上下文管理器：既估计不了也压缩不了
        assertFalse(policy(h).recoverFromSilentResponses("超时"));
        assertTrue(h.warnings.toString(), h.warnings.isEmpty());
        assertTrue(h.compressing.toString(), h.compressing.isEmpty());
    }

    @Test public void stalledRecoveryNeedsALongContext() {
        FakeHost h = host();
        assertFalse(policy(h).compressStalledLongContext());                 // 没有上下文管理器
        h.contextManager = new ContextManager(150000, 0.8, 10, h.llm, 0);
        h.session.messages.add(Message.user(longText()));
        assertFalse(policy(h).compressStalledLongContext());                 // 不到 131072 token：不是这条路径的事
        assertNull(h.lastRecoveryFlag);
        assertTrue(h.compressing.isEmpty());
    }

    @Test public void stalledRecoveryTidiesOldHistoryWithRecoveryFlagOff() {
        FakeHost h = host();
        withLongHistory(h);
        h.session.messages.add(Message.taskControl("[任务] 继续"));
        assertTrue(policy(h).compressStalledLongContext());
        assertEquals(Boolean.FALSE, h.lastRecoveryFlag);                     // 整理旧历史，不是恢复压缩
        assertEquals(1, h.statsPushed);
        assertEquals(1, h.ticketDiscarded);
        assertEquals(Arrays.asList(true, false), h.compressing);
        assertTrue(h.warnings.get(0).contains("只规划不执行"));
        h.adopt = false;
        assertFalse(policy(h).compressStalledLongContext());
        assertEquals(2, h.ticketDiscarded);
    }

    // ---------- 委托等价 ----------

    private static final String[][] DELEGATES = {
            {"isImageRejection", "static"}, {"historyHasImages", "instance"}, {"recoverFromImageRejection", "instance"},
            {"isOverload", "static"}, {"escalateMaxTokens", "instance"}, {"isTransientError", "instance"},
            {"isContextOverflow", "instance"}, {"recoverFromContextOverflow", "instance"}, {"noOutputYet", "instance"},
            {"recoverFromSilentResponses", "instance"}, {"compressStalledLongContext", "instance"},
            {"hasVisibleText", "static"}, {"repeatedControlAction", "static"}, {"buildNoActionRecoveryHint", "static"},
            {"buildMalformedToolRecoveryHint", "static"}, {"imageRequestError", "instance"},
    };

    @Test public void agentLoopKeepsEveryDelegateWithSameStaticnessAndVisibility() {
        int found = 0;
        for (Method m : AgentLoop.class.getDeclaredMethods()) {
            for (String[] d : DELEGATES) {
                if (!d[0].equals(m.getName())) continue;
                found++;
                assertEquals(d[0], "static".equals(d[1]), Modifier.isStatic(m.getModifiers()));
                // 五个静态方法原本就是包内可见（同包其他类在调用），其余为 private；都没有变成公开 API
                if ("static".equals(d[1]) && !"isOverload".equals(d[0]))
                    assertEquals(d[0], 0, m.getModifiers() & (Modifier.PUBLIC | Modifier.PRIVATE | Modifier.PROTECTED));
                else
                    assertTrue(d[0], Modifier.isPrivate(m.getModifiers()));
                assertEquals(d[0], Modifier.isStatic(m.getModifiers()),
                        Modifier.isStatic(policyMethod(m.getName()).getModifiers()));
            }
        }
        assertEquals(DELEGATES.length, found);                               // 16 个委托一个不少、一个不多
    }

    private static Method policyMethod(String name) {
        for (Method m : StreamRecoveryPolicy.class.getDeclaredMethods())
            if (m.getName().equals(name)) return m;
        throw new AssertionError("策略类里没有 " + name);
    }

    @Test public void agentLoopDelegatesReachThePolicy() throws Exception {
        LlmException overflow = error(LlmException.Type.BAD_REQUEST, "context length exceeded", 400, "");
        assertEquals(STATELESS.isContextOverflow(overflow), invoke("isContextOverflow", overflow));
        assertEquals(STATELESS.isTransientError(overflow), invoke("isTransientError", overflow));
        assertEquals(StreamRecoveryPolicy.isOverload(overflow), invoke("isOverload", overflow));
        assertEquals(StreamRecoveryPolicy.isImageRejection(overflow), invoke("isImageRejection", overflow));
        assertEquals(StreamRecoveryPolicy.hasVisibleText("x"), invoke("hasVisibleText", CharSequence.class, "x"));
        String call = "{\"action\":\"status\"}";
        ToolCall c = call("AgentControl", call);
        String direct = StreamRecoveryPolicy.repeatedControlAction(c), viaLoop = (String) invoke("repeatedControlAction", c);
        assertEquals(direct, viaLoop);
        assertEquals(StreamRecoveryPolicy.buildNoActionRecoveryHint(2, false), invoke("buildNoActionRecoveryHint", 2, false));
        assertEquals(StreamRecoveryPolicy.buildMalformedToolRecoveryHint(1), invoke("buildMalformedToolRecoveryHint", 1));
    }

    /** 在真实 AgentLoop 上调用私有方法：静态的不需要实例，实例的用最小可运行的循环。 */
    private Object invoke(String name, Object... args) throws Exception {
        return invoke(name, null, args);
    }

    private Object invoke(String name, Class<?> firstType, Object... args) throws Exception {
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            if (i == 0 && firstType != null) { types[i] = firstType; continue; }
            types[i] = args[i] instanceof LlmException ? LlmException.class
                    : args[i] instanceof ToolCall ? ToolCall.class
                    : args[i] instanceof Integer ? int.class
                    : args[i] instanceof Boolean ? boolean.class
                    : args[i] instanceof String ? String.class : Object.class;
        }
        Method m = AgentLoop.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(Modifier.isStatic(m.getModifiers()) ? null : minimalLoop(), args);
    }

    private AgentLoop minimalLoop() {
        Session s = Session.create(tmp.getRoot().getPath(), "m");
        Config config = Config.load(tmp.getRoot().toPath());
        return new AgentLoop(new FakeLlmClient(), new ToolRegistry(),
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(), null, new Workspace(tmp.getRoot().getPath()), s);
    }
}
