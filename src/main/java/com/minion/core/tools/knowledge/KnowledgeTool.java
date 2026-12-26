package com.minion.core.tools.knowledge;

import com.minion.core.tools.ToolArguments;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.TextFiles;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.data.DocumentTool;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/** 项目知识库 + 可选的跨项目只读 Markdown 知识库。 */
public class KnowledgeTool implements Tool {
    private static final int MAX_NOTE_CHARS = 200_000;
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
        if("search".equals(action))return search(root,text(args,"query"),integer(args,"limit",10));
        if("read".equals(action))return read(root,text(args,"name"));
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
    private ToolResult read(Path root,String name)throws Exception{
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
    private ToolResult search(Path root,String query,int limit)throws Exception{
        if(query==null||query.trim().isEmpty())return ToolResult.error("search 需要 query");
        limit=Math.max(1,Math.min(limit,30));
        if(config==null||config.knowledgeSearchIndexEnabled()){
            try{return searchIndexed(root,query,limit);}
            catch(Exception e){com.minion.core.diagnostics.DiagnosticLog.warn("knowledge","BM25 索引检索失败，回退全量扫描: "+e.getMessage());}
        }
        return searchFullScan(root,query,limit);
    }
    /** B1 索引化检索：BM25 基础分 + 整串命中 +20（保留旧语义），输出结构与旧路径一致（score 两位小数）。
     *  索引文件只写工作区 .session/，共享目录只读；任何异常由 search 捕获回退旧扫描。 */
    private ToolResult searchIndexed(Path root,String query,int limit)throws Exception{
        Path indexFile=Paths.get(workspace.workDir()).toAbsolutePath().normalize().resolve(".session").resolve("kb-index.json");
        if(cachedIndex==null||!indexFile.equals(cachedIndexFile)){cachedIndex=KnowledgeIndex.load(indexFile);cachedIndexFile=indexFile;}
        List<Path> all=files(root); all.addAll(sharedFiles());
        cachedIndex.sync(all);
        Set<String> queryTerms=terms(query);
        List<KnowledgeIndex.Hit> ranked=cachedIndex.rank(queryTerms);
        Path sharedRoot=sharedRoot(); String lowerQuery=query.toLowerCase(Locale.ROOT);
        List<IndexedHit> hits=new ArrayList<IndexedHit>();
        for(KnowledgeIndex.Hit h:ranked){
            String content=TextFiles.decode(Files.readAllBytes(h.path)).text, lower=content.toLowerCase(Locale.ROOT);
            double score=h.score; int first=-1;
            for(String term:queryTerms){int at=lower.indexOf(term);if(at>=0&&(first<0||at<first))first=at;}
            if(lower.contains(lowerQuery)){score+=20;first=lower.indexOf(lowerQuery);}
            hits.add(new IndexedHit(h.path,score,snippet(content,first),sourceOf(content)));
        }
        Collections.sort(hits,new Comparator<IndexedHit>(){@Override public int compare(IndexedHit a,IndexedHit b){return Double.compare(b.score,a.score);}});
        if(hits.isEmpty())return ToolResult.success("未找到相关知识"+sharedNotice());
        StringBuilder out=new StringBuilder();
        for(int i=0;i<Math.min(limit,hits.size());i++){IndexedHit h=hits.get(i);if(out.length()>0)out.append("\n\n");
            String name=sharedRoot!=null&&h.path.startsWith(sharedRoot)?"shared/"+sharedRoot.relativize(h.path).toString().replace('\\','/'):h.path.getFileName().toString();
            out.append("[").append(name).append("] score=").append(String.format(Locale.ROOT,"%.2f",h.score));if(!h.source.isEmpty())out.append(" | 来源: ").append(h.source);out.append('\n').append(h.snippet);}
        out.append(sharedNotice());
        return ToolResult.success(out.toString());
    }
    /** 旧全量扫描路径（逐字保留，索引关闭/异常时的回退出口） */
    private ToolResult searchFullScan(Path root,String query,int limit)throws Exception{
        if(query==null||query.trim().isEmpty())return ToolResult.error("search 需要 query");
        limit=Math.max(1,Math.min(limit,30)); Set<String> terms=terms(query); List<Hit> hits=new ArrayList<Hit>();
        List<Path> all=files(root); all.addAll(sharedFiles()); Path sharedRoot=sharedRoot();
        for(Path p:all){
            String content=TextFiles.decode(Files.readAllBytes(p)).text, lower=content.toLowerCase(Locale.ROOT); int score=0,first=-1;
            for(String term:terms){int at=lower.indexOf(term);if(at>=0){score+=term.length()>=2?3:1;if(first<0||at<first)first=at;}}
            if(lower.contains(query.toLowerCase(Locale.ROOT))){score+=20;first=lower.indexOf(query.toLowerCase(Locale.ROOT));}
            if(score>0)hits.add(new Hit(p,score,snippet(content,first),sourceOf(content)));
        }
        Collections.sort(hits,new Comparator<Hit>(){@Override public int compare(Hit a,Hit b){return Integer.compare(b.score,a.score);}});
        if(hits.isEmpty())return ToolResult.success("未找到相关知识"+sharedNotice());
        StringBuilder out=new StringBuilder();
        for(int i=0;i<Math.min(limit,hits.size());i++){Hit h=hits.get(i);if(out.length()>0)out.append("\n\n");
            String name=sharedRoot!=null&&h.path.startsWith(sharedRoot)?"shared/"+sharedRoot.relativize(h.path).toString().replace('\\','/'):h.path.getFileName().toString();
            out.append("[").append(name).append("] score=").append(h.score);if(!h.source.isEmpty())out.append(" | 来源: ").append(h.source);out.append('\n').append(h.snippet);}
        out.append(sharedNotice());
        return ToolResult.success(out.toString());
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
    private static final class Hit{final Path path;final int score;final String snippet;final String source;Hit(Path p,int s,String n,String source){path=p;score=s;snippet=n;this.source=source;}}
    private static final class IndexedHit{final Path path;final double score;final String snippet;final String source;IndexedHit(Path p,double s,String n,String source){path=p;score=s;snippet=n;this.source=source;}}
    private KnowledgeIndex cachedIndex; private Path cachedIndexFile;
}
