package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.*;
import java.util.function.BooleanSupplier;

/** App-local scheduler ledger. No service installation, catch-up backlog or automatic enabling.
 *
 * <p>WP14 起它同时是运行台账：每一次运行（{@link AutomationRun}）和任务定义写在同一份 jobs.json 的同一次原子写里。
 *  认领 / 派发回报 / 显式结算 / 取消 / 崩溃对账都在这里（{@link #claimDue}、{@link #dispatchAccepted}、
 *  {@link #dispatchRejected}、{@link #onRunFinished}、{@link #cancel}）；什么时候去调用它们由 {@link AutomationScheduler} 决定。
 *  文件仍是顶层数组，新字段都是加出来的：旧版本读得到新文件（不认识的字段忽略），回滚不用先转格式；
 *  旧格式的文件在第一次被改写之前留一份 {@code jobs.json.pre-automation.bak}。
 * <p>2026-12-17 审计修复第四批：几个进程 / 实例共用同一份文件时靠乐观并发——每个改动入口先看盘上的内容有没有被别人改过（改过就原样采用，
 *  {@link #syncWithDisk}），写之前再核对一次，核对不过就不写（{@link #CONFLICT}），不后写覆盖。文件不在（还没建过、或者被删了）不算「被改过」：
 *  内存里的照旧，下一次落盘按内存里的重新写出来。
 * <p>2026-12-17 复核：光核对还剩一个窗口——两个进程都核对通过之后才分别落盘，后一次原子替换仍然盖掉前一次。所以每个写入入口
 *  （界面、一次性命令行的 Cron 工具、调度器）连同读盘对账（构造、{@link #reload}）都在账本的互斥锁（{@link LedgerLock}）里
 *  做完整段「读盘 → 核对 → 落盘」（{@link #exclusive}）；第四批的核对照旧留着，管的是不走这里的手改文件。 */
public final class LocalJobs {
    /** kind=file 最多往深处看这么多层 */
    public static final int MAX_WATCH_DEPTH=10;
    /** 扩展授权的来路只有一条：用户在「自动化」窗口里授予，并在确认卡上点过“允许” */
    static final String GRANTS_NEED_USER="扩展授权（只读数据库查询、内网站点检索、写交付目录）只能由用户在「自动化」窗口里逐项授予，并在确认卡上点过“允许”";
    /** 监听目录里最多这么多文件（各层加起来）；超了就不监听，免得每 10 秒扫一遍大目录 */
    static final int MAX_WATCH_FILES=2000;
    /** WP14：到点之后这么久还没能派发（宿主一直忙、机器休眠）就记一次「已跳过」，推进到下一次，不补跑 */
    public static final long DEFAULT_MISFIRE_GRACE_MILLIS=300_000L;
    /** WP14：每项任务最多留这么多条运行记录（旧的先出）；汇总计数不另存，从记录里数 */
    public static final int DEFAULT_HISTORY=20;
    /** WP14：旧格式的 jobs.json 在第一次被新代码改写之前，原样留一份在这里（回滚旧版本、或新格式读不出来时用它） */
    static final String BACKUP_SUFFIX=".pre-automation.bak";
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
        /** WP14：定义版本。名称、提示词、触发条件、工具、授权每保存一次加一；启用 / 暂停不加。运行记录带着认领时的版本回来：
         *  定义已经换了一个版本的，结果只进历史，不改新定义。旧文件里没有这个字段，读进来按 1 算 */
        public int definitionVersion;
        /** WP14：下一次触发时刻；还没排程（刚启用、刚启动）或 kind=file 时为 0，等不到下一次时为 -1。运行期排定后落盘，界面上「下一次触发」读它 */
        public long nextFireAt;
        /** WP14：瞬时派发故障之后下一次重试的时刻；没有待重试的运行时为 0。和 nextFireAt 分开：重试期间正常时间表不能绕过去 */
        public long retryAt;
        /** WP14：正在进行的那一次运行（认领之后、结算之前）；没有时为空 */
        public String activeRunId;
        /** WP14：kind=cron 的时区（如 Asia/Shanghai）；空 = 系统时区 */
        public String timeZone="";
        /** WP14：最近若干次运行，新的在后；有界（{@link #historyLimit}） */
        public List<AutomationRun> runs=new ArrayList<AutomationRun>();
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
    /** WP14：间隔任务的锚点（第一次排程那一刻）。之后每次触发都从锚点按整数倍往后数，不从「上一次实际跑的时刻」往后加，不漂移；
     *  和以前一样不跨重启——重启之后从新的基线起算 */
    private final Map<String,Long> anchor=new HashMap<String,Long>();
    private final Map<String,String> seen=new HashMap<String,String>();
    private String active;
    /** WP14：这个实例的 ownerEpoch。它认领的运行都带着它；回执对不上就不认（别的实例、崩溃前的旧进程的回执改不了这里的状态） */
    private final String ownerEpoch=UUID.randomUUID().toString();
    /** WP14：到点后的宽限（毫秒）；超过就记「已跳过」 */
    private long misfireGraceMillis=DEFAULT_MISFIRE_GRACE_MILLIS;
    /** WP14：瞬时派发故障的退避（起、封顶）和最多尝试次数 */
    private long retryBaseMillis=AutomationRetry.DEFAULT_BASE_MILLIS,retryCapMillis=AutomationRetry.DEFAULT_CAP_MILLIS;
    private int retryMaxAttempts=AutomationRetry.DEFAULT_MAX_ATTEMPTS,historyLimit=DEFAULT_HISTORY;
    /** WP14：旧格式的文件第一次被改写之前先留副本 */
    private boolean backupPending;
    /** WP14：这份账本是不是由当前进程调度（{@link AutomationScheduler} 的文件锁）。别的进程持有时这里只读：不认领、不改 */
    private BooleanSupplier ownedByUs;
    private long heartbeatSavedAt;
    /** 磁盘上的账本最后一次被本实例读到或写下的内容：旁观者用它判断别的进程有没有改过 */
    private String diskText;
    /** 2026-12-17 审计修复第四批（WP14「两个进程同时改同一份账本」的乐观并发校验）：写之前核对到盘上的被别的进程改过时，报给调用方的这句话
     *  （界面按这句话分清「被别的进程改过、请重试」和一般的落盘失败） */
    public static final String CONFLICT="计划任务账本刚被别的进程改过，这次修改没有保存；已按盘上的重新读取，请重试";
    /** 读盘上的账本这一步。生产代码就是读文件；测试里换成能在读和写之间插一次别的进程的修改的 */
    interface Disk { String read()throws IOException; }
    private final Disk disk;
    /** 测试用：写之前核对通过之后、落盘之前调用一次（默认不做）。用来把一个写入方确定性地停在这两步之间 */
    static volatile Runnable beforeWrite;

    /** 写入入口要做的事（在账本锁和这个实例的监视器里做） */
    private interface Body<T> { T run() throws IOException; }

    /** 写入入口的通用外壳：先拿账本的互斥锁（{@link LedgerLock}），再进这个实例的监视器。顺序固定（先锁、后监视器）：
     *  等锁的时候不占着监视器——读账本的入口（snapshot / activeJob / refresh …）照常不卡。同一线程重入（tick → finish / claimDue）
     *  靠 LedgerLock 自己认 */
    private <T> T exclusive(Body<T> body) throws IOException {
        LedgerLock.Held lock = LedgerLock.of(path).acquire();
        try { synchronized (this) { return body.run(); } } finally { lock.close(); }
    }

