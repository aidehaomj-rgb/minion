package com.minion.core.llm;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 组合 A P0-2：{@code /effort} 的档位口径与文案（纯逻辑）。会话级覆盖怎么写、请求里带不带，由装配方与客户端负责；
 * 这里只管「参数认不认」和「给用户看的话」逐字是什么。
 */
public class ReasoningEffortTiersTest {

    private static final String USAGE =
            "用法: /effort [low|medium|high|xhigh|max|inherit]（不带参数 = 查看当前生效档位）";
    private static final String NOTICE =
            "注意: 当前模型未开启深度思考或按 OpenAI 标准发送，力度参数不会随请求发出，这里只记录本会话的档位";

    @Test public void tiersAndInheritAreTheWholeVocabulary() {
        assertArrayEquals(new String[]{"low", "medium", "high", "xhigh", "max"}, ReasoningEffortTiers.TIERS);
        assertEquals("inherit", ReasoningEffortTiers.INHERIT);
        assertEquals(USAGE, ReasoningEffortTiers.usage());
        for (String tier : ReasoningEffortTiers.TIERS)
            assertTrue("用法里列出档位 " + tier, USAGE.contains(tier));
        assertTrue(USAGE.contains("inherit"));
    }

    @Test public void normalizeAcceptsTiersAndInheritCaseInsensitively() {
        assertEquals("low", ReasoningEffortTiers.normalize("low"));
        assertEquals("medium", ReasoningEffortTiers.normalize("MEDIUM"));
        assertEquals("high", ReasoningEffortTiers.normalize(" High "));
        assertEquals("xhigh", ReasoningEffortTiers.normalize("xhigh"));
        assertEquals("max", ReasoningEffortTiers.normalize("max"));
        assertEquals("inherit", ReasoningEffortTiers.normalize("Inherit"));
        assertEquals("inherit", ReasoningEffortTiers.normalize(" INHERIT "));
    }

    @Test public void normalizeRejectsEverythingElse() {
        for (String raw : new String[]{null, "", "   ", "turbo", "low high", "low,high", "none", "default", "最高", "max!"}) {
            assertNull("不认这个参数: " + raw, ReasoningEffortTiers.normalize(raw));
        }
    }

    @Test public void unknownArgumentGivesUsageAndSaysTheOverrideIsUntouched() {
        String text = ReasoningEffortTiers.unknownArgument("turbo");
        assertEquals("未知档位「turbo」，本会话的推理力度覆盖未改动\n" + USAGE, text);
        assertEquals("未知档位「」，本会话的推理力度覆盖未改动\n" + USAGE, ReasoningEffortTiers.unknownArgument(null));
        assertEquals("未知档位「」，本会话的推理力度覆盖未改动\n" + USAGE, ReasoningEffortTiers.unknownArgument("  "));
    }

    @Test public void statusWithoutOverrideShowsInheritAndTheConfiguredTier() {
        assertEquals("当前模型: deepseek-v4-flash\n当前生效档位: max（inherit：沿用模型配置）\n" + USAGE,
                ReasoningEffortTiers.status("deepseek-v4-flash", "max", null, true));
        assertEquals("空串等同 inherit", "当前模型: m\n当前生效档位: high（inherit：沿用模型配置）\n" + USAGE,
                ReasoningEffortTiers.status("m", "high", "  ", true));
    }

    @Test public void statusWithOverrideShowsBothTiers() {
        assertEquals("当前模型: m\n当前生效档位: low（本会话覆盖；模型配置为 max）\n" + USAGE,
                ReasoningEffortTiers.status("m", "max", "low", true));
    }

    @Test public void statusFallsBackForBlankNames() {
        assertEquals("当前模型: 未知\n当前生效档位: 未设置（inherit：沿用模型配置）\n" + USAGE,
                ReasoningEffortTiers.status(null, null, null, true));
        assertEquals("当前模型: 未知\n当前生效档位: low（本会话覆盖；模型配置为 未设置）\n" + USAGE,
                ReasoningEffortTiers.status(" ", " ", "low", true));
    }

    @Test public void statusWarnsWhenTheParameterIsNotSent() {
        String text = ReasoningEffortTiers.status("m", "max", "low", false);
        assertEquals("当前模型: m\n当前生效档位: low（本会话覆盖；模型配置为 max）\n" + NOTICE + "\n" + USAGE, text);
        assertFalse("会发的时候不加这句", ReasoningEffortTiers.status("m", "max", "low", true).contains("注意"));
    }

    @Test public void appliedTierSaysNextRoundSessionOnly() {
        assertEquals("本会话推理力度已设为 low（下一轮请求生效；不打断在途的流，不改全局模型配置）",
                ReasoningEffortTiers.applied("low", "max", true));
        assertEquals("已恢复为模型配置的默认档位: max（下一轮请求生效；不改全局模型配置）",
                ReasoningEffortTiers.applied(ReasoningEffortTiers.INHERIT, "max", true));
        assertEquals("已恢复为模型配置的默认档位: 未设置（下一轮请求生效；不改全局模型配置）",
                ReasoningEffortTiers.applied(ReasoningEffortTiers.INHERIT, null, true));
    }

    @Test public void appliedWarnsWhenTheParameterIsNotSent() {
        assertEquals("本会话推理力度已设为 high（下一轮请求生效；不打断在途的流，不改全局模型配置）\n" + NOTICE,
                ReasoningEffortTiers.applied("high", "max", false));
        assertEquals("已恢复为模型配置的默认档位: max（下一轮请求生效；不改全局模型配置）\n" + NOTICE,
                ReasoningEffortTiers.applied(ReasoningEffortTiers.INHERIT, "max", false));
    }
}
