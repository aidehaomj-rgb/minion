package com.minion.core.context;

import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** context.preservePrefixCache（2026-12-07）：已发出去的历史逐字节不变、只追加；同一份历史一轮内只投影一次 */
public class ContextManagerPrefixCacheTest {
    /** >1000 字：旧模式在后面出现相同输出时，会改写前面那一条 */
    private static final String REPEATED_OUTPUT = repeat('x', 1500);
    /** 介于旧限额 4000 与当前限额 12000 之间：旧模式下消息一变成“旧”就被截短 */
    private static final String LONG_OUTPUT = repeat('y', 6000);
    /** 介于旧限额 1500 与当前限额 6000 之间 */
    private static final String LONG_REASONING = repeat('r', 3000);
    /** 超过旧参数限额 3000：旧模式下会被换成占位 JSON */
    private static final String LONG_ARGUMENTS = "{\"path\":\"" + repeat('p', 5000) + "\"}";

    @Test public void legacyProjectionRewritesHistoryThatWasAlreadySent() {
        // 对照组：旧模式下后面加了消息，前面已经发出去的投影会被改写（前缀缓存从这里断掉）
        assertTrue(rewrittenPrefix(projectAll(legacy())));
    }

    @Test public void preserveProjectionKeepsSentHistoryByteIdentical() {
        List<List<Message>> projections = projectAll(preserving());
        assertFalse("已发出去的历史不应再被改写: " + firstRewrite(projections), rewrittenPrefix(projections));
        List<Message> last = projections.get(4);
        assertEquals("长工具输出不再因为变成“旧消息”被截短", LONG_OUTPUT, last.get(2).content);
        assertEquals("长思考保留", LONG_REASONING, last.get(1).reasoningContent);
        assertEquals("长参数保留", LONG_ARGUMENTS, last.get(1).toolCalls.get(0).arguments);
        assertEquals("图片保留", 1, last.get(0).images.size());
    }

    @Test public void preserveModeKeepsEveryAgentControlExchange() {
        List<List<Message>> preserving = projectAll(preserving());
        assertEquals("协调结果要回给模型：3 次都保留", 3, countToolResults(preserving.get(4), "AgentControl"));
        List<List<Message>> legacy = projectAll(legacy());
        assertEquals("旧模式只留最近 2 次（对照）", 2, countToolResults(legacy.get(4), "AgentControl"));
    }

    @Test public void internalControlsAreStillHiddenAndPairsStayComplete() {
        ContextManager cm = preserving();
        List<Message> projected = cm.prepareForRequest(controlHistory());
        assertEquals(2, projected.size());   // 只带控制调用的 assistant 与它的结果都不进请求
        assertEquals("开始", projected.get(0).content);
        assertEquals("继续", projected.get(1).content);
    }

    @Test public void unchangedHistoryIsProjectedOncePerRound() {
        ContextManager cm = preserving();
        List<Message> history = simpleHistory();
        for (int i = 0; i < 5; i++) cm.prepareForRequest(history);
        cm.estimate(history);
        cm.shouldCompress(history);
        assertEquals("历史没变：estimate / shouldCompress / 建请求共用同一份投影", 1, cm.projectionComputations());
        history.add(Message.realUser("继续"));
        cm.prepareForRequest(history);
        assertEquals("历史变了才重新投影", 2, cm.projectionComputations());
        cm.clearObservedRequestTokens();   // 调用方改写过本地历史
        cm.prepareForRequest(history);
        assertEquals(3, cm.projectionComputations());
    }

    @Test public void cachedProjectionHandsOutIndependentCopies() {
        ContextManager cm = preserving();
        List<Message> history = simpleHistory();
        List<Message> first = cm.prepareForRequest(history);
        String original = first.get(0).content;
        first.get(0).content = "被调用方改坏了";
        first.clear();
        assertEquals(original, cm.prepareForRequest(history).get(0).content);
        assertEquals(1, cm.projectionComputations());
    }

    @Test public void inPlaceContentReplacementIsNotHiddenByTheCache() {
        ContextManager cm = preserving();
        List<Message> history = simpleHistory();
        cm.prepareForRequest(history);
        history.get(1).content = "更新后的工具结果";
        List<Message> projected = cm.prepareForRequest(history);
        assertEquals("原地替换的内容要照常发出去", "更新后的工具结果", projected.get(1).content);
    }

