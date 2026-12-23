package com.minion.core.context;

import com.minion.core.llm.Message;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 两种上下文策略对同一条工具结果各做什么（能力补齐 WP7）。固定任务套件 evals/context-ab 的设计建立在这几条事实上：
 * <ul>
 *   <li>A 前缀稳定（context.preservePrefixCache=true）：成功的输出按<b>内容</b>留头去尾（超过 12000 字符时留 8000 + 4000，
 *       与它排在第几条无关），失败的整段保留；开着 toolResults.budget.enabled 也不折叠；</li>
 *   <li>B 有界历史（context.preservePrefixCache=false + 预算）：一条还在保护窗（最近 12 条消息）里的消息，内容投影与 A 相同
 *       （成功的大输出同样留头去尾；内容被动过的另附一行来源引用）；滑出保护窗之后，成功的超预算结果只留开头 500 字符，
 *       失败的只留结尾 1500 字符。</li>
 * </ul>
 * 所以单轮任务里 A 与 B 的差别只出在消息滑出保护窗之后；“关键错误还在不在”取决于输出多大、工具是否失败——
 * 这正是套件里长日志、失败堆栈、大 grep 三条用例要量的东西。
 */
public class ContextStrategyProjectionTest {

    private static ContextManager manager() {
        ContextManager cm = new ContextManager(131072, 0.8, 10, null, 0);
        // 测 WP7 策略 A/B 自身的投影：显式关闭 2.4.35 默认开启的 P1-B 实时工具预算叠加
        com.minion.core.config.SessionContextConfig sc = new com.minion.core.config.SessionContextConfig();
        sc.toolBudgetEnabled = false;
        cm.applySessionContextConfig(sc);
        return cm;
    }

