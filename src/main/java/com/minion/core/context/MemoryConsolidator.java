package com.minion.core.context;

import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.LlmClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 自动记忆空闲整理（开发说明 v2.4 §6.2，memory.dream.enabled；2026-12-02 起默认开）。
 *
 * <p>三重门按成本排序（任一不通过即跳过）：
 * <ol>
 * <li>时间门：距上次整理 ≥{@code memory.dream.minHours}（默认 24h；锁文件 mtime 即上次时间）
 * <li>会话门：mtime 晚于上次整理的会话转录 ≥5 个（排除当前会话；目录扫描 10min 节流）
 * <li>进程锁：.minion/.consolidate-lock 内容为持有者 PID——1h 内活 PID 持锁跳过，
 *     死 PID 可抢占；写后回读验 PID 防双抢；失败回滚 mtime
 * </ol>
 * 通过后执行整理：先读上次整理之后的新会话提炼候选记忆（W16，{@link AutoDreamExtractor}；没给模型时跳过），
 * 再合并重复描述、删除已空条目、重建 MEMORY.md 索引。
 * 受限子代理 fork 版随多代理切片接入；本实现为同进程受限执行（只触碰记忆目录与会话快照的只读视图）。
 */
public final class MemoryConsolidator {

    public static final int MIN_SESSIONS = 5;
    public static final long LOCK_ALIVE_MILLIS = 3600_000L;

    /** 正在整理的项目（每个项目同时只跑一个） */
    private static final java.util.Set<Path> DREAMING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final Path memoryDir;
    private final Path lockFile;
    private final Path projectRoot;
    private final String currentSessionId;
    private final int minHours;
    /** W16：提炼候选记忆用的侧路模型（null=只重建索引，不读会话） */
    private final LlmClient dreamer;
    private final boolean autoApprove;
    private volatile long lastScanAttempt;

    public MemoryConsolidator(Path projectRoot, String currentSessionId, int minHours) {
        this(projectRoot, currentSessionId, minHours, null, false);
    }

    /** W16：带上模型，整理时会先读近期会话提炼候选记忆；autoApprove 对应 memory.autoApproveVerified */
    public MemoryConsolidator(Path projectRoot, String currentSessionId, int minHours,
                              LlmClient dreamer, boolean autoApprove) {
        this.projectRoot=projectRoot.toAbsolutePath().normalize();
        this.memoryDir = projectRoot.resolve(".minion").resolve("memory");
        this.lockFile = projectRoot.resolve(".minion").resolve(".consolidate-lock");
        this.currentSessionId = currentSessionId;
        this.minHours = Math.max(1, minHours);
        this.dreamer = dreamer;
        this.autoApprove = autoApprove;
    }

    /** 三重门判定结果（供测试与诊断；null=通过） */
    public String blockedBy(Path sessionsDir, long now) {
        String timeGate = timeGate(now);
        if (timeGate != null) return timeGate;
        String sessionGate = sessionGate(sessionsDir, now);
        if (sessionGate != null) return sessionGate;
        return lockGate(now);
    }

    /** 时间门：锁文件 mtime（上次整理时间）距今未满 minHours */
    String timeGate(long now) {
        try {
            if (!Files.isRegularFile(lockFile)) return null;   // 从未整理：通过（首跑）
            long last = Files.getLastModifiedTime(lockFile).toMillis();
            if (now - last < minHours * 3600_000L)
                return "时间门：距上次整理不足 " + minHours + "h";
        } catch (IOException unreadable) {
            return "时间门：锁文件不可读";
        }
        return null;
    }