    @Test public void childPreservedControlsArePartOfTheCacheKey() {
        ContextManager cm = preserving();
        List<Message> history = controlHistory();
        List<Message> root = cm.prepareForRequest(history);
        List<Message> child = cm.prepareForRequest(history, java.util.Collections.singleton("TodoWrite"));
        assertEquals("根请求隐藏内部控制", 2, root.size());
        assertEquals("子 Agent 把 TodoWrite 当真实工具用：调用与结果都保留", 4, child.size());
        assertEquals(2, cm.projectionComputations());
        cm.prepareForRequest(history, java.util.Collections.singleton("TodoWrite"));
        assertEquals("同一个保留集合再次命中缓存", 2, cm.projectionComputations());
    }

    /** 2026-12-09 审计 P1 #9：恢复轮的一次性收紧（结束核验失败 / 连续被拒后的下一个请求）在前缀稳定模式下不生效——
     *  改截断上限等于把整段历史按新上限重新投影，收紧的那个请求和它后面回到正常档位的请求都吃不到前缀缓存。
     *  用户自己设的档位照常生效；旧模式下收紧照旧生效。 */
    @Test public void aTransientCompactRecoveryDoesNotRewriteTheSentPrefix() {
        List<Message> history = new ArrayList<Message>();
        history.add(Message.realUser("读取文件"));
        history.add(assistant(null, null, null, call("read-1", "Read", "{\"path\":\"a.txt\"}")));
        history.add(Message.toolResult("read-1", "Read", repeat('z', 9000)));   // 介于收紧上限 6000 与当前上限 12000 之间

        ContextManager cm = preserving();
        cm.setRequestProfile("balanced");
        assertEquals(9000, cm.prepareForRequest(history).get(2).content.length());
        cm.setRequestProfile(true, "balanced");
        assertEquals("前缀稳定模式下，已发历史的投影不变", repeat('z', 9000),
                cm.prepareForRequest(history).get(2).content);
        cm.setRequestProfile(false, "balanced");
        assertEquals(repeat('z', 9000), cm.prepareForRequest(history).get(2).content);
        cm.setRequestProfile("compact");
        assertTrue("用户自己设的 compact 档位照常生效",
                cm.prepareForRequest(history).get(2).content.length() < 9000);

        ContextManager legacy = legacy();
        legacy.setRequestProfile("balanced");
        assertEquals(9000, legacy.prepareForRequest(history).get(2).content.length());
        legacy.setRequestProfile(true, "balanced");
        assertTrue("旧模式：恢复轮的收紧照旧生效", legacy.prepareForRequest(history).get(2).content.length() < 9000);
        legacy.setRequestProfile(false, "balanced");
        assertEquals(9000, legacy.prepareForRequest(history).get(2).content.length());
    }

    // ==================== 场景 ====================

    private static ContextManager legacy() {
        return new ContextManager(1000000, 0.9, 50, new FakeLlmClient(), 0);
    }

    private static ContextManager preserving() {
        ContextManager cm = legacy();
        cm.setPreservePrefixCache(true);
        return cm;
    }

    /** 一条只带 TodoWrite 调用的 assistant，和它的结果 */
    private static List<Message> controlHistory() {
        List<Message> history = new ArrayList<Message>();
        history.add(Message.realUser("开始"));
        Message onlyControl = Message.assistant(null);
        onlyControl.toolCalls = new ArrayList<ToolCall>();
        onlyControl.toolCalls.add(call("todo-1", "TodoWrite", "{\"todos\":[]}"));
        history.add(onlyControl);
        history.add(Message.toolResult("todo-1", "TodoWrite", "已登记"));
        history.add(Message.assistant("继续"));
        return history;
    }

