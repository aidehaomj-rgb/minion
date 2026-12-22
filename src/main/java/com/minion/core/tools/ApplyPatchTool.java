package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.config.Config;
import com.minion.core.tools.confirm.ConfirmGate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
 * 匹配走四级容错（L0 精确 / L1 行尾空白 / L2 两端空白 / L3 Unicode 标点，后者默认关），
 * 每级候选必须唯一；跨文件预演全过 + 写前原始字节复核一致才落盘，失败回执附 PATCH_ERROR_JSON。
 */
public class ApplyPatchTool implements Tool {

    private static final byte[] UTF8_BOM = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private final Workspace workspace;
    private final String skillsDir;
    private final String tmpDir;
    private final CheckpointStore checkpoints;
    private final ConfirmGate confirm;
    private final com.minion.core.security.ReadStateStore readState;
    private final boolean ccSemantics;
    private Config config;
    /** 测试注入用：全部文件预演完成、写盘复核之前执行（模拟外部并发改写）；默认 null */
    volatile Runnable beforeWriteHook;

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

    public void setConfig(Config config) { this.config = config; }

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
            return failure("INVALID_PATCH", "", -1, "", null,
                    "缺少 patch 参数", "请提供以 *** Begin Patch 开始、*** End Patch 结束的补丁文本。");
        }
        List<Op> parsed;
        try {
            String normalized = TextEditSupport.normalizeNewlines(args.get("patch").getAsString());
            parsed = parse(normalized);
            for (Op op : parsed) op.parsedHunks = PatchMatchEngine.toHunks(op.hunks, op.hunkHeaders);
        } catch (IllegalArgumentException invalid) {
            return failure("INVALID_PATCH", "", -1, "", null,
                    "补丁格式错误: " + invalid.getMessage(), "请按 Codex 补丁格式修正后重发（支持 Add/Update/Delete File，不支持 Move to）。");
        }
        if (parsed.isEmpty()) {
            return failure("INVALID_PATCH", "", -1, "", null,
                    "补丁没有文件操作", "请在 *** Begin Patch 与 *** End Patch 之间加入文件操作段。");
        }

        Map<Path, Op> ops = new LinkedHashMap<Path, Op>();
        Map<String, Path> seen = new LinkedHashMap<String, Path>();
        for (Op op : parsed) {
            if (op.path == null || op.path.trim().isEmpty()) {
                return failure("INVALID_PATCH", "", -1, "", null, "文件路径为空", "请给出补丁段内的目标文件相对路径。");
            }
            Path path;
            try {
                path = PathsGuard.resolve(workspace.cwd().toString(), op.path);
            } catch (RuntimeException badPath) {
                return failure("PATH_OUTSIDE_WORKSPACE", op.path, -1, "", null,
                        "非法或越界文件路径: " + op.path, "请改用工作区内相对路径。");
            }
            String identity = path.toAbsolutePath().normalize().toString();
            if (isWindows()) identity = identity.toLowerCase(Locale.ROOT);
            if (seen.containsKey(identity)) {
                return failure("INVALID_PATCH", op.path, -1, "", null,
                        "同一路径在补丁中出现多次: " + op.path, "请把同一文件的改动合并到一个 Update File 段内。");
            }
            ToolResult outside = TextEditSupport.outside(workspace, skillsDir, tmpDir, path);
            if (outside != null && (confirm == null || !confirm.checkEscapeWrite(this, args, path.toString()))) {
                return failure("PATH_OUTSIDE_WORKSPACE", op.path, -1, "", null,
                        outside.output + "（已拒绝，未修改任何文件）",
                        "只允许修改工作区内的相对路径文件；请把目标移到工作区内并重新生成补丁。");
            }
            if ("add".equals(op.kind)) {
                if (Files.exists(path)) {
                    return failure("TARGET_ALREADY_EXISTS", op.path, -1, "", null,
                            "Add File 目标已存在: " + path, "该文件已存在；若要修改请改用 Update File，或换一个新文件名。");
                }
            } else {
                if (!Files.exists(path)) {
                    return failure("FILE_NOT_FOUND", op.path, -1, "", null,
                            "文件不存在: " + path, "目标文件不存在；请先用 Read/Glob 确认路径，新增文件请改用 Add File。");
                }
                if (Files.isDirectory(path)) {
                    return failure("INVALID_PATCH", op.path, -1, "", null,
                            "是目录: " + path, "补丁目标必须是普通文件，不能是目录。");
                }
                ToolResult gate = TextEditSupport.readGate(path, readState, ccSemantics);
                if (gate != null) {
                    String cat = gate.output.contains("SHA-256") || gate.output.contains("修改")
                            ? "CONCURRENT_MODIFICATION" : "INVALID_PATCH";
                    return failure(cat, op.path, -1, "", null, gate.output, "请先 Read 该文件获取最新内容后再重发补丁。");
                }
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
                    return failure("CONCURRENT_MODIFICATION", "", -1, "", null,
                            "补丁目标正被其他操作占用，请稍后重试", "稍后重试，或拆分为更小的文件批次重试。");
                }
                acquired.add(lock);
            }
            try {
                return applyLocked(ops, paths);
            } catch (IllegalArgumentException invalid) {
                return failure("INVALID_PATCH", "", -1, "", null,
                        "补丁预演失败，未修改任何文件: " + invalid.getMessage(),
                        "请检查补丁各行前缀（空格/−/+）与文件路径后重发。");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failure("CONCURRENT_MODIFICATION", "", -1, "", null,
                    "应用补丁被取消（等待文件锁时线程中断）", "稍后重试。");
        } finally {
            for (int i = acquired.size() - 1; i >= 0; i--) acquired.get(i).unlock();
        }
    }

    private PatchMatchEngine.Options matchOptions() {
        PatchMatchEngine.Options o = new PatchMatchEngine.Options();
        o.fuzzyWhitespaceEnabled = config == null
                || Boolean.parseBoolean(config.get("applyPatch.fuzzyWhitespace.enabled", "true"));
        o.unicodePunctuationEnabled = config != null
                && Boolean.parseBoolean(config.get("applyPatch.unicodePunctuation.enabled", "false"));
        return o;
    }

    private ToolResult applyLocked(Map<Path, Op> ops, List<Path> paths) throws IOException {
        PatchMatchEngine.Options options = matchOptions();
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
                if (hasUtf16Bom(p.original) || containsNul(p.original)) {
                    return failure("ENCODING_UNSUPPORTED", op.path, -1, "", null,
                            "文件编码不支持（疑似 UTF-16 或二进制文件，拒绝按文本改写）: " + path,
                            "请改用二进制/对应编码工具处理，或先用外部工具转成 UTF-8。");
                }
                boolean bom = hasUtf8Bom(p.original);
                byte[] body = bom ? Arrays.copyOfRange(p.original, 3, p.original.length) : p.original;
                TextFiles.Decoded decoded;
                try {
                    decoded = TextFiles.decode(body);
                } catch (RuntimeException badEncoding) {
                    return failure("ENCODING_UNSUPPORTED", op.path, -1, "", null,
                            "文件编码已损坏（UTF-8 与 GBK 均无法解码）: " + path,
                            "请先用 Bash/Read 确认文件编码并转为 UTF-8 或 GBK 后再打补丁。");
                }
                p.charset = decoded.charset;
                p.bom = bom;
                p.decodedText = decoded.text;
            } else {
                p.charset = StandardCharsets.UTF_8;
            }
            prepared.put(path, p);
        }

        for (Prepared p : prepared.values()) {
            if ("add".equals(p.op.kind)) {
                List<String> lines;
                try {
                    lines = stripPrefixStrict(p.op.lines, '+');
                } catch (IllegalArgumentException invalid) {
                    return failure("INVALID_PATCH", p.op.path, -1, "", null,
                            "补丁格式错误: " + invalid.getMessage(), "Add File 段每一行都必须以 + 开头（空行可留空）。");
                }
                p.next = joinLines(lines, true).getBytes(StandardCharsets.UTF_8);
            } else if ("delete".equals(p.op.kind)) {
                p.delete = true;
            } else {
                PatchMatchEngine.FileResult matched = PatchMatchEngine.apply(
                        p.decodedText, p.op.parsedHunks, options, p.op.path);
                if (!matched.ok) {
                    PatchMatchEngine.PatchError e = matched.error;
                    String text = "补丁预演失败，未修改任何文件: " + p.op.path + " - " + e.message + "\n" + e.formatBlock();
                    return ToolResult.errorWithoutSideEffects(text);
                }
                byte[] body = encodeStrict(matched.nextText, p.charset);
                if (body == null) {
                    return failure("ENCODING_UNSUPPORTED", p.op.path, -1, "", null,
                            "补丁新增字符无法用原文件编码 " + p.charset.name() + " 表示，已放弃写入以免产生 ? 乱码: " + p.op.path,
                            "请改用 UTF-8 编码保存目标文件，或避免在 GBK 文件中写入该编码不支持的字符。");
                }
                p.next = p.bom ? concat(UTF8_BOM, body) : body;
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
                    return failure("CONCURRENT_MODIFICATION", p.op.path, -1, "", null,
                            "创建补丁前检查点失败，未修改文件: " + e.getMessage(), "确认磁盘可写后重试。");
                }
            }
        }
        for (Prepared p : prepared.values()) {
            if ("add".equals(p.op.kind)) continue;
            ToolResult secondGate = TextEditSupport.readGate(p.path, readState, ccSemantics);
            if (secondGate != null) return secondGate;
        }

        // 写前并发复核：跨文件 patch 在全部算完后、任何文件落盘前再核对一次读取时原始字节，不一致则整份放弃
        Runnable hook = beforeWriteHook;
        if (hook != null) hook.run();
        for (Prepared p : prepared.values()) {
            if ("add".equals(p.op.kind)) {
                if (Files.exists(p.path)) {
                    return concurrentFailure(p.op.path, "新增目标在补丁计算期间已被外部创建: " + p.path);
                }
                continue;
            }
            byte[] now;
            try {
                now = Files.readAllBytes(p.path);
            } catch (IOException gone) {
                return concurrentFailure(p.op.path, "补丁计算期间文件已被外部删除或不可读: " + p.path);
            }
            if (!Arrays.equals(p.original, now)) {
                return concurrentFailure(p.op.path, "补丁计算期间文件已被外部修改（原始字节不一致），已放弃整份补丁: " + p.path);
            }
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
            List<String> stuck = rollback(written);
            for (CheckpointStore.Entry entry : checkpointsCreated) try { checkpoints.seal(entry); } catch (IOException ignored) { }
            String message = "原子补丁写盘失败: " + failure.getMessage() + "。";
            if (stuck.isEmpty()) return failure("CONCURRENT_MODIFICATION", "", -1, "", null,
                    message + "已回滚 " + written.size() + " 个已写文件", "请确认磁盘状态后重新 Read 并重试。");
            return failure("CONCURRENT_MODIFICATION", "", -1, "", null,
                    message + "已尝试回滚，但以下文件未能恢复到补丁前的内容"
                            + "（可在可靠性面板从检查点恢复，或手动处理）: " + String.join(", ", stuck),
                    "请从检查点恢复上述文件或手动核对后重试。");
        }
        for (CheckpointStore.Entry entry : checkpointsCreated) checkpoints.seal(entry);
        for (Prepared p : prepared.values()) {
            if (p.delete) {
                if (readState != null) readState.forget(p.path);
            } else TextEditSupport.updateReadState(p.path, readState);
        }
        return ToolResult.success("补丁已原子应用: " + prepared.size() + " 个文件");
    }

    private static ToolResult concurrentFailure(String relFile, String text) {
        PatchMatchEngine.PatchError e = baseError("CONCURRENT_MODIFICATION", relFile, -1, "", null);
        e.message = text;
        e.correctionHint = "目标文件在补丁应用期间被其他进程改动，本次未覆盖其内容；请重新 Read 文件合并最新改动后再生成补丁。";
        return ToolResult.errorWithoutSideEffects(text + "\n" + e.formatBlock());
    }

    private static ToolResult failure(String category, String relFile, int hunkIndex, String hunkHeader,
                                      Integer expectedLine, String text, String hint) {
        PatchMatchEngine.PatchError e = baseError(category, relFile, hunkIndex, hunkHeader, expectedLine);
        e.message = text;
        e.correctionHint = hint;
        return ToolResult.errorWithoutSideEffects(text + "\n" + e.formatBlock());
    }

    private static PatchMatchEngine.PatchError baseError(String category, String relFile, int hunkIndex,
                                                         String hunkHeader, Integer expectedLine) {
        PatchMatchEngine.PatchError e = new PatchMatchEngine.PatchError();
        e.errorCategory = category;
        e.file = relFile == null ? "" : relFile;
        e.hunkIndex = hunkIndex;
        e.hunkHeader = hunkHeader == null ? "" : hunkHeader;
        e.expectedLine = expectedLine;
        e.matchedLevel = "L0_EXACT";
        return e;
    }

    private static boolean hasUtf8Bom(byte[] b) {
        return b != null && b.length >= 3 && b[0] == UTF8_BOM[0] && b[1] == UTF8_BOM[1] && b[2] == UTF8_BOM[2];
    }

    private static boolean hasUtf16Bom(byte[] b) {
        if (b == null || b.length < 2) return false;
        return (b[0] == (byte) 0xFF && b[1] == (byte) 0xFE) || (b[0] == (byte) 0xFE && b[1] == (byte) 0xFF);
    }

    private static boolean containsNul(byte[] b) {
        int limit = Math.min(b.length, 8192);
        for (int i = 0; i < limit; i++) if (b[i] == 0) return true;
        return false;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] encodeStrict(String text, Charset charset) {
        try {
            ByteBuffer buf = charset.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(text));
            byte[] out = new byte[buf.remaining()];
            buf.get(out);
            return out;
        } catch (CharacterCodingException e) {
            return null;
        }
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
                throw new IllegalArgumentException("暂不支持 *** Move to（改名）：请先用 Update File 改内容，"
                        + "改名用 Bash 执行 git mv（或 move）");
            } else if (current != null) {
                if (line.startsWith("@@")) {
                    current.hunks.add(new ArrayList<String>());
                    current.hunkHeaders.add(line);
                } else if ("update".equals(current.kind)) {
                    if (current.hunks.isEmpty()) {
                        current.hunks.add(new ArrayList<String>());
                        current.hunkHeaders.add("");
                    }
                    if (PatchMatchEngine.EOF_MARKER.equals(line.trim())) {
                        List<String> hunk = current.hunks.get(current.hunks.size() - 1);
                        if (hunk.isEmpty()) throw new IllegalArgumentException(PatchMatchEngine.EOF_MARKER + " 前面至少要有一行上下文");
                        hunk.add(PatchMatchEngine.EOF_MARKER);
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
        final List<String> hunkHeaders = new ArrayList<String>();
        List<PatchMatchEngine.Hunk> parsedHunks;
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
        boolean bom;
        String decodedText;
        boolean delete;
    }
}
