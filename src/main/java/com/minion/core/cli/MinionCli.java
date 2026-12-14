package com.minion.core.cli;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * CLI 参数解析与分流（开发说明 v2.4 §11.1）。
 *
 * <p>Boot 入口检测到 CLI 参数时路由本类；默认无参走 GUI。
 * {@code -p/--print} 非交互单次执行；{@code --input-format stream-json} 进入 NDJSON 双向协议；
 * {@code plugin config …} 是独立的子命令（{@link PluginCli}，管插件的用户配置）。
 * 参数集：prompt/model/permission-mode/allowedTools/max-turns/output-format/session/resume/
 * system-prompt/append-system-prompt/bare/verbose/config。
 *
 * <p>resume（-c / --continue / -r / --resume &lt;精确ID&gt;）从当前工作区独立的
 * headless 会话库恢复；新会话和续跑都会持久化，进程重启后仍可继续。</p>
 */
public final class MinionCli {

    /** 解析后的 CLI 参数 */
    public static final class Args {
        public String prompt;                      // 位置参数（一次性 prompt）
        public boolean print;                      // -p/--print
        public String outputFormat = "text";       // text|json|stream-json
        public String inputFormat = "text";        // text|stream-json
        public String model;                       // --model
        public String permissionMode = "default";  // --permission-mode
        public List<String> allowedTools = new ArrayList<String>();
        public int maxTurns = -1;
        public long maxBudget = -1;
        public String sessionDir;                  // 工作目录
        public String systemPrompt;                // --system-prompt（替换）
        public String appendSystemPrompt;          // --append-system-prompt（追加）
        public boolean bare;                       // --bare（极简：跳过 hooks/MINION.md/插件）
        public boolean verbose;                    // --verbose
        public List<String> settingsFiles = new ArrayList<String>();   // --settings（可重复，§13.1 CLI 层）
        public boolean resume;                     // -c/--continue
        public String resumeId;                    // -r/--resume <id|词>
        public boolean dangerouslySkipPermissions; // --dangerously-skip-permissions
        public boolean allowDangerouslySkipPermissions; // --allow-dangerously-skip-permissions
        /** --config key=value（可重复）：只覆盖本次进程的配置项，不写文件。冒烟 / 评测给单个用例换输出上限、上下文窗口用 */
        public List<String> configOverrides = new ArrayList<String>();
        /** --plugin-dir（可重复，2026-12-07 W8）：不经安装器直接装载的插件目录——本身是一个插件包，或它的每个子目录是 */
        public List<String> pluginDirs = new ArrayList<String>();

        boolean isCliMode() { return print || "stream-json".equals(outputFormat) || "stream-json".equals(inputFormat); }
    }

    private MinionCli() { }

    /** 是否含 CLI 参数（Boot 分流判据：无 CLI 参数走 GUI） */
    public static boolean isCliInvocation(String[] argv) {
        for (String a : argv) {
            if (a.equals("-p") || a.equals("--print") || a.startsWith("--output-format")
                    || a.startsWith("--input-format")
                    || a.equals("eval") || a.equals("doctor") || a.equals("plugin")
                    || a.equals("--version") || a.equals("-v"))
                return true;
        }
        return false;
    }

    /** 解析命令行参数：{@code --flag=value} 与 {@code --flag value} 等价；未知参数、非法取值直接报错
     *  （Boot 打印到 stderr、退出码 1）。以前两者都悄悄丢掉：{@code --model=x} 不生效，调用方以为换了模型；
     *  {@code --output-format=stream-json} 被丢掉后进程按普通文本跑，调用方拿着散文当 NDJSON 解析（2026-12-01 审查） */
    public static Args parse(String[] argv) {
        return parse(argv, System.getenv());
    }

