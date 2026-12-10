package com.minion.core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 命令行配置覆盖（{@code --config key=value}，可重复，2026-12-06）：只作用于本次进程，不写任何文件。
 * 冒烟与评测用它给单个用例换输出上限、上下文窗口等（比如把窗口调小，让“压缩后继续”在几千 token 内就能触发），
 * 不必改用户的 config.properties。
 */
public final class ConfigOverrides {
    private ConfigOverrides() { }

    /** 逐条写入 config（后面的覆盖前面的）；不是 key=value 的写法直接报错，不悄悄忽略。
     *  走 setTransient 而不是 set：set 会把值写回 config.properties，命令行的临时覆盖不能动用户的配置文件。 */
    public static void apply(Config config, List<String> overrides) {
        check(overrides);
        if (overrides == null) return;
        for (String override : overrides) {
            int eq = override.indexOf('=');
            config.setTransient(override.substring(0, eq).trim(), override.substring(eq + 1));
        }
    }

    /** 只校验写法：覆盖要交给别的进程执行时用（评测的父进程不读也不改配置） */
    public static void check(List<String> overrides) {
        if (overrides == null) return;
        for (String override : overrides) {
            int eq = override.indexOf('=');
            if (eq <= 0 || override.substring(0, eq).trim().isEmpty())
                throw new IllegalArgumentException("--config 需要 key=value: " + override);
        }
    }

    /** case.yaml 的 {@code config:} 映射（键与值都按字符串处理） */
    public static List<String> of(Map<String, String> values) {
        ArrayList<String> out = new ArrayList<String>();
        if (values == null) return out;
        for (Map.Entry<String, String> entry : values.entrySet()) out.add(entry.getKey() + "=" + entry.getValue());
        return out;
    }

    /**
     * 覆盖项经环境变量交给子进程时用的变量名（{@code minion eval --run} 起的无界面子进程，2026-12-09 审计 P1 #20）：
     * 一行一条 {@code key=value}。以前走子进程的命令行 {@code --config model.key=…}——命令行谁都能看到
     * （任务管理器、进程列表、崩溃报告），密钥等于明文贴在外面；环境变量只有本用户的进程读得到
     */
    public static final String ENV_NAME = "MINION_CONFIG";

    /**
     * 给会跑模型 / 项目能影响的程序的子进程用的环境里去掉 {@link #ENV_NAME}（2026-12-10 复核）。
     * 评测子进程启动时读了它之后，这个变量还在自己的环境里：它拉起的 Bash / Python / 脚本工具 / Hook / MCP / 构建
     * 这些孙进程一律继承，用例里一句 {@code echo %MINION_CONFIG%}（评测跑在 bypassPermissions 下，没人确认）
     * 就把明文的 model.key 读走了。JVM 没法改自己的环境，所以每起一个这样的子进程都摘一次；
     * 平时（不是评测子进程）环境里没有这个变量，这一下什么也不变
     */
    public static void hideFromChildren(ProcessBuilder builder) {
        if (builder == null) return;
        // Windows 的变量名不分大小写，而这里的环境表按大小写查（本机 Zulu 8 实测）：换个写法留下的也要摘掉
        builder.environment().keySet().removeIf(name -> name.equalsIgnoreCase(ENV_NAME));
    }

    /** 环境变量里的覆盖项：一行一条 key=value，空行跳过；写法不对直接报错，与命令行同一个口径。没设 = 空表 */
    public static List<String> fromEnv(Map<String, String> env) {
        ArrayList<String> out = new ArrayList<String>();
        if (env == null) return out;
        String raw = env.get(ENV_NAME);
        if (raw == null || raw.trim().isEmpty()) return out;
        for (String line : raw.split("\\r?\\n"))
            if (!line.trim().isEmpty()) out.add(line);
        check(out);
        return out;
    }

    /** 覆盖项写进环境变量的形态（一行一条）。值里带换行的写不进去：直接报错，不悄悄截断 */
    public static String toEnv(List<String> overrides) {
        check(overrides);
        if (overrides == null || overrides.isEmpty()) return "";
        for (String override : overrides)
            if (override.indexOf('\n') >= 0 || override.indexOf('\r') >= 0)
                throw new IllegalArgumentException("配置值里不能有换行（它要经环境变量 " + ENV_NAME + " 交给子进程）: "
                        + override.substring(0, override.indexOf('=')));
        return String.join("\n", overrides);
    }
}
