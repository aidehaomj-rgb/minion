package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.security.bash.BashCommandAnalyzer;
import com.minion.core.security.bash.BashCommandSplitter;
import com.minion.core.tools.DangerousCommands;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 代码子任务在自己的 git worktree 里执行（requiresMerge）时的自测口径（2026-12-02）。
 *
 * <p>以前这类子任务只开放读写类工具，改完代码没法编译、没法跑测试（外部体检报告点名的缺口）。
 * 现在多给四个工具：Bash、Build、Git（只读）、LSP。后台子 Agent 没法回答确认（问 = 拒），所以口径要窄：
 * <ul>
 *   <li>命令先过 BashCommandAnalyzer 与 DangerousCommands：联网、装包、改系统设置、危险命令一律拒绝
 *       （与现有后台 worker 相同的那一道闸）；</li>
 *   <li>另外不接受 git 的写操作（提交、推送、改分支…）——worktree 的合并走 OutputMerge 的逐文件验收，
 *       提交会让生命周期登记对不上。这是一道口径闸而不是安全边界：能跑 Bash 就能跑本地脚本，
 *       这里只保证模型直接下出的 git 命令不会绕开合并验收；</li>
 *   <li>不接受后台进程（run_in_background / sandbox）：子任务结束时它还活着；</li>
 *   <li>Build 只开放结构化的 test / build / syntax_check / verify / detect / artifacts，
 *       不开放 command（绕过命令分析器的原样执行）和 serve（拉起后台服务）。</li>
 * </ul>
 * 没有隔离 worktree 的范围 worker 不适用：它们的命令会落在主目录里，超出登记范围。
 */
public final class WorktreeCommandPolicy {
    private WorktreeCommandPolicy() { }

    private static final Set<String> TOOLS = new HashSet<String>(Arrays.asList("bash", "build", "git", "lsp"));
    private static final Set<String> BUILD_ACTIONS = new HashSet<String>(Arrays.asList(
            "detect", "artifacts", "verify", "test", "build", "syntax_check"));
    /** 只读的 git 子命令：带什么参数都不改仓库 */
    private static final Set<String> READ_ONLY_GIT = new HashSet<String>(Arrays.asList(
            "status", "diff", "log", "show", "rev-parse", "ls-files", "blame", "grep", "describe", "merge-base",
            "cat-file", "ls-tree", "shortlog", "name-rev", "annotate", "for-each-ref", "rev-list", "whatchanged",
            "version"));
    /** 只读子命令里仍然会写文件、翻页器或外部程序的参数 */
    private static final Set<String> EXECUTING_ARGS = new HashSet<String>(Arrays.asList(
            "-O", "--ext-diff", "--textconv", "-o", "--output"));
    /** git 子命令之前允许的全局选项：只有换目录和不影响行为的开关。-c / --git-dir / --work-tree 能换仓库或注入别名，不放行 */
    private static final Set<String> GIT_FLAGS = new HashSet<String>(Arrays.asList(
            "--no-pager", "--no-optional-locks", "--literal-pathspecs", "--no-replace-objects"));
    /** git branch：只认列出 / 查询；带名字或 -d / -m 之类就是写 */
    private static final Set<String> BRANCH_READ_FLAGS = new HashSet<String>(Arrays.asList(
            "-a", "--all", "-r", "--remotes", "-v", "--verbose", "-vv", "--show-current", "--list", "-l", "-h"));
    private static final Set<String> BRANCH_COMMIT_FILTERS = new HashSet<String>(Arrays.asList(
            "--contains", "--no-contains", "--merged", "--no-merged", "--points-at"));
    private static final Set<String> TAG_READ_FLAGS = new HashSet<String>(Arrays.asList("-l", "--list", "-h", "-n", "--omit-empty"));
    private static final Set<String> CONFIG_READ = new HashSet<String>(Arrays.asList(
            "--get", "--get-all", "--get-regexp", "-G", "--get-urlmatch", "--list", "-l", "--name-only", "-z", "--null",
            "--show-origin", "--show-scope", "-h"));

    public static boolean isSelfCheckTool(String name) {
        return name != null && TOOLS.contains(name.toLowerCase(Locale.ROOT));
    }

    /** 工具调用参数是否在自测口径内；不在口径内的工具返回 false */
    public static boolean permits(String name, JsonObject args) {
        String tool = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if ("bash".equals(tool)) {
            if (flag(args, "run_in_background") || flag(args, "sandbox")) return false;
            String command = args != null && args.has("command") && !args.get("command").isJsonNull()
                    ? args.get("command").getAsString() : null;
            return commandAllowed(command);
        }
        if ("build".equals(tool)) {
            String action = text(args, "action").toLowerCase(Locale.ROOT);
            return BUILD_ACTIONS.contains(action);
        }
        if ("git".equals(tool)) return ToolExecutionGuard.readOnly("Git", args);
        return "lsp".equals(tool);
    }

