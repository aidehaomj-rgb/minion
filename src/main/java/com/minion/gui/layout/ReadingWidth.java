package com.minion.gui.layout;

/**
 * Shared width rule for the Flow transcript and composer.
 *
 * <p>Adaptive mode uses almost the whole conversation pane and caps only on ultra-wide
 * displays. Disabling it restores the legacy fixed-width behavior.</p>
 */
public final class ReadingWidth {
    public static final double MIN_WIDTH = 240;
    public static final double ADAPTIVE_RATIO = 0.96;
    public static final double ADAPTIVE_MAX_WIDTH = 1100;

    private ReadingWidth() { }

    public static double resolve(double available, double configuredMax, boolean adaptive) {
        double room = Math.max(MIN_WIDTH, available);
        if (adaptive) {
            double target = Math.min(ADAPTIVE_MAX_WIDTH, room * ADAPTIVE_RATIO);
            return Math.min(room, Math.max(MIN_WIDTH, target));
        }
        return configuredMax > 0 ? Math.min(room, configuredMax) : room;
    }
}
