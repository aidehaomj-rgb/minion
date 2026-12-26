package com.minion.core.tools.knowledge;

import com.minion.core.tools.ToolArguments;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.TextFiles;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.data.DocumentTool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** 项目知识库 + 可选的跨项目只读 Markdown 知识库。 */
public class KnowledgeTool implements Tool {
    private static final int MAX_NOTE_CHARS = 200_000;
    /** 引用缓存（.session/citations）只留最近这么多个，防磁盘无限膨胀 */
    private static final int MAX_CITATIONS = 200;
    /** 在途的引用：某次检索从写第一个记录文件之前、到把结果交出去之前，它这一批的 citationId 都在这里，清理不动它们 */
    private static final Set<String> CITATIONS_IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Pattern CITATION_ID = Pattern.compile("[A-Za-z0-9-]+");
    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    private static final String HEX = "0123456789abcdef";
    /** 引用 JSON 不转义 HTML 字符，中文直接写出 */
    private static final Gson CITATION_GSON = new GsonBuilder().disableHtmlEscaping().create();
    private final Workspace workspace;
    private final Config config;
    public KnowledgeTool(Workspace workspace) { this(workspace, null); }
    public KnowledgeTool(Workspace workspace, Config config) { this.workspace=workspace; this.config=config; }
    @Override public String name(){return "Knowledge";}
    @Override public String description(){return "search默认BM25索引检索，异常回退扫描，传withCitation=true返回带citationId/hash/scopeId的JSON引用；import/sync导入工作区文件/目录（含OFD/PDF/可读GD）；connect/disconnect外部Markdown供所有项目只读共用；read用shared/相对路径读共享条目，传citationId核验来源未变与归属，过期报staleCitation；增删只修改项目知识库";}
    @Override public JsonObject schema(){return SchemaGenerator.objectSchema("本地知识库工具",
            new String[]{"action","title","content","source","query","name","limit","path","recursive"},new String[]{"action"});}
    @Override public boolean isHighRisk(JsonObject args){String action=text(args,"action");return "delete".equalsIgnoreCase(action)||"connect".equalsIgnoreCase(action);}
    @Override public ToolResult execute(JsonObject args)throws Exception{
        String action=text(args,"action").toLowerCase(Locale.ROOT); Path root=root();
        if(!java.util.Arrays.asList("read","search","list").contains(action)) Files.createDirectories(root);
        if("connect".equals(action))return connect(text(args,"path"));
        if("disconnect".equals(action))return disconnect();
        if("add".equals(action))return add(root,args);
        if("import".equals(action)||"sync".equals(action))return importPath(root,args);
        if("list".equals(action))return list(root);
        if("search".equals(action))return search(root,text(args,"query"),integer(args,"limit",10),ToolArguments.bool(args,"withCitation",false));
        if("read".equals(action))return read(root,text(args,"name"),ToolArguments.text(args,"citationId",""));
        if("delete".equals(action))return delete(root,text(args,"name"));
        return ToolResult.error("未知 action: "+action+"（支持 connect/disconnect/add/import/sync/search/list/read/delete）");
    }
    private ToolResult connect(String raw){
        if(config==null)return ToolResult.error("当前会话没有共享知识库配置能力");
        if(raw==null||raw.trim().isEmpty())return ToolResult.error("connect 需要 path（已存在的绝对目录）");
        try{
            Path target=Paths.get(raw.trim());
            if(!target.isAbsolute())return ToolResult.error("共享知识库必须使用绝对路径: "+raw);
            target=target.toRealPath();
            if(!Files.isDirectory(target))return ToolResult.error("共享知识库不是目录: "+target);
            config.set("knowledge.shared.dir",target.toString());
            return ToolResult.success("已连接跨项目共享知识库（只读）: "+target+"；所有项目下次查询即生效");
        }catch(Exception e){return ToolResult.error("无法连接共享知识库: "+raw+"（"+e.getMessage()+"）");}
    }
    private ToolResult disconnect(){
        if(config==null)return ToolResult.error("当前会话没有共享知识库配置能力");
        config.set("knowledge.shared.dir","");
        return ToolResult.success("已取消共享知识库连接；各项目原有知识库不受影响");
    }
    private ToolResult add(Path root,JsonObject args)throws Exception{
        String title=text(args,"title").trim(),content=text(args,"content"),source=text(args,"source").trim();
        if(title.isEmpty()||content.trim().isEmpty())return ToolResult.error("add 需要 title 和 content");
        if(content.length()>MAX_NOTE_CHARS)return ToolResult.error("单条知识超过 "+MAX_NOTE_CHARS+" 字符，请分段保存");
        String base=safeName(title), stamp=new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        Path file=root.resolve(base+"-"+stamp+".md"); int n=1;
        while(Files.exists(file))file=root.resolve(base+"-"+stamp+"-"+(n++)+".md");
        String body="# "+title+"\n\n"+(source.isEmpty()?"":"来源: "+source+"\n\n")+content.trim()+"\n";
        Files.write(file,body.getBytes(StandardCharsets.UTF_8));
        return ToolResult.success("已加入知识库: "+root.relativize(file));
    }
    private ToolResult list(Path root)throws Exception{
        List<Path> local=files(root), shared=sharedFiles();
        if(local.isEmpty()&&shared.isEmpty())return ToolResult.success("知识库为空"+sharedNotice());
        StringBuilder out=new StringBuilder("知识条目（项目 ").append(local.size()).append("，共享 ").append(shared.size()).append("）：");
        int shown=0;
        for(Path p:local){if(shown++>=200)break;out.append('\n').append("- ").append(p.getFileName()).append(" (").append(Files.size(p)).append(" bytes)");}
        Path sharedRoot=sharedRoot();
        for(Path p:shared){if(shown++>=200)break;out.append('\n').append("- shared/").append(sharedRoot.relativize(p).toString().replace('\\','/'))
                .append(" (").append(Files.size(p)).append(" bytes)");}
        if(local.size()+shared.size()>200)out.append("\n仅显示前 200 条，请用 search 缩小范围。");
        out.append(sharedNotice());
        return ToolResult.success(out.toString());
    }
    private ToolResult read(Path root,String name,String citationId)throws Exception{
        if(!citationId.isEmpty())return readCited(root,citationId);
        if(name!=null&&name.startsWith("shared/")){
            Path shared=sharedRoot();
            if(shared==null||!Files.isDirectory(shared))return ToolResult.error("共享知识库目录不可用: "+(shared==null?"未配置":shared));
            Path p=shared.resolve(name.substring("shared/".length())).normalize();
            if(!p.startsWith(shared)||!PathsGuard.inside(shared.toString(),p)||!Files.isRegularFile(p)||!p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                return ToolResult.error("共享知识条目不存在或路径越界: "+name);
            return ToolResult.success(TextFiles.decode(Files.readAllBytes(p)).text);
        }
        Path p=safeResolve(root,name); if(p==null||!Files.isRegularFile(p))return ToolResult.error("知识条目不存在: "+name);
        return ToolResult.success(TextFiles.decode(Files.readAllBytes(p)).text);
    }
    private ToolResult delete(Path root,String name)throws Exception{
        Path p=safeResolve(root,name); if(p==null||!Files.isRegularFile(p))return ToolResult.error("知识条目不存在: "+name);
        Files.delete(p); return ToolResult.success("已删除知识条目: "+name);
    }
    private ToolResult search(Path root, String query, int limit, boolean withCitation) throws Exception {
        if (query == null || query.trim().isEmpty()) return ToolResult.error("search 需要 query");
        limit = Math.max(1, Math.min(limit, 30));
        Path sharedRoot = sharedRoot();
        List<Hit> hits = null;
        boolean indexed = false;
        if (config == null || config.knowledgeSearchIndexEnabled()) {
            try {
                hits = indexedHits(root, query, withCitation);
                indexed = true;
            } catch (Exception e) {
                com.minion.core.diagnostics.DiagnosticLog.warn("knowledge", "BM25 索引检索失败，回退全量扫描: " + e.getMessage());
            }
        }
        if (hits == null) hits = scanHits(root, query, withCitation);
        Collections.sort(hits, BY_SCORE_DESC);
        return withCitation
                ? citationsJson(root, hits, limit, query, sharedRoot)
                : plainText(hits, limit, indexed, sharedRoot);
    }

    private static final Comparator<Hit> BY_SCORE_DESC = new Comparator<Hit>() {
        @Override public int compare(Hit a, Hit b) { return Double.compare(b.score, a.score); }
    };

    /** 索引化检索的命中收集。索引文件只写工作区 .session/，共享目录只读；
     *  任何异常由 search 捕获后回退全量扫描。 */
    private List<Hit> indexedHits(Path root, String query, boolean withHashes) throws Exception {
        Path indexFile = Paths.get(workspace.workDir()).toAbsolutePath().normalize().resolve(".session").resolve("kb-index.json");
        if (cachedIndex == null || !indexFile.equals(cachedIndexFile)) {
            cachedIndex = KnowledgeIndex.load(indexFile);
            cachedIndexFile = indexFile;
        }
        List<Path> all = files(root);
        all.addAll(sharedFiles());
        cachedIndex.sync(all);
        Set<String> queryTerms = terms(query);
        String lowerQuery = query.toLowerCase(Locale.ROOT);
        List<Hit> hits = new ArrayList<Hit>();
        for (KnowledgeIndex.Hit h : cachedIndex.rank(queryTerms))
            hits.add(hit(h.path, h.score, TextFiles.decode(Files.readAllBytes(h.path)).text, queryTerms, lowerQuery, withHashes));
        return hits;
    }

    /** 全量扫描的打分，旧语义逐条保留：每个命中的词按长度记 3 分或 1 分，整串命中再加 20 分；
     *  一个词都不含、也不含整串的文件不进结果。 */
    private List<Hit> scanHits(Path root, String query, boolean withHashes) throws Exception {
        Set<String> queryTerms = terms(query);
        String lowerQuery = query.toLowerCase(Locale.ROOT);
        List<Hit> hits = new ArrayList<Hit>();
        List<Path> all = files(root);
        all.addAll(sharedFiles());
        for (Path p : all) {
            String content = TextFiles.decode(Files.readAllBytes(p)).text, lower = content.toLowerCase(Locale.ROOT);
            int score = 0;
            for (String term : queryTerms) if (lower.indexOf(term) >= 0) score += term.length() >= 2 ? 3 : 1;
            if (score > 0 || lower.contains(lowerQuery))
                hits.add(hit(p, score, content, queryTerms, lowerQuery, withHashes));
        }
        return hits;
    }

    /** 两条检索路径共用：读完正文后定位首个命中词，整串命中加 20 分，取摘录和来源。
     *  withHashes 时再对全文取哈希给引用的 contentHash 用；默认检索不做这笔计算。 */
    private static Hit hit(Path path, double base, String content, Set<String> queryTerms,
                           String lowerQuery, boolean withHashes) {
        String lower = content.toLowerCase(Locale.ROOT);
        int first = -1;
        double score = base;
        for (String term : queryTerms) {
            int at = lower.indexOf(term);
            if (at >= 0 && (first < 0 || at < first)) first = at;
        }
        if (lower.contains(lowerQuery)) {
            score += 20;
            first = lower.indexOf(lowerQuery);
        }
        String snippet = snippet(content, first);
        return new Hit(path, score, snippet, sourceOf(content), withHashes ? sha256(content) : null);
    }

    /** 普通检索的文本输出，与各自路径的原输出逐字一致：索引路径的分数两位小数，全量扫描是整数。 */
    private ToolResult plainText(List<Hit> hits, int limit, boolean indexed, Path sharedRoot) {
        if (hits.isEmpty()) return ToolResult.success("未找到相关知识" + sharedNotice());
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(limit, hits.size()); i++) {
            Hit h = hits.get(i);
            if (out.length() > 0) out.append("\n\n");
            out.append("[").append(name(h.path, sharedRoot)).append("] score=")
                    .append(indexed ? String.format(Locale.ROOT, "%.2f", h.score) : String.valueOf((int) h.score));
            if (!h.source.isEmpty()) out.append(" | 来源: ").append(h.source);
            out.append('\n').append(h.snippet);
        }
        out.append(sharedNotice());
        return ToolResult.success(out.toString());
    }

