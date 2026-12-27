package com.minion.core.context;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.PathsGuard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * P2-2 会话级交付物摘要清单：从进入会话历史的工具结果里只抽回执里的哈希、标识与计数（绝不存 SQL、行数据、
 * 正文片段和绝对路径），纯内存去重保存；导出时才写工作区的 deliverables/ 目录。
 * 开关 deliverable.manifest.enabled 默认关闭，关闭时调用方根本不会创建它。
 */
public final class SessionDeliverables {
    public static final int MAX_ITEMS = 200;
    public static final int MAX_CITATIONS_PER_RESULT = 10;
    public static final int MAX_FILES_PER_RECEIPT = 10;
    public static final int KEEP_EXPORTED = 20;

    static final String FORMAT = "minion-deliverable-manifest-v1";
    static final String SCOPE = "hashes_and_counts_only_no_bodies";
    static final String EXPORT_DIR = "deliverables";
    private static final String FILE_PREFIX = "deliverable-manifest-";
    private static final String FILE_SUFFIX = ".json";
    private static final Random RANDOM = new Random();

    private final Path workspaceRoot;
    private final String sessionId;
    private final String sessionHash;
    private final LinkedHashMap<String, JsonObject> items = new LinkedHashMap<String, JsonObject>();
    private long droppedCount;
    private String latestFile = "";
    private long freshSinceExport;

    /** workspaceRoot 可以为 null（会话没有工作区目录）：照常记录，路径只留文件名，不能导出。 */
    public SessionDeliverables(Path workspaceRoot, String sessionId) {
        Path root = null;
        if (workspaceRoot != null) {
            try { root = workspaceRoot.toAbsolutePath().normalize(); } catch (RuntimeException unusable) { root = null; }
        }
        this.workspaceRoot = root;
        this.sessionId = sessionId;
        this.sessionHash = sessionId == null || sessionId.isEmpty() ? "" : sha256Hex(sessionId).substring(0, 16);
    }

    /** 记录器只属于建它时的那个会话号：/new 给同一个 Session 对象换了号之后，旧记录器就不再属于它。 */
    public synchronized boolean belongsTo(String sessionId) {
        return this.sessionId == null ? sessionId == null : this.sessionId.equals(sessionId);
    }

    /** 采集一条工具结果：只有以 { 开头、能解析成 JSON 对象的才看；形状不对、摘要字段缺失或类型不对的一律不记，绝不抛异常。 */
    public synchronized void recordToolResult(String output) {
        if (output == null) return;
        String text = output.trim();
        if (!text.startsWith("{")) return;
        try {
            JsonElement parsed = new JsonParser().parse(text);
            if (!parsed.isJsonObject()) return;
            JsonObject root = parsed.getAsJsonObject();

            JsonObject truth = object(root, "businessTruth");
            if (truth != null) {
                String actionId = string(truth, "actionId"), truthStatus = string(truth, "truthStatus");
                Long httpStatus = count(truth, "httpStatus");
                String serverState = string(truth, "serverState");
                if (actionId != null && truthStatus != null && httpStatus != null && serverState != null)
                    add(item("business_truth", "actionId", actionId, "truthStatus", truthStatus, "httpStatus", httpStatus, "serverState", serverState));
            }

            JsonObject file = object(root, "fileReceipt");
            if (file != null) {
                JsonArray uploaded = file.has("files") && file.get("files").isJsonArray() ? file.getAsJsonArray("files") : null;
                if (uploaded != null) {
                    recordUploadedFiles(file, uploaded);
                } else {
                    String path = string(file, "path");
                    Long size = count(file, "size");
                    String sha256 = string(file, "sha256"), terminalState = string(file, "terminalState");
                    if (hasPath(path) && size != null && sha256 != null && terminalState != null)
                        add(item("file", "path", displayPath(path), "size", size, "sha256", sha256, "terminalState", terminalState));
                }
            }

            if (root.has("sqlHash") && root.has("schemaHash") && root.has("returnedRows")) {
                String sqlHash = string(root, "sqlHash"), schemaHash = string(root, "schemaHash");
                Long returnedRows = count(root, "returnedRows");
                if (sqlHash != null && schemaHash != null && returnedRows != null) {
                    JsonObject sql = item("sql", "sqlHash", sqlHash, "schemaHash", schemaHash, "returnedRows", returnedRows);
                    // truncated 可选：给了就得是布尔，没给就不写这个键
                    Boolean truncated = bool(root, "truncated");
                    if (!root.has("truncated") || truncated != null) {
                        if (truncated != null) sql.addProperty("truncated", truncated);
                        add(sql);
                    }
                }
            }

            JsonArray citations = root.has("citations") && root.get("citations").isJsonArray() ? root.getAsJsonArray("citations") : null;
            if (citations != null) {
                for (int i = 0; i < Math.min(MAX_CITATIONS_PER_RESULT, citations.size()); i++) {
                    if (!citations.get(i).isJsonObject()) continue;
                    JsonObject citation = citations.get(i).getAsJsonObject();
                    String citationId = string(citation, "citationId"), sourceId = string(citation, "sourceId");
                    String quoteHash = string(citation, "quoteHash");
                    if (citationId != null && sourceId != null && quoteHash != null)
                        add(item("citation", "citationId", citationId, "sourceId", sourceId, "quoteHash", quoteHash));
                }
            }
        } catch (RuntimeException | StackOverflowError notAReceipt) {
            // 工具结果不是预期的形状（包括恶意深嵌套）：这一条不记，不影响回合
        }
    }

