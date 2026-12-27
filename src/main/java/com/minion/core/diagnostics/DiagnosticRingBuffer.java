package com.minion.core.diagnostics;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

/**
 * P2-3 跨工具诊断 ring buffer：进程级、内存定容，只存最近若干次工具调用的元数据。
 *
 * 每条只有七个字段：序号、时间、工具名、耗时、成败、错误码、会话哈希。工具参数、结果正文、URL、文件路径、
 * 异常消息、堆栈一律不入。默认关闭（diagnostic.ring.enabled=false），开关关着时没有调用方会走到这里；
 * 开着时由 Logs 的 metrics-export 随本地指标一起导出（toolRing）。
 */
public final class DiagnosticRingBuffer {
    private static final int DEFAULT_CAPACITY = 256;
    private static final int MIN_CAPACITY = 32;
    private static final int MAX_CAPACITY = 1024;
    private static final int TOOL_NAME_MAX = 40;
    private static final int ERR_CODE_MAX = 40;
    private static final int PARSE_MAX_CHARS = 65536;
    private static final String SCOPE = "process_recent_tools";
    private static final String NO_SESSION = "-";
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final Pattern UNSAFE_TOOL_CHAR = Pattern.compile("[^A-Za-z0-9_.:-]");
    private static final Pattern LEGAL_ERR_CODE = Pattern.compile("[A-Za-z0-9_:-]{1,40}");

    private static DiagnosticRingBuffer global;

    private JsonObject[] slots;   // 定长环形数组
    private int head;             // 最老一条的位置
    private int count;
    private long droppedCount;
    private long seq;

    public DiagnosticRingBuffer(int capacity) { slots = new JsonObject[clamp(capacity)]; }

    private static int clamp(int capacity) {
        return Math.max(MIN_CAPACITY, Math.min(MAX_CAPACITY, capacity));
    }

    /** 进程级缓冲，第一次用到时才建 */
    public static synchronized DiagnosticRingBuffer global() {
        if (global == null) global = new DiagnosticRingBuffer(DEFAULT_CAPACITY);
        return global;
    }

    /** 按配置调整进程级缓冲的容量（夹到 32..1024），只留最新的那些条 */
    public static void configure(int capacity) { global().capacity(capacity); }

    /** 测试用：清空进程级缓冲的事件、丢弃计数和序号，容量恢复默认，免得污染同一 JVM 里的其它用例 */
    public static synchronized void clearForTests() {
        if (global != null) global.reset();
    }

    /** 调整容量（夹到 32..1024），只留最新的那些条 */
    public synchronized void capacity(int capacity) {
        int target = clamp(capacity);
        if (target == slots.length) return;
        int keep = Math.min(count, target);
        JsonObject[] newest = new JsonObject[keep];
        for (int i = 0; i < keep; i++) newest[i] = slot(count - keep + i);
        droppedCount += count - keep;
        slots = new JsonObject[target];
        head = 0;
        count = 0;
        for (JsonObject event : newest) push(event);
    }

    /**
     * 记一次工具调用，只存元数据：工具名（清洗、截到 40 字符）、耗时（负数按 0）、成败、错误码、会话号的 SHA-256 前 8 位。
     * 错误码只认结果 JSON 顶层的 errorCode（没有它才看 code），而且必须是 1..40 个 [A-Za-z0-9_:-] 字符；别的一律记空串，
     * 不从 error、message 或异常文字里截。这里出任何问题都不往外抛，不影响工具调用本身。
     */
    public synchronized void record(String toolName, long durationMs, boolean ok, String resultJson, String sessionKey) {
        String tool, errCode, session;
        try {
            tool = safeTool(toolName);
            errCode = errCodeOf(resultJson);
            session = sessionHash(sessionKey);
        } catch (RuntimeException | StackOverflowError ignored) {
            return;
        }
        JsonObject event = new JsonObject();
        event.addProperty("seq", ++seq);
        event.addProperty("at", System.currentTimeMillis());
        event.addProperty("tool", tool);
        event.addProperty("ms", Math.max(0L, durationMs));
        event.addProperty("ok", ok);
        event.addProperty("errCode", errCode);
        event.addProperty("session", session);
        push(event);
    }

    /** capacity、size、droppedCount、scope、events（按 seq 从旧到新，给的是副本） */
    public synchronized JsonObject snapshotJson() {
        JsonObject out = new JsonObject();
        out.addProperty("capacity", slots.length);
        out.addProperty("size", count);
        out.addProperty("droppedCount", droppedCount);
        out.addProperty("scope", SCOPE);
        JsonArray events = new JsonArray();
        for (int i = 0; i < count; i++) events.add(slot(i).deepCopy());
        out.add("events", events);
        return out;
    }

    public synchronized int capacity() { return slots.length; }
    public synchronized int size() { return count; }
    public synchronized long droppedCount() { return droppedCount; }

    private void push(JsonObject event) {
        if (count == slots.length) {   // 满了：挤掉最老的一条
            head = (head + 1) % slots.length;
            count--;
            droppedCount++;
        }
        slots[(head + count) % slots.length] = event;
        count++;
    }

    /** 从旧到新数第 i 条 */
    private JsonObject slot(int i) { return slots[(head + i) % slots.length]; }

    private synchronized void reset() {
        slots = new JsonObject[DEFAULT_CAPACITY];
        head = 0;
        count = 0;
        droppedCount = 0;
        seq = 0;
    }

    private static String safeTool(String toolName) {
        if (toolName == null || toolName.isEmpty()) return "";
        String safe = UNSAFE_TOOL_CHAR.matcher(toolName).replaceAll("_");
        return safe.length() > TOOL_NAME_MAX ? safe.substring(0, TOOL_NAME_MAX) : safe;
    }

    private static String errCodeOf(String resultJson) {
        String text = resultJson == null ? "" : resultJson.trim();
        if (!text.startsWith("{") || text.length() > PARSE_MAX_CHARS) return "";
        JsonElement top;
        try {
            top = JsonParser.parseString(text);
        } catch (RuntimeException | StackOverflowError parseFailure) {
            return "";
        }
        if (top == null || !top.isJsonObject()) return "";
        JsonObject object = top.getAsJsonObject();
        JsonElement raw = object.get("errorCode");
        if (raw == null || raw.isJsonNull()) raw = object.get("code");
        if (raw == null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString()) return "";
        String code = raw.getAsString();
        return code.length() <= ERR_CODE_MAX && LEGAL_ERR_CODE.matcher(code).matches() ? code : "";
    }

    private static String sessionHash(String sessionKey) {
        if (sessionKey == null || sessionKey.isEmpty()) return NO_SESSION;
        return sha256Hex(sessionKey).substring(0, 8);
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0xF];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
