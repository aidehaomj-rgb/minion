package com.minion.core.config;

import com.minion.core.context.ContextManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.*;

/** 2.4.35 默认开关核验：分层压缩、工具预算、批次扩展缺键默认 true，只读并发按序仍默认 false；显式 false 可回退。 */
public class DefaultOnSwitches2435Test {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** featureflags-test.properties 不含这三个键与 tools.orderedConcurrency.enabled，正好模拟老配置缺键。 */
    private Config configMissingSwitches() throws Exception {
        Path dir = tmp.newFolder().toPath();
        return Config.load(dir, "/featureflags-test.properties");
    }

    @Test public void missingKeysDefaultToTrueExceptOrderedConcurrency() throws Exception {
        Config config = configMissingSwitches();
        assertNull(config.get("context.layeredCompaction.enabled", null));
        assertNull(config.get("context.toolBudget.enabled", null));
        assertNull(config.get("tools.batch.extendedSchema.enabled", null));

        SessionContextConfig sc = new SessionContextConfig(config);
        assertTrue(sc.layeredCompactionEnabled);
        assertTrue(sc.toolBudgetEnabled);
        assertTrue(sc.toolExternalizeEnabled);
        assertEquals("balanced", sc.toolBudgetTier);
        assertTrue(new SessionContextConfig().layeredCompactionEnabled);
        assertTrue(new SessionContextConfig().toolBudgetEnabled);

        assertTrue(config.batchExtendedSchemaEnabled());
        FeatureFlags flags = new FeatureFlags(config);
        assertEquals("true", flags.value("tools.batch.extendedSchema.enabled"));
        assertTrue(flags.enabled("tools.batch.extendedSchema.enabled"));
        assertEquals("true", findCatalog("tools.batch.extendedSchema.enabled").legacyDefault);

        assertFalse(config.toolsOrderedConcurrencyEnabled());
        assertEquals("false", flags.value("tools.orderedConcurrency.enabled"));
        assertFalse(flags.enabled("tools.orderedConcurrency.enabled"));
        assertEquals("false", findCatalog("tools.orderedConcurrency.enabled").legacyDefault);

        ContextManager cm = new ContextManager(200000, 0.8, 24, null, 0);
        assertTrue(cm.layeredCompactionEnabled());
        assertTrue(cm.toolBudgetLiveEnabled());
    }

    @Test public void explicitFalseRollsBackAllThreeSwitches() throws Exception {
        Config config = configMissingSwitches();
        config.set("context.layeredCompaction.enabled", "false");
        config.set("context.toolBudget.enabled", "false");
        config.set("tools.batch.extendedSchema.enabled", "false");

        SessionContextConfig sc = SessionContextConfig.fromConfig(config);
        assertFalse(sc.layeredCompactionEnabled);
        assertFalse(sc.toolBudgetEnabled);
        assertFalse(config.batchExtendedSchemaEnabled());
        assertEquals("false", new FeatureFlags(config).value("tools.batch.extendedSchema.enabled"));

        ContextManager cm = new ContextManager(200000, 0.8, 24, null, 0);
        cm.applySessionContextConfig(sc);
        assertFalse(cm.layeredCompactionEnabled());
        assertFalse(cm.toolBudgetLiveEnabled());
    }

    private static FeatureFlags.Flag findCatalog(String key) {
        for (FeatureFlags.Flag f : FeatureFlags.catalog()) if (key.equals(f.key)) return f;
        throw new AssertionError("开关不在 FeatureFlags 目录: " + key);
    }
}