    /** 五轮对话：带图的用户消息、长思考 / 长参数 / 长输出、重复的工具输出、3 次 AgentControl、中途切换任务 */
    private static List<List<Message>> projectAll(ContextManager cm) {
        List<Message> history = new ArrayList<Message>();
        List<List<Message>> projections = new ArrayList<List<Message>>();
        cm.setTaskScope("task-1", 0, "目标一", "要求一");
        // 第 1 轮
        Message ask = Message.userWithImages("先看图", java.util.Collections.singletonList(image("shot.png")));
        ask.taskId = "task-1";
        history.add(ask);
        history.add(assistant("task-1", "reading", LONG_REASONING, call("read-1", "Read", LONG_ARGUMENTS)));
        history.add(Message.toolResult("read-1", "Read", LONG_OUTPUT));
        projections.add(cm.prepareForRequest(history));
        // 第 2 轮
        history.add(assistant("task-1", null, null, call("bash-1", "Bash", "{\"command\":\"ls\"}")));
        history.add(Message.toolResult("bash-1", "Bash", REPEATED_OUTPUT));
        history.add(Message.assistant("第一部分完成"));
        projections.add(cm.prepareForRequest(history));
        // 第 3 轮：与第 2 轮相同的工具输出，加第 1 次 AgentControl
        history.add(assistant("task-1", null, null, call("bash-2", "Bash", "{\"command\":\"ls\"}"),
                call("ctl-1", "AgentControl", "{\"action\":\"child_status\"}")));
        history.add(Message.toolResult("bash-2", "Bash", REPEATED_OUTPUT));
        history.add(Message.toolResult("ctl-1", "AgentControl", "子任务 A 运行中"));
        projections.add(cm.prepareForRequest(history));
        // 用户换了任务
        cm.setTaskScope("task-2", 1, "目标二", "要求二");
        Message next = Message.realUser("现在做另一件事");
        next.taskId = "task-2";
        history.add(next);
        history.add(assistant("task-2", null, null, call("ctl-2", "AgentControl", "{\"action\":\"child_status\"}")));
        history.add(Message.toolResult("ctl-2", "AgentControl", "子任务 A 已返回"));
        projections.add(cm.prepareForRequest(history));
        // 第 5 轮：第 3 次 AgentControl，再加几条把前面的消息挤出保护窗
        history.add(assistant("task-2", null, null, call("ctl-3", "AgentControl", "{\"action\":\"child_wait\"}")));
        history.add(Message.toolResult("ctl-3", "AgentControl", "等待结果"));
        history.add(Message.assistant("继续处理"));
        history.add(Message.realUser("继续"));
        projections.add(cm.prepareForRequest(history));
        return projections;
    }

    private static List<Message> simpleHistory() {
        List<Message> history = new ArrayList<Message>();
        history.add(Message.realUser("读取文件"));
        history.add(assistant(null, null, null, call("read-1", "Read", "{\"path\":\"a.txt\"}")));
        history.add(Message.toolResult("read-1", "Read", "内容"));
        history.add(Message.assistant("完成"));
        return history;
    }

    private static Message assistant(String taskId, String content, String reasoning, ToolCall... calls) {
        Message m = Message.assistant(content == null ? "" : content);
        m.taskId = taskId;
        m.reasoningContent = reasoning;
        m.toolCalls = new ArrayList<ToolCall>();
        for (ToolCall c : calls) m.toolCalls.add(c);
        return m;
    }

    private static ToolCall call(String id, String name, String arguments) {
        ToolCall call = new ToolCall();
        call.id = id;
        call.name = name;
        call.type = "function";
        call.arguments = arguments;
        return call;
    }

    private static ImagePart image(String name) {
        ImagePart p = new ImagePart();
        p.name = name;
        p.mime = "image/png";
        p.base64 = "AAAA";
        return p;
    }

    // ==================== 断言辅助 ====================

    /** 后一轮的投影是否不再是前一轮投影的逐字节延长（条数变少或某一条内容变了） */
    private static boolean rewrittenPrefix(List<List<Message>> projections) {
        return firstRewriteAt(projections) >= 0;
    }

    private static int firstRewriteAt(List<List<Message>> projections) {
        for (int k = 0; k + 1 < projections.size(); k++) {
            List<Message> earlier = projections.get(k), later = projections.get(k + 1);
            if (later.size() < earlier.size()) return k;
            for (int i = 0; i < earlier.size(); i++)
                if (!wire(earlier.get(i)).equals(wire(later.get(i)))) return k;
        }
        return -1;
    }

    private static String firstRewrite(List<List<Message>> projections) {
        int k = firstRewriteAt(projections);
        return k < 0 ? "（没有改写）" : "第 " + (k + 1) + " 轮到第 " + (k + 2) + " 轮之间";
    }

    private static String wire(Message m) { return m.toApiJson().toString(); }

    private static int countToolResults(List<Message> messages, String tool) {
        int n = 0;
        for (Message m : messages) if (m.role == Message.Role.TOOL && tool.equals(m.name)) n++;
        return n;
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }
}
