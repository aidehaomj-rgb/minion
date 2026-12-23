package com.minion.core.tools.mcp.trust;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;

/** MCP 工具 inputSchema 的规范化 JSON 与 SHA-256 指纹：对象键排序、无空白、UTF-8。 */
public final class McpSchemaFingerprint {

    private McpSchemaFingerprint() { }

    public static String canonical(JsonElement value) {
        StringBuilder sb = new StringBuilder();
        append(value, sb);
        return sb.toString();
    }

    public static String of(JsonObject schema) {
        return sha256Hex(canonical(schema == null ? new JsonObject() : schema));
    }

    public static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }

    private static void append(JsonElement value, StringBuilder out) {
        if (value == null || value.isJsonNull()) { out.append("null"); return; }
        if (value.isJsonPrimitive()) {
            if (value.getAsJsonPrimitive().isString()) out.append(quote(value.getAsString()));
            else if (value.getAsJsonPrimitive().isBoolean()) out.append(value.getAsBoolean() ? "true" : "false");
            else out.append(value.getAsJsonPrimitive().getAsString());
            return;
        }
        if (value.isJsonArray()) {
            out.append('[');
            boolean first = true;
            for (JsonElement item : value.getAsJsonArray()) {
                if (!first) out.append(',');
                first = false;
                append(item, out);
            }
            out.append(']');
            return;
        }
        JsonObject obj = value.getAsJsonObject();
        Map<String, JsonElement> sorted = new TreeMap<String, JsonElement>();
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) sorted.put(e.getKey(), e.getValue());
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, JsonElement> e : sorted.entrySet()) {
            if (!first) out.append(',');
            first = false;
            out.append(quote(e.getKey())).append(':');
            append(e.getValue(), out);
        }
        out.append('}');
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u00");
                        sb.append(Character.forDigit((c >> 4) & 0xF, 16));
                        sb.append(Character.forDigit(c & 0xF, 16));
                    } else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }
}
