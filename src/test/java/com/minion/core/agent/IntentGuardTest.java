package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.StopReviewResponse;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 路线图 T16 / 第三批 D3：意图守卫本体——预筛零调用、分类解析容错、预算化调用；以及 quickComplete 的默认实现。 */
public class IntentGuardTest {
    /** 记录 quickComplete 调用的模型桩：按脚本回答或抛错。 */
    private static class Scripted implements LlmClient {
        final List<String> inputs = new ArrayList<String>();
        final List<Long> timeouts = new ArrayList<Long>();
        final List<Integer> maxTokens = new ArrayList<Integer>();
        final AtomicInteger calls = new AtomicInteger();
        String answer;
        LlmException failure;
        long delayMillis;
        @Override public String quickComplete(List<Message> messages, String systemPrompt, int max, long timeout) throws LlmException {
            calls.incrementAndGet(); inputs.add(messages.get(messages.size() - 1).content);
            timeouts.add(timeout); maxTokens.add(max);
            if (delayMillis > 0) try { Thread.sleep(delayMillis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (failure != null) throw failure;
            return answer;
        }
        public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) { throw new UnsupportedOperationException(); }
        public String completeChat(List<Message> messages, String systemPrompt) { return answer; }
        public StopReviewResponse reviewStop(String input, String systemPrompt) { throw new UnsupportedOperationException(); }
    }

    private static IntentGuard guard(Scripted llm) { return new IntentGuard(llm, 3000); }

    @Test public void preFilterSkipsTheModelForRequestsThatAlreadyHaveAnObjectOrNoWriteVerb() {
        String[] skipped = {
                "你好", "谢谢", "在吗", "好的", "解释一下什么是闭包", "看看这个函数是做什么的", "这份报告讲了什么",
                "修改 src/main/java/App.java 里的空指针", "优化 D:\\proj\\pom.xml 的依赖顺序", "把 report.docx 里的错别字改掉",
                "把报告.docx改一下", "配置都写在application.properties里，帮我调整一下", "重写 ./utils/helper.py",
                "npm run build && git status", "/plan 改造登录模块", "修复 a.java 与 b.ts",
        };
        for (String input : skipped) assertFalse("应跳过：" + input, IntentGuard.shouldClassify(input));
        String[] classified = {
                "帮我优化一下登录流程", "把权限模块重构一遍", "输出一份数据中台的建设方案", "设计一个报表中心",
                "重构一下这个项目", "写一个用户管理的接口文档",
                "看下 http://example.com/api 然后改造登录模块", "用 Java 写一个爬虫",   // 网址不是盘符，语言名不是命令
        };
        for (String input : classified) assertTrue("应分类：" + input, IntentGuard.shouldClassify(input));
    }

    @Test public void skippedInputsNeverCallTheModel() {
        Scripted llm = new Scripted(); llm.answer = " whatever ";
        assertNull(guard(llm).classify("你好"));
        assertNull(guard(llm).classify(null));
        assertNull(guard(llm).classify("修改 App.java 的空指针"));
        assertEquals(0, llm.calls.get());
    }

    @Test public void classifySendsOneBoundedCallAndParsesTheVerdict() {
        Scripted llm = new Scripted();
        llm.answer = "好的，结论如下：\n```json\n{\"ambiguous\":true,\"complex\":true,\"missing\":[\"目标模块\",\"验收标准\",\"\",\"目标模块\"],"
                + "\"questions\":[\"改登录还是注册？\",\"是否要兼容旧接口？\",\"第三个问题？\",\"第四个问题？\"],\"reason\":\"对象与范围不明\"}\n```";
        IntentGuard.Verdict v = guard(llm).classify("帮我优化一下登录流程");
        assertNotNull(v);
        assertEquals(1, llm.calls.get());
        assertEquals(IntentGuard.MAX_TOKENS, (int) llm.maxTokens.get(0));
        assertEquals(3000L, (long) llm.timeouts.get(0));
        assertTrue(llm.inputs.get(0).startsWith("用户请求：\n帮我优化一下登录流程"));
        assertTrue(v.ambiguous); assertTrue(v.complex); assertTrue(v.suggestPlan());
        assertEquals(Arrays.asList("目标模块", "验收标准"), v.missing);                       // 去空、去重、封顶
        assertEquals(3, v.questions.size());                                              // 最多 3 条
        assertEquals("对象与范围不明", v.reason);
    }

