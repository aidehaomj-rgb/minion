package com.minion.core.tools.knowledge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.minion.core.config.Config;
import com.minion.core.tools.IntranetWebFetchPolicy;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 内网站点与制度库离线检索（路线图 T19 / 第三批 B2）：按白名单限速抓取内网页面 → 快照落盘 → KnowledgeIndex（BM25）增量索引。
 * 默认不注册（knowledge.site.enabled=false）；每一个 URL（含重定向的每一跳、页内发现的链接）都必须命中内网白名单。
 * 站点不可达时 search 照常查旧快照；刷新失败不毁旧索引。refresh 由用户 / Agent 手动触发，不接定时任务。
 */
public final class SiteSearchTool implements Tool {
    /** 护栏（可调小不可调大）：每轮最多 200 页、深度 ≤3、每主机 1 请求/秒、单页 ≤2MB、总量 ≤50MB。 */
    static final int MAX_PAGES = 200, MAX_DEPTH = 3, MAX_REDIRECTS = 5, MAX_PAGE_BYTES = 2 * 1024 * 1024;
    static final long MAX_TOTAL_BYTES = 50L * 1024 * 1024, DEFAULT_HOST_INTERVAL_MS = 1000;
    /** 入索引的正文上限：分词是“每个词一次全串扫描”，页面太大会拖垮整轮。 */
    static final int MAX_INDEX_CHARS = 60000;
    private static final String DESCRIPTION = "内网站点离线检索（默认关闭，需 knowledge.site.enabled 与内网白名单）："
            + "refresh 按白名单限速抓取 urls（缺省用 knowledge.site.urls）指定的页面并建索引（最多 200 页、深度 ≤3、每主机 1 请求/秒、遵守 robots.txt，"
            + "GBK/GB18030/UTF-8 自动识别）；search 用 BM25 检索已抓快照，返回标题、链接与片段（站点不可达时仍可用旧快照）；status 查看索引状态。";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static final java.lang.reflect.Type META_TYPE = new TypeToken<LinkedHashMap<String, Page>>() { }.getType();

    /** 一页的元数据（Gson 字段名即 JSON 键）。 */
    static final class Page {
        String hash, title;
        long time;
    }