    /** 多文件上传回执（顶层 path 只是第一个文件的、sha256 是空串）：不按顶层记，files 数组里前 {@link #MAX_FILES_PER_RECEIPT} 个合法的文件各记一条。
     *  元素不是对象、没有路径，或 size / terminalState 取不出来的跳过；超出 10 个的部分不记，也不算丢弃。 */
    private void recordUploadedFiles(JsonObject receipt, JsonArray files) {
        int recorded = 0;
        for (int i = 0; i < files.size() && recorded < MAX_FILES_PER_RECEIPT; i++) {
            if (!files.get(i).isJsonObject()) continue;
            JsonObject element = files.get(i).getAsJsonObject();
            String path = string(element, "path");
            Long size = count(element, "size");
            String sha256 = stringOrEmpty(element, "sha256"), terminalState = ownOrElseTop(element, receipt, "terminalState");
            if (!hasPath(path) || size == null || sha256 == null || terminalState == null) continue;
            add(item("file", "path", displayPath(path), "size", size, "sha256", sha256, "terminalState", terminalState));
            recorded++;
        }
    }

    public synchronized int itemCount() { return items.size(); }

    public synchronized long droppedCount() { return droppedCount; }

    /** 最近一次成功导出的清单文件（相对工作区、'/' 分隔）；没导出过是空串。 */
    public synchronized String latestFile() { return latestFile; }

    /** 上次导出之后新记进去的条数（去重命中的不算）；导出成功后清零。 */
    public synchronized long freshSinceExport() { return freshSinceExport; }

    /** 清单全文：每次调用都生成新的 manifestId 和 generatedAt。 */
    public synchronized String toManifestJson() {
        JsonObject o = new JsonObject();
        o.addProperty("format", FORMAT);
        o.addProperty("manifestId", UUID.randomUUID().toString());
        o.addProperty("generatedAt", System.currentTimeMillis());
        o.addProperty("session", sessionHash);
        o.addProperty("scope", SCOPE);
        o.addProperty("itemCount", items.size());
        o.addProperty("droppedCount", droppedCount);
        JsonArray array = new JsonArray();
        for (JsonObject item : items.values()) array.add(item);
        o.add("items", array);
        return o.toString();
    }

    /** 写到 workspaceRoot/deliverables/ 下，目录里只留最新的 {@link #KEEP_EXPORTED} 份清单；返回写出的文件。 */
    public synchronized Path exportTo() throws IOException {
        if (workspaceRoot == null) throw new IOException("会话没有工作区目录，交付物摘要清单无处可写");
        Path dir = workspaceRoot.resolve(EXPORT_DIR);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        Path target;
        do {
            target = dir.resolve(FILE_PREFIX + stamp + "-" + String.format(Locale.ROOT, "%04x", RANDOM.nextInt(0x10000)) + FILE_SUFFIX);
        } while (Files.exists(target));
        if (!PathsGuard.inside(workspaceRoot.toString(), target))
            throw new IOException("交付物摘要清单的目标不在工作区之内: " + target.getFileName());
        AtomicFiles.writeText(target, toManifestJson(), StandardCharsets.UTF_8);
        latestFile = workspaceRoot.relativize(target).toString().replace('\\', '/');
        freshSinceExport = 0;
        deleteOlderExports(dir);
        return target;
    }

    private void add(JsonObject item) {
        String key = sha256Hex(dedupKey(item));
        if (items.containsKey(key)) return;
        if (items.size() >= MAX_ITEMS) {
            droppedCount++;
            return;
        }
        items.put(key, item);
        freshSinceExport++;
    }