    /** 同上，但知道主目录在哪：worktree 子任务的 Bash 不能带着“回到主目录”的路径执行（见 {@link #touchesMainDirectory}） */
    public static boolean permits(String name, JsonObject args, String worktreeRoot, String mainRoot) {
        if (worktreeRoot == null || mainRoot == null) return permits(name, args);
        String tool = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (!"bash".equals(tool)) return permits(name, args);
        if (flag(args, "run_in_background") || flag(args, "sandbox")) return false;
        String command = args != null && args.has("command") && !args.get("command").isJsonNull()
                ? args.get("command").getAsString() : null;
        return commandAllowed(command) && !touchesMainDirectory(command, worktreeRoot, mainRoot);
    }

    /**
     * 字面检查：命令里每个像路径的词（绝对路径、以 .. 开头的相对路径）解析后落在主目录内、又在 worktree 之外，就判为会碰主目录。
     * 本机没有 OS 沙箱，做不到“防”；至少把最常见的误操作挡在执行前——cd ../../.. && mvn clean package、
     * sed -i … D:/proj/src/Main.java、> D:/proj/out.txt：它们以前不弹确认就执行，改动落在主目录（别的子任务的范围、用户未提交的文件）。
     */
    static boolean touchesMainDirectory(String command, String worktreeRoot, String mainRoot) {
        if (command == null || command.trim().isEmpty()) return false;
        try {
            String worktree = java.nio.file.Paths.get(worktreeRoot).toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            String main = java.nio.file.Paths.get(mainRoot).toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            if (worktree.equals(main)) return false;
            for (String sub : BashCommandSplitter.split(command).subCommands) {
                List<String> tokens = tokenize(sub);
                if (tokens == null) return true;                        // 引号不配对等解析不了的情况：按会碰主目录处理
                for (String token : tokens) {
                    if (token.isEmpty() || token.startsWith("-")) continue;
                    String candidate = token.replace('\\', '/');
                    java.nio.file.Path resolved;
                    if (candidate.length() > 2 && candidate.charAt(1) == ':' && candidate.charAt(2) == '/') {
                        resolved = java.nio.file.Paths.get(candidate).toAbsolutePath().normalize();   // 绝对路径
                    } else if (candidate.equals("..") || candidate.startsWith("../")) {
                        resolved = java.nio.file.Paths.get(worktree).resolve(candidate).normalize();  // 相对 worktree 的 .. ：看它爬到哪里
                    } else continue;
                    String resolvedText = resolved.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
                    if (resolvedText.equals(main) || resolvedText.startsWith(main + "/")) {
                        if (!(resolvedText.equals(worktree) || resolvedText.startsWith(worktree + "/"))) return true;
                    }
                }
            }
            return false;
        } catch (Exception unparsable) { return true; }
    }

    /** worktree 内可以执行的命令：不能被分析器判为告警类，且每一段里的 git 都只能是只读子命令 */
    public static boolean commandAllowed(String command) {
        if (command == null || command.trim().isEmpty()) return false;
        if (DangerousCommands.isDangerous(command)) return false;
        if (new BashCommandAnalyzer().analyze(command).asks()) return false;
        BashCommandSplitter.Result split = BashCommandSplitter.split(command);
        if (split.subCommands.isEmpty()) return false;
        for (String sub : split.subCommands) {
            List<String> tokens = tokenize(sub);
            if (tokens == null) return false;                       // 引号不配对等解析不了的情况：不放行
            int i = skipPrefix(tokens);
            if (i < 0) return false;                                // GIT_* / PAGER 赋值：不放行
            if (i < tokens.size() && isGit(tokens.get(i)) && !gitReadOnly(tokens, i + 1)) return false;
        }
        return true;
    }

    /** 跳过环境变量赋值与 command / exec / builtin / time 这类包装；GIT_* / PAGER 能换仓库、注入配置或指定翻页器，不放行 */
    private static int skipPrefix(List<String> tokens) {
        int i = 0;
        while (i < tokens.size()) {
            String t = tokens.get(i);
            if (t.matches("[A-Za-z_][A-Za-z0-9_]*=.*")) {
                String name = t.substring(0, t.indexOf('=')).toUpperCase(Locale.ROOT);
                if (name.startsWith("GIT_") || name.equals("PAGER")) return -1;
                i++; continue;
            }
            if (Arrays.asList("command", "exec", "builtin", "time").contains(baseName(t))) { i++; continue; }
            break;
        }
        return i;
    }

