package com.minion.core.tools.dev;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.*;
import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.*;

/** On-demand, bounded lexical index. No daemon, persistent cache, LSP or semantic proof.
 * Each call re-reads content (even same-size/same-mtime edits invalidate prior results); a file whose
 * bytes are unchanged reuses its parsed tokens from a small in-memory LRU (W15).
 * impact is a flat set of candidate occurrences, NOT a transitive call graph.
 */
public final class CodeIndexTool implements Tool {
    private final Workspace workspace;
    private final BooleanSupplier cancellation;
    /** 单文件符号结果的内存 LRU（W15）：每个工具实例一份，不落盘 */
    private final SymbolCache cache;
    /** 测试观测用：分析过 / 从缓存复用过多少个文件、做过多少次完整路径校验 */
    static final java.util.concurrent.atomic.AtomicInteger ANALYSED = new java.util.concurrent.atomic.AtomicInteger(),
            REUSED = new java.util.concurrent.atomic.AtomicInteger(), PATH_CHECKS = new java.util.concurrent.atomic.AtomicInteger();
    static final Set<String> SKIP = new HashSet<String>(Arrays.asList(
            ".git", ".minion", "target", "node_modules", "venv", ".venv", "env",
            "__pycache__", ".idea", ".gradle", "build", "dist", ".next", "vendor"));
    private static final String ID = "[\\p{L}_$][\\p{L}\\p{N}_$]*";
    static final Pattern TOKEN = Pattern.compile(ID);
    /** class extends X / export default class extends X：extends 不是名字；import type Foo：Foo 是引入的，不是本文件定义的。 */
    static final Pattern DECL = Pattern.compile("(?<!\\bimport\\s{1,32})\\b(?:class|interface|enum|record|def|function|type|namespace)\\s+(?!extends\\b)(" + ID + ")");
    private static final Pattern ASSIGN = Pattern.compile("(?m)^[ \t]*(" + ID + ")\\s*(?::[^=\\n]{1,100})?=(?!=)");
    private static final Pattern JAVA_FIELD = Pattern.compile("(?m)^[ \t]*(?:(?:public|private|protected|static|final|volatile|transient)\\s+)*(?!return\\b|throw\\b|package\\b|import\\b)" + ID + "(?:<[^;{}\\n]{1,100}>)?(?:\\[\\])?\\s+(" + ID + ")\\s*(?:=|;)");
    private static final Pattern VAR = Pattern.compile("\\b(?:const|let|var)\\s+(" + ID + ")");
    private static final Pattern JAVA_METHOD = Pattern.compile("(?:^[ \t]*|[;{}][ \t\r\n]{0,80})(?:(?:public|protected|private|static|final|abstract|synchronized|native|default)\\s+)*(?:" + ID + "(?:\\[\\])?(?:<[^;{}\\n]{1,120}>)?\\s+)(" + ID + ")\\s*\\([^;{}]*\\)\\s*(?:throws\\s+[^;{}]+)?[;{]", Pattern.MULTILINE);

