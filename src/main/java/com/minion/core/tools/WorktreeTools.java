package com.minion.core.tools;

import com.google.gson.JsonObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;

/**
 * 会话级 worktree 入口（v2.4 §3.5）：EnterWorktree/ExitWorktree——复用既有
 * {@link com.minion.core.agent.ChildTaskIsolation} worktree 机制与 requiresMerge 验收。
 * Enter 创建 .minion/git-worktrees/{name} 并把会话切入（2026-12-02 起：相对路径与 Bash 的当前目录都在 worktree 里、
 * cd 只能在 worktree 内、写入只允许落在 worktree 内；账本仍在项目根）；Exit 询问 keep/cleanup（经 ConfirmGate 确认）后移除登记。
 * 依赖本机 git x64；无 .git 时 isEnabled=false。
 */
public final class WorktreeTools {

    private final Workspace workspace;
    private final String sessionId;
    private final com.minion.core.tools.confirm.ConfirmGate confirm;
    /** 本会话切入 / 退出 worktree 时回调（切入传 worktree 路径，退出传 null）：会话落盘据此记住“自己切入的 worktree” */
    private final java.util.function.Consumer<String> scope;
    private Path active;   // 本进程里切入的 worktree（重启后以 workspace.worktreeRoot() 为准，Exit 恢复）

    public WorktreeTools(Workspace workspace, String sessionId,
                         com.minion.core.tools.confirm.ConfirmGate confirm) {
        this(workspace, sessionId, confirm, null);
    }

    public WorktreeTools(Workspace workspace, String sessionId,
                         com.minion.core.tools.confirm.ConfirmGate confirm, java.util.function.Consumer<String> scope) {
        this.workspace = workspace;
        this.sessionId = sessionId;
        this.confirm = confirm;
        this.scope = scope;
    }

    public final class EnterWorktreeTool implements Tool {
        @Override public String name() { return "EnterWorktree"; }
        @Override public String description() {
            return "创建隔离 git worktree（基于当前 HEAD，要求仓库里没有未提交 / 未跟踪的文件）并切入：之后本会话的相对路径和 Bash "
                    + "都在 worktree 里执行，写入只允许落在 worktree 内（主目录的文件可以读，要改先 ExitWorktree）。"
                    + "在 worktree 里可以直接编译、跑测试。";
        }
        @Override public JsonObject schema() {
            return SchemaGenerator.objectSchema("进入隔离 worktree",
                    new String[]{"name"}, new String[0]);
        }
        @Override public boolean isHighRisk(JsonObject args) { return true; }
        @Override public boolean isEnabled() {
            return Files.isDirectory(Paths.get(workspace.workDir()).resolve(".git"));
        }

        @Override public ToolResult execute(JsonObject args) throws Exception {
            if (!isEnabled()) return ToolResult.errorWithoutSideEffects("当前工作区不是 Git 仓库");
            if (workspace.inWorktree())
                return ToolResult.errorWithoutSideEffects("当前已在 worktree 中（" + workspace.worktreeRoot()
                        + "），要先 ExitWorktree 才能进入别的 worktree");
            String name = args.has("name") && !args.get("name").isJsonNull()
                    ? args.get("name").getAsString().trim() : "";
            if (name.isEmpty()) name = "wt-" + sessionId.substring(0, 8);
            if (!name.matches("[A-Za-z0-9_-]{1,64}"))
                return ToolResult.errorWithoutSideEffects("name 非法（字母数字_-，≤64）");
            try {
                com.minion.core.agent.ChildTaskIsolation.Record record =
                        new com.minion.core.agent.ChildTaskIsolation(Paths.get(workspace.workDir()))
                                .create(sessionId, "worktree-" + name, name,
                                        new ArrayList<>(java.util.Collections.singletonList(".")));
                active = Paths.get(record.worktree);
                if (workspace.enterWorktree(active) == null)
                    return ToolResult.errorWithoutSideEffects("worktree 已创建但切入失败（目录不可用）: " + record.worktree);
                if (confirm != null) confirm.setSessionWorktreeRoot(active);
                if (scope != null) scope.accept(active.toString());
                return ToolResult.success("已创建并切入 worktree: " + record.worktree
                        + "\n本会话的当前目录现在就是这个 worktree：相对路径和 Bash 都在这里执行，写入只允许落在这个 worktree 内。"
                        + "\n主目录的文件可以读，要改请先 ExitWorktree。"
                        + "\n改完、测完之后 ExitWorktree（cleanup=true 清理；有未提交的改动时要 discard=true 并先得到用户确认）。"
                        + "这里的改动不会自动合回主目录：需要逐文件复制，或改用 requiresMerge 子任务走合并验收。");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ToolResult.errorWithoutSideEffects("创建被中断，保留现场待核对");
            } catch (Exception failed) {
                return ToolResult.errorWithoutSideEffects("worktree 创建失败: " + failed.getMessage());
            }
        }
    }