    private static boolean isGit(String token) {
        return "git".equals(baseName(token));
    }

    private static String baseName(String token) {
        String t = token.replace('\\', '/');
        int slash = t.lastIndexOf('/');
        if (slash >= 0) t = t.substring(slash + 1);
        if (t.toLowerCase(Locale.ROOT).endsWith(".exe")) t = t.substring(0, t.length() - 4);
        return t.toLowerCase(Locale.ROOT);
    }

    /** git [全局选项] 子命令 [参数]：子命令与参数必须全是只读形态；拿不准一律 false */
    static boolean gitReadOnly(List<String> tokens, int from) {
        int i = from;
        String sub = null;
        while (i < tokens.size()) {
            String t = tokens.get(i);
            if (t.startsWith("-")) {
                if (sub != null) break;
                if ("--version".equals(t) || "--help".equals(t)) return true;
                if ("-C".equals(t)) { i += 2; continue; }
                if (GIT_FLAGS.contains(t)) { i++; continue; }
                return false;                                       // 其它全局选项：不放行
            }
            sub = t.toLowerCase(Locale.ROOT);
            break;
        }
        if (sub == null) return true;                               // 只写了 git：打印用法
        for (int k = i; k < tokens.size(); k++) {
            String t = tokens.get(k);
            if (EXECUTING_ARGS.contains(t) || t.startsWith("--open-files-in-pager") || t.startsWith("--output="))
                return false;
        }
        if (!READ_ONLY_GIT.contains(sub)) return ambiguousSubcommandReadOnly(sub, tokens, i + 1);
        return true;
    }

    /** 本身可读可写的子命令：只有明确的只读形态才放行 */
    private static boolean ambiguousSubcommandReadOnly(String sub, List<String> tokens, int from) {
        List<String> rest = tokens.subList(from, tokens.size());
        if ("branch".equals(sub) || "tag".equals(sub)) {
            // tag：-l / --list 是纯列出；其余写法与 branch 共用同一套只读开关
            Set<String> flags = "tag".equals(sub) ? TAG_READ_FLAGS : BRANCH_READ_FLAGS;
            boolean expectCommit = false;
            for (String t : rest) {
                if (expectCommit) { expectCommit = false; continue; }
                if (BRANCH_COMMIT_FILTERS.contains(t)) { expectCommit = true; continue; }
                if (t.startsWith("-")) {
                    if (!flags.contains(t) && !t.startsWith("--format=") && !t.startsWith("--sort=")
                            && !t.startsWith("--points-at=")) return false;
                    continue;
                }
                return false;                                       // 带了分支 / 标签名：新建、删除、改名都是写
            }
            return true;
        }
        if ("remote".equals(sub)) {
            // git remote / git remote -v / git remote get-url <name>；git remote show <name> 会联系远端，不放行
            if (rest.isEmpty() || Arrays.asList("-v", "--verbose").contains(rest.get(0))) return true;
            return rest.size() == 2 && "get-url".equals(rest.get(0));
        }
        if ("worktree".equals(sub)) return !rest.isEmpty() && Arrays.asList("list", "--help", "-h").contains(rest.get(0));
        if ("stash".equals(sub)) return !rest.isEmpty() && Arrays.asList("list", "show").contains(rest.get(0));
        if ("config".equals(sub)) {
            int words = 0;
            for (String t : rest) {
                if (t.startsWith("-")) { if (!CONFIG_READ.contains(t) && !t.startsWith("--default=")) return false; }
                else if (++words > 2) return false;                  // --get <key> [value-regex]
            }
            return !rest.isEmpty() && rest.get(0).startsWith("-");  // 不带读取选项的 git config 可能是写
        }
        return false;
    }

    /** 按空白切分，保留引号里的内容（去掉最外层引号）；引号不配对返回 null */
    static List<String> tokenize(String text) {
        List<String> out = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false, single = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == (single ? '\'' : '"')) { quoted = false; continue; }
                if (!single && c == '\\' && i + 1 < text.length()) { current.append(text.charAt(++i)); continue; }
                current.append(c);
                continue;
            }
            if (c == '\'' || c == '"') { quoted = true; single = c == '\''; continue; }
            if (Character.isWhitespace(c)) {
                if (current.length() > 0) { out.add(current.toString()); current.setLength(0); }
                continue;
            }
            current.append(c);
        }
        if (quoted) return null;
        if (current.length() > 0) out.add(current.toString());
        return out;
    }

    private static boolean flag(JsonObject args, String key) {
        return args != null && args.has(key) && !args.get(key).isJsonNull()
                && "true".equalsIgnoreCase(args.get(key).getAsString());
    }

    private static String text(JsonObject args, String key) {
        return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString().trim() : "";
    }
}