    public CodeIndexTool(Workspace workspace) { this(workspace, () -> false); }
    public CodeIndexTool(Workspace workspace, BooleanSupplier cancellation) { this(workspace, cancellation, MAX_CACHED_FILES, MAX_CACHED_CHARS); }
    /** 测试用：把缓存上限定小，好验证淘汰 */
    CodeIndexTool(Workspace workspace, BooleanSupplier cancellation, int maxFiles, long maxChars) {
        this.workspace = Objects.requireNonNull(workspace);
        this.cancellation = Objects.requireNonNull(cancellation);
        this.cache = new SymbolCache(maxFiles, maxChars);
    }
    @Override public String name() { return "CodeIndex"; }
    /** §2.1 标注：查询类，只读、并发安全 */
    @Override public boolean isReadOnly(com.google.gson.JsonObject args) { return true; }
    @Override public boolean isConcurrencySafe(com.google.gson.JsonObject args) { return true; }
    @Override public String description() {
        return "按需 Java/Python/JS/TS 词法近似索引（非 LSP/语义证明）：symbols/references/impact 返回行号、SHA-256 与片段；"
                + "map 另按引用热度给出符号图谱（热点文件、热点符号、孤儿符号；支持 SQL 与 languages 限定）。"
                + "impact 非传递调用图；max_entries 在 map 里是榜单长度，在其余动作里是访问条目上限。";
    }
    @Override public JsonObject schema() {
        return SchemaGenerator.objectSchema(description(), new String[]{"action", "path", "symbol", "languages",
                "max_files", "max_bytes", "max_file_bytes", "max_results", "max_entries"}, new String[]{"action"});
    }
    @Override public ToolResult execute(JsonObject args) throws Exception {
        try {
            String action = text(args, "action");
            if (!Arrays.asList("symbols", "references", "impact", "map").contains(action))
                return ToolResult.error("action must be symbols/references/impact/map");
            String symbol = text(args, "symbol");
            if ((!symbol.isEmpty() && (symbol.length() > 256 || !TOKEN.matcher(symbol).matches()))
                    || (!"symbols".equals(action) && !"map".equals(action) && symbol.isEmpty()))
                return ToolResult.error("symbol must be one literal identifier (required for references/impact)");
            String boundary = workspace.workDir(); // fixed authorization snapshot for this invocation
            Path base = Paths.get(boundary).toRealPath();
            // 双路径身份：工作区可能经符号链接别名访问（本机 C:\Users\...\Documents → D:\codex\...）。
            // base 是真实路径，而 walkFileTree 给到的是逻辑路径——只用 base 做 startsWith 会把别名
            // 路径下的所有文件误判为越界（实测根因）。两侧都接受：逻辑基用于别名访问，真实基用于
            // 真实路径访问；符号链接文件本身仍被 allowed() 的 isSymbolicLink 拒绝。
            Path logicalBase = Paths.get(boundary).toAbsolutePath().normalize();
            String raw = text(args, "path");
            Path root = (raw.isEmpty() ? workspace.cwd() : PathsGuard.resolve(workspace.cwd().toString(), raw)).toAbsolutePath().normalize();
            ToolResult guard = PathsGuard.errorIfOutside(boundary, root);
            if (guard != null) return guard;
            if (!Files.exists(root)) return ToolResult.error("path does not exist: " + root);
            if ("map".equals(action)) return RepoMap.build(base, logicalBase, boundary, root, args, cancellation);
            final Scan scan = new Scan(base, logicalBase, boundary, action, symbol, args);
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), 64, scan);
            return ToolResult.success(scan.output().toString());
        } catch (IllegalArgumentException e) {
            return ToolResult.error("Invalid CodeIndex arguments: " + e.getMessage());
        }
    }
    private final class Scan extends SimpleFileVisitor<Path> {
        final Path base; final Path logicalBase; final String boundary, action, symbol;
        final int maxFiles, maxBytes, maxFileBytes, maxResults, maxEntries;
        int files, bytes, entries, skipped, errors;
        boolean truncated, cancelled;
        final Set<String> reasons = new LinkedHashSet<String>();
        final JsonArray hits = new JsonArray();
        Scan(Path base, Path logicalBase, String boundary, String action, String symbol, JsonObject args) {
            this.base=base; this.logicalBase=logicalBase; this.boundary=boundary; this.action=action; this.symbol=symbol;
            maxFiles=limit(args,"max_files",500,5000);
            maxBytes=limit(args,"max_bytes",8*1024*1024,32*1024*1024);
            maxFileBytes=limit(args,"max_file_bytes",512*1024,2*1024*1024);
            maxResults=limit(args,"max_results",200,2000);
            maxEntries=limit(args,"max_entries",10000,50000);
        }
        boolean stop() {
            if (Thread.currentThread().isInterrupted() || cancellation.getAsBoolean()) {
                cancelled=true; reasons.add("cancelled"); return true;
            }
            return false;
        }
        void cut(String reason) { truncated=true; reasons.add(reason); }
        /** 这次扫描里已经校验过的目录（walkFileTree 对每个目录只进一次）。目录下的文件继承它的结论 */
        private final Set<Path> checkedDirectories = new HashSet<Path>();
        /** 完整校验（目录，以及单独选中的文件）：真实路径在工作区内、不是符号链接、从锚点到它没有一段在跳过名单里 */
        boolean allowed(Path p) {
            PATH_CHECKS.incrementAndGet();
            if (!PathsGuard.inside(boundary,p) || Files.isSymbolicLink(p)) return false;
            Path absolute=p.toAbsolutePath().normalize();
            Path anchor = anchor(absolute);
            if (anchor == null) return false;
            for (Path part: anchor.relativize(absolute))
                if (SKIP.contains(part.toString().toLowerCase(Locale.ROOT))) return false;
            return true;
        }
        /** 文件的校验（W15）。所在目录这次扫描里已经校验过（没被整棵跳过）就继承它的结论，自己只看三样：
         *  普通文件、不是符号链接、自己的名字不在跳过名单里。以前每个条目都走一遍 allowed()——那是两次
         *  toRealPath（见 PathsGuard.inside），大仓库光这一项就是几十万次系统调用。walkFileTree 不跟符号链接，
         *  父目录校验过之后子条目的真实路径不可能跑出工作区。单独选中的文件（扫描起点就是它）没有父目录可继承，走完整校验 */
        boolean allowedFile(Path p, BasicFileAttributes a) {
            if (!a.isRegularFile() || a.isSymbolicLink()) return false;
            if (!checkedDirectories.contains(p.getParent())) return allowed(p);
            return !SKIP.contains(p.getFileName().toString().toLowerCase(Locale.ROOT));
        }
        Path anchor(Path absolute) {
            return absolute.startsWith(logicalBase) ? logicalBase
                    : (absolute.startsWith(base) ? base : null);
        }
        FileVisitResult enter(Path p) {
            if (stop()) return FileVisitResult.TERMINATE;
            if (entries>=maxEntries) { cut("max_entries"); return FileVisitResult.TERMINATE; }
            entries++;
            return null;
        }
        @Override public FileVisitResult preVisitDirectory(Path p, BasicFileAttributes a) {
            FileVisitResult r=enter(p); if(r!=null)return r;
            if(!allowed(p)){skipped++;return FileVisitResult.SKIP_SUBTREE;}
            checkedDirectories.add(p);
            return FileVisitResult.CONTINUE;
        }
        @Override public FileVisitResult visitFile(Path p, BasicFileAttributes a) throws IOException {
            FileVisitResult r=enter(p); if(r!=null)return r;
            if(a.isDirectory()){cut("max_depth");return FileVisitResult.CONTINUE;}
            if(!allowedFile(p,a)){skipped++;return FileVisitResult.CONTINUE;}
            String name=p.getFileName().toString().toLowerCase(Locale.ROOT);
            if(!name.matches(".*\\.(java|py|js|jsx|ts|tsx|mjs|cjs)$"))return FileVisitResult.CONTINUE;
            if(files>=maxFiles){cut("max_files");return FileVisitResult.TERMINATE;}
            if(a.size()>maxFileBytes){skipped++;cut("max_file_bytes");return FileVisitResult.CONTINUE;}
            if(bytes>=maxBytes){cut("max_bytes");return FileVisitResult.TERMINATE;}
            files++;
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            // Streaming bounds remain valid if the file grows after the attribute check.
            try(InputStream in=Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer=new byte[4096]; int n;
                while(true){
                    if(stop())return FileVisitResult.TERMINATE;
                    int remaining=Math.min(maxFileBytes-out.size(),maxBytes-bytes);
                    if(remaining==0){
                        if(in.read()<0)break; // exactly at the limit: nothing more to read, not truncated
                        cut(bytes>=maxBytes?"max_bytes":"max_file_bytes");skipped++;return FileVisitResult.CONTINUE;
                    }
                    n=in.read(buffer,0,Math.min(buffer.length,remaining));if(n<0)break;
                    out.write(buffer,0,n);bytes+=n;
                }
            } catch(IOException e){errors++;return FileVisitResult.CONTINUE;}
            byte[] data=out.toByteArray();
            Parsed parsed=parsed(p,a,data);
            if(parsed==null){skipped++;return FileVisitResult.CONTINUE;}   // 二进制（带 NUL 字节）
            String source=parsed.source,hash=parsed.sha256;
            Path absolute=p.toAbsolutePath().normalize();
            String file=anchor(absolute).relativize(absolute).toString().replace('\\','/');
            int line=1, cursor=0;
            for(int i=0;i<parsed.values.length;i++){
                if(stop())return FileVisitResult.TERMINATE;
                String value=parsed.values[i];boolean definition=parsed.definitions[i];
                int tokenStart=parsed.starts[i],tokenEnd=parsed.ends[i];
                if(!symbol.isEmpty()&&!symbol.equals(value))continue;
                if("symbols".equals(action)&&!definition)continue;
                if("references".equals(action)&&definition)continue;
                if(hits.size()>=maxResults){cut("max_results");return FileVisitResult.TERMINATE;}
                while(cursor<tokenStart)if(source.charAt(cursor++)=='\n')line++;
                int start=source.lastIndexOf('\n',tokenStart-1)+1;
                int end=source.indexOf('\n',tokenStart);if(end<0)end=source.length();
                // Snippet around occurrence, not an unbounded source line.
                int from=Math.max(start,tokenStart-100), to=Math.min(end,tokenEnd+160);
                JsonObject hit=new JsonObject();
                hit.addProperty("file",file);
                hit.addProperty("line",line);hit.addProperty("column",tokenStart-start+1);
                hit.addProperty("symbol",value);hit.addProperty("kind",definition?"definition":"reference");
                hit.addProperty("sha256",hash);hit.addProperty("snippet",source.substring(from,to));hits.add(hit);
            }
            return FileVisitResult.CONTINUE;
        }
        @Override public FileVisitResult visitFileFailed(Path p, IOException e){
            FileVisitResult r=enter(p);errors++;return r==null?FileVisitResult.CONTINUE:r;
        }
        @Override public FileVisitResult postVisitDirectory(Path p, IOException e){
            if(e!=null)errors++;return stop()?FileVisitResult.TERMINATE:FileVisitResult.CONTINUE;
        }
        JsonObject output(){
            JsonObject o=new JsonObject();o.addProperty("action",action);
            o.addProperty("approximate",true);o.addProperty("notice","Lexical approximation, not LSP or semantic proof; impact is non-transitive candidate occurrences. Text is decoded as UTF-8, falling back to GBK, or as UTF-16 when it starts with a BOM; comments/strings excluded; overloads/scopes/import aliases unresolved.");
            o.addProperty("truncated",truncated);o.addProperty("cancelled",cancelled);
            o.addProperty("complete",!truncated&&!cancelled&&errors==0);
            o.addProperty("files_scanned",files);o.addProperty("bytes_read",bytes);o.addProperty("entries_visited",entries);
            o.addProperty("skipped",skipped);o.addProperty("errors",errors);
            JsonArray why=new JsonArray();for(String s:reasons)why.add(s);o.add("reasons",why);o.add("results",hits);return o;
        }
    }
    private static void definitions(String code,Pattern pattern,Map<Integer,String> out){
        Matcher m=pattern.matcher(code);while(m.find())out.put(m.start(1),m.group(1));
    }
    // ==================== W15：编码探测、单文件符号缓存 ====================

    /** 一个文件的分析结果，可以跨调用复用：原文、摘要，以及掩码后认出来的全部标识符（超过 256 字符的不要） */
    static final class Parsed {
        final String source,sha256;
        final int[] starts,ends;
        final String[] values;
        final boolean[] definitions;
        Parsed(String source,String sha256,int[] starts,int[] ends,String[] values,boolean[] definitions){
            this.source=source;this.sha256=sha256;this.starts=starts;this.ends=ends;this.values=values;this.definitions=definitions;
        }
        int chars(){int n=source.length();for(String value:values)n+=value.length();return n;}
    }

    /** 符号缓存的上限：最多记这么多文件、这么多字符（Java 8 里一个字符占两个字节） */
    static final int MAX_CACHED_FILES=256;
    static final long MAX_CACHED_CHARS=4_000_000L;

    /** 单文件符号结果的 LRU（按最久没用的先淘汰，落在内存、不落盘）。条目记着分析那次的 mtime / size / 内容摘要。
     *  每次调用照样把文件读完——字节预算、二进制判断、摘要都要它——三项都对得上才复用：“同尺寸同 mtime 的改写”
     *  内容摘要不同，照样重新分析，不会拿到旧结果。省掉的只是掩码和几遍正则 */
    static final class SymbolCache {
        private static final class Entry{
            final long mtime,size;final String digest;final Parsed parsed;
            Entry(long mtime,long size,String digest,Parsed parsed){this.mtime=mtime;this.size=size;this.digest=digest;this.parsed=parsed;}
        }
        private final int maxFiles;private final long maxChars;
        private final LinkedHashMap<String,Entry> entries=new LinkedHashMap<String,Entry>(64,0.75f,true);
        private long chars;
        SymbolCache(){this(MAX_CACHED_FILES,MAX_CACHED_CHARS);}
        SymbolCache(int maxFiles,long maxChars){this.maxFiles=maxFiles;this.maxChars=maxChars;}
        synchronized Parsed get(String path,long mtime,long size,String digest){
            Entry entry=entries.get(path);   // accessOrder：读到就挪到队尾
            if(entry==null||entry.mtime!=mtime||entry.size!=size||!entry.digest.equals(digest))return null;
            return entry.parsed;
        }
        synchronized void put(String path,long mtime,long size,String digest,Parsed parsed){
            Entry old=entries.remove(path);
            if(old!=null)chars-=old.parsed.chars();
            entries.put(path,new Entry(mtime,size,digest,parsed));
            chars+=parsed.chars();
            Iterator<Entry> order=entries.values().iterator();   // 队首是最久没用的
            while(order.hasNext()&&(entries.size()>maxFiles||chars>maxChars)){chars-=order.next().parsed.chars();order.remove();}
        }
        synchronized int files(){return entries.size();}
        synchronized long chars(){return chars;}
        synchronized Set<String> paths(){return new LinkedHashSet<String>(entries.keySet());}
    }

    int cachedFiles(){return cache.files();}
    long cachedChars(){return cache.chars();}
    Set<String> cachedPaths(){return cache.paths();}

    /** 取一个文件的分析结果：缓存里有内容相同的就用，没有就分析一份存进去。带 NUL 字节的（二进制）返回 null */
    private Parsed parsed(Path p,BasicFileAttributes a,byte[] data){
        String digest=sha256(data),path=p.toString();
        long mtime=a.lastModifiedTime().toMillis(),size=a.size();
        Parsed hit=cache.get(path,mtime,size,digest);
        if(hit!=null){REUSED.incrementAndGet();return hit;}
        ANALYSED.incrementAndGet();
        String source=decode(data);
        if(source==null)return null;
        String name=p.getFileName().toString().toLowerCase(Locale.ROOT);
        String code=mask(source,name.endsWith(".py"),false);
        Map<Integer,String> definitions=new HashMap<Integer,String>();
        definitions(code,DECL,definitions); definitions(code,VAR,definitions);
        if(name.endsWith(".java")){definitions(code,JAVA_METHOD,definitions);definitions(code,JAVA_FIELD,definitions);}
        if(name.endsWith(".py"))definitions(code,ASSIGN,definitions);
        List<Integer> starts=new ArrayList<Integer>(),ends=new ArrayList<Integer>();
        List<String> values=new ArrayList<String>();List<Boolean> definitionsHere=new ArrayList<Boolean>();
        Matcher tokens=TOKEN.matcher(code);
        while(tokens.find()){
            String value=tokens.group();if(value.length()>256)continue;
            starts.add(tokens.start());ends.add(tokens.end());values.add(value);definitionsHere.add(definitions.containsKey(tokens.start()));
        }
        int[] startsArray=new int[starts.size()],endsArray=new int[ends.size()];
        for(int i=0;i<startsArray.length;i++){startsArray[i]=starts.get(i);endsArray[i]=ends.get(i);}
        String[] valuesArray=values.toArray(new String[values.size()]);
        boolean[] definitionsArray=new boolean[definitionsHere.size()];
        for(int i=0;i<definitionsArray.length;i++)definitionsArray[i]=definitionsHere.get(i);
        Parsed fresh=new Parsed(source,digest,startsArray,endsArray,valuesArray,definitionsArray);
        cache.put(path,mtime,size,digest,fresh);
        return fresh;
    }

    /** 是不是带 BOM 的 UTF-16：是就返回它的编码（LE / BE），否则 null。UTF-32 的 BOM 开头与 UTF-16LE 相同，靠后两个字节区分 */
    static Charset utf16Bom(byte[] data){
        if(data.length<2)return null;
        boolean le=(data[0]&255)==0xFF&&(data[1]&255)==0xFE,be=(data[0]&255)==0xFE&&(data[1]&255)==0xFF;
        if(!le&&!be)return null;
        if(data.length>=4&&data[2]==0&&data[3]==0)return null;
        return le?StandardCharsets.UTF_16LE:StandardCharsets.UTF_16BE;
    }

    /** 开头一段里有 NUL 字节就当二进制（Git 的口径）；带 BOM 的 UTF-16 里面有 NUL 字节，不算 */
    static boolean binary(byte[] data){
        if(utf16Bom(data)!=null)return false;
        for(byte b:data)if(b==0)return true;
        return false;
    }

    /** 源文件的文字（W15）：带 BOM 的 UTF-16 就地认出来；其余交给 TextFiles（UTF-8 严格解码，失败退到 GBK——
     *  Windows 记事本 ANSI 保存的内网老代码）。两种编码都解不了的（Latin-1 存的源码之类）按以前的办法硬解，
     *  不能让一个文件把整次扫描带崩。二进制或 UTF-16 写坏了返回 null */
    static String decode(byte[] data){
        Charset utf16=utf16Bom(data);
        if(utf16!=null){
            try{
                String text=utf16.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(data,2,data.length-2)).toString();
                return text.startsWith("\uFEFF")?text.substring(1):text;
            }catch(java.nio.charset.CharacterCodingException broken){return null;}
        }
        if(binary(data))return null;
        try{return TextFiles.decode(data).text;}
        catch(IllegalStateException neitherUtf8NorGbk){return new String(data,StandardCharsets.UTF_8);}
    }
    /** Preserve offsets/newlines while masking common strings and comments. Regex literals and
     * template interpolation are deliberately not parsed (templates are masked in full).
     * sql=true 时按 SQL 方言：-- / # 行注释、块注释、引号里的内容一律清空（行注释里的撇号不能当成字符串开头）。 */
    static String mask(String source,boolean python,boolean sql){
        char[] c=source.toCharArray();int i=0;
        while(i<c.length){
            int start=i;char ch=c[i],next=i+1<c.length?c[i+1]:0;
            boolean line=(python||sql)&&ch=='#'||!python&&!sql&&ch=='/'&&next=='/'||sql&&ch=='-'&&next=='-';
            boolean quote=ch=='\''||ch=='"'||!python&&ch=='`';
            if(line){
                while(i<c.length&&c[i]!='\n')i++;
            }else if(!python&&ch=='/'&&next=='*'){
                i+=2;while(i+1<c.length&&!(c[i]=='*'&&c[i+1]=='/'))i++;
                i=Math.min(c.length,i+2);
            }else if(quote){
                boolean triple=python&&i+2<c.length&&c[i+1]==ch&&c[i+2]==ch;
                i+=triple?3:1;
                while(i<c.length){
                    if(c[i]=='\\'){i=Math.min(c.length,i+2);continue;}
                    if(c[i]==ch&&(!triple||(i+2<c.length&&c[i+1]==ch&&c[i+2]==ch))){i+=triple?3:1;break;}
                    i++;
                }
            }else{i++;continue;}
            for(int j=start;j<i;j++)if(c[j]!='\n'&&c[j]!='\r')c[j]=' ';
        }
        return new String(c);
    }
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    static String sha256(byte[] bytes){
        try{byte[] d=MessageDigest.getInstance("SHA-256").digest(bytes);char[] hex=new char[d.length*2];
            for(int i=0;i<d.length;i++){hex[2*i]=HEX[(d[i]&255)>>4];hex[2*i+1]=HEX[d[i]&15];}return new String(hex);}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    static String text(JsonObject o,String key){return o.has(key)&&!o.get(key).isJsonNull()?o.get(key).getAsString():"";}
    static int limit(JsonObject o,String key,int fallback,int ceiling){
        String raw=text(o,key);if(raw.isEmpty())return fallback;
        int value=Integer.parseInt(raw);if(value<1)throw new IllegalArgumentException(key+" must be positive");return Math.min(value,ceiling);
    }
}



