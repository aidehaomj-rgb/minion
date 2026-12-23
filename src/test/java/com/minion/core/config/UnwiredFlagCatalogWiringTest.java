package com.minion.core.config;

import com.minion.core.skills.Skill;
import com.minion.core.tools.ConfigViewTool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionManager;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * C4 + P1-D + 集成核对：原 UNWIRED 键中 P1-D 真实接线 5 项、P1-C 提供运行逻辑的 tools.maxConcurrency 在集成后移出 UNWIRED，
 * 剩 5 项在 UNWIRED（bash.autoBackground / bash.sessionEnv.enabled 两项 DEFERRED_UNWIRED 延期未接线、1 项 glob 弃用、2 项 P0-A 预留）。
 * 本类核对真实展示入口的状态与迁移说明。
 */
public class UnwiredFlagCatalogWiringTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String[] EXPECTED_9 = {
            "hooks.enabled", "hooks.timeoutBehavior", "tools.maxConcurrency", "bash.autoBackground",
            "bash.sessionEnv.enabled", "mcp.trustedConcurrencyServers", "skills.shellInjection",
            "session.cleanupPeriodDays", "glob.ccSemantics"
    };
    private static final String[] WIRED_5 = {
            "hooks.enabled", "hooks.timeoutBehavior", "mcp.trustedConcurrencyServers",
            "skills.shellInjection", "session.cleanupPeriodDays"
    };
    private static final String[] DEFERRED_2 = {
            "bash.autoBackground", "bash.sessionEnv.enabled"
    };
    private static final String[] EXPECTED_5_UNWIRED = {
            "bash.autoBackground", "bash.sessionEnv.enabled",
            "glob.ccSemantics", "recovery.autoRetry.maxAttempts", "recovery.ticketQuery.timeoutMs"
    };

    @Test public void catalogCoversExactlyUnwiredAndEachHasReplacement() {
        for (String key : FeatureFlags.UNWIRED) {
            assertTrue(key, UnwiredFlagCatalog.isUnwired(key));
            assertEquals("未接线不生效", UnwiredFlagCatalog.statusLabel(key));
            assertNotNull(UnwiredFlagCatalog.replacement(key));
            assertFalse(key, UnwiredFlagCatalog.replacement(key).trim().isEmpty());
        }
        assertEquals(FeatureFlags.UNWIRED.size(), UnwiredFlagCatalog.describeAll(null).size());
        assertEquals("UNWIRED 目录现有 5 个键（2 项延期未接线 + glob 弃用 + 2 P0-A 预留）", 5, FeatureFlags.UNWIRED.size());
        for (String key : EXPECTED_5_UNWIRED) {
            assertFalse("应在 UNWIRED 中: " + key, FeatureFlags.wired(key));
            assertTrue(UnwiredFlagCatalog.isUnwired(key));
        }
        for (String key : WIRED_5) {
            assertTrue("P1-D 已接线键不得留在 UNWIRED: " + key, FeatureFlags.wired(key));
            assertFalse(UnwiredFlagCatalog.isUnwired(key));
            assertEquals(FeatureWiringStatusCatalog.Status.WIRED, FeatureWiringStatusCatalog.statusOf(key));
        }
        assertTrue("tools.maxConcurrency 已接线，不得留在 UNWIRED", FeatureFlags.wired("tools.maxConcurrency"));
        assertFalse(UnwiredFlagCatalog.isUnwired("tools.maxConcurrency"));
        assertEquals(FeatureWiringStatusCatalog.Status.WIRED, FeatureWiringStatusCatalog.statusOf("tools.maxConcurrency"));
        assertFalse(UnwiredFlagCatalog.isUnwired("hooks.disableAll"));
        assertEquals("", UnwiredFlagCatalog.statusLabel("hooks.disableAll"));
    }

    @Test public void featureFlagsRenderAndConfigToolWireAlternativesForAllEleven() throws Exception {
        Path dir = tmp.newFolder("cfg-render").toPath();
        Config c = Config.load(dir);
        c.set("hooks.enabled", "false");
        FeatureFlags flags = new FeatureFlags(c);

        for (String key : EXPECTED_5_UNWIRED) {
            String filtered = flags.render(key);
            assertTrue(key, filtered.contains(key));
            assertTrue(key + " UNWIRED 渲染须含说明: " + filtered,
                    UnwiredFlagCatalog.describeForAdmin(key, c).contains("未接线不生效"));
            assertNotNull(UnwiredFlagCatalog.replacement(key));
        }
        for (String key : DEFERRED_2) {
            String view = flags.render(key);
            assertTrue(view, view.contains("未接线延期"));
            assertTrue(view, view.contains("当前版本不生效"));
            assertTrue(view, view.contains("本次开发未接入 ProcessTool/后台调度"));
            assertTrue(view, view.contains("DEFERRED_UNWIRED"));
            assertFalse("延期未接线项不得出现合并后自动生效误导文案: " + view, view.contains("合并后自动生效"));
            assertFalse("延期未接线项在本状态页不可编辑", FeatureWiringStatusCatalog.uiEditable(key));
        }
        String maxConcView = flags.render("tools.maxConcurrency");
        assertTrue(maxConcView, maxConcView.contains("已接线生效"));
        assertTrue(maxConcView, maxConcView.contains("tools.orderedConcurrency.enabled=true"));
        assertFalse(maxConcView.contains("合并后自动生效"));
        String globView = flags.render("glob.ccSemantics");
        assertTrue(globView, globView.contains("弃用") && globView.contains("当前版本不生效"));
        assertFalse(FeatureWiringStatusCatalog.uiEditable("glob.ccSemantics"));

        for (String key : WIRED_5) {
            String view = flags.render(key);
            assertTrue(key + " 已接线项渲染须显示已接线生效: " + view, view.contains("已接线生效"));
            assertTrue(view, view.contains("迁移与回滚"));
        }

        String hookView = flags.render("hooks.enabled");
        assertFalse("说明里不得出现「可关闭 Hook」误导文案: " + hookView, hookView.contains("可关闭 Hook"));
        assertTrue("应说明插件/安全策略 hook 不受 hooks.enabled=false 关闭: " + hookView, hookView.contains("不受它关闭"));
        assertTrue(hookView, hookView.contains("hooks.disableAll"));

        ConfigViewTool configTool = new ConfigViewTool(flags);
        ToolResult tr = configTool.execute(queryOf("hooks.enabled"));
        assertTrue(tr.ok);
        assertTrue(tr.output, tr.output.contains("不受它关闭"));
        ToolResult allTr = configTool.execute(queryOf(""));
        for (String key : EXPECTED_9) assertTrue(allTr.output.contains(key));
        assertFalse(new FeatureFlags(c).render("hooks.disableAll").contains("未接线不生效"));
    }

    @Test public void doctorRealEntrypointReportsUnwiredSection() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        MockWebServer loopback = new MockWebServer();
        loopback.start();
        loopback.enqueue(new MockResponse().setResponseCode(200));
        try {
            String cfgText = "hooks.enabled=false\nmodel.url=" + loopback.url("/").toString() + "\n";
            Files.write(jar.resolve("config.properties"), cfgText.getBytes(StandardCharsets.UTF_8));
            SessionManager manager = new SessionManager(new ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.APPROVE; }
            }, Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar), new ArrayList<Skill>(), null, null);
            try {
                String doctor = manager.doctorText();
                String unwiredLine = lineContaining(doctor, "未接线配置项");
                assertTrue("真实 /doctor 入口应输出「未接线配置项」项:\n" + doctor, unwiredLine != null);
                assertTrue(unwiredLine, unwiredLine.contains("未接线不生效"));
                assertTrue(unwiredLine, unwiredLine.contains("hooks.disableAll=true"));
                assertFalse("我们的 doctor 行本身不应为探测失败", unwiredLine.contains("[失败]"));
                for (String key : EXPECTED_5_UNWIRED) assertTrue("doctor 行应点名 UNWIRED 键 " + key, unwiredLine.contains(key));
                assertFalse("doctor UNWIRED 行不得再把已接线的 tools.maxConcurrency 列为未接线", unwiredLine.contains("tools.maxConcurrency"));

                String nineLine = lineContaining(doctor, "九项配置生效状态");
                assertNotNull("doctor 应输出九项配置生效状态行", nineLine);
                for (String key : EXPECTED_9) assertTrue(nineLine, nineLine.contains(key));
            } finally {
                manager.shutdown();
            }
        } finally {
            loopback.shutdown();
        }
    }

    @Test public void shippedDefaultsCommentsMatchCodeTruth() throws Exception {
        Path repo = repoRoot();
        String configProps = readUtf8(repo.resolve("src/resource/config.properties"));
        String replica = readUtf8(repo.resolve("src/resource/replica-offline.properties"));
        String cfgJava = readUtf8(repo.resolve("src/main/java/com/minion/core/config/Config.java"));
        String loader = readUtf8(repo.resolve("src/main/java/com/minion/core/context/InstructionLoader.java"));
        String assembler = readUtf8(repo.resolve("src/main/java/com/minion/gui/session/ToolAssembler.java"));

        assertTrue(configProps.contains("浏览器插件默认启用（BrowserConfig.enabled=true"));
        assertFalse(configProps.contains("浏览器插件默认是关的"));
        assertTrue(cfgJava.contains("instructions.enabled 默认 true"));
        assertTrue(cfgJava.contains("toolsearch.enabled 默认 true"));
        assertTrue(loader.contains("instructions.enabled 默认 true"));
        assertTrue(assembler.contains("toolsearch.enabled 默认 true"));

        assertTrue(Config.load(tmp.newFolder("v").toPath()).instructionsEnabled());
        assertTrue(Config.load(tmp.newFolder("v2").toPath()).toolSearchEnabled());
        assertTrue(new com.minion.core.tools.plugin.BrowserConfig().enabled);

        assertTrue(configProps.contains("skills.shellInjection=false"));
        assertFalse("技能注入默认必须关闭", Config.load(tmp.newFolder("shell-default").toPath()).skillsShellInjection());
        assertFalse("离线预设注释不得再说 hooks 两项未接线", replica.contains("hooks.enabled 与 hooks.timeoutBehavior 均为未接线键"));

        for (String wiredNew : new String[]{"applyPatch.fuzzyWhitespace.enabled", "applyPatch.unicodePunctuation.enabled",
                "edit.fallbackNormalize.enabled", "tools.toolArgs.coerceScalars.enabled",
                "tools.progressive.enabled", "tools.progressive.modelTiers", "tools.progressive.supportsToolReference"}) {
            assertTrue(wiredNew + " 必须在模板里", configProps.contains(wiredNew + "="));
            assertFalse(wiredNew + " 不得放进 UNWIRED", FeatureFlags.UNWIRED.contains(wiredNew));
        }
    }

    @Test public void recoveryAutoRetryAndTicketTimeoutExplainProductionAlternativeInRealViews() throws Exception {
        Path dir = tmp.newFolder("cfg-rec-unwired").toPath();
        Config c = Config.load(dir);
        c.set("recovery.autoRetry.maxAttempts", "5");
        c.set("recovery.ticketQuery.timeoutMs", "1200");
        FeatureFlags flags = new FeatureFlags(c);
        for (String key : new String[]{"recovery.autoRetry.maxAttempts", "recovery.ticketQuery.timeoutMs"}) {
            assertFalse(FeatureFlags.wired(key));
            String rendered = flags.render(key);
            assertTrue(rendered, rendered.contains("未接线不生效"));
            assertTrue(rendered, rendered.contains("不自动"));
            String admin = UnwiredFlagCatalog.describeForAdmin(key, c);
            assertTrue(admin, admin.contains("人工核对"));
            assertTrue(admin, admin.contains("夹具") || admin.contains("测试"));
            assertFalse(UnwiredFlagCatalog.doctorSummary(c).contains("9 项均为"));
        }
        assertTrue("账本观测与 Esc 宿主事实开关仍是已接线开关", FeatureFlags.wired("recovery.ledger.enabled"));
        assertFalse(flags.render("recovery.ledger.enabled").contains("未接线不生效"));
        assertEquals(5, c.recoveryAutoRetryMaxAttempts());
        assertEquals(1200, c.recoveryTicketQueryTimeoutMs());
    }

    private static com.google.gson.JsonObject queryOf(String q) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject(); o.addProperty("query", q); return o;
    }

    private static String lineContaining(String text, String needle) {
        for (String line : text.split("\\r?\\n")) if (line.contains(needle)) return line;
        return null;
    }

    private static Path repoRoot() {
        Path dir = java.nio.file.Paths.get("").toAbsolutePath().normalize();
        for (int i = 0; i < 4 && dir != null; i++) {
            if (Files.exists(dir.resolve("src/main/java"))) return dir;
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到仓库根");
    }

    private static String readUtf8(Path p) throws Exception {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
