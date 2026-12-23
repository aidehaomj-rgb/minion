package com.minion.core.tools.mcp.trust;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.mcp.McpServer;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 部署侧 MCP 只读/并行信任目录。缺文件、读失败、JSON 非法、版本不支持一律回退空目录（全保守）。
 * 只匹配非敏感连接标识（server / 规范化 URL 去 query / profile / 非敏感连接哈希），永不读取或保存 token 值。
 * 生产建议显式钉 connectionHash；只按 server 名登记在同名换二进制且 inputSchema 不变时也会授予只读。
 */
public final class McpTrustCatalog {

    public static final long MAX_FILE_BYTES = 2L * 1024L * 1024L;
    private static final int MAX_ENTRIES = 5000;

    public static final class Query {
        public String serverName = "";
        public String url = "";
        public String transport = "";
        public String command = "";
        public String profile = "";
        public String toolName = "";
        public String toolVersion = "";
        public JsonObject schema;
        /** mcp.trustedConcurrencyServers 原值；非空时仅收窄 parallelSafe，不影响 readOnly */
        public String trustedServersRaw = "";
    }

    private static final class Entry {
        String server = "", url = "", connectionHash = "", profile = "";
        String tool = "", toolPrefix = "", toolVersion = "", schemaSha256 = "";
        boolean readOnly, parallelSafe;
        long expiresAtMillis = Long.MAX_VALUE;
        int order;

        boolean identityMatches(Query q, String normUrl, String connHash) {
            if (!server.isEmpty() && !server.equals(q.serverName)) return false;
            if (!url.isEmpty() && (normUrl.isEmpty() || !url.equals(normUrl))) return false;
            if (!connectionHash.isEmpty() && !connectionHash.equals(connHash)) return false;
            if (!profile.isEmpty() && (q.profile == null || !profile.equals(q.profile))) return false;
            return true;
        }

        boolean passVersionAndSchema(Query q, String schemaHash, long now) {
            if (now >= expiresAtMillis) return false;
            if (!toolVersion.isEmpty() && (q.toolVersion == null || !toolVersion.equals(q.toolVersion))) return false;
            return schemaSha256.equals(schemaHash);
        }
    }

    private static final class Cached {
        final McpTrustDecision decision;
        final long validUntilMillis;
        Cached(McpTrustDecision decision, long validUntilMillis) {
            this.decision = decision; this.validUntilMillis = validUntilMillis;
        }
    }

    private final List<Entry> entries;
    private final String loadError;
    private final int skippedEntries;
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<String, Cached>();

    private McpTrustCatalog(List<Entry> entries, String loadError, int skippedEntries) {
        this.entries = entries;
        this.loadError = loadError == null ? "" : loadError;
        this.skippedEntries = skippedEntries;
    }

    public static McpTrustCatalog empty(String reason) {
        return new McpTrustCatalog(new ArrayList<Entry>(), reason, 0);
    }

    public String loadError() { return loadError; }
    public int size() { return entries.size(); }
    public int skippedEntries() { return skippedEntries; }

    public static McpTrustCatalog load(Path file, long nowMillis) {
        if (file == null || !Files.isRegularFile(file)) return empty("信任文件不存在");
        try {
            if (Files.size(file) > MAX_FILE_BYTES) return empty("信任文件超过 2MiB 上限");
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            return parse(text);
        } catch (IOException | RuntimeException bad) {
            return empty("信任文件读取或解析失败，已回退空目录");
        }
    }

