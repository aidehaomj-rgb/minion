package com.minion;

import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpStore;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillManager;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.OutputDump;
import com.minion.gui.MinionApp;
import com.minion.gui.confirm.GuiConfirmUi;
import com.minion.gui.session.SessionManager;

import java.nio.file.Paths;
import java.util.List;

/** 入口：装配配置/技能/浏览器/GUI，启动 JavaFX 主窗口（GUI 默认；CLI/SDK 经 Boot 分流为附加入口） */
public class Main {

    /** F5：枚举各工作空间会话登记表，被引用产物（含历史快照）豁免清理；
     *  单会话读取失败 → 该会话子目录保守保留；目录级枚举失败 → 全部保守保留（宁可不删）。 */
    public static java.util.function.Predicate<java.nio.file.Path> artifactCleanupGuard(
            java.nio.file.Path jarDir, WorkspaceManager workspaces) {
        return buildArtifactCleanupKeep(jarDir, workspaces);
    }

    /** 同步构建完整的产物引用集；{@link #artifactCleanupGuard} 与后台收集共用这一份口径。 */
    private static java.util.function.Predicate<java.nio.file.Path> buildArtifactCleanupKeep(
            java.nio.file.Path jarDir, WorkspaceManager workspaces) {
        java.util.Set<java.nio.file.Path> referenced = new java.util.HashSet<>();
        java.util.Set<String> unreadable = new java.util.HashSet<>();
        boolean[] listFailed = {false};
        for (com.minion.core.config.WorkspaceConfig w : workspaces.list()) {
            com.minion.core.storage.SessionStore store = new com.minion.core.storage.SessionStore(
                    WorkspaceManager.sessionDirFor(jarDir, w.workSpaceName));
            List<com.minion.core.storage.SessionStore.SessionMeta> metas;
            try {
                metas = store.list();
            } catch (Exception e) {
                listFailed[0] = true;
                continue;
            }
            for (com.minion.core.storage.SessionStore.SessionMeta meta : metas) {
                try {
                    com.minion.core.agent.Session s = store.load(meta.id);
                    if (s == null) continue;
                    for (com.minion.core.agent.GeneratedArtifact a : s.artifactsSnapshot()) {
                        addArtifactRef(referenced, a.path);
                        addArtifactRef(referenced, a.snapshotPath);
                        if (a.history != null)
                            for (com.minion.core.agent.GeneratedArtifact.Version v : a.history)
                                if (v != null) addArtifactRef(referenced, v.snapshotPath);
                    }
                } catch (Exception e) {
                    unreadable.add(meta.id);
                }
            }
        }
        return p -> {
            if (listFailed[0]) return true;
            java.nio.file.Path normalized = p.toAbsolutePath().normalize();
            java.nio.file.Path parent = normalized.getParent();
            if (parent != null && unreadable.contains(parent.getFileName().toString())) return true;
            return referenced.contains(normalized);
        };
    }

    private static void addArtifactRef(java.util.Set<java.nio.file.Path> set, String path) {
        if (path == null || path.trim().isEmpty()) return;
        try {
            set.add(java.nio.file.Paths.get(path).toAbsolutePath().normalize());
        } catch (RuntimeException invalid) { }
    }

