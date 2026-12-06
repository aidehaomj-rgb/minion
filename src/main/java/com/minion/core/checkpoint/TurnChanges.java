package com.minion.core.checkpoint;

import com.minion.core.checkpoint.CheckpointStore.Entry;
import com.minion.core.diff.LineDiff;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一轮任务里的文件变更（路线图 T08）：按会话检查点目录列出某一时间窗口内被写过的文件，并给出增删行数。
 * 检查点保存的是“写入之前”的内容，所以窗口内某文件最早的检查点就是这一轮开始前的样子；
 * 这一轮之后如果还有更晚的检查点，它的旧镜像就是这一轮结束时的样子——否则就是磁盘上的当前文件。
 * 纯读取与计算，不改任何东西；回滚走 {@link CheckpointStore#restoreSingle}。
 */
public final class TurnChanges {

    /** 单侧最多读这么多字节来算增删行数；超过就只报告“有变更”，不给行数 */
    public static final int MAX_TEXT_BYTES = 2 * 1024 * 1024;
    /** 一轮里最多列出这么多文件 */
    public static final int MAX_FILES = 50;
    /** 窗口末端的放宽量：检查点创建时间严格递增，密集写入时会比墙钟靠后几毫秒 */
    public static final long CLOCK_SLACK_MS = 100L;

    /** 一轮里被写过一个文件 */
    public static final class FileChange {
        /** 展示用路径：工作区内是相对路径，否则原样 */
        public final String path;
        /** 检查点里登记的目标路径 */
        public final String target;
        /** 窗口内该文件最早的检查点：这一轮开始前的样子，也是回滚的锚点 */
        public final String checkpointId;
        /** 锚点建立时文件还不存在（这一轮新建的文件） */
        public final boolean existed;
        /** 有一侧不是文本或读不到，给不出增删行数 */
        public final boolean binary;
        /** 这一轮之后文件又被写过：增删行数对照的是当时的结果，不是磁盘上的当前文件 */
        public final boolean later;
        /** later 时“之后”内容所在的更晚检查点（它的旧镜像）；当前文件就是结果时为 null */
        public final String afterCheckpointId;
        public final int added;
        public final int removed;
        public final long createdAt;

        public FileChange(String path, String target, String checkpointId, boolean existed, boolean binary, boolean later,
                   String afterCheckpointId, int added, int removed, long createdAt) {
            this.path = path;
            this.target = target;
            this.checkpointId = checkpointId;
            this.existed = existed;
            this.binary = binary;
            this.later = later;
            this.afterCheckpointId = afterCheckpointId;
            this.added = added;
            this.removed = removed;
            this.createdAt = createdAt;
        }

        /** 磁盘上的当前文件就是这一轮的结果：可以对照，也可以还原到这一轮之前 */
        public boolean isCurrent() { return !later; }
    }

    private TurnChanges() { }

    /** 会话的检查点存储（与 Write/Edit 工具用的是同一个目录约定） */
    public static CheckpointStore store(Path workDir, String sessionId) {
        return new CheckpointStore(workDir, workDir.resolve(".minion").resolve("checkpoints").resolve(sessionId));
    }

    /** [sinceMillis, untilMillis] 内被写过的文件；窗口内没有检查点的文件不出现 */
    public static List<FileChange> load(Path workDir, String sessionId, long sinceMillis, long untilMillis) throws IOException {
        return load(store(workDir, sessionId), sinceMillis, untilMillis);
    }

    public static List<FileChange> load(CheckpointStore store, long sinceMillis, long untilMillis) throws IOException {
        // 检查点的创建时间在同一存储内严格递增，密集写入时可能比墙钟略靠后：窗口末端放宽一点（不溢出）
        final long end = untilMillis > Long.MAX_VALUE - CLOCK_SLACK_MS ? Long.MAX_VALUE : untilMillis + CLOCK_SLACK_MS;
        Map<String, Entry> anchors = new LinkedHashMap<String, Entry>();
        Map<String, Entry> later = new LinkedHashMap<String, Entry>();
        for (Entry e : store.list(2000)) {                 // 新 → 旧：一直覆盖，最后留下的是窗口内 / 窗口后最早的那条
            if (e.target == null) continue;
            if (e.createdAt >= sinceMillis && e.createdAt <= end) anchors.put(e.target, e);
            else if (e.createdAt > end) later.put(e.target, e);
        }
        List<Entry> ordered = new ArrayList<Entry>(anchors.values());
        Collections.sort(ordered, Comparator.comparingLong(e -> e.createdAt));
        Path workDir = store.workspaceDir();
        List<FileChange> out = new ArrayList<FileChange>();
        for (Entry anchor : ordered) {
            if (out.size() >= MAX_FILES) break;
            FileChange change = describe(store, anchor, later.get(anchor.target), workDir);
            if (change != null) out.add(change);
        }
        return out;
    }

    private static FileChange describe(CheckpointStore store, Entry anchor, Entry laterEntry, Path workDir) throws IOException {
        Path target = Paths.get(anchor.target);
        byte[] before = anchor.existed ? read(image(store, anchor)) : new byte[0];
        if (before == null) before = new byte[0];
        boolean later = laterEntry != null, unknown = false;
        byte[] after;
        if (later) {
            // 这一轮之后又被写过：更晚那条检查点的旧镜像 = 这一轮结束时的样子
            after = laterEntry.existed ? read(image(store, laterEntry)) : null;
            if (after == null) { unknown = true; after = new byte[0]; }   // 文件在那次写入前已不存在：只报告“后来又被写过”
        } else {
            after = read(target);
            if (after == null && !anchor.existed) return null;             // 这一轮里建了又删：没有留下变更
            if (after == null) after = new byte[0];                        // 这一轮把它删掉了
        }
        boolean binary = unknown
                || !LineDiff.textual(before, MAX_TEXT_BYTES) || !LineDiff.textual(after, MAX_TEXT_BYTES);
        int added = 0, removed = 0;
        if (!binary) {
            LineDiff.Result diff = LineDiff.of(new String(before, StandardCharsets.UTF_8), new String(after, StandardCharsets.UTF_8));
            added = diff.added;
            removed = diff.removed;
        }
        return new FileChange(displayPath(workDir, target), anchor.target, anchor.id, anchor.existed, binary, later,
                later ? laterEntry.id : null, added, removed, anchor.createdAt);
    }

    private static Path image(CheckpointStore store, Entry entry) {
        return store.root().resolve(entry.dataFile == null ? "" : entry.dataFile);
    }

    /** 超过上限的文件不读，用一个 NUL 字节表示“二进制” */
    private static byte[] read(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) return null;
        return Files.size(file) > MAX_TEXT_BYTES ? new byte[] {0} : Files.readAllBytes(file);
    }

    private static String displayPath(Path workDir, Path target) {
        try {
            Path base = com.minion.core.tools.PathIdentity.canonicalOrNormalized(workDir);
            Path path = com.minion.core.tools.PathIdentity.canonicalOrNormalized(target);
            return path.startsWith(base) ? base.relativize(path).toString() : path.toString();
        } catch (RuntimeException differentRoots) {
            return target.toString();
        }
    }
}
