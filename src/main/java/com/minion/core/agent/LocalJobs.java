package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.diagnostics.DiagnosticLog;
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
        /** 扩展授权的封条（{@link GrantSeal}），盖在整条任务定义上；没有扩展授权的记录不带 */
        public String grantsProof;
        public long lastRun;
        public List<String> allowedTools=new ArrayList<String>(Arrays.asList("Read","ViewImage","Glob","Grep","Knowledge"));
    }
    private static final Set<String> SAFE_TOOLS=new HashSet<String>(Arrays.asList("Read","ViewImage","Glob","Grep","Knowledge","Document","Excel"));
    private static boolean validTools(List<String> names){return names!=null&&!names.isEmpty()&&SAFE_TOOLS.containsAll(names)&&new HashSet<String>(names).size()==names.size();}
    private static final Gson G=new GsonBuilder().setPrettyPrinting().create();
    private final Workspace workspace;
    private final Path path;
    /** 这份账本属于哪个对话（封条里带着会话号：别的对话的账本里照抄一条带授权的记录也对不上） */
    private final String sessionId;
    /** 扩展授权的封条；null = 没有密钥的账本，认不了扩展授权（带授权的记录加载时收回，也存不了带授权的任务） */
    private final GrantSeal seal;
    private List<Job> jobs;
    private final Map<String,Long> next=new HashMap<String,Long>(),stableAt=new HashMap<String,Long>();
    private final Map<String,String> seen=new HashMap<String,String>();
    private String active;
    /** 不带封条的账本：只用于不涉及扩展授权的场合 */
    public LocalJobs(Workspace w,Path root)throws IOException {this(w,root,null);}
    /** 生产代码要传 seal：账本文件在工作区里，没有封条就分不出授权是用户点的还是模型自己写进去的（2026-12-10 审计 P1 #28） */
    public LocalJobs(Workspace w,Path root,GrantSeal seal)throws IOException {workspace=w;this.seal=seal;path=root.resolve("jobs.json");
        sessionId=root.getFileName()==null?"":root.getFileName().toString();guard();
        if(!Files.exists(path))jobs=new ArrayList<Job>();
        else try {
            Job[] parsed=G.fromJson(new String(Files.readAllBytes(path),StandardCharsets.UTF_8),Job[].class);
            if(parsed==null||parsed.length>10)throw new IllegalArgumentException("任务列表缺失或超过10项");
            jobs=new ArrayList<Job>(Arrays.asList(parsed));
            Set<String> ids=new HashSet<String>();
            for(Job j:jobs)if(j==null||j.id==null||!j.id.matches("[A-Za-z0-9-]+")||!ids.add(j.id)||fieldProblem(j)!=null)
                throw new IllegalArgumentException("任务字段缺失或非法");
        } catch(RuntimeException e) {throw new IOException("计划任务记录损坏；原文件未改动，请在工作台检查 jobs.json",e);}
        boolean changed=false;
        try {
            for(Job j:jobs){
                if("dispatched".equals(j.status)){j.enabled=false;j.status="paused: 上次执行状态未知，请人工检查";changed=true;}
                if(j.grants!=null&&!j.grants.isEmpty()&&revokeIfUnsealed(j))changed=true;
            }
        } catch(RuntimeException broken) {   // 这一段在“解析”的 try 之外：别的毛病也按记录损坏报，不让它变成一句空指针往外冒
            throw new IOException("计划任务记录损坏；原文件未改动，请在工作台检查 jobs.json",broken);
        }
        if(changed)save();
    }
    /** 带扩展授权的记录必须有对得上的封条。对不上（文件被改过，或者根本不是用户在确认卡上授的）就把授权收回、暂停等人重新授予；返回有没有收回 */
    private boolean revokeIfUnsealed(Job j)throws IOException {
        GrantSeal.Verdict verdict=seal==null?GrantSeal.Verdict.INVALID:seal.verify(sealedText(j),j.grantsProof);
        if(verdict==GrantSeal.Verdict.VALID)return false;
        if(verdict==GrantSeal.Verdict.KEY_UNAVAILABLE)
            throw new IOException("扩展授权的密钥一时读不出来（"+seal.keyFile()+"），计划任务这次没有加载，原文件未改动；请检查后重启");
        DiagnosticLog.info("permission","REVOKE automation-grant job "+j.id+"：封条对不上（账本被改动，或不是用户在确认卡上授的）");
        j.grants=new ArrayList<String>();j.deliverDir="";j.grantsProof=null;j.enabled=false;
        j.status="paused: 扩展授权校验不过，已收回；请在自动化窗口重新授予";
        return true;
    }
    /** 封条盖住的内容：会话号 + 整条任务定义（名称、提示词、工具、触发条件、授权、交付目录）。长度前缀，字段之间不串；
     *  启用状态、上次运行时间这些运行期会变的不盖 */
    private String sealedText(Job j){
        StringBuilder text=new StringBuilder("minion-automation-grant-v1;");
        for(String value:new String[]{sessionId,j.id,j.title,j.prompt,j.kind,j.cron,String.valueOf(j.intervalMinutes),
                j.watchDir,String.valueOf(j.watchDepth),String.join(",",j.grants),j.deliverDir,String.join(",",j.allowedTools)})
            text.append(String.valueOf(value).length()).append(':').append(value);   // 字段都验过非 null；这里再兜一层，出不来空指针
        return text.toString();
    }
    private void guard()throws IOException {if(!PathsGuard.inside(workspace.workDir(),path))throw new IOException("计划任务记录越界");}
    private void save()throws IOException {guard();AtomicFiles.writeText(path,G.toJson(jobs),StandardCharsets.UTF_8);}
    /** 字段是否自洽（加载、保存、启用都查这一处）：有问题返回原因，没有问题返回 null */
    static String fieldProblem(Job j){
        if(!Arrays.asList("timer","file","cron").contains(j.kind)||j.intervalMinutes<1||!validTools(j.allowedTools)
                ||j.prompt==null||j.prompt.trim().isEmpty()||j.prompt.length()>12000)return "检查任务名称、提示词、触发条件和只读工具";
        // 带授权的记录：进封条的其余字段也不能是 null（文件被手改过时 Gson 把显式的 null 原样放进来，校验封条要数它们的长度）。
        // 没有授权的记录照旧不苛求（2026-12-10 复核：以前这种记录加载时空指针，整个账本打不开）
        if(j.grants!=null&&!j.grants.isEmpty()&&(j.title==null||j.cron==null||j.watchDir==null||j.deliverDir==null))
            return "检查任务名称、提示词、触发条件和只读工具";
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
        // 授权是用户点的才走到这里（grantsConfirmed）：给这条定义盖上封条。运行期用它对照，账本文件被改过就对不上
        if(!job.grants.isEmpty()){
            if(seal==null)throw new IllegalArgumentException("这个账本没有扩展授权的密钥，保存不了扩展授权");
            job.grantsProof=seal.sign(sealedText(job));
        }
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
        boolean lastShot=succeeded&&next.containsKey(id)&&next.get(id)<0;   // 这一次跑完就再没有下一次了（Cron 等不到后面的日期）
        job.status=lastShot?"paused: Cron 时间表等不到下一次触发日期"
                :succeeded?(job.enabled?"completed":"disabled"):"paused: 上次运行未完成，需人工处理";
        if(!succeeded||lastShot)job.enabled=false;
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
            if("file".equals(j.kind))watchFingerprint(j.watchDir,j.watchDepth);j.modelFingerprint=fingerprint;j.enabled=false;j.status="disabled";j.lastRun=0;j.deliverDir="";j.grantsProof=null;candidate.add(j);}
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
                if(!next.containsKey(j.id)){long fire=firstFire(j.cron,now);
                    // 这一刻那一次已经跑过了（任务跑完的同一分钟里重启程序、或者停用再启用）：不再跑一遍，等下一次
                    if(fire>=0&&fire<=j.lastRun)fire=CronExpr.nextAfter(j.cron,now);
                    if(fire<0){j.enabled=false;j.status="paused: Cron 时间表等不到触发日期";save();continue;}next.put(j.id,fire);continue;}
                // 派发之后等不到下一次时记的是 -1：不能当成“已经到点”，否则每 10 秒派发一回（跑完那一次由 finish 暂停它）
                due=next.get(j.id)>=0&&now>=next.get(j.id);
            }
            else {String current;try{current=watchFingerprint(j.watchDir,j.watchDepth);}catch(IOException e){j.enabled=false;j.status="paused: 监听目录不可访问";save();continue;}if(!seen.containsKey(j.id)){seen.put(j.id,current);j.lastFingerprint=current;save();continue;}
                if(!current.equals(seen.get(j.id))){seen.put(j.id,current);stableAt.put(j.id,now);continue;}
                due=!current.equals(j.lastFingerprint)&&stableAt.containsKey(j.id)&&now-stableAt.get(j.id)>=30000;}
            if(due){
                // 写交付目录的任务：目录没了就别跑（模型写不进去，只会得到一串失败）
                if(AutomationGrants.has(j.grants,AutomationGrants.DELIVER)){try{deliverDirectory(j.deliverDir);}catch(IOException gone){j.enabled=false;j.status="paused: 交付目录不可访问："+gone.getMessage();save();continue;}}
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
    /** 监听目录的内容指纹。W14：按深度往里看（1 = 只看第一层，和以前一样）；条目带相对路径，防抖（稳定 30 秒）由 tick 负责。
     *  相对路径从项目根算起（工作台上写的就是“项目内相对路径”）：账本的 workspace 是几个对话共用的，当前目录是谁最后装载
     *  就是谁的、还可能切在 worktree 里——按它算的话，同一个监听目录会在对话切来切去的时候指向不同的地方 */
    String watchFingerprint(String raw,int depth)throws IOException {
        Path dir=PathsGuard.resolve(workspace.workDir(),raw).toAbsolutePath().normalize();if(!(PathsGuard.inside(workspace.workDir(),dir)||PathsGuard.insideExtra(workspace,dir))||!Files.isDirectory(dir))throw new IOException("监听目录必须存在且已获项目授权");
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
    /** 交付目录：必须已经存在、在项目之内（文档工具本来也写不到项目外面）；相对路径从项目根算起，和监听目录一个口径。
     *  项目根本身、.minion / .git 里面都不给：这是无人值守的写入范围，不该盖住整个源码目录，更不该碰到程序自己的状态和
     *  仓库内部目录（2026-12-10 审计 P1 #28） */
    Path deliverDirectory(String raw)throws IOException {
        if(raw==null||raw.trim().isEmpty())throw new IOException("请填交付目录");
        Path root=Paths.get(workspace.workDir());
        Path dir=PathsGuard.resolve(root.toString(),raw).toAbsolutePath().normalize();
        if(!(PathsGuard.inside(root.toString(),dir)||PathsGuard.insideExtra(workspace,dir))||!Files.isDirectory(dir))throw new IOException("交付目录必须存在且在项目之内");
        if(Files.isSameFile(dir,root))throw new IOException("交付目录不能是项目根目录，请指定项目里的一个子目录（如 reports）");
        // 按它实际通到哪儿查，不按写出来的路径查（2026-12-10 复核）：以前只看路径段，项目里建一个联接点
        // reports → .minion，交付目录写的是 reports、文件实际落进 .minion / .git
        if(AutomationGrants.crossesSensitiveDir(root.toRealPath(),dir.toRealPath()))throw new IOException("交付目录不能在 .minion / .git 里面，请指定别的项目内目录");
        return dir;
    }
}
