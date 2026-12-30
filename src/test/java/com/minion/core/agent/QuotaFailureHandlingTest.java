package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.diagnostics.LocalMetrics;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 组合 A P0-2：额度/余额不足（429 且响应体指向额度）在 AgentLoop 里的处理。
 *
 * <p>① 默认不换模型：不长重试、不单次重试，只给一句可读的话；② 开关 {@code model.quotaFallback.enabled} 打开才按降级链换，
 * 换一次并写审计日志；③ 备用模型同样没额度时不再换回去、不打转；④ 限流（rate）与过载（529）的退避 / 降级行为不变。
 */
public class QuotaFailureHandlingTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final LlmException QUOTA = LlmException.of(429,
            "{\"error\":{\"type\":\"insufficient_user_quota\",\"code\":\"insufficient_quota\"}}");
    private static final LlmException RATE = LlmException.of(429, "Rate limit reached for requests, concurrency limit exceeded");
    private static final LlmException OVERLOAD = new LlmException(
            LlmException.Type.OTHER, "API 错误(529): server overloaded_error", true, 529, "overloaded_error", 0);

    private static final String ERROR_SWITCH_OFF =
            "当前模型额度或余额不足（HTTP 429），已停止重试；请手动切换模型（/model），"
                    + "或打开 model.quotaFallback.enabled 让它自动换到降级链上的下一个模型";
    private static final String ERROR_SWITCH_ON =
            "当前模型额度或余额不足（HTTP 429），已停止重试；降级链上没有可用的下一个模型，请手动切换模型（/model）";

    private RecordingUi ui;
    private Field logFileField;
    private Field metricsFileField;
    private Path previousLogFile;
    private Path previousMetricsFile;

    @Before public void rememberDiagnosticFiles() throws Exception {
        logFileField = DiagnosticLog.class.getDeclaredField("file");
        logFileField.setAccessible(true);
        metricsFileField = LocalMetrics.class.getDeclaredField("file");
        metricsFileField.setAccessible(true);
        previousLogFile = DiagnosticLog.file();
        previousMetricsFile = (Path) metricsFileField.get(null);
    }

    @After public void restoreDiagnosticFiles() throws Exception {
        logFileField.set(null, previousLogFile);        // 还原：别的测试本来不写诊断文件
        metricsFileField.set(null, previousMetricsFile);
    }

    private AgentLoop loopWith(FakeLlmClient llm, Session s) {
        Config config = Config.load(tmp.getRoot().toPath());
        ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(),
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui, null,
                new Workspace(tmp.getRoot().getPath()), s);
        loop.roundLimit = 10;
        loop.retryPolicy = new RetryPolicy(1, 0, 2, 60_000, 1.0, 0);   // 1ms 线性：测试不等待
        return loop;
    }

    private static boolean hasNote(AgentLoop loop, String fragment) {
        for (Message m : loop.messages())
            if (m.content != null && m.content.contains(fragment)) return true;
        return false;
    }

    private static String auditLine() throws Exception {
        for (String line : DiagnosticLog.tail(500))
            if (line.contains("model-quota-fallback")) return line;
        return null;
    }

    // ===== 默认：只报一句可读的话 =====

    @Test public void quotaFailureStopsAtOnceAndNeverSwitchesByDefault() throws Exception {
        FakeLlmClient main = new FakeLlmClient();
        for (int i = 0; i < 5; i++) main.addTurnThrow(QUOTA);
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        assertFalse("出厂默认不换模型", loop.quotaFallbackEnabled());
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback("backup-model", next -> { switched.incrementAndGet(); return next; });

        loop.runUserTurn("干活");

        assertEquals("只发了一次请求：不长重试、不单次重试", 1, main.requests.size());
        assertEquals("降级链存在也不换", 0, switched.get());
        assertNull(s.modelOverride);
        assertEquals("只报一次错", 1, ui.errors.size());
        assertEquals(ERROR_SWITCH_OFF, ui.errors.get(0));
        assertTrue("没有进长重试", ui.retryProgress.isEmpty());
        assertTrue("没有自动重试的警告", ui.warnings.isEmpty());
        assertFalse("没有注入换模型的系统提示", hasNote(loop, "已自动切换到"));
        assertNull("没换模型就没有审计行", auditLine());
    }

    /** 这句报错里不能出现会让恢复逻辑误判的关键词（上下文超限 / 图片被拒 / 工具 / 思考） */
    @Test public void quotaErrorTextCarriesNoRecoveryKeywords() {
        for (String text : new String[]{ERROR_SWITCH_OFF, ERROR_SWITCH_ON}) {
            String lower = text.toLowerCase(java.util.Locale.ROOT);
            for (String banned : new String[]{"context", "window", "too long", "length", "token", "超",
                    "image", "vision", "图片", "tool", "function", "reasoning", "thinking", "不支持"}) {
                assertFalse("报错文案里不应出现「" + banned + "」: " + text, lower.contains(banned));
            }
        }
    }

    // ===== 开关打开：换一次 + 审计 =====

    @Test public void quotaFailureSwitchesOnceAndWritesTheAuditLineWhenEnabled() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        FakeLlmClient main = new FakeLlmClient();
        for (int i = 0; i < 5; i++) main.addTurnThrow(QUOTA);
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("备用模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        loop.setQuotaFallbackEnabled(true);
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback("backup-model", next -> {
            switched.incrementAndGet();
            loop.setLlm(backup);
            return next;
        });

        loop.runUserTurn("干活");

        assertEquals("额度不足不重试，直接换", 1, main.requests.size());
        assertEquals(1, switched.get());
        assertEquals("换过去之后整请求重发", 1, backup.requests.size());
        assertEquals("backup-model", s.modelOverride);
        assertTrue("注入了系统提示", hasNote(loop, "当前模型额度或余额不足，已自动切换到 backup-model"));
        assertEquals(1, ui.warnings.size());
        assertEquals("当前模型额度或余额不足，已自动切换到 backup-model", ui.warnings.get(0));
        assertTrue("换成了就不报错", ui.errors.isEmpty());
        String audit = auditLine();
        assertNotNull("写了审计行", audit);
        assertTrue(audit, audit.contains("from=main-model") && audit.contains("to=backup-model") && audit.contains("http=429"));
        assertTrue("备用模型的回答进了历史", hasNote(loop, "备用模型完成"));
        for (Message m : loop.messages())
            assertTrue("无孤儿 tool_use", m.toolCalls == null || m.toolCalls.isEmpty());
    }

    /** 备用模型同样没额度：不再换回去、不打转，报一次可读的错就结束 */
    @Test public void quotaOnTheFallbackModelDoesNotSwitchBackOrSpin() throws Exception {
        for (String chainEntry : new String[]{"backup", "backup-model"}) {   // 链上写显示名 / 写模型名两种
            DiagnosticLog.initialize(tmp.newFolder("app-" + chainEntry).toPath());
            FakeLlmClient main = new FakeLlmClient();
            for (int i = 0; i < 5; i++) main.addTurnThrow(QUOTA);
            FakeLlmClient backup = new FakeLlmClient();
            for (int i = 0; i < 5; i++) backup.addTurnThrow(QUOTA);
            Session s = Session.create(tmp.getRoot().getPath(), "main-model");
            AgentLoop loop = loopWith(main, s);
            loop.setQuotaFallbackEnabled(true);
            AtomicInteger switched = new AtomicInteger();
            loop.setModelFallback(chainEntry, next -> {
                switched.incrementAndGet();
                loop.setLlm(backup);
                return "backup-model";
            });

            loop.runUserTurn("干活");

            assertEquals("链项 " + chainEntry + "：主模型只问一次", 1, main.requests.size());
            assertEquals("链项 " + chainEntry + "：备用模型只问一次", 1, backup.requests.size());
            assertEquals("链项 " + chainEntry + "：只换一次", 1, switched.get());
            assertEquals("链项 " + chainEntry + "：只报一次错", 1, ui.errors.size());
            assertEquals(ERROR_SWITCH_ON, ui.errors.get(0));
            assertEquals("链项 " + chainEntry + "：只写一条审计", 1, countAuditLines());
        }
    }

    /**
     * 链上写显示名、且有的项指向已经判过额度不足的模型：先只解析不切换地跳过（客户端不被碰），再接着往下一项走。
     * 链：主模型的另一个显示名（指向 main-model）→ 没有配置的项 → 备用 → 备用模型的另一个显示名 → 第三个。
     * ① 第三个模型有额度：换过去正常完成，不报错；② 第三个模型也没额度：链走完不再打转，只报一次错。
     */
    @Test public void quotaSkipsChainEntriesPointingAtExhaustedModels() throws Exception {
        DiagnosticLog.initialize(tmp.newFolder("third-ok").toPath());
        FakeLlmClient main = new FakeLlmClient();
        for (int i = 0; i < 5; i++) main.addTurnThrow(QUOTA);
        FakeLlmClient backup = new FakeLlmClient();
        for (int i = 0; i < 5; i++) backup.addTurnThrow(QUOTA);
        FakeLlmClient third = new FakeLlmClient();
        third.addTurn("第三个模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        loop.setQuotaFallbackEnabled(true);
        loop.setModelFallback("main-alias,missing,backup,backup-alias,third", next -> {
            if ("backup".equals(next)) { loop.setLlm(backup); return "backup-model"; }
            if ("third".equals(next)) { loop.setLlm(third); return "third-model"; }
            throw new AssertionError("不该切到 " + next);
        });
        loop.setQuotaFallbackResolver(next -> {
            if ("main-alias".equals(next)) return "main-model";
            if ("backup".equals(next) || "backup-alias".equals(next)) return "backup-model";
            if ("third".equals(next)) return "third-model";
            return null;   // 链上没有这一项配置
        });

        loop.runUserTurn("干活");

        assertEquals("主模型只问一次", 1, main.requests.size());
        assertEquals("备用模型只问一次", 1, backup.requests.size());
        assertEquals("第三个模型问了一次", 1, third.requests.size());
        assertEquals("third-model", s.modelOverride);
        assertTrue("链上有可用的模型时不报错：" + ui.errors, ui.errors.isEmpty());
        assertEquals("两次切换写两条审计", 2, countAuditLines());
        assertTrue("第三个模型的回答进了历史", hasNote(loop, "第三个模型完成"));

        // ② 第三个模型同样没额度：链走完不再打转，只报一次错
        DiagnosticLog.initialize(tmp.newFolder("third-exhausted").toPath());
        FakeLlmClient main2 = new FakeLlmClient();
        for (int i = 0; i < 5; i++) main2.addTurnThrow(QUOTA);
        FakeLlmClient backup2 = new FakeLlmClient();
        for (int i = 0; i < 5; i++) backup2.addTurnThrow(QUOTA);
        FakeLlmClient third2 = new FakeLlmClient();
        for (int i = 0; i < 5; i++) third2.addTurnThrow(QUOTA);
        Session s2 = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop2 = loopWith(main2, s2);
        loop2.setQuotaFallbackEnabled(true);
        loop2.setModelFallback("main-alias,missing,backup,backup-alias,third", next -> {
            if ("backup".equals(next)) { loop2.setLlm(backup2); return "backup-model"; }
            if ("third".equals(next)) { loop2.setLlm(third2); return "third-model"; }
            throw new AssertionError("不该切到 " + next);
        });
        loop2.setQuotaFallbackResolver(next -> {
            if ("main-alias".equals(next)) return "main-model";
            if ("backup".equals(next) || "backup-alias".equals(next)) return "backup-model";
            if ("third".equals(next)) return "third-model";
            return null;
        });

        loop2.runUserTurn("干活");

        assertEquals("② 主模型只问一次", 1, main2.requests.size());
        assertEquals("② 备用模型只问一次", 1, backup2.requests.size());
        assertEquals("② 第三个模型只问一次", 1, third2.requests.size());
        assertEquals("third-model", s2.modelOverride);
        assertEquals("② 链走完才报一次错", 1, ui.errors.size());
        assertEquals(ERROR_SWITCH_ON, ui.errors.get(0));
        assertEquals("② 两次切换写两条审计", 2, countAuditLines());
    }

    private static int countAuditLines() throws Exception {
        int n = 0;
        for (String line : DiagnosticLog.tail(500)) if (line.contains("model-quota-fallback")) n++;
        return n;
    }

    /** 已经吐过字才断的额度错误：不换模型（界面上的半截无法回退），照实报错 */
    @Test public void quotaAfterPartialOutputIsNotSwitched() throws Exception {
        FakeLlmClient main = new FakeLlmClient();
        for (int i = 0; i < 5; i++) main.addTurnPartialThenThrow("半截", QUOTA);
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        loop.setQuotaFallbackEnabled(true);
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback("backup-model", next -> { switched.incrementAndGet(); return next; });

        loop.runUserTurn("干活");

        assertEquals(1, main.requests.size());
        assertEquals(0, switched.get());
        assertNull(s.modelOverride);
        assertEquals(1, ui.errors.size());
        assertEquals(ERROR_SWITCH_ON, ui.errors.get(0));
    }

    // ===== 重试途中遇到额度不足 =====

    @Test public void quotaDuringRetryStopsTheRetryLoop() throws Exception {
        FakeLlmClient main = new FakeLlmClient();
        main.addTurnThrow(RATE);     // 先是限流：按原样进长重试
        main.addTurnThrow(QUOTA);    // 重试时变成额度不足
        main.addTurn("不该到这一步");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback("backup-model", next -> { switched.incrementAndGet(); return next; });

        loop.runUserTurn("干活");

        assertEquals("限流重试一次后遇到额度不足就停", 2, main.requests.size());
        assertEquals(0, switched.get());
        assertEquals("只报一次错", 1, ui.errors.size());
        assertEquals(ERROR_SWITCH_OFF, ui.errors.get(0));
        assertFalse("额度不足之后没有再重试", hasNote(loop, "不该到这一步"));
    }

    @Test public void quotaDuringRetrySwitchesWhenEnabled() throws Exception {
        FakeLlmClient main = new FakeLlmClient();
        main.addTurnThrow(RATE);
        main.addTurnThrow(QUOTA);
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("备用模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        loop.setQuotaFallbackEnabled(true);
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback("backup-model", next -> {
            switched.incrementAndGet();
            loop.setLlm(backup);
            return next;
        });

        loop.runUserTurn("干活");

        assertEquals(2, main.requests.size());
        assertEquals(1, switched.get());
        assertEquals(1, backup.requests.size());
        assertEquals("backup-model", s.modelOverride);
        assertTrue(ui.errors.isEmpty());
        assertTrue(hasNote(loop, "备用模型完成"));
    }

    // ===== 限流与过载不变 =====

    @Test public void rateLimitStillBacksOffAndNeverUsesTheQuotaPath() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        FakeLlmClient main = new FakeLlmClient();
        main.addTurnThrow(RATE);
        main.addTurn("恢复正常");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        loop.setQuotaFallbackEnabled(true);     // 开关开着也不影响限流
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback("backup-model", next -> { switched.incrementAndGet(); return next; });

        loop.runUserTurn("干活");

        assertEquals("限流照旧退避重试", 2, main.requests.size());
        assertEquals(0, switched.get());
        assertNull(s.modelOverride);
        assertTrue("限流不报错", ui.errors.isEmpty());
        assertTrue("进了长重试", ui.retryAttempts().contains(1));
        assertNull("限流不写额度审计", auditLine());
        assertTrue(hasNote(loop, "恢复正常"));
    }

    @Test public void overloadStillSwitchesAfterThreeConsecutiveFailures() throws Exception {
        FakeLlmClient main = new FakeLlmClient();
        for (int i = 0; i < 3; i++) main.addTurnThrow(OVERLOAD);
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("备用模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        loop.setQuotaFallbackEnabled(true);
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback("backup-model", next -> {
            switched.incrementAndGet();
            loop.setLlm(backup);
            return next;
        });

        loop.runUserTurn("干活");

        assertEquals(3, main.requests.size());
        assertEquals(1, switched.get());
        assertEquals("backup-model", s.modelOverride);
        assertTrue("过载走的是过载的提示，不是额度提示", hasNote(loop, "主模型连续过载，已自动降级切换到 backup-model"));
        assertFalse(hasNote(loop, "额度或余额不足"));
        List<String> warnings = ui.warnings;
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0), warnings.get(0).startsWith("主模型连续过载（连续 3 次）"));
    }

    // ===== 智谱周 / 月套餐额度用完（错误码 1310，type 写的是 rate_limit_error）=====

    /** 这种 429 字面上是限流、实际是额度不足：必须走额度的路，立刻停，不进限流的长重试 */
    @Test public void zhipuWeeklyQuota1310StopsAtOnceInsteadOfTheLongRateLimitRetry() throws Exception {
        String body = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"code\":\"1310\","
                + "\"message\":\"[1310][您已达到每周/每月使用上限，您的限额将在 2026-12-30 07:13:04 重置。]"
                + "[20261228214806ba8447bf07614cd5]\"}}";
        FakeLlmClient main = new FakeLlmClient();
        for (int i = 0; i < 5; i++) main.addTurnThrow(LlmException.of(429, body));
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback("backup-model", next -> { switched.incrementAndGet(); return next; });

        loop.runUserTurn("干活");

        assertEquals("只发了一次请求：不进限流的长重试", 1, main.requests.size());
        assertEquals(0, switched.get());
        assertEquals("报的是额度不足", 1, ui.errors.size());
        assertEquals(ERROR_SWITCH_OFF, ui.errors.get(0));
        assertTrue("没有进长重试", ui.retryProgress.isEmpty());
        assertTrue("没有自动重试的警告", ui.warnings.isEmpty());
    }

    // ===== 已试记录按根任务分代 =====

    private static final String TWO_MODEL_CHAIN = "main-model,backup-model";

    /** 根任务 1：主模型额度不足，换到备用并答完。新的根任务里备用模型也额度不足：主模型重新可选（套餐额度已经重置） */
    @Test public void aNewRootTaskMakesTheModelsExhaustedEarlierSelectableAgain() throws Exception {
        FakeLlmClient main = new FakeLlmClient();
        main.addTurnThrow(QUOTA);
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("备用模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        loop.setQuotaFallbackEnabled(true);
        List<String> switches = new java.util.ArrayList<String>();
        loop.setModelFallback(TWO_MODEL_CHAIN, next -> {
            switches.add(next);
            loop.setLlm("backup-model".equals(next) ? backup : main);
            return next;
        });

        loop.runUserTurn("统计一遍报表");
        assertEquals(java.util.Arrays.asList("backup-model"), switches);
        assertEquals("backup-model", s.modelOverride);
        String firstTask = s.taskState.id;

        backup.addTurnThrow(QUOTA);        // 新任务里备用模型额度不足
        main.addTurn("主模型恢复后完成");   // 主模型的额度已经重置
        loop.runUserTurn("新任务：把报表重新统计一遍");

        assertNotEquals("第二条消息开启了新的根任务", firstTask, s.taskState.id);
        assertEquals("新根任务里换回了上一个根任务判过额度不足的模型", java.util.Arrays.asList("backup-model", "main-model"), switches);
        assertEquals("main-model", s.modelOverride);
        assertTrue("链上有可用的模型就不报错：" + ui.errors, ui.errors.isEmpty());
        assertTrue("主模型的回答进了历史", hasNote(loop, "主模型恢复后完成"));
    }

    /** 同一个根任务里续着问：上一个回合判过额度不足的模型不再换回去，不打转 */
    @Test public void continuingTheSameRootTaskKeepsTheTriedModelsAndNeverSwitchesBack() throws Exception {
        FakeLlmClient main = new FakeLlmClient();
        for (int i = 0; i < 5; i++) main.addTurnThrow(QUOTA);
        FakeLlmClient backup = new FakeLlmClient();
        backup.addTurn("备用模型完成");
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        loop.setQuotaFallbackEnabled(true);
        List<String> switches = new java.util.ArrayList<String>();
        loop.setModelFallback(TWO_MODEL_CHAIN, next -> {
            switches.add(next);
            loop.setLlm("backup-model".equals(next) ? backup : main);
            return next;
        });

        loop.runUserTurn("干活");
        assertEquals(java.util.Arrays.asList("backup-model"), switches);
        String rootTask = s.taskState.id;

        backup.addTurnThrow(QUOTA);
        loop.runUserTurn("继续");

        assertEquals("续接仍在同一个根任务里", rootTask, s.taskState.id);
        assertEquals("不换回主模型", java.util.Arrays.asList("backup-model"), switches);
        assertEquals("主模型不再被请求", 1, main.requests.size());
        assertEquals("备用模型只多问这一次", 2, backup.requests.size());
        assertEquals("backup-model", s.modelOverride);
        assertEquals(1, ui.errors.size());
        assertEquals(ERROR_SWITCH_ON, ui.errors.get(0));
    }

    /** 开关关着：不管是不是新的根任务，额度不足都立刻停，不换模型 */
    @Test public void withTheSwitchOffQuotaStopsAtOnceInEveryRootTask() throws Exception {
        FakeLlmClient main = new FakeLlmClient();
        for (int i = 0; i < 5; i++) main.addTurnThrow(QUOTA);
        Session s = Session.create(tmp.getRoot().getPath(), "main-model");
        AgentLoop loop = loopWith(main, s);
        AtomicInteger switched = new AtomicInteger();
        loop.setModelFallback(TWO_MODEL_CHAIN, next -> { switched.incrementAndGet(); return next; });

        loop.runUserTurn("干活");
        String firstTask = s.taskState.id;
        loop.runUserTurn("新任务：再来一次");

        assertNotEquals(firstTask, s.taskState.id);
        assertEquals("每个根任务都只问一次", 2, main.requests.size());
        assertEquals(0, switched.get());
        assertNull(s.modelOverride);
        assertEquals("每个根任务各报一次错", 2, ui.errors.size());
        assertEquals(ERROR_SWITCH_OFF, ui.errors.get(0));
        assertEquals(ERROR_SWITCH_OFF, ui.errors.get(1));
        assertTrue(ui.retryProgress.isEmpty());
    }
}
