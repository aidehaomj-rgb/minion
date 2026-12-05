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
}
