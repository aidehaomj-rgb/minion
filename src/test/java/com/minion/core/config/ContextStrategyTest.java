package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 上下文策略的判定（能力补齐 WP7）：“前缀稳定”与“工具结果预算”目的相反，两个都开着时预算是假开启。
 * 这里核对四种组合各叫什么、告警怎么说、取值口径与会话实际读的一致；/config、两个 doctor、无界面 init 事件
 * 都建立在这一份判定上。它只判定和说明，不改任何配置。
 */
public class ContextStrategyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Config configWith(String externalLines) throws Exception {
        Path dir = tmp.newFolder().toPath();
        Config c = Config.load(dir, "/featureflags-test.properties");
        if (externalLines != null && !externalLines.isEmpty()) {
            Path ext = dir.resolve("config.properties");
            Files.write(ext, (new String(Files.readAllBytes(ext), StandardCharsets.UTF_8)
                    + externalLines).getBytes(StandardCharsets.UTF_8));
            c = Config.load(dir, "/featureflags-test.properties");
        }
        return c;
    }

    @Test public void theFourCombinationsAreNamedByWhatActuallyTakesEffect() {
        assertEquals(ContextStrategy.PREFIX_STABLE, ContextStrategy.of(true, false, 2000, false, 60).name());
        ContextStrategy.Effective masked = ContextStrategy.of(true, true, 2000, false, 60);
        assertEquals("前缀稳定开着：预算开着也只能是 A（它不生效）", ContextStrategy.PREFIX_STABLE, masked.name());
        assertTrue(masked.budgetRequested);
        assertTrue("两个都开着 = 假开启", masked.budgetMasked);
        assertFalse("配置里开着不算生效", masked.budgetEffective);
        ContextStrategy.Effective bounded = ContextStrategy.of(false, true, 2000, false, 60);
        assertEquals(ContextStrategy.BOUNDED, bounded.name());
        assertTrue(bounded.budgetEffective);
        assertFalse(bounded.budgetMasked);
        ContextStrategy.Effective legacy = ContextStrategy.of(false, false, 2000, false, 60);
        assertEquals(ContextStrategy.LEGACY_PROJECTION, legacy.name());
        assertFalse(legacy.budgetEffective);
        assertFalse(legacy.budgetMasked);
    }

    /** 假开启要明说“不生效”，并写出路（显式关前缀稳定 = 策略 B）；同时说明不会替用户切换 */
    @Test public void aMaskedBudgetIsReportedAsNotEffectiveWithTheWayOut() {
        String warning = ContextStrategy.of(true, true, 2000, false, 60).warning();
        assertNotNull(warning);
        assertTrue(warning, warning.startsWith("[警告]"));
        assertTrue(warning, warning.contains("假开启"));
        assertTrue(warning, warning.contains("toolResults.budget.enabled=true"));
        assertTrue(warning, warning.contains("context.preservePrefixCache=true"));
        assertTrue(warning, warning.contains("不生效"));
        assertTrue("要给出路：显式设 context.preservePrefixCache=false", warning.contains("context.preservePrefixCache=false"));
        assertTrue("不会替用户切换", warning.contains("不会替你切换"));
        assertNull("B 没有假开启", ContextStrategy.of(false, true, 2000, false, 60).warning());
        assertNull("预算没开也没有", ContextStrategy.of(true, false, 2000, false, 60).warning());
    }

    @Test public void describeSaysWhetherTheBudgetWorksAndKeepsTheRequestedValueVisible() {
        String masked = ContextStrategy.of(true, true, 2000, false, 60).describe();
        assertTrue(masked, masked.startsWith(ContextStrategy.PREFIX_STABLE));
        assertTrue("配置里写着的 true 要看得见", masked.contains("toolResults.budget.enabled=true"));
        assertTrue(masked, masked.contains("不生效（被 context.preservePrefixCache 压住）"));
        String bounded = ContextStrategy.of(false, true, 1500, false, 60).describe();
        assertTrue(bounded, bounded.startsWith(ContextStrategy.BOUNDED));
        assertTrue(bounded, bounded.contains("1500 字符"));
        assertTrue("B 只改请求副本，要写明", bounded.contains("会话原文不动"));
        String plain = ContextStrategy.of(true, false, 2000, false, 60).describe();
        assertTrue(plain, plain.contains("toolResults.budget.enabled=false"));
        assertFalse(plain, plain.contains("不生效"));
    }

    @Test public void budgetCharsNeverBelowTheFloorTheContextManagerUses() {
        assertEquals(500, ContextStrategy.of(false, true, 100, false, 60).budgetChars);
        assertEquals(500, ContextStrategy.of(false, true, 500, false, 60).budgetChars);
        assertEquals(2000, ContextStrategy.of(false, true, 2000, false, 60).budgetChars);
    }

    /** microcompact 是单独的变量：开着时提示它会改持久会话、关开关不恢复 */
    @Test public void microcompactIsNotedOnlyWhenItIsOn() {
        assertNull(ContextStrategy.of(true, false, 2000, false, 60).microcompactNote());
        String note = ContextStrategy.of(true, false, 2000, true, 5).microcompactNote();
        assertTrue(note, note.startsWith("[提示]"));
        assertTrue(note, note.contains("5 分钟"));
        assertTrue(note, note.contains("不会恢复"));
        assertTrue("实验前要备份", note.contains("备份"));
        assertFalse("它不是告警：microcompact 默认关，开着是使用者自己的选择", note.contains("[警告]"));
    }

    /** doctor 的一行 = 说明 + 告警 + 提示；没问题时不带任何方括号标记 */
    @Test public void doctorLineCarriesTheMarkersOnlyWhenSomethingIsWrong() {
        String masked = ContextStrategy.of(true, true, 2000, true, 5).doctorLine();
        assertTrue(masked, masked.contains("[警告] 假开启") && masked.contains("[提示] microcompact.enabled=true"));
        String healthy = ContextStrategy.of(false, true, 2000, false, 60).doctorLine();
        assertEquals(ContextStrategy.of(false, true, 2000, false, 60).describe(), healthy);
        assertFalse(healthy, healthy.contains("[警告]") || healthy.contains("[提示]") || healthy.contains("[失败]"));
    }

    /** 按配置判定：取值口径与会话实际读的相同（config.properties、--config 运行期覆盖都算） */
    @Test public void configValuesAreReadTheWayTheSessionReadsThem() throws Exception {
        ContextStrategy.Effective factory = ContextStrategy.of(configWith(null));
        assertEquals("出厂默认：A，预算没开", ContextStrategy.PREFIX_STABLE, factory.name());
        assertFalse(factory.budgetRequested);

        ContextStrategy.Effective masked = ContextStrategy.of(configWith("toolResults.budget.enabled=true\n"));
        assertEquals("离线预设的那种组合：两个都开 = 假开启", ContextStrategy.PREFIX_STABLE, masked.name());
        assertTrue(masked.budgetMasked);

        ContextStrategy.Effective bounded = ContextStrategy.of(configWith(
                "toolResults.budget.enabled=true\ncontext.preservePrefixCache=false\ntoolResults.budget.chars=900\n"));
        assertEquals(ContextStrategy.BOUNDED, bounded.name());
        assertEquals(900, bounded.budgetChars);

        Config transientOverride = configWith("toolResults.budget.enabled=true\n");
        ConfigOverrides.apply(transientOverride, java.util.Arrays.asList("context.preservePrefixCache=false"));
        ContextStrategy.Effective fromCommandLine = ContextStrategy.of(transientOverride);
        assertEquals("--config 的运行期覆盖同样算数", ContextStrategy.BOUNDED, fromCommandLine.name());
        assertFalse(fromCommandLine.budgetMasked);
    }

    /** init 事件里的 context_strategy：报的是生效与否，不只是配置里写着什么；没有路径 */
    @Test public void jsonCarriesTheEffectiveFlagNotJustTheRequestedOne() {
        com.google.gson.JsonObject masked = ContextStrategy.of(true, true, 2000, true, 5).toJson();
        assertEquals(ContextStrategy.PREFIX_STABLE, masked.get("name").getAsString());
        assertTrue(masked.get("budget_enabled").getAsBoolean());
        assertFalse("评测据此识别假开启", masked.get("budget_effective").getAsBoolean());
        assertTrue(masked.get("preserve_prefix_cache").getAsBoolean());
        assertTrue(masked.get("microcompact").getAsBoolean());
        assertEquals(5, masked.get("microcompact_idle_minutes").getAsInt());
        assertEquals(2000, masked.get("budget_chars").getAsInt());
        assertTrue(ContextStrategy.of(false, true, 2000, false, 60).toJson().get("budget_effective").getAsBoolean());
    }
}