    /** 会话门：上次整理之后有新内容的会话 ≥5 个（排除当前会话；扫描 10min 节流）。
     *  “有新内容”按会话最近一次活动的时间算（快照与事件日志里最新的那个，{@link com.minion.core.storage.SessionStore#lastActivityMillis}）：
     *  快照要攒够 20 次状态保存才重写一份，以前只看快照文件的修改时间，聊了几轮的会话被当成没动过，门比设计的紧
     *  （2026-12-10 复核） */
    String sessionGate(Path sessionsDir, long now) {
        if (sessionsDir == null || !Files.isDirectory(sessionsDir)) return "会话门：无会话目录";
        if (now - lastScanAttempt < 600_000L) return "会话门：扫描节流（10min 一次）";
        lastScanAttempt = now;
        long last = 0;
        try {
            if (Files.isRegularFile(lockFile))
                last = Files.getLastModifiedTime(lockFile).toMillis();
        } catch (IOException ignored) { }
        com.minion.core.storage.SessionStore store = new com.minion.core.storage.SessionStore(sessionsDir);
        int fresh = 0;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(sessionsDir, "*.{json,jsonl}")) {
            for (Path p : ds) {
                String name = p.getFileName().toString();
                if (name.endsWith(".queue.json")) continue;   // 排队文件不是会话：以前也算一个“新会话”，凑数把门凑开了
                if (currentSessionId != null && name.startsWith(currentSessionId)) continue;
                try {
                    if (lastActivity(store, p) > last) fresh++;
                } catch (IOException ignored) { }
            }
        } catch (IOException unreadable) {
            return "会话门：会话目录不可读";
        }
        return fresh >= MIN_SESSIONS ? null
                : "会话门：新会话 " + fresh + " < " + MIN_SESSIONS;
    }

    /** 这个会话文件最近一次有新内容的时间：会话快照（&lt;id&gt;.json）连同它的事件日志一起看；别的文件只看它自己 */
    private static long lastActivity(com.minion.core.storage.SessionStore store, Path p) throws IOException {
        String name = p.getFileName().toString();
        if (!name.endsWith(".json")) return Files.getLastModifiedTime(p).toMillis();
        try {
            return store.lastActivityMillis(name.substring(0, name.length() - ".json".length()));
        } catch (IOException notASessionId) {
            return Files.getLastModifiedTime(p).toMillis();
        }
    }

    /** 进程锁：活 PID（1h 内）持锁跳过；死 PID 可抢占；写后回读验 PID */
    String lockGate(long now) {
        try {
            Files.createDirectories(lockFile.getParent());
            if (Files.isRegularFile(lockFile)) {
                long mtime = Files.getLastModifiedTime(lockFile).toMillis();
                String holder = new String(Files.readAllBytes(lockFile), StandardCharsets.UTF_8).trim();
                if (holder.matches("\\d+") && now - mtime < LOCK_ALIVE_MILLIS && pidAlive(holder))
                    return "进程锁：PID " + holder + " 持锁中";
            }
            String mine = java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
            Path tmp = lockFile.resolveSibling(lockFile.getFileName() + ".tmp");
            Files.write(tmp, mine.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, lockFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            // 写后回读验 PID（防双抢：原子替换间隙被他人覆盖）
            String readBack = new String(Files.readAllBytes(lockFile), StandardCharsets.UTF_8).trim();
            if (!mine.equals(readBack)) return "进程锁：双抢失败（他方已持锁）";
            return null;
        } catch (IOException|RuntimeException failed) {
            rollbackLockMtime();
            return "进程锁：获取失败 " + failed.getMessage();
        }
    }

    /** 失败回滚：恢复锁文件 mtime 为获取前值（防止失败路径把「上次整理时间」推新） */
    private void rollbackLockMtime() {
        try {
            if (Files.isRegularFile(lockFile))
                Files.setLastModifiedTime(lockFile,
                        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - minHours * 3600_000L));
        } catch (IOException ignored) { }
    }

    /** 尝试整理：三重门全过才执行；返回 null=完成，否则为阻塞原因 */
    public String tryConsolidate(Path sessionsDir, long now) {
        long previousRun = previousRunMillis();   // 拿锁会改写锁文件，“上次整理时间”要先记下来
        String blocked = blockedBy(sessionsDir, now);
        if (blocked != null) return blocked;
        try {
            dream(sessionsDir, previousRun);      // W16：先提炼候选（可能核验几条），索引里才有它们
            consolidate();
            // 成功：锁 mtime 即本次时间（时间门基准自然前移）
            Files.setLastModifiedTime(lockFile,
                    java.nio.file.attribute.FileTime.fromMillis(now));
            return null;
        } catch (Exception failed) {
            rollbackLockMtime();
            DiagnosticLog.warn("memory-dream", "整理失败（回滚时间门基准）: " + failed.getMessage());
            return "整理失败: " + failed.getMessage();
        }
    }

    /** 上次整理的时间 = 锁文件 mtime；从未整理过返回 0（所有会话都算新的） */
    long previousRunMillis() {
        try {
            if (Files.isRegularFile(lockFile)) return Files.getLastModifiedTime(lockFile).toMillis();
        } catch (IOException unreadable) { }
        return 0;
    }

    /** W16：读上次整理之后有新内容的会话，提炼候选记忆并落库（默认进待核验区）。
     *  没给模型、没有够门槛的会话：什么都不写。模型调用在条目写锁之外，只有落库那一下才持锁。
     *  WP5：日志里带上留给人工的条数和原因分布、影子评估的结果（开关关着时够得上自动核验资格的条数），只有条数，没有内容。 */
    AutoDreamExtractor.Report dream(Path sessionsDir, long sinceMillis) throws IOException {
        if (dreamer == null) return null;
        List<AutoDreamExtractor.Digest> digests = AutoDreamExtractor.digests(sessionsDir, sinceMillis, currentSessionId);
        if (digests.isEmpty()) return null;
        ProjectMemoryStore store = new ProjectMemoryStore(projectRoot);
        AutoDreamExtractor.Report report = AutoDreamExtractor.apply(store,
                AutoDreamExtractor.extract(dreamer, digests, store.list()), autoApprove);
        DiagnosticLog.info("memory-dream", "读会话 " + digests.size() + " 个：新增候选 " + report.proposed.size()
                + " 条，并入已有候选 " + report.merged.size() + " 条，与已有条目重复 " + report.duplicates
                + "；" + report.summary());
        return report;
    }

    /** Read-only over source memories; only the derived MEMORY.md projection is rewritten. */
    void consolidate() throws IOException {
        Files.createDirectories(memoryDir);
        ProjectMemoryStore store = new ProjectMemoryStore(projectRoot);
        // 取快照→写索引全程与条目写操作互斥。写操作末尾会删掉 MEMORY.md（下次整理再生成）；不互斥的话，
        // 这里的过期快照会在那次删除之后把旧索引写回去，刚新增/删除的条目最长要等下一轮整理（默认 24 小时）
        // 才反映到索引里。整理不调模型，持锁期间只扫一遍条目文件
        synchronized (store.mutationLock()) {
            List<String> indexLines = new ArrayList<String>();
            for (ProjectMemoryStore.Entry entry : store.list()) {
                if (!entry.verified || entry.disabled || entry.candidate || entry.text == null
                        || entry.text.trim().isEmpty()) continue;
                String relative = "";
                try {
                    Path source = Paths.get(entry.location);
                    if (source.startsWith(projectRoot))
                        relative = projectRoot.relativize(source).toString().replace('\\', '/');
                } catch (Exception ignored) { }
                if (relative.isEmpty()) relative = ".minion/memory/entries/" + entry.id + ".md";
                String desc = firstDescription(entry.text);
                indexLines.add(MemoryIndex.line(entry.type, relative, desc));
            }
            StringBuilder warning = new StringBuilder();
            String index = MemoryIndex.render(indexLines, warning);
            com.minion.core.tools.AtomicFiles.writeText(memoryDir.resolve("MEMORY.md"), index, StandardCharsets.UTF_8);
            if (warning.length() > 0) DiagnosticLog.warn("memory-dream", warning.toString());
        }
    }

    private static String firstDescription(String text) {
        for (String line : text.split("\n", 8)) {
            String clean=line.replaceFirst("^#+\\s*","").trim();
            if(!clean.isEmpty()&&!clean.startsWith("<!--"))return clean;
        }
        return "";
    }

    private static boolean pidAlive(String pid) {
        try {
            Process p = new ProcessBuilder("tasklist", "/FI", "PID eq " + pid)
                    .redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            try (java.io.InputStream in = p.getInputStream()) {
                while ((n = in.read(buf)) != -1) all.write(buf, 0, n);
            }
            p.waitFor();
            return all.toString("UTF-8").contains(pid);
        } catch (Exception unavailable) {
            return true;   // 无法判定按活处理（fail-closed 不抢占）
        }
    }

    /** 便捷入口：memory.dream.enabled 开关下由后台守护调用（不带模型，只重建索引） */
    public static void runIfEnabled(boolean enabled, Path projectRoot, String sessionId,
                                    Path sessionsDir, int minHours) {
        if (!enabled) return;
        String blocked = new MemoryConsolidator(projectRoot, sessionId, minHours)
                .tryConsolidate(sessionsDir, System.currentTimeMillis());
        if (blocked != null)
            DiagnosticLog.info("memory-dream", "跳过整理：" + blocked);
    }

    /**
     * W16：带模型的整理放到单独的线程上——读会话和模型调用可能要几分钟，不能占着调用方那条线程
     * （定时器每 10 秒还要在上面跑定时任务）。三重门照常把关；同一个项目同时只跑一个，重复的请求直接丢掉。
     *
     * @return true=已经排上；false=没有模型，或这个项目正在整理
     */
    public static boolean dreamAsync(LlmClient dreamer, boolean autoApprove, Path projectRoot, String currentSessionId,
                                     Path sessionsDir, int minHours) {
        if (dreamer == null) return false;
        final Path project = projectRoot.toAbsolutePath().normalize();
        if (!DREAMING.add(project)) return false;
        final Path sessions = sessionsDir;
        Thread worker = new Thread(() -> {
            try {
                String blocked = new MemoryConsolidator(project, currentSessionId, minHours, dreamer, autoApprove)
                        .tryConsolidate(sessions, System.currentTimeMillis());
                if (blocked != null) DiagnosticLog.info("memory-dream", "跳过整理：" + blocked);
            } catch (RuntimeException t) {
                DiagnosticLog.warn("memory-dream", "空闲整理异常: " + t);
            } finally {
                DREAMING.remove(project);
            }
        }, "minion-memory-dream");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    /** 这个项目此刻是否在整理（测试与诊断用） */
    public static boolean dreaming(Path projectRoot) {
        return DREAMING.contains(projectRoot.toAbsolutePath().normalize());
    }
}
