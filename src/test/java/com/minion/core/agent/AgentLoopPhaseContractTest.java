package com.minion.core.agent;

import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 相位契约（路线图 T14-A3）：runTurn 拆出的相位方法必须把“跳出主循环”的意图经结果对象带回，
 * 并把相位里改过的循环变量如实写回 runTurn。这里直接读源码核对——以后在相位里新增一个赋值
 * 却忘了写回，编译器不会报错，行为却会悄悄变，所以由本测试兜住。出口数目取自搬移前的出口表。
 */
public class AgentLoopPhaseContractTest {
    private static final Path SOURCE = Paths.get("src/main/java/com/minion/core/agent/AgentLoop.java");

    private static String source() throws IOException {
        Assume.assumeTrue("需要仓库里的 AgentLoop.java 源码", Files.isRegularFile(SOURCE));
        byte[] bytes = Files.readAllBytes(SOURCE);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** 去掉字符串字面量、字符字面量与注释之后的源码；行数不变。 */
    private static String codeOnly(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0, n = text.length();
        while (i < n) {
            char c = text.charAt(i), d = i + 1 < n ? text.charAt(i + 1) : '\0';
            if (c == '/' && d == '/') {
                while (i < n && text.charAt(i) != '\n') i++;
                continue;                                   // the newline itself is copied on the next pass
            }
            if (c == '/' && d == '*') {
                int end = text.indexOf("*/", i + 2);
                int stop = end < 0 ? n : end + 2;
                for (; i < stop; i++) out.append(text.charAt(i) == '\n' ? '\n' : ' ');
                continue;
            }
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < n) {
                    char e = text.charAt(j);
                    if (e == '\\') { j += 2; continue; }
                    j++;
                    if (e == c) break;
                }
                out.append('"');
                i = j;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** 取出匹配签名的方法（含签名），已去掉字面量与注释，花括号按代码配对。 */
    private static String method(String source, String signature) {
        String code = codeOnly(source);
        Matcher m = Pattern.compile(signature, Pattern.MULTILINE).matcher(code);
        assertTrue("找不到方法: " + signature, m.find());
        int open = code.indexOf('{', m.end());
        int depth = 0, end = -1;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) { end = i; break; }
        }
        assertTrue("方法没有闭合: " + signature, end > 0);
        return code.substring(m.start(), end + 1);
    }

