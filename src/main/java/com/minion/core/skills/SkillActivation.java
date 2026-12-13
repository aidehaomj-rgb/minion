package com.minion.core.skills;

import com.minion.core.agent.AgentLoop;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.search.GitignoreFilter;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 技能的 paths 条件激活（§7.1）的装配（2026-12-13 WP2）：界面（ToolAssembler）与无界面（HeadlessPlugins）共用这一份。
 * 带 paths 的技能不进会话的一级清单，Read / 写入类工具成功触碰匹配文件时才激活；嵌套 .minion/skills 的向上发现
 * 以工作区根为上界（越不出工作区），被 .gitignore 忽略的目录（含 .git、node_modules 这类固定名单）里的技能不生效。
 * 触碰之后的激活与提示在 PromptAssembler / ToolExecutor 里，两个运行面本来就是同一份——以前只是无界面没装激活器，
 * 条件技能一律常驻清单，嵌套目录里的技能也发现不了。
 *
 * <p>内联 shell 执行器不在这里：它要审批界面与 §10.9 信任复核，由界面自己装（无界面不装，技能里的内联 shell 不执行）。
 */
public final class SkillActivation {
    private SkillActivation() { }

    /**
     * 把一份<b>完整</b>的技能快照拆开：常规技能留在会话里，带 paths 的条件技能交给路径激活器。
     * 调用方每次都要给完整的快照——没激活的条件技能不在 {@code loop.allSkills()} 里，拿它当输入会把这些技能弄丢。
     */
    public static void install(AgentLoop loop, List<Skill> fullSnapshot, String workDir, Supplier<Path> ignoreScope) {
        List<Skill> regular = new ArrayList<Skill>();
        List<Skill> conditional = new ArrayList<Skill>();
        for (Skill skill : fullSnapshot) (skill.isConditional() ? conditional : regular).add(skill);
        loop.setAllSkills(regular);
        // 没有条件技能也要建激活器：嵌套 .minion/skills 的发现挂在它上面（条件技能为空就置 null 的话，子目录里的技能永远发现不了）
        loop.skillPathActivation = activation(conditional, workDir, ignoreScope);
    }

    /** skills.enabled=false（应急）：不做条件激活；会话里的技能清单不动 */
    public static void disable(AgentLoop loop) { loop.skillPathActivation = null; }

    /** 条件技能拆分出的路径激活器。嵌套 .minion/skills 的向上发现以工作区根为上界（越不出工作区） */
    public static SkillPathActivation activation(List<Skill> conditional, String workDir, Supplier<Path> ignoreScope) {
        final Path root = Paths.get(workDir).toAbsolutePath().normalize();
        return new SkillPathActivation(conditional, root, dir -> {
            Path scope = ignoreScope == null ? root : ignoreScope.get();
            Path base = dir.startsWith(scope) ? scope : root;
            return GitignoreFilter.isIgnoredDirectory(base, dir);
        });
    }

    /**
     * 判断“目录是否被 .gitignore 忽略”时的基准目录，按调用时的会话状态取：切入 worktree 后是 worktree 根，
     * 否则是工作空间根（根目录可热更新，不能在装配时定死）。
     * 2026-12-09 审计 P1 #8：worktree 建在主目录的 .minion/git-worktrees 下，项目又常把 .minion/ 写进 .gitignore；
     * 一律按主目录判的话，切入 worktree 后里面的嵌套技能永远发现不了。现在 worktree 里的目录按 worktree 自己的
     * .gitignore 判（主目录的规则管不到另一份检出），worktree 之外的目录仍按主目录判。
     */
    public static Supplier<Path> workspaceIgnoreScope(final Workspace ws) {
        return () -> ws.inWorktree()
                ? ws.worktreeRoot()
                : Paths.get(ws.workDir()).toAbsolutePath().normalize();
    }
}