    private final Workspace workspace;
    private final Config config;
    private final IntranetWebFetchPolicy policy;
    private final long hostIntervalMs;
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)   // 逐跳校验：自动跟随会绕过白名单
            .build();
    private final Path sessionDir, cacheDir;
    private Map<String, Page> meta;
    private boolean metaLoaded;
    private KnowledgeIndex index;

    public SiteSearchTool(Workspace workspace, Config config, IntranetWebFetchPolicy policy) {
        this(workspace, config, policy, DEFAULT_HOST_INTERVAL_MS);
    }

    SiteSearchTool(Workspace workspace, Config config, IntranetWebFetchPolicy policy, long hostIntervalMs) {
        this.workspace = workspace;
        this.config = config;
        this.policy = policy;
        this.hostIntervalMs = hostIntervalMs;
        sessionDir = java.nio.file.Paths.get(workspace.workDir()).toAbsolutePath().normalize().resolve(".session");
        cacheDir = sessionDir.resolve("site-cache");
    }

    @Override public String name() { return "SiteSearch"; }
    @Override public String description() { return DESCRIPTION; }
    @Override public JsonObject schema() {
        return SchemaGenerator.objectSchema(DESCRIPTION, new String[] {"action", "urls", "query", "limit", "maxPages"}, new String[] {"action"});
    }

    @Override public boolean isReadOnly(JsonObject args) { return readOnlyAction(text(args, "action")); }
    @Override public boolean isDestructive(JsonObject args) { return !readOnlyAction(text(args, "action")); }
    /** refresh 会访问内网服务器并写盘：进确认。search / status 只读本地索引。 */
    @Override public boolean isHighRisk(JsonObject args) { return "refresh".equals(text(args, "action")); }

    public static boolean readOnlyAction(String action) { return "search".equals(action) || "status".equals(action); }

    /** 同一实例内串行：索引与元数据不是线程安全的，刷新期间来的查询等它做完再读。 */
    @Override public synchronized ToolResult execute(JsonObject args) throws Exception {
        String action = text(args, "action");
        try {
            if ("refresh".equals(action)) return refresh(args);
            if ("search".equals(action)) return search(args);
            if ("status".equals(action)) return status(args);
            return ToolResult.error("action 必须是 refresh / search / status");
        } catch (KnowledgeIndex.IndexTooLargeException tooBig) {
            return ToolResult.error("站点索引超出上限: " + tooBig.getMessage());
        }
    }

    // ---------------------------------------------------------------- refresh

    private ToolResult refresh(JsonObject args) throws Exception {
        List<String> seeds = seeds(args);
        if (seeds.isEmpty()) return ToolResult.error("refresh 需要 urls，或在配置里给出 knowledge.site.urls");
        if (policy.isEmpty()) return ToolResult.error("未配置内网白名单（tools.webfetch.intranet.allowlist）；站点检索只抓白名单内的主机");
        int maxPages = Math.max(1, Math.min(ToolArguments.integer(args, "maxPages", MAX_PAGES), MAX_PAGES));
        Files.createDirectories(cacheDir);
        Deque<String[]> queue = new ArrayDeque<String[]>();
        Set<String> visited = new HashSet<String>();
        for (String seed : seeds) {
            String url = normalize(null, seed);
            if (url != null && visited.add(url)) queue.add(new String[] {url, "0"});
        }
        Map<String, Long> lastRequest = new HashMap<String, Long>();
        Map<String, List<String>> robots = new HashMap<String, List<String>>();
        Set<String> done = new HashSet<String>();                      // 已入索引的最终 URL（种子在 visited 里，但还没抓）
        int fetched = 0, added = 0, updated = 0, unchanged = 0, duplicate = 0, blocked = 0, failed = 0;
        long bytes = 0;
        boolean stopped = false;
        while (!queue.isEmpty() && fetched < maxPages) {
            if (Thread.currentThread().isInterrupted()) { stopped = true; break; }
            String[] head = queue.poll();
            String url = head[0];
            int depth = Integer.parseInt(head[1]);
            if (!policy.includes(url)) { blocked++; continue; }         // 种子本身也必须在白名单里
            List<String> rules;
            try { rules = robotsFor(url, lastRequest, robots); }
            catch (InterruptedException cancelled) { stopped = true; break; }
            if (disallowed(rules, pathAndQuery(url))) { blocked++; continue; }
            Fetched page;
            try { awaitTurn(host(url), lastRequest); page = fetch(url); }
            catch (InterruptedException cancelled) { stopped = true; break; }
            catch (IOException unreachable) { failed++; continue; }
            if (page == null) { blocked++; continue; }                   // 非白名单、非网页、超大、重定向过多
            fetched++;
            if (bytes + page.bytes.length > MAX_TOTAL_BYTES) { stopped = true; break; }
            bytes += page.bytes.length;
            try {
                if (!done.add(page.url)) { duplicate++; continue; }   // 重定向到了已经抓过的页面
                String html = HtmlText.decode(page.contentType, page.bytes), title = HtmlText.title(html), body = HtmlText.text(html);
                if (body.isEmpty()) { blocked++; continue; }
                if (body.length() > MAX_INDEX_CHARS) body = body.substring(0, MAX_INDEX_CHARS) + "\n[页面过长，已截断]";
                byte[] content = (title.isEmpty() ? "" : title + "\n").concat(body).getBytes(StandardCharsets.UTF_8);
                String hash = sha256(page.url);
                Path snapshot = cacheDir.resolve(hash + ".txt");
                boolean known = Files.isRegularFile(snapshot);
                if (known && java.util.Arrays.equals(content, Files.readAllBytes(snapshot))) unchanged++;
                else { atomic(snapshot, content); if (known) updated++; else added++; }
                Page entry = new Page();
                entry.hash = hash; entry.title = title.isEmpty() ? page.url : title; entry.time = System.currentTimeMillis();
                meta().put(page.url, entry);
                if (depth < MAX_DEPTH)
                    for (String link : HtmlText.links(html)) {
                        String next = normalize(page.url, link);
                        if (next != null && policy.includes(next) && !done.contains(next) && visited.add(next)) queue.add(new String[] {next, String.valueOf(depth + 1)});
                    }
            } catch (java.nio.channels.ClosedByInterruptException cancelled) { stopped = true; break; }   // 中断恰好落在这一页的落盘上
        }
        // 落盘前先清掉中断标志（NIO 在中断状态下读写会直接失败），写完再恢复，调用方仍能看到“已中断”
        boolean wasInterrupted = Thread.interrupted();
        try { saveMeta(); syncIndex(); }
        finally { if (wasInterrupted) Thread.currentThread().interrupt(); }
        StringBuilder out = new StringBuilder("站点检索刷新完成：抓取 ").append(fetched).append(" 页（新增 ").append(added).append("、更新 ").append(updated)
                .append("、未变 ").append(unchanged).append("、重复 ").append(duplicate).append("），跳过 ").append(blocked).append("（非白名单 / robots / 非网页），失败 ").append(failed)
                .append("；索引共 ").append(index().docCount()).append(" 页。");
        if (stopped) out.append(" 中途停止（已中断或达到总量上限），已抓到的页面已入索引。");
        return ToolResult.success(out.toString());
    }

    // ---------------------------------------------------------------- search / status

    private ToolResult search(JsonObject args) throws Exception {
        String query = text(args, "query");
        if (query.trim().isEmpty()) return ToolResult.error("search 需要 query");
        int limit = Math.max(1, Math.min(ToolArguments.integer(args, "limit", 8), 20));
        KnowledgeIndex index = index();
        if (index.docCount() == 0) return ToolResult.success("站点索引为空：请先调用 refresh 抓取（种子：" + seeds(args) + "）");
        Map<String, String> urls = new HashMap<String, String>();
        for (Map.Entry<String, Page> e : meta().entrySet()) urls.put(e.getValue().hash, e.getKey());
        Set<String> terms = KnowledgeTool.terms(query);
        String whole = query.trim().toLowerCase(Locale.ROOT);
        List<Hit> hits = new ArrayList<Hit>();
        for (KnowledgeIndex.Hit h : index.rank(terms)) {
            String hash = h.path.getFileName().toString();
            String url = urls.get(hash.substring(0, hash.length() - 4));
            if (url == null) continue;
            String content = new String(Files.readAllBytes(h.path), StandardCharsets.UTF_8), lower = content.toLowerCase(Locale.ROOT);
            double score = h.score;
            int first = -1;
            for (String term : terms) { int at = lower.indexOf(term); if (at >= 0 && (first < 0 || at < first)) first = at; }
            if (lower.contains(whole)) { score += 20; first = lower.indexOf(whole); }   // 整串命中加权，与 KnowledgeTool 一致
            hits.add(new Hit(firstLine(content), url, score, snippet(content, first)));
        }
        Collections.sort(hits, new Comparator<Hit>() {
            @Override public int compare(Hit a, Hit b) { return Double.compare(b.score, a.score); }
        });
        if (hits.isEmpty()) return ToolResult.success("站点索引里没有匹配“" + query + "”的页面（索引 " + index.docCount() + " 页）；可换关键词，或先 refresh。");
        StringBuilder out = new StringBuilder();
        int shown = Math.min(limit, hits.size());
        for (int i = 0; i < shown; i++) {
            Hit h = hits.get(i);
            if (i > 0) out.append("\n\n");
            out.append('[').append(h.title).append("] score=").append(String.format(Locale.ROOT, "%.2f", h.score)).append('\n')
                    .append(h.url).append('\n').append(h.snippet);
        }
        return ToolResult.success(out.append("\n\n（共 ").append(hits.size()).append(" 页命中，显示前 ").append(shown).append(" 页）").toString());
    }

    private ToolResult status(JsonObject args) throws Exception {
        Map<String, Page> meta = meta();
        long bytes = 0, latest = 0;
        try (java.util.stream.Stream<Path> files = Files.list(cacheDir)) {
            bytes = files.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
        }
        for (Page page : meta.values()) latest = Math.max(latest, page.time);
        return ToolResult.success("站点索引：" + index().docCount() + " 页已入索引，" + meta.size() + " 个页面有记录，快照 " + (bytes / 1024) + " KB；上次刷新："
                + (latest == 0 ? "尚未刷新" : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(latest)))
                + "；种子：" + seeds(args) + "。");
    }

    // ---------------------------------------------------------------- 抓取

    /** 种子 URL：参数 urls（逗号或空白分隔）优先，其次配置 knowledge.site.urls。只留合法的 http/https。 */
    private List<String> seeds(JsonObject args) {
        String raw = text(args, "urls");
        if (raw.trim().isEmpty() && config != null) raw = config.knowledgeSiteUrls();
        List<String> out = new ArrayList<String>();
        for (String part : raw.split("[,，\\s]+")) { String url = normalize(null, part); if (url != null) out.add(url); }
        return out;
    }

    /** 每个主机只取一次 robots.txt（同样限速、同样要过白名单）；取不到视为不限制。 */
    private List<String> robotsFor(String url, Map<String, Long> lastRequest, Map<String, List<String>> cache) throws IOException, InterruptedException {
        URL page = new URL(url);
        String host = page.getHost().toLowerCase(Locale.ROOT);
        List<String> known = cache.get(host);
        if (known != null) return known;
        List<String> rules = Collections.<String>emptyList();
        String robotsUrl = normalize(null, page.getProtocol().toLowerCase(Locale.ROOT) + "://" + page.getAuthority().toLowerCase(Locale.ROOT) + "/robots.txt");
        if (policy.includes(robotsUrl)) {
            awaitTurn(host, lastRequest);
            try {
                Fetched fetched = fetch(robotsUrl);
                if (fetched != null) rules = robotsRules(HtmlText.decode(fetched.contentType, fetched.bytes));
            } catch (IOException unreachable) { /* 取不到或读不懂 robots.txt：视为不限制 */ }
        }
        cache.put(host, rules);
        return rules;
    }

    /** robots.txt 里适用 UA（* 与 minion）的 Disallow 前缀。一组以 User-agent 行开始：新的一组要先丢掉上一组的适用状态。 */
    static List<String> robotsRules(String text) {
        List<String> rules = new ArrayList<String>();
        boolean applies = false, previousWasAgent = false;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            int comment = line.indexOf('#');
            if (comment >= 0) line = line.substring(0, comment).trim();
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String field = line.substring(0, colon).trim().toLowerCase(Locale.ROOT), value = line.substring(colon + 1).trim();
            if ("user-agent".equals(field)) {
                if (!previousWasAgent) applies = false;        // 连续的 User-agent 行属于同一组
                applies |= value.equals("*") || value.toLowerCase(Locale.ROOT).contains("minion");
                previousWasAgent = true;
            } else {
                previousWasAgent = false;
                if (applies && "disallow".equals(field) && !value.isEmpty()) rules.add(value);
            }
        }
        return rules;
    }

    static boolean disallowed(List<String> rules, String pathAndQuery) {
        for (String rule : rules) if (pathAndQuery.startsWith(rule)) return true;
        return false;
    }

    /** 每主机两次请求之间至少间隔 hostIntervalMs。 */
    private void awaitTurn(String host, Map<String, Long> lastRequest) throws InterruptedException {
        for (Long last = lastRequest.get(host); last != null; ) {
            long wait = last + hostIntervalMs - System.currentTimeMillis();
            if (wait <= 0) break;
            Thread.sleep(wait);
            last = lastRequest.get(host);
        }
        lastRequest.put(host, System.currentTimeMillis());
    }

    /** 抓一个 URL：手动跟随重定向（≤5 跳），每一跳都必须在白名单里。其余情况（非 200、非网页、超过 2MB）返回 null。 */
    private Fetched fetch(String url) throws IOException {
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            Response response = http.newCall(new Request.Builder().url(current).header("User-Agent", config.toolsWebfetchUserAgent()).build()).execute();
            try {
                if (response.code() >= 300 && response.code() <= 399) {
                    String location = response.header("Location");
                    String next = location == null ? null : normalize(current, location);
                    if (next == null || !policy.includes(next)) return null;   // 越出白名单的一跳：整页放弃
                    current = next;
                    continue;
                }
                String type = response.header("Content-Type", "").toLowerCase(Locale.ROOT);
                if (response.code() != 200 || !(type.contains("text/html") || type.contains("text/plain") || type.contains("xhtml"))) return null;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                okio.BufferedSource source = response.body().source();
                byte[] chunk = new byte[8192]; int n;
                while (out.size() <= MAX_PAGE_BYTES && (n = source.read(chunk)) >= 0) out.write(chunk, 0, n);
                return out.size() > MAX_PAGE_BYTES ? null : new Fetched(current, response.header("Content-Type", ""), out.toByteArray());
            } finally {
                response.close();
            }
        }
        return null;
    }

    /** URL 规范化：只认 http/https；host 小写、去掉默认端口；去 fragment；空路径补斜杠。不合法返回 null。 */
    static String normalize(String base, String spec) {
        try {
            URL u = new URL(base == null ? null : new URL(base), spec.trim());
            String protocol = u.getProtocol().toLowerCase(Locale.ROOT);
            if ((!"http".equals(protocol) && !"https".equals(protocol)) || u.getHost().isEmpty()) return null;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            if (host.indexOf(':') >= 0) host = '[' + host + ']';       // IPv6 字面量
            int port = u.getPort();
            boolean defaultPort = port == -1 || port == ("http".equals(protocol) ? 80 : 443);
            String file = pathAndQuery(u);
            return protocol + "://" + host + (defaultPort ? "" : ":" + port) + (file.isEmpty() ? "/" : file);
        } catch (MalformedURLException invalid) { return null; }
    }

    private static String pathAndQuery(URL u) {
        String file = u.getFile();
        int hash = file.indexOf('#');
        return hash < 0 ? file : file.substring(0, hash);
    }

    private static String host(String url) throws MalformedURLException { return new URL(url).getHost().toLowerCase(Locale.ROOT); }

    private static String pathAndQuery(String url) throws MalformedURLException { return pathAndQuery(new URL(url)); }

    // ---------------------------------------------------------------- 存储

    private synchronized Map<String, Page> meta() throws IOException {
        if (!metaLoaded) {
            metaLoaded = true;
            meta = new LinkedHashMap<String, Page>();
            Path file = sessionDir.resolve("site-meta.json");
            if (Files.isRegularFile(file)) {
                try {
                    Map<String, Page> loaded = GSON.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), META_TYPE);
                    if (loaded != null) meta = loaded;
                } catch (RuntimeException corrupt) {          // 元数据损坏：留一份 .bak，下一次刷新重建
                    Files.move(file, file.resolveSibling("site-meta.json.bak"), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return meta;
    }

    private void saveMeta() throws IOException {
        atomic(sessionDir.resolve("site-meta.json"), GSON.toJson(meta()).getBytes(StandardCharsets.UTF_8));
    }

    private synchronized KnowledgeIndex index() throws IOException {
        if (index == null) index = KnowledgeIndex.load(sessionDir.resolve("site-index.json"));
        return index;
    }

    /** 只把“有记录且快照还在”的页面交给索引对账：这一轮没抓到的页面保留旧快照，刷新失败不毁旧索引。 */
    private void syncIndex() throws IOException, KnowledgeIndex.IndexTooLargeException {
        List<Path> files = new ArrayList<Path>();
        for (Page page : meta().values()) {
            Path snapshot = cacheDir.resolve(page.hash + ".txt");
            if (Files.isRegularFile(snapshot)) files.add(snapshot);
        }
        index().sync(files);
    }

    private static void atomic(Path target, byte[] content) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(temp, content);
        try { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (IOException noAtomic) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
    }

    static String sha256(String text) {
        try {
            StringBuilder out = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))) out.append(String.format("%02x", b & 255));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String snippet(String s, int at) {
        if (at < 0) at = 0;
        int from = Math.max(0, at - 120), to = Math.min(s.length(), at + 380);
        return (from > 0 ? "…" : "") + s.substring(from, to).replace('\r', ' ').replace('\n', ' ') + (to < s.length() ? "…" : "");
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static final class Fetched {
        final String url, contentType;
        final byte[] bytes;
        Fetched(String url, String contentType, byte[] bytes) { this.url = url; this.contentType = contentType; this.bytes = bytes; }
    }

    private static final class Hit {
        final String title, url, snippet;
        final double score;
        Hit(String title, String url, double score, String snippet) { this.title = title; this.url = url; this.score = score; this.snippet = snippet; }
    }
}