    /** 不带封条的账本：只用于不涉及扩展授权的场合 */
    public LocalJobs(Workspace w,Path root)throws IOException {this(w,root,null);}
    /** 生产代码要传 seal：账本文件在工作区里，没有封条就分不出授权是用户点的还是模型自己写进去的（2026-12-10 审计 P1 #28） */
    public LocalJobs(Workspace w,Path root,GrantSeal seal)throws IOException {this(w,root,seal,null);}
    /** reader 为 null = 真的读文件 */
    LocalJobs(Workspace w,Path root,GrantSeal seal,Disk reader)throws IOException {
        workspace=w;this.seal=seal;path=root.resolve("jobs.json");
        sessionId=root.getFileName()==null?"":root.getFileName().toString();
        disk=reader==null?()->new String(Files.readAllBytes(path),StandardCharsets.UTF_8):reader;
        exclusive(() -> { guard(); load(); return null; });        // 读盘 + 对账（对账会落盘）也在锁里
    }
    /** WP14：重新读盘（刚拿到调度权的那个进程用：内存里的可能是别的进程改之前的样子），上一个进程留下的运行照常对账 */
    public void reload() throws IOException { exclusive(() -> { guard(); load(); return null; }); }
    private void load()throws IOException {
        next.clear();seen.clear();stableAt.clear();anchor.clear();active=null;backupPending=false;
        String text=readDisk();
        jobs=parse(text);diskText=text;
        boolean changed=false;
        try {
            // WP14：旧格式（没有定义版本）的文件第一次改写之前留副本。校验已经在上面做完了，校验不过根本走不到这里
            for(Job j:jobs)if(j.definitionVersion<1){j.definitionVersion=1;backupPending=true;}
            for(Job j:jobs){
                if(reconcileLeftover(j))changed=true;
                if("dispatched".equals(j.status)){j.enabled=false;j.status="paused: 上次执行状态未知，请人工检查";changed=true;}
                if(j.grants!=null&&!j.grants.isEmpty()&&revokeIfUnsealed(j))changed=true;
            }
        } catch(RuntimeException broken) {   // 这一段在“解析”的 try 之外：别的毛病也按记录损坏报，不让它变成一句空指针往外冒
            throw new IOException("计划任务记录损坏；原文件未改动，请在工作台检查 jobs.json",broken);
        }
        if(changed)save();
    }
    /** 把文件内容读成任务列表并校验（text 就是文件内容，null = 还没有文件）。校验不过按记录损坏报，内存里的状态不动 */
    private List<Job> parse(String text)throws IOException {
        if(text==null)return new ArrayList<Job>();
        try {
            Job[] parsed=G.fromJson(text,Job[].class);
            if(parsed==null||parsed.length>10)throw new IllegalArgumentException("任务列表缺失或超过10项");
            List<Job> out=new ArrayList<Job>(Arrays.asList(parsed));
            Set<String> ids=new HashSet<String>();
            for(Job j:out)if(j==null||j.id==null||!j.id.matches("[A-Za-z0-9-]+")||!ids.add(j.id)||fieldProblem(j)!=null)
                throw new IllegalArgumentException("任务字段缺失或非法");
            return out;
        } catch(RuntimeException e) {throw new IOException("计划任务记录损坏；原文件未改动，请在工作台检查 jobs.json",e);}
    }
    /** WP14：磁盘上的账本被别的进程改过（和本实例最后一次读到 / 写下的内容不一样）时重新读一遍：不改盘、不对账。
     *  2026-12-17 审计修复第四批：调度的那一个也读——「内存里的就是最新的」只在只有一个写的时候成立（界面在跑、另开一个一次性进程
     *  用 Cron 工具、有人手改文件）。读不出来（损坏）时保留内存里的，照常报错
     *
     * @return 有没有重新读 */
    public synchronized boolean refresh()throws IOException {return syncWithDisk();}
    /** WP14：上一个进程退出时还没结算的运行。已经交给执行了的记 unknown、定义暂停等人工检查（不自动重放，只读任务也一样）；
     *  还没交给执行的记 skipped——什么都没跑，定义不动。运行属于旧版本的定义时只记历史，不动现在的定义。返回有没有改动 */
    private boolean reconcileLeftover(Job j){
        if(j.activeRunId==null)return false;
        if(j.runs==null)j.runs=new ArrayList<AutomationRun>();
        AutomationRun run=run(j.runs,j.activeRunId);
        boolean executing=run!=null&&!run.terminal()&&(AutomationRun.ADMITTED.equals(run.dispatchState)||AutomationRun.RUNNING.equals(run.executionState));
        boolean sameDefinition=run==null||run.definitionVersion<=0||run.definitionVersion==Math.max(1,j.definitionVersion);
        if(run!=null&&!run.terminal()){
            run.finishedAt=System.currentTimeMillis();run.failureKind=AutomationRun.ABANDONED;
            if(executing){
                run.dispatchState=AutomationRun.UNKNOWN;run.executionState=AutomationRun.UNKNOWN;
                run.errorSummary="程序在运行中退出；最后一次心跳 "+stamp(run.heartbeatAt)+"；结果未知，不自动重放";
            }else{
                run.dispatchState=AutomationRun.SKIPPED;
                run.errorSummary="程序在派发之前退出，这一次没有执行";
            }
        }
        if(executing&&sameDefinition){j.enabled=false;j.status="paused: 上次执行状态未知，请人工检查";}
        // 没执行过、运行记录已经不在了、或者属于旧版本的定义：都不是「执行状态未知」，别让下面按 dispatched 暂停它
        else if(inFlight(j.status))j.status=j.enabled?"armed":"disabled";
        j.activeRunId=null;j.retryAt=0;
        return true;
    }
    /** 状态字符串还停在「运行中 / 等重试」 */
    private static boolean inFlight(String status){return "dispatched".equals(status)||"retry_wait".equals(status);}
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
    /** 盘上的账本此刻的内容；文件不在 = null */
    private String readDisk()throws IOException {return Files.exists(path)?disk.read():null;}
    /** 2026-12-17 审计修复第四批（WP14 乐观并发）：盘上的账本和本实例最后一次读到 / 写下的不一样 = 别的进程改过它，原样采用盘上的。
     *  每个改动入口过了归属检查之后都先走这一步，所以多数时候调用方根本察觉不到；返回有没有采用。
     *  文件不在（还没建过、被删了、目录被挪走）不算被改过：内存里的照旧，下一次落盘按内存里的重新写出来——
     *  被杀毒软件隔离、同步工具一时挪走这类意外不至于把任务弄丢 */
    private boolean syncWithDisk()throws IOException {
        String onDisk=readDisk();
        if(onDisk==null||Objects.equals(onDisk,diskText))return false;
        adopt(onDisk);
        return true;
    }
    /** 原样采用盘上的内容，只有一条例外：本实例自己认领、还没结束的那一次运行所在的 task，以本实例内存里的那一份为准（{@link #ownRunning}）。
     *  不对账：上面的运行可能正由别的进程跑着（启动、刚拿到调度权时的对账在 {@link #load} 里）。
     *  内存里的排程按盘上的下一次触发时刻重建；本实例自己认领、还没结束的那一次运行接着认，别的实例的不认 */
    private void adopt(String text)throws IOException {
        List<Job> fresh=parse(text);
        Job mine=ownRunning();
        String own=null;
        boolean found=false;
        next.clear();seen.clear();stableAt.clear();anchor.clear();
        for(int i=0;i<fresh.size();i++){
            Job j=fresh.get(i);
            boolean ownJob=mine!=null&&mine.id.equals(j.id);
            if(ownJob){j=mine;fresh.set(i,mine);found=true;}
            if(j.nextFireAt!=0)next.put(j.id,j.nextFireAt);
            if(ownJob)own=j.id;
        }
        if(mine!=null&&!found){                              // 盘上已经没有这一项了（别的实例删的）：正在跑的这一次运行得有地方结算，放回原来的位置
            int was=jobs.indexOf(mine);fresh.add(Math.min(was<0?fresh.size():was,fresh.size()),mine);
            own=mine.id;if(mine.nextFireAt!=0)next.put(mine.id,mine.nextFireAt);
        }
        jobs=fresh;diskText=text;active=own;
    }
    /** 本实例自己认领、还没结束的那一次运行所在的 task（内存里的那一份）；没有时为 null。
     *  别的实例启动时按「上一个进程已经退出」对账，会把这一次运行记成「状态未知」并写盘——那是在它确实还活着的时候写错的：
     *  这一条记录以正在跑它的实例为准，它下一次落盘就写回来；别的实例改的别的 task 照常采用 */
    private Job ownRunning(){
        if(active==null)return null;
        for(Job j:jobs)if(active.equals(j.id))return ownsInFlight(j)?j:null;
        return null;
    }
    /** 这项任务进行中的那一次运行是不是本实例认领的（ownerEpoch 对得上）、还没结束 */
    private boolean ownsInFlight(Job j){
        AutomationRun r=run(j.runs,j.activeRunId);
        return r!=null&&!r.terminal()&&ownerEpoch.equals(r.ownerEpoch);
    }
    private void save()throws IOException {save(jobs);}
    /** 把 list 写到盘上，写成了它就是内存里的任务表。写之前核对——改在内存里的这一会儿，别的进程可能写过盘
     *  （2026-12-17 复核：走 LocalJobs 的写入方现在整段在账本锁里，互相之间不会再撞上；核对留着，管的是手改文件）。
     *  不一样就不盖上去（后写覆盖）：采用盘上的（{@link #adopt}），这次修改丢掉、内存里也不留，报给调用方重试。文件不在不算被改过（见 syncWithDisk） */
    private void save(List<Job> list)throws IOException {
        guard();
        String onDisk=readDisk();
        if(onDisk!=null&&!Objects.equals(onDisk,diskText)) {
            IOException conflict=new IOException(CONFLICT);
            try {adopt(onDisk);}catch(IOException broken){conflict.addSuppressed(broken);}
            throw conflict;
        }
        if(beforeWrite!=null)beforeWrite.run();                      // 测试用：停在核对之后、落盘之前
        if(backupPending){backupLegacy();backupPending=false;}             // 副本留成了才算：留不成这次保存就失败，下次再试
        String json=G.toJson(list);
        AtomicFiles.writeText(path,json,StandardCharsets.UTF_8);
        jobs=list;diskText=json;
    }
    /** WP14：旧格式的 jobs.json 原样留一份副本（只留一次）。留不下来就不往下写——宁可这次保存失败，也不覆盖唯一能回滚的那份 */
    private void backupLegacy()throws IOException {
        Path backup=backupFile();
        if(!Files.exists(path))return;
        if(Files.exists(backup)&&!Files.isDirectory(backup))return;        // 已经留过一次，不覆盖
        Files.copy(path,backup,StandardCopyOption.REPLACE_EXISTING);
    }
    /** WP14：这份账本的目录（jobs.json 所在的地方；调度器的锁文件也放这里） */
    public Path directory(){return path.getParent();}
    /** WP14：迁移前那份副本在哪（可能还不存在：账本是新代码建的，或者还没有改写过） */
    public Path backupFile(){return path.resolveSibling(path.getFileName()+BACKUP_SUFFIX);}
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
        if(j.timeZone!=null&&!j.timeZone.trim().isEmpty()){
            try{ZoneId.of(j.timeZone.trim());}catch(DateTimeException bad){return "时区不认识: "+j.timeZone.trim()+"（要写成 Asia/Shanghai 这样的名字）";}
        }
        return AutomationGrants.problem(j.grants,j.deliverDir);
    }
    public synchronized String json(){return G.toJson(jobs);}
    public synchronized List<Job> snapshot(){
        return Arrays.asList(G.fromJson(G.toJson(jobs),Job[].class));
    }
    public void saveJob(String id, Job form, String fingerprint) throws IOException {saveJob(id,form,fingerprint,false);}
    /** 新增或修改一项任务（新增时 id 传 null）。带扩展授权的任务必须 grantsConfirmed=true——那是用户在确认卡上点过“允许”；
     *  模型经 Cron 工具建任务时没有人能确认，所以带授权的保存到不了这里 */
    public void saveJob(String id, Job form, String fingerprint, boolean grantsConfirmed) throws IOException {
        exclusive(() -> { saveJobLocked(id, form, fingerprint, grantsConfirmed); return null; });
    }
    private void saveJobLocked(String id, Job form, String fingerprint, boolean grantsConfirmed)throws IOException {
        if(form==null)throw new IllegalArgumentException("任务不能为空");
        requireOwner();
        syncWithDisk();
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
            if(owned())syncWithDisk();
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
        if(id!=null){
            Job stored=jobs.get(index);
            job.id=id;job.lastRun=stored.lastRun;
            // WP14：定义改了就是新版本；运行历史留着（每条记录带着它当时的定义版本）；排程从新版本重新起算
            job.definitionVersion=Math.max(1,stored.definitionVersion)+1;
            job.runs=stored.runs==null?new ArrayList<AutomationRun>():new ArrayList<AutomationRun>(stored.runs);
        }else job.definitionVersion=1;
        job.title=form.title==null?"":form.title.trim();
        job.prompt=form.prompt==null?"":form.prompt.trim();
        job.kind=form.kind;
        job.cron="cron".equals(job.kind)&&form.cron!=null?form.cron.trim():"";
        job.intervalMinutes="cron".equals(job.kind)?60:form.intervalMinutes;
        job.watchDir="file".equals(job.kind)&&form.watchDir!=null?form.watchDir.trim():"";
        job.watchDepth="file".equals(job.kind)?form.watchDepth:1;
        job.timeZone="cron".equals(job.kind)&&form.timeZone!=null?form.timeZone.trim():"";
        job.grants=form.grants==null?new ArrayList<String>():new ArrayList<String>(form.grants);
        job.deliverDir=form.deliverDir==null?"":form.deliverDir.trim();
        job.allowedTools=form.allowedTools==null?new ArrayList<String>():new ArrayList<String>(form.allowedTools);
        if(job.title.length()>100)throw new IllegalArgumentException("任务名称最多 100 个字");
        String problem=fieldProblem(job);if(problem!=null)throw new IllegalArgumentException(problem);
        if("file".equals(job.kind))watchFingerprint(job.watchDir,job.watchDepth);
        if(AutomationGrants.has(job.grants,AutomationGrants.DELIVER))deliverDirectory(job.deliverDir);
        return job;
    }
    public void setEnabled(String id,boolean enabled,String fingerprint) throws IOException {
        exclusive(() -> { setEnabledLocked(id, enabled, fingerprint); return null; });
    }
    private void setEnabledLocked(String id,boolean enabled,String fingerprint)throws IOException {
        requireOwner();
        syncWithDisk();
        int index=indexOf(id);Job job=copy(jobs.get(index));
        if(enabled&&id.equals(active))throw new IllegalStateException("任务正在运行");
        String problem=fieldProblem(job);if(problem!=null)throw new IllegalArgumentException(problem);
        if(enabled&&"file".equals(job.kind))watchFingerprint(job.watchDir,job.watchDepth);
        if(enabled&&AutomationGrants.has(job.grants,AutomationGrants.DELIVER))deliverDirectory(job.deliverDir);
        job.enabled=enabled;
        if(enabled)job.modelFingerprint=fingerprint;
        // Preserve the crash-recovery marker when pausing an in-flight job.
        boolean activeHere=id.equals(active);
        if(!activeHere){job.status=enabled?"armed":"disabled";job.retryAt=0;job.nextFireAt=0;}
        // WP14：停用时，还在等重试（没派出去过）的那一次一并取消；已经交给执行的保留恢复标记
        boolean dropped=activeHere&&!enabled&&dropPendingRetry(job,System.currentTimeMillis());
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(index,job);
        commit(candidate);reset(id);
        if(dropped)active=null;
    }
    public void deleteJob(String id) throws IOException {
        exclusive(() -> {
            requireOwner();
            syncWithDisk();
            if(id!=null&&id.equals(active))throw new IllegalStateException("任务运行中，完成后再删除");
            List<Job> candidate=new ArrayList<Job>(jobs);candidate.remove(indexOf(id));
            commit(candidate);reset(id);
            return null;
        });
    }
    /** 兼容入口：按上一轮成功与否结算它。新代码走 {@link #onRunFinished}（带着 runId 和 ownerEpoch 的显式结算） */
    public void finish(String id,boolean succeeded) throws IOException {
        exclusive(() -> {
            if(id==null||!id.equals(active))return null;
            return settle(activeRunId(id),ownerEpoch,succeeded?AutomationRun.COMPLETED:AutomationRun.FAILED,
                    succeeded?null:AutomationRun.EXECUTION_FAILED,succeeded?null:"上次运行未完成，需人工处理",null,System.currentTimeMillis());
        });
    }
    // ==================== WP14：运行台账与状态机 ====================

    /** 这个实例的 ownerEpoch；回执要带着它才认 */
    public String ownerEpoch(){return ownerEpoch;}
    /** WP14：由调度器告诉账本「是不是我在调度这份账本」。别的进程持有时，认领和改动一律拒绝 */
    public void ownership(BooleanSupplier owned){ownedByUs=owned;}
    /** WP14：到点后的宽限；瞬时派发故障的退避和次数；每项任务留多少条运行记录 */
    public void tune(long misfireGraceMillis,long retryBaseMillis,long retryCapMillis,int retryMaxAttempts,int historyLimit){
        if(misfireGraceMillis>=0)this.misfireGraceMillis=misfireGraceMillis;
        if(retryBaseMillis>0)this.retryBaseMillis=retryBaseMillis;
        if(retryCapMillis>0)this.retryCapMillis=retryCapMillis;
        if(retryMaxAttempts>0)this.retryMaxAttempts=retryMaxAttempts;
        if(historyLimit>0)this.historyLimit=historyLimit;
    }
    /** WP14：这份账本此刻是不是归当前进程调度。没装调度器（单独用的账本、一次性命令行）或者是持锁的那个进程 = 是 */
    private boolean owned(){return ownedByUs==null||ownedByUs.getAsBoolean();}
    private void requireOwner(){
        if(!owned())
            throw new IllegalStateException("另一个 Minion 正在调度这个对话的自动化，这里只读；要改请到那个窗口里改");
    }
    private String activeRunId(String id){
        for(Job j:jobs)if(j.id.equals(id))return j.activeRunId;
        return null;
    }
    private static AutomationRun run(List<AutomationRun> runs,String runId){
        if(runs==null||runId==null)return null;
        for(int i=runs.size()-1;i>=0;i--){AutomationRun r=runs.get(i);if(r!=null&&runId.equals(r.runId))return r;}
        return null;
    }
    /** 按有界历史追加一条（新的在后，超过上限的从前面出） */
    private List<AutomationRun> appended(List<AutomationRun> history,AutomationRun run){
        List<AutomationRun> out=history==null?new ArrayList<AutomationRun>():new ArrayList<AutomationRun>(history);
        out.add(run);
        while(out.size()>Math.max(1,historyLimit))out.remove(0);
        return out;
    }
    private static String stamp(long at){
        return at<=0?"—":new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(at));
    }
    private static String clip(String text){
        if(text==null)return null;
        String s=text.trim().replaceAll("\\s+"," ");
        return s.length()<=AutomationRun.MAX_SUMMARY?s:s.substring(0,AutomationRun.MAX_SUMMARY-1)+"…";
    }
    private ZoneId zone(Job j){
        return j.timeZone==null||j.timeZone.trim().isEmpty()?ZoneId.systemDefault():ZoneId.of(j.timeZone.trim());
    }

    /**
     * 认领下一次到期的运行（WP14 §7.3 第 1 步）。同一个对话同时只有一项在跑；宿主忙（用户正在用这个对话）时不认领，等它空下来。
     * 认领 = 原子地比对「已启用 + 没有进行中的运行 + 到点」并写下 claimed 和运行记录，然后才把任务副本交给调用方去派发。
     * 调用方随后用 {@link #dispatchAccepted} / {@link #dispatchRejected} 回报派发结果，用 {@link #onRunFinished} 结算。
     *
     * @return 要派发的任务副本（带着 activeRunId）；没有到期的、或者此刻不能认领时为 null
     */
    public Job claimDue(long now,boolean hostIdle,String fingerprint) throws IOException {
        return exclusive(() -> claimDue(now,hostIdle,fingerprint,false));
    }
    /** @param executing 兼容入口用：任务副本一交出去就是在执行了（调用方不会回报「已接受」）。新路径传 false，等宿主回报 */
    private Job claimDue(long now,boolean hostIdle,String fingerprint,boolean executing)throws IOException {
        requireOwner();
        syncWithDisk();
        if(!hostIdle||active!=null)return null;
        for(Job j:jobs){if(!j.enabled)continue;if(!Objects.equals(j.modelFingerprint,fingerprint)){j.enabled=false;j.status="paused: 模型配置已改变";save();continue;}
            boolean due=false,misfired=false;
            long fireAt=0;
            if("timer".equals(j.kind)){
                if(!next.containsKey(j.id)){anchor.put(j.id,now);next.put(j.id,now+j.intervalMinutes*60000L);remember(j.id,next.get(j.id));continue;}
                fireAt=next.get(j.id);due=now>=fireAt;misfired=due&&now-fireAt>misfireGraceMillis;
            }
            else if("cron".equals(j.kind)){
                // 标准 Cron（W14）：第一次见到它时只记下“下一次触发时刻”，不在启动那一刻补跑；时间表等不到日期就暂停
                if(!next.containsKey(j.id)){long fire=firstFire(j.cron,now,zone(j));
                    // 这一刻那一次已经跑过了（任务跑完的同一分钟里重启程序、或者停用再启用）：不再跑一遍，等下一次
                    if(fire>=0&&fire<=j.lastRun)fire=CronExpr.nextAfter(j.cron,now,zone(j));
                    if(fire<0){j.enabled=false;j.status="paused: Cron 时间表等不到触发日期";save();continue;}next.put(j.id,fire);remember(j.id,fire);continue;}
                // 派发之后等不到下一次时记的是 -1：不能当成“已经到点”，否则每 10 秒派发一回（跑完那一次由 finish 暂停它）
                fireAt=next.get(j.id);due=fireAt>=0&&now>=fireAt;misfired=due&&now-fireAt>misfireGraceMillis;
            }
            else {String current;try{current=watchFingerprint(j.watchDir,j.watchDepth);}catch(IOException e){j.enabled=false;j.status="paused: 监听目录不可访问";save();continue;}if(!seen.containsKey(j.id)){seen.put(j.id,current);j.lastFingerprint=current;save();continue;}
                if(!current.equals(seen.get(j.id))){seen.put(j.id,current);stableAt.put(j.id,now);continue;}
                due=!current.equals(j.lastFingerprint)&&stableAt.containsKey(j.id)&&now-stableAt.get(j.id)>=30000;}
            if(misfired){skipMissed(j,fireAt,now);continue;}
            if(due){
                // 写交付目录的任务：目录没了就别跑（模型写不进去，只会得到一串失败）
                if(AutomationGrants.has(j.grants,AutomationGrants.DELIVER)){try{deliverDirectory(j.deliverDir);}catch(IOException gone){j.enabled=false;j.status="paused: 交付目录不可访问："+gone.getMessage();save();continue;}}
                return claim(j,now,"file".equals(j.kind)?now:fireAt,AutomationRun.SCHEDULE,executing);
            }
        }return null;
    }
    /** Only one job per bound session; file changes need two stable scans over >=30 seconds.
     *  兼容入口：还没迁到显式结算的调用方用——下一拍拿上一轮的结果结算它。生产路径走 {@link #claimDue} + {@link #onRunFinished}，不猜 */
    public Job tick(long now,boolean busy,boolean lastSucceeded,String fingerprint) throws IOException {
        return exclusive(() -> {
            if(active!=null){if(busy)return null;finish(active,lastSucceeded);}
            return claimDue(now,!busy,fingerprint,true);
        });
    }
    /** 把排定的下一次触发写回任务记录（界面上的「下一次触发」读它）。内存里的 next 和它一起改，读哪一个都一样 */
    private void remember(String id,long fireAt)throws IOException {
        int index=indexOf(id);if(jobs.get(index).nextFireAt==fireAt&&fireAt!=0)return;
        Job job=copy(jobs.get(index));job.nextFireAt=fireAt;
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(index,job);commit(candidate,id,null);
    }
    /** 改时间表的落盘（第一次排程、认领、跳过都用它）：写不成盘时内存里的 next 也退回去——下一次照旧到点，不因为一次写盘失败漏掉 */
    private void commit(List<Job> candidate,String id,Long scheduledBefore)throws IOException {
        try { commit(candidate); }
        catch (IOException | RuntimeException failure) {
            if(scheduledBefore==null)next.remove(id);else next.put(id,scheduledBefore);
            throw failure;
        }
    }
    /** WP14 §7.4：到点之后没能在宽限之内派发（宿主一直忙、机器休眠）。记一次「已跳过」，推进到下一次，不补跑 */
    private void skipMissed(Job j,long fireAt,long now)throws IOException {
        AutomationRun skipped=record(j,AutomationRun.SCHEDULE,fireAt);
        skipped.ownerEpoch=ownerEpoch;skipped.claimedAt=now;
        skipped.dispatchState=AutomationRun.SKIPPED;skipped.finishedAt=now;skipped.failureKind=AutomationRun.MISSED;
        skipped.errorSummary="到点后 "+Math.max(1,(now-fireAt)/60000L)+" 分钟内没能派发（对话忙或机器休眠），不补跑";
        Job job=copy(j);
        job.runs=appended(j.runs,skipped);
        long following="cron".equals(j.kind)?CronExpr.nextAfter(j.cron,now,zone(j)):followingMultiple(j,fireAt,now);
        Long before=next.get(j.id);
        next.put(j.id,following);job.nextFireAt=following;
        if(following<0){job.enabled=false;job.status="paused: Cron 时间表等不到下一次触发日期";}
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(indexOf(j.id),job);commit(candidate,j.id,before);
    }
    /** 锚点之后第一个严格晚于 now 的整数倍；到点的那一次没有被跳过时就是「这一次 + 一个间隔」 */
    private long followingMultiple(Job j,long scheduledAt,long now){
        long interval=j.intervalMinutes*60000L;
        long base=anchor.containsKey(j.id)?anchor.get(j.id):scheduledAt;
        long k=(now-base)/interval+1;                 // base + k*interval > now
        return base+k*interval;
    }
    /** 认领：写 claimed 和运行记录、标 dispatched，然后把副本交给调用方去派发（WP14 §7.3 第 1 步） */
    private Job claim(Job j,long now,long scheduledAt,String trigger)throws IOException {
        return claim(j,now,scheduledAt,trigger,false);
    }
    private Job claim(Job j,long now,long scheduledAt,String trigger,boolean executing)throws IOException {
        Job dispatched=copy(j);
        if(active!=null)throw new IllegalStateException("已有进行中的运行，一次只派发一项");
        AutomationRun run=record(j,trigger,scheduledAt);
        run.claimedAt=now;run.heartbeatAt=now;run.attempt=1;run.ownerEpoch=ownerEpoch;run.dispatchState=AutomationRun.CLAIMED;
        if(executing){run.dispatchState=AutomationRun.ADMITTED;run.executionState=AutomationRun.RUNNING;run.startedAt=now;}
        dispatched.activeRunId=run.runId;dispatched.retryAt=0;dispatched.status="dispatched";
        dispatched.runs=appended(j.runs,run);
        Long scheduledBefore=next.get(j.id);
        if(!AutomationRun.MANUAL.equals(trigger)){
            // 手动运行不计入时间表：不动 lastRun（Cron 用它判断「这一分钟那一次跑过了」），也不动下一次触发
            dispatched.lastRun=now;
            long following="cron".equals(j.kind)?CronExpr.nextAfter(j.cron,now,zone(j)):followingMultiple(j,scheduledAt,now);
            next.put(j.id,following);dispatched.nextFireAt=following;
        }
        if("file".equals(j.kind))dispatched.lastFingerprint=seen.get(j.id);
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(indexOf(j.id),dispatched);
        commit(candidate,j.id,scheduledBefore);active=j.id;
        return copy(dispatched);
    }
    /** 一条运行记录的身份：任务 + 计划时刻 + 触发方式。重试沿用同一个 runId，只把 attempt 加一 */
    private AutomationRun record(Job j,String trigger,long scheduledAt){
        AutomationRun run=new AutomationRun();
        run.jobId=j.id;run.definitionVersion=Math.max(1,j.definitionVersion);run.trigger=trigger;run.scheduledAt=scheduledAt;
        run.runId=j.id+"-"+scheduledAt+"-"+trigger;
        return run;
    }
    /**
     * 用户点「立即运行」（WP14 §7.6）：认领一次手动运行。和定时运行走同一条派发 / 执行 / 结算路径，
     * 但不修改正常的 nextFireAt、不动 lastRun。同一项任务有进行中的运行（定时的或手动的）时返回 busy。
     */
    public Job claimManual(String id,long now,String fingerprint) throws IOException {
        return exclusive(() -> {
            requireOwner();
            syncWithDisk();
            int index=indexOf(id);Job j=jobs.get(index);
            if(id.equals(active))throw new IllegalStateException("这项任务正在运行，等它结束再试");
            if(active!=null)throw new IllegalStateException("另一项任务正在运行，等它结束再试");
            if(!j.enabled)throw new IllegalStateException("任务已停用：请先启用，再立即运行");
            String problem=fieldProblem(j);if(problem!=null)throw new IllegalArgumentException(problem);
            if(!Objects.equals(j.modelFingerprint,fingerprint))throw new IllegalArgumentException("模型配置已改变：请重新启用后再运行");
            if("file".equals(j.kind))watchFingerprint(j.watchDir,j.watchDepth);
            if(AutomationGrants.has(j.grants,AutomationGrants.DELIVER))deliverDirectory(j.deliverDir);
            return claim(j,now,now,AutomationRun.MANUAL);
        });
    }
    /** 到了重试时刻：同一次运行再试一遍（attempt 加一），把任务副本交给调用方重新派发。没有待重试的、或者还没到点时返回 null */
    public Job retryDue(long now) throws IOException {
        return exclusive(() -> retryDueLocked(now));
    }
    private Job retryDueLocked(long now)throws IOException {
        requireOwner();
        syncWithDisk();
        if(active==null)return null;
        int index=indexOf(active);Job j=jobs.get(index);
        if(j.retryAt<=0||now<j.retryAt)return null;
        Job retried=copy(j);AutomationRun run=run(retried.runs,j.activeRunId);
        // 等着重试的那一条已经不在了（被取消），或者任务中途被停用：停用的把这次重试记成取消；然后把残留的标记清掉，不动别的状态
        if(run!=null&&AutomationRun.RETRY_WAIT.equals(run.dispatchState)&&!j.enabled)markCancelled(run,"任务已停用，等待中的重试取消",now);
        if(run==null||!AutomationRun.RETRY_WAIT.equals(run.dispatchState)||!j.enabled){
            retried.activeRunId=null;retried.retryAt=0;
            if("retry_wait".equals(retried.status))retried.status=j.enabled?"armed":"disabled";
            List<Job> stale=new ArrayList<Job>(jobs);stale.set(index,retried);commit(stale);active=null;return null;}
        run.attempt++;run.dispatchState=AutomationRun.CLAIMED;run.claimedAt=now;run.heartbeatAt=now;run.ownerEpoch=ownerEpoch;
        retried.retryAt=0;retried.status="dispatched";
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(index,retried);commit(candidate);
        return copy(retried);
    }
    /** WP14 §7.3 第 2 步：宿主接受了串行执行。运行已经不是进行中的（比如中间被取消了）时返回 false——调用方不许再执行它 */
    public boolean dispatchAccepted(String runId,String epoch,long now) throws IOException {
        return exclusive(() -> {
            if(!owned())return false;
            syncWithDisk();
            int at=jobOf(runId);if(at<0)return false;
            Job job=jobs.get(at);AutomationRun found=run(job.runs,runId);
            if(!live(job,found,epoch)||!awaitingDispatch(found))return false;
            Job updated=copy(job);AutomationRun run=run(updated.runs,runId);
            run.dispatchState=AutomationRun.ADMITTED;run.heartbeatAt=now;
            List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(at,updated);commit(candidate);
            return true;
        });
    }
    /** 派发被拒绝的分类重试（WP14 §7.5）。返回重试安排；不重试（永久性故障、或者重试次数用完——这时运行已经结算成失败、定义已停用）时返回 null */
    public Retry dispatchRejected(String runId,String epoch,String failureKind,String errorSummary,long now) throws IOException {
        return exclusive(() -> dispatchRejectedLocked(runId,epoch,failureKind,errorSummary,now));
    }
    private Retry dispatchRejectedLocked(String runId,String epoch,String failureKind,String errorSummary,long now)throws IOException {
        if(!owned())return null;
        syncWithDisk();
        int at=jobOf(runId);if(at<0)return null;
        Job job=jobs.get(at);AutomationRun found=run(job.runs,runId);
        if(!live(job,found,epoch)||!awaitingDispatch(found))return null;
        String summary=clip(errorSummary);
        if(AutomationRetry.retriable(failureKind)&&!AutomationRetry.exhausted(found.attempt,retryMaxAttempts)){
            Job updated=copy(job);AutomationRun run=run(updated.runs,runId);
            long wait=AutomationRetry.delayMillis(run.attempt,retryBaseMillis,retryCapMillis);
            run.dispatchState=AutomationRun.RETRY_WAIT;run.failureKind=failureKind;run.errorSummary=summary;run.heartbeatAt=now;
            updated.retryAt=now+wait;updated.status="retry_wait";
            List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(at,updated);commit(candidate);
            return new Retry(updated.retryAt,run.attempt+1,retryMaxAttempts);
        }
        boolean retriable=AutomationRetry.retriable(failureKind);
        settle(runId,epoch,AutomationRun.FAILED,failureKind,retriable?"连续 "+found.attempt+" 次没能派发："+summary:summary,null,now);
        return null;
    }
    public static final class Retry {
        public final long retryAt;
        public final int attempt,maxAttempts;
        Retry(long retryAt,int attempt,int maxAttempts){this.retryAt=retryAt;this.attempt=attempt;this.maxAttempts=maxAttempts;}
    }
    /** 这一轮真正开始执行（not_started → running）。运行已经被取消时返回 false：不许执行 */
    public boolean runStarted(String runId,String epoch,long now) throws IOException {
        return exclusive(() -> {
            if(!owned())return false;
            syncWithDisk();
            int at=jobOf(runId);if(at<0)return false;
            Job job=jobs.get(at);AutomationRun found=run(job.runs,runId);
            // 等着重试的那一条没有交给执行：它「开始了」说明调用方跳过了认领，不认
            if(!live(job,found,epoch)||AutomationRun.RETRY_WAIT.equals(found.dispatchState))return false;
            Job updated=copy(job);AutomationRun run=run(updated.runs,runId);
            run.dispatchState=AutomationRun.ADMITTED;run.executionState=AutomationRun.RUNNING;
            if(run.startedAt<=0)run.startedAt=now;run.heartbeatAt=now;
            List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(at,updated);commit(candidate);
            return true;
        });
    }
    /** 还在跑。长任务靠它证明活着；落盘最多每 30 秒一次，不必每次都写。不是这个实例正在进行的那一条时什么都不做 */
    public void heartbeat(String runId,String epoch,long now) throws IOException {
        exclusive(() -> {
            if(!owned())return null;
            syncWithDisk();
            int at=jobOf(runId);if(at<0)return null;
            Job job=jobs.get(at);AutomationRun found=run(job.runs,runId);
            if(!live(job,found,epoch))return null;
            found.heartbeatAt=now;                     // 先记在内存里；之后任何一次落盘都会带上它
            if(now-heartbeatSavedAt<30_000L)return null;
            Job updated=copy(job);heartbeatSavedAt=now;
            List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(at,updated);commit(candidate);
            return null;
        });
    }
    /** 这条运行是不是这项任务正在进行的那一条，而且确实是这个实例认领的 */
    private static boolean live(Job job,AutomationRun run,String epoch){
        return run!=null&&!run.terminal()&&run.runId.equals(job.activeRunId)&&epoch!=null&&epoch.equals(run.ownerEpoch);
    }
    /** 认领了、还没得到宿主答复（接受 / 拒绝）的那一条 */
    private static boolean awaitingDispatch(AutomationRun run){
        return AutomationRun.CLAIMED.equals(run.dispatchState)||AutomationRun.DISPATCHING.equals(run.dispatchState);
    }
    private int jobOf(String runId){
        if(runId==null)return -1;
        for(int i=0;i<jobs.size();i++){AutomationRun r=run(jobs.get(i).runs,runId);if(r!=null)return i;}
        return -1;
    }
    /**
     * WP14 §7.3 第 3 步：显式结算。重复的回执、别的实例的回执、任务已经删掉时的回执都不认，也不写盘。
     *
     * @param state        completed / failed / cancelled / unknown
     * @param failureKind  失败分类（见 {@link AutomationRun}）；完成时为空
     * @param resultRef    结果引用（这一轮的出口记录，如 completed/reviewer_completed）；不是正文
     * @return 这次回执有没有被采纳
     */
    public boolean onRunFinished(String runId,String epoch,String state,String failureKind,String errorSummary,String resultRef,long now) throws IOException {
        return exclusive(() -> settle(runId,epoch,state,failureKind,errorSummary,resultRef,now));
    }
    private boolean settle(String runId,String epoch,String state,String failureKind,String errorSummary,String resultRef,long now)throws IOException {
        if(!owned())return false;
        syncWithDisk();
        if(!AutomationRun.terminal(state))return false;   // 只收终态回执
        int at=jobOf(runId);if(at<0)return false;          // 任务已经删掉：没有地方可写，不复活它
        Job job=jobs.get(at);AutomationRun found=run(job.runs,runId);
        if(found==null||epoch==null||!epoch.equals(found.ownerEpoch))return false;
        if(found.terminal())return false;                  // 重复的回执：幂等。已经取消的不会被迟到的完成盖掉
        Job updated=copy(job);AutomationRun run=run(updated.runs,runId);
        run.dispatchState=state;run.finishedAt=now;run.failureKind=failureKind;run.errorSummary=clip(errorSummary);
        run.resultRef=resultRef==null?null:(resultRef.length()>120?resultRef.substring(0,120):resultRef);
        if(AutomationRun.COMPLETED.equals(state))run.executionState=AutomationRun.SUCCEEDED;
        else if(!AutomationRun.NOT_STARTED.equals(run.executionState))run.executionState=state;   // 跑起来之后才结束的：执行状态跟着派发状态
        boolean activeHere=runId.equals(updated.activeRunId);
        if(activeHere){
            updated.activeRunId=null;updated.retryAt=0;
            // 运行属于旧版本的定义（定义在它之后被改过）：结果只进历史，不动现在的定义
            if(run.definitionVersion<=0||run.definitionVersion==Math.max(1,updated.definitionVersion))
                settleDefinition(updated,run,state,failureKind,errorSummary);
        }
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(at,updated);commit(candidate);
        if(activeHere&&job.id.equals(active))active=null;
        return true;
    }
    /** 运行结束之后定义怎么办（只在这一条运行就是它进行中的那一条时）：完成的回到等待触发；失败的暂停等人工，不自动重放；
     *  取消只记取消——取消当前这次运行和暂停定义是两件事，定义要不要继续留给用户 */
    private void settleDefinition(Job job,AutomationRun run,String state,String failureKind,String errorSummary){
        if(AutomationRun.COMPLETED.equals(state)||AutomationRun.CANCELLED.equals(state)||AutomationRun.SKIPPED.equals(state)){
            backToSchedule(job,run,AutomationRun.COMPLETED.equals(state));return;
        }
        if(AutomationRun.UNKNOWN.equals(state)){
            job.enabled=false;job.status="paused: 上次执行状态未知，请人工检查";
        }else if(AutomationRun.FAILED.equals(state)){
            job.enabled=false;
            job.status=AutomationRun.TRANSIENT_DISPATCH.equals(failureKind)?"paused: "+errorSummary
                    :AutomationRun.PERMANENT_DEFINITION.equals(failureKind)?"paused: "+clip(errorSummary)
                    :"paused: 上次运行未完成，需人工处理";
        }
    }
    /** 一次运行结束（完成或取消）之后定义回到哪儿：这一次就是最后一次（Cron 等不到后面的日期）就停用；用户中途停用过就保持停用；
     *  否则回到等待触发。完成且是定时触发的记 completed（界面上的「上次运行」），手动运行和取消记 armed */
    private void backToSchedule(Job job,AutomationRun run,boolean completed){
        boolean scheduled=!AutomationRun.MANUAL.equals(run.trigger);
        boolean lastShot=scheduled&&next.containsKey(job.id)&&next.get(job.id)<0;
        if(lastShot){job.enabled=false;job.status="paused: Cron 时间表等不到下一次触发日期";return;}
        if(!job.enabled){job.status="disabled";return;}
        job.status=completed&&scheduled?"completed":"armed";
    }
    /** 在一份副本上把一条运行记成「用户取消」。没交给执行过的执行状态保持 not_started */
    private static void markCancelled(AutomationRun run,String reason,long now){
        run.dispatchState=AutomationRun.CANCELLED;run.finishedAt=now;
        run.failureKind=AutomationRun.USER_CANCELLED;run.errorSummary=reason==null||reason.trim().isEmpty()?"用户停止":clip(reason);
        if(!AutomationRun.NOT_STARTED.equals(run.executionState))run.executionState=AutomationRun.CANCELLED;
    }
    /** 取消当前这次运行（WP14 §7.6 第 7 条）：带着 runId 和 ownerEpoch——取消只针对这一条运行，迟到的完成回执不认，
     *  这一条已经结束、下一项已经开始之后的取消不会误停下一项。后续不再执行，已经在跑的那一轮由宿主去停。
     *  取消和暂停定义是两件事：这里只记取消，定义是否继续留给用户决定（所以取消之后定义仍是启用状态）。
     *
     * @return 被取消的那条运行（带着 executionState：已经交给执行了的，宿主要去停它）；没有这样的运行时为 null */
    public AutomationRun cancel(String runId,String epoch,String reason,long now) throws IOException {
        return exclusive(() -> cancelLocked(runId,epoch,reason,now));
    }
    private AutomationRun cancelLocked(String runId,String epoch,String reason,long now)throws IOException {
        requireOwner();
        syncWithDisk();
        int at=jobOf(runId);if(at<0)return null;
        Job job=jobs.get(at);AutomationRun found=run(job.runs,runId);
        if(found==null||found.terminal()||!runId.equals(job.activeRunId)||epoch==null||!epoch.equals(found.ownerEpoch))return null;
        Job updated=copy(job);AutomationRun run=run(updated.runs,runId);
        markCancelled(run,reason,now);
        updated.activeRunId=null;updated.retryAt=0;
        backToSchedule(updated,run,false);
        List<Job> candidate=new ArrayList<Job>(jobs);candidate.set(at,updated);commit(candidate);
        if(job.id.equals(active))active=null;
        return copy(run);
    }
    /** 停用定义时把还没派出去的重试一并取消（什么都没执行，不算未知）。已经在跑的那一轮不动——要停它用「停止当前运行」 */
    private boolean dropPendingRetry(Job job,long now){
        AutomationRun found=job.activeRunId==null?null:run(job.runs,job.activeRunId);
        if(found==null||!AutomationRun.RETRY_WAIT.equals(found.dispatchState))return false;
        markCancelled(run(job.runs,job.activeRunId),"任务已停用，等待中的重试取消",now);
        job.activeRunId=null;job.retryAt=0;job.status="disabled";
        return true;
    }
    private static AutomationRun copy(AutomationRun r){return G.fromJson(G.toJson(r),AutomationRun.class);}
    /** 这项任务正在进行的那一次运行；没有时为 null */
    public synchronized AutomationRun activeRun(String jobId){
        int index=indexOf(jobId);String id=jobs.get(index).activeRunId;
        return id==null?null:copy(run(jobs.get(index).runs,id));
    }
    /** 这个账本里正在进行的那一项任务（带着 activeRunId 和它的运行记录）；一次只有一项，没有时为 null */
    public synchronized Job activeJob(){return active==null?null:copy(jobs.get(indexOf(active)));}
    /** 这项任务最近的运行记录，新的在前（有界） */
    public synchronized List<AutomationRun> history(String jobId){
        int index=indexOf(jobId);List<AutomationRun> source=jobs.get(index).runs;
        List<AutomationRun> out=new ArrayList<AutomationRun>();
        if(source!=null)for(int i=source.size()-1;i>=0;i--)if(source.get(i)!=null)out.add(copy(source.get(i)));
        return out;
    }
    /** 这项任务下一次会触发的时刻（盘上的 nextFireAt；内存里的排程和它一起改，见 {@link #commit(List, String, Long)}）。
     *  从没排过（新账本）或 kind=file 时为 0；等不到下一次时为 -1 */
    public synchronized long nextFireAt(String jobId){return jobs.get(indexOf(jobId)).nextFireAt;}
    /** 离下一次需要调度器醒过来的时刻还有多久（毫秒）：进行中的运行的重试时刻、各项任务的下一次触发，取最早的。没有要等的时候返回 -1 */
    public synchronized long nextWakeupMillis(long now){
        long best=-1;
        for(Job j:jobs){
            if(j.retryAt>0&&j.retryAt>now)best=best<0?j.retryAt:Math.min(best,j.retryAt);
            Long at=next.get(j.id);
            if(j.enabled&&at!=null&&at>=0&&at>now)best=best<0?at:Math.min(best,at);
        }
        return best;
    }
    private int indexOf(String id){
        for(int i=0;i<jobs.size();i++)if(Objects.equals(id,jobs.get(i).id))return i;
        throw new IllegalArgumentException("任务已不存在，请刷新列表");
    }
    private Job copy(Job j){return G.fromJson(G.toJson(j),Job.class);}
    private void reset(String id){next.remove(id);seen.remove(id);stableAt.remove(id);anchor.remove(id);}
    /** 换上新的任务表并落盘。写不成时内存里还是改之前的样子（核对出冲突时是盘上的内容 + 本实例正在跑的那一条记录），见 {@link #save(List)} */
    private void commit(List<Job> candidate)throws IOException {save(candidate);}
    public void configure(String json,String fingerprint) throws IOException {
        exclusive(() -> { configureLocked(json, fingerprint); return null; });
    }
    private void configureLocked(String json,String fingerprint)throws IOException {
        requireOwner();
        syncWithDisk();
        Job[] parsed=G.fromJson(json,Job[].class);if(parsed==null||parsed.length>10)throw new IllegalArgumentException("最多10个计划任务");Set<String> ids=new HashSet<String>();List<Job> candidate=new ArrayList<Job>();
        for(Job j:parsed){if(j.id==null)j.id=UUID.randomUUID().toString();if(!j.id.matches("[A-Za-z0-9-]+")||!ids.add(j.id))throw new IllegalArgumentException("任务ID非法/重复");
            // 整表导入没有用户逐项确认这一步：扩展授权只能在工作台里给
            if(j.grants!=null&&!j.grants.isEmpty())throw new IllegalArgumentException(GRANTS_NEED_USER);
            String problem=fieldProblem(j);if(problem!=null)throw new IllegalArgumentException("需要timer/file/cron、正整数分钟、非空提示词及只读工具列表："+problem);
            if("file".equals(j.kind))watchFingerprint(j.watchDir,j.watchDepth);j.modelFingerprint=fingerprint;j.enabled=false;j.status="disabled";j.lastRun=0;j.deliverDir="";j.grantsProof=null;
            // WP14：导入的是全新的定义；运行历史和排程状态不带进来
            j.definitionVersion=1;j.runs=new ArrayList<AutomationRun>();j.activeRunId=null;j.retryAt=0;j.nextFireAt=0;
            candidate.add(j);}
        if(active!=null)throw new IllegalArgumentException("计划任务运行中，先暂停该任务");commit(candidate);next.clear();seen.clear();stableAt.clear();anchor.clear();
    }
    public void enable(boolean enabled) throws IOException {
        exclusive(() -> {
            requireOwner();
            syncWithDisk();
            List<Job> candidate=new ArrayList<Job>();
            for(Job original:jobs){Job j=copy(original);j.enabled=enabled;if(!j.id.equals(active)){j.status=enabled?"armed":"disabled";j.retryAt=0;j.nextFireAt=0;}candidate.add(j);}
            commit(candidate);next.clear();seen.clear();stableAt.clear();anchor.clear();
            return null;
        });
    }
    /** 第一次见到一项 cron 任务（刚启用、刚启动）时它的“下一次”是哪一刻。正好落在触发的那一分钟里就算这一分钟：
     *  迟到一个 tick 照样跑（否则 9 点整启用 / 启动的任务，当天这一次会被算到明天）；过了那一分钟才来的不补——
     *  程序关着时错过的那些不追。永远等不到返回 -1 */
    static long firstFire(String cron,long now){return firstFire(cron,now,ZoneId.systemDefault());}
    static long firstFire(String cron,long now,ZoneId zone){
        long inside=CronExpr.nextAfter(cron,now-60000L,zone);
        return inside>=0&&inside<=now?inside:CronExpr.nextAfter(cron,now,zone);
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
