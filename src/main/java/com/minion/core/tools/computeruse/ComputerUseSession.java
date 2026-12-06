package com.minion.core.tools.computeruse;

import java.awt.Rectangle;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One computer-use session: screenshot observations and the action budget are
 * deliberately not shared by other sessions created from the same global config.
 */
public final class ComputerUseSession {
    private final AtomicInteger actions = new AtomicInteger();
    private final AtomicLong revisions = new AtomicLong();
    private volatile Observation latest;

    public static final class Observation {
        public final String id;
        public final Rectangle region;
        public final double scale;
        private final String foreground;

        private Observation(String id, Rectangle region, double scale, String foreground) {
            this.id = id;
            this.region = new Rectangle(region);
            this.scale = scale;
            this.foreground = foreground == null ? "" : foreground;
        }
    }

    public AtomicInteger actionCounter() { return actions; }

    Observation observe(Rectangle region, double scale) {
        Observation observation = new Observation("obs-" + revisions.incrementAndGet(),
                region, scale, Win32Gui.foregroundFingerprint());
        latest = observation;
        return observation;
    }

    Observation observation(String id) {
        Observation current = latest;
        return current != null && id != null && current.id.equals(id.trim()) ? current : null;
    }

    /** Null means valid; otherwise the returned message explains why no action may be taken. */
    String validate(Observation observation) {
        if (observation == null)
            return "缺少有效的 observationId，或该截图已被后续操作作废；请先重新调用 Screen(action=screenshot)";
        if (latest != observation)
            return "截图观察已过期；请先重新截图，不能复用旧坐标";
        String current = Win32Gui.foregroundFingerprint();
        if (!observation.foreground.equals(current))
            return "截图后的前台窗口已变化，拒绝按旧坐标操作；请先重新截图";
        return null;
    }

    void consume(Observation observation) {
        if (observation != null && latest == observation) {
            latest = null;
            revisions.incrementAndGet();
        }
    }

    void invalidate() {
        latest = null;
        revisions.incrementAndGet();
    }
}
