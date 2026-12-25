package com.minion.gui.session;

import com.google.gson.Gson;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentRuntime;
import com.minion.core.agent.TaskState;
import com.minion.core.agent.RetryProgress;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.agent.TitleGenerator;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceConfig;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.config.WorkspacePaths;
import com.minion.core.context.ContextManager;
import com.minion.core.context.TokenCounter;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpToolInfo;
import com.minion.core.security.SecretStore;
import com.minion.core.tools.mcp.McpProxyTool;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillSet;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.ApplyPatchTool;
import com.minion.core.tools.EditTool;
import com.minion.core.tools.GlobTool;
import com.minion.core.tools.GrepTool;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.MultiEditTool;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.WebFetchTool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.WriteTool;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.checkpoint.CheckpointTool;
import com.minion.core.tools.data.ExcelTool;
import com.minion.core.tools.data.DatabaseTool;
import com.minion.core.tools.data.DocumentTool;
import com.minion.core.tools.data.TextProcessTool;
import com.minion.core.tools.data.SqliteTool;
import com.minion.core.tools.dev.BuildTool;
import com.minion.core.tools.dev.FilesTool;
import com.minion.core.tools.dev.GitTool;
import com.minion.core.tools.dev.ProcessTool;
import com.minion.core.tools.dev.ProjectTool;
import com.minion.core.tools.knowledge.KnowledgeTool;
import com.minion.core.tools.context.ContextTool;
import com.minion.core.tools.context.MemoryTool;
import com.minion.core.tools.python.PythonRuntime;
import com.minion.core.tools.python.PythonTool;
import com.minion.core.tools.system.DiagnosticsTool;
import com.minion.core.tools.system.LogsTool;
import com.minion.core.tools.system.OpenUrlTool;
import com.minion.core.tools.system.UpdateTool;
import com.minion.core.tools.security.PermissionTool;
import com.minion.core.tools.security.SecretsTool;
import com.minion.core.tools.skills.SkillAdminTool;
import com.minion.gui.command.CommandDispatcher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 工作空间登记与生命周期（W17 从 SessionManager 拆出）：工作空间上下文的加载与恢复、会话恢复、
 * 切换 / 新增 / 改名 / 更新 / 移动 / 删除、新会话入口、会话权限模式、配置变更通知、
 * 项目级技能与说明文件的位置、跨项目打开会话。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 SessionManager 里，经 manager 读写；SessionManager 上留一行转调。
 */
final class WorkspaceRegistry {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final SessionManager manager;

    WorkspaceRegistry(SessionManager manager) { this.manager = manager; }

    /** 装配所有工作空间上下文（对照 Main 现有注册代码），并恢复历史会话 */
    void loadWorkspaceContexts() {
        manager.loadPlugins();   // §7.2 先装载插件技能（buildCtx 内 skillsOf 合并需插件快照就绪）
        for (WorkspaceConfig w : manager.workspacesForCollaborator().list()) {
            SessionManager.WorkspaceCtx ctx = buildCtx(w);
            manager.ctxByName.put(w.workSpaceName, ctx);
            restoreSessions(ctx);
        }
    }

    /** 启动只恢复列表头，不加载消息、事件、模型客户端或工具。 */
    void restoreSessions(SessionManager.WorkspaceCtx ctx) {
        try {
            for (SessionStore.SessionMeta meta : ctx.store.list()) {
                Session s = new Session();
                s.id = meta.id; s.createdAt = meta.createdAt; s.title = meta.title;
                s.workDir = meta.workDir == null ? ctx.workspace.workDir() : meta.workDir;
                s.modelName = meta.modelName; s.modelDisplayName = meta.modelDisplayName;
                ModelConfig mc = manager.modelForSession(s);
                s.modelDisplayName = mc.displayName;
                s.pinned = meta.pinned; s.archived = meta.archived;
                SessionHandle h = new SessionHandle(s.id, ctx.name, s, null,
                        new SessionController(), s.title, false, null);
                h.listPreview = meta.preview; h.listSummary = meta.lastSummary;
                h.listMessageTs = meta.lastMessageTs;
                ctx.sessions.add(h);
            }
        } catch (Exception e) { manager.notifyError("恢复会话列表失败: " + e.getMessage()); }
    }

