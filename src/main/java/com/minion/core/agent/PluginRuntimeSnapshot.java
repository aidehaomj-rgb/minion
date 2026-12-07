package com.minion.core.agent;

import com.minion.core.skills.Skill;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 插件运行时快照（2026-12-07 内网效能升级 W8）：一次装载之后的插件技能与子代理定义，带版本号。
 * 装配方（界面 SessionManager / Headless）在 {@code AtomicReference<PluginRuntimeSnapshot>} 里维护当前快照，
 * 每次重载版本号加一；{@link AgentLoop} 在<b>每轮开始前</b>比对版本号，变了就换掉本会话的插件技能与
 * 子代理定义——启用 / 停用插件对已打开的会话下一轮就生效，不用新建会话。
 *
 * <p>命令、Hook、托管 MCP、脚本工具不在快照里：它们由装配方在重载时当场对所有会话生效。
 */
public final class PluginRuntimeSnapshot {
    public final long version;
    /** 已启用插件的技能（来源 SOURCE_PLUGIN） */
    public final List<Skill> skills;
    /** 已启用插件的子代理定义 */
    public final List<AgentDefinitions.Definition> agents;

    public PluginRuntimeSnapshot(long version, List<Skill> skills, List<AgentDefinitions.Definition> agents) {
        this.version = version;
        this.skills = Collections.unmodifiableList(new ArrayList<Skill>(skills == null
                ? Collections.<Skill>emptyList() : skills));
        this.agents = Collections.unmodifiableList(new ArrayList<AgentDefinitions.Definition>(agents == null
                ? Collections.<AgentDefinitions.Definition>emptyList() : agents));
    }

    /** 什么插件都没有的起始快照 */
    public static PluginRuntimeSnapshot empty() {
        return new PluginRuntimeSnapshot(0, Collections.<Skill>emptyList(),
                Collections.<AgentDefinitions.Definition>emptyList());
    }
}
