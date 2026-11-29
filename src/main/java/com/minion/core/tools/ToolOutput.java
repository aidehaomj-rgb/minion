package com.minion.core.tools;

/**
 * Thread-bound live output channel for long-running tools. The binding is
 * inheritable so process reader threads can publish without knowing AgentLoop.
 */
public final class ToolOutput {

    public interface Sink {
        void onChunk(String chunk, boolean stderr);
    }

    public static final class Scope implements AutoCloseable {
        private final Sink previous;
        private Scope(Sink previous) { this.previous = previous; }
        @Override public void close() {
            if (previous == null) HOLDER.remove();
            else HOLDER.set(previous);
        }
    }

    /** Coalesces tiny stdout fragments to 100ms or 4KB. */
    public static final class Stream {
        private final Sink sink;
        private final StringBuilder pending = new StringBuilder();
        private long lastEmit;

        private Stream(Sink sink) {
            this.sink = sink;
            this.lastEmit = 0L;
        }

        public synchronized void emit(String text, boolean stderr) {
            if (text == null || text.isEmpty() || sink == null) return;
            pending.append(text);
            long now = System.currentTimeMillis();
            boolean lineBoundary = text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0;
            boolean due = lastEmit > 0L && now - lastEmit >= 100L;
            if (pending.length() >= 4096 || due || (lineBoundary && lastEmit == 0L)) {
                flushLocked(stderr, now);
            }
        }

        public synchronized void flush() { flushLocked(false, System.currentTimeMillis()); }

        private void flushLocked(boolean stderr, long now) {
            if (pending.length() == 0) return;
            String chunk = pending.toString();
            pending.setLength(0);
            lastEmit = now;
            sink.onChunk(chunk.length() > 8192 ? chunk.substring(chunk.length() - 8192) : chunk, stderr);
        }
    }

    private static final InheritableThreadLocal<Sink> HOLDER =
            new InheritableThreadLocal<Sink>();

    private ToolOutput() { }

    public static Scope bind(Sink sink) {
        Sink previous = HOLDER.get();
        if (sink == null) HOLDER.remove();
        else HOLDER.set(sink);
        return new Scope(previous);
    }

    public static Stream stream() { return new Stream(HOLDER.get()); }
}
