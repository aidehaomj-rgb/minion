package com.minion.core.team;

import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Teammate 线程生命周期（v2.4 §8.3 Win7 实现）：独立 Java 线程跑独立 AgentLoop 实例
 * （不 spawn tmux）——独立 Session/LlmClient/工具注册表/权限上下文；共享连接池由全局
 * Runtime 持有，成员退出不关闭共享资源。用条件变量唤醒轮询邮箱（§8.3：跨进程场景才
 * 2s 轮询兜底）。
 */
public final class TeammateRunner {

    /** 回执投递次数与间隔（邮箱锁被别的进程占着时 TeamMailbox 最多等 5 秒才报错） */
    static final int REPLY_ATTEMPTS = 3;
    static final long REPLY_RETRY_MS = 700;

    /** 单个 teammate 的运行时状态 */
    public static final class Teammate {
        public final String name, team;
        public volatile Thread thread;   // 构造后注入（start() 时）
        final TeamMailbox mailbox;
        final AtomicBoolean running = new AtomicBoolean(true);
        volatile String status = "starting";
        volatile String lastResult = "";
        /** 最近一轮的 loop（§4.7 TeammateIdle 通知借用其 ccHookSystem） */
        final java.util.concurrent.atomic.AtomicReference<com.minion.core.agent.AgentLoop> lastLoop =
                new java.util.concurrent.atomic.AtomicReference<com.minion.core.agent.AgentLoop>();
        /** 同一成员跨消息复用的 Session / AgentLoop / client（长任务可靠性 D）。 */
        PersistentRuntime runtime;
        final Object runtimeLock = new Object();
        /** W13：按成员名推断的工具角色（TeamRole.REVIEWER / CODER / OFFICE），启动时填 */
        volatile String role = TeamRole.DEFAULT;
        /** W13：这个成员的执行根（coder 的 worktree、office 的输出目录）；只读成员为 null */
        volatile String executionRoot;

        Teammate(String team, String name, Thread thread, TeamMailbox mailbox) {
            this.team = team;
            this.name = name;
            this.thread = thread;
            this.mailbox = mailbox;
        }
        public String status() { return status; }
        public String role() { return role; }
    }

    /** 一个成员独占的持久运行时；只由该成员的线程使用，关闭时只释放自己的资源。 */
    private final class PersistentRuntime implements AutoCloseable {
        final ModelConfig model;
        final String fingerprint;
        final Session session;
        final SessionStore store;
        final LlmClient llm;
        final com.minion.core.agent.AgentLoop loop;
        /** W13：执行根（可信根）和给这个成员的隔离说明；只读成员两者都是 null */
        final String executionRoot, isolationNote;
        private boolean closed;

        PersistentRuntime(ModelConfig model,String fingerprint, Session session,SessionStore store,
                          LlmClient llm,com.minion.core.agent.AgentLoop loop,String executionRoot,String isolationNote){
            this.model=model;this.fingerprint=fingerprint;this.session=session;this.store=store;this.llm=llm;this.loop=loop;
            this.executionRoot=executionRoot;this.isolationNote=isolationNote;
        }

        synchronized void checkpoint() {
            if(closed)return;
            try{loop.persistSession();}catch(Exception failed){
                DiagnosticLog.warn("teammate","成员检查点保存失败: "+failed.getMessage());
            }
        }

        @Override public synchronized void close(){
            if(closed)return;
            checkpoint();
            closed=true;
            try{loop.shutdown();}catch(Exception ignored){ }
            try{llm.close();}catch(Exception ignored){ }
        }
    }

    private final Path teamsRoot;
    private final String workDir;
    private final Config config;
    private final Supplier<ModelConfig> modelSupplier;
    private final Function<ModelConfig,LlmClient> clientFactory;
    private final Supplier<com.minion.core.agent.AgentRunBudget> budgetSupplier;
    /** W13：主界面的确认界面（可为 null = 没有界面，问 = 拒）。成员遇到需要用户决定的操作时带着「团队成员:…」来源冒泡到这里 */
    private final Supplier<ConfirmUi> confirmUiSupplier;
    /** W13：角色工具注册完之后再登记别的工具（测试 / 扩展用）；参数是角色和注册表 */
    private volatile java.util.function.BiConsumer<String,ToolRegistry> extraToolRegistrar;
    private final Map<String, Teammate> teammates = new ConcurrentHashMap<String, Teammate>();
    private final List<String> eventLog = new CopyOnWriteArrayList<String>();
    private final Object wakeLock = new Object();

    public TeammateRunner(String workDir, Config config) {
        this(workDir,config,null,null,null);
    }

    public TeammateRunner(String workDir,Config config,Supplier<ModelConfig> modelSupplier,
                           Function<ModelConfig,LlmClient> clientFactory) {
        this(workDir,config,modelSupplier,clientFactory,null);
    }

    public TeammateRunner(String workDir,Config config,Supplier<ModelConfig> modelSupplier,
                           Function<ModelConfig,LlmClient> clientFactory,
                           Supplier<com.minion.core.agent.AgentRunBudget> budgetSupplier) {
        this(workDir,config,modelSupplier,clientFactory,budgetSupplier,null);
    }

