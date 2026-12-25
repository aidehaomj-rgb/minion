package com.minion.core.tools.skills;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillManager;
import com.minion.core.tools.AtomicFiles;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Local skill lifecycle management. Changes take effect in a newly created session. */
public final class SkillAdminTool implements Tool {
    private static final long MAX_SKILL_BYTES = 10L * 1024 * 1024;
    /** 按小节一次最多追加多少字符（技能正文是说明文字，不是数据 dump） */
    static final int MAX_SECTION_CHARS = 100000;
    /**
     * update 带 section 时按小节追加（2026-12-25 对标优化 P2-2）：开关是 tools.json 的 browser.skillAdminAppendEnabled，出厂 true。
     * 这个工具在装配时拿不到配置实例，读的是这里的静态副本（BrowserConfig 同步过来）；关着的时候带了 section 直接拒绝，不悄悄改成整篇覆盖
     */
    public static volatile boolean appendEnabled = true;
    private final Path root;
    private final Workspace workspace;
    private final Path history;
    /** 技能集变化后的回调（装配方用它让会话的技能快照缓存失效）；null = 不通知 */
    private final Runnable onChanged;

    public SkillAdminTool(String skillsDir, Workspace workspace) { this(skillsDir, workspace, null); }
    public SkillAdminTool(String skillsDir, Workspace workspace, Runnable onChanged) {
        this.root = Paths.get(skillsDir).toAbsolutePath().normalize(); this.workspace = workspace;
        this.history = root.resolveSibling(root.getFileName().toString() + ".history");
        this.onChanged = onChanged;
    }
    @Override public String name() { return "SkillAdmin"; }
    @Override public String description() {
        return "本地技能管理与流程封装：capture保存已验证流程和assets；list/read/validate/audit检查；create/update/enable/disable/import变更；export导出带SHA-256清单ZIP；history/rollback回退修改前版本；golden保存结构化金样例（不自动运行模型评测）。新技能在新建会话后生效";
    }
    @Override public JsonObject schema() {
        JsonObject schema=SchemaGenerator.objectSchema("技能管理、导入导出、版本回退与金样例",
                new String[]{"action","name","description","content","section","path","resourcePaths","outputPath","version","data"},new String[]{"action"});
        JsonObject properties=schema.getAsJsonObject("properties");
        properties.getAsJsonObject("data").addProperty("description",
                "golden:{cases:[{name,input,expectedContains:[必出现的文字],requiredTools:[可选工具名]}]}");
        properties.getAsJsonObject("section").addProperty("description","update：追加到该小节末尾");
        return schema;
    }
    @Override public boolean isHighRisk(JsonObject args) {
        String a=text(args,"action").toLowerCase(Locale.ROOT);
        return !("list".equals(a)||"read".equals(a)||"validate".equals(a)||"audit".equals(a)||"history".equals(a));
    }
    @Override public ToolResult execute(JsonObject args)throws Exception {
        String action=text(args,"action").toLowerCase(Locale.ROOT),name=safeName(text(args,"name"));Files.createDirectories(root);
        if("list".equals(action))return list();
        if("import".equals(action))return settled(importSkill(text(args,"path"),text(args,"name")));
        if(name.isEmpty())return ToolResult.error(action+" 缺少合法 name（请使用字母、数字、点、下划线或连字符）");
        Path dir=root.resolve(name),file=dir.resolve("SKILL.md"),disabled=dir.resolve("SKILL.md.disabled");
        if("read".equals(action))return Files.exists(file)?ToolResult.success(new String(Files.readAllBytes(file),StandardCharsets.UTF_8)):ToolResult.error("技能不存在或已禁用: "+name);
        if("validate".equals(action))return validate(name,dir,false);
        if("audit".equals(action))return validate(name,dir,true);
        if("history".equals(action))return history(name);
        if("export".equals(action))return export(name,dir,text(args,"outputPath"));
        if("rollback".equals(action))return settled(rollback(name,text(args,"version")));
        if("create".equals(action)||"update".equals(action)||"capture".equals(action))
            return settled(save(action,name,dir,file,disabled,args));
        if("golden".equals(action))return golden(name,dir,text(args,"data"));
        if("disable".equals(action)){
            if(!Files.exists(file))return ToolResult.error("技能不存在或已禁用: "+name);
            String version=backup(name,dir,"disable");Files.move(file,disabled,StandardCopyOption.REPLACE_EXISTING);
            return settled(ToolResult.success("已禁用: "+name+"（新建会话后生效）；备份版本: "+version));
        }
        if("enable".equals(action)){
            if(!Files.exists(disabled))return ToolResult.error("未找到已禁用技能: "+name);
            String version=backup(name,dir,"enable");Files.move(disabled,file,StandardCopyOption.REPLACE_EXISTING);
            return settled(ToolResult.success("已启用: "+name+"（新建会话后生效）；备份版本: "+version));
        }
        return ToolResult.error("未知 action（支持 capture/list/read/validate/audit/create/update/enable/disable/import/export/history/rollback/golden）");
    }

