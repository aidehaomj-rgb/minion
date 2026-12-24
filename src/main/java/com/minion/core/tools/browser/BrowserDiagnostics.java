package com.minion.core.tools.browser;

/** Bounded counters and latency measurements for the browser mirror stream. */
public final class BrowserDiagnostics {
    private static final int CAPACITY = 128;
    private final long[] received = new long[CAPACITY];
    private final long[] delivered = new long[CAPACITY];
    private int next;
    private int size;
    private long frameCount;
    private long ackCount;
    private long deliveredCount;
    private long uiDisplayCount;
    private long droppedByLimit;
    private long lastFrameToDisplayMs = -1;
    private long lastDeliverToDisplayMs = -1;

    public synchronized void recordFrameReceived(long now) {
        received[next] = now;
        delivered[next] = 0;
        next = (next + 1) % CAPACITY;
        if (size < CAPACITY) size++;
        frameCount++;
    }

    public synchronized void recordAck() { ackCount++; }

    public synchronized void recordDelivered(long now) {
        deliveredCount++;
        if (size > 0) delivered[(next - 1 + CAPACITY) % CAPACITY] = now;
    }

    public synchronized void recordDroppedByLimit() { droppedByLimit++; }

    public synchronized void recordUiDisplayed(long now) {
        uiDisplayCount++;
        if (size == 0) return;
        int index = (next - 1 + CAPACITY) % CAPACITY;
        if (received[index] > 0) lastFrameToDisplayMs = Math.max(0, now - received[index]);
        if (delivered[index] > 0) lastDeliverToDisplayMs = Math.max(0, now - delivered[index]);
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(frameCount, ackCount, deliveredCount, uiDisplayCount, droppedByLimit,
                lastFrameToDisplayMs, lastDeliverToDisplayMs);
    }

    public static final class Snapshot {
        public final long frameCount;
        public final long ackCount;
        public final long deliveredCount;
        public final long uiDisplayCount;
        public final long droppedByLimit;
        public final long lastFrameToDisplayMs;
        public final long lastDeliverToDisplayMs;

        private Snapshot(long frameCount, long ackCount, long deliveredCount, long uiDisplayCount,
                         long droppedByLimit, long lastFrameToDisplayMs, long lastDeliverToDisplayMs) {
            this.frameCount = frameCount;
            this.ackCount = ackCount;
            this.deliveredCount = deliveredCount;
            this.uiDisplayCount = uiDisplayCount;
            this.droppedByLimit = droppedByLimit;
            this.lastFrameToDisplayMs = lastFrameToDisplayMs;
            this.lastDeliverToDisplayMs = lastDeliverToDisplayMs;
        }
    }
}