    public TeammateRunner(String workDir,Config config,Supplier<ModelConfig> modelSupplier,
                           Function<ModelConfig,LlmClient> clientFactory,
                           Supplier<com.minion.core.agent.AgentRunBudget> budgetSupplier,
                           Supplier<ConfirmUi> confirmUiSupplier) {
        this.workDir = workDir;
        this.config = config;
        this.modelSupplier=modelSupplier;
        this.clientFactory=clientFactory;
        this.budgetSupplier=budgetSupplier;
        this.confirmUiSupplier=confirmUiSupplier;
        this.teamsRoot = Paths.get(workDir, ".minion", "teams");
        if (config != null) {
            TeamDeliveryLedger.maxDeliveryAttempts = config.teamOutboxMaxAttempts();
            TeamDeliveryLedger.leaseTtlMillis = config.teamLeaseTtlMillis();
            TeamDeliveryLedger.leaseHeartbeatMillis = config.teamLeaseHeartbeatMillis();
        }
    }

    /** 启动一个 teammate（线程即返回；线程内跑 AgentLoop 消费邮箱消息） */
    public Teammate start(String team, String name) {
        String key=key(team,name);
        return teammates.compute(key, (n, existing) -> {
            if (existing != null && existing.thread.isAlive()) return existing;
            TeamMailbox mailbox = new TeamMailbox(teamsRoot, team);
            final Teammate holder = new Teammate(team, name, null, mailbox);
            holder.role = TeamRole.of(name);
            Thread t = new Thread(() -> runTeammate(team, holder),
                    "minion-teammate-" + n);
            t.setDaemon(true);
            holder.thread = t;   // 构造后注入（volatile 保证可见性）
            t.start();
            eventLog.add("started: " + n + "（角色 " + holder.role + "）");
            return holder;
        });
    }