    /** 改动技能集的操作成功后通知装配方（会话的技能快照缓存随之失效，新建会话立即看到变化） */
    private ToolResult settled(ToolResult result){if(result.ok)changed();return result;}
    private void changed(){if(onChanged!=null)try{onChanged.run();}catch(RuntimeException ignored){/* 失效回调失败不影响已完成的保存*/}}

    private ToolResult list()throws Exception {
        List<Skill> skills=new SkillManager(root.toString()).scan();StringBuilder out=new StringBuilder("外部技能（").append(skills.size()).append("）：");
        for(Skill skill:skills)out.append('\n').append("- ").append(skill.hint()).append("  ").append(skill.file);
        try(Stream<Path> stream=Files.walk(root,2)){stream.filter(p->p.getFileName().toString().equals("SKILL.md.disabled")).forEach(p->out.append('\n').append("- [disabled] ").append(p.getParent().getFileName()));}
        return ToolResult.success(out.toString());
    }
    private ToolResult save(String action,String name,Path dir,Path file,Path disabled,JsonObject args)throws Exception {
        if(("create".equals(action)||"capture".equals(action))&&Files.exists(file))return ToolResult.error("技能已存在: "+name+"；如需覆盖请使用 update");
        String content=text(args,"content");if(content.trim().isEmpty())return ToolResult.error(action+" 缺少 content");
        String section=sectionOf(text(args,"section"));
        if(!section.isEmpty())return appendSection(action,name,dir,file,section,content);
        String description=text(args,"description").replace("\n"," ").trim();
        if("capture".equals(action)&&description.isEmpty())return ToolResult.error("capture 缺少 description（必须说明以后何时调用）");
        List<Path> resources=resourcePaths(text(args,"resourcePaths"));String version=Files.exists(dir)?backup(name,dir,action):"";
        Files.createDirectories(dir);
        // 更新已有技能：原 frontmatter 里本次没传的键（when_to_use / paths / context / allowed-tools / version / agent / model …）
        // 逐字保留，只换 name 与 description；没传 description 就沿用原来的。
        // 以前 update 把整个 frontmatter 重写成只有 name 和 description，这些高级字段一改就丢。
        String existing=Files.isRegularFile(file)?new String(Files.readAllBytes(file),StandardCharsets.UTF_8):null;
        String frontmatter=existing!=null?frontmatterOf(existing):null;
        java.util.Map<String,String> replacements=new java.util.LinkedHashMap<String,String>();
        replacements.put("name",name);
        if(frontmatter==null||!description.isEmpty())
            replacements.put("description",description.isEmpty()?"本地自定义技能":description);
        String head=frontmatter==null?render(replacements):replaceTopLevelKeys(frontmatter,replacements);
        String body="---\n"+head+"---\n\n"+content.trim()+"\n";
        AtomicFiles.writeText(file,body,StandardCharsets.UTF_8);Files.deleteIfExists(disabled);int copied=copyResources(resources,dir.resolve("assets"));
        return ToolResult.success("已保存技能: "+file+(copied>0?"；已收录 "+copied+" 个资源文件":"")
                +(version.isEmpty()?"":"；修改前版本: "+version)+"。请用validate/audit校验，新建会话后生效");
    }
    /**
     * 按小节追加（2026-12-25 对标优化 P2-2）：content 接到「## section」小节的末尾；没有这个小节就在文件末尾新建。
     * frontmatter 和别的小节一个字节不动（只改正文里要动的那一处），照旧先备份到 history、再原子写回，回退走原来的 rollback
     */
    private ToolResult appendSection(String action,String name,Path dir,Path file,String section,String content)throws Exception {
        if(!appendEnabled)return ToolResult.error("按小节追加没有启用（browser.skillAdminAppendEnabled=false），没有保存；要整篇替换请去掉 section");
        if(!Files.isRegularFile(file))return ToolResult.error("按小节追加只能用在已有的技能上（"+name+" 还没有 SKILL.md）；新建请去掉 section");
        if(content.length()>MAX_SECTION_CHARS)return ToolResult.error("按小节一次最多追加 "+MAX_SECTION_CHARS+" 个字符（现在 "+content.length()+"）");
        String existing=new String(Files.readAllBytes(file),StandardCharsets.UTF_8);
        int bodyStart=bodyStartOf(existing);
        String body=existing.substring(bodyStart);
        boolean found=findSection(body,section)!=null;
        String updated=existing.substring(0,bodyStart)+appendToSection(body,section,content);
        long bytes=updated.getBytes(StandardCharsets.UTF_8).length;
        if(bytes>MAX_SKILL_BYTES)return ToolResult.error("追加后技能 SKILL.md 会超过 10MB 总上限（约 "+(bytes/1024/1024)+"MB），没有保存；请精简或另建技能");
        String version=backup(name,dir,action);
        AtomicFiles.writeText(file,updated,StandardCharsets.UTF_8);
        return ToolResult.success((found?"已追加到技能 "+name+" 的小节「"+section+"」: "
                :"技能 "+name+" 没有小节「"+section+"」，已在末尾新建并追加: ")+file
                +(version.isEmpty()?"":"；修改前版本: "+version)+"。frontmatter 和别的小节没有动；请用validate/audit校验，新建会话后生效");
    }
    /** frontmatter（连同定界符、可能带着的 BOM）到哪儿为止：正文第一个字符的下标。没有闭合的 frontmatter = 整个文件都算正文 */
    static int bodyStartOf(String text){
        boolean bom=text.startsWith("\uFEFF");
        String body=bom?text.substring(1):text;
        if(!body.startsWith("---"))return 0;
        int end=body.indexOf("\n---",3);
        if(end<0)return 0;
        int lineEnd=body.indexOf('\n',end+1);
        return lineEnd<0?text.length():(bom?lineEnd+2:lineEnd+1);
    }
    /** 模型给的小节名：去掉开头的 # 和首尾空白、只取第一行、截到 80 个字符；剩下的是空的 = 没给 */
    static String sectionOf(String raw){
        if(raw==null)return "";
        String line=raw.split("\\r?\\n",2)[0].trim();
        while(line.startsWith("#"))line=line.substring(1);
        line=line.replaceAll("\\s+#+\\s*$","").trim();
        return line.length()>80?line.substring(0,80).trim():line;
    }
    /**
     * 把 content 接到「section」小节的末尾：小节从标题行起到下一个级别不比它低的标题为止（代码块里的 # 不算）。
     * 接在正文最后一行后面、空一行；标题和小节之间原有的空行留在新内容之后。没有这个小节就在文件末尾新建。行尾跟着原文件（CRLF / LF）
     */
    static String appendToSection(String body,String section,String content){
        String newline=body.contains("\r\n")?"\r\n":"\n";
        String[] lines=body.split("\n",-1);
        String text=content.replace("\r\n","\n").replace('\r','\n').trim();
        StringBuilder out=new StringBuilder();
        int[] found=findSection(body,section);
        if(found==null){
            out.append(body);
            if(!body.isEmpty()&&!body.endsWith("\n"))out.append(newline);
            out.append(newline).append("## ").append(section).append(newline).append(newline).append(text.replace("\n",newline)).append(newline);
            return out.toString();
        }
        int heading=found[0],end=found[2],last=heading;
        for(int i=heading+1;i<end;i++)if(!lines[i].replace("\r","").trim().isEmpty())last=i;
        out.append(String.join("\n",java.util.Arrays.asList(lines).subList(0,last+1)));
        out.append('\n').append(newline).append(text.replace("\n",newline)).append(newline);
        if(last+1<lines.length)out.append(String.join("\n",java.util.Arrays.asList(lines).subList(last+1,lines.length)));
        return out.toString();
    }
    /** 标题为 section 的小节：{标题行的行号, 级别, 小节结束的行号（不含）}；没有 = null。只认 ATX 标题，代码块（``` / ~~~）里的不算；标题不分大小写 */
    static int[] findSection(String body,String section){
        String[] lines=body.split("\n",-1);
        boolean fenced=false;char fenceChar=0;
        for(int i=0;i<lines.length;i++){
            String line=lines[i].replace("\r","").trim();
            if(line.startsWith("```")||line.startsWith("~~~")){
                char c=line.charAt(0);
                if(!fenced){fenced=true;fenceChar=c;}else if(c==fenceChar)fenced=false;
                continue;
            }
            if(fenced||headingLevel(line)==0||!headingTitle(line).equalsIgnoreCase(section))continue;
            int end=lines.length;boolean inFence=false;char open=0;
            for(int j=i+1;j<lines.length;j++){
                String next=lines[j].replace("\r","").trim();
                if(next.startsWith("```")||next.startsWith("~~~")){
                    char c=next.charAt(0);
                    if(!inFence){inFence=true;open=c;}else if(c==open)inFence=false;
                    continue;
                }
                int level=inFence?0:headingLevel(next);
                if(level>0&&level<=headingLevel(line)){end=j;break;}
            }
            return new int[]{i,headingLevel(line),end};
        }
        return null;
    }
    private static int headingLevel(String line){
        int n=0;
        while(n<line.length()&&line.charAt(n)=='#')n++;
        if(n==0||n>6)return 0;
        return line.length()==n||line.charAt(n)==' '||line.charAt(n)=='\t'?n:0;
    }
    private static String headingTitle(String line){
        return line.substring(headingLevel(line)).trim().replaceAll("\\s+#+\\s*$","").trim();
    }
    /** 文件开头两个 --- 之间的 frontmatter 文本（不含定界符，统一成 \n）；没有闭合的 frontmatter 返回 null。
     *  带 UTF-8 BOM 的文件先去掉 BOM：否则会被当成「没有 frontmatter」，update 把其余的键全冲掉。
     *  CRLF 文件最后一个键后面会剩一个裸 \r（它夹在 \n 和 --- 之间），不去掉的话值里带着回车 */
    static String frontmatterOf(String text){
        if(text==null)return null;
        String body=text.startsWith("\uFEFF")?text.substring(1):text;
        if(!body.startsWith("---"))return null;
        int end=body.indexOf("\n---",3);
        return end<0?null:body.substring(3,end).replace("\r\n","\n").replace("\r","\n");
    }
    private static String render(java.util.Map<String,String> entries){
        StringBuilder out=new StringBuilder();
        for(java.util.Map.Entry<String,String> e:entries.entrySet())out.append(e.getKey()).append(": ").append(yamlScalar(e.getValue())).append('\n');
        return out.toString();
    }
    /**
     * 把 frontmatter 里的顶层键换成给定值；其余行（注释、未知键、嵌套结构、顺序）逐字保留，
     * 被换掉的键原来的续行 / 列表项 / 块标量一并换掉。frontmatter 里没有的键追加在末尾。
     */
    static String replaceTopLevelKeys(String frontmatter,java.util.Map<String,String> replacements){
        String[] lines=frontmatter.replace("\r\n","\n").split("\n",-1);
        List<String> out=new ArrayList<String>();java.util.Set<String> written=new java.util.HashSet<String>();
        int i=0;
        while(i<lines.length&&lines[i].trim().isEmpty())i++;   // 开头的 --- 之后那个换行
        for(;i<lines.length;i++){
            String key=topLevelKey(lines[i]);
            if(key!=null&&replacements.containsKey(key)){
                out.add(key+": "+yamlScalar(replacements.get(key)));written.add(key);
                int j=i+1;   // 跳过原块的缩进续行；块尾的空行是条目间的分隔，留在外面
                while(j<lines.length&&(indented(lines[j])||lines[j].trim().isEmpty()))j++;
                while(j>i+1&&lines[j-1].trim().isEmpty())j--;
                i=j-1;continue;
            }
            out.add(lines[i]);
        }
        for(java.util.Map.Entry<String,String> e:replacements.entrySet())
            if(!written.contains(e.getKey())){out.add(e.getKey()+": "+yamlScalar(e.getValue()));written.add(e.getKey());}
        while(!out.isEmpty()&&out.get(out.size()-1).trim().isEmpty())out.remove(out.size()-1);
        StringBuilder result=new StringBuilder();
        for(String line:out)result.append(line).append('\n');
        return result.toString();
    }
    /** frontmatter 里的一行是不是顶层键（`name: x`）；缩进的续行、列表项、注释都返回 null */
    private static String topLevelKey(String line){
        if(line.isEmpty()||line.charAt(0)==' '||line.charAt(0)=='\t'||line.charAt(0)=='#'||line.charAt(0)=='-')return null;
        int colon=line.indexOf(':');
        if(colon<=0)return null;
        String after=line.substring(colon+1);
        if(!after.isEmpty()&&after.charAt(0)!=' ')return null;   // 冒号后必须跟空格或行尾，排除 "a:b" 这类
        String key=line.substring(0,colon).trim();
        return key.isEmpty()||key.contains(" ")||key.contains("\t")?null:key;
    }
    private static boolean indented(String line){return line.startsWith(" ")||line.startsWith("\t");}
    /** 单个字符串的 YAML 写法（SnakeYAML 负责引号与转义：含冒号、#、前后空格的一律加引号）。
     *  不折行：默认到 80 列就折，而单独 dump 一个字符串时续行是顶格的，放进 frontmatter 就成了不合法的 YAML，
     *  下次扫描整份技能的高级字段全丢 */
    private static String yamlScalar(String value){
        org.yaml.snakeyaml.DumperOptions options=new org.yaml.snakeyaml.DumperOptions();
        options.setSplitLines(false);
        String dumped=new org.yaml.snakeyaml.Yaml(options).dump(value==null?"":value);
        int end=dumped.indexOf("\n...\n");
        return end>=0?dumped.substring(0,end):dumped.trim();
    }
    private ToolResult validate(String name,Path dir,boolean audit)throws Exception {
        Path file=Files.exists(dir.resolve("SKILL.md"))?dir.resolve("SKILL.md"):dir.resolve("SKILL.md.disabled");
        if(!Files.exists(file))return ToolResult.error("技能不存在: "+name);
        String body=new String(Files.readAllBytes(file),StandardCharsets.UTF_8);
        boolean valid=body.startsWith("---")&&body.contains("\n---")&&body.contains("description:");
        if(!valid)return ToolResult.error("格式不完整：需要YAML frontmatter和description");
        List<Path> files=inspectTree(dir);JsonObject golden=readGolden(dir);
        if(!audit)return ToolResult.success("格式有效: "+file+"；资源文件 "+files.size()+" 个"+(golden==null?"":"；金样例 "+golden.getAsJsonArray("cases").size()+" 例"));
        JsonArray hashes=new JsonArray(),warnings=new JsonArray();
        for(Path filePath:files){JsonObject item=new JsonObject();item.addProperty("path",dir.relativize(filePath).toString().replace('\\','/'));
            item.addProperty("size",Files.size(filePath));item.addProperty("sha256",sha256(filePath));hashes.add(item);
            if(filePath.getFileName().toString().toLowerCase(Locale.ROOT).matches(".*\\.(env|pem|key|p12|pfx)"))warnings.add("疑似敏感文件: "+filePath.getFileName());
        }
        if(body.matches("(?is).*(-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----|api[_-]?key\\s*[:=]\\s*[^\\s]+|password\\s*[:=]\\s*[^\\s]+).*"))
            warnings.add("正文可能含密钥/密码字样，请人工确认；正则检查不保证发现全部秘密");
        JsonObject report=new JsonObject();report.addProperty("name",name);report.addProperty("status",warnings.size()==0?"passed":"review");
        report.addProperty("files",files.size());report.addProperty("goldenCases",golden==null?0:golden.getAsJsonArray("cases").size());
        report.add("hashes",hashes);report.add("warnings",warnings);return ToolResult.success(report.toString());
    }
    private ToolResult golden(String name,Path dir,String raw)throws Exception {
        if(!Files.isDirectory(dir))return ToolResult.error("技能不存在: "+name);
        JsonObject value=parseGolden(raw);String version=backup(name,dir,"golden");
        AtomicFiles.writeText(dir.resolve("golden.json"),value.toString(),StandardCharsets.UTF_8);
        return ToolResult.success("已保存 "+value.getAsJsonArray("cases").size()+" 个金样例： "+dir.resolve("golden.json")
                +"\n修改前版本: "+version+"\n仅保存和校验，尚未运行模型评测；expectedContains可用于后续回归核对。");
    }
    private JsonObject readGolden(Path dir)throws Exception {
        Path file=dir.resolve("golden.json");if(!Files.exists(file))return null;
        return parseGolden(new String(Files.readAllBytes(file),StandardCharsets.UTF_8));
    }
    private JsonObject parseGolden(String raw) {
        JsonObject value=new Gson().fromJson(raw,JsonObject.class);
        if(value==null||!value.has("cases")||!value.get("cases").isJsonArray())throw new IllegalArgumentException("golden需要cases数组");
        JsonArray cases=value.getAsJsonArray("cases");if(cases.size()<1||cases.size()>100)throw new IllegalArgumentException("金样例每次限1到100例");
        java.util.HashSet<String> names=new java.util.HashSet<String>();
        for(JsonElement element:cases){
            if(!element.isJsonObject())throw new IllegalArgumentException("金样例每项须为对象");JsonObject item=element.getAsJsonObject();
            String name=text(item,"name").trim(),input=text(item,"input");if(name.isEmpty()||name.length()>80||input.isEmpty()||input.length()>100000)throw new IllegalArgumentException("金样例name/input非法");
            if(!names.add(name))throw new IllegalArgumentException("金样例name重复: "+name);
            if(!item.has("expectedContains")||!item.get("expectedContains").isJsonArray()||item.getAsJsonArray("expectedContains").size()<1)
                throw new IllegalArgumentException("每个金样例须含expectedContains非空数组");
            for(JsonElement expected:item.getAsJsonArray("expectedContains"))if(expected.getAsString().isEmpty()||expected.getAsString().length()>10000)throw new IllegalArgumentException("expectedContains文字非法");
        }
        return value;
    }
    private ToolResult export(String name,Path dir,String raw)throws Exception {
        Path file=dir.resolve("SKILL.md");if(!Files.isRegularFile(file))return ToolResult.error("只能导出已启用且含SKILL.md的技能: "+name);
        if(raw.trim().isEmpty())return ToolResult.error("export需要工作区内新outputPath .zip");Path output=resolve(raw);
        if(!PathsGuard.inside(workspace.workDir(),output)||!output.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))return ToolResult.error("导出须为工作区内.zip");
        if(Files.exists(output))return ToolResult.error("导出文件已存在，不覆盖: "+output);if(output.getParent()!=null)Files.createDirectories(output.getParent());
        List<Path> files=inspectTree(dir);JsonObject manifest=new JsonObject();manifest.addProperty("format","minion-skill-v1");manifest.addProperty("name",name);
        manifest.addProperty("exportedAt",new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ").format(new Date()));JsonArray entries=new JsonArray();
        for(Path source:files){JsonObject item=new JsonObject();item.addProperty("path",dir.relativize(source).toString().replace('\\','/'));
            item.addProperty("size",Files.size(source));item.addProperty("sha256",sha256(source));entries.add(item);}manifest.add("files",entries);
        Path stage=Files.createTempFile(output.getParent(),".skill-export-",".zip");
        try{
            OutputStream fileOut=Files.newOutputStream(stage);ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(fileOut),StandardCharsets.UTF_8);
            try{
                zip.putNextEntry(new ZipEntry("skill-manifest.json"));zip.write(manifest.toString().getBytes(StandardCharsets.UTF_8));zip.closeEntry();
                for(Path source:files){zip.putNextEntry(new ZipEntry(dir.relativize(source).toString().replace('\\','/')));Files.copy(source,zip);zip.closeEntry();}
            }finally{zip.close();}move(stage,output);
        }finally{Files.deleteIfExists(stage);}
        return ToolResult.success("技能已导出："+files.size()+" 个文件，SHA-256="+sha256(output)+"\n"+output);
    }
    private ToolResult importSkill(String raw,String requested)throws Exception {
        if(raw.trim().isEmpty())return ToolResult.error("import 缺少工作区内 path");Path source=resolve(raw);
        ToolResult guard=PathsGuard.errorIfOutside(workspace.workDir(),source);if(guard!=null)return guard;
        if(!Files.exists(source,LinkOption.NOFOLLOW_LINKS))return ToolResult.error("导入路径不存在: "+source);
        Path temporary=null;try{
            Path importDir=source;boolean archive=Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS)
                    &&source.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip");
            String defaultName=Files.isDirectory(source,LinkOption.NOFOLLOW_LINKS)?source.getFileName().toString():source.getParent().getFileName().toString();
            if(archive){
                temporary=Files.createTempDirectory(root.getParent(),".skill-unpack-");unzip(source,temporary);importDir=temporary;
                Path manifest=temporary.resolve("skill-manifest.json");if(Files.isRegularFile(manifest))defaultName=text(readJson(manifest),"name");
            }else if(Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS)){
                temporary=Files.createTempDirectory(root.getParent(),".skill-single-");Files.copy(source,temporary.resolve("SKILL.md"));importDir=temporary;
            }
            Path sourceDir=importDir,skillFile=sourceDir.resolve("SKILL.md");
            if(!Files.isDirectory(sourceDir,LinkOption.NOFOLLOW_LINKS)||!Files.isRegularFile(skillFile,LinkOption.NOFOLLOW_LINKS))
                return ToolResult.error("未找到根目录SKILL.md；导出包应直接包含SKILL.md");
            String name=safeName(requested);if(name.isEmpty())name=safeName(defaultName);
            if(name.isEmpty())return ToolResult.error("无法确定技能名，请显式提供name");
            List<Path> files=inspectTree(sourceDir);String body=new String(Files.readAllBytes(skillFile),StandardCharsets.UTF_8);
            if(!body.startsWith("---")||!body.contains("\n---")||!body.contains("description:"))return ToolResult.error("SKILL.md frontmatter无效，未导入");
            verifyManifest(sourceDir,files);
            String version=Files.exists(root.resolve(name))?backup(name,root.resolve(name),"import"):"";install(sourceDir,root.resolve(name));
            return ToolResult.success("已导入技能及配套资源: "+name+"（"+files.size()+"个文件）"+(version.isEmpty()?"":"；旧版本: "+version)+"。请audit后新建会话使用");
        }finally{if(temporary!=null)deleteTree(temporary);}
    }
    private ToolResult history(String name)throws Exception {
        Path base=history.resolve(name);if(!Files.isDirectory(base))return ToolResult.success("暂无历史版本: "+name);
        List<Path> versions=new ArrayList<Path>();try(java.nio.file.DirectoryStream<Path> stream=Files.newDirectoryStream(base)){for(Path path:stream)if(Files.isDirectory(path))versions.add(path);}
        Collections.sort(versions,Comparator.reverseOrder());StringBuilder out=new StringBuilder("技能 ").append(name).append(" 历史版本：");
        for(Path version:versions){JsonObject meta=readJson(version.resolve("version.json"));out.append("\n- ").append(version.getFileName()).append("  ")
                .append(text(meta,"createdAt")).append("  ").append(text(meta,"reason"));}return ToolResult.success(out.toString());
    }
    private ToolResult rollback(String name,String version)throws Exception {
        Path base=history.resolve(name).normalize();if(!base.startsWith(history.normalize())||!Files.isDirectory(base))return ToolResult.error("没有可回退历史: "+name);
        Path selected=null;
        if(version!=null&&!version.trim().isEmpty()){
            String safeVer=safeName(version);
            if(safeVer.isEmpty())return ToolResult.error("版本号非法: "+version);
            selected=base.resolve(safeVer).normalize();
            if(!selected.startsWith(base)||selected.equals(base))return ToolResult.error("版本号越界: "+version);
        }
        if(selected==null){List<Path> versions=new ArrayList<Path>();try(java.nio.file.DirectoryStream<Path> stream=Files.newDirectoryStream(base)){for(Path path:stream)if(Files.isDirectory(path))versions.add(path);}
            if(versions.isEmpty())return ToolResult.error("没有可回退历史: "+name);selected=Collections.max(versions);}
        Path snapshot=selected.resolve("snapshot");if(!Files.isDirectory(snapshot)||!Files.isRegularFile(snapshot.resolve("SKILL.md"))&&!Files.isRegularFile(snapshot.resolve("SKILL.md.disabled")))
            return ToolResult.error("历史快照无效: "+selected);
        inspectTree(snapshot);String previous=Files.exists(root.resolve(name))?backup(name,root.resolve(name),"rollback"):"";
        install(snapshot,root.resolve(name));return ToolResult.success("已回退 "+name+" 到版本 "+selected.getFileName()+"；回退前版本: "+previous+"。新建会话后生效");
    }
    private String backup(String name,Path dir,String reason)throws Exception {
        if(!Files.exists(dir))return "";String id=new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date())+"-"+UUID.randomUUID().toString().substring(0,8);
        Path target=history.resolve(name).resolve(id),snapshot=target.resolve("snapshot");Files.createDirectories(snapshot);copyTree(dir,snapshot);
        JsonObject meta=new JsonObject();meta.addProperty("name",name);meta.addProperty("reason",reason);meta.addProperty("createdAt",new Date().toString());
        Path skill=snapshot.resolve("SKILL.md");if(!Files.exists(skill))skill=snapshot.resolve("SKILL.md.disabled");meta.addProperty("skillSha256",sha256(skill));
        AtomicFiles.writeText(target.resolve("version.json"),meta.toString(),StandardCharsets.UTF_8);return id;
    }
    private void install(Path source,Path target)throws Exception {
        Path normalizedRoot=root.toAbsolutePath().normalize(),normalizedTarget=target.toAbsolutePath().normalize();
        if(!normalizedTarget.startsWith(normalizedRoot)||normalizedTarget.equals(normalizedRoot))
            throw new IllegalArgumentException("技能安装目标越界: "+target);
        Files.createDirectories(root);Path stage=Files.createTempDirectory(root,".skill-install-");Path retired=null;
        try{
            copyTree(source,stage);
            if(Files.exists(target)){retired=root.getParent().resolve(".skill-old-"+UUID.randomUUID().toString());move(target,retired);}
            try{move(stage,target);}catch(Exception failure){if(retired!=null&&Files.exists(retired)&&!Files.exists(target))move(retired,target);throw failure;}
            if(retired!=null)deleteTree(retired);
        }finally{if(Files.exists(stage))deleteTree(stage);if(retired!=null&&Files.exists(retired)&&Files.exists(target))deleteTree(retired);}
    }
    private List<Path> resourcePaths(String raw) {
        List<Path> resources=new ArrayList<Path>();if(raw==null||raw.trim().isEmpty())return resources;
        for(String item:raw.split(";")){if(item.trim().isEmpty())continue;Path source=workspace.cwd().resolve(item.trim()).normalize().toAbsolutePath();
            ToolResult guard=PathsGuard.errorIfOutside(workspace.workDir(),source);if(guard!=null)throw new IllegalArgumentException(guard.output);
            if(!Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("资源文件不存在或为符号链接: "+item);resources.add(source);}return resources;
    }
    private int copyResources(List<Path> resources,Path assets)throws Exception {
        int count=0;for(Path source:resources){Files.createDirectories(assets);Files.copy(source,assets.resolve(source.getFileName().toString()),StandardCopyOption.REPLACE_EXISTING);count++;}return count;
    }
    private List<Path> inspectTree(Path dir)throws Exception {
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(dir))throw new IllegalArgumentException("技能目录无效或含符号链接: "+dir);
        List<Path> files=new ArrayList<Path>();long total=0;try(Stream<Path> stream=Files.walk(dir)){
            for(java.util.Iterator<Path> it=stream.iterator();it.hasNext();){Path path=it.next();if(Files.isSymbolicLink(path))throw new IllegalArgumentException("技能目录拒绝符号链接: "+path);
                if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)){files.add(path);total+=Files.size(path);if(files.size()>200||total>MAX_SKILL_BYTES)throw new IllegalArgumentException("技能超过200文件或10MB");}
            }}return files;
    }
    private void verifyManifest(Path dir,List<Path> files)throws Exception {
        Path manifestFile=dir.resolve("skill-manifest.json");if(!Files.exists(manifestFile))return;JsonObject manifest=readJson(manifestFile);
        if(!"minion-skill-v1".equals(text(manifest,"format")))throw new IllegalArgumentException("技能包manifest格式不支持");
        java.util.HashSet<Path> expected=new java.util.HashSet<Path>();
        for(JsonElement element:manifest.getAsJsonArray("files")){JsonObject item=element.getAsJsonObject();String name=text(item,"path");Path file=dir.resolve(name).normalize();
            if(!file.startsWith(dir)||!expected.add(file)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||!text(item,"sha256").equals(sha256(file)))throw new IllegalArgumentException("技能包完整性校验失败: "+name);}
        for(Path file:files)if(!file.equals(manifestFile)&&!expected.contains(file))throw new IllegalArgumentException("技能包含清单外文件，未导入: "+dir.relativize(file));
    }
    private void unzip(Path source,Path target)throws Exception {
        long total=0;int count=0;java.util.HashSet<String> names=new java.util.HashSet<String>();ZipFile zip=new ZipFile(source.toFile(),StandardCharsets.UTF_8);
        try{java.util.Enumeration<? extends ZipEntry> entries=zip.entries();while(entries.hasMoreElements()){
            ZipEntry entry=entries.nextElement();String name=entry.getName();if(++count>200||name.indexOf('\\')>=0||name.startsWith("/")||name.matches("^[A-Za-z]:.*"))throw new IllegalArgumentException("技能ZIP条目非法: "+name);
            Path out=target.resolve(name).normalize();if(!out.startsWith(target)||out.equals(target)||name.contains("../")||name.equals("..")||!names.add(name.toLowerCase(Locale.ROOT)))throw new IllegalArgumentException("技能ZIP路径穿越或重复: "+name);
            if(entry.isDirectory()){Files.createDirectories(out);continue;}if(out.getParent()!=null)Files.createDirectories(out.getParent());
            try(InputStream in=new BufferedInputStream(zip.getInputStream(entry));
                OutputStream fileOut=new BufferedOutputStream(Files.newOutputStream(out))){byte[] buffer=new byte[8192];int read;
                while((read=in.read(buffer))!=-1){total+=read;if(total>MAX_SKILL_BYTES)throw new IllegalArgumentException("技能ZIP展开超过10MB");fileOut.write(buffer,0,read);}}
        }}finally{zip.close();}
    }
    private static void copyTree(Path source,Path target)throws Exception {
        try(Stream<Path> stream=Files.walk(source)){for(java.util.Iterator<Path> it=stream.iterator();it.hasNext();){Path path=it.next();
            if(Files.isSymbolicLink(path))throw new IllegalArgumentException("拒绝复制符号链接: "+path);Path dest=target.resolve(source.relativize(path));
            if(Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS))Files.createDirectories(dest);else if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)){
                if(dest.getParent()!=null)Files.createDirectories(dest.getParent());Files.copy(path,dest,StandardCopyOption.REPLACE_EXISTING);}
        }}
    }
    private static void deleteTree(Path root)throws Exception {if(!Files.exists(root))return;try(Stream<Path> stream=Files.walk(root)){
        for(java.util.Iterator<Path> it=stream.sorted(Comparator.reverseOrder()).iterator();it.hasNext();)Files.deleteIfExists(it.next());}}
    private static void move(Path source,Path target)throws Exception {try{Files.move(source,target,StandardCopyOption.ATOMIC_MOVE);}catch(AtomicMoveNotSupportedException e){Files.move(source,target);}}
    private static String sha256(Path file)throws Exception {MessageDigest digest=MessageDigest.getInstance("SHA-256");InputStream in=Files.newInputStream(file);try{byte[] buffer=new byte[8192];int read;while((read=in.read(buffer))!=-1)digest.update(buffer,0,read);}finally{in.close();}
        StringBuilder out=new StringBuilder();for(byte b:digest.digest())out.append(String.format(Locale.ROOT,"%02x",b&0xff));return out.toString();}
    private static JsonObject readJson(Path file)throws Exception {return new Gson().fromJson(new String(Files.readAllBytes(file),StandardCharsets.UTF_8),JsonObject.class);}
    private Path resolve(String raw){return PathsGuard.resolve(workspace.cwd().toString(),raw).toAbsolutePath().normalize();}
    private static String safeName(String value){String name=value==null?"":value.trim();return name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")&&!name.contains("..")?name:"";}
    private static String text(JsonObject object,String name){return object!=null&&object.has(name)&&!object.get(name).isJsonNull()?object.get(name).getAsString():"";}
}
