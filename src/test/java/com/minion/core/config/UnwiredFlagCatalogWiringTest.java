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
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * C4：11 个 UNWIRED 假开关（原 9 个 + P0-A 预留未接线 2 个）在真实展示入口（FeatureFlags.render / /config 同源、Config 工具、SessionManager /doctor）
 * 全部带「未接线不生效」与非空替代说明，并核对默认值注释修正。
 */
public class UnwiredFlagCatalogWiringTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String[] EXPECTED_9 = {
            "hooks.enabled", "hooks.timeoutBehavior", "tools.maxConcurrency", "bash.autoBackground",
            "bash.sessionEnv.enabled", "mcp.trustedConcurrencyServers", "skills.shellInjection",
            "session.cleanupPeriodDays", "glob.ccSemantics"
    };
    private static final String[] EXPECTED_11 = {
            "hooks.enabled", "hooks.timeoutBehavior", "tools.maxConcurrency", "bash.autoBackground",
            "bash.sessionEnv.enabled", "mcp.trustedConcurrencyServers", "skills.shellInjection",
            "session.cleanupPeriodDays", "glob.ccSemantics",
            "recovery.autoRetry.maxAttempts", "recovery.ticketQuery.timeoutMs"
    };

    @Test public void catalogCoversExactlyUnwiredAndEachHasReplacement() {
        for (String key : FeatureFlags.UNWIRED) {
            assertTrue(key, UnwiredFlagCatalog.isUnwired(key));
            assertEquals("未接线不生效", UnwiredFlagCatalog.statusLabel(key));
            assertNotNull(UnwiredFlagCatalog.replacement(key));
            assertFalse(key, UnwiredFlagCatalog.replacement(key).trim().isEmpty());
        }
        assertEquals(FeatureFlags.UNWIRED.size(), UnwiredFlagCatalog.describeAll(null).size());
        assertEquals("UNWIRED 目录共 11 个键", 11, FeatureFlags.UNWIRED.size());
        for (String key : EXPECTED_9) {
            assertFalse("原 9 个预期键必须在 UNWIRED 中: " + key, FeatureFlags.wired(key));
            assertTrue(UnwiredFlagCatalog.isUnwired(key));
        }
        for (String key : EXPECTED_11) {
            assertTrue(UnwiredFlagCatalog.isUnwired(key));
        }
        assertFalse(UnwiredFlagCatalog.isUnwired("hooks.disableAll"));
        assertEquals("", UnwiredFlagCatalog.statusLabel("hooks.disableAll"));
    }

    @Test public void featureFlagsRenderAndConfigToolWireAlternativesForAllEleven() throws Exception {
        Path dir = tmp.newFolder("cfg-render").toPath();
        Config c = Config.load(dir);
        c.set("hooks.enabled", "false"); // 模拟管理员误把假开关写成 false
        FeatureFlags flags = new FeatureFlags(c);

        String all = flags.render(null);
        for (String key : EXPECTED_11) {
            String filtered = flags.render(key);
            assertTrue("render 过滤后应含该键 " + key, filtered.contains(key));
            assertTrue(key + " render 须含「未接线不生效」: " + filtered, filtered.contains("未接线不生效"));
            assertTrue(key + " render 须含替代说明: " + filtered, filtered.contains("替代"));
            assertTrue(key + " 目录级说明同样含未接线不生效", UnwiredFlagCatalog.describeForAdmin(key, c).contains("未接线不生效"));
            assertTrue(key, flags.render(key).contains("未接线不生效"));
        }

        String hookView = flags.render("hooks.enabled");
        assertTrue(hookView.contains("未接线不生效；真正关停请设 hooks.disableAll=true"));
        assertFalse("说明里不得出现「可关闭 Hook」误导文案: " + hookView, hookView.contains("可关闭 Hook"));
        assertTrue("应说明 hooks.enabled=false 关不掉 Hook: " + hookView, hookView.contains("关不掉 Hook"));

        // 真实展示入口 2：Config 工具（ConfigViewTool.execute）
        ConfigViewTool configTool = new ConfigViewTool(flags);
        ToolResult tr = configTool.execute(queryOf("hooks.enabled"));
        assertTrue(tr.ok);
        assertTrue(tr.output, tr.output.contains("未接线不生效；真正关停请设 hooks.disableAll=true"));
        ToolResult allTr = configTool.execute(queryOf(""));
        for (String key : EXPECTED_11) assertTrue(allTr.output.contains(key));
        assertEquals(11, countOccurrences(allTr.output, "未接线不生效"));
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

                String row = lineContaining(doctor, "未接线配置项");
                for (String key : EXPECTED_11) assertTrue("doctor 行应点名键 " + key, row.contains(key));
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

        // 新增已接线键绝不能放进 UNWIRED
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
        // 向后兼容读取 getter 仍返回值（仅测试/预留读取）
        assertEquals(5, c.recoveryAutoRetryMaxAttempts());
        assertEquals(1200, c.recoveryTicketQueryTimeoutMs());
    }

    private static com.google.gson.JsonObject queryOf(String q) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject(); o.addProperty("query", q); return o;
    }

    private static int countOccurrences(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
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