    /** 停止一个 teammate（shutdown_request 消息 + 线程 join） */
    public void stop(String name) {
        Teammate t = null;
        for (String key : new java.util.ArrayList<String>(teammates.keySet()))
            if (key.equals(name)||key.endsWith(":"+name)) { t=teammates.remove(key); break; }
        if (t == null) return;
        stopHolder(t);
    }
    private void stopHolder(Teammate t) {
        t.running.set(false);
        wake();
        com.minion.core.agent.AgentLoop loop=t.lastLoop.get();
        if(loop!=null)loop.interrupt();
        if(t.thread!=null)t.thread.interrupt();
        try { t.thread.join(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if(t.thread==null||!t.thread.isAlive()){
            closeRuntime(t);
            eventLog.add("stopped: " + t.team + ":" + t.name);
        }else{
            eventLog.add("stop-timeout: " + t.team + ":" + t.name+"（线程未在 5 秒内退出，资源保持到线程自行收尾）");
        }
    }

    /** 停止全部 */
    public void stopAll() {
        for (String key : new java.util.ArrayList<String>(teammates.keySet())) {
            Teammate t = teammates.remove(key);
            if (t != null) stopHolder(t);
        }
    }

    /** Wake all teammate loops immediately after a mailbox write. */
    public void wake() {
        synchronized (wakeLock) { wakeLock.notifyAll(); }
    }

    /** Stop only members belonging to one team. */
    public void stopTeam(String team) {
        for (Teammate t : new java.util.ArrayList<Teammate>(teammates.values()))
            if (team.equals(t.team)) {
                teammates.remove(key(team,t.name));
                stopHolder(t);
            }
    }

    public Map<String, Teammate> active() { return teammates; }
    public List<String> events() { return eventLog; }
    public Map<String, Teammate> active(String team) {
        Map<String,Teammate> out=new java.util.LinkedHashMap<String,Teammate>();
        for(Teammate t:teammates.values())if(team.equals(t.team))out.put(t.name,t);
        return out;
    }

    /** teammate 线程主循环（2026-12-03 开发说明 §4.2 的 ack 与恢复规则）：
     *  收到消息 → 取执行租约（同一 messageId 不重复启动）→ 跑一轮 → 结果先落 outbox → 投递成功才 ack。
     *  投不出去：不 ack、不重跑，下一轮先补投；崩溃在 ack 前：重启时 leased/running 转 interrupted_needs_review，不自动重放。 */
    private void runTeammate(String team, Teammate self) {
        final String leaseOwner = "minion-teammate-" + self.name + "@" + java.util.UUID.randomUUID();
        final TeamDeliveryLedger ledger = self.mailbox.ledger();
        final WorkerLease workerLease;
        try {
            workerLease = WorkerLease.acquire(teamsRoot.resolve(team).resolve("workers"), self.name);
        } catch (IOException occupied) {
            self.status = "recovery_required";
            eventLog.add("worker-lock: " + team + ":" + self.name + " " + occupied.getMessage());
            DiagnosticLog.warn("teammate", self.name + " 成员级锁不可用，本 Runner 不消费邮箱: " + occupied.getMessage());
            return;
        }
        final TeamDeliveryLedger.Sender sender = (deliveryId, from, to, type, text) -> {
            if (!deliverReply(self, deliveryId, from, to, type, text))
                throw new IOException("回执写回 " + to + " 的邮箱失败（已重试 " + REPLY_ATTEMPTS + " 次）");
        };
        final Set<String> reportedSkips = new HashSet<String>();
        try {
          while (self.running.get()) {
            try {
                int interrupted = ledger.recoverInterrupted(self.name, "租约已过期，执行状态不明，不自动重放");
                if (interrupted > 0) {
                    eventLog.add("recovery: " + team + ":" + self.name + " " + interrupted + " 条过期租约停在 interrupted_needs_review");
                    DiagnosticLog.warn("teammate", self.name + " 发现 " + interrupted + " 条过期执行，已标为待人工核对，不重跑");
                }
                // 上一轮没投出去的结果（锁被占 / 崩溃前）：先补投，不重跑
                flushOutbox(team, self, ledger, sender);
                List<TeamMailbox.Message> incoming = self.mailbox.receive(self.name);
                for (TeamMailbox.Message msg : incoming) {
                    if (!self.running.get()) break;
                    if ("shutdown_request".equals(msg.type)) {
                        self.status = "shutting-down";
                        self.running.set(false);
                        self.mailbox.ack(self.name, msg.messageId);
                        break;
                    }
                    TeamDeliveryLedger.ExecutionAttempt latest = ledger.latestFor(self.name, msg.messageId);
                    if (latest != null) {
                        // 已有结果只补投；没有 delivered outbox 的消息绝不推进游标。
                        if (TeamDeliveryLedger.RETURNED_PENDING.equals(latest.status)) {
                            TeamDeliveryLedger.DeliveryResult delivered = ledger.deliverPending(self.name, sender);
                            if (delivered.delivered(msg.messageId)) {
                                self.mailbox.ack(self.name, msg.messageId);
                                eventLog.add("reply-redelivered: " + team + ":" + self.name + " id=" + msg.messageId);
                            } else {
                                eventLog.add("reply-undelivered: " + team + ":" + self.name + " id=" + msg.messageId);
                            }
                        } else {
                            if (ledger.deliveredFor(self.name, msg.messageId)) {
                                self.mailbox.ack(self.name, msg.messageId);
                                eventLog.add("reply-reconciled: " + team + ":" + self.name + " id=" + msg.messageId);
                            } else if (reportedSkips.add(msg.messageId)) {
                                eventLog.add("skipped: " + team + ":" + self.name + " id=" + msg.messageId + " 已有尝试 " + latest.status
                                        + "，没有 delivered 结果，不重复执行且不 ack（需人工核对）");
                            }
                        }
                        continue;
                    }
                    TeamDeliveryLedger.ExecutionAttempt attempt = ledger.begin(self.name, msg.messageId, leaseOwner, false);
                    if (attempt == null) continue;   // 并发下别的线程刚拿到租约
                    ledger.markRunning(self.name, attempt.attemptId, leaseOwner);
                    self.status = "working";
                    final LeaseHeartbeat heartbeat = new LeaseHeartbeat(ledger, self.name, attempt.attemptId, leaseOwner);
                    heartbeat.start();
                    try {
                        String reply;
                        try {
                            reply = executeOneTurn(team, self, msg.from, msg.text);
                        } catch (Exception messageFailure) {
                            reply = "执行异常: " + messageFailure.getMessage();
                            eventLog.add("message-failed: " + team + ":" + self.name
                                    + " id=" + msg.messageId + " cause=" + messageFailure.getMessage());
                        }
                        heartbeat.assertHealthy();
                        ledger.persistResult(self.name, attempt.attemptId, msg.messageId, msg.from, reply);
                    } catch (Exception persistenceFailure) {
                        // 业务失败也要先落 outbox；落盘失败则消息与租约都保留，绝不 ack。
                        self.status = "persistence-failed";
                        eventLog.add("persistence-failed: " + team + ":" + self.name
                                + " id=" + msg.messageId + " cause=" + persistenceFailure.getMessage());
                        DiagnosticLog.warn("teammate", self.name + " 结果持久化失败，不 ack: " + persistenceFailure.getMessage());
                        return;
                    } finally {
                        heartbeat.close();
                    }
                    TeamDeliveryLedger.DeliveryResult delivered = ledger.deliverPending(self.name, sender);
                    if (delivered.delivered(msg.messageId)) {
                        self.mailbox.ack(self.name, msg.messageId);
                        self.status = "idle";
                    } else {
                        eventLog.add("reply-undelivered: " + team + ":" + self.name + " id=" + msg.messageId + " to=" + msg.from);
                        DiagnosticLog.warn("teammate", self.name + " 的回执没能写回 " + msg.from
                                + " 的邮箱；结果已落盘在 outbox，不 ack、不重跑，下一轮先补投");
                        self.status = "outbox-pending";
                    }
                }
                synchronized (wakeLock) {
                    if (self.running.get()) wakeLock.wait(2000); // condition wake; 2s cross-process fallback
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                break;
            } catch (IOException io) {
                // 邮箱 / 账本损坏或锁长期被占：不丢数据、不退出，记下原因后等一会再试
                DiagnosticLog.warn("teammate", self.name + " 邮箱/账本暂不可用: " + io.getMessage());
                eventLog.add("recovery_required: " + team + ":" + self.name + " " + io.getMessage());
                self.status = "recovery_required";
                try { Thread.sleep(5000); } catch (InterruptedException ie) { break; }
            } catch (Exception e) {
                DiagnosticLog.warn("teammate", self.name + " 异常: " + e.getMessage());
                self.status = "error";
                try { Thread.sleep(5000); } catch (InterruptedException ie) { break; }
            }
          }
        } finally {
            workerLease.close();
        }
        closeRuntime(self);
        self.status = "stopped";
    }

    /** 成员级跨进程独占锁：进程崩溃由 OS 自动释放，正常退出在 finally 释放。 */
    private static final class WorkerLease implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;

        private WorkerLease(FileChannel channel, FileLock lock) {
            this.channel = channel;
            this.lock = lock;
        }

        static WorkerLease acquire(Path workerRoot, String name) throws IOException {
            Files.createDirectories(workerRoot);
            Path lockFile = workerRoot.resolve(name + ".runner.lock");
            FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                FileLock lock = channel.tryLock();
                if (lock == null) {
                    channel.close();
                    throw new IOException("同一团队成员正由另一个 Minion 进程运行: " + name);
                }
                return new WorkerLease(channel, lock);
            } catch (java.nio.channels.OverlappingFileLockException occupied) {
                channel.close();
                throw new IOException("同一团队成员在本进程内已有 Runner: " + name);
            } catch (IOException failed) {
                try { channel.close(); } catch (IOException ignored) { }
                throw failed;
            }
        }

        @Override public void close() {
            try { lock.release(); } catch (IOException ignored) { }
            try { channel.close(); } catch (IOException ignored) { }
        }
    }

    /** 执行期间独立续租；续租失败会阻止结果持久化/ack，避免失效 owner 继续提交。 */
    private static final class LeaseHeartbeat implements AutoCloseable {
        private final TeamDeliveryLedger ledger;
        private final String agent, attemptId, owner;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final java.util.concurrent.atomic.AtomicReference<IOException> failure =
                new java.util.concurrent.atomic.AtomicReference<IOException>();
        private Thread thread;

        LeaseHeartbeat(TeamDeliveryLedger ledger, String agent, String attemptId, String owner) {
            this.ledger = ledger; this.agent = agent; this.attemptId = attemptId; this.owner = owner;
        }

        void start() {
            thread = new Thread(new Runnable() {
                @Override public void run() {
                    while (running.get()) {
                        long wait = Math.max(250L, TeamDeliveryLedger.leaseHeartbeatMillis);
                        try { Thread.sleep(wait); }
                        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return; }
                        if (!running.get()) return;
                        try {
                            if (!ledger.heartbeat(agent, attemptId, owner)) {
                                failure.compareAndSet(null, new IOException("执行租约已失效: " + attemptId));
                                return;
                            }
                        } catch (IOException failed) {
                            failure.compareAndSet(null, failed);
                            return;
                        }
                    }
                }
            }, "minion-team-lease-" + agent);
            thread.setDaemon(true);
            thread.start();
        }

        void assertHealthy() throws IOException {
            IOException failed = failure.get();
            if (failed != null) throw failed;
        }

        @Override public void close() {
            running.set(false);
            if (thread != null) {
                thread.interrupt();
                try { thread.join(TimeUnit.SECONDS.toMillis(2)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private void closeRuntime(Teammate self){
        synchronized(self.runtimeLock){
            PersistentRuntime runtime=self.runtime;
            self.runtime=null;
            self.lastLoop.set(null);
            if(runtime!=null)runtime.close();
        }
    }

    /** 补投 outbox 里 pending 的结果；投完才推进对应消息的游标 */
    private void flushOutbox(String team, Teammate self, TeamDeliveryLedger ledger, TeamDeliveryLedger.Sender sender) throws IOException {
        List<TeamDeliveryLedger.OutboxRecord> pending = new java.util.ArrayList<TeamDeliveryLedger.OutboxRecord>();
        for (TeamDeliveryLedger.OutboxRecord r : ledger.outbox(self.name))
            if (TeamDeliveryLedger.OUTBOX_PENDING.equals(r.status)) pending.add(r);
        if (pending.isEmpty()) return;
        TeamDeliveryLedger.DeliveryResult result = ledger.deliverPending(self.name, sender);
        if (!result.pendingMessageIds.isEmpty() || !result.deadLetterMessageIds.isEmpty()) {
            eventLog.add("reply-undelivered: " + team + ":" + self.name + " " + pending.size() + " 条结果仍在 outbox");
        }
        for (TeamDeliveryLedger.OutboxRecord r : pending) {
            if (result.delivered(r.messageId)) {
                // 只有 delivered 才能推进消息游标；dead_letter 留待人工重投。
                self.mailbox.ack(self.name, r.messageId);
                eventLog.add("reply-redelivered: " + team + ":" + self.name + " id=" + r.messageId);
            }
        }
    }

    /** 回执投递：最多 {@link #REPLY_ATTEMPTS} 次、间隔 {@link #REPLY_RETRY_MS}；被停（中断）或仍失败返回 false */
    static boolean deliverReply(Teammate self, String deliveryId, String from, String to, String type, String text) {
        for (int attempt = 1; ; attempt++) {
            try {
                self.mailbox.send(from, to, type, text, deliveryId);
                return true;
            } catch (IOException unavailable) {
                if (attempt >= REPLY_ATTEMPTS) return false;
                try { Thread.sleep(REPLY_RETRY_MS); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return false; }
            }
        }
    }

    /** 兼容旧测试 / 调用：以成员名义给 from 回一条 text */
    static boolean deliverReply(Teammate self, TeamMailbox.Message msg, String reply) {
        return deliverReply(self, java.util.UUID.randomUUID().toString(), self.name, msg.from, "text", reply);
    }

    /** 测试 / 扩展用：角色工具注册完之后，再按（角色, 注册表）登记别的工具 */
    void extraTools(java.util.function.BiConsumer<String,ToolRegistry> registrar){extraToolRegistrar=registrar;}

    /** 单轮执行：复用成员持久 Session/AgentLoop/client；模型配置变化时只重建本成员的运行时。 */
    private String executeOneTurn(String team, Teammate self, String from, String prompt) {
        final String name = self.name;
        try {
            ModelConfig mc=modelSupplier==null?legacyModel():modelSupplier.get();
            if(mc==null)return "执行失败: 没有可用模型配置";
            PersistentRuntime runtime=runtimeFor(team,self,mc.copy());
            com.minion.core.agent.AgentLoop loop=runtime.loop;
            com.minion.core.agent.AgentRunBudget shared=budgetSupplier==null?null:budgetSupplier.get();
            if(shared!=null)loop.runBudget=shared;
            Session session=runtime.session;
            int fromIndex=session.messages.size();
            // W13：成员是后台线程（问 = 拒）；处在冒泡作用域且主界面支持时，需要用户决定的操作带着来源交给用户。
            // 执行根就是可信根：worktree / 输出目录在 .minion 之下，不这样包的话成员连自己的文件都读写不了
            final java.nio.file.Path trustedRoot=runtime.executionRoot==null?null:java.nio.file.Paths.get(runtime.executionRoot);
            ConfirmGate.nonInteractiveWithin(trustedRoot, () -> ConfirmGate.bubblingFrom(
                    "团队成员:"+team+"/"+name+"/"+self.role, () -> {
                loop.runUserTurn("[teammate:" + name + "]\n角色要求: "+TeamPresets.rolePrompt(name)
                        +"\n工具角色（"+self.role+"）："+TeamRole.brief(self.role)
                        +(runtime.isolationNote==null?"":"\n"+runtime.isolationNote)
                        +"\n来自 "+from+" 的任务:\n"+prompt);
                return null;
            }));
            boolean ok = loop.lastTurnSucceeded();
            String reply=null;
            // 只取本轮新追加的 assistant 消息，不能拿到上一轮结论
            for (int i = session.messages.size() - 1; i >= fromIndex; i--) {
                com.minion.core.llm.Message m = session.messages.get(i);
                if (m.role == com.minion.core.llm.Message.Role.ASSISTANT
                        && m.content != null && !m.content.trim().isEmpty()) {
                    reply=(ok ? "" : "[部分完成] ") + m.content;break;
                }
            }
            runtime.checkpoint();
            reply=reply!=null?reply:(ok ? "（完成，无文本输出）" : "（执行失败）");
            self.lastResult=reply;
            notifyIdle(team,self,loop);
            return reply;
        } catch (Exception e) {
            return "执行异常: " + e.getMessage();
        }
    }

    private PersistentRuntime runtimeFor(String team,Teammate self,ModelConfig model)throws Exception{
        synchronized(self.runtimeLock){
            String fingerprint=fingerprint(model);
            PersistentRuntime current=self.runtime;
            if(current!=null&&!current.closed&&fingerprint.equals(current.fingerprint))return current;
            if(current!=null)current.close();
            PersistentRuntime created=createRuntime(team,self,model,fingerprint);
            self.runtime=created;
            self.lastLoop.set(created.loop);
            return created;
        }
    }

    private PersistentRuntime createRuntime(String team,Teammate self,ModelConfig model,String fingerprint)throws Exception{
        Workspace workspace=new Workspace(workDir);
        Path workerRoot=teamsRoot.resolve(team).resolve("workers").resolve(safeName(self.name));
        Path sessions=workerRoot.resolve("sessions");
        SessionStore store=new SessionStore(sessions);
        String stableId="worker-"+java.util.UUID.nameUUIDFromBytes(
                (team+":"+self.name).getBytes(StandardCharsets.UTF_8)).toString();
        Path sessionFile=sessions.resolve(stableId+".json");
        Session session;
        if(Files.isRegularFile(sessionFile))session=store.load(stableId);
        else{
            session=Session.create(workDir,model.modelName);
            session.id=stableId;
            session.title="团队 "+team+" / "+self.name;
            store.save(session);
        }
        session.workDir=workDir;
        session.modelName=model.modelName;
        session.modelDisplayName=model.displayName;
        session.runtimeModelConfig=model;

        LlmClient llm=null;
        com.minion.core.agent.AgentLoop loop=null;
        try{
            llm=clientFactory==null?new DeepSeekClient(
                    model.url,model.apiKey,model.modelName,model.thinking,model.reasoningEffort,
                    model.provider,model.maxOutputTokens,model.sessionId):clientFactory.apply(model);
            ToolRegistry registry=new ToolRegistry();
            String role=TeamRole.of(self.name);self.role=role;
            String[] isolationNote={null};
            Path executionRoot=registerRoleTools(registry,workspace,team,self,role,isolationNote);
            self.executionRoot=executionRoot==null?null:executionRoot.toString();
            // W13：主界面给了确认界面就用它（成员需要用户决定的操作冒泡过去）；没给仍是“问 = 拒”
            ConfirmUi mainUi=confirmUiSupplier==null?null:confirmUiSupplier.get();
            ConfirmGate gate=new ConfirmGate(config,mainUi==null?new ConfirmUi(){
                @Override public Decision ask(String message){return Decision.REJECT;}
            }:mainUi);
            // 项目 / 本地层权限规则（.minion/settings.json、settings.local.json）和主会话同源（WorkspaceRegistry.buildCtx）。
            // 以前没有注入：成员的规则库只有企业 / 用户两层，项目里写的 deny 对成员不生效（2026-12-10 审计 P1 #25）
            gate.setProjectSettings(Paths.get(workDir, ".minion", "settings.json"), Paths.get(workDir, ".minion", "settings.local.json"));
            // 可信根：coder 是它的 worktree，其余成员是项目目录（只读成员和 office 要读项目里的输入文件；
            // office 能写哪儿由角色口径管）。这条循环整条无人值守：门上记下冒泡来源，工具线程里也按“问即拒 / 冒泡”处理
            java.nio.file.Path trustedRoot=executionRoot==null?Paths.get(workDir):executionRoot;
            gate.setWorkspaceRoot(trustedRoot);
            gate.setUnattended("团队成员:"+team+"/"+self.name+"/"+role,trustedRoot);
            loop=new com.minion.core.agent.AgentLoop(
                    llm,registry,new SystemPromptBuilder(workDir+"/project.md"),
                    gate,new com.minion.core.cli.HeadlessUi(null,session.id),null,workspace,session);
            // coder 回复里引用的是它 worktree 里的文件：相对路径按 worktree 解析。循环的项目级状态（钩子、执行记录、记忆）
            // 仍在主目录——换掉整个工作区会把这些写进待合并的 worktree。改完文件的语法诊断不用管：worktree 在主目录下面，
            // 按主目录工作区算也覆盖得到
            if(executionRoot!=null&&TeamRole.CODER.equals(role))
                loop.setFileScope(new Workspace(executionRoot.toString()));
            loop.setSessionStore(store);
            loop.disableInteractiveQuestions(
                    "团队后台成员无人值守，必须使用现有资料继续；缺少信息时在回复中明确列出并交回 lead");
            loop.resetRunBudgetOnRootTurn = false;
            if(Boolean.parseBoolean(config.get("trust.store.v2","true"))){
                loop.ccHookSystem().attachTrustStore(
                        com.minion.core.security.ProjectTrustStore.load(Paths.get(workDir)));
                loop.ccHookSystem().tryResumeFromTrust();
            }
            loop.roundLimit=50;
            loop.runBudget=budgetSupplier==null?com.minion.core.agent.AgentRunBudget.unlimited():budgetSupplier.get();
            if(loop.runBudget==null)loop.runBudget=com.minion.core.agent.AgentRunBudget.unlimited();
            return new PersistentRuntime(model,fingerprint,session,store,llm,loop,
                    executionRoot==null?null:executionRoot.toString(),isolationNote[0]);
        }catch(Exception failed){
            if(loop!=null)try{loop.shutdown();}catch(Exception ignored){}
            if(llm!=null)try{llm.close();}catch(Exception ignored){}
            throw failed;
        }
    }

    /**
     * W13：按角色给成员配工具（以前所有成员都只有读工具和发消息）。返回执行根——coder 的 worktree、
     * office 的输出目录，只读成员为 null；isolationNote[0] 收到给这个成员的隔离说明（没有就是 null）。
     */
    private Path registerRoleTools(ToolRegistry registry,Workspace workspace,String team,Teammate self,String role,
                                   String[] isolationNote){
        Path executionRoot=null;
        com.minion.core.agent.AgentToolPolicy policy=null;
        Workspace toolWorkspace=workspace;
        List<Tool> gated=new ArrayList<Tool>();
        if(TeamRole.CODER.equals(role)){
            Path worktree=coderWorktree(team,self);
            if(worktree==null){
                // 没有隔离就不放开写：后台成员直接改主目录，出了事没人拦
                isolationNote[0]="当前项目不是 git 仓库（或还没有任何提交），没有隔离 worktree：这次只能查看，不能改代码；"
                        +"要派代码任务请先把项目纳入 git 并提交一次。";
            }else{
                executionRoot=worktree;toolWorkspace=new Workspace(worktree.toString());
                policy=new com.minion.core.agent.AgentToolPolicy(false,
                        "Read,Glob,Grep,Write,Edit,MultiEdit,ApplyPatch,Git,Bash,Build",worktree.toString(),true);
                policy.setMainRoot(workDir);
                isolationNote[0]="你在自己的 git worktree 里工作："+worktree+"。主目录 "+workDir+" 不会自动带上你的改动，也不要去改它；"
                        +"改完在里面用 Bash / Build / Git 验证（不 commit / push），回执里列出改动的文件（绝对路径）和实际跑过的验证，由 lead 决定怎么合入。";
                gated.add(new com.minion.core.tools.WriteTool(toolWorkspace));
                gated.add(new com.minion.core.tools.EditTool(toolWorkspace));
                gated.add(new com.minion.core.tools.MultiEditTool(toolWorkspace));
                gated.add(new com.minion.core.tools.ApplyPatchTool(toolWorkspace));
                gated.add(new com.minion.core.tools.dev.GitTool(toolWorkspace));
                gated.add(new com.minion.core.tools.BashTool(toolWorkspace,null,config));
                gated.add(new com.minion.core.tools.dev.BuildTool(toolWorkspace,
                        new com.minion.core.tools.python.PythonRuntime(config.pythonPath()),
                        new com.minion.core.tools.dev.ProcessTool(toolWorkspace)));
            }
        }else if(TeamRole.OFFICE.equals(role)){
            Path out=teamsRoot.resolve(team).resolve("workers").resolve(safeName(self.name)).resolve("out");
            try{Files.createDirectories(out);}
            catch(IOException cannotCreate){DiagnosticLog.warn("teammate",self.name+" 的输出目录建不出来: "+cannotCreate.getMessage());}
            executionRoot=out;
            policy=new com.minion.core.agent.AgentToolPolicy(false,"Read,Glob,Grep,Write,Edit,Document,Excel",out.toString());
            isolationNote[0]="产物只能写到你的输出目录 "+out+"（用绝对路径）；读取输入文件用项目目录 "+workDir+"。";
            com.minion.core.tools.python.PythonRuntime python=new com.minion.core.tools.python.PythonRuntime(config.pythonPath());
            gated.add(new com.minion.core.tools.WriteTool(workspace));
            gated.add(new com.minion.core.tools.EditTool(workspace));
            gated.add(new com.minion.core.tools.data.DocumentTool(workspace,python,null));
            gated.add(new com.minion.core.tools.data.ExcelTool(workspace,python,null));
        }
        registry.register(new com.minion.core.tools.ReadTool(toolWorkspace));
        registry.register(new com.minion.core.tools.GlobTool(toolWorkspace));
        registry.register(new com.minion.core.tools.GrepTool(toolWorkspace));
        // 成员以自己的运行时身份发信；TeamCreate / TeamDelete / shutdown_request 仍只由 lead 暴露。
        registry.register(new TeamTools.SendMessageTool(workDir,this::wake,self.name));
        // 角色口径：口径外的调用在进权限门禁之前就拒绝；口径内的后面还有门禁和向主界面的冒泡
        for(Tool tool:gated)registry.register(new TeamRoleTools.Gated(tool,policy,role));
        java.util.function.BiConsumer<String,ToolRegistry> extra=extraToolRegistrar;
        if(extra!=null)extra.accept(role,registry);
        return executionRoot;
    }

    /**
     * coder 的隔离 worktree：每个成员一个，从主仓库当前的 HEAD 游离检出，已存在就沿用（lead 合入之前它一直在）。
     * 主目录不是 git 仓库 / 还没有任何提交 / 检出失败：返回 null（调用方按“只能查看”处理），不留半成品。
     */
    private Path coderWorktree(String team,Teammate self){
        Path target=teamsRoot.resolve(team).resolve("worktrees").resolve(safeName(self.name)).toAbsolutePath().normalize();
        try{
            if(Files.isRegularFile(target.resolve(".git"),java.nio.file.LinkOption.NOFOLLOW_LINKS))return target;
            if(Files.exists(target)){DiagnosticLog.warn("teammate",self.name+" 的 worktree 位置被别的东西占着: "+target);return null;}
            java.util.List<String> rootQuery=java.util.Arrays.asList("rev-parse","--show-toplevel");
            com.minion.core.tools.dev.GitCommand.Result top=com.minion.core.tools.dev.GitCommand.run(Paths.get(workDir),rootQuery,30000L,1024*1024);
            if(top.exitCode!=0||top.truncated)return null;
            Path repository=Paths.get(top.text().trim()).toAbsolutePath().normalize();
            if(!com.minion.core.tools.PathsGuard.inside(repository.toString(),target)){
                DiagnosticLog.warn("teammate","worktree 必须在仓库目录之内: "+target+" 仓库: "+repository);return null;
            }
            com.minion.core.tools.dev.GitCommand.Result head=com.minion.core.tools.dev.GitCommand.run(repository,
                    java.util.Arrays.asList("rev-parse","--verify","HEAD"),30000L,1024*1024);
            if(head.exitCode!=0||head.truncated)return null;
            Files.createDirectories(target.getParent());
            com.minion.core.tools.dev.GitCommand.Result added=com.minion.core.tools.dev.GitCommand.run(repository,
                    java.util.Arrays.asList("worktree","add","--detach",target.toString(),head.text().trim()),config.worktreeTimeoutMs(),4*1024*1024);
            if(added.exitCode!=0||added.truncated||!Files.isRegularFile(target.resolve(".git"),java.nio.file.LinkOption.NOFOLLOW_LINKS)){
                discardWorktree(repository,target);
                DiagnosticLog.warn("teammate",self.name+" 的 worktree 检出失败（已清理半成品）: "+added.text().trim());
                return null;
            }
            eventLog.add("worktree: "+team+":"+self.name+" "+target);
            return target;
        }catch(Exception failed){
            DiagnosticLog.warn("teammate",self.name+" 的 worktree 建不出来: "+failed.getMessage());
            return null;
        }
    }

    /** 检出失败留下的半成品：从 git 的 worktree 登记里摘掉，目录还在就删掉（只可能是这次 add 检出来的东西） */
    private static void discardWorktree(Path repository,Path target){
        try{com.minion.core.tools.dev.GitCommand.run(repository,
                java.util.Arrays.asList("worktree","remove","--force",target.toString()),30000L,1024*1024);}catch(Exception ignored){ }
        try{if(Files.exists(target))deleteRecursively(target);}catch(Exception left){DiagnosticLog.warn("teammate","半成品 worktree 没清掉，留给人工核对: "+left.getMessage());}
    }
    private static void deleteRecursively(Path dir)throws IOException{
        if(Files.isDirectory(dir,java.nio.file.LinkOption.NOFOLLOW_LINKS))
            try(java.util.stream.Stream<Path> children=Files.list(dir)){for(Path child:(Iterable<Path>)children::iterator)deleteRecursively(child);}
        Files.deleteIfExists(dir);
    }

    private static String fingerprint(ModelConfig m){
        return String.valueOf(m.displayName)+"\n"+m.url+"\n"+String.valueOf(m.apiKey)+"\n"+m.modelName+"\n"+m.provider+"\n"+m.sessionId+"\n"
                +m.thinking+"\n"+m.reasoningEffort+"\n"+m.maxOutputTokens+"\n"+m.maxContextTokens+"\n"
                +m.compressThreshold+"\n"+m.stableContextTokens+"\n"+m.keepRecentMessages;
    }

    private static String safeName(String value){
        String safe=value==null?"worker":value.replaceAll("[^A-Za-z0-9_.-]","_");
        return safe.length()>80?safe.substring(0,80):safe;
    }

    /** Fire while the turn's AgentLoop is still alive; the holder is cleared immediately after. */
    private void notifyIdle(String team,Teammate self,com.minion.core.agent.AgentLoop loop){
        if(loop==null||!loop.ccHookSystem().enabled()
                ||!loop.ccHookSystem().matches(com.minion.core.hooks.HookSystem.TEAMMATE_IDLE,""))return;
        try{
            com.google.gson.JsonObject payload=new com.google.gson.JsonObject();
            payload.addProperty("team",team);payload.addProperty("teammate",self.name);
            loop.ccHookSystem().run(com.minion.core.hooks.HookSystem.TEAMMATE_IDLE,"",payload);
        }catch(Exception notifyIgnored){ }
    }

    private ModelConfig legacyModel() {
        ModelConfig mc=new ModelConfig();
        mc.displayName=config.get("model.name","deepseek-v4-flash");
        mc.url=config.get("model.url","");
        mc.apiKey=config.get("model.key","");
        mc.modelName=config.get("model.name",mc.displayName);
        mc.thinking=Boolean.parseBoolean(config.get("model.thinking","true"));
        mc.reasoningEffort=config.get("model.reasoningEffort","max");
        mc.provider=config.get("model.provider","");
        try{mc.maxOutputTokens=Integer.parseInt(config.get("model.maxOutputTokens","8192"));}
        catch(NumberFormatException ignored){mc.maxOutputTokens=8192;}
        return mc;
    }

    private static String key(String team,String name){return team+":"+name;}
}