    SessionManager.WorkspaceCtx buildCtx(WorkspaceConfig w) {
        String skillsDir = Paths.get(manager.config.skillsDir()).toAbsolutePath().normalize().toString();
        Workspace workspace = new Workspace(w.workDir);
        String projSkills = WorkspacePaths.projectSkillsDir(w);
        workspace.setExtraAllowedDirs(projSkills == null
                ? new ArrayList<String>() : java.util.Collections.singletonList(projSkills));
        // v2.4 §4.1 项目/本地层权限规则来源（settings.json；文件缺失=空来源）
        // §12.3 该工作区有已连接的 IDE 时，确认改在 IDE 里弹；未连接/通道故障回落 confirmUi
        final String ideKey = SessionManager.ideBridgeKey(Paths.get(w.workDir));
        ConfirmGate gate = new ConfirmGate(manager.config, new com.minion.core.bridge.IdeConfirmUi(manager.confirmUiForCollaborator(),
                () -> com.minion.core.bridge.IdeConfirmUi.channel(manager.ideBridgesForCollaborator().get(ideKey))));
        gate.setWorkspaceRoot(Paths.get(w.workDir));
        applyConversationPermission(gate, w.conversationPermission);
        gate.setProjectSettings(
                java.nio.file.Paths.get(w.workDir, ".minion", "settings.json"),
                java.nio.file.Paths.get(w.workDir, ".minion", "settings.local.json"));
        SessionManager.WorkspaceCtx ctx = new SessionManager.WorkspaceCtx(w.workSpaceName, workspace,
                new SessionStore(WorkspaceManager.sessionDirFor(manager.jarDir, w.workSpaceName),
                        manager.config.transcriptJsonl() ? manager.jarDir.resolve(".minion").resolve("transcripts").resolve(w.workSpaceName) : null),
                gate, skillsDir);
        // W14：项目级的选择是新对话的起点；之后每个对话各记各的（Session.conversationPermission）
        ctx.defaultConversationPermission = isConversationPermission(w.conversationPermission)
                ? w.conversationPermission.trim().toLowerCase(java.util.Locale.ROOT) : "default";
        // §13.1 settings.json 分层链（企业→用户→项目→本地→env）附加到共享 Config：
        // GUI 单活动会话模型——链按当前活动工作空间装配（多空间后台任务读通用键时以活动空间为准，
        // 已知且有界；权限规则不受此影响：RuleStore 经 ConfirmGate 逐空间装配）
        ctx.settingsChain = com.minion.core.config.SettingsChain.load(
                manager.jarDir, java.nio.file.Paths.get(w.workDir), null);
        try { ctx.order.addAll(ctx.store.loadOrder()); }
        catch (IOException e) { manager.notifyError("读取会话顺序失败: " + e.getMessage()); }
        com.minion.core.storage.SessionCleanup.cleanupAsyncGuarded(
                WorkspaceManager.sessionDirFor(manager.jarDir, w.workSpaceName),
                manager.config.sessionCleanupPeriodDays(), () -> loadedSessionIds(ctx));
        return ctx;
    }