    /** 展示的条目名：共享条目带 shared/ 前缀和共享根下的相对路径，本地条目是文件名。 */
    private static String name(Path path, Path sharedRoot) {
        return isShared(path, sharedRoot)
                ? "shared/" + sharedRoot.relativize(path).toString().replace('\\', '/')
                : path.getFileName().toString();
    }

    private static boolean isShared(Path path, Path sharedRoot) {
        return sharedRoot != null && path.startsWith(sharedRoot);
    }

    /** withCitation=true：同一份命中（排序、条数与普通 search 一致）输出成 JSON 引用，
     *  元数据另存一份到工作区，供之后 read 按 citationId 核验。 */
    private ToolResult citationsJson(Path root, List<Hit> hits, int limit, String query, Path sharedRoot) throws Exception {
        long capturedAt = System.currentTimeMillis();
        String scope = scopeId();
        JsonArray citations = new JsonArray();
        List<JsonObject> records = new ArrayList<JsonObject>();
        for (int i = 0; i < Math.min(limit, hits.size()); i++) {
            Hit h = hits.get(i);
            String citationId = UUID.randomUUID().toString();
            boolean shared = isShared(h.path, sharedRoot);
            String sourceId = shared
                    ? "shared/" + sharedRoot.relativize(h.path).toString().replace('\\', '/')
                    : root.relativize(h.path).toString().replace('\\', '/');
            String quoteHash = sha256(h.snippet);
            JsonObject citation = new JsonObject();
            citation.addProperty("citationId", citationId);
            citation.addProperty("sourceId", sourceId);
            citation.addProperty("name", name(h.path, sharedRoot));
            citation.addProperty("source", h.source);
            citation.addProperty("canonicalUrl", canonicalUrl(h.source));
            citation.addProperty("contentHash", h.contentHash);
            citation.addProperty("quoteHash", quoteHash);
            citation.addProperty("score", h.score);
            citation.addProperty("snippet", h.snippet);
            citation.addProperty("scopeId", scope);
            citation.addProperty("capturedAt", capturedAt);
            citations.add(citation);

            JsonObject record = new JsonObject();
            record.addProperty("citationId", citationId);
            record.addProperty("kind", shared ? "shared" : "local");
            record.addProperty("sourceId", sourceId);
            record.addProperty("scopeId", scope);
            record.addProperty("contentHash", h.contentHash);
            record.addProperty("quoteHash", quoteHash);
            record.addProperty("createdAt", capturedAt);
            records.add(record);
        }
        List<String> inFlight = new ArrayList<String>();
        for (JsonObject record : records) inFlight.add(record.get("citationId").getAsString());
        citationsInFlight(inFlight);
        try {
            if (!records.isEmpty()) {
                try {
                    saveCitations(records);
                } catch (Exception e) {
                    return ToolResult.error("引用缓存写入失败，本次引用无法核验: " + e.getMessage());
                }
            }
            JsonObject out = new JsonObject();
            out.addProperty("query", query);
            out.addProperty("scopeId", scope);
            out.addProperty("capturedAt", capturedAt);
            out.add("citations", citations);
            return ToolResult.success(CITATION_GSON.toJson(out));
        } finally {
            citationsHandedOut(inFlight);
        }
    }

