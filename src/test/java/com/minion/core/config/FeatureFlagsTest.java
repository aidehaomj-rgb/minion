package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * FeatureFlags 验收（v2.4 §13.1）：统一读取、来源追溯（默认/显式/会话覆盖三层）、
 * 未知键告警不炸、/config 视图、缓存失效（清除覆盖）。
 */
public class FeatureFlagsTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 注入纯净默认资源（classpath）+ 显式外部覆盖，隔离本机真实配置 */
    private Config configWith(String externalLines) throws Exception {
        Path dir = tmp.newFolder().toPath();
        Config c = Config.load(dir, "/featureflags-test.properties");
        if (externalLines != null && !externalLines.isEmpty()) {
            // load() 首次会生成外部文件（内容=默认资源）；追加显式覆盖后重载
            Path ext = dir.resolve("config.properties");
            Files.write(ext, (new String(Files.readAllBytes(ext), StandardCharsets.UTF_8)
                    + externalLines).getBytes(StandardCharsets.UTF_8));
            c = Config.load(dir, "/featureflags-test.properties");
        }
        return c;
    }

    @Test public void catalogCoversSwitchTable() {
        // 14.3 总表抽查：安全例外与 legacy 默认
        assertTrue(FeatureFlags.known("permission.engine.v2"));
        assertTrue(FeatureFlags.known("read.ccSemantics"));
        assertTrue(FeatureFlags.known("session.transcript.jsonl"));
        for (FeatureFlags.Flag f : FeatureFlags.catalog()) {
            assertNotNull(f.section);
            assertNotNull(f.scope);
            assertFalse(f.key.isEmpty());
        }
        FeatureFlags.Flag secret = find("secret.store.v2");
        assertTrue(secret.securityException);
        assertEquals("true", secret.legacyDefault);
        FeatureFlags.Flag read = find("read.ccSemantics");
        assertFalse(read.securityException);
        assertEquals("false", find("hooks.enabled").legacyDefault);
        // 2026-12-02 毕业为默认开启的几项
        for (String graduated : new String[]{"read.ccSemantics", "instructions.enabled", "toolsearch.enabled",
                "tools.parallel.metadataDriven", "memory.dream.enabled"})
            assertEquals(graduated, "true", find(graduated).legacyDefault);
    }

    /** 2026-12-10 审计 P2：生效范围按实际读取点标；凭据保护、脚本工具免确认两个开关以前漏收进目录 */
    @Test public void scopesFollowWhereTheSwitchIsActuallyReadAndNoDocumentedSwitchIsMissing() throws Exception {
        assertEquals("Qwen 并行工具调用的出厂值在 SessionManager 构造时设一次：改了要重启", "重启",
                find("llm.qwen.parallelToolCalls").scope);
        assertEquals("另两个是建会话 / 装载会话时读的", "新会话", find("context.preservePrefixCache").scope);
        assertEquals("新会话", find("tools.schemaRouter.enabled").scope);

        FeatureFlags.Flag protect = find("credentials.protect");
        assertNotNull("credentials.protect 要进目录，否则 /config 查不到它的来源", protect);
        assertEquals("true", protect.legacyDefault);
        assertTrue("默认开，关掉就退回明文落盘：按安全例外标注", protect.securityException);
        assertEquals("重启", protect.scope);
        assertEquals("false", find("plugins.scriptTools.readOnlySkipConfirm").legacyDefault);
        assertEquals("重启", find("plugins.scriptTools.readOnlySkipConfirm").scope);

        FeatureFlags flags = new FeatureFlags(configWith("credentials.protect=false\n"));
        assertEquals("false", flags.value("credentials.protect"));
        assertEquals("config.properties（显式）", flags.source("credentials.protect"));
    }

    private static FeatureFlags.Flag find(String key) {
        for (FeatureFlags.Flag f : FeatureFlags.catalog()) if (f.key.equals(key)) return f;
        return null;
    }

    @Test public void readsDefaultValueWithSourceTrace() throws Exception {
        FeatureFlags flags = new FeatureFlags(configWith(null));
        assertFalse(flags.enabled("read.ccSemantics"));   // 本测试的 classpath 默认资源里显式写的是 false
        assertEquals("默认值（legacy）", flags.source("read.ccSemantics"));
        assertTrue(flags.enabled("secret.store.v2"));
        assertEquals("默认值（legacy）", flags.source("secret.store.v2"));
    }

    @Test public void explicitExternalOverrideWinsAndTraces() throws Exception {
        FeatureFlags flags = new FeatureFlags(configWith("read.ccSemantics=true\nhooks.timeoutBehavior=deny\n"));
        assertTrue(flags.enabled("read.ccSemantics"));
        assertEquals("config.properties（显式）", flags.source("read.ccSemantics"));
        assertEquals("deny", flags.value("hooks.timeoutBehavior"));
        assertEquals("config.properties（显式）", flags.source("hooks.timeoutBehavior"));
        // 未动过的键仍是默认来源
        assertEquals("默认值（legacy）", flags.source("secret.store.v2"));
    }

    /** 会话内存覆盖 = 最高层：压过显式配置；清除后回落（缓存失效语义） */
    @Test public void sessionOverrideIsHighestLayerAndClearable() throws Exception {
        FeatureFlags flags = new FeatureFlags(configWith("hooks.enabled=true\n"));
        assertTrue(flags.enabled("hooks.enabled"));
        flags.override("hooks.enabled", "false");
        assertFalse(flags.enabled("hooks.enabled"));
        assertEquals("会话内存覆盖", flags.source("hooks.enabled"));
        // 清除覆盖 → 回落到 config.properties 显式值
        flags.override("hooks.enabled", null);
        assertTrue(flags.enabled("hooks.enabled"));
        assertEquals("config.properties（显式）", flags.source("hooks.enabled"));
        // 全量清除（新会话语义）
        flags.override("bash.analyzer.enabled", "false");
        flags.clearOverrides();
        assertTrue(flags.enabled("bash.analyzer.enabled"));
        assertEquals("默认值（legacy）", flags.source("bash.analyzer.enabled"));
    }

    /** 未知键：返回 Config 原始读取（不炸），目录不含该键 */
    @Test public void unknownKeyWarnsButDoesNotThrow() throws Exception {
        FeatureFlags flags = new FeatureFlags(configWith(null));
        assertFalse(FeatureFlags.known("no.such.flag"));
        assertNull(flags.value("no.such.flag"));   // config.properties 也没有 → null
        assertEquals("默认值（legacy）", flags.source("no.such.flag"));
    }

    /** /config 视图：含值/来源/生效范围/安全例外标注；过滤词生效 */
    @Test public void renderShowsValueSourceScopeAndFilter() throws Exception {
        FeatureFlags flags = new FeatureFlags(configWith(null));
        String all = flags.render(null);
        assertTrue(all.contains("read.ccSemantics"));
        assertTrue(all.contains("默认值（legacy）"));
        assertTrue(all.contains("安全修复例外"));
        String filtered = flags.render("secret");
        assertTrue(filtered.contains("secret.store.v2"));
        assertFalse(filtered.contains("read.ccSemantics"));
    }

    /** 命令行 --config 的覆盖不写文件：来源要照实说。以前报成「config.properties（显式）」，用户照着去找，文件里没有那一行
     *  （2026-12-13 配置事实表） */
    @Test public void transientOverrideIsReportedAsSuch() throws Exception {
        Path dir = tmp.newFolder().toPath();
        Config config = Config.load(dir, "/featureflags-test.properties");
        FeatureFlags flags = new FeatureFlags(config);
        assertFalse(flags.enabled("team.enabled"));
        assertEquals("默认值（legacy）", flags.source("team.enabled"));
        ConfigOverrides.apply(config, java.util.Arrays.asList("team.enabled=true"));
        assertTrue(flags.enabled("team.enabled"));
        assertEquals("运行期覆盖（--config）", flags.source("team.enabled"));
        assertTrue(flags.render("team.enabled").contains("运行期覆盖（--config）"));
        assertFalse("覆盖不写文件", new String(Files.readAllBytes(dir.resolve("config.properties")), StandardCharsets.UTF_8)
                .contains("team.enabled=true"));
        // 空值的覆盖视同没给（与 get() 一致）
        ConfigOverrides.apply(config, java.util.Arrays.asList("team.enabled="));
        assertFalse(flags.enabled("team.enabled"));
        assertEquals("默认值（legacy）", flags.source("team.enabled"));
    }

    /** 秘密一类的键只显示有没有设置；额度键（maxTokens 等）是数量不是凭据，照常显示 */
    @Test public void secretsAreMaskedInTheView() throws Exception {
        FeatureFlags flags = new FeatureFlags(configWith("mcp.ssl.trustStorePassword=s3cret-pw\n"));
        String view = flags.render("trustStorePassword");
        assertFalse("口令不能出现在视图里: " + view, view.contains("s3cret-pw"));
        assertTrue(view.contains("(已设置)"));
        assertTrue(view.contains("config.properties（显式）"));
        assertFalse(FeatureFlags.secretKey("agent.run.maxTokens"));
        assertFalse(FeatureFlags.secretKey("agent.child.maxTokensPerRun"));
        assertFalse(FeatureFlags.secretKey("agent.task.tokenBudget"));
        assertTrue(FeatureFlags.secretKey("model.key"));
        assertEquals("30000000", FeatureFlags.display("agent.run.maxTokens", "30000000"));
        assertEquals("(空)", FeatureFlags.display("model.key", " "));
        assertEquals("changeit", FeatureFlags.display("x", "changeit"));
    }

    /** 目录里没有读取点的开关：视图标「未接线」，不让人以为设了就生效（2026-12-13 配置事实表） */
    @Test public void unwiredSwitchesAreMarkedInTheView() throws Exception {
        FeatureFlags flags = new FeatureFlags(configWith("hooks.timeoutBehavior=deny\n"));
        String view = flags.render("hooks.timeoutBehavior");
        assertTrue(view, view.contains("deny"));
        assertTrue("P1-D 已接线键应显示真实生效状态: " + view, view.contains("已接线生效"));
        assertFalse(view.contains("未接线"));
        assertTrue(FeatureFlags.wired("hooks.timeoutBehavior"));
        assertTrue(FeatureFlags.wired("hooks.enabled"));
        String unwiredView = flags.render("bash.autoBackground");
        assertTrue(unwiredView, unwiredView.contains("EXTERNAL_WIRED_PENDING_MERGE") || unwiredView.contains("当前版本不生效"));
        assertFalse(FeatureFlags.wired("bash.autoBackground"));
        assertFalse(FeatureFlags.wired("glob.ccSemantics"));
        assertFalse(flags.render("team.enabled").contains("未接线"));
        assertTrue(FeatureFlags.wired("credentials.protect"));
    }

    /**
     * 能力补齐 WP7：前缀稳定开着时工具结果预算不生效。以前 /config 里 toolResults.budget.enabled 照样显示 true，
     * 只有 config.properties 的注释里提了一句——现在那一行标「不生效」，最前面给一行实际生效的策略
     */
    @Test public void aBudgetMaskedByPrefixStabilityIsMarkedAsNotEffectiveInTheView() throws Exception {
        FeatureFlags masked = new FeatureFlags(configWith("toolResults.budget.enabled=true\n"));
        String view = masked.render("budget");
        assertTrue(view, view.contains("toolResults.budget.enabled"));
        assertTrue("配置里写着的值照实显示", view.contains("true"));
        assertTrue(view, view.contains("实际上下文策略"));
        assertTrue(view, view.contains(ContextStrategy.PREFIX_STABLE));
        assertTrue(view, view.contains("[不生效：被 context.preservePrefixCache=true 压住"));
        // 策略 B：两个键配合得当，不标
        FeatureFlags bounded = new FeatureFlags(configWith(
                "toolResults.budget.enabled=true\ncontext.preservePrefixCache=false\n"));
        String boundedView = bounded.render("toolResults.budget.enabled");
        assertTrue(boundedView, boundedView.contains(ContextStrategy.BOUNDED));
        assertFalse(boundedView, boundedView.contains("不生效"));
        // 预算没开：没有可压住的东西
        assertFalse(new FeatureFlags(configWith(null)).render("budget").contains("不生效"));
    }

    @Test public void theStrategyLineAppearsWhenTheFilterMatchesEitherContextKeyOrNothing() throws Exception {
        FeatureFlags flags = new FeatureFlags(configWith(null));
        assertTrue(flags.render(null).contains("实际上下文策略"));
        assertTrue("/config context", flags.render("context").contains("实际上下文策略"));
        assertTrue("/config preservePrefixCache", flags.render("preservePrefixCache").contains("实际上下文策略"));
        assertTrue("/config toolResults", flags.render("toolResults").contains("实际上下文策略"));
        assertFalse("与上下文策略无关的过滤词不带这一行: " + flags.render("team.enabled"),
                flags.render("team.enabled").contains("实际上下文策略"));
        assertFalse(flags.render("secret").contains("实际上下文策略"));
    }
}
