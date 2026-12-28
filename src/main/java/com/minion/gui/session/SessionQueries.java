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
 * 会话查询与列表操作（W17 从 SessionManager 拆出）：会话列表 / 搜索 / 排序 / 置顶 / 查找 / 改名 / 删除 / 激活与去激活。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 SessionManager 里，经 manager 读写；SessionManager 上留一行转调。
 */
final class SessionQueries {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final SessionManager manager;

    SessionQueries(SessionManager manager) { this.manager = manager; }

    /** Read-only cross-session search; callers should run it on a background executor. */
    public List<com.minion.core.storage.GlobalSessionSearch.Result> searchSessions(
            String query, boolean allProjects, int limit) throws IOException {
        return searchSessions(query, allProjects, limit, () -> false);
    }

    public List<com.minion.core.storage.GlobalSessionSearch.Result> searchSessions(
            String query, boolean allProjects, int limit,
            java.util.function.BooleanSupplier cancelled) throws IOException {
        java.util.List<com.minion.core.storage.GlobalSessionSearch.Project> projects =
                new ArrayList<com.minion.core.storage.GlobalSessionSearch.Project>();
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values()) {
            if (!allProjects && !java.util.Objects.equals(ctx.name, manager.currentWorkspaceName)) continue;
            projects.add(new com.minion.core.storage.GlobalSessionSearch.Project(
                    ctx.name, WorkspaceManager.sessionDirFor(manager.jarDir, ctx.name)));
        }
        return new com.minion.core.storage.GlobalSessionSearch().search(
                projects, query, Math.max(1, Math.min(200, limit)), cancelled);
    }

    public List<SessionHandle> sessions() { return sessions(manager.currentWorkspaceName,false); }

    /** Metadata-only project projection: never switch workspace or hydrate a conversation. */
    public List<SessionHandle> sessions(String workspaceName,boolean includeArchived) {
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(workspaceName);
        if (ctx == null) return new ArrayList<SessionHandle>();
        List<SessionHandle> visible = new ArrayList<SessionHandle>();
        for (SessionHandle h : ctx.sessions) if (!h.deleted&&(includeArchived||!h.session.archived)) visible.add(h);
        final Map<String,Integer> ranks = new HashMap<String,Integer>();
        synchronized(ctx.order){for (int i=0;i<ctx.order.size();i++) ranks.put(ctx.order.get(i),i);}
        visible.sort(new Comparator<SessionHandle>() {
            @Override public int compare(SessionHandle a, SessionHandle b) {
                if (a.session.pinned != b.session.pinned) return a.session.pinned ? -1 : 1;
                if (!ranks.isEmpty()) {
                    int ai = ranks.containsKey(a.id) ? ranks.get(a.id) : -1;
                    int bi = ranks.containsKey(b.id) ? ranks.get(b.id) : -1;
                    if (ai >= 0 && bi >= 0) return Integer.compare(ai, bi);
                    if (ai >= 0) return -1;
                    if (bi >= 0) return 1;
                }
                return b.id.compareTo(a.id);
            }
        });
        return visible;
    }

    /** 同项目中把会话拖到目标的上方或下方；排序即时落盘，重启后保持。 */
    public boolean reorderSession(SessionHandle source, SessionHandle target, boolean before) {
        SessionManager.WorkspaceCtx ctx = source==null?null:manager.ctxByName.get(source.workspaceName);
        if (ctx == null || source == null || target == null || source == target
                || source.deleted || target.deleted || source.session.archived || target.session.archived
                || !source.workspaceName.equals(target.workspaceName)
                || !ctx.sessions.contains(source) || !ctx.sessions.contains(target)
                || source.session.pinned != target.session.pinned) return false;
        synchronized(ctx.order){
        List<SessionHandle> visible = sessions(source.workspaceName,false);
        visible.remove(source);
        int index = visible.indexOf(target);
        if (index < 0) return false;
        visible.add(before ? index : index + 1, source);
        List<String> nextOrder=new ArrayList<String>();
        for (SessionHandle h : visible) nextOrder.add(h.id);
        for (SessionHandle h : ctx.sessions) if (h.session.archived) nextOrder.add(h.id);
        try{ctx.store.saveOrder(nextOrder);}
        catch(IOException e){manager.notifyError("保存会话顺序失败: "+e.getMessage());return false;}
        ctx.order.clear();ctx.order.addAll(nextOrder);
        return true;
        }
    }

    public void setPinned(SessionHandle h, boolean pinned) {
        if (h == null || h.deleted || h.session.pinned == pinned) return;
        if (!manager.ensureLoaded(h)) return;
        h.session.pinned = pinned;
        manager.sessionLoader.persist(h);
        manager.sessionLoader.promoteSession(h);
    }

    /** 按 id 查找会话（跨所有工作空间）：页签点击路径——页签与工作空间无关 */
    public SessionHandle findSession(String id) {
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (h.id.equals(id)) return h;
            }
        }
        return null;
    }

    public SessionHandle findSession(String workspaceName,String id){
        SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(workspaceName);if(ctx==null)return null;
        for(SessionHandle h:ctx.sessions)if(!h.deleted&&h.id.equals(id))return h;
        return null;
    }

    public void renameSession(SessionHandle h, String newTitle) {
        if (!manager.ensureLoaded(h)) return;
        h.title = newTitle;
        h.session.title = newTitle;
        manager.sessionLoader.persist(h);
        manager.notifyTitleChanged(h);
    }

    public void deleteSession(SessionHandle h) {
        h.deleted = true; // 先置位：send 中据此中止，防已删除会话的文件/事件复活
        manager.notifySessionDeleted(h);
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(h.workspaceName);
        if (ctx == null) return;
        if (h.running) manager.stop(h);
        SessionManager.shutdownSessionTools(h);
        if (h.isLoaded()) { SessionManager.retireTrace(h); h.loop.shutdown(); }   // 先停时间轴再停循环：晚到的回调不能把刚删的文件写回来（P1 #37）
        h.pool.shutdownNow();
        h.closeAll(); // 会话删除即释放其 LLM 客户端（当前 + 待回收，okhttp 资源）
        ctx.sessions.remove(h);
        ctx.forgetGate(h.id);   // W14：这个对话的确认门随对话一起走
        synchronized(ctx.order){if (ctx.order.remove(h.id)) manager.sessionLoader.saveSessionOrder(ctx);}
        try {
            ctx.store.delete(h.id);
        } catch (Exception e) {
            manager.notifyError("删除会话文件失败: " + e.getMessage());
        }
        // 会话临时目录一并清理；运行中删除时落盘文件可能被占用（Windows 句柄），
        // 删除失败静默容错（deleteRecursively 内部吞错），由启动清理（Main 3 天过期清理）兜底
        manager.workspaceRegistry.deleteRecursively(manager.workspaceRegistry.tmpDirOf(h.id));
        manager.workspaceRegistry.deleteRecursively(ctx.workspace.cwd().resolve(".minion/artifact-history").resolve(h.id));
        com.minion.core.agent.SessionTrace.delete(java.nio.file.Paths.get(ctx.workspace.workDir()), h.id);   // W18：时间轴随会话一起删
        h.controller.eventList().setActive(false, null); // 移除被删会话的 active 残留
        if (manager.currentSession == h) manager.currentSession = null;
    }

    public void activateSession(SessionHandle h) {
        activateSession(h, false);
    }

    /**
     * 激活会话。显式导航（侧栏/页签点击）允许强制通知 UI 重新绑定，
     * 修复 currentSession 已指向会话但聊天区因时序或视图清理而为空的情况。
     */
    public void activateSession(SessionHandle h, boolean forceNotify) {
        manager.navigationSerial.incrementAndGet();
        if (h.deleted) return; // 已删句柄不可再激活（防已删会话残留激活态/后续 send 落空）
        if (!manager.currentWorkspaceName.equals(h.workspaceName)) return; // 非当前工作空间的句柄不激活
        if (!manager.ensureLoaded(h)) return;
        boolean wasUnread = h.completionUnread || h.pauseUnread;
        h.completionUnread = false; // 用户点击查看后清除绿色完成提示；重复激活同样生效
        h.pauseUnread = false;
        // 2.4.44 M7：用户打开查看该会话后，当前未消费子结果不再重复弹 NeedsYou 待回看提示（不触发任何消费/续接）
        try { com.minion.gui.ChildResultReviewHints.markViewedFromLoop(h.loop); } catch (Throwable ignored) { }
        if (manager.currentSession == h) {
            if (wasUnread) for (SessionManager.Listener l : manager.listenersForCollaborator()) l.onSessionViewed(h);
            if (forceNotify) manager.notifyActivated(h);
            return; // 普通重复激活不重绑视图，避免重放闪烁
        }
        if (manager.currentSession != null) manager.currentSession.controller.eventList().setActive(false, null);
        manager.currentSession = h;
        // 同一项目的会话共用一个工作区：没有会话在跑时，当前查看的会话决定“当前目录”是不是它切入的 worktree，
        // 别的会话切入的 worktree 不会带到这里；有会话在跑时它还在用共用的工作区，不动
        if (!anyRunning(manager.ctxByName.get(manager.currentWorkspaceName))) h.loop.restoreWorktreeScope();
        h.controller.eventList().setActive(true, null);
        manager.notifyActivated(h);
    }

    /** 这个工作空间里有没有会话正在跑（主循环在执行一轮） */
    static boolean anyRunning(SessionManager.WorkspaceCtx ctx) {
        if (ctx == null) return false;
        for (SessionHandle s : ctx.sessions) if (s.running) return true;
        return false;
    }

    /** 把共用的工作区放回装载前的样子：当前目录与切入的 worktree（都没有就什么都不做） */
    static void putBackWorkingDirectory(com.minion.core.tools.Workspace shared, Path cwd, Path worktree) {
        shared.exitWorktree();
        if (worktree != null && shared.enterWorktree(worktree) == null) return;   // worktree 已经不在了：留在项目根
        shared.restore(cwd == null ? null : cwd.toString());
    }

    /** 取消激活态（关闭激活中会话的页签时调用）：
     *  UI 已卸载该会话视图但 currentSession 仍指向它——activateSession 的幂等守卫
     *  （currentSession == h 直接 return）会挡住用户从左侧再次打开，故须置空。 */
    public void deactivateSession(SessionHandle h) {
        manager.navigationSerial.incrementAndGet();
        if (manager.currentSession == h) {
            manager.currentSession.controller.eventList().setActive(false, null);
            manager.currentSession = null;
        }
    }

    public SessionHandle currentSession() { return manager.currentSession; }

}