    /** 这一批引用开始写记录文件：进在途名单，清理不动它们 */
    static void citationsInFlight(List<String> citationIds) { CITATIONS_IN_FLIGHT.addAll(citationIds); }

    /** 这一批引用已经交给模型（或这次检索没成）：出在途名单 */
    static void citationsHandedOut(List<String> citationIds) { CITATIONS_IN_FLIGHT.removeAll(citationIds); }

    /** 引用元数据写到 .session/citations/<citationId>.json：只有标识和哈希，不存正文。
     *  先清理、后写这一批：给新记录腾出位置，写进来的不会被同一次检索的清理删掉；别的检索正在写的（在途名单里的）不动。 */
    private void saveCitations(List<JsonObject> records) throws Exception {
        Path dir = citationsDir();
        Files.createDirectories(dir);
        pruneCitations(dir, Math.max(0, MAX_CITATIONS - records.size()));
        for (JsonObject record : records) writeCitation(dir, record);
    }

    /** 一条记录原子落盘：先写同目录的临时文件，再移成正式文件，读的一方不会读到半截；
     *  移不动时把临时文件删掉，异常照常往外抛。 */
    private static void writeCitation(Path dir, JsonObject record) throws Exception {
        String id = record.get("citationId").getAsString();
        Path file = dir.resolve(id + ".json"), temp = dir.resolve(id + ".json." + UUID.randomUUID() + ".tmp");
        try {
            Files.write(temp, CITATION_GSON.toJson(record).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception failure) {
            try { Files.deleteIfExists(temp); } catch (IOException leftover) { failure.addSuppressed(leftover); }
            throw failure;
        }
    }

    /** 按修改时间只留最近 keep 个记录，在途名单里的不计数、也不删：只看 .json 普通文件，临时文件不碰；
     *  修改时间相同按文件名排，淘汰结果是确定的。清理失败只记日志，不影响检索结果。 */
    private static void pruneCitations(Path dir, int keep) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.json")) {
            final Map<Path, Long> written = new HashMap<Path, Long>();
            for (Path p : stream) {
                String name = p.getFileName().toString();
                if (Files.isRegularFile(p) && !CITATIONS_IN_FLIGHT.contains(name.substring(0, name.length() - ".json".length())))
                    written.put(p, Files.getLastModifiedTime(p).toMillis());
            }
            if (written.size() <= keep) return;
            List<Path> ordered = new ArrayList<Path>(written.keySet());
            Collections.sort(ordered, new Comparator<Path>() {
                @Override public int compare(Path a, Path b) {
                    int byTime = Long.compare(written.get(b), written.get(a));
                    return byTime != 0 ? byTime : b.getFileName().toString().compareTo(a.getFileName().toString());
                }
            });
            for (int i = keep; i < ordered.size(); i++) Files.deleteIfExists(ordered.get(i));
        } catch (Exception e) {
            com.minion.core.diagnostics.DiagnosticLog.warn("knowledge", "引用缓存清理失败: " + e.getMessage());
        }
    }

    /** read 带 citationId：先验 id 和记录路径，再比工作区归属，最后按记录里的相对路径重读原文比哈希。
     *  归属不符报 scopeMismatch；原文改过或已不在报 staleCitation，不把引用时的摘录当成当前原文返回。 */
    private ToolResult readCited(Path root, String citationId) throws Exception {
        if (!CITATION_ID.matcher(citationId).matches())
            return ToolResult.error("invalidCitationId：citationId 只允许字母、数字和连字符");
        Path dir = citationsDir(), recordFile = dir.resolve(citationId + ".json").normalize();
        if (!recordFile.getParent().equals(dir))
            return ToolResult.error("invalidCitationId：引用记录不在本工作区的 .session/citations 之内");
        if (!Files.isRegularFile(recordFile))
            return ToolResult.error("citation_not_found：引用记录不存在或已被清理，请重新检索");
        JsonObject record = parseRecord(recordFile);
        if (record == null) return ToolResult.error("citation_not_found：引用记录读不出来，请重新检索");
        if (!scopeId().equals(field(record, "scopeId")))
            return ToolResult.error("scopeMismatch：该引用属于别的工作区，不能在本工作区展开，请在本工作区重新检索");
        String kind = field(record, "kind"), sourceId = field(record, "sourceId");
        String contentHash = field(record, "contentHash"), quoteHash = field(record, "quoteHash");
        if (!HEX64.matcher(contentHash).matches() || !HEX64.matcher(quoteHash).matches() || !usableSourceId(sourceId))
            return ToolResult.error("citation_not_found：引用记录内容不完整，请重新检索");
        Path target = null;
        if ("local".equals(kind)) {
            target = safeResolve(root, sourceId);
        } else if ("shared".equals(kind) && sourceId.startsWith("shared/")) {
            target = sharedEntry(sourceId.substring("shared/".length()));
        }
        if (target == null || !Files.isRegularFile(target))
            return ToolResult.error("staleCitation：原文已不在（" + sourceId + "），请重新检索");
        String content = TextFiles.decode(Files.readAllBytes(target)).text;
        if (!contentHash.equals(sha256(content)))
            return ToolResult.error("staleCitation：原文在引用之后被修改过（" + sourceId + "），请重新检索后再引用");
        JsonObject out = new JsonObject();
        out.addProperty("verified", true);
        out.addProperty("citationId", citationId);
        out.addProperty("sourceId", sourceId);
        out.addProperty("contentHash", contentHash);
        out.addProperty("quoteHash", quoteHash);
        out.addProperty("content", content);
        return ToolResult.success(CITATION_GSON.toJson(out));
    }

    /** 共享条目的解析条件与 read(name="shared/…") 相同：落在共享目录内、是普通的 .md 文件。 */
    private Path sharedEntry(String relative) {
        Path shared = sharedRoot();
        if (shared == null || !Files.isDirectory(shared)) return null;
        Path p = shared.resolve(relative).normalize();
        if (!p.startsWith(shared) || !PathsGuard.inside(shared.toString(), p) || !Files.isRegularFile(p)
                || !p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md")) return null;
        return p;
    }

    /** 记录里的相对路径要能安全解析：不含反斜杠和盘符，没有空段和 .. 段。 */
    private static boolean usableSourceId(String sourceId) {
        if (sourceId.isEmpty() || sourceId.indexOf('\\') >= 0 || sourceId.indexOf(':') >= 0) return false;
        for (String part : sourceId.split("/")) if (part.isEmpty() || part.equals("..")) return false;
        return true;
    }

    private static JsonObject parseRecord(Path file) throws Exception {
        String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        try {
            JsonElement parsed = JsonParser.parseString(json);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException corrupt) {
            return null;
        }
    }

    /** 记录里的文本字段：缺失或不是标量（记录被改过）一律当空串，后面的校验会拒掉。 */
    private static String field(JsonObject record, String key) {
        JsonElement value = record.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    /** 工作区身份：工作区根路径（绝对、规范化）字符串的 SHA-256，引用只在这个工作区里有效。 */
    private String scopeId() {
        return sha256(Paths.get(workspace.workDir()).toAbsolutePath().normalize().toString());
    }

    private Path citationsDir() {
        return Paths.get(workspace.workDir()).toAbsolutePath().normalize().resolve(".session").resolve("citations");
    }

    /** 来源以 http:// 或 https:// 起头时才是规范地址，原样照抄，不另拼地址。 */
    private static String canonicalUrl(String source) {
        return source.regionMatches(true, 0, "http://", 0, 7) || source.regionMatches(true, 0, "https://", 0, 8)
                ? source : "";
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(HEX.charAt((b >> 4) & 15)).append(HEX.charAt(b & 15));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private ToolResult importPath(Path root,JsonObject args)throws Exception{
        String raw=text(args,"path");if(raw.trim().isEmpty())return ToolResult.error("import/sync 需要 path");
        Path input=PathsGuard.resolve(workspace.cwd().toString(),raw).toAbsolutePath().normalize();ToolResult guard=PathsGuard.errorIfOutside(workspace.workDir(),input);if(guard!=null)return guard;
        if(!Files.exists(input))return ToolResult.error("导入路径不存在: "+input);
        int max=Math.max(1,Math.min(integer(args,"limit",100),500));boolean recursive=!args.has("recursive")||Boolean.parseBoolean(text(args,"recursive"));
        List<Path> candidates=new ArrayList<Path>();
        if(Files.isRegularFile(input))candidates.add(input);else{
            try(Stream<Path>s=recursive?Files.walk(input):Files.list(input)){s.filter(Files::isRegularFile).limit(max).forEach(candidates::add);}
        }
        int added=0,updated=0,skipped=0,failed=0;StringBuilder errors=new StringBuilder();
        for(Path file:candidates){
            try{
                if(!PathsGuard.inside(workspace.workDir(),file))throw new java.io.IOException("导入文件指向工作区外");
                String key=stableKey(input,file);Path dest=root.resolve("import-"+key+".md");long modified=Files.getLastModifiedTime(file).toMillis();
                String marker="导入时间戳: "+modified;
                boolean exists=Files.isRegularFile(dest);
                if(exists){String old=TextFiles.decode(Files.readAllBytes(dest)).text;
                    if((old.contains(marker+"\n")||old.contains(marker+"\r\n"))){skipped++;continue;}}
                if(Thread.currentThread().isInterrupted())break;
                String content=DocumentTool.extractText(file,workspace,config);if(content.trim().isEmpty()){skipped++;continue;}
                String title=file.getFileName().toString();String body="# "+title+"\n\n来源: "+file.toAbsolutePath()+"\n"+marker+"\n\n"+content.trim()+"\n";
                if(body.length()>MAX_NOTE_CHARS)body=body.substring(0,MAX_NOTE_CHARS)+"\n[导入内容已截断]\n";
                Files.write(dest,body.getBytes(StandardCharsets.UTF_8));
                if(exists)updated++;else added++;
            }catch(Exception e){failed++;if(errors.length()<1000)errors.append("\n- ").append(file.getFileName()).append(": ").append(e.getMessage());}
        }
        return ToolResult.success("知识库导入完成：新增="+added+" 更新="+updated+" 跳过="+skipped+" 失败="+failed+errors);
    }
    private Path root(){return java.nio.file.Paths.get(workspace.workDir()).toAbsolutePath().normalize().resolve(".minion").resolve("knowledge");}
    private Path sharedRoot(){
        String raw=config==null?"":config.sharedKnowledgeDir().trim();
        if(raw.isEmpty())return null;
        try { return Paths.get(raw).toAbsolutePath().normalize(); }
        catch(Exception e){return null;}
    }
    private String sharedNotice(){
        if(config==null||config.sharedKnowledgeDir().trim().isEmpty())return "";
        Path shared=sharedRoot();
        return shared!=null&&Files.isDirectory(shared)?"":"\n共享知识库目录不可用: "+config.sharedKnowledgeDir();
    }
    private List<Path> sharedFiles()throws Exception{
        Path shared=sharedRoot(); List<Path> out=new ArrayList<Path>();
        if(shared==null||!Files.isDirectory(shared))return out;
        try(Stream<Path> stream=Files.walk(shared)){
            stream.filter(p->Files.isRegularFile(p)&&p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md")
                    &&PathsGuard.inside(shared.toString(),p)).limit(10000).forEach(out::add);
        }
        Collections.sort(out);return out;
    }
    private static List<Path> files(Path root)throws Exception{List<Path> out=new ArrayList<Path>();if(!Files.isDirectory(root))return out;try(DirectoryStream<Path>d=Files.newDirectoryStream(root,"*.md")){for(Path p:d)if(Files.isRegularFile(p))out.add(p);}Collections.sort(out);return out;}
    private static Path safeResolve(Path root,String name){if(name==null||name.trim().isEmpty())return null;Path p=root.resolve(name).normalize();return p.startsWith(root)&&p.getParent().equals(root)?p:null;}
    private static String safeName(String s){String n=s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_").trim();if(n.length()>60)n=n.substring(0,60);return n.isEmpty()?"knowledge":n;}
    static Set<String> terms(String q){String s=q.toLowerCase(Locale.ROOT).trim();Set<String> out=new LinkedHashSet<String>();for(String x:s.split("[^\\p{L}\\p{N}_]+"))if(!x.isEmpty())out.add(x);for(int i=0;i+1<s.length();i++){char a=s.charAt(i),b=s.charAt(i+1);if(isCjk(a)&&isCjk(b))out.add(s.substring(i,i+2));}return out;}
    private static boolean isCjk(char c){return c>=0x3400&&c<=0x9fff;}
    private static String snippet(String s,int at){if(at<0)at=0;int from=Math.max(0,at-120),to=Math.min(s.length(),at+380);return(from>0?"…":"")+s.substring(from,to).replace('\r',' ').replace('\n',' ')+(to<s.length()?"…":"");}
    private static String sourceOf(String content){for(String line:content.split("\\r?\\n")){if(line.startsWith("来源: "))return line.substring(4).trim();}return "";}
    private static String stableKey(Path base,Path file)throws Exception{String s=(Files.isDirectory(base)?base.relativize(file):file.getFileName()).toString().toLowerCase(Locale.ROOT);java.security.MessageDigest md=java.security.MessageDigest.getInstance("SHA-1");byte[] b=md.digest(s.getBytes(StandardCharsets.UTF_8));StringBuilder out=new StringBuilder();for(int i=0;i<8;i++)out.append(String.format(Locale.ROOT,"%02x",b[i]&0xff));return out.toString();}
    private static String text(JsonObject o,String k){return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";}
    private static int integer(JsonObject o,String k,int d){return ToolArguments.integer(o,k,d);}
    /** 一条检索命中，两条路径共用；contentHash 只在带引用输出时有值 */
    private static final class Hit {
        final Path path; final double score; final String snippet, source, contentHash;
        Hit(Path path, double score, String snippet, String source, String contentHash) {
            this.path = path; this.score = score; this.snippet = snippet; this.source = source; this.contentHash = contentHash;
        }
    }
    private KnowledgeIndex cachedIndex; private Path cachedIndexFile;
}