    private static int count(String code, String regex) {
        Matcher m = Pattern.compile(regex).matcher(code);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    private static boolean has(String code, String regex) {
        return Pattern.compile(regex, Pattern.DOTALL).matcher(code).find();
    }

    /** 相位方法里直接赋值过的结果对象字段（out.x = … / out.x++ / ++out.x）。 */
    private static Set<String> assignedFields(String code, String holder) {
        Set<String> names = new LinkedHashSet<String>();
        Matcher m = Pattern.compile("(?<![\\w.])" + holder + "\\.(\\w+)\\s*(?:\\+\\+|--|[+|&^-]?=(?!=))").matcher(code);
        while (m.find()) names.add(m.group(1));
        m = Pattern.compile("(?:\\+\\+|--)\\s*" + holder + "\\.(\\w+)").matcher(code);
        while (m.find()) names.add(m.group(1));
        return names;
    }

    // 2026-12-02：callModelWithRetry 首次首 token 超时不再立刻压缩，改走退避重试；重试中再次超时才压缩一次，
    // 并借用循环后的那一个“重进下一轮”出口（restartRound 6 → 5，内层 break 6 → 7）
    // 2026-12-24（运行中引导直接送达，steer.immediateDelivery）：模型请求被运行中引导截断不是故障，改走「重进下一轮」先读引导——
    // callModelWithRetry 多三处（方法开头一处：请求发出之前；第一个 catch 里一处；退避循环之后一处；break 数不变：退避循环里是改写原有两处 break 的条件）、
    // classifyStreamOutcome 多一处（这一轮里来了引导、且这条流没有正常收尾）
    private static final String[][] EXITS = {
        // method signature fragment, holder inside the method, exitTurn, restartRound, inner break, inner continue
        {"callModelWithRetry\\(",      "response", "5",  "8",  "7",  "0"},
        {"classifyStreamOutcome\\(",  "out",      "11", "11", "1", "0"},
        {"evaluateCompletionGate\\(", "out",      "10", "9",  "1", "0"},
        {"dispatchToolBatch\\(",       "out",      "0",  "0",  "1", "1"},
        {"prepareTurn\\(",             "out",      "0",  "0",  "0", "0"},
        {"admitUserInput\\(",          "out",      "0",  "0",  "0", "0"},
        {"finishTurn\\(",              "out",      "0",  "0",  "0", "0"},
    };

    @Test public void runTurnStaysAnOrchestrator() throws IOException {
        String runTurn = method(source(), "^    private void runTurn\\(");
        int lines = runTurn.split("\n", -1).length;
        assertTrue("runTurn 又长回 " + lines + " 行（拆分前 1318 行，约定不超过 250 行）", lines <= 250);
        // 相位方法与收尾都在 runTurn 之前声明，runTurn 的正文只做：准备 → 循环头 → 建请求 → 相位编排 → 收尾
        assertTrue(has(runTurn, "prepareTurn\\(") && has(runTurn, "admitUserInput\\(") && has(runTurn, "callModelWithRetry\\(")
                && has(runTurn, "classifyStreamOutcome\\(") && has(runTurn, "evaluateCompletionGate\\(")
                && has(runTurn, "dispatchToolBatch\\(") && has(runTurn, "finishTurn\\("));
    }

    @Test public void everyMainLoopExitIsCarriedByTheResultObject() throws IOException {
        String source = source();
        for (String[] row : EXITS) {
            String name = row[0].replace("\\", "");
            String code = method(source, "^    private [^\\n]* " + row[0]);
            assertEquals(name + ": 结束本轮的出口数变了（原 break）", Integer.parseInt(row[2]),
                    count(code, "return " + row[1] + "\\.exitTurn\\(\\)\\s*;"));
            assertEquals(name + ": 重进下一轮的出口数变了（原 continue）", Integer.parseInt(row[3]),
                    count(code, "return " + row[1] + "\\.restartRound\\(\\)\\s*;"));
            // 裸 break / continue 只允许出现在内层循环里，数目即搬移前出口表里的内层出口数
            int breakCount = count(code, "(?<![\\w.])break\\s*;");
            int breakExpected = Integer.parseInt(row[4]);
            if ("finishTurn\\(".equals(row[0])) breakExpected = 1; // 有界扫描最后一条 assistant 正文
            assertEquals(name + ": 裸 break 数变了", breakExpected, breakCount);
            assertEquals(name + ": 裸 continue 数变了", Integer.parseInt(row[5]), count(code, "(?<![\\w.])continue\\s*;"));
        }
    }

    @Test public void runTurnActsOnEveryPhaseExit() throws IOException {
        String runTurn = method(source(), "^    private void runTurn\\(");
        for (String holder : new String[] {"response", "out"}) {
            assertTrue(holder + ": 缺少“重进下一轮”的映射",
                    has(runTurn, "if \\(" + holder + "\\.exit == RoundExit\\.RESTART_ROUND\\) continue;"));
            assertTrue(holder + ": 缺少“结束本轮”的映射",
                    has(runTurn, "if \\(" + holder + "\\.exit == RoundExit\\.EXIT_TURN\\) break;"));
        }
        // 门禁块内每条路径都以继续或结束收尾：放行后的那个 break 紧跟在“继续”映射之后
        assertTrue(has(runTurn, "if \\(gate\\.exit == RoundExit\\.RESTART_ROUND\\) continue;\\s*break;"));
        // 循环里的裸出口共 10 处：原有 9 处 + 工具循环再犯后的暂停出口
        assertEquals(10, count(runTurn, "(?<![\\w.])break\\s*;"));
        assertEquals(5, count(runTurn, "(?<![\\w.])continue\\s*;"));
    }

    @Test public void outcomeFieldsWrittenByAPhaseAreWrittenBackByRunTurn() throws IOException {
        String source = source();
        String runTurn = method(source, "^    private void runTurn\\(");
        String[][] plan = {
            // method, holder inside the method, holder in runTurn, fields that must be mirrored
            {"classifyStreamOutcome\\(", "out", "out",
                "contextRecoveryAttempts,repetitionRecoveries,interruptedStreamAttempts,malformedToolRecoveries,"
                        + "lengthContinuationAttempts,prematureStopRecoveries,noActionCompressionAttempted,suppressedControlLoops,"
                        + "exitCode,exitReason,lengthContinuationHint,nextRequestWithoutThinking,nextRequestForAction"},
            {"evaluateCompletionGate\\(", "out", "gate",
                // WP21：approved（放行的判定）/ lastDecision（最后一次判定）供收尾时归成 TerminalDecision
                "reviewFormatRecoveries,stallCompressionAttempted,hookCompletionDenials,taskCompleted,finalReferenceOwner,"
                        + "finalReferenceText,finalReferenceCwd,exitCode,exitReason,lengthContinuationHint,"
                        + "nextRequestWithoutThinking,nextRequestForAction,nextRequestCompact,approved,lastDecision"},
        };
        for (String[] row : plan) {
            String name = row[0].replace("\\", "");
            Set<String> assigned = assignedFields(method(source, "^    private [^\\n]* " + row[0]), row[1]);
            assertEquals(name + ": 相位赋值的字段集合变了（新增赋值必须同时在 runTurn 写回并登记到这里）",
                    new TreeSet<String>(Arrays.asList(row[3].split(","))), new TreeSet<String>(assigned));
            for (String field : assigned) {
                assertTrue(name + "." + field + " 在 runTurn 里没有写回同名局部量",
                        has(runTurn, "(?<![\\w.])" + field + "\\s*=\\s*" + row[2] + "\\." + field + ";"));
            }
        }
    }

    @Test public void writeBacksHappenEvenWhenThePhaseThrows() throws IOException {
        String runTurn = method(source(), "^    private void runTurn\\(");
        String[][] calls = {
            {"callModelWithRetry\\(response,", "retries = response\\.retries;"},
            {"callModelWithRetry\\(response,", "contextRecoveryAttempts = response\\.contextRecoveryAttempts;"},
            {"callModelWithRetry\\(response,", "slowContextRecoveryAttempted = response\\.slowContextRecoveryAttempted;"},
            {"classifyStreamOutcome\\(out,", "contextRecoveryAttempts = out\\.contextRecoveryAttempts;"},
            {"evaluateCompletionGate\\(gate,", "reviewFormatRecoveries = gate\\.reviewFormatRecoveries;"},
        };
        for (String[] call : calls) {
            assertTrue("runTurn 里没有调用 " + call[0] + "，或它没有 finally 写回",
                    has(runTurn, call[0] + ".*?\\} finally \\{[^}]*" + call[1]));
        }
    }
}
