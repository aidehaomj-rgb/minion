package com.minion.core.team;

import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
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

        Teammate(String team, String name, Thread thread, TeamMailbox mailbox) {
            this.team = team;
            this.name = name;
            this.thread = thread;
            this.mailbox = mailbox;
        }
        public String status() { return status; }
    }

    private final Path teamsRoot;
    private final String workDir;
    private final Config config;
    private final Supplier<ModelConfig> modelSupplier;
    private final Function<ModelConfig,LlmClient> clientFactory;
    private final Map<String, Teammate> teammates = new ConcurrentHashMap<String, Teammate>();
    private final List<String> eventLog = new CopyOnWriteArrayList<String>();
    private final Object wakeLock = new Object();

    public TeammateRunner(String workDir, Config config) {
        this(workDir,config,null,null);
    }

    public TeammateRunner(String workDir,Config config,Supplier<ModelConfig> modelSupplier,
                           Function<ModelConfig,LlmClient> clientFactory) {
        this.workDir = workDir;
        this.config = config;
        this.modelSupplier=modelSupplier;
        this.clientFactory=clientFactory;
        this.teamsRoot = Paths.get(workDir, ".minion", "teams");
        if (config != null) TeamDeliveryLedger.maxDeliveryAttempts = config.teamOutboxMaxAttempts();
    }

    /** 启动一个 teammate（线程即返回；线程内跑 AgentLoop 消费邮箱消息） */
    public Teammate start(String team, String name) {
        String key=key(team,name);
        return teammates.compute(key, (n, existing) -> {
            if (existing != null && existing.thread.isAlive()) return existing;
            TeamMailbox mailbox = new TeamMailbox(teamsRoot, team);
            final Teammate holder = new Teammate(team, name, null, mailbox);
            Thread t = new Thread(() -> runTeammate(team, holder),
                    "minion-teammate-" + n);
            t.setDaemon(true);
            holder.thread = t;   // 构造后注入（volatile 保证可见性）
            t.start();
            eventLog.add("started: " + n);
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
        eventLog.add("stopped: " + t.team + ":" + t.name);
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
        final String leaseOwner = "minion-teammate-" + self.name + "@" + Long.toHexString(System.currentTimeMillis());
        final TeamDeliveryLedger ledger = self.mailbox.ledger();
        final TeamDeliveryLedger.Sender sender = (from, to, type, text) -> {
            if (!deliverReply(self, from, to, type, text))
                throw new IOException("回执写回 " + to + " 的邮箱失败（已重试 " + REPLY_ATTEMPTS + " 次）");
        };
        try {
            int interrupted = ledger.recoverInterrupted(self.name, "重启时执行状态不明，不自动重放");
            if (interrupted > 0) {
                eventLog.add("recovery: " + team + ":" + self.name + " " + interrupted + " 条执行停在 interrupted_needs_review");
                DiagnosticLog.warn("teammate", self.name + " 重启时发现 " + interrupted + " 条状态不明的执行，已标为待人工核对，不重跑");
            }
        } catch (IOException recoveryRequired) {
            self.status = "recovery_required";
            eventLog.add("recovery_required: " + team + ":" + self.name + " " + recoveryRequired.getMessage());
            return;
        }
        while (self.running.get()) {
            try {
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
                        // 这条消息已有尝试：结果已落盘只补投；其余终态不重跑（人工核对），游标照常推进
                        if (TeamDeliveryLedger.RETURNED_PENDING.equals(latest.status)) {
                            if (ledger.deliverPending(self.name, sender)) {
                                self.mailbox.ack(self.name, msg.messageId);
                                eventLog.add("reply-redelivered: " + team + ":" + self.name + " id=" + msg.messageId);
                            } else eventLog.add("reply-undelivered: " + team + ":" + self.name + " id=" + msg.messageId);
                        } else {
                            eventLog.add("skipped: " + team + ":" + self.name + " id=" + msg.messageId + " 已有尝试 " + latest.status
                                    + "，不重复执行（需人工核对）");
                            self.mailbox.ack(self.name, msg.messageId);
                        }
                        continue;
                    }
                    TeamDeliveryLedger.ExecutionAttempt attempt = ledger.begin(self.name, msg.messageId, leaseOwner, false);
                    if (attempt == null) continue;   // 并发下别的线程刚拿到租约
                    ledger.markRunning(self.name, attempt.attemptId);
                    self.status = "working";
                    try {
                        String reply = executeOneTurn(team, self, msg.from, msg.text);
                        ledger.persistResult(self.name, attempt.attemptId, msg.messageId, msg.from, reply);
                    } catch (Exception messageFailure) {
                        // 单条毒丸消息不能永久重放：记失败（副作用不确定）并确认跳过，lead 可重新派发
                        ledger.finish(self.name, attempt.attemptId, TeamDeliveryLedger.FAILED, "unknown", messageFailure.getMessage());
                        self.status = "error";
                        eventLog.add("message-failed: " + team + ":" + self.name
                                + " id=" + msg.messageId + " cause=" + messageFailure.getMessage());
                        DiagnosticLog.warn("teammate", self.name + " 消息处理失败，已跳过: " + messageFailure.getMessage());
                        self.mailbox.ack(self.name, msg.messageId);
                        continue;
                    }
                    if (ledger.deliverPending(self.name, sender)) {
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
        self.status = "stopped";
    }

    /** 补投 outbox 里 pending 的结果；投完才推进对应消息的游标 */
    private void flushOutbox(String team, Teammate self, TeamDeliveryLedger ledger, TeamDeliveryLedger.Sender sender) throws IOException {
        List<TeamDeliveryLedger.OutboxRecord> pending = new java.util.ArrayList<TeamDeliveryLedger.OutboxRecord>();
        for (TeamDeliveryLedger.OutboxRecord r : ledger.outbox(self.name))
            if (TeamDeliveryLedger.OUTBOX_PENDING.equals(r.status)) pending.add(r);
        if (pending.isEmpty()) return;
        if (!ledger.deliverPending(self.name, sender)) {
            eventLog.add("reply-undelivered: " + team + ":" + self.name + " " + pending.size() + " 条结果仍在 outbox");
            return;
        }
        for (TeamDeliveryLedger.OutboxRecord r : pending) {
            // 结果已送达：消息游标可以越过它（receive 按游标取，这里只推进到该条）
            self.mailbox.ack(self.name, r.messageId);
            eventLog.add("reply-redelivered: " + team + ":" + self.name + " id=" + r.messageId);
        }
    }

    /** 回执投递：最多 {@link #REPLY_ATTEMPTS} 次、间隔 {@link #REPLY_RETRY_MS}；被停（中断）或仍失败返回 false */
    static boolean deliverReply(Teammate self, String from, String to, String type, String text) {
        for (int attempt = 1; ; attempt++) {
            try {
                self.mailbox.send(from, to, type, text);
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
        return deliverReply(self, self.name, msg.from, "text", reply);
    }

    /** 单轮执行：构造独立 AgentLoop（受限工具集）跑一次 prompt */
    private String executeOneTurn(String team, Teammate self, String from, String prompt) {
        final String name = self.name;
        LlmClient llm=null;
        com.minion.core.agent.AgentLoop loop=null;
        try {
            Workspace workspace = new Workspace(workDir);
            ModelConfig mc=modelSupplier==null?legacyModel():modelSupplier.get();
            if(mc==null)return "执行失败: 没有可用模型配置";
            llm=clientFactory==null?new DeepSeekClient(
                    mc.url,mc.apiKey,mc.modelName,mc.thinking,mc.reasoningEffort,
                    mc.provider,mc.maxOutputTokens,mc.sessionId):clientFactory.apply(mc);
            ToolRegistry registry = new ToolRegistry();
            registry.register(new com.minion.core.tools.ReadTool(workspace));
            registry.register(new com.minion.core.tools.GlobTool(workspace));
            registry.register(new com.minion.core.tools.GrepTool(workspace));
            // 2026-12-03 §4.3：成员可以自己的名义发消息；TeamCreate / TeamDelete / shutdown_request 只对 lead 开放，这里不注册
            registry.register(new TeamTools.SendMessageTool(workDir, this::wake, name));
            ConfirmGate gate = new ConfirmGate(config,
                    new ConfirmUi() {
                        @Override public Decision ask(String message) { return Decision.REJECT; }
                    });
            Session session = Session.create(workDir, mc.modelName);
            session.modelDisplayName = mc.displayName;
            loop = new com.minion.core.agent.AgentLoop(
                    llm, registry, new SystemPromptBuilder(workDir + "/project.md"),
                    gate, new com.minion.core.cli.HeadlessUi(null, session.id), null, workspace, session);
            loop.disableInteractiveQuestions(
                    "团队后台成员无人值守，必须使用现有资料继续；缺少信息时在回复中明确列出并交回 lead");
            // §10.9 持续信任：仅续用已批准 Hook 指纹（无弹窗；新/变化项在 teammate 内保持禁用）
            if (Boolean.parseBoolean(config.get("trust.store.v2", "true"))) {
                loop.ccHookSystem().attachTrustStore(
                        com.minion.core.security.ProjectTrustStore.load(Paths.get(workDir)));
                loop.ccHookSystem().tryResumeFromTrust();
            }
            loop.roundLimit = 50;
            self.lastLoop.set(loop);   // §4.7 TeammateIdle 通知借用
            loop.runUserTurn("[teammate:" + name + "]\n角色要求: "+TeamPresets.rolePrompt(name)
                    +"\n来自 "+from+" 的任务:\n"+prompt);
            boolean ok = loop.lastTurnSucceeded();
            // 取最后 assistant 消息
            for (int i = session.messages.size() - 1; i >= 0; i--) {
                com.minion.core.llm.Message m = session.messages.get(i);
                if (m.role == com.minion.core.llm.Message.Role.ASSISTANT
                        && m.content != null && !m.content.trim().isEmpty())
                    return (ok ? "" : "[部分完成] ") + m.content;
            }
            return ok ? "（完成，无文本输出）" : "（执行失败）";
        } catch (Exception e) {
            return "执行异常: " + e.getMessage();
        } finally {
            notifyIdle(team,self,loop);
            self.lastLoop.compareAndSet(loop,null);
            if(loop!=null)try{loop.shutdown();}catch(Exception ignored){ }
            if(llm!=null)try{llm.close();}catch(Exception ignored){ }
        }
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
