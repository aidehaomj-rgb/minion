package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.*;

/** P3-5：配置状态页的只读说明前后一致；tools.maxConcurrency 的门控前提放在最前，不让人只看「已接线生效」就当它当前生效。 */
public class FeatureWiringStatusCatalogTest {
    private static final String GATE_KEY = "tools.orderedConcurrency.enabled";

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 状态页的输入框只是展示：已接线的项和未生效的项一样不能在那里改，摘要里不能只给后者写「禁止在本页修改」。 */
    @Test public void everyRowSaysTheStatusPageIsReadOnly() throws Exception {
        Config cfg = Config.load(tmp.newFolder().toPath());
        for (FeatureWiringStatusCatalog.Row row : FeatureWiringStatusCatalog.rows(cfg)) {
            assertTrue(row.key + " 的摘要要写明本页只读：" + row.summary,
                    row.summary.contains("本页只读总览，修改请用配置文件并看生效前提说明"));
            assertFalse(row.key + " 不再只给未生效的行写「禁止在本页修改」：" + row.summary, row.summary.contains("禁止在本页修改"));
            assertTrue(row.key + " 状态与生效条件照旧在摘要里：" + row.summary,
                    row.summary.contains(row.statusLabel) && row.summary.contains(row.condition));
        }
        assertTrue(FeatureWiringStatusCatalog.row("tools.maxConcurrency", cfg).summary.contains("已接线生效"));
        assertTrue(FeatureWiringStatusCatalog.row("glob.ccSemantics", cfg).summary.contains("当前版本不生效"));
    }

    /** 出厂默认门控是关的：这一项的说明先说不生效、再说怎么开，最后才是「已接线生效」。状态码和可编辑规则不变。 */
    @Test public void maxConcurrencyLeadsWithTheGateCaveatWhileTheGateIsOff() throws Exception {
        Config cfg = Config.load(tmp.newFolder().toPath());
        assertFalse(cfg.toolsOrderedConcurrencyEnabled());

        FeatureWiringStatusCatalog.Row row = FeatureWiringStatusCatalog.row("tools.maxConcurrency", cfg);
        assertEquals(FeatureWiringStatusCatalog.Status.WIRED, row.status);
        assertTrue(FeatureWiringStatusCatalog.uiEditable("tools.maxConcurrency"));
        assertTrue("生效条件先写当前门控没开：" + row.condition, row.condition.startsWith("当前门控未开启"));
        assertTrue(row.condition.contains(GATE_KEY + "=true"));
        assertFalse("不再把「已接线」放在最前面：" + row.condition, row.condition.startsWith("已接线"));

        String suffix = FeatureWiringStatusCatalog.renderSuffix("tools.maxConcurrency", true);
        assertTrue(suffix, suffix.contains("门控未开启时不生效（开启 " + GATE_KEY + " 后按上限并行）"));
        assertTrue(suffix, suffix.indexOf("门控未开启时不生效") < suffix.indexOf("已接线生效"));

        String view = new FeatureFlags(cfg).render("tools.maxConcurrency");   // /config 里的一行
        int caveatAt = view.indexOf("门控未开启时不生效"), wiredAt = view.indexOf("已接线生效"), currentAt = view.indexOf("当前门控未开启");
        assertTrue(view, caveatAt >= 0 && wiredAt > caveatAt);
        assertTrue(view, currentAt >= 0 && view.indexOf("ReadWriteToolScheduler") > currentAt);
    }

    @Test public void maxConcurrencySaysTheGateIsOpenOnceItIs() throws Exception {
        Path dir = tmp.newFolder().toPath();
        Config.load(dir).set(GATE_KEY, "true");
        Config cfg = Config.load(dir);
        assertTrue(cfg.toolsOrderedConcurrencyEnabled());

        FeatureWiringStatusCatalog.Row row = FeatureWiringStatusCatalog.row("tools.maxConcurrency", cfg);
        assertEquals(FeatureWiringStatusCatalog.Status.WIRED, row.status);
        assertTrue("生效条件先写当前门控开着：" + row.condition, row.condition.startsWith("当前门控已开启"));
        assertTrue(row.condition.contains(GATE_KEY + "=true"));
        String view = new FeatureFlags(cfg).render("tools.maxConcurrency");
        assertTrue(view, view.contains("[已接线生效：门控已开启，按该上限并行]"));
        assertFalse("门控开着就不再说它不生效：" + view, view.contains("门控未开启时不生效"));
    }

    /** 其余已接线项的后缀不变。 */
    @Test public void otherWiredKeysKeepTheirSuffix() {
        assertEquals("  [已接线生效：仅用户项目 Hook，插件/安全策略 Hook 不受它关闭]",
                FeatureWiringStatusCatalog.renderSuffix("hooks.enabled", true));
        assertEquals("  [DEFERRED_UNWIRED：未接线延期（当前版本不生效）]",
                FeatureWiringStatusCatalog.renderSuffix("bash.autoBackground", true));
        assertEquals("  [未接线：设了不生效]", FeatureWiringStatusCatalog.renderSuffix("some.plain.key", false));
    }
}
