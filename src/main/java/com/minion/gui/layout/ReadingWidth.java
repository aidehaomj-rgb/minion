package com.minion.gui.layout;

/**
 * Shared width rule for the Flow transcript and composer.
 *
 * <p>Adaptive mode makes the column follow the conversation pane at every window width: 96% of the pane,
 * with no fixed cap. It used to stop growing at 1100px (2.4.26), which left about 300px of blank margin on
 * each side of a 1920-wide screen; the user asked for the column to fit the page (2026-12-14).
 * Disabling it restores the legacy fixed-width behavior.</p>
 */
public final class ReadingWidth {
    public static final double MIN_WIDTH = 240;
    public static final double ADAPTIVE_RATIO = 0.96;

    private ReadingWidth() { }

    public static double resolve(double available, double configuredMax, boolean adaptive) {
        double room = Math.max(MIN_WIDTH, available);
        if (adaptive) {
            return Math.min(room, Math.max(MIN_WIDTH, room * ADAPTIVE_RATIO));
        }
        return configuredMax > 0 ? Math.min(room, configuredMax) : room;
    }
}
