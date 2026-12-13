package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.diagnostics.SecretRedactor;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 单次任务的结构化时间轴（开发说明 2026-12-06 W18）：任务执行时把「谁在什么时候做了什么」逐行追加到
 * {@code <工作区>/.minion/traces/<会话 id>.jsonl}，界面「诊断」页用 {@link TraceTimeline} 读回来只读回放。
 *
 * <p>一行一个 JSON 对象：{@code {"v":1,"t":距任务开始的毫秒,"e":"事件类型",…}}。事件名与字段名沿用无界面模式
 * stream-json 的叫法（request / child / compaction / retry / tool_batch），两边同一套口径。只记聚合后的事件，
 * 不记逐 token 的增量；自由文本一律先过 {@link SecretRedactor} 再截断，工具参数里口令类的键整项抹掉。
 *
 * <p>写失败、目录只读、超过 {@link #MAX_BYTES}：停写了事，绝不往任务线程上抛——诊断不能拖垮任务本身。
 * 不长期占着文件句柄：每条事件「打开—追加—关闭」，会话删除、杀毒软件、外部查看都不受影响。
 */
public final class SessionTrace {

    private SessionTrace() { }

    /** 行格式版本；字段有不兼容改动时递增，回放器据此决定能不能读 */
    public static final int VERSION = 1;
    public static final String DIR = ".minion/traces";
    /** 单个文件的上限：本次任务超过后补一条 cut 就停写，下次任务开始前把旧文件让给 .1 */
    public static final long MAX_BYTES = 8L * 1024 * 1024;
    /** 自由文本（输入、工具参数、子 Agent 说明……）写进文件前的截断长度 */
    public static final int MAX_TEXT_CHARS = 400;
    /** 工具返回内容的预览长度：只留开头够认出是哪一次调用，不搬正文 */
    public static final int MAX_PREVIEW_CHARS = 160;

    /** 工具参数里按键名整项抹掉的口令类字段。token / key 只认结尾（auth_token、api_key），
     *  max_tokens / token_count 这类计数不抹——不能写成「含 _token」，那会把 max_tokens 也吃进去 */
    private static final Pattern SECRET_KEY = Pattern.compile(
            "(?i)(pass(word|wd)|pwd|secret|api[_-]?key|authorization|cookie|credential|private[_-]?key|access[_-]?key|token$|key$)");

    public static Path file(Path workDir, String sessionId) {
        String safe = sessionId == null ? "session" : sessionId.replaceAll("[^A-Za-z0-9._-]", "_");
        return workDir.resolve(DIR).resolve(safe + ".jsonl");
    }

    /** 会话删除时把时间轴一并带走（.1 轮转文件也在内）；失败静默，不耽误删会话 */
    public static void delete(Path workDir, String sessionId) {
        Path file = file(workDir, sessionId);
        try {
            Files.deleteIfExists(file);
            Files.deleteIfExists(rotated(file));
        } catch (IOException | RuntimeException ignored) { }
    }

    static Path rotated(Path file) {
        return file.resolveSibling(file.getFileName().toString().replaceFirst("\\.jsonl$", ".1.jsonl"));
    }

    /** 旧文件超限：让位给 .1（只留一份），新任务从空文件开始；轮转失败不耽误记录 */
    static void rotate(Path file, long maxBytes) {
        try {
            if (Files.isRegularFile(file) && Files.size(file) > maxBytes)
                Files.move(file, rotated(file), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException ignored) { }
    }

    /** 追加写入器：一个会话一个，任务线程 / 工具线程 / 子 Agent 线程都会调，全部方法同步。 */
    public static final class Writer {
        private final Path file;
        private final long maxBytes;
        private final String model;
        private long bytes;
        private boolean disabled, cut, dirReady;
        private int runs;
        private long runStartNanos;
        private boolean runOpen;

        Writer(Path file, long maxBytes, String model) throws IOException {
            this.file = file;
            this.maxBytes = maxBytes;
            this.model = model;
            this.bytes = Files.isRegularFile(file) ? Files.size(file) : 0;
        }

        /** 只登记、不建目录：会话一直没跑过任务，工作区里就不会多出一个空的 traces 目录 */
        public static Writer open(Path workDir, String sessionId, String model) throws IOException {
            Path file = SessionTrace.file(workDir, sessionId);
            rotate(file, MAX_BYTES);
            return new Writer(file, MAX_BYTES, model);
        }

        Path file() { return file; }

        /** 现在有没有任务在进行（已经 start、还没 end） */
        public synchronized boolean runOpen() { return runOpen; }

        /** 记录器是不是已经停写（目录只读 / 超限 / 会话已删除）。界面据此说明「这个会话没有时间轴」 */
        public synchronized boolean disabled() { return disabled; }

        /** 会话删除时停用：之后再来什么回调都不写，也不另起任务——否则刚删掉的文件会被晚到的回调写回来一份没人认领的 */
        public synchronized void retire() { disabled = true; runOpen = false; }

        /** 新任务开始；已有任务在进行就并进当前任务（运行中再次出现的用户输入属于同一次执行） */
        public synchronized void startRun(String origin) {
            if (!runOpen) beginRun(origin);
        }

        private void beginRun(String origin) {
            runs++;
            runStartNanos = System.nanoTime();
            runOpen = true;
            JsonObject o = header("start");
            o.addProperty("run", runs);
            o.addProperty("at", System.currentTimeMillis());
            o.addProperty("origin", origin == null ? "auto" : origin);
            if (model != null) o.addProperty("model", model);
            write(o);
        }

        /** 任务结束；stats 是每轮结束的统计行（没有就只记时间） */
        public synchronized void endRun(String stats) {
            if (!runOpen) return;
            runOpen = false;
            JsonObject o = header("end");
            if (stats != null) o.addProperty("text", clip(stats, MAX_TEXT_CHARS));
            write(o);
        }

        /** 能开一个新任务的事件（请求、工具、门禁判定……；无人值守的任务没有用户输入那一行）：没有打开的任务先补一个 start */
        public synchronized void emit(String type, JsonObject fields) {
            if (!runOpen) beginRun("auto");
            write(event(type, fields));
        }

        /** 只有任务进行中才有意义的事件（上下文统计、相位、通知、子 Agent 晚到的返回……）。
         *  两次任务之间也会来（回合结束后的统计推送、后台任务收尾）：不另起一段，直接丢——否则回放里会多出
         *  一段永远「未结束」的空任务 */
        public synchronized void duringRun(String type, JsonObject fields) {
            if (!runOpen) return;
            write(event(type, fields));
        }

        private JsonObject event(String type, JsonObject fields) {
            JsonObject o = header(type);
            if (fields != null)
                for (Map.Entry<String, JsonElement> field : fields.entrySet()) o.add(field.getKey(), field.getValue());
            return o;
        }

        private JsonObject header(String type) {
            JsonObject o = new JsonObject();
            o.addProperty("v", VERSION);
            o.addProperty("t", (System.nanoTime() - runStartNanos) / 1_000_000L);
            o.addProperty("e", type);
            return o;
        }

        private void write(JsonObject o) {
            if (disabled) return;
            try {
                byte[] data = (o.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                if (bytes + data.length > maxBytes) {
                    if (!cut) {
                        cut = true;
                        JsonObject marker = header("cut");
                        marker.addProperty("bytes", bytes);
                        writeNow(marker);
                    }
                    disabled = true;
                    return;
                }
                writeNow(o);
                bytes += data.length;
            } catch (IOException | RuntimeException unavailable) {
                disabled = true;
            }
        }

        private void writeNow(JsonObject o) throws IOException {
            byte[] data = (o.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            if (!dirReady) {
                Files.createDirectories(file.getParent());
                dirReady = true;
            }
            try (OutputStream out = Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                out.write(data);
            }
        }
    }

    /** 脱敏 + 截断：所有要写进文件的自由文本都走这里 */
    public static String text(String value) {
        String redacted = SecretRedactor.redact(value == null ? "" : value);
        return clip(redacted, MAX_TEXT_CHARS);
    }

    /** 工具返回内容的开头一小段 */
    public static String preview(String value) {
        return clip(SecretRedactor.redact(value == null ? "" : value), MAX_PREVIEW_CHARS);
    }

    /**
     * 工具参数（JSON 字符串）：口令类的键整项抹掉，其余字符串照常脱敏，最后截断。
     * 能解析就按结构处理——{@link SecretRedactor} 认的是 {@code key=value} / {@code key: value} 写法，
     * JSON 里带引号的 {@code "apiKey":"…"} 它认不出来。解析不了当普通文本处理。
     */
    public static String args(String tool, String json) {
        if (json == null || json.trim().isEmpty()) return "";
        try {
            JsonElement parsed = new JsonParser().parse(json);
            if (parsed.isJsonPrimitive() && parsed.getAsJsonPrimitive().isString()) return text(json);   // 整个参数就是一个字符串：没有键名可看，当普通文本脱敏
            scrub(tool, parsed);
            return clip(parsed.toString(), MAX_TEXT_CHARS);
        } catch (RuntimeException notJson) {
            return text(json);
        }
    }

    private static void scrub(String tool, JsonElement node) {
        if (node == null || node.isJsonNull()) return;
        if (node.isJsonObject()) {
            JsonObject object = node.getAsJsonObject();
            List<String> names = new ArrayList<String>();
            for (Map.Entry<String, JsonElement> entry : object.entrySet()) names.add(entry.getKey());
            for (String name : names) {
                JsonElement value = object.get(name);
                if (value == null) continue;
                if (SECRET_KEY.matcher(name).find() || ("Secrets".equals(tool) && "value".equals(name))) {
                    object.addProperty(name, "<redacted>");
                } else if (value.isJsonObject() || value.isJsonArray()) {
                    scrub(tool, value);
                } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    object.addProperty(name, SecretRedactor.redact(value.getAsString()));
                }
            }
        } else if (node.isJsonArray()) {
            // 数组里直接放的字符串也要脱敏（{"commands":["curl -H 'Authorization: Bearer …'"]}）——
            // 以前只往里递归，这种元素原样落盘（2026-12-10 审计 P1 #35）
            JsonArray array = node.getAsJsonArray();
            for (int i = 0; i < array.size(); i++) {
                JsonElement item = array.get(i);
                if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString())
                    array.set(i, new JsonPrimitive(SecretRedactor.redact(item.getAsString())));
                else scrub(tool, item);
            }
        }
    }

    static String clip(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    /** 事件字段的简便拼装：键值成对出现，值为 null 的不写 */
    static JsonObject obj(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < pairs.length; i += 2) put(o, String.valueOf(pairs[i]), pairs[i + 1]);
        return o;
    }

    static void put(JsonObject o, String key, Object value) {
        if (value == null) return;
        if (value instanceof JsonElement) o.add(key, (JsonElement) value);
        else if (value instanceof String) o.addProperty(key, (String) value);
        else if (value instanceof Boolean) o.addProperty(key, (Boolean) value);
        else if (value instanceof Number) o.addProperty(key, (Number) value);
        else o.addProperty(key, String.valueOf(value));
    }
}
