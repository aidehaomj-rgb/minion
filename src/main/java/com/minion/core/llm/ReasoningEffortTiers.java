package com.minion.core.llm;

import java.util.Locale;

/**
 * {@code /effort} 的档位口径与文案（组合 A P0-2）。纯逻辑、不依赖界面：只管「参数认不认」和「给用户看的话」，
 * 不读配置、不写会话——会话级覆盖由装配方写进 {@code Session.reasoningEffortOverride}，下一轮请求才生效。
 */
public final class ReasoningEffortTiers {

    private ReasoningEffortTiers() { }

    /** 有效档位（与设置页模型配置里的档位下拉一致） */
    public static final String[] TIERS = { "low", "medium", "high", "xhigh", "max" };
    /** 恢复为模型配置的默认档位 */
    public static final String INHERIT = "inherit";

    /** 用法（未知参数时也回这一句） */
    public static String usage() {
        return "用法: /effort [low|medium|high|xhigh|max|inherit]（不带参数 = 查看当前生效档位）";
    }

    /** 认不认这个参数：档位名（不分大小写）或 inherit 返回规范值，其余（含 null / 空串 / 多余的话）返回 null */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (INHERIT.equals(value)) return INHERIT;
        for (String tier : TIERS) if (tier.equals(value)) return tier;
        return null;
    }

    /** 未知参数：给用法，并说明本会话原来的覆盖没动 */
    public static String unknownArgument(String raw) {
        String shown = raw == null ? "" : raw.trim();
        return "未知档位「" + shown + "」，本会话的推理力度覆盖未改动\n" + usage();
    }

    /**
     * 不带参数：当前生效档位（含 inherit 状态与当前模型）+ 有效档位用法。
     *
     * @param configured     模型配置里的档位
     * @param override       本会话的覆盖（null / 空串 = inherit）
     * @param sentInRequest  当前模型会不会随请求发出力度参数（未开深度思考、通用提供方都不会）
     */
    public static String status(String modelName, String configured, String override, boolean sentInRequest) {
        StringBuilder text = new StringBuilder();
        text.append("当前模型: ").append(or(modelName, "未知")).append('\n');
        if (override == null || override.trim().isEmpty()) {
            text.append("当前生效档位: ").append(or(configured, "未设置")).append("（inherit：沿用模型配置）\n");
        } else {
            text.append("当前生效档位: ").append(override.trim())
                    .append("（本会话覆盖；模型配置为 ").append(or(configured, "未设置")).append("）\n");
        }
        String notice = notSentNotice(sentInRequest);
        if (!notice.isEmpty()) text.append(notice).append('\n');
        text.append(usage());
        return text.toString();
    }

    /** 写入覆盖后的回执：下一轮请求生效、不打断在途的流、不改全局模型配置 */
    public static String applied(String tier, String configured, boolean sentInRequest) {
        String head = INHERIT.equals(tier)
                ? "已恢复为模型配置的默认档位: " + or(configured, "未设置") + "（下一轮请求生效；不改全局模型配置）"
                : "本会话推理力度已设为 " + tier + "（下一轮请求生效；不打断在途的流，不改全局模型配置）";
        String notice = notSentNotice(sentInRequest);
        return notice.isEmpty() ? head : head + "\n" + notice;
    }

    /** 当前模型不会随请求发出力度参数时的一句提醒（会发就不加） */
    private static String notSentNotice(boolean sentInRequest) {
        return sentInRequest ? ""
                : "注意: 当前模型未开启深度思考或按 OpenAI 标准发送，力度参数不会随请求发出，这里只记录本会话的档位";
    }

    private static String or(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }
}