    /** 同上；env 给非 null 时从中读 {@link com.minion.core.config.ConfigOverrides#ENV_NAME} 里的覆盖项（单测注入） */
    public static Args parse(String[] argv, java.util.Map<String, String> env) {
        Args args = new Args();
        // 环境变量里的覆盖项排在命令行前面：两边都写了的，命令行的赢
        if (env != null) args.configOverrides.addAll(com.minion.core.config.ConfigOverrides.fromEnv(env));
        List<String> tokens = new ArrayList<String>();
        for (String a : argv) {
            int eq = a.startsWith("--") ? a.indexOf('=') : -1;
            if (eq > 2) {
                tokens.add(a.substring(0, eq));
                tokens.add(a.substring(eq + 1));
            } else tokens.add(a);
        }
        argv = tokens.toArray(new String[0]);
        boolean permissionModeGiven = false;
        List<String> positional = new ArrayList<String>();
        for (int i = 0; i < argv.length; i++) {
            String a = argv[i];
            switch (a) {
                case "-p": case "--print": args.print = true; break;
                case "--output-format": args.outputFormat = value(argv, ++i, a); break;
                case "--input-format": args.inputFormat = value(argv, ++i, a); break;
                case "--model": args.model = value(argv, ++i, a); break;
                case "--permission-mode":
                    args.permissionMode = value(argv, ++i, a); permissionModeGiven = true; break;
                case "--allowedTools": case "--allowed-tools":
                    args.allowedTools.addAll(Arrays.asList(value(argv, ++i, a).split(","))); break;
                case "--max-turns": args.maxTurns = Integer.parseInt(number(argv, ++i, a)); break;
                case "--max-budget": args.maxBudget = Long.parseLong(number(argv, ++i, a)); break;
                case "--system-prompt": args.systemPrompt = value(argv, ++i, a); break;
                case "--system-prompt-file":
                    args.systemPrompt = readFile(value(argv, ++i, a)); break;
                case "--append-system-prompt": args.appendSystemPrompt = value(argv, ++i, a); break;
                case "--append-system-prompt-file":
                    args.appendSystemPrompt = readFile(value(argv, ++i, a)); break;
                case "--bare": args.bare = true; break;
                case "--verbose": args.verbose = true; break;
                case "--dangerously-skip-permissions": args.dangerouslySkipPermissions = true; break;
                case "--allow-dangerously-skip-permissions": args.allowDangerouslySkipPermissions = true; break;
                case "-c": case "--continue": args.resume = true; break;
                case "-r": case "--resume": args.resume = true; args.resumeId = value(argv, ++i, a); break;
                case "--settings":   // §13.1 CLI 层：可重复，settings.json 文件路径
                    args.settingsFiles.add(value(argv, ++i, a));
                    break;
                case "--config":     // 可重复：key=value，只覆盖本次进程（2026-12-06）
                    args.configOverrides.add(value(argv, ++i, a));
                    break;
                case "--plugin-dir": // 可重复：直接装载的插件目录（2026-12-07 W8）
                    args.pluginDirs.add(value(argv, ++i, a));
                    break;
                // 布尔开关（当前版本不消费）：不能吃掉后面的 token，以前 --no-session-persistence -p hi 会把 -p 一起吃掉
                case "--fork-session": case "--no-session-persistence":
                case "--relaunched":   // Boot 自举子进程时透传的内部标记
                case "--version":      // Boot 按“没有提示词”打印版本
                    break;
                case "--json-schema": case "--fallback-model": case "--agent": case "--agents":
                case "--session-id":
                case "--disallowedTools": case "--tools": case "--add-dir": case "--mcp-config":
                case "--strict-mcp-config": case "--setting-sources":
                case "--disable-slash-commands": case "-n": case "--name":
                    ++i;   // 带值参数：跳过值（当前版本不消费）
                    break;
                default:
                    if (a.startsWith("--")) throw new IllegalArgumentException("未知参数: " + a);
                    if (a.startsWith("-") && a.length() > 1) {
                        // 短参数组合（如 -vp）
                        for (char c : a.substring(1).toCharArray())
                            if (c == 'p') args.print = true;
                            else if (c == 'v') args.verbose = true;
                            else if (c == 'c') args.resume = true;
                    } else if (!a.startsWith("-")) {
                        positional.add(a);
                    }
                    break;
            }
        }
        if (!positional.isEmpty()) args.prompt = String.join(" ", positional);
        if (!Arrays.asList("text", "json", "stream-json").contains(args.outputFormat))
            throw new IllegalArgumentException("--output-format 仅支持 text|json|stream-json: " + args.outputFormat);
        if (!Arrays.asList("text", "stream-json").contains(args.inputFormat))
            throw new IllegalArgumentException("--input-format 仅支持 text|stream-json: " + args.inputFormat);
        // 以前写错的模式被静默忽略、按默认模式跑；合法值以 PermissionContext.parseMode 为准
        if (permissionModeGiven && com.minion.core.security.permission.PermissionContext.parseMode(args.permissionMode) == null)
            throw new IllegalArgumentException("--permission-mode 不支持: " + args.permissionMode);
        // -c / -r 由 HeadlessRunner 从当前工作区的 .minion/headless-sessions 装载；
        // 无历史、未知 ID 或跨工作区会话会在任何模型请求之前明确失败。
        return args;
    }

    private static String value(String[] argv, int index, String flag) {
        if (index >= argv.length) throw new IllegalArgumentException(flag + " 缺少值");
        return argv[index];
    }

    /** 数值型参数：非法时连参数名一起报，而不是一个裸的 NumberFormatException */
    private static String number(String[] argv, int index, String flag) {
        String raw = value(argv, index, flag);
        try { Long.parseLong(raw); return raw; }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException(flag + " 的值无效: " + raw); }
    }

    private static String readFile(String path) {
        try { return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8); }
        catch (Exception e) { throw new IllegalArgumentException("文件不可读: " + path); }
    }
}