    public static McpTrustCatalog parse(String text) {
        List<Entry> out = new ArrayList<Entry>();
        try {
            JsonElement rootEl = JsonParser.parseString(text == null ? "" : text);
            if (!rootEl.isJsonObject()) return empty("信任文件根节点不是 JSON 对象");
            JsonObject root = rootEl.getAsJsonObject();
            if (root.has("version")) {
                JsonElement v = root.get("version");
                if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()
                        || v.getAsInt() != 1) return empty("信任文件 version 不支持（仅支持 1）");
            }
            if (!root.has("entries") || !root.get("entries").isJsonArray()) return empty("信任文件缺少 entries 数组");
            JsonArray arr = root.getAsJsonArray("entries");
            if (arr.size() > MAX_ENTRIES) return empty("信任条目超过上限 " + MAX_ENTRIES);
            int skipped = 0, order = 0;
            for (JsonElement el : arr) {
                Entry e = parseEntry(el, order++);
                if (e == null) { skipped++; continue; }
                out.add(e);
            }
            return new McpTrustCatalog(out, "", skipped);
        } catch (RuntimeException bad) {
            return empty("信任文件 JSON 非法，已回退空目录");
        }
    }

    public McpTrustDecision decide(Query q) {
        return decide(q, System.currentTimeMillis());
    }

    public McpTrustDecision decide(Query q, long nowMillis) {
        if (q == null || q.toolName == null || q.toolName.isEmpty()) return deny("缺少工具名", "");
        String schemaHash = McpSchemaFingerprint.of(q.schema);
        String normUrl = normalizeUrl(q.url);
        String connHash = connectionIdentityHash(q.transport, q.url, q.command, q.profile);
        String server = q.serverName == null ? "" : q.serverName;
        String version = q.toolVersion == null ? "" : q.toolVersion;
        String whitelist = q.trustedServersRaw == null ? "" : q.trustedServersRaw.trim();
        String key = server + '|' + normUrl + '|' + connHash + '|' + (q.profile == null ? "" : q.profile)
                + '|' + q.toolName + '|' + version + '|' + schemaHash + '|' + whitelist;
        Cached hit = cache.get(key);
        if (hit != null && nowMillis < hit.validUntilMillis) return hit.decision;

        List<Entry> exact = new ArrayList<Entry>(), prefix = new ArrayList<Entry>();
        for (Entry e : entries) {
            if (!e.identityMatches(q, normUrl, connHash)) continue;
            if (!e.tool.isEmpty()) {
                if (e.tool.equals(q.toolName)) exact.add(e);
            } else if (q.toolName.startsWith(e.toolPrefix)) prefix.add(e);
        }
        List<Entry> pool = !exact.isEmpty() ? exact : prefix;
        if (prefix.size() > 1 && exact.isEmpty()) {
            pool = new ArrayList<Entry>(prefix);
            java.util.Collections.sort(pool, new Comparator<Entry>() {
                @Override public int compare(Entry a, Entry b) {
                    int c = Integer.compare(b.toolPrefix.length(), a.toolPrefix.length());
                    return c != 0 ? c : Integer.compare(a.order, b.order);
                }
            });
        }

        McpTrustDecision result = null;
        long validUntil = Long.MAX_VALUE;
        if (pool.isEmpty()) {
            result = deny("未登记该连接身份与工具", schemaHash);
        } else {
            boolean sawMatchingMeta = false;
            for (Entry e : pool) {
                if (nowMillis >= e.expiresAtMillis || !e.toolVersion.isEmpty()
                        && (q.toolVersion == null || !e.toolVersion.equals(q.toolVersion))) continue;
                sawMatchingMeta = true;
                if (!e.schemaSha256.equals(schemaHash)) continue;
                boolean parallel = e.parallelSafe && whitelistAllows(whitelist, server);
                result = new McpTrustDecision(e.readOnly, parallel,
                        "命中信任目录（readOnly=" + e.readOnly + ", parallelSafe=" + parallel + "；审批策略独立生效）", schemaHash);
                validUntil = e.expiresAtMillis;
                break;
            }
            if (result == null) {
                result = deny(sawMatchingMeta ? "schema 指纹与登记不一致（已拒绝授予）" : "工具版本不符或登记已过期", schemaHash);
            }
        }
        if (cache.size() > 2048) cache.clear();
        cache.put(key, new Cached(result, validUntil));
        return result;
    }

    private static McpTrustDecision deny(String reason, String hash) {
        return new McpTrustDecision(false, false, reason, hash);
    }

    private static boolean whitelistAllows(String raw, String server) {
        if (raw == null || raw.trim().isEmpty()) return true;
        for (String part : raw.split("[,，;\\s]+")) if (part.equals(server)) return true;
        return false;
    }

    private static Entry parseEntry(JsonElement el, int order) {
        if (el == null || !el.isJsonObject()) return null;
        JsonObject o = el.getAsJsonObject();
        for (String key : o.keySet()) {
            String k = key.toLowerCase(Locale.ROOT);
            if (k.contains("token") || k.contains("secret") || k.contains("password") || k.equals("authorization")
                    || k.equals("headers") || k.equals("env")) return null;   // 含凭据字段的条目整条作废
        }
        Entry e = new Entry();
        e.order = order;
        e.server = string(o, "server");
        e.url = normalizeUrl(string(o, "url"));
        e.connectionHash = string(o, "connectionHash").toLowerCase(Locale.ROOT);
        e.profile = string(o, "profile");
        e.tool = string(o, "tool");
        e.toolPrefix = string(o, "toolPrefix");
        e.toolVersion = string(o, "toolVersion");
        String hash = string(o, "schemaSha256").toLowerCase(Locale.ROOT);
        if (!hash.matches("[0-9a-f]{64}")) return null;
        e.schemaSha256 = hash;
        if (e.server.isEmpty() && e.url.isEmpty()) return null;
        if (e.tool.isEmpty() && e.toolPrefix.isEmpty()) return null;
        if (e.tool.length() > 128 || e.toolPrefix.length() > 80 || e.server.length() > 128) return null;
        if (!e.connectionHash.isEmpty() && !e.connectionHash.matches("[0-9a-f]{64}")) return null;
        e.readOnly = bool(o, "readOnly");
        e.parallelSafe = bool(o, "parallelSafe");
        if (o.has("expiresAt") && !o.get("expiresAt").isJsonNull()) {
            JsonElement exp = o.get("expiresAt");
            try {
                if (exp.isJsonPrimitive() && exp.getAsJsonPrimitive().isNumber()) {
                    e.expiresAtMillis = exp.getAsLong();
                } else {
                    e.expiresAtMillis = Instant.parse(exp.getAsString()).toEpochMilli();
                }
            } catch (RuntimeException badDate) { return null; }
        }
        return e;
    }

    private static boolean bool(JsonObject o, String key) {
        return o.has(key) && o.get(key) != null && o.get(key).isJsonPrimitive()
                && o.get(key).getAsJsonPrimitive().isBoolean() && o.get(key).getAsBoolean();
    }

    private static String string(JsonObject o, String key) {
        if (!o.has(key) || o.get(key) == null || !o.get(key).isJsonPrimitive()) return "";
        try { return o.get(key).getAsString().trim(); } catch (RuntimeException bad) { return ""; }
    }

    /** 规范化 URL：scheme/host 小写、去默认端口、去末尾斜杠、去掉 query 与 fragment（防 query 里 token 落盘/入哈希）。 */
    public static String normalizeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        try {
            URI u = new URI(s);
            if (u.getScheme() != null && u.getHost() != null) {
                String scheme = u.getScheme().toLowerCase(Locale.ROOT);
                String host = u.getHost().toLowerCase(Locale.ROOT);
                int port = u.getPort();
                if (("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443)) port = -1;
                String path = u.getPath() == null ? "" : u.getPath();
                while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
                StringBuilder sb = new StringBuilder();
                sb.append(scheme).append("://").append(host);
                if (port >= 0) sb.append(':').append(port);
                sb.append(path);
                return sb.toString();
            }
        } catch (Exception ignored) { }
        int cut = s.length();
        int q = s.indexOf('?'), f = s.indexOf('#');
        if (q >= 0) cut = Math.min(cut, q);
        if (f >= 0) cut = Math.min(cut, f);
        return s.substring(0, cut);
    }

    public static String connectionIdentityHash(McpServer s) {
        if (s == null) return connectionIdentityHash("", "", "", "");
        return connectionIdentityHash(s.transport, s.url, s.command, s.profile);
    }

    /** 非敏感连接身份哈希：只含 transport、规范化 URL（或 stdio command）与 profile，绝不含 args/env/headers。 */
    public static String connectionIdentityHash(String transport, String url, String command, String profile) {
        String t = McpServer.normalizedTransport(transport);
        String target = url != null && !url.trim().isEmpty() ? normalizeUrl(url) : (command == null ? "" : command.trim());
        String canonical = t + "\n" + target + "\n" + (profile == null ? "" : profile.trim());
        return McpSchemaFingerprint.sha256Hex(canonical);
    }

    public static Query queryOf(McpServer server, String serverName, String toolName, String toolVersion, JsonObject schema) {
        Query q = new Query();
        q.serverName = serverName == null ? "" : serverName;
        if (server != null) {
            q.url = server.url == null ? "" : server.url;
            q.transport = server.transport == null ? "" : server.transport;
            q.command = server.command == null ? "" : server.command;
            q.profile = server.profile == null ? "" : server.profile;
            if (q.serverName.isEmpty()) q.serverName = server.name == null ? "" : server.name;
        }
        q.toolName = toolName == null ? "" : toolName;
        q.toolVersion = toolVersion == null ? "" : toolVersion;
        q.schema = schema;
        return q;
    }

    /** 供测试核对确定性排序逻辑使用的只读辅助。 */
    public static Set<String> parseWhitelist(String raw) {
        Set<String> out = new HashSet<String>();
        if (raw == null || raw.trim().isEmpty()) return out;
        out.addAll(Arrays.asList(raw.trim().split("[,，;\\s]+")));
        out.remove("");
        return out;
    }
}
