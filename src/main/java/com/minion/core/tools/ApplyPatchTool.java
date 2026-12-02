package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.tools.confirm.ConfirmGate;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Codex-style patch tool for atomic add/update/delete operations across files.
 * Initial format: *** Begin Patch / Add File / Update File / Delete File / *** End Patch.
 */
public class ApplyPatchTool implements Tool {

    private final Workspace workspace;
    private final String skillsDir;
    private final String tmpDir;
    private final CheckpointStore checkpoints;
    private final ConfirmGate confirm;
    private final com.minion.core.security.ReadStateStore readState;
    private final boolean ccSemantics;

    public ApplyPatchTool(Workspace workspace) {
        this(workspace, null, null, null, null, null, false);
    }

    public ApplyPatchTool(Workspace workspace, String skillsDir, String tmpDir,
                          CheckpointStore checkpoints, ConfirmGate confirm,
                          com.minion.core.security.ReadStateStore readState, boolean ccSemantics) {
        this.workspace = workspace;
        this.skillsDir = skillsDir;
        this.tmpDir = tmpDir;
        this.checkpoints = checkpoints;
        this.confirm = confirm;
        this.readState = readState;
        this.ccSemantics = ccSemantics;
    }

    @Override public String name() { return "ApplyPatch"; }

    @Override public String description() {
        return "应用 Codex 风格跨文件补丁；支持 Add File、Update File 多 hunk、Delete File，全部成功才落盘";
    }

    @Override public JsonObject schema() {
        JsonObject schema = SchemaGenerator.objectSchema("Codex 风格原子补丁",
                new String[]{"patch"}, new String[]{"patch"});
        schema.getAsJsonObject("properties").getAsJsonObject("patch")
                .addProperty("description", "以 *** Begin Patch 开始、*** End Patch 结束");
        return schema;
    }

    @Override public boolean isHighRisk(JsonObject args) { return true; }

    /** Paths named by a patch, for lock/resource/evidence planning before execution. */
    public static List<String> targetPaths(String patch) {
        List<String> paths = new ArrayList<String>();
        try {
            for (Op op : parse(TextEditSupport.normalizeNewlines(patch == null ? "" : patch))) {
                if (!paths.contains(op.path)) paths.add(op.path);
            }
        } catch (RuntimeException ignored) {
            // Malformed patches are rejected by execute(); callers use an empty conservative set.
        }
        return paths;
    }

