package com.minion.core.agent;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 子 Agent 的浏览器清理钩子（2.4.46）：子 Agent 每次真正跑起来之前登记一个钩子，到了成功的终态时触发——放开它的页签租约、
 * 忘记它的确认门。失败、超时、取消、异常都不触发，钩子留着给续跑用，租约和页签也留着供它重新观察后续跑。
 *
 * <p>纯静态、有界：键是子会话的完整会话号（主会话号 + "-agent-" + 子任务号）；成功的钩子触发后自删，
 * 主会话删除时整家族一起清掉。不改 {@code AgentLoop}，也不动 {@code releaseChildRuntime} 原来的收尾。</p>
 */
public final class ChildBrowserLifecycleHooks {
    private ChildBrowserLifecycleHooks() { }

    /** 子 Agent 到了终态。successfulTerminal 为 true 表示成功结束（失败、超时、取消、异常都是 false） */
    public interface Hook { void onChildTerminal(String fullChildSessionId, boolean successfulTerminal); }

    private static final ConcurrentMap<String, Hook> HOOKS = new ConcurrentHashMap<String, Hook>();

    /** 子会话完整会话号：主会话号 + "-agent-" + 子任务号；任一个是空白就是 null */
    public static String keyFor(String rootSessionId, String taskChildId) {
        if (rootSessionId == null || rootSessionId.trim().isEmpty() || taskChildId == null || taskChildId.trim().isEmpty()) return null;
        return rootSessionId.trim() + "-agent-" + taskChildId.trim();
    }

    /** 登记一个子 Agent 的终态钩子（重复登记以最后一次为准）；null 忽略 */
    public static void register(String fullChildSessionId, Hook hook) {
        if (fullChildSessionId == null || fullChildSessionId.trim().isEmpty() || hook == null) return;
        HOOKS.put(fullChildSessionId.trim(), hook);
    }

    /** 子 Agent 到了终态：钩子出错不往外抛；成功的终态触发以后自删，失败的终态留着 */
    public static void fire(String fullChildSessionId, boolean successfulTerminal) {
        if (fullChildSessionId == null || fullChildSessionId.trim().isEmpty()) return;
        String key = fullChildSessionId.trim();
        Hook hook = HOOKS.get(key);
        if (hook == null) return;
        try { hook.onChildTerminal(key, successfulTerminal); } catch (RuntimeException ignored) { /* 清理钩子出错不能连累子任务的收尾 */ }
        if (successfulTerminal) HOOKS.remove(key, hook);
    }

    /** 主会话没了：它派出的全部子 Agent 的钩子一起清掉。「s10-agent-」「s1-agent2-」这种长得像但不是同一家族的不碰 */
    public static void unregisterFamily(String rootSessionId) {
        if (rootSessionId == null || rootSessionId.trim().isEmpty()) return;
        String root = rootSessionId.trim();
        String prefix = root + "-agent-";
        for (String key : HOOKS.keySet())
            if (key.equals(root) || (key.startsWith(prefix) && key.length() > prefix.length())) HOOKS.remove(key);
    }

    public static int sizeForTest() { return HOOKS.size(); }

    /** 测试用：清空全部登记 */
    public static void clearForTest() { HOOKS.clear(); }
}
