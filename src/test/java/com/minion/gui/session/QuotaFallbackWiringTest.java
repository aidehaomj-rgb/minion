package com.minion.gui.session;

import com.minion.core.agent.ModelProbe;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 组合 A P0-2：额度/余额不足时按降级链换模型的<b>生产入口</b>接线（真实 SessionManager / RuntimeConfigurer / AgentLoop）。
 *
 * <p>证明：① 出厂默认（{@code model.quotaFallback.enabled} 不写）不换模型，只给一句可读的话；
 * ② 开关打开且链上有下一个模型：换一次，会话的模型字段与模型指纹跟着更新，诊断日志里有审计行；
 * ③ 备用模型同样没额度：不再换回去、不打转。
 */
public class QuotaFallbackWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final LlmException QUOTA = LlmException.of(429,
            "{\"error\":{\"type\":\"insufficient_user_quota\",\"code\":\"insufficient_quota\"}}");

    private static final String ERROR_SWITCH_OFF =
            "当前模型额度或余额不足（HTTP 429），已停止重试；请手动切换模型（/model），"
                    + "或打开 model.quotaFallback.enabled 让它自动换到降级链上的下一个模型";
    private static final String ERROR_SWITCH_ON =
            "当前模型额度或余额不足（HTTP 429），已停止重试；降级链上没有可用的下一个模型，请手动切换模型（/model）";

    /** 主模型与备用模型各一个脚本化客户端；链上的名字（显示名）决定用哪个 */
    private static final class Manager extends SessionManager {
        final FakeLlmClient main = new FakeLlmClient();
        final FakeLlmClient backup = new FakeLlmClient();

        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(FAKE_UI, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }

        @Override public LlmClient newLlm(ModelConfig mc) {
            return mc != null && "backup".equals(mc.displayName) ? backup : main;
        }
    }

    private static final class ErrorLog implements SessionManager.Listener {
        final List<String> errors = new ArrayList<String>();
        @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
        @Override public void onSessionTitleChanged(SessionHandle h) { }
        @Override public void onSessionActivated(SessionHandle h) { }
        @Override public void onWorkspaceChanged() { }
        @Override public void onError(String message) { errors.add(message); }
    }

    private Manager manager;
    private Path jar;
    private ModelConfig backupConfig;
    private ErrorLog log;

    @After public void cleanup() {
        if (manager != null) manager.shutdown();
    }

    private SessionHandle open(String configOverrides) throws Exception {
        jar = tmp.newFolder("jar").toPath();
        Config.load(jar);                                   // 生成外部配置
        if (configOverrides != null) {
            Path file = jar.resolve("config.properties");
            Files.write(file, (new String(Files.readAllBytes(file), StandardCharsets.UTF_8) + "\n" + configOverrides)
                    .getBytes(StandardCharsets.UTF_8));
        }
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path workDir = tmp.newFolder("work").toPath();
        Files.createDirectories(workDir.resolve(".minion").resolve("skills"));
        assertTrue(ws.add("ws", workDir.toString(), null, ".minion/skills"));
        assertTrue(ws.setCurrent("ws"));
        ModelManager models = ModelManager.load(jar);
        backupConfig = new ModelConfig();
        backupConfig.displayName = "backup";
        backupConfig.modelName = "backup-model";
        backupConfig.url = "http://127.0.0.1:1/v1/chat/completions";   // 不会真连：客户端由测试提供
        backupConfig.apiKey = "backup-key";
        backupConfig.provider = "deepseek";
        backupConfig.thinking = true;
        backupConfig.reasoningEffort = "high";
        backupConfig.maxOutputTokens = 8192;
        backupConfig.maxContextTokens = 900000;
        backupConfig.compressThreshold = 0.8;
        backupConfig.keepRecentMessages = 50;
        assertTrue("备用模型进了模型列表", models.add(backupConfig));
        manager = new Manager(Config.load(jar), jar, ws, models);
        log = new ErrorLog();
        manager.addListener(log);
        return manager.createSession("额度不足");
    }

    private static void await(java.util.function.BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("超时：" + what);
    }

    private void sendAndAwait(SessionHandle h, String text) throws Exception {
        manager.send(h, text);
        await(() -> !manager.main.requests.isEmpty(), "主模型收到请求");
        await(() -> !h.running, "回合结束");
    }

    /** 这一轮里给用户看过的全部文字（报错回调 + 系统行） */
    private static String visibleText(SessionHandle h, ErrorLog log) {
        StringBuilder text = new StringBuilder();
        for (String error : log.errors) text.append(error).append('\n');
        for (EventList.Ev e : h.controller.eventList().snapshot())
            if (e.text != null) text.append(e.text).append('\n');
        return text.toString();
    }

    private static boolean historyHas(SessionHandle h, String text) {
        for (Message m : h.session.messages) if (text.equals(m.content)) return true;
        return false;
    }

    private static boolean hasNote(SessionHandle h, String fragment) {
        for (Message m : h.session.messages)
            if (m.content != null && m.content.contains(fragment)) return true;
        return false;
    }

    private List<String> auditLines() throws Exception {
        Path file = jar.resolve(".minion").resolve("logs").resolve("minion.log");
        List<String> out = new ArrayList<String>();
        if (!Files.exists(file)) return out;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8))
            if (line.contains("model-quota-fallback")) out.add(line);
        return out;
    }

    @Test public void factoryDefaultNeverSwitchesTheModel() throws Exception {
        SessionHandle h = open(null);
        assertFalse("出厂默认不自动换模型", manager.config.quotaFallbackEnabled());
        for (int i = 0; i < 5; i++) manager.main.addTurnThrow(QUOTA);
        manager.backup.addTurn("备用模型完成");
        String modelBefore = h.session.modelName;
        String displayBefore = h.session.modelDisplayName;
        String fingerprintBefore = ModelProbe.fingerprint(h.session.runtimeModelConfig.copy());

        sendAndAwait(h, "干活");

        assertEquals("只问一次：不长重试", 1, manager.main.requests.size());
        assertTrue("备用模型一次都没被用到", manager.backup.requests.isEmpty());
        assertNull(h.session.modelOverride);
        assertEquals(modelBefore, h.session.modelName);
        assertEquals(displayBefore, h.session.modelDisplayName);
        assertEquals("模型指纹没变", fingerprintBefore, ModelProbe.fingerprint(h.session.runtimeModelConfig.copy()));
        assertTrue("给了可读的一句话：" + visibleText(h, log), visibleText(h, log).contains(ERROR_SWITCH_OFF));
        assertTrue("审计行为空", auditLines().isEmpty());
        assertFalse(hasNote(h, "已自动切换到"));
    }

    @Test public void enabledSwitchSwitchesOnceAndUpdatesTheFingerprintAndAudit() throws Exception {
        SessionHandle h = open("model.quotaFallback.enabled=true\nmodel.fallbackChain=backup");
        assertTrue(manager.config.quotaFallbackEnabled());
        for (int i = 0; i < 5; i++) manager.main.addTurnThrow(QUOTA);
        manager.backup.addTurn("备用模型完成");
        String modelBefore = h.session.modelName;
        String fingerprintBefore = ModelProbe.fingerprint(h.session.runtimeModelConfig.copy());

        sendAndAwait(h, "干活");

        assertEquals("额度不足不重试", 1, manager.main.requests.size());
        assertEquals("换过去之后整请求重发", 1, manager.backup.requests.size());
        assertEquals("backup-model", h.session.modelOverride);
        assertEquals("会话的模型名跟着换", "backup-model", h.session.modelName);
        assertEquals("backup", h.session.modelDisplayName);
        assertEquals("运行时模型配置跟着换", "backup-model", h.session.runtimeModelConfig.modelName);
        assertEquals("模型指纹更新成备用模型的", ModelProbe.fingerprint(backupConfig.copy()),
                ModelProbe.fingerprint(h.session.runtimeModelConfig.copy()));
        assertNotEquals(fingerprintBefore, ModelProbe.fingerprint(h.session.runtimeModelConfig.copy()));
        assertSame("会话用的客户端换成了备用模型的", manager.backup, h.llm);
        assertTrue("注入了系统提示", hasNote(h, "当前模型额度或余额不足，已自动切换到 backup-model"));
        assertTrue("备用模型的回答进了历史", historyHas(h, "备用模型完成"));
        assertFalse("换成了就不报错：" + visibleText(h, log), visibleText(h, log).contains("额度或余额不足（HTTP 429），已停止重试"));
        List<String> audit = auditLines();
        assertEquals("恰好一条审计行", 1, audit.size());
        assertTrue(audit.get(0), audit.get(0).contains("from=" + modelBefore) && audit.get(0).contains("to=backup-model")
                && audit.get(0).contains("http=429"));
    }

    @Test public void enabledSwitchDoesNotSpinWhenTheBackupAlsoHasNoQuota() throws Exception {
        SessionHandle h = open("model.quotaFallback.enabled=true\nmodel.fallbackChain=backup");
        for (int i = 0; i < 5; i++) manager.main.addTurnThrow(QUOTA);
        for (int i = 0; i < 5; i++) manager.backup.addTurnThrow(QUOTA);

        sendAndAwait(h, "干活");

        assertEquals("主模型只问一次", 1, manager.main.requests.size());
        assertEquals("备用模型只问一次：不换回去、不打转", 1, manager.backup.requests.size());
        assertTrue("给了可读的一句话：" + visibleText(h, log), visibleText(h, log).contains(ERROR_SWITCH_ON));
        assertEquals("恰好一条审计行", 1, auditLines().size());
    }
}
