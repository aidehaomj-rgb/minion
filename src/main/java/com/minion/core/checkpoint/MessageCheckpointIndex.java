package com.minion.core.checkpoint;

import com.google.gson.Gson;
import com.minion.core.checkpoint.CheckpointStore.Entry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Durable user-message to checkpoint high-water marks.
 *
 * <p>The index lives below the session checkpoint root rather than beside checkpoint metadata,
 * so {@link CheckpointStore#list(int)} can never mistake it for a file checkpoint. A mark is
 * captured immediately before its user message is journaled, hence before any tool from that
 * turn can run. Restoration selects checkpoints strictly after the mark.</p>
 */
public final class MessageCheckpointIndex {
    private final Path file;
    private final Gson gson = new Gson();

    public MessageCheckpointIndex(Path checkpointRoot) {
        this.file = checkpointRoot.resolve("message-watermarks").resolve("index.json");
    }

    /** Idempotent for an event id: recapturing must never move an established restore point. */
    public synchronized void capture(String eventId, CheckpointStore checkpoints) throws IOException {
        if (eventId == null || !eventId.matches("[A-Za-z0-9_-]{1,100}"))
            throw new IOException("用户消息 eventId 非法，无法建立回退点");
        List<Mark> marks = read();
        for (Mark mark : marks) if (eventId.equals(mark.eventId)) return;
        long highWater = 0;
        for (Entry entry : checkpoints.list(Integer.MAX_VALUE))
            if (entry != null) highWater = Math.max(highWater, entry.createdAt);
        Mark mark = new Mark();
        mark.eventId = eventId;
        mark.highWater = highWater;
        marks.add(mark);
        write(marks);
    }

    /** Null means this is a legacy message or tracking was disabled; code rewind must not guess. */
    public synchronized Long highWater(String eventId) throws IOException {
        if (eventId == null) return null;
        for (Mark mark : read()) if (eventId.equals(mark.eventId)) return mark.highWater;
        return null;
    }

    private List<Mark> read() throws IOException {
        List<Mark> out = new ArrayList<Mark>();
        if (!Files.isRegularFile(file)) return out;
        if (Files.size(file) > 4 * 1024 * 1024) throw new IOException("消息回退索引过大，拒绝读取");
        try {
            Mark[] stored = gson.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), Mark[].class);
            if (stored != null) for (Mark mark : stored)
                if (mark != null && mark.eventId != null && mark.highWater >= 0) out.add(mark);
        } catch (RuntimeException malformed) {
            throw new IOException("消息回退索引损坏，已拒绝猜测代码恢复范围", malformed);
        }
        return out;
    }

    private void write(List<Mark> marks) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temp, gson.toJson(marks).getBytes(StandardCharsets.UTF_8));
        try { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (IOException unsupported) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
    }

    private static final class Mark {
        String eventId;
        long highWater;
    }
}
