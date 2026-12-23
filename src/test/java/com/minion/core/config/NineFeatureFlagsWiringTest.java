package com.minion.core.config;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.RecordingUi;
import com.minion.core.agent.Session;
import com.minion.core.hooks.HookSystem;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionCleanup;
import com.minion.core.tools.SkillTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** P1-D 九项配置逐项状态、hooks 安全语义、信任并发联动、shell 默认关闭与会话过期清理、旧配置导入导出。 */
public class NineFeatureFlagsWiringTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void nineStatusesMatchExpectedEnumAndUiEditRules() {
        Config cfg = Config.load(tmp.getRoot().toPath());
        List<FeatureWiringStatusCatalog.Row> rows = FeatureWiringStatusCatalog.rows(cfg);
        assertEquals(9, rows.size());
        for (FeatureWiringStatusCatalog.Row r : rows) {
            assertFalse(r.summary.isEmpty());
            if ("WIRED".equals(r.statusCode)) assertTrue(r.uiEditable);
            else {
                assertFalse(r.key + " 未生效项禁止可修改即生效", r.uiEditable);
                assertTrue(r.key + " 未生效项标注当前版本不生效: " + r.summary, r.summary.contains("当前版本不生效"));
            }
            if ("bash.autoBackground".equals(r.key) || "bash.sessionEnv.enabled".equals(r.key)) {
                assertEquals(FeatureWiringStatusCatalog.Status.DEFERRED_UNWIRED, r.status);
                assertTrue(r.condition.contains("当前版本未接线，不生效（本次开发未接入 ProcessTool/后台调度）"));
                assertFalse(r.condition.contains("合并后自动生效"));
                assertTrue(FeatureFlags.UNWIRED.contains(r.key));
            }
        }
        assertEquals(FeatureWiringStatusCatalog.Status.DEPRECATED_IGNORED, FeatureWiringStatusCatalog.statusOf("glob.ccSemantics"));
        assertEquals(FeatureWiringStatusCatalog.Status.WIRED, FeatureWiringStatusCatalog.statusOf("tools.maxConcurrency"));
        assertTrue(FeatureWiringStatusCatalog.uiEditable("tools.maxConcurrency"));
        assertFalse("tools.maxConcurrency 已移出 UNWIRED", FeatureFlags.UNWIRED.contains("tools.maxConcurrency"));
        assertTrue("tools.maxConcurrency 说明须写明 orderedConcurrency 门控前提",
                FeatureWiringStatusCatalog.row("tools.maxConcurrency", cfg).condition.contains("tools.orderedConcurrency.enabled=true"));
    }

    @Test public void legacyConfigImportExportKeepsAllNineAndUnknownKeys() throws Exception {
        Path dir = tmp.newFolder("legacy-cfg").toPath();
        StringBuilder sb = new StringBuilder("# legacy config\nlegacy.unknown.custom=keep-me\n");
        for (String k : FeatureWiringStatusCatalog.NINE_KEYS)
            sb.append(k).append('=').append(valueFor(k)).append('\n');
        String original = sb.toString();
        Files.write(dir.resolve(Config.EXTERNAL_FILE_NAME), original.getBytes(StandardCharsets.UTF_8));

        Config loaded = Config.load(dir);
        for (String k : FeatureWiringStatusCatalog.NINE_KEYS) {
            assertTrue("文件应含键行 " + k, original.contains(k + "="));
            if (!valueFor(k).isEmpty()) assertEquals(valueFor(k), loaded.get(k, "__MISSING__"));
        }
        assertEquals("keep-me", loaded.get("legacy.unknown.custom", null));

        String exported = ConfigMigration.exportAll(dir);
        Map<String, String> parsed = ConfigMigration.parse(exported);
        for (String k : FeatureWiringStatusCatalog.NINE_KEYS) assertEquals(valueFor(k), parsed.get(k));

        Map<String, String> patch = new java.util.HashMap<String, String>();
        patch.put("hooks.timeoutBehavior", "deny");
        ConfigMigration.importInto(dir, "hooks.timeoutBehavior=deny\nbrand.new.key=42\n");
        Map<String, String> after = ConfigMigration.parse(new String(Files.readAllBytes(dir.resolve(Config.EXTERNAL_FILE_NAME)), StandardCharsets.UTF_8));
        assertEquals("deny", after.get("hooks.timeoutBehavior"));
        assertEquals("keep-me", after.get("legacy.unknown.custom"));
        assertEquals("42", after.get("brand.new.key"));
        for (String k : FeatureWiringStatusCatalog.NINE_KEYS)
            if (!"hooks.timeoutBehavior".equals(k)) assertEquals(valueFor(k), after.get(k));

        // Config.set 也不丢旧键/未知键
        Config.load(dir).set("ui.theme", "light");
        String onDisk = new String(Files.readAllBytes(dir.resolve(Config.EXTERNAL_FILE_NAME)), StandardCharsets.UTF_8);
        assertTrue(onDisk.contains("legacy.unknown.custom=keep-me"));
        assertTrue(ConfigMigration.rollbackInstructions().contains("hooks.disableAll"));
    }

    private static String valueFor(String k) {
        if (k.equals("hooks.timeoutBehavior")) return "ask";
        if (k.equals("session.cleanupPeriodDays")) return "0";
        if (k.equals("tools.maxConcurrency")) return "2";
        if (k.equals("mcp.trustedConcurrencyServers")) return "";
        return "false";
    }

    private static String hookJson(String command) {
        return "{\"hooks\":{\"PreToolUse\":[{\"matcher\":\"*\",\"hooks\":[{\"type\":\"command\",\"command\":\""
                + command.replace("\\", "\\\\").replace("\"", "\\\"") + "\",\"timeout\":5000}]}]}}";
    }

    private static String hashOf(HookSystem hs) throws Exception {
        return com.minion.core.tools.mcp.trust.McpSchemaFingerprint.sha256Hex(Files.readAllBytes(hs.configFile()));
    }

    @Test public void hooksEnabledFalsePreservesSecurityPolicyHooksAndTimeoutBehaviorWired() throws Exception {
        Path project = tmp.newFolder("proj-hook").toPath();
        Files.createDirectories(project.resolve(".minion"));
        Files.write(project.resolve(".minion").resolve("cc-hooks.json"), hookJson("exit /b 0").getBytes(StandardCharsets.UTF_8));

        HookSystem userOnly = new HookSystem(project);
        userOnly.approve(hashOf(userOnly));
        assertTrue(userOnly.enabled());
        assertTrue(userOnly.matches(HookSystem.PRE_TOOL_USE, "Bash"));

        Config cfg = Config.load(tmp.newFolder("hook-cfg").toPath());
        userOnly.bindRuntimeConfig(cfg);
        assertTrue("未显式配置 hooks.enabled 时保持 2.4.32 项目 hook 行为", userOnly.enabled());

        // 插件安全策略 hook（PreToolUse 阻断类）
        Path pluginDir = tmp.newFolder("plugin-sec").toPath();
        Files.createDirectories(pluginDir.resolve("hooks"));
        Files.write(pluginDir.resolve("hooks").resolve("hooks.json"), hookJson("exit /b 2").getBytes(StandardCharsets.UTF_8));
        List<HookSystem.PluginHook> secHooks = HookSystem.parsePluginHooks(pluginDir, "sec-policy", null);

        cfg.set("hooks.enabled", "false");
        assertFalse("显式 hooks.enabled=false 暂停用户项目 hook", userOnly.enabled());
        assertFalse(userOnly.matches(HookSystem.PRE_TOOL_USE, "Bash"));
        assertEquals(0, userOnly.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject()).executed);

        userOnly.attachPluginHooks(secHooks);
        assertTrue("安全策略/插件 hook 不受 hooks.enabled=false 关闭", userOnly.enabled());
        assertTrue(userOnly.matches(HookSystem.PRE_TOOL_USE, "Bash"));
        HookSystem.Outcome o = userOnly.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject());
        assertTrue("安全审批策略 hook 仍阻断，不能被绕过", o.blocked);
        assertEquals(1, o.executed);

        // 全部 hook 紧急总闸 hooks.disableAll 仍能拉下
        cfg.set("hooks.disableAll", "true");
        userOnly.bindMasterSwitch(() -> cfg.hooksDisableAll());
        assertFalse(userOnly.enabled());
        assertFalse(userOnly.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject()).blocked);
        cfg.set("hooks.disableAll", "false");

        // hooks.timeoutBehavior：默认 ask；改 deny 后超时阻断
        Path slowDir = tmp.newFolder("slow-hook").toPath();
        Files.createDirectories(slowDir.resolve(".minion"));
        String slowCmd = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                ? "ping -n 5 127.0.0.1 >nul" : "sleep 5";
        String slowJson = "{\"hooks\":{\"PreToolUse\":[{\"matcher\":\"*\",\"hooks\":[{\"type\":\"command\",\"command\":\""
                + slowCmd + "\",\"timeout\":200}]}]}}";
        Files.write(slowDir.resolve(".minion").resolve("cc-hooks.json"), slowJson.getBytes(StandardCharsets.UTF_8));
        HookSystem slow = new HookSystem(slowDir);
        slow.approve(hashOf(slow));
        Config hcfg = Config.load(tmp.newFolder("ht-cfg").toPath());
        slow.bindRuntimeConfig(hcfg);
        HookSystem.Outcome askOut = slow.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject());
        assertTrue(askOut.ask); assertFalse(askOut.blocked);
        assertTrue(askOut.reason.contains("超时"));

        hcfg.set("hooks.timeoutBehavior", "deny");
        HookSystem.Outcome denyOut = slow.run(HookSystem.PRE_TOOL_USE, "Bash", new JsonObject());
        assertTrue("hooks.timeoutBehavior=deny 超时直接阻断", denyOut.blocked);
        assertFalse(denyOut.ask);
        assertTrue(denyOut.reason.contains("deny"));
    }

    @Test public void skillsShellInjectionDefaultOffAndExplicitTrueStillGatesPluginSource() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("skill-work");
        Config cfg = Config.load(dir.resolve("cfg"));
        ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        ToolRegistry registry = new ToolRegistry();
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry,
                new com.minion.core.agent.SystemPromptBuilder(dir.toString() + "/p.md"),
                gate, new RecordingUi(), null, new Workspace(dir.toString()), Session.create(dir.toString(), "m"));
        AtomicInteger runs = new AtomicInteger();
        loop.skillShellRunner = command -> { runs.incrementAndGet(); return "OUT"; };
        Skill shelled = new Skill("shelled", "带 shell", "版本：!`git --version`", "SKILL.md", Skill.SOURCE_GLOBAL);
        Skill pluginSkill = new Skill("ps", "插件 shell", "版本：!`git --version`", "SKILL.md", Skill.SOURCE_PLUGIN);
        loop.setAllSkills(Arrays.asList(shelled, pluginSkill));

        SkillTool tool = new SkillTool(loop);
        assertFalse("出厂默认 skills.shellInjection=false 禁注入", cfg.skillsShellInjection());
        ToolResult off = tool.execute(argsName("shelled"));
        assertFalse(off.ok);
        assertTrue(off.output, off.output.contains("skills.shellInjection"));
        assertEquals(0, runs.get());

        cfg.set("skills.shellInjection", "true");
        ToolResult on = tool.execute(argsName("shelled"));
        assertTrue(on.output, on.ok);
        assertEquals(1, runs.get());
        assertFalse(on.output.isEmpty());

        ToolResult plugin = tool.execute(argsName("ps"));
        assertFalse("即使开启开关插件来源仍禁内联 shell", plugin.ok);
        assertEquals(1, runs.get());
    }

    private static JsonObject argsName(String name) { JsonObject o = new JsonObject(); o.addProperty("name", name); return o; }

    @Test public void sessionCleanupRemovesOnlyExpiredUnprotectedByLastActivity() throws Exception {
        Path sdir = tmp.newFolder("sessions").toPath();
        long now = System.currentTimeMillis();
        long tenDaysAgo = now - java.util.concurrent.TimeUnit.DAYS.toMillis(10);
        long oneDayAgo = now - java.util.concurrent.TimeUnit.DAYS.toMillis(1);

        writeAt(sdir.resolve("old1.json"), "{\"id\":\"old1\"}", tenDaysAgo);
        writeAt(sdir.resolve("old1.queue.json"), "[]", tenDaysAgo);
        Files.createDirectories(sdir.resolve(".events").resolve("old1"));
        writeAt(sdir.resolve(".events").resolve("old1").resolve("1.json"), "{}", tenDaysAgo);
        Files.createDirectories(sdir.resolve(".history").resolve("old1"));
        writeAt(sdir.resolve(".history").resolve("old1").resolve("h.json"), "{}", tenDaysAgo);

        // 快照旧但最近事件新 → 活跃会话绝不删
        writeAt(sdir.resolve("active2.json"), "{\"id\":\"active2\"}", tenDaysAgo);
        Files.createDirectories(sdir.resolve(".events").resolve("active2"));
        writeAt(sdir.resolve(".events").resolve("active2").resolve("2.json"), "{}", oneDayAgo);

        writeAt(sdir.resolve("fresh3.json"), "{\"id\":\"fresh3\"}", oneDayAgo);
        writeAt(sdir.resolve("protected4.json"), "{\"id\":\"protected4\"}", tenDaysAgo);
        writeAt(sdir.resolve(".session-index"), "index-bytes", tenDaysAgo);
        writeAt(sdir.resolve("notes.txt"), "do not touch", tenDaysAgo);

        int cleaned = SessionCleanup.cleanup(sdir, 7, new HashSet<String>(Collections.singleton("protected4")), now);
        assertEquals(1, cleaned);
        assertFalse(Files.exists(sdir.resolve("old1.json")));
        assertFalse(Files.exists(sdir.resolve("old1.queue.json")));
        assertFalse(Files.exists(sdir.resolve(".events").resolve("old1")));
        assertFalse(Files.exists(sdir.resolve(".history").resolve("old1")));

        assertTrue(Files.exists(sdir.resolve("active2.json")));
        assertTrue(Files.exists(sdir.resolve(".events").resolve("active2").resolve("2.json")));
        assertTrue(Files.exists(sdir.resolve("fresh3.json")));
        assertTrue(Files.exists(sdir.resolve("protected4.json")));
        assertTrue(Files.exists(sdir.resolve(".session-index")));
        assertTrue(Files.exists(sdir.resolve("notes.txt")));

        assertEquals("days=0 默认不清理返回 0", 0, SessionCleanup.cleanup(sdir, 0, null, now));
        assertEquals(0, Config.load(tmp.newFolder("c0").toPath()).sessionCleanupPeriodDays());
    }

    private static void writeAt(Path p, String text, long mtime) throws Exception {
        Files.write(p, text.getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtime));
    }
}