    /**
     * 后台并行收集完整产物引用集，返回的 Predicate 在引用集就绪前阻塞调用方（只在后台清理线程调用），
     * 收集失败 / 超时 / 取消 / 中断时恒返回 true（全部豁免，宁可不删）。
     */
    public static java.util.function.Predicate<java.nio.file.Path> artifactCleanupGuardAsync(
            final java.nio.file.Path jarDir, final WorkspaceManager workspaces) {
        final java.util.concurrent.CompletableFuture<java.util.function.Predicate<java.nio.file.Path>> future =
                new java.util.concurrent.CompletableFuture<java.util.function.Predicate<java.nio.file.Path>>();
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    future.complete(buildArtifactCleanupKeep(jarDir, workspaces));
                } catch (Throwable failed) {
                    future.completeExceptionally(failed);
                }
            }
        }, "minion-artifact-ref-index");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
        return keepPredicateFromFuture(future, 180_000L);
    }

    /** 「未来引用集 → 安全 Predicate」：timeout 只限等待未完成 future 的毫秒数，拿不到完整引用集就不删。 */
    public static java.util.function.Predicate<java.nio.file.Path> keepPredicateFromFuture(
            final java.util.concurrent.Future<java.util.function.Predicate<java.nio.file.Path>> future,
            final long timeoutMs) {
        return new java.util.function.Predicate<java.nio.file.Path>() {
            private volatile java.util.function.Predicate<java.nio.file.Path> resolved;

            @Override public boolean test(java.nio.file.Path p) {
                java.util.function.Predicate<java.nio.file.Path> keep = resolved;
                if (keep == null) {
                    keep = awaitCleanupKeep(future, timeoutMs);
                    if (keep == null) return true;
                    resolved = keep;
                }
                try {
                    return keep.test(p);
                } catch (RuntimeException failed) {
                    return true;
                }
            }
        };
    }

    /** 阻塞直到完整引用集就绪；超时 / 异常 / 取消 / 中断返回 null（调用方据此不删任何文件）。 */
    public static java.util.function.Predicate<java.nio.file.Path> awaitCleanupKeep(
            java.util.concurrent.Future<java.util.function.Predicate<java.nio.file.Path>> future, long timeoutMs) {
        try {
            return future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception failed) {
            return null;
        }
    }

    public static void main(String[] args) throws Exception {
        com.minion.core.tools.WindowsAppIdentity.initialize();
        Config config = Config.load();
        java.nio.file.Path jarDir = Config.jarDir();
        WorkspaceManager workspaces = WorkspaceManager.load(jarDir);

        // 过期输出清理不挡在窗口出现前；交给低优先级后台线程。F5：被产物登记表引用的文件豁免。
        // 引用集默认也在后台收集（清理线程用到时才等它就绪），不占主线程；开关关掉回到启动前同步收集。
        java.util.function.Predicate<java.nio.file.Path> artifactKeep = config.sessionArtifactCleanupAsyncEnabled()
                ? artifactCleanupGuardAsync(jarDir, workspaces)
                : artifactCleanupGuard(jarDir, workspaces);
        Thread cleanup = new Thread(() -> OutputDump.cleanup(
                jarDir.resolve(".session").resolve("tmp"), OutputDump.RETENTION_MS, artifactKeep), "minion-temp-cleanup");
        cleanup.setDaemon(true);
        cleanup.setPriority(Thread.MIN_PRIORITY);
        cleanup.start();

        // 全局技能目录（所有工作空间/模型共用）
        String skillsDir = Paths.get(config.skillsDir()).toAbsolutePath().normalize().toString();
        // 内置技能正文是这一次扫描的快照：先把 tools.json 里 browser 的 disciplinePrompt / fastLocatorTimeout / skillAdminAppendEnabled
        // 同步进 BuiltinSkills / SkillAdminTool 静态开关（与浏览器插件是否启用无关），再 scanWithBuiltins
        com.minion.core.tools.plugin.ToolStore.loadBrowserConfigQuietly(jarDir).publishGlobals();
        SkillManager skillManager = new SkillManager(skillsDir);
        List<Skill> skills = skillManager.scanWithBuiltins();

        // MCP 服务器管理（mcp.json；惰性连接，退出钩子关停子进程）
        // §10.9：stdio 启动命令经持续信任闸门（jarDir 根——用户作用域配置随配置本身保存信任）
        // 2026-12-07 W4：mcp.json / tools.json 里的凭据收口进 SecretStore（与下面 SessionManager 里的密钥库是同一个实例）。
        // 2026-12-13 WP3：model.json 的 apiKey 同样收口，所以模型配置也挪到密钥库建好之后读
        // 诊断日志先于配置读入初始化：迁移、密钥库不可用这些告警发生在 SessionManager 构造之前，晚初始化会丢
        com.minion.core.diagnostics.DiagnosticLog.initialize(jarDir);
        // 2026-12-13 WP4：企业策略锁定的键（management.lockedKeys）在读下面三个配置文件之前就要认——
        // credentials.protect 就在这一步起作用；整条分层链要到有工作空间时才装配
        config.applyEnterpriseLock();
        final com.minion.core.security.SecretStore secretStore =
                com.minion.core.security.SecretStore.shared(jarDir, config.secretStoreV2());
        ModelManager models = ModelManager.load(jarDir, secretStore, config.credentialsProtect());
        McpManager mcpManager = new McpManager(
                McpStore.load(jarDir, secretStore, config.credentialsProtect()));
        final ConfirmUi mcpConfirmUi = new GuiConfirmUi();
        // §10.9：stdio 启动命令经持续信任闸门（jarDir 根——用户作用域配置随配置本身保存信任）
        // 信任库取进程内共享实例（2026-12-07 W6）：插件批准、IDE 桥接也写同一份 trust.json，各持一份内存副本会互相覆盖
        mcpManager.setTrustGate(new com.minion.core.security.TrustGate(
                com.minion.core.security.ProjectTrustStore.shared(jarDir),
                config.trustStoreEnabled(),
                new com.minion.core.security.TrustGate.Prompt() {
                    @Override public boolean askApproval(
                            com.minion.core.security.TrustedExecutable spec,
                            String reason, String summary) {
                        return mcpConfirmUi.ask("MCP 服务器持续信任确认（§10.9）\n服务器: " + spec.id
                                + "\n命令: " + summary + "\n原因: " + reason
                                + "\n\n批准后此指纹持久生效，命令/参数/env 再变化须重新批准。是否批准启动？")
                                == ConfirmUi.Decision.APPROVE;
                    }
                }));

        // 可插拔工具（tools.json）：浏览器懒启动 Chrome、数据库每次调用新建连接；
        // 四项默认不启用，启用状态由设置页「插件与工具」页实时改，全局会话下一轮请求生效
        final ToolPluginManager plugins = new ToolPluginManager(
                ToolStore.load(jarDir, secretStore, config.credentialsProtect()));

        ConfirmUi confirmUi = new GuiConfirmUi();
        SessionManager manager = new SessionManager(confirmUi, config, jarDir,
                workspaces, models, skills, plugins, mcpManager);

        // 退出钩子统一收口：先关会话（AgentLoop + LLM okhttp 资源 + 线程池 + MCP 子进程），再停自启 Chrome
        // （manager.shutdown 幂等——关窗已 shutdown 时此处空转）
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            manager.shutdown();
            mcpManager.shutdown();
            plugins.shutdown();
        }));

        MinionApp.start(config, workspaces, models, manager);
    }
}
