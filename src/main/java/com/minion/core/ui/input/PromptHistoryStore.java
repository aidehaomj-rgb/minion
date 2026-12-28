package com.minion.core.ui.input;

import com.google.gson.GsonBuilder;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.minion.core.tools.AtomicFiles;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 输入框的历史输入（2.4.44 M1）：只存用户自己发过的正文，旧的在前；纯 Java，不依赖 JavaFX。
 * 落盘是 UTF-8 的 JSON，经 {@link AtomicFiles} 先写同目录临时文件再原子替换；读不出的一律当作空历史，不向上抛。
 */
public final class PromptHistoryStore {
    public static final int MAX_ENTRIES = 200;
    public static final int MAX_ENTRY_BYTES = 32 * 1024;
    private static final int FORMAT_VERSION = 1;

    private final Path file;
    private final List<String> entries = new ArrayList<String>();
    /** 本实例最后一次读到或写下的文件（大小 + 修改时间）：对不上就是别的实例写过，写之前先原样采用盘上的 */
    private long diskSize = -1;
    private long diskTime = -1;

    private PromptHistoryStore(Path file) { this.file = file; }

    /** 打开历史文件；file 为 null 表示关着（不读也不写磁盘） */
    public static PromptHistoryStore open(Path file) {
        PromptHistoryStore store = new PromptHistoryStore(file);
        if (file != null) store.loadOnOpen();
        return store;
    }

    public synchronized boolean enabled() { return file != null; }

    /** 旧 → 新的快照 */
    public synchronized List<String> entries() { return new ArrayList<String>(entries); }

    /** 记一条已发送的正文：空白的、超过单条上限的不记；与上一条相同的不重复记。返回是否记下了 */
    public synchronized boolean add(String text) {
        if (file == null || !recordable(text)) return false;
        syncWithDisk();
        if (!entries.isEmpty() && entries.get(entries.size() - 1).equals(text)) return false;
        entries.add(text);
        if (entries.size() > MAX_ENTRIES) entries.subList(0, entries.size() - MAX_ENTRIES).clear();
        try {
            persist();
        } catch (IOException | RuntimeException failure) {
            // 落不了盘也留在内存里：历史输入只是便利功能，不能影响发送
        }
        return true;
    }

    private void loadOnOpen() {
        BasicFileAttributes[] stamp = new BasicFileAttributes[1];
        List<String> loaded = read(stamp);
        if (loaded == null) {
            if (stamp[0] == null && !Files.isRegularFile(file)) return;     // 还没有文件：第一次记的时候再建
            entries.clear();                                                 // 读不了的当作空历史，并重建
            try {
                persist();
            } catch (IOException | RuntimeException ignored) {
                // 建不了目录、写不进去：内存里照常可用
            }
            return;
        }
        entries.clear();
        entries.addAll(loaded);
        remember(stamp[0]);
    }

    /** 盘上的和本实例最后一次读到 / 写下的不一样就原样采用；文件不在不算被改过 */
    private void syncWithDisk() {
        BasicFileAttributes[] stamp = new BasicFileAttributes[1];
        try {
            Path target = file.toAbsolutePath();
            if (!Files.isRegularFile(target)) return;
            BasicFileAttributes now = Files.readAttributes(target, BasicFileAttributes.class);
            if (now.size() == diskSize && now.lastModifiedTime().toMillis() == diskTime) return;
        } catch (IOException | RuntimeException missing) {
            return;
        }
        List<String> loaded = read(stamp);
        if (loaded == null) return;                                         // 别的实例写坏了：内存里的照旧，落盘时重写
        entries.clear();
        entries.addAll(loaded);
        remember(stamp[0]);
    }

    /** 读文件；解析不了返回 null。stamp[0] 记下读到的这份内容对应的文件属性 */
    private List<String> read(BasicFileAttributes[] stamp) {
        try {
            Path target = file.toAbsolutePath();
            BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) return null;
            List<String> loaded = parse(new String(Files.readAllBytes(target), StandardCharsets.UTF_8));
            stamp[0] = attrs;
            return loaded;
        } catch (IOException | RuntimeException broken) {
            return null;
        }
    }

    private void remember(BasicFileAttributes attrs) {
        diskSize = attrs.size();
        diskTime = attrs.lastModifiedTime().toMillis();
    }

    private void persist() throws IOException {
        AtomicFiles.writeText(file, json(), StandardCharsets.UTF_8);
        remember(Files.readAttributes(file.toAbsolutePath(), BasicFileAttributes.class));
    }

    private String json() throws IOException {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("version", FORMAT_VERSION);
        root.put("entries", new ArrayList<String>(entries));
        StringWriter out = new StringWriter();
        new GsonBuilder().disableHtmlEscaping().create().toJson(root, out);
        return out.toString();
    }

    /** 逐项读 {"version":1,"entries":[...]}：只认对象里的字符串数组，不认识的字段跳过；任何不合形状的都算读不出 */
    private static List<String> parse(String json) throws IOException {
        String body = json.startsWith(String.valueOf((char) 0xFEFF)) ? json.substring(1) : json;
        List<String> loaded = new ArrayList<String>();
        JsonReader reader = new JsonReader(new StringReader(body));
        try {
            reader.setLenient(false);
            if (reader.peek() != JsonToken.BEGIN_OBJECT) throw new IOException("不是 JSON 对象");
            reader.beginObject();
            boolean sawEntries = false;
            while (reader.hasNext()) {
                String name = reader.nextName();
                if (!"entries".equals(name)) {
                    reader.skipValue();
                    continue;
                }
                if (sawEntries || reader.peek() != JsonToken.BEGIN_ARRAY) throw new IOException("entries 不是唯一的数组");
                sawEntries = true;
                reader.beginArray();
                while (reader.hasNext()) {
                    if (reader.peek() != JsonToken.STRING) throw new IOException("entries 里有非字符串");
                    loaded.add(reader.nextString());
                }
                reader.endArray();
            }
            reader.endObject();
            if (!sawEntries || reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("缺 entries 或结尾有多余内容");
        } finally {
            reader.close();
        }
        return normalize(loaded);
    }

    /** 丢掉空白的和超限的，相邻重复只留一条，超过条数上限裁掉最旧的 */
    private static List<String> normalize(List<String> raw) {
        List<String> out = new ArrayList<String>();
        for (String text : raw)
            if (recordable(text) && (out.isEmpty() || !out.get(out.size() - 1).equals(text))) out.add(text);
        if (out.size() > MAX_ENTRIES) return new ArrayList<String>(out.subList(out.size() - MAX_ENTRIES, out.size()));
        return out;
    }

    private static boolean recordable(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        return text.getBytes(StandardCharsets.UTF_8).length <= MAX_ENTRY_BYTES;
    }
}