    /**
     * §10.9 工作空间信任闸门（按 workDir 缓存；workspace realpath 为信任库根）：
     * 未信任/指纹变化经 {@link ConfirmUi} 弹窗批准，批准落盘后续用；关闭（应急）时返回 null。
     */
    com.minion.core.security.TrustGate trustGateOf(SessionManager.WorkspaceCtx ctx) {
        if (!manager.config.trustStoreEnabled()) return null;
        String key = ctx.workspace.workDir();
        com.minion.core.security.TrustGate gate = manager.trustGatesForCollaborator().get(key);
        if (gate == null) {
            final com.minion.core.security.ProjectTrustStore store =
                    com.minion.core.security.ProjectTrustStore.load(java.nio.file.Paths.get(key));
            gate = new com.minion.core.security.TrustGate(store, true,
                    new com.minion.core.security.TrustGate.Prompt() {
                        @Override public boolean askApproval(
                                com.minion.core.security.TrustedExecutable spec,
                                String reason, String summary) {
                            return manager.confirmUiForCollaborator().ask("可执行配置持续信任确认（§10.9）\n类型: " + spec.type
                                    + "  作用域: " + spec.scope + "\n命令: " + summary
                                    + "\n原因: " + reason
                                    + "\n\n批准后此指纹持久生效，内容再变化须重新批准。是否批准执行？")
                                    == ConfirmUi.Decision.APPROVE;
                        }
                    });
            manager.trustGatesForCollaborator().put(key, gate);
        }
        return gate;
    }

    /** 工作空间切换（UI 层负责换绑视图；配置落盘失败时不切换上下文）。 */
    public boolean switchWorkspace(String name) {
        manager.navigationSerial.incrementAndGet();
        if (manager.ctxByName.get(name) == null) return false;
        if (!manager.workspacesForCollaborator().setCurrent(name)) {
            manager.notifyError("工作空间切换失败：workspace.json 无法写入，当前项目未修改");
            return false;
        }
        if (manager.currentSession != null) manager.currentSession.controller.eventList().setActive(false, null);
        manager.currentWorkspaceName = name;
        manager.currentSession = null;
        syncMcpRoots();
        manager.notifyWorkspaceChanged();
        return true;
    }

    /** 新建工作空间：配置落盘 + 建上下文（不自动切换，用户点击列表项切换）。false=名称非法或重名 */
    public boolean addWorkspace(String name, String workDir, String projectMd, String projectSkillsDir) {
        if (!manager.workspacesForCollaborator().add(name, workDir, projectMd, projectSkillsDir)) return false;
        manager.ctxByName.put(name, buildCtx(manager.workspacesForCollaborator().get(name)));
        return true;
    }

    /**
     * 重命名：配置迁移 + 会话目录迁移（WorkspaceManager.rename 内部完成）+ ctx 换键 + 当前名同步
     * + 全部会话 workspaceName 同步（否则 activateSession 守卫「非当前空间不激活」拒绝页签切换、
     * send/persist 按旧名查 ctx 落空）+ store 重建指向新目录。false=新名非法/重名
     */
    public boolean renameWorkspace(String oldName, String newName) {
        // 会话目录整个挪走之前先放开活跃锁（Windows 上目录里有句柄开着就挪不动），迁移后按新目录重新取得
        SessionManager.WorkspaceCtx renamed = manager.ctxByName.get(oldName);
        java.util.List<SessionHandle> wereLocked = new ArrayList<SessionHandle>();
        if (renamed != null)
            for (SessionHandle h : renamed.sessions) if (h.releaseSessionLock()) wereLocked.add(h);
        if (!manager.workspacesForCollaborator().rename(oldName, newName)) {
            for (SessionHandle h : wereLocked) h.holdSessionLock(renamed.store.acquireSessionLock(h.id));
            return false;
        }
        manager.invalidateSkillCache(oldName); // 快照键跟随空间名迁移，防旧键残留（重新添加同名空间时误命中）
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.remove(oldName);
        ctx.name = newName;
        manager.ctxByName.put(newName, ctx);
        ctx.store = new SessionStore(WorkspaceManager.sessionDirFor(manager.jarDir, newName),
                manager.config.transcriptJsonl() ? manager.jarDir.resolve(".minion").resolve("transcripts").resolve(newName) : null); // 目录已迁移，store 跟随
        for (SessionHandle h : ctx.sessions) h.workspaceName = newName;
        for (SessionHandle h : wereLocked) h.holdSessionLock(ctx.store.acquireSessionLock(h.id));
        if (manager.currentWorkspaceName.equals(oldName)) manager.currentWorkspaceName = newName;
        manager.notifyWorkspaceChanged();
        return true;
    }