    @Override public ToolResult execute(JsonObject args) throws IOException {
        if (!args.has("patch") || args.get("patch").isJsonNull()) {
            return ToolResult.errorWithoutSideEffects("缺少 patch 参数");
        }
        List<Op> parsed;
        try {
            parsed = parse(TextEditSupport.normalizeNewlines(args.get("patch").getAsString()));
        } catch (IllegalArgumentException invalid) {
            return ToolResult.errorWithoutSideEffects("补丁格式错误: " + invalid.getMessage());
        }
        if (parsed.isEmpty()) return ToolResult.errorWithoutSideEffects("补丁没有文件操作");

        Map<Path, Op> ops = new LinkedHashMap<Path, Op>();
        Map<String, Path> seen = new LinkedHashMap<String, Path>();
        for (Op op : parsed) {
            Path path = PathsGuard.resolve(workspace.cwd().toString(), op.path);
            String identity = path.toAbsolutePath().normalize().toString();
            if (isWindows()) identity = identity.toLowerCase(Locale.ROOT);
            if (seen.containsKey(identity)) return ToolResult.errorWithoutSideEffects("同一路径在补丁中出现多次: " + op.path);
            ToolResult outside = TextEditSupport.outside(workspace, skillsDir, tmpDir, path);
            if (outside != null && (confirm == null || !confirm.checkEscapeWrite(this, args, path.toString()))) {
                return outside;
            }
            if ("add".equals(op.kind)) {
                if (Files.exists(path)) return ToolResult.errorWithoutSideEffects("Add File 目标已存在: " + path);
            } else {
                if (!Files.exists(path)) return ToolResult.errorWithoutSideEffects("文件不存在: " + path);
                if (Files.isDirectory(path)) return ToolResult.errorWithoutSideEffects("是目录: " + path);
                ToolResult gate = TextEditSupport.readGate(path, readState, ccSemantics);
                if (gate != null) return gate;
            }
            seen.put(identity, path);
            ops.put(path, op);
        }

        List<Path> paths = new ArrayList<Path>(ops.keySet());
        Collections.sort(paths, (a, b) -> a.toString().compareToIgnoreCase(b.toString()));
        List<ReentrantLock> locks = PathLocks.forPaths(paths);
        List<ReentrantLock> acquired = new ArrayList<ReentrantLock>();
        try {
            for (ReentrantLock lock : locks) {
                if (!lock.tryLock(PathLocks.WAIT_SECONDS, TimeUnit.SECONDS)) {
                    return ToolResult.error("补丁目标正被其他操作占用，请稍后重试");
                }
                acquired.add(lock);
            }
            try {
                return applyLocked(ops, paths);
            } catch (IllegalArgumentException invalid) {
                return ToolResult.errorWithoutSideEffects("补丁预演失败，未修改任何文件: " + invalid.getMessage());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("应用补丁被取消（等待文件锁时线程中断）");
        } finally {
            for (int i = acquired.size() - 1; i >= 0; i--) acquired.get(i).unlock();
        }
    }

    private ToolResult applyLocked(Map<Path, Op> ops, List<Path> paths) throws IOException {
        Map<Path, Prepared> prepared = new LinkedHashMap<Path, Prepared>();
        for (Path path : paths) {
            Op op = ops.get(path);
            Prepared p = new Prepared();
            p.path = path;
            p.op = op;
            if ("delete".equals(op.kind)) {
                p.original = Files.readAllBytes(path);
            } else if (!"add".equals(op.kind)) {
                p.original = Files.readAllBytes(path);
                TextFiles.Decoded decoded;
                try {
                    decoded = TextFiles.decode(p.original);
                } catch (RuntimeException badEncoding) {
                    return ToolResult.error("文件编码已损坏（UTF-8 与 GBK 均无法解码）: " + path);
                }
                p.charset = decoded.charset;
                p.crlf = decoded.text.contains("\r\n");
                p.decodedText = decoded.text;
            } else {
                p.charset = java.nio.charset.StandardCharsets.UTF_8;
                p.crlf = false;
            }
            prepared.put(path, p);
        }

        for (Prepared p : prepared.values()) {
            if ("add".equals(p.op.kind)) {
                p.next = joinLines(stripPrefixStrict(p.op.lines, '+'), true).getBytes(p.charset);
            } else if ("delete".equals(p.op.kind)) {
                p.delete = true;
            } else {
                String current = TextEditSupport.normalizeNewlines(p.decodedText);
                String next;
                try {
                    next = applyHunks(current, p.op.hunks);
                } catch (IllegalArgumentException conflict) {
                    return ToolResult.errorWithoutSideEffects(
                            "补丁预演失败，未修改任何文件: " + p.op.path + " - " + conflict.getMessage());
                }
                p.next = TextEditSupport.restoreNewlines(next, p.crlf).getBytes(p.charset);
            }
        }

        List<CheckpointStore.Entry> checkpointsCreated = new ArrayList<CheckpointStore.Entry>();
        if (checkpoints != null) {
            for (Prepared p : prepared.values()) {
                if (!Files.exists(p.path)) continue;
                try {
                    CheckpointStore.Entry entry = checkpoints.create(p.path, "ApplyPatch");
                    if (entry != null) checkpointsCreated.add(entry);
                } catch (IOException e) {
                    return ToolResult.error("创建补丁前检查点失败，未修改文件: " + e.getMessage());
                }
            }
        }
        for (Prepared p : prepared.values()) {
            if ("add".equals(p.op.kind)) continue;
            ToolResult secondGate = TextEditSupport.readGate(p.path, readState, ccSemantics);
            if (secondGate != null) return secondGate;
        }

        List<Prepared> written = new ArrayList<Prepared>();
        try {
            for (Prepared p : prepared.values()) {
                if (p.delete) {
                    if (!Files.deleteIfExists(p.path)) throw new IOException("删除失败: " + p.path);
                } else {
                    AtomicFiles.writeBytes(p.path, p.next);
                }
                written.add(p);
            }
        } catch (IOException failure) {
            // 如实报告：持续故障（磁盘满等）时回滚本身也可能失败，文件停在中间状态。以前一律说“已回滚”，
            // 而且检查点只建未 seal（没有登记修改后版本），可靠性面板的恢复预检会直接拒绝——说好的“可手动恢复”走不通
            List<String> stuck = rollback(written);
            for (CheckpointStore.Entry entry : checkpointsCreated) try { checkpoints.seal(entry); } catch (IOException ignored) { }
            String message = "原子补丁写盘失败: " + failure.getMessage() + "。";
            if (stuck.isEmpty()) return ToolResult.error(message + "已回滚 " + written.size() + " 个已写文件");
            return ToolResult.error(message + "已尝试回滚，但以下文件未能恢复到补丁前的内容"
                    + "（可在可靠性面板从检查点恢复，或手动处理）: " + String.join(", ", stuck));
        }
        for (CheckpointStore.Entry entry : checkpointsCreated) checkpoints.seal(entry);
        for (Prepared p : prepared.values()) {
            if (p.delete) {
                if (readState != null) readState.forget(p.path);
            } else TextEditSupport.updateReadState(p.path, readState);
        }
        return ToolResult.success("补丁已原子应用: " + prepared.size() + " 个文件");
    }

    /** 倒序把已写的文件恢复到补丁前的内容；返回没能恢复的路径 */
    private static List<String> rollback(List<Prepared> written) {
        List<String> stuck = new ArrayList<String>();
        for (int i = written.size() - 1; i >= 0; i--) {
            Prepared p = written.get(i);
            try {
                if (p.original == null) Files.deleteIfExists(p.path);
                else AtomicFiles.writeBytes(p.path, p.original);
            } catch (IOException notRestored) {
                stuck.add(p.path.toString());
            }
        }
        return stuck;
    }

    /** Codex 格式的文件尾锚点：标了它的 hunk，上下文必须是文件的最后几行 */
    private static final String EOF_MARKER = "*** End of File";

    private static String applyHunks(String content, List<List<String>> hunks) {
        List<String> lines = new ArrayList<String>(java.util.Arrays.asList(content.split("\n", -1)));
        int searchFrom = 0;
        for (int h = 0; h < hunks.size(); h++) {
            List<String> oldLines = new ArrayList<String>();
            List<String> newLines = new ArrayList<String>();
            List<Integer> contextIndex = new ArrayList<Integer>();   // newLines[i] 是上下文行时对应 oldLines 的下标，否则 -1
            boolean endsAtEof = false;
            for (String raw : hunks.get(h)) {
                if (raw.startsWith("\\ No newline")) continue;
                if (EOF_MARKER.equals(raw)) { endsAtEof = true; continue; }
                char prefix = raw.isEmpty() ? ' ' : raw.charAt(0);
                String body = raw.isEmpty() ? "" : raw.substring(1);
                if (prefix == ' ' || prefix == '-') oldLines.add(body);
                if (prefix == ' ' || prefix == '+') {
                    newLines.add(body);
                    contextIndex.add(prefix == ' ' ? oldLines.size() - 1 : -1);
                }
                if (prefix != ' ' && prefix != '-' && prefix != '+') {
                    throw new IllegalArgumentException("hunk 第 " + (h + 1) + " 段含非法行");
                }
            }
            if (oldLines.isEmpty()) throw new IllegalArgumentException("hunk 不能只有新增行而缺少定位上下文");
            int found = find(lines, oldLines, searchFrom, false);
            boolean fuzzy = false;
            if (found < 0) {
                found = find(lines, oldLines, searchFrom, true);
                fuzzy = true;
            }
            if (found < 0) throw new IllegalArgumentException("找不到 hunk " + (h + 1) + " 的上下文");
            if (find(lines, oldLines, found + 1, fuzzy) >= 0) {
                throw new IllegalArgumentException("hunk " + (h + 1) + " 有多个模糊匹配位置");
            }
            int end = found + oldLines.size();
            boolean atEof = end == lines.size()
                    || (end == lines.size() - 1 && lines.get(lines.size() - 1).isEmpty());   // 文件以换行结尾时最后一个是空串
            if (endsAtEof && !atEof) {
                throw new IllegalArgumentException("hunk " + (h + 1) + " 标了 " + EOF_MARKER
                        + "，但它的上下文不在文件末尾");
            }
            if (fuzzy) {
                // 模糊匹配是按 trim 比对的：文件里的上下文行可能缩进、行尾空白与补丁里写的不一样。
                // 上下文行只负责定位，不该被顺手改掉——保留文件原样，只替换 −/+ 行
                for (int i = 0; i < newLines.size(); i++) {
                    int at = contextIndex.get(i);
                    if (at >= 0) newLines.set(i, lines.get(found + at));
                }
            }
            lines.subList(found, end).clear();
            lines.addAll(found, newLines);
            searchFrom = found + newLines.size();
        }
        return String.join("\n", lines);
    }

    private static int find(List<String> lines, List<String> target, int from, boolean trim) {
        for (int start = Math.max(0, from); start + target.size() <= lines.size(); start++) {
            boolean match = true;
            for (int i = 0; i < target.size(); i++) {
                String left = lines.get(start + i);
                String right = target.get(i);
                if (trim) {
                    left = left.trim();
                    right = right.trim();
                }
                if (!left.equals(right)) {
                    match = false;
                    break;
                }
            }
            if (match) return start;
        }
        return -1;
    }

    private static List<Op> parse(String patch) {
        String[] lines = patch.split("\n", -1);
        List<Op> ops = new ArrayList<Op>();
        Op current = null;
        boolean started = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if ("*** Begin Patch".equals(line.trim())) {
                started = true;
                continue;
            }
            if ("*** End Patch".equals(line.trim())) {
                if (current != null) ops.add(current);
                current = null;
                return ops;
            }
            if (!started) continue;
            if (line.startsWith("*** Add File: ")) {
                if (current != null) ops.add(current);
                current = new Op("add", line.substring("*** Add File: ".length()).trim());
            } else if (line.startsWith("*** Update File: ")) {
                if (current != null) ops.add(current);
                current = new Op("update", line.substring("*** Update File: ".length()).trim());
            } else if (line.startsWith("*** Delete File: ")) {
                if (current != null) ops.add(current);
                current = new Op("delete", line.substring("*** Delete File: ".length()).trim());
            } else if (line.startsWith("*** Move to:")) {
                // 改名要同时处理新旧两个路径（锁、回滚、读状态），这里不做；给一句能照着办的话，
                // 而不是让它混进 hunk 里报“含非法行”（2026-12-01 审查）
                throw new IllegalArgumentException("暂不支持 *** Move to（改名）：请先用 Update File 改内容，"
                        + "改名用 Bash 执行 git mv（或 move）");
            } else if (current != null) {
                if (line.startsWith("@@")) {
                    current.hunks.add(new ArrayList<String>());
                } else if ("update".equals(current.kind)) {
                    if (current.hunks.isEmpty()) current.hunks.add(new ArrayList<String>());
                    if (EOF_MARKER.equals(line.trim())) {
                        // 文件尾锚点：记进当前 hunk，applyHunks 校验上下文确实在文件末尾（以前当成非法行整份拒绝）
                        List<String> hunk = current.hunks.get(current.hunks.size() - 1);
                        if (hunk.isEmpty()) throw new IllegalArgumentException(EOF_MARKER + " 前面至少要有一行上下文");
                        hunk.add(EOF_MARKER);
                    } else {
                        current.hunks.get(current.hunks.size() - 1).add(line);
                    }
                } else {
                    current.lines.add(line);
                }
            }
        }
        throw new IllegalArgumentException("缺少 *** End Patch");
    }

    private static List<String> stripPrefixStrict(List<String> lines, char prefix) {
        List<String> out = new ArrayList<String>();
        for (String line : lines) {
            if (line.startsWith(String.valueOf(prefix))) out.add(line.substring(1));
            else if (line.isEmpty()) out.add("");
            else throw new IllegalArgumentException("Add File 行缺少 " + prefix + " 前缀: " + line);
        }
        return out;
    }

    private static String joinLines(List<String> lines, boolean trailingNewline) {
        String joined = String.join("\n", lines);
        return trailingNewline && !joined.endsWith("\n") ? joined + "\n" : joined;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static final class Op {
        final String kind;
        final String path;
        final List<String> lines = new ArrayList<String>();
        final List<List<String>> hunks = new ArrayList<List<String>>();
        Op(String kind, String path) {
            this.kind = kind;
            this.path = path;
        }
    }

    private static final class Prepared {
        Path path;
        Op op;
        byte[] original;
        byte[] next;
        Charset charset;
        boolean crlf;
        String decodedText;
        boolean delete;
    }
}
