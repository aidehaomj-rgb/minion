package com.minion.core.action;

import java.util.Locale;

/**
 * 宿主侧动作事件状态。只有 {@link #VERIFIED} 与明确核对过的业务结果能作为已完成证据；
 * 无法识别或缺失的 wire 值一律 fail-safe 降级为 {@link #UNKNOWN}，绝不当作已完成。
 */
public enum ActionStatus {
    /** 确认未发出（宿主/业务只读证据确认未投递或未落库）。wire: {@code not_sent} */
    NOT_SENT("not_sent"),
    /** 宿主已观察到执行或收到回执，但业务效果尚未核实。wire: {@code observed} */
    OBSERVED("observed"),
    /** 可能已发出但回执丢失 / 副作用未知。wire: {@code unknown} */
    UNKNOWN("unknown"),
    /** 业务只读核对确认或已验证。wire: {@code verified} */
    VERIFIED("verified");

    private final String wire;

    ActionStatus(String wire) {
        this.wire = wire;
    }

    /** 协议中的字符串值（如 {@code not_sent}）。 */
    public String getWire() {
        return wire;
    }

    /** 同 {@link #getWire()}。 */
    public String wire() {
        return wire;
    }

    @Override
    public String toString() {
        return wire;
    }

    /**
     * 解析 wire 字符串；兼容枚举名（忽略大小写与首尾空白）。
     * null、空白或不认识的值一律返回 {@link #UNKNOWN}。
     */
    public static ActionStatus fromWire(String wire) {
        if (wire == null) return UNKNOWN;
        String s = wire.trim();
        if (s.isEmpty()) return UNKNOWN;
        for (ActionStatus value : values()) {
            if (value.wire.equalsIgnoreCase(s) || value.name().equalsIgnoreCase(s)) return value;
        }
        String normalized = s.toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        for (ActionStatus value : values()) {
            if (value.wire.equals(normalized)) return value;
        }
        return UNKNOWN;
    }
}