    /**
     * 修改工作空间：配置落盘 + workDir 热更新（所有会话共享同一 workspace 实例，
     * setWorkDir 后下一轮工具调用即按新根守卫，无需重启）；projectMd 对新会话生效（运行中会话
     * 的 system prompt 在创建时构建，不热换）。技能放行目录同样按新配置刷新，
     * 但已存活会话的技能快照与提示词不刷新（新会话才用新配置）。
     * false = 空间不存在或项目路径为空（core 已拒绝，此处不产生任何副作用）。
     */
    public boolean updateWorkspace(String name, String workDir, String projectMd, String projectSkillsDir) {
        if (!manager.workspacesForCollaborator().update(name, workDir, projectMd, projectSkillsDir)) return false;
        manager.invalidateSkillCache(name); // 技能目录配置可能已变：空间快照缓存失效，下次解析重扫
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(name);
        if (ctx == null) return true;
        ctx.workspace.setWorkDir(workDir);
        String abs = projectSkillsDirOf(name);   // 按更新后的配置重新解析
        ctx.workspace.setExtraAllowedDirs(abs == null
                ? new ArrayList<String>() : java.util.Collections.singletonList(abs));
        return true;
    }

    /**
     * 工作空间拖拽排序：转发 WorkspaceManager（不发通知——notifyWorkspaceChanged 会触发
     * MainWindow 的 clearChatPane 清空右侧聊天区，拖拽排序不应清内容；UI 侧 drop 后自行 refresh）。
     */
    public boolean moveWorkspace(String name, int newIndex) {
        return manager.workspacesForCollaborator().move(name, newIndex);
    }

    /**
     * 删除工作空间：先终止该空间所有会话（置 deleted + 中断 + 关闭，等退出完成）
     * → 再删配置/目录（remove 内部递归删 session/<name>/）→ 当前名同步。
     * 顺序不可颠倒：AgentLoop 所有退出路径无条件 persistSession（createDirectories 复活目录），
     * 必须先等会话退出完再删目录。运行中会话的等待最长 DELETE_TERMINATE_TIMEOUT_SECONDS 秒；
     * 可能被 FX 线程调用（右键菜单 onAction），有运行中会话时整个终止+删除流程放后台
     * daemon 线程执行，FX 线程只发起。false=空间不存在或删最后一个被拒绝
     */
    public boolean deleteWorkspace(final String name) {
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(name);
        if (ctx == null) return false;
        if (manager.workspacesForCollaborator().list().size() <= 1) return false; // 删最后一个被拒（与 remove 同判据），会话上下文不动
        boolean hasRunning = false;
        for (SessionHandle h : ctx.sessions) {
            h.deleted = true; // 先置位：send 中据此中止，防已删除会话的文件/事件复活
            manager.notifySessionDeleted(h);
            if (h.running) { h.loop.interrupt(); hasRunning = true; } // 终止运行中循环（stop 语义）
            SessionManager.shutdownSessionTools(h);
            manager.releaseBrowserTabLease(h.id);
            if (h.isLoaded()) { SessionManager.retireTrace(h); h.loop.shutdown(); }   // 先停时间轴再停循环：晚到的回调不能把文件写回来（P1 #37）
            h.pool.shutdownNow();
            h.closeAll(); // 工作空间删除即释放其全部会话的 LLM 客户端（当前 + 待回收）
            h.controller.eventList().setActive(false, null); // 移除被删会话的 active 残留
            deleteRecursively(tmpDirOf(h.id)); // 工作空间删除：会话临时目录一并清理
        }
        manager.ctxByName.remove(name);
        manager.invalidateSkillCache(name); // 空间已删：快照一并清，防同名重建后误用旧扫描结果
        if (hasRunning) {
            // 运行中会话的 awaitTermination 可能阻塞（最长超时）：后台 daemon 线程执行，不阻塞 FX 线程
            Thread t = new Thread(new Runnable() {
                @Override public void run() { finishDeleteWorkspace(ctx, name); }
            }, "minion-ws-delete");
            t.setDaemon(true);
            t.start();
        } else {
            finishDeleteWorkspace(ctx, name); // 无运行中会话：awaitTermination 即时返回，可同步完成
        }
        return true;
    }