    /** 造一条条目：字段成对给出（键名、值），值只能是 String / Long / Boolean；kind 排在最前。 */
    private static JsonObject item(String kind, Object... fields) {
        JsonObject item = new JsonObject();
        item.addProperty("kind", kind);
        for (int i = 0; i + 1 < fields.length; i += 2) {
            String name = (String) fields[i];
            Object value = fields[i + 1];
            if (value instanceof Boolean) item.addProperty(name, (Boolean) value);
            else if (value instanceof Long) item.addProperty(name, (Long) value);
            else item.addProperty(name, String.valueOf(value));
        }
        return item;
    }

    /** 去重键：条目的每个值按「长度:值」首尾相接，值里出现什么字符都不会让两条不同的条目撞键。 */
    private static String dedupKey(JsonObject item) {
        StringBuilder key = new StringBuilder();
        for (Map.Entry<String, JsonElement> field : item.entrySet())
            key.append(field.getValue().toString().length()).append(':').append(field.getValue().toString());
        return key.toString();
    }

    /** 清单里不出现绝对路径：工作区里的写成相对工作区（'/' 分隔），工作区外的只留文件名。 */
    private String displayPath(String raw) {
        String unified = raw.replace('\\', '/');
        try {
            Path path = Paths.get(unified);
            if (workspaceRoot != null) {
                Path abs = (path.isAbsolute() ? path : workspaceRoot.resolve(path)).toAbsolutePath().normalize();
                if (abs.startsWith(workspaceRoot)) return workspaceRoot.relativize(abs).toString().replace('\\', '/');
                return fileName(unified);
            }
            return path.isAbsolute() || unified.startsWith("/") || !plainRelative(unified) ? fileName(unified) : unified;
        } catch (RuntimeException unusable) {
            return fileName(unified);
        }
    }

    /** 没有工作区目录可对照时，只有每一段都普普通通的相对路径才原样保留 */
    private static boolean plainRelative(String unified) {
        for (String part : unified.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.indexOf(':') >= 0) return false;
        }
        return true;
    }

    private static String fileName(String unified) {
        int slash = unified.lastIndexOf('/');
        return slash < 0 ? unified : unified.substring(slash + 1);
    }

    private static JsonObject object(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonObject() ? o.getAsJsonObject(key) : null;
    }

    /** 回执里的路径得是个非空白的字符串：没有路径的（下载还没落盘的降级回执 path 是空串）不记。 */
    private static boolean hasPath(String path) {
        return path != null && !path.trim().isEmpty();
    }

    /** files 元素的 sha256：键缺失或是 null 按空串；类型不对返回 null（这个文件不记）。 */
    private static String stringOrEmpty(JsonObject o, String key) {
        return !o.has(key) || o.get(key).isJsonNull() ? "" : string(o, key);
    }

    /** files 元素自己的字符串；元素没有（键缺失或是 null）就取顶层的。 */
    private static String ownOrElseTop(JsonObject element, JsonObject top, String key) {
        return element.has(key) && !element.get(key).isJsonNull() ? string(element, key) : string(top, key);
    }

    /** 回执里的字符串字段：缺失、null、不是字符串都返回 null（调用方按「这一条不记」处理）。 */
    private static String string(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsJsonPrimitive().isString()
                ? o.get(key).getAsString() : null;
    }

    /** 计数类字段：只认十进制整数（至多 18 位，不会溢出）。 */
    private static Long count(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonPrimitive() || !o.get(key).getAsJsonPrimitive().isNumber()) return null;
        String literal = o.get(key).getAsString();
        return literal.matches("-?[0-9]{1,18}") ? Long.valueOf(literal) : null;
    }

    private static Boolean bool(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsJsonPrimitive().isBoolean()
                ? Boolean.valueOf(o.get(key).getAsBoolean()) : null;
    }

    /** 只认本记录器写的清单（deliverable-manifest-*.json 的普通文件），按文件名倒序留最新的 20 份；别的文件和子目录不碰。 */
    private static void deleteOlderExports(Path dir) {
        List<Path> exports = new ArrayList<Path>();
        try (Stream<Path> list = Files.list(dir)) {
            for (Iterator<Path> it = list.iterator(); it.hasNext(); ) {
                Path p = it.next();
                String name = p.getFileName().toString();
                if (name.startsWith(FILE_PREFIX) && name.endsWith(FILE_SUFFIX) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    exports.add(p);
            }
        } catch (IOException | RuntimeException listingFailed) {
            return;   // 这一份清单已经写成；旧清单多留几份无害
        }
        Collections.sort(exports, new Comparator<Path>() {
            @Override public int compare(Path left, Path right) {
                return right.getFileName().toString().compareTo(left.getFileName().toString());
            }
        });
        for (int i = KEEP_EXPORTED; i < exports.size(); i++) {
            try { Files.deleteIfExists(exports.get(i)); }
            catch (IOException | RuntimeException inUse) { /* 被别的程序占着：留着，下次导出再清 */ }
        }
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }
}