    @Test public void unreadableOrFailedAnswersMeanNoConclusion() {
        for (String answer : new String[] { "", "不是 JSON", "{", "{\"ambiguous\":}", "{\"ambiguous\":\"yes\"}", "[]", null }) {
            Scripted llm = new Scripted(); llm.answer = answer;
            assertNull("应视为无结论：" + answer, guard(llm).classify("帮我优化一下登录流程"));
        }
        Scripted failing = new Scripted(); failing.failure = new LlmException(LlmException.Type.TIMEOUT, "超时", false);
        assertNull(guard(failing).classify("帮我优化一下登录流程"));
        Scripted throwing = new Scripted() {
            @Override public String quickComplete(List<Message> m, String s, int max, long t) { throw new IllegalStateException("boom"); }
        };
        assertNull("任何异常都不能冒出来", guard(throwing).classify("帮我优化一下登录流程"));
    }

    @Test public void stringFlagsAndLongTextsAreHandledLeniently() {
        IntentGuard.Verdict v = IntentGuard.parse("{\"ambiguous\":\"TRUE\",\"complex\":\"false\",\"missing\":\"not a list\","
                + "\"questions\":[\"" + repeat('长', 200) + "\"],\"reason\":\"" + repeat('因', 100) + "\"}");
        assertTrue(v.ambiguous); assertFalse(v.complex);
        assertTrue(v.missing.isEmpty());
        assertEquals(80, v.questions.get(0).length());
        assertEquals(40, v.reason.length());
        assertFalse(IntentGuard.parse("{\"ambiguous\":false,\"complex\":false}").suggestPlan());
    }

    @Test public void defaultQuickCompleteGivesUpAtTheDeadline() throws Exception {
        LlmClient slow = new FakeLlmClient() {
            @Override public String completeChat(List<Message> messages, String systemPrompt) {
                try { Thread.sleep(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return "late";
            }
        };
        long start = System.nanoTime();
        try {
            slow.quickComplete(new java.util.ArrayList<Message>(), "sys", 128, 200);
            fail("应在截止时间放弃");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.TIMEOUT, e.type);
        }
        assertTrue("必须在截止时间附近返回", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2000);
    }

    @Test public void defaultQuickCompleteReturnsTheAnswerAndPropagatesFailures() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        LlmClient client = new FakeLlmClient() {
            @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
                entered.countDown();
                return "答案";
            }
        };
        assertEquals("答案", client.quickComplete(new java.util.ArrayList<Message>(), "sys", 128, 5000));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        final LlmException auth = new LlmException(LlmException.Type.AUTH, "no key", false);
        LlmClient failing = new FakeLlmClient() {
            @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException { throw auth; }
        };
        try { failing.quickComplete(new java.util.ArrayList<Message>(), "sys", 128, 5000); fail(); }
        catch (LlmException e) { assertSame(auth, e); }
        LlmClient broken = new FakeLlmClient() {
            @Override public String completeChat(List<Message> messages, String systemPrompt) { throw new IllegalStateException("boom"); }
        };
        try { broken.quickComplete(new java.util.ArrayList<Message>(), "sys", 128, 5000); fail(); }
        catch (LlmException e) { assertEquals(LlmException.Type.OTHER, e.type); assertTrue(e.getMessage().contains("boom")); }
    }

    private static String repeat(char c, int n) {
        char[] chars = new char[n]; Arrays.fill(chars, c); return new String(chars);
    }
}