    /** 等待该空间所有会话退出（超时按继续，AgentLoop 有 stop 语义正常不会存活）→ 删配置/目录 → 当前名同步 */
    void finishDeleteWorkspace(SessionManager.WorkspaceCtx ctx, String name) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SessionManager.DELETE_TERMINATE_TIMEOUT_SECONDS);
        for (SessionHandle h : ctx.sessions) {
            long remain = deadline - System.nanoTime();
            if (remain <= 0) break;
            try {
                h.pool.awaitTermination(remain, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!manager.workspacesForCollaborator().remove(name)) {
            manager.notifyError("工作空间删除失败：workspace.json 无法写入，会话目录未删除；请检查安装目录权限");
            return;
        }
        // 这个空间里会话的时间轴跟着会话一起删：文件在项目的 .minion/traces 里，不在会话目录里，remove 删不到它
        // （2026-12-10 审计 P1 #37）。记录器在上面已经停用，不会再有晚到的回调把文件写回来
        Path workDir = Paths.get(ctx.workspace.workDir());
        for (SessionHandle h : ctx.sessions) com.minion.core.agent.SessionTrace.delete(workDir, h.id);
        if (manager.currentWorkspaceName.equals(name)) {
            manager.currentWorkspaceName = manager.workspacesForCollaborator().currentName(); // remove 已回落 currentName
            manager.currentSession = null;
            manager.notifyWorkspaceChanged();
        }
    }

    void syncMcpRoots() {
        if(manager.mcp==null)return;
        SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(manager.currentWorkspaceName);
        if(ctx==null)return;
        try {
            manager.mcp.setRoots(java.util.Collections.singletonList(
                    Paths.get(ctx.workspace.workDir()).toUri().toString()));
        } catch (Exception ignored) {
            // Roots are advisory; a bad path must not prevent workspace switching.
        }
    }

    /** 全部项目的内部名（侧栏顺序） */
    public List<String> workspaceNames() {
        List<String> names = new ArrayList<String>();
        for (WorkspaceConfig w : manager.workspacesForCollaborator().list()) names.add(w.workSpaceName);
        return names;
    }

    /**
     * /new [项目名]：在指定项目新建对话并打开（留空 = 当前项目）。项目名精确 → 前缀 → 包含，有歧义时让用户写全名。
     * 路径与侧栏一致：需要时先切换工作空间，再 createSession + activateSession（会话只能在所属工作空间激活）。
     * 返回反馈文案。
     */
    public String newConversationIn(String projectQuery) {
        List<String> names = workspaceNames();
        String target = manager.currentWorkspaceName;
        String query = projectQuery == null ? "" : projectQuery.trim();
        if (!query.isEmpty()) {
            // 用户在界面上看到的是显示名（「默认项目」），所以显示名精确匹配也算；其次是内部名的精确 / 前缀 / 包含
            String exact = ProjectPicker.exact(names, query);
            List<String> hits = exact != null ? Collections.<String>singletonList(exact) : ProjectPicker.candidates(names, query);
            if (hits.isEmpty())
                return "没有叫「" + query + "」的项目。可用：" + String.join("、", ProjectPicker.displayNames(names)) + "（新项目请在侧栏「新建项目」）";
            if (hits.size() > 1)
                return "有 " + hits.size() + " 个项目都匹配「" + query + "」：" + String.join("、", ProjectPicker.displayNames(hits)) + "；请写全名";
            target = hits.get(0);
        }
        if (target == null) return "请先打开或新建项目";
        WorkspaceConfig project = manager.workspacesForCollaborator().get(target);
        if (project == null || !WorkspacePaths.isExistingDir(project.workDir, null))
            return "项目「" + ProjectPicker.displayName(target) + "」的目录不可用，未新建对话；请在项目设置中核对路径。";
        if (!target.equals(manager.currentWorkspaceName)) {
            switchWorkspace(target);
            // 项目正在删除时上下文已拆、配置还没落盘：switchWorkspace 静默不动，不能让对话建到别的项目里
            if (!target.equals(manager.currentWorkspaceName)) return "项目「" + ProjectPicker.displayName(target) + "」正在删除，未新建对话；请稍后再试";
        }
        SessionHandle h = manager.createSession(null);
        if (h == null) return "没有建成对话：项目「" + ProjectPicker.displayName(target) + "」正在删除，请稍后再试";
        manager.activateSession(h);
        StringBuilder feedback = new StringBuilder("已在「").append(ProjectPicker.displayName(target)).append("」新建对话");
        if (query.isEmpty() && names.size() > 1) {
            List<String> others = new ArrayList<String>(names);
            others.remove(target);
            feedback.append("（其他项目：").append(String.join("、", ProjectPicker.displayNames(others))).append("；用 /new <项目名> 指定）");
        }
        return feedback.toString();
    }

    /** 没有打开的对话时在输入框里发 /new：由这里直接新建，不能再先造一个“载体”对话（否则会多出一个空对话）。
     *  命令回显和结果写进新打开的那个对话。返回 false = 不是 /new，调用方按普通流程处理。 */
    public boolean newConversationWithoutSession(String text) {
        if (text == null || !CommandDispatcher.isNewConversation(text)) return false;
        String feedback = newConversationIn(CommandDispatcher.arguments(text));
        SessionHandle view = manager.currentSession;
        if (view != null && view.controller != null) {
            view.controller.onUserMessage(text);
            view.controller.onSystem(feedback);
        }
        return true;
    }

    /** 对话级权限选择。W14 起作用域是**当前这个对话**：它和它的子Agent 共用一扇自己的确认门，
     *  选了之后别的对话照旧按各自的级别弹确认；deny 规则仍拒绝。这个对话的选择随会话落盘，重启后还是它。
     *  workspace.json 里的项目级选择仍然保存，留作之后在本项目新建对话的起点。
     *  choice: default=逐次确认 / auto=自动审批 / full=完全授权。返回反馈文案。 */
    public String setConversationPermission(String choice) {
        SessionHandle h = manager.currentSession;
        SessionManager.WorkspaceCtx ctx = h == null ? null : manager.ctxByName.get(h.workspaceName);
        if (ctx == null) return "无活动会话，权限选择未生效";
        String normalized = choice == null ? "" : choice.trim().toLowerCase(java.util.Locale.ROOT);
        if (!isConversationPermission(normalized))
            return "对话权限：未知选项，未修改";
        if (!manager.workspacesForCollaborator().setConversationPermission(ctx.name, normalized))
            return "对话权限保存失败，未修改；请检查安装目录 workspace.json 是否可写";
        // W14：只改当前这个对话的门；别的对话各自保持自己的级别
        ConfirmGate gate = ctx.gateFor(h.id);
        applyConversationPermission(gate, normalized);
        // 反馈里说的「本项目之后新建的对话也默认用它」：内存里的项目默认值也要跟着改。以前只写了 workspace.json，
        // 同一次运行里新建的对话还是从旧值起步，重启之后才对（2026-12-10 审计 P1 #27）
        ctx.defaultConversationPermission = normalized;
        if (h.session != null) {
            h.session.conversationPermission = normalized;
            manager.sessionLoader.persistSnapshot(h);
        }
        if ("auto".equals(normalized))
            return "对话权限：自动审批——本对话（含它的子Agent）不再弹确认；本项目之后新建的对话也默认用它。已记住并在重启后保留（deny 规则仍拒绝）";
        if ("full".equals(normalized))
            return "对话权限：完全授权——本对话（含它的子Agent）高危操作直接放行；本项目之后新建的对话也默认用它。已记住并在重启后保留（deny 规则仍拒绝）";
        return "对话权限：默认——本对话恢复逐次确认；本项目之后新建的对话也默认逐次确认。已记住";
    }

    static void applyConversationPermission(ConfirmGate gate, String choice) {
        String normalized = choice == null ? "default" : choice.trim().toLowerCase(java.util.Locale.ROOT);
        gate.clearSessionPermissionMode();
        if ("auto".equals(normalized)) {
            gate.setSessionAutoApprove(true);
        } else if ("full".equals(normalized)) {
            gate.setSessionPermissionMode("full");
            gate.setSessionAutoApprove(true);
        } else {
            gate.setSessionAutoApprove(false);
        }
    }

    /** H2 当前对话权限选择（由当前对话那扇门的会话态反推，供 GUI 选择器同步显示） */
    public String conversationPermission() {
        SessionHandle h = manager.currentSession;
        SessionManager.WorkspaceCtx ctx = h == null ? null : manager.ctxByName.get(h.workspaceName);
        if (ctx == null) return "default";
        ConfirmGate gate = ctx.gateFor(h.id);
        if (!gate.sessionAutoApprove()) return "default";
        return gate.effectiveMode() == com.minion.core.security.permission.PermissionContext.Mode.BYPASS
                ? "full" : "auto";
    }

    static boolean isConversationPermission(String value) {
        return value != null && java.util.Arrays.asList("default", "auto", "full")
                .contains(value.trim().toLowerCase(java.util.Locale.ROOT));
    }

    /** §4.7 二期通知：ConfigChange（运行时配置变更；活动会话 hook fire-and-forget） */
    void notifyConfigChange(String key, String value) {
        SessionHandle h = manager.currentSession;
        if (h == null || h.loop == null) return;
        try {
            if (h.loop.ccHookSystem().enabled()
                    && h.loop.ccHookSystem().matches(com.minion.core.hooks.HookSystem.CONFIG_CHANGE, "")) {
                com.google.gson.JsonObject p = new com.google.gson.JsonObject();
                p.addProperty("key", key);
                p.addProperty("value", value);
                h.loop.ccHookSystem().run(com.minion.core.hooks.HookSystem.CONFIG_CHANGE, "", p);
            }
        } catch (Exception ignored) { }
    }

    /** 会话临时目录：jarDir/.session/tmp/<sessionId>（工具落盘与模型临时文件统一位置） */
    Path tmpDirOf(String sessionId) {
        return manager.jarDir.resolve(".session").resolve("tmp").resolve(sessionId);
    }

    /** 递归删除目录（文件占用失败静默跳过；JDK8 Files.walk 需 try-with-resources 关流） */
    void deleteRecursively(Path dir) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }

    /** 项目级技能目录绝对路径（相对写法按该空间项目路径解析）；未配置 → null */
    String projectSkillsDirOf(String workspaceName) {
        return WorkspacePaths.projectSkillsDir(manager.workspacesForCollaborator().get(workspaceName));
    }

    /** 项目主说明文件绝对路径；取代原先按进程 cwd 解析的 projectMdPath（跨空间串台根因） */
    String projectMdOf(String workspaceName) {
        return WorkspacePaths.projectMd(manager.workspacesForCollaborator().get(workspaceName));
    }

    /** 当前工作空间 workDir（文件补全遍历根；无当前空间返回 null） */
    public String currentWorkspaceDir() {
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(manager.currentWorkspaceName);
        return ctx == null ? null : ctx.workspace.workDir();
    }

    Path currentWorkspacePath() {
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(manager.currentWorkspaceName);
        return ctx == null ? null : Paths.get(ctx.workspace.workDir());
    }

    /** Latest explicit navigation wins; slow old history loading must not steal the user's focus. */
    public void openSessionAcrossProjects(SessionHandle h,java.util.function.Consumer<String> feedback){
        if(manager.navigationClosed)return;
        final long ticket=manager.navigationSerial.incrementAndGet();
        if(!owns(h)){if(feedback!=null)feedback.accept("对话已移除或项目不存在");return;}
        Runnable commit=()->{
            if(ticket!=manager.navigationSerial.get()||!owns(h))return;
            if(!h.isLoaded()){if(feedback!=null)feedback.accept("加载失败，原记录保留");return;}
            if(!h.workspaceName.equals(manager.currentWorkspaceName))switchWorkspace(h.workspaceName);
            manager.activateSession(h,true);if(feedback!=null)feedback.accept("");
        };
        if(h.isLoaded()){commit.run();return;}
        if(feedback!=null)feedback.accept("正在打开对话…");
        manager.navigationLoader.execute(()->{
            if(manager.navigationClosed||ticket!=manager.navigationSerial.get()||!owns(h))return;
            manager.prepareNavigation(h);
            if(manager.navigationClosed){SessionManager.shutdownSessionTools(h);if(h.loop!=null)h.loop.shutdown();h.closeAll();return;}
            if(ticket==manager.navigationSerial.get()&&owns(h))javafx.application.Platform.runLater(commit);
        });
    }

    boolean owns(SessionHandle h){
        SessionManager.WorkspaceCtx ctx=h==null?null:manager.ctxByName.get(h.workspaceName);
        return h!=null&&!h.deleted&&ctx!=null&&ctx.sessions.contains(h);
    }

    /** W14：用户点了气泡通知。打开对应的对话（在别的项目里也行，加载完再切过去），再通知界面把窗口提到前面。
     *  通知通道在 JavaFX 线程上调用它 */
    public void focusFromNotification(final SessionHandle h) {
        if (h == null || h.deleted) return;
        openSessionAcrossProjects(h, null);
        for (SessionManager.Listener l : manager.listenersForCollaborator()) l.onNotificationClicked(h);
    }

    public void setArchived(SessionHandle h,boolean archived){
        if(!owns(h)||h.running||!manager.ensureLoaded(h))return;
        h.session.archived=archived;manager.sessionLoader.persist(h);manager.notifyTitleChanged(h);
    }

    /** §10.10 转录：全量消息含完整工具输入输出（与消息/事件层同源——session.messages）。
     *  对话还在跑时模型线程照样往表里追加（大多不持锁），所以读快照，不遍历活表 */
    String transcriptOf(SessionHandle h) {
        StringBuilder sb = new StringBuilder("转录（全量消息；q/Esc 关闭窗口退出）");
        for (com.minion.core.llm.Message m : h.session.messagesSnapshot()) {
            sb.append("\n[").append(m.role).append(']');
            if (m.content != null && !m.content.isEmpty()) sb.append(' ').append(m.content);
            if (m.toolCalls != null && !m.toolCalls.isEmpty())
                for (com.minion.core.llm.ToolCall c : m.toolCalls)
                    sb.append("\n  → ").append(c.name).append('(').append(c.arguments).append(')');
        }
        return sb.length() > 60000 ? sb.substring(0, 60000) + "\n…（已截断，完整见会话 JSONL）" : sb.toString();
    }

    private static java.util.Set<String> loadedSessionIds(SessionManager.WorkspaceCtx ctx) {
        java.util.Set<String> ids = new java.util.HashSet<String>();
        if (ctx != null && ctx.sessions != null)
            for (SessionHandle h : ctx.sessions) if (h != null && h.id != null) ids.add(h.id);
        return ids;
    }

}
