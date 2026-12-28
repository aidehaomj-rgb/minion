package com.minion.core.ui.input;

import com.google.gson.GsonBuilder;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 输入框草稿跨重启落盘（2.4.44 M3）：一个会话一个文件，放在程序目录的 .minion/drafts 下，文件名是会话编号的 SHA-256，
 * 会话编号里不管有什么字符都变不成路径。纯 Java，不依赖 JavaFX；与输入框草稿之间的换算在界面一侧（InputView）。
 * 文件是 UTF-8 的 JSON，经 {@link AtomicFiles} 先写同目录临时文件再原子替换（不支持原子替换时退回普通替换）。
 * 只存正文、光标与锚点、粘贴块计数，以及文本型的块（命令 / 技能 / 粘贴）；图片、上传文档、IDE 选区是外部内容的副本，
 * 不写内容，只留名字，恢复时在正文里留占位说明。正文加块正文超过 256KiB 不落盘。
 * 读不出的一律当作没有；坏文件改名成 .bak 隔离，不向上抛、不阻断启动。
 */
public final class ComposerDraftStore {
    /** 正文加块正文（UTF-8 字节）的上限；超过不落盘，草稿只留在内存里 */
    public static final int MAX_BYTES = 256 * 1024;
    /** 恢复不出来的附件在正文里留下的占位说明的前后缀 */
    public static final String MISSING_PREFIX = "[需重新添加附件:";
    public static final String MISSING_SUFFIX = "]";
    /** 能带着内容落盘的块类型 */
    private static final Set<String> TEXT_TYPES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("COMMAND", "SKILL", "PASTE")));
    private static final int FORMAT_VERSION = 1;
    /** 文件大到这个数就不当草稿读（正常文件最多 256KiB 内容加 JSON 转义） */
    private static final long MAX_FILE_BYTES = 4L * MAX_BYTES;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final Path dir;
    private boolean enabled;
    /** 关着的时候每个会话只删一次文件，之后纯内存判断 */
    private final Set<String> purged = new HashSet<String>();
    private boolean warnedOversize;
    private boolean warnedWrite;

    private ComposerDraftStore(Path dir) { this.dir = dir; this.enabled = dir != null; }

    /** 打开草稿目录；dir 为 null 表示没有落盘这回事（不读也不写磁盘）。打开本身不建目录、不读文件 */
    public static ComposerDraftStore open(Path dir) { return new ComposerDraftStore(dir); }

    public synchronized boolean enabled() { return enabled; }

    /** 回退开关 composer.draft.persist.enabled（界面每次用到之前按配置同步）。关着时不读不写，并把已经落盘的删掉 */
    public synchronized void enabled(boolean on) {
        boolean next = dir != null && on;
        if (enabled == next) return;
        enabled = next;
        purged.clear();
    }

    /** 块能不能带着内容落盘：只有纯文本的命令、技能、粘贴三类 */
    public static boolean persistable(String type) { return type != null && TEXT_TYPES.contains(type); }

    /** 存一个会话的草稿。关着、没有会话编号、超过上限、写不进去：都不写，返回 false */
    public synchronized boolean save(String sessionId, Saved draft) {
        if (sessionId == null) return false;
        if (!enabled) { purge(sessionId); return false; }
        if (draft == null) { delete(sessionId); return false; }
        if (draft.bytes() > MAX_BYTES) {
            if (!warnedOversize) {
                warnedOversize = true;
                DiagnosticLog.warn("composer-draft", "草稿超过 " + (MAX_BYTES / 1024) + "KiB，不落盘，只留在内存里");
            }
            return false;
        }
        purged.remove(sessionId);
        try {
            AtomicFiles.writeText(fileFor(sessionId), json(draft), StandardCharsets.UTF_8);
            return true;
        } catch (IOException | RuntimeException failure) {
            if (!warnedWrite) {
                warnedWrite = true;
                DiagnosticLog.warn("composer-draft", "草稿落盘失败: " + failure);
            }
            return false;
        }
    }

    /** 读一个会话的草稿；没有、关着、读不出都返回 null。损坏的文件改名成 .bak 隔离，不阻断启动 */
    public synchronized Saved load(String sessionId) {
        if (sessionId == null) return null;
        if (!enabled) { purge(sessionId); return null; }
        Path file = fileFor(sessionId);
        try {
            if (!Files.isRegularFile(file)) return null;
            Saved loaded = null;
            try {
                if (Files.size(file) <= MAX_FILE_BYTES) loaded = parse(readUtf8(file));
            } catch (IOException | RuntimeException broken) {
                // 读不出、不是合法的 JSON：落到下面隔离
            }
            if (loaded != null) return loaded;
            Files.move(file, file.resolveSibling(file.getFileName().toString() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
            DiagnosticLog.warn("composer-draft", "草稿文件损坏，已隔离成 " + file.getFileName() + ".bak");
        } catch (IOException | RuntimeException broken) {
            // 改不动（被别的程序占着等）就当作没有，下次再试：草稿落盘只是便利功能，不阻断启动
        }
        return null;
    }

    /** 删掉一个会话的草稿文件；没有也不抛。同一个会话连续删只在第一次碰磁盘 */
    public synchronized void delete(String sessionId) {
        if (sessionId == null) return;
        purge(sessionId);
    }

    /** 关着的时候按会话清掉已落盘的那份（只清一次） */
    private void purge(String sessionId) {
        if (dir == null || !purged.add(sessionId)) return;
        try {
            Files.deleteIfExists(fileFor(sessionId));
        } catch (IOException | RuntimeException ignored) {
            purged.remove(sessionId);                              // 这次没删成，下次再试
        }
    }

    /** 会话编号 → 文件名：SHA-256 的十六进制 */
    Path fileFor(String sessionId) { return dir.resolve(sha256(sessionId) + ".json"); }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                out[i * 2] = HEX[(digest[i] >> 4) & 0xF];
                out[i * 2 + 1] = HEX[digest[i] & 0xF];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK 没有 SHA-256", impossible);
        }
    }

    private static String readUtf8(Path file) throws IOException {
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    private static String json(Saved draft) throws IOException {
        List<Map<String, Object>> chips = new ArrayList<Map<String, Object>>();
        for (Chip chip : draft.chips) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("type", chip.type);
            item.put("content", chip.content);
            if (chip.placeholder != null) item.put("placeholder", chip.placeholder);
            chips.add(item);
        }
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("version", FORMAT_VERSION);
        root.put("text", draft.text);
        root.put("anchor", Integer.valueOf(draft.anchor));
        root.put("caret", Integer.valueOf(draft.caret));
        root.put("pasteSeq", Integer.valueOf(draft.pasteSeq));
        root.put("chips", chips);
        root.put("missing", new ArrayList<String>(draft.missing));
        StringWriter out = new StringWriter();
        new GsonBuilder().disableHtmlEscaping().create().toJson(root, out);
        return out.toString();
    }

    /** 严格读 {"version":1,"text":…,"anchor":…,"caret":…,"pasteSeq":…,"chips":[…],"missing":[…]}：
     *  version 和 text 必须有且类型要对，其余整数项类型不对也算读不出；不认识的字段跳过；
     *  块和附件名单里认不出来的条目跳过（正文能回来比整份作废要紧） */
    private static Saved parse(String body) throws IOException {
        JsonReader reader = new JsonReader(new StringReader(body));
        try {
            reader.setLenient(false);
            if (reader.peek() != JsonToken.BEGIN_OBJECT) throw new IOException("不是 JSON 对象");
            reader.beginObject();
            int version = 0, anchor = 0, caret = 0, pasteSeq = 0;
            String text = null;
            List<Chip> chips = new ArrayList<Chip>();
            List<String> missing = new ArrayList<String>();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("version".equals(name)) version = expectInt(reader);
                else if ("text".equals(name)) text = expectString(reader);
                else if ("anchor".equals(name)) anchor = expectInt(reader);
                else if ("caret".equals(name)) caret = expectInt(reader);
                else if ("pasteSeq".equals(name)) pasteSeq = expectInt(reader);
                else if ("chips".equals(name)) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        Chip chip = readChip(reader);
                        if (chip != null) chips.add(chip);
                    }
                    reader.endArray();
                } else if ("missing".equals(name)) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        if (reader.peek() == JsonToken.STRING) missing.add(reader.nextString());
                        else reader.skipValue();
                    }
                    reader.endArray();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("结尾有多余内容");
            if (version < 1 || text == null) throw new IOException("缺 version 或 text");
            return new Saved(text, anchor, caret, pasteSeq, chips, missing);
        } finally {
            reader.close();
        }
    }

    private static int expectInt(JsonReader reader) throws IOException {
        if (reader.peek() != JsonToken.NUMBER) throw new IOException("应为整数");
        return reader.nextInt();
    }

    private static String expectString(JsonReader reader) throws IOException {
        if (reader.peek() != JsonToken.STRING) throw new IOException("应为字符串");
        return reader.nextString();
    }

    /** 读一个块；不是对象、没有类型或正文、类型带不了内容的都跳过（返回 null），不算坏文件 */
    private static Chip readChip(JsonReader reader) throws IOException {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue();
            return null;
        }
        String type = null, content = null, placeholder = null;
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("type".equals(name) && reader.peek() == JsonToken.STRING) type = reader.nextString();
            else if ("content".equals(name) && reader.peek() == JsonToken.STRING) content = reader.nextString();
            else if ("placeholder".equals(name) && reader.peek() == JsonToken.STRING) placeholder = reader.nextString();
            else reader.skipValue();
        }
        reader.endObject();
        return type != null && content != null && persistable(type) ? new Chip(type, content, placeholder) : null;
    }

    /** 恢复到输入框的正文：原文照旧，后面一条一行补上恢复不出来的附件的占位说明。
     *  占位说明附在末尾，原文里的光标、锚点位置不受影响 */
    public static String restoredText(Saved saved) {
        if (saved == null) return "";
        StringBuilder out = new StringBuilder(saved.text);
        for (String name : saved.missing) {
            if (out.length() > 0) out.append('\n');
            out.append(MISSING_PREFIX).append(name).append(MISSING_SUFFIX);
        }
        return out.toString();
    }

    /** 光标、锚点落在恢复出来的正文范围里 */
    public static int clampPosition(Saved saved, int position) {
        return saved == null ? 0 : Math.max(0, Math.min(position, restoredText(saved).length()));
    }

    /** 可落盘的一个块：类型、正文，粘贴块另有它在正文里的行内占位符 */
    public static final class Chip {
        public final String type;
        public final String content;
        public final String placeholder;

        public Chip(String type, String content, String placeholder) {
            this.type = type;
            this.content = content;
            this.placeholder = placeholder;
        }
    }

    /** 可落盘的一份草稿（纯数据）。带不了内容的块在构造时就丢掉：内容不进内存，也就到不了磁盘 */
    public static final class Saved {
        public final String text;
        public final int anchor, caret, pasteSeq;
        public final List<Chip> chips;
        /** 恢复不出来的附件的名字（图片、上传文档、IDE 选区） */
        public final List<String> missing;

        public Saved(String text, int anchor, int caret, int pasteSeq, List<Chip> chips, List<String> missing) {
            this.text = text == null ? "" : text;
            this.anchor = anchor;
            this.caret = caret;
            this.pasteSeq = pasteSeq;
            List<Chip> kept = new ArrayList<Chip>();
            if (chips != null) for (Chip chip : chips)
                if (chip != null && chip.content != null && persistable(chip.type)) kept.add(chip);
            this.chips = Collections.unmodifiableList(kept);
            List<String> lost = new ArrayList<String>();
            if (missing != null) for (String name : missing) if (name != null) lost.add(name);
            this.missing = Collections.unmodifiableList(lost);
        }

        /** 正文加块正文的 UTF-8 字节数（体积上限按这个算） */
        long bytes() {
            long total = utf8(text);
            for (Chip chip : chips) total += utf8(chip.content);
            return total;
        }

        private static long utf8(String text) { return text.getBytes(StandardCharsets.UTF_8).length; }
    }
}