    private static String text(int chars, char fill) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chars; i++) sb.append(fill);
        return sb.append("END").toString();
    }

    /** 一条工具结果（第 2 条消息）后面跟着 laterReads 次「调用 + 小结果」 */
    private static List<Message> chain(String toolContent, Boolean succeeded, int laterReads) {
        List<Message> messages = new ArrayList<Message>();
        messages.add(Message.user("开始"));
        messages.add(caller());
        Message tool = Message.toolResult("call-0", "Read", toolContent);
        tool.toolSucceeded = succeeded;
        messages.add(tool);
        for (int i = 1; i <= laterReads; i++) {
            messages.add(caller());
            messages.add(Message.toolResult("call-" + i, "Read", "第 " + i + " 步的小结果"));
        }
        return messages;
    }

    private static Message caller() {
        Message assistant = Message.assistant("读取");
        assistant.toolCalls = new ArrayList<>();
        return assistant;
    }

    private static String contentOf(ContextManager cm, List<Message> messages) {
        for (Message m : cm.prepareForRequest(new ArrayList<>(messages)))
            if (m.role == Message.Role.TOOL && "call-0".equals(m.toolCallId)) return m.content;
        throw new AssertionError("投影里没有工具结果 call-0");
    }

    private static ContextManager prefixStable() {
        ContextManager cm = manager();
        cm.setPreservePrefixCache(true);
        cm.setToolResultBudget(true, 2000);   // 配置里开着预算：A 下不生效
        return cm;
    }

    private static ContextManager bounded() {
        ContextManager cm = manager();
        cm.setPreservePrefixCache(false);
        cm.setToolResultBudget(true, 2000);
        return cm;
    }

    @Test public void prefixStableTrimsBigSuccessfulOutputsByContentAndKeepsFailedOnesWhole() {
        ContextManager cm = prefixStable();
        String page = text(30000, 'x');
        String sent = contentOf(cm, chain(page, null, 0));
        assertTrue(sent, sent.startsWith(page.substring(0, 8000)));
        assertTrue(sent, sent.endsWith(page.substring(page.length() - 4000)));
        assertTrue("中间省略多少要写明", sent.contains("中间已省略 18003 字符"));
        assertFalse("A 不按预算折叠", sent.contains("超预算已折叠"));

        String failedPage = text(30000, 'y');
        assertEquals("失败的输出整段保留（哪怕超过 12000 字符）", failedPage, contentOf(cm, chain(failedPage, Boolean.FALSE, 0)));
    }

    /** A 的核心保证：一条消息发出去之后，后面再来多少消息，它的投影都不变——前缀缓存才能一路复用 */
    @Test public void prefixStableProjectionOfAMessageDoesNotChangeWhenMoreMessagesArrive() {
        ContextManager cm = prefixStable();
        String big = text(30000, 'x'), medium = text(6000, 'z'), failed = text(30000, 'y');
        assertEquals(contentOf(cm, chain(big, null, 0)), contentOf(cm, chain(big, null, 10)));
        assertEquals("6000 字符的成功输出：从头到尾都是全文", medium, contentOf(cm, chain(medium, null, 10)));
        assertEquals("失败的大输出滑出保护窗后还是全文", failed, contentOf(cm, chain(failed, Boolean.FALSE, 10)));
    }

    /**
     * B：还在保护窗里的消息，成功的大输出同样留头去尾（与 A 的内容相同），失败的全留。
     * 与 A 有一处不同：内容被动过的消息，B 会在末尾附一行来源引用（[来源：event=…；原文在本地会话事件里]）
     */
    @Test public void boundedHistoryLooksLikePrefixStableInsideTheProtectionWindow() {
        ContextManager cm = bounded();
        String big = text(30000, 'x'), medium = text(6000, 'z'), failed = text(30000, 'y');
        String inWindow = contentOf(cm, chain(big, null, 5));   // 13 条消息：第 2 条仍在最近 12 条里
        assertTrue(inWindow, inWindow.startsWith(big.substring(0, 8000)));
        assertTrue(inWindow, inWindow.contains("中间已省略 18003 字符"));
        assertTrue(inWindow, inWindow.contains(big.substring(big.length() - 4000)));
        assertTrue("被截短的消息附一行来源引用", inWindow.contains("[来源：event="));
        assertFalse(inWindow, inWindow.contains("超预算已折叠"));
        assertEquals("不超过 12000 字符的：与 A 逐字节相同", medium, contentOf(cm, chain(medium, null, 5)));
        assertEquals(failed, contentOf(cm, chain(failed, Boolean.FALSE, 5)));
    }

    /**
     * B：滑出保护窗之后，成功的超预算结果只留开头 500 字符（大输出、中等输出都一样）。
     * 折叠发生在投影之后，所以大输出的「原 N 字符」报的是截短后那份的长度（12134），不是原文的 30003
     */
    @Test public void boundedHistoryFoldsOldSuccessfulOutputsDownToTheirHead() {
        ContextManager cm = bounded();
        String big = text(30000, 'x'), medium = text(6000, 'z');
        String oldBig = contentOf(cm, chain(big, null, 6));   // 15 条消息：第 2 条已在最近 12 条之外
        assertTrue(oldBig, oldBig.startsWith(big.substring(0, 500)));
        assertTrue(oldBig, oldBig.contains("旧工具结果超预算已折叠（原 12134 字符）"));
        assertFalse("结尾不保留", oldBig.contains("END"));
        String oldMedium = contentOf(cm, chain(medium, null, 6));
        assertTrue(oldMedium, oldMedium.startsWith(medium.substring(0, 500)));
        assertTrue(oldMedium, oldMedium.contains("旧工具结果超预算已折叠（原 6003 字符）"));
        assertEquals("不超过预算（2000 字符）的旧结果不动", "很小", contentOf(cm, chain("很小", null, 6)));
    }

    /** 预算有个下限：配得再小也按 500 算（ContextManager 夹的；ContextStrategy 报的是同一个数）——不到 500 字符的旧结果不折叠，过了就折叠 */
    @Test public void theBudgetNeverDropsBelowFiveHundredCharsHoweverItIsConfigured() {
        ContextManager cm = bounded();
        cm.setToolResultBudget(true, 100);
        assertEquals("不到下限：旧结果也不动", text(480, 'w'), contentOf(cm, chain(text(480, 'w'), null, 6)));
        assertTrue("过了下限：折叠", contentOf(cm, chain(text(520, 'w'), null, 6)).contains("超预算已折叠"));
    }

    /** B 的失败输出只留结尾 1500 字符：错误在输出中间就被折掉了（套件里失败堆栈用例的由来） */
    @Test public void boundedHistoryKeepsOnlyTheTailOfAnOldFailedOutput() {
        ContextManager cm = bounded();
        String failed = text(30000, 'y');
        String folded = contentOf(cm, chain(failed, Boolean.FALSE, 6));
        String marker = "[失败工具输出已折叠；保留结尾错误]\n";
        assertTrue(folded, folded.startsWith(marker));
        assertEquals("标记 + 结尾 1500 字符，再没有别的", marker + failed.substring(failed.length() - 1500), folded);
    }
}