    public final class ExitWorktreeTool implements Tool {
        @Override public String name() { return "ExitWorktree"; }
        @Override public String description() {
            // 与 Claude Code 的 ExitWorktree 一致：默认不丢任何改动；有未提交改动时要显式 discard 并先得到用户确认
            return "退出当前 worktree（当前目录回到切入前的目录）：不带 cleanup 保留目录；cleanup=true 清理 worktree（高危，按当前权限模式确认）。"
                    + "worktree 里有未提交的改动或新提交时默认拒绝并列出来；确认可以丢弃后再带 discard=true 重试。";
        }
        @Override public JsonObject schema() {
            return SchemaGenerator.objectSchema("退出 worktree", new String[]{"cleanup", "discard"}, new String[0]);
        }
        @Override public boolean isHighRisk(JsonObject args) { return true; }

        @Override public ToolResult execute(JsonObject args) throws Exception {
            // 重启后 active 为空，但会话可能恢复在 worktree 里：以 workspace 的作用域为准
            Path current = workspace.inWorktree() ? workspace.worktreeRoot() : active;
            if (current == null) return ToolResult.errorWithoutSideEffects("当前不在 worktree 中");
            boolean cleanup = args.has("cleanup") && !args.get("cleanup").isJsonNull()
                    && "true".equalsIgnoreCase(args.get("cleanup").getAsString());
            boolean discard = args.has("discard") && !args.get("discard").isJsonNull()
                    && "true".equalsIgnoreCase(args.get("discard").getAsString());
            // 确认走本工具的高危链（isHighRisk → ConfirmGate.check，与其它高危工具同一条路）。以前这里另问一次
            // checkEscapeWrite：那是“工作区外写文件”的闸，默认配置下直接返回 false，cleanup=true 从来清不掉
            String name = current.getFileName().toString();
            if (cleanup) {
                try {
                    new com.minion.core.agent.ChildTaskIsolation(Paths.get(workspace.workDir())).remove(name, discard);
                } catch (Exception failed) {
                    // 清不掉（Windows 上 target/ 被 IDE 或另一个 JVM 占用是常态）也照样退出 worktree：目录保留待清理。
                    // 以前这里直接返回，会话被留在 worktree 里、目录永久留下（Claude Code 删除失败同样只记日志、照常收尾）
                    active = null;
                    Path backOnFailure = workspace.exitWorktree();
                    if (confirm != null) confirm.setSessionWorktreeRoot(null);
                    if (scope != null) scope.accept(null);
                    return ToolResult.success("已退出 worktree。当前目录回到: " + backOnFailure
                            + "；worktree 目录未能清理（保留待清理，可稍后 EnterWorktree 后再 ExitWorktree cleanup=true）: " + failed.getMessage());
                }
            }
            active = null;
            Path back = workspace.exitWorktree();
            if (confirm != null) confirm.setSessionWorktreeRoot(null);
            if (scope != null) scope.accept(null);
            return ToolResult.success((cleanup ? (discard ? "已丢弃改动并清理" : "已清理") + " worktree 并退出" : "已退出 worktree（目录保留）")
                    + "。当前目录回到: " + back);
        }
    }
}
