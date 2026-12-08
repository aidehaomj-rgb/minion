package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.tools.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.util.*;

/** App-local scheduler ledger. No service installation, catch-up backlog or automatic enabling. */
public final class LocalJobs {
    /** kind=file 最多往深处看这么多层 */
    public static final int MAX_WATCH_DEPTH=10;
    /** 扩展授权的来路只有一条：用户在「自动化」窗口里授予，并在确认卡上点过“允许” */
    static final String GRANTS_NEED_USER="扩展授权（只读数据库查询、内网站点检索、写交付目录）只能由用户在「自动化」窗口里逐项授予，并在确认卡上点过“允许”";
    /** 监听目录里最多这么多文件（各层加起来）；超了就不监听，免得每 10 秒扫一遍大目录 */
    static final int MAX_WATCH_FILES=2000;
    public static final class Job {
        public String id=UUID.randomUUID().toString(),title="",kind="timer",prompt="",modelFingerprint,watchDir="",status="disabled",lastFingerprint="";
        public boolean enabled;
        public int intervalMinutes=60;
        /** W14：kind=file 时往深处看几层（1 = 只看第一层） */
        public int watchDepth=1;
        /** W14：kind=cron 时的标准 5 字段时间表（分 时 日 月 周），如 0 9 * * 1-5 */
        public String cron="";
        /** W14：用户在工作台明确授予的扩展能力（{@link AutomationGrants}）；写交付目录时指定的项目内目录 */
        public List<String> grants=new ArrayList<String>();
        public String deliverDir="";
        public long lastRun;
        public List<String> allowedTools=new ArrayList<String>(Arrays.asList("Read","ViewImage","Glob","Grep","Knowledge"));
    }
    private static final Set<String> SAFE_TOOLS=new HashSet<String>(Arrays.asList("Read","ViewImage","Glob","Grep","Knowledge","Document","Excel"));
    private static boolean validTools(List<String> names){return names!=null&&!names.isEmpty()&&SAFE_TOOLS.containsAll(names)&&new HashSet<String>(names).size()==names.size();}
    private static final Gson G=new GsonBuilder().setPrettyPrinting().create();
    private final Workspace workspace;
    private final Path path;
    private List<Job> jobs;
    private final Map<String,Long> next=new HashMap<String,Long>(),stableAt=new HashMap<String,Long>();
    private final Map<String,String> seen=new HashMap<String,String>();
    private String active;
    public LocalJobs(Workspace w,Path root)throws IOException {workspace=w;path=root.resolve("jobs.json");guard();
        if(!Files.exists(path))jobs=new ArrayList<Job>();
        else try {
            Job[] parsed=G.fromJson(new String(Files.readAllBytes(path),StandardCharsets.UTF_8),Job[].class);
            if(parsed==null||parsed.length>10)throw new IllegalArgumentException("任务列表缺失或超过10项");
            jobs=new ArrayList<Job>(Arrays.asList(parsed));
            Set<String> ids=new HashSet<String>();
            for(Job j:jobs)if(j==null||j.id==null||!j.id.matches("[A-Za-z0-9-]+")||!ids.add(j.id)||fieldProblem(j)!=null)
                throw new IllegalArgumentException("任务字段缺失或非法");
        } catch(RuntimeException e) {throw new IOException("计划任务记录损坏；原文件未改动，请在工作台检查 jobs.json",e);}
        boolean changed=false;for(Job j:jobs)if("dispatched".equals(j.status)){j.enabled=false;j.status="paused: 上次执行状态未知，请人工检查";changed=true;}if(changed)save();}
    private void guard()throws IOException {if(!PathsGuard.inside(workspace.workDir(),path))throw new IOException("计划任务记录越界");}
    private void save()throws IOException {guard();AtomicFiles.writeText(path,G.toJson(jobs),StandardCharsets.UTF_8);}
    /** 字段是否自洽（加载、保存、启用都查这一处）：有问题返回原因，没有问题返回 null */
    static String fieldProblem(Job j){
        if(!Arrays.asList("timer","file","cron").contains(j.kind)||j.intervalMinutes<1||!validTools(j.allowedTools)
                ||j.prompt==null||j.prompt.trim().isEmpty()||j.prompt.length()>12000)return "检查任务名称、提示词、触发条件和只读工具";
        if("file".equals(j.kind)&&(j.watchDir==null||j.watchDir.trim().isEmpty()))return "请输入监听目录";
        if("file".equals(j.kind)&&(j.watchDepth<1||j.watchDepth>MAX_WATCH_DEPTH))return "监听深度要在 1-"+MAX_WATCH_DEPTH+" 之间";
        if("cron".equals(j.kind)){
            if(j.cron==null||j.cron.trim().isEmpty())return "请填 Cron 时间表（分 时 日 月 周，如 0 9 * * 1-5）";
            try{CronExpr.parse(j.cron);}catch(IllegalArgumentException bad){return "Cron 时间表不对: "+bad.getMessage();}
        }
        return AutomationGrants.problem(j.grants,j.deliverDir);
    }
    public synchronized String json(){return G.toJson(jobs);}
    public synchronized List<Job> snapshot(){
        return Arrays.asList(G.fromJson(G.toJson(jobs),Job[].class));
    }
    public synchronized void saveJob(String id, Job form, String fingerprint)throws IOException {saveJob(id,form,fingerprint,false);}
    /** 新增或修改一项任务（新增时 id 传 null）。带扩展授权的任务必须 grantsConfirmed=true——那是用户在确认卡上点过“允许”；
     *  模型经 Cron 工具建任务时没有人能确认，所以带授权的保存到不了这里 */
    public synchronized void saveJob(String id, Job form, String fingerprint, boolean grantsConfirmed)throws IOException {
        if(form==null)throw new IllegalArgumentException("任务不能为空");
        int index=id==null?-1:indexOf(id);
        if(id==null&&jobs.size()>=10)throw new IllegalArgumentException("每个会话最多 10 项自动化");
        if(id!=null&&id.equals(active))throw new IllegalStateException("任务运行中，完成后再编辑");
        if(!grantsConfirmed&&form.grants!=null&&!form.grants.isEmpty())throw new IllegalArgumentException(GRANTS_NEED_USER);
        Job job=normalized(id,index,form);
        job.modelFingerprint=fingerprint;
        List<Job> candidate=new ArrayList<Job>(jobs);
        if(index<0)candidate.add(job);else candidate.set(index,job);
        commit(candidate);reset(job.id);
    }
    /** 保存前的检查（不落盘；新增时 id 传 null）：存得下返回 null，否则返回原因。扩展授权要不要用户确认不归这里管，由调用方接着办 */
    public synchronized String problemWith(String id, Job form) {
        if(form==null)return "任务不能为空";
        try {
            int index=id==null?-1:indexOf(id);
            if(id==null&&jobs.size()>=10)throw new IllegalArgumentException("每个会话最多 10 项自动化");
            if(id!=null&&id.equals(active))throw new IllegalStateException("任务运行中，完成后再编辑");
            normalized(id,index,form);
            return null;
        } catch(IllegalArgumentException|IllegalStateException|IOException problem) { return problem.getMessage(); }
    }
    /** 把表单整理成正式记录：只留这种触发方式用得上的字段，顺带查字段自洽、监听目录、交付目录 */
    private Job normalized(String id,int index,Job form)throws IOException {
        Job job=new Job();
        if(id!=null){job.id=id;job.lastRun=jobs.get(index).lastRun;}
        job.title=form.title==null?"":form.title.trim();
        job.prompt=form.prompt==null?"":form.prompt.trim();
        job.kind=form.kind;
        job.cron="cron".equals(job.kind)&&form.cron!=null?form.cron.trim():"";
        job.intervalMinutes="cron".equals(job.kind)?60:form.intervalMinutes;
        job.watchDir="file".equals(job.kind)&&form.watchDir!=null?form.watchDir.trim():"";
        job.watchDepth="file".equals(job.kind)?form.watchDepth:1;
        job.grants=form.grants==null?new ArrayList<String>():new ArrayList<String>(form.grants);
        job.deliverDir=form.deliverDir==null?"":form.deliverDir.trim();
        job.allowedTools=form.allowedTools==null?new ArrayList<String>():new ArrayList<String>(form.allowedTools);
        if(job.title.length()>100)throw new IllegalArgumentException("任务名称最多 100 个字");
        String problem=fieldProblem(job);if(problem!=null)throw new IllegalArgumentException(problem);
        if("file".equals(job.kind))watchFingerprint(job.watchDir,job.watchDepth);
        if(AutomationGrants.has(job.grants,AutomationGrants.DELIVER))deliverDirectory(job.deliverDir);
        return job;
    }
    public synchronized void setEnabled(String id,boolean enabled,String fingerprint)throws IOException {
        int index=indexOf(id);Job job=copy(jobs.get(index));
        if(enabled&&id.equals(active))throw new IllegalStateException("任务正在运行");
        String problem=fieldProblem(job);if(problem!=null)throw new IllegalArgumentException(problem);
        if(enabled&&"file".equals(job.kind))watchFingerprint(job.watchDir,job.watchDepth);
        if(enabled&&AutomationGrants.has(job.grants,AutomationGrants.DELIVER))deliverDirectory(job.deliverDir);
        job.enabled=enabled;
        if(enabled)job.modelFingerprint=fingerprint;
        // Preserve the crash-recovery marker when pausing an in-flight job.
        if(!id.equals(active))job.status=enabled?"armed":"disabled";
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(index,job);
        commit(candidate);reset(id);
    }
    public synchronized void deleteJob(String id)throws IOException {
        if(id!=null&&id.equals(active))throw new IllegalStateException("任务运行中，完成后再删除");
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.remove(indexOf(id));
        commit(candidate);reset(id);
    }
    public synchronized void finish(String id,boolean succeeded)throws IOException {
        if(id==null||!id.equals(active))return;
        int index=indexOf(id);Job job=copy(jobs.get(index));
        job.status=succeeded?(job.enabled?"completed":"disabled"):"paused: 上次运行未完成，需人工处理";
        if(!succeeded)job.enabled=false;
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(index,job);
        commit(candidate);active=null;
    }
    private int indexOf(String id){
        for(int i=0;i<jobs.size();i++)if(Objects.equals(id,jobs.get(i).id))return i;
        throw new IllegalArgumentException("任务已不存在，请刷新列表");
    }
    private Job copy(Job j){return G.fromJson(G.toJson(j),Job.class);}
    private void reset(String id){next.remove(id);seen.remove(id);stableAt.remove(id);}
    private void commit(List<Job> candidate)throws IOException {
        List<Job> old=jobs;jobs=candidate;
        try{save();}catch(IOException e){jobs=old;throw e;}
    }
    public synchronized void configure(String json,String fingerprint)throws IOException {
        Job[] parsed=G.fromJson(json,Job[].class);if(parsed==null||parsed.length>10)throw new IllegalArgumentException("最多10个计划任务");Set<String> ids=new HashSet<String>();List<Job> candidate=new ArrayList<Job>();
        for(Job j:parsed){if(j.id==null)j.id=UUID.randomUUID().toString();if(!j.id.matches("[A-Za-z0-9-]+")||!ids.add(j.id))throw new IllegalArgumentException("任务ID非法/重复");
            // 整表导入没有用户逐项确认这一步：扩展授权只能在工作台里给
            if(j.grants!=null&&!j.grants.isEmpty())throw new IllegalArgumentException(GRANTS_NEED_USER);
            String problem=fieldProblem(j);if(problem!=null)throw new IllegalArgumentException("需要timer/file/cron、正整数分钟、非空提示词及只读工具列表："+problem);
            if("file".equals(j.kind))watchFingerprint(j.watchDir,j.watchDepth);j.modelFingerprint=fingerprint;j.enabled=false;j.status="disabled";j.lastRun=0;j.deliverDir="";candidate.add(j);}
        if(active!=null)throw new IllegalArgumentException("计划任务运行中，先暂停该任务");List<Job> old=jobs;jobs=candidate;try{save();}catch(IOException e){jobs=old;throw e;}next.clear();seen.clear();stableAt.clear();
    }
    public synchronized void enable(boolean enabled)throws IOException {
        List<Job> candidate=new ArrayList<Job>();
        for(Job original:jobs){Job j=copy(original);j.enabled=enabled;if(!j.id.equals(active))j.status=enabled?"armed":"disabled";candidate.add(j);}
        commit(candidate);next.clear();seen.clear();stableAt.clear();
    }
    /** Only one job per bound session; file changes need two stable scans over >=30 seconds. */
    public synchronized Job tick(long now,boolean busy,boolean lastSucceeded,String fingerprint)throws IOException {
        if(active!=null){if(busy)return null;finish(active,lastSucceeded);}
        if(busy)return null;
        for(Job j:jobs){if(!j.enabled)continue;if(!Objects.equals(j.modelFingerprint,fingerprint)){j.enabled=false;j.status="paused: 模型配置已改变";save();continue;}
            boolean due=false;
            if("timer".equals(j.kind)){if(!next.containsKey(j.id)){next.put(j.id,now+j.intervalMinutes*60000L);continue;}due=now>=next.get(j.id);}
            else if("cron".equals(j.kind)){
                // 标准 Cron（W14）：第一次见到它时只记下“下一次触发时刻”，不在启动那一刻补跑；时间表等不到日期就暂停
                if(!next.containsKey(j.id)){long fire=firstFire(j.cron,now);if(fire<0){j.enabled=false;j.status="paused: Cron 时间表等不到触发日期";save();continue;}next.put(j.id,fire);continue;}
                due=now>=next.get(j.id);
            }
            else {String current;try{current=watchFingerprint(j.watchDir,j.watchDepth);}catch(IOException e){j.enabled=false;j.status="paused: 监听目录不可访问";save();continue;}if(!seen.containsKey(j.id)){seen.put(j.id,current);j.lastFingerprint=current;save();continue;}
                if(!current.equals(seen.get(j.id))){seen.put(j.id,current);stableAt.put(j.id,now);continue;}
                due=!current.equals(j.lastFingerprint)&&stableAt.containsKey(j.id)&&now-stableAt.get(j.id)>=30000;}
            if(due){
                // 写交付目录的任务：目录没了就别跑（模型写不进去，只会得到一串失败）
                if(AutomationGrants.has(j.grants,AutomationGrants.DELIVER)){try{deliverDirectory(j.deliverDir);}catch(IOException gone){j.enabled=false;j.status="paused: 交付目录不可访问";save();continue;}}
                Job dispatched=copy(j);dispatched.lastRun=now;dispatched.status="dispatched";
                if("file".equals(j.kind))dispatched.lastFingerprint=seen.get(j.id);
                List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(indexOf(j.id),dispatched);
                commit(candidate);active=j.id;
                next.put(j.id,"cron".equals(j.kind)?CronExpr.nextAfter(j.cron,now):now+j.intervalMinutes*60000L);return copy(dispatched);
            }
        }return null;
    }
    /** 第一次见到一项 cron 任务（刚启用、刚启动）时它的“下一次”是哪一刻。正好落在触发的那一分钟里就算这一分钟：
     *  迟到一个 tick 照样跑（否则 9 点整启用 / 启动的任务，当天这一次会被算到明天）；过了那一分钟才来的不补——
     *  程序关着时错过的那些不追。永远等不到返回 -1 */
    static long firstFire(String cron,long now){
        long inside=CronExpr.nextAfter(cron,now-60000L);
        return inside>=0&&inside<=now?inside:CronExpr.nextAfter(cron,now);
    }
    private String watchFingerprint(String raw)throws IOException {return watchFingerprint(raw,1);}
    /** 监听目录的内容指纹。W14：按深度往里看（1 = 只看第一层，和以前一样）；条目带相对路径，防抖（稳定 30 秒）由 tick 负责 */
    String watchFingerprint(String raw,int depth)throws IOException {
        Path dir=PathsGuard.resolve(workspace.cwd().toString(),raw).toAbsolutePath().normalize();if(!(PathsGuard.inside(workspace.workDir(),dir)||PathsGuard.insideExtra(workspace,dir))||!Files.isDirectory(dir))throw new IOException("监听目录必须存在且已获项目授权");
        List<String> files=new ArrayList<String>();collect(dir,dir,Math.max(1,Math.min(depth,MAX_WATCH_DEPTH)),files);
        Collections.sort(files);return StopGate.digest(String.join("\n",files));
    }
    /** 逐层收文件：名字以 . 开头的不看（.git / .minion 之类）；符号链接一律当越界——它能把监听引到别处 */
    private static void collect(Path root,Path dir,int level,List<String> files)throws IOException {
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){
            for(Path p:stream){
                if(p.getFileName().toString().startsWith("."))continue;
                if(Files.isSymbolicLink(p))throw new IOException("监听文件链接越界");
                if(Files.isDirectory(p,java.nio.file.LinkOption.NOFOLLOW_LINKS)){if(level>1)collect(root,p,level-1,files);continue;}
                if(!Files.isRegularFile(p,java.nio.file.LinkOption.NOFOLLOW_LINKS))continue;
                if(files.size()>=MAX_WATCH_FILES)throw new IOException("监听目录超过"+MAX_WATCH_FILES+"文件，请缩小目录或减小监听深度");
                files.add(root.relativize(p).toString().replace('\\','/')+":"+Files.size(p)+":"+Files.getLastModifiedTime(p).toMillis());
            }
        }
    }
    /** 交付目录：必须已经存在、在项目之内（文档工具本来也写不到项目外面） */
    Path deliverDirectory(String raw)throws IOException {
        if(raw==null||raw.trim().isEmpty())throw new IOException("请填交付目录");
        Path dir=PathsGuard.resolve(workspace.cwd().toString(),raw).toAbsolutePath().normalize();
        if(!(PathsGuard.inside(workspace.workDir(),dir)||PathsGuard.insideExtra(workspace,dir))||!Files.isDirectory(dir))throw new IOException("交付目录必须存在且在项目之内");
        return dir;
    }
}
