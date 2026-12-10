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
     * 字面检查：命令里每个像路径的词解析后落在主目录内、又在 worktree 之外，就判为会碰主目录。
     * 本机没有 OS 沙箱，做不到“防”；至少把最常见的误操作挡在执行前——cd ../../.. && mvn clean package、
     * sed -i … D:/proj/src/Main.java、> D:/proj/out.txt：它们以前不弹确认就执行，改动落在主目录（别的子任务的范围、用户未提交的文件）。
     *
     * <p>认的写法（2026-12-10 审计 P1 #25 补齐）：绝对路径 X:/… 和 Git Bash 的 /x/…；~ 和 ~/…；带 .. 段的相对路径
     * （..、../..、./..、sub/../../..）；粘在选项上的值（-C..、-f../pom.xml、--file=C:/…、-Ddir=../x）；粘着重定向符的
     * 目标（&gt;../x、2&gt;&gt;C:/x）。相对路径按命令里到此为止的 cd 之后的当前目录算：cd sub &amp;&amp; sed -i … ../../../pom.xml
     * 改到的是主目录的文件，按 worktree 根算看不出来。
     */
    static boolean touchesMainDirectory(String command, String worktreeRoot, String mainRoot) {
        if (command == null || command.trim().isEmpty()) return false;
        try {
            String worktree = slash(java.nio.file.Paths.get(worktreeRoot).toAbsolutePath().normalize());
            String main = slash(java.nio.file.Paths.get(mainRoot).toAbsolutePath().normalize());
            if (worktree.equals(main)) return false;
            String cwd = worktree;                                   // 命令里的 cd 依次生效；null = 不知道当前目录在哪
            for (String sub : BashCommandSplitter.split(command).subCommands) {
                List<String> tokens = tokenize(sub);
                if (tokens == null) return true;                      // 引号不配对等解析不了的情况：按会碰主目录处理
                for (String token : tokens)
                    for (String candidate : pathCandidates(token))
                        if (touchesMain(candidate, cwd, worktree, main)) return true;
                int word = skipPrefix(tokens);
                if (word >= 0 && word < tokens.size() && baseName(tokens.get(word)).equals("cd")) {
                    String dir = cdTarget(tokens, word + 1);
                    java.nio.file.Path next = dir == null ? null : directoryOf(dir, cwd);
                    cwd = next == null ? null : slash(next);
                }
            }
            return false;
        } catch (Exception unparsable) { return true; }
    }

    /** 一个词里可能藏着路径的部分：重定向的目标、粘在选项上的值、环境变量赋值的值 */
    private static List<String> pathCandidates(String token) {
        List<String> out = new ArrayList<String>();
        String t = token.replace('\\', '/');
        String body = t.replaceFirst("^\\d*[&<>]+", "");               // >../x、2>>C:/x、<<EOF
        if (body.isEmpty() || body.startsWith("&")) return out;
        if (body.startsWith("-")) {
            int equals = body.indexOf('=');
            if (equals >= 0) addValue(out, body.substring(equals + 1));            // --file=C:/x、-Ddir=../x
            else if (body.length() > 2 && Character.isLetter(body.charAt(1)) && startsPath(body.substring(2)))
                addValue(out, body.substring(2));                                 // -C..、-f../pom.xml、-C/c/proj
            return out;
        }
        out.add(body);
        int equals = body.indexOf('=');                                          // FOO=../x cmd：值那一半
        if (equals > 0) addValue(out, body.substring(equals + 1));
        return out;
    }

    private static void addValue(List<String> out, String value) {
        if (!value.isEmpty() && !value.startsWith("&")) out.add(value);
    }

    private static boolean startsPath(String value) {
        return value.startsWith(".") || value.startsWith("/") || value.startsWith("~")
                || (value.length() > 2 && value.charAt(1) == ':' && value.charAt(2) == '/');
    }

    /** 解析后落在主目录内、又在 worktree 之外 */
    private static boolean touchesMain(String candidate, String cwd, String worktree, String main) {
        if (candidate.isEmpty() || candidate.startsWith("&") || candidate.contains("://")) return false;
        java.nio.file.Path resolved = absolute(candidate);
        if (resolved == null) {
            if (cwd == null) return climbs(candidate);                 // 当前目录不知道（裸 cd / cd -）：只有往上爬的才算
            // 命令里 cd 出了 worktree（cd ../../..）：不带 .. 的相对路径也可能落在主目录里，按 cd 之后的目录算。
            // 以前一律当成「留在当前目录下面」放过（2026-12-10 复核）
            try { resolved = java.nio.file.Paths.get(cwd).resolve(candidate).normalize(); }
            catch (RuntimeException notAPath) {                         // 带通配符的词（--include=*.java）解析不成路径
                // 当前目录在主目录里、又在 worktree 之外时，通配展开出来多半就是主目录的文件：按会碰主目录处理
                return (cwd.equals(main) || cwd.startsWith(main + "/"))
                        && !cwd.equals(worktree) && !cwd.startsWith(worktree + "/");
            }
        }
        String text = slash(resolved);
        if (!text.equals(main) && !text.startsWith(main + "/")) return false;
        return !text.equals(worktree) && !text.startsWith(worktree + "/");
    }

    /** 绝对写法的路径：X:/…；Git Bash 的 /x/…（就是 X:/…）；~ 和 ~/…（按 user.home）。不是绝对写法返回 null */
    private static java.nio.file.Path absolute(String candidate) {
        if (candidate.length() > 2 && candidate.charAt(1) == ':' && candidate.charAt(2) == '/')
            return java.nio.file.Paths.get(candidate).toAbsolutePath().normalize();
        if (candidate.length() > 2 && candidate.charAt(0) == '/' && Character.isLetter(candidate.charAt(1)) && candidate.charAt(2) == '/')
            return java.nio.file.Paths.get(candidate.substring(1, 2).toUpperCase(Locale.ROOT) + ":" + candidate.substring(2))
                    .toAbsolutePath().normalize();
        String home = System.getProperty("user.home");
        if ((candidate.equals("~") || candidate.startsWith("~/")) && home != null && !home.trim().isEmpty())
            return java.nio.file.Paths.get(home).resolve(candidate.length() > 2 ? candidate.substring(2) : "")
                    .toAbsolutePath().normalize();
        return null;
    }

    private static boolean climbs(String candidate) {
        for (String part : candidate.split("/")) if (part.equals("..")) return true;
        return false;
    }

    private static String slash(java.nio.file.Path path) {
        return path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    /** cd 的目标：跳过 -L / -P 这类选项。裸 cd（回 home）、cd -（回上一个目录）没有可算的目标，返回 null */
    private static String cdTarget(List<String> tokens, int from) {
        for (int i = from; i < tokens.size(); i++) {
            String t = tokens.get(i);
            if (t.equals("--")) continue;
            if (t.equals("-") || (t.startsWith("-") && t.length() > 1)) return null;
            return t;
        }
        return null;
    }

    /** cd 之后的当前目录：绝对写法按它自己，相对写法接在原当前目录后面。变量 / 通配 / 原目录未知时返回 null */
    private static java.nio.file.Path directoryOf(String dir, String cwd) {
        if (dir.indexOf('$') >= 0 || dir.indexOf('*') >= 0 || dir.indexOf('?') >= 0 || dir.indexOf('`') >= 0) return null;
        java.nio.file.Path absolute = absolute(dir);
        if (absolute != null) return absolute;
        return cwd == null ? null : java.nio.file.Paths.get(cwd).resolve(dir).normalize();
    }

    /**
     * 命令里有没有现场喂给解释器的代码：python -c "…"、node -e、perl -e、heredoc / 管道进 python。命令分析器只看命令行，
     * 看不到这些代码里面做了什么——联网、装包、提交、改主目录的口径对它都不生效。只认脚本文件 / 模块名（python x.py、
     * python -m pytest）不算：那和别的自测命令一样。
     */
    public static boolean inlineCode(String command) {
        if (command == null || command.trim().isEmpty()) return false;
        try {
            for (String sub : BashCommandSplitter.split(command).subCommands) {
                List<String> tokens = tokenize(sub);
                if (tokens == null) return true;                       // 引号不配对等解析不了的情况：按有内联代码处理
                int word = skipWrappers(tokens);
                if (word < 0 || word >= tokens.size()) continue;
                String program = baseName(tokens.get(word));
                if (!INLINE.containsKey(program)) continue;
                boolean code = false;                                  // 看到了内联代码的开关
                boolean script = false;                                // 看到了脚本文件 / 模块名
                boolean info = false;                                  // 只问版本 / 帮助
                for (int i = word + 1; i < tokens.size() && !code; i++) {
                    String lower = tokens.get(i).toLowerCase(Locale.ROOT);
                    if (lower.equals("--") || lower.equals("-") || lower.startsWith("<")) continue;   // 选项结束 / 读标准输入 / heredoc 起始符
                    if (lower.startsWith("-") && lower.length() > 1) {
                        if (INFO.contains(lower)) info = true;
                        else if (CLUSTER.contains(program)) code = letters(lower.substring(1)).contains("e");   // perl -ne '…'
                        else if (PYTHON.contains(program)) {
                            // python -W ignore -c "…"、python -uc "…"：-c 可以跟在带值的 -W / -X / -Q 后面，
                            // 也可以和别的短选项串在一起（2026-12-10 复核：以前这两种写法都当成「后面是脚本文件」放过去）
                            if (lower.equals("-w") || lower.equals("-x") || lower.equals("-q")
                                    || lower.equals("--check-hash-based-pycs")) i++;    // 值在下一个词
                            else code = pythonCode(lower);
                        }
                        else code = inlineFlag(program, lower);
                        continue;
                    }
                    script = true;                                    // 第一个非选项参数：脚本文件 / 模块名
                    break;
                }
                // 没有脚本文件：代码从标准输入来（heredoc、here-string、管道）。heredoc 起始符留在这一段里，直接看得到
                if (code || ((!script && !info) || sub.contains("<<"))) return true;
            }
            return false;
        } catch (Exception unparsable) { return true; }
    }

    /** 解释器和它们“后面的参数是代码”的开关（不带横线，小写；短开关粘着代码也算，如 -cprint(1)） */
    private static final java.util.Map<String, String[]> INLINE = new java.util.HashMap<String, String[]>();
    private static final Set<String> CLUSTER = new HashSet<String>(Arrays.asList("perl", "ruby"));
    /** python 一族：开关按字母组认（见 {@link #pythonCode}），-c 的后面是代码 */
    private static final Set<String> PYTHON = new HashSet<String>(Arrays.asList("python", "python2", "python3", "py"));
    private static final Set<String> INFO = new HashSet<String>(Arrays.asList(
            "-v", "-vv", "-vvv", "-V", "-h", "-?", "--help", "--version", "--usage"));
    static {
        String[] python = {"c"};
        INLINE.put("python", python); INLINE.put("python2", python); INLINE.put("python3", python); INLINE.put("py", python);
        INLINE.put("node", new String[]{"e", "p", "--eval", "--print"}); INLINE.put("nodejs", INLINE.get("node"));
        INLINE.put("php", new String[]{"r"});
        INLINE.put("perl", new String[0]); INLINE.put("ruby", new String[0]);   // 它们的开关按字母组认，见 CLUSTER
    }

    /** python 的短选项串里有没有 -c；先碰到带值的 -W / -X / -Q 就停（后面紧贴的是它的值）。没有长选项形态的 -c */
    private static boolean pythonCode(String flag) {
        if (flag.startsWith("--")) return false;
        for (int k = 1; k < flag.length(); k++) {
            char c = flag.charAt(k);
            if (c == 'c') return true;
            if (c == 'w' || c == 'x' || c == 'q') return false;
        }
        return false;
    }

    /** 短开关按字母组认（-e、-pe、-e"1"），长开关要么整词相等、要么带 = 的值（--eval=1+1）。
     *  以前一律 {@code flag.startsWith("-" + known)}，known 本身是 {@code --eval} 时拼出三个横线，node --eval 永远认不出来（2026-12-10 复核） */
    private static boolean inlineFlag(String program, String flag) {
        for (String known : INLINE.get(program)) {
            if (known.startsWith("--")) {
                if (flag.equals(known) || flag.startsWith(known + "=")) return true;
            } else if (!flag.startsWith("--") && letters(flag.substring(1)).contains(known)) return true;
        }
        return false;
    }

    /** 开关里的字母部分：-ne '…' 是 n 和 e */
    private static String letters(String body) {
        int end = 0;
        while (end < body.length() && Character.isLetter(body.charAt(end))) end++;
        return body.substring(0, end);
    }

    /** skipPrefix 之后再跳过 nohup / nice / timeout / env 这几层包装，落到真正要执行的程序上 */
    private static int skipWrappers(List<String> tokens) {
        int i = skipPrefix(tokens);
        if (i < 0) return -1;
        while (i < tokens.size()) {
            String word = baseName(tokens.get(i));
            if (word.equals("nohup")) { i++; continue; }
            // 包装再套一层包装（env A=1 command python -c …）：command / builtin / time 自己不带代码，接着往里找
            if (word.equals("command") || word.equals("builtin") || word.equals("time")) {
                i++;
                while (i < tokens.size() && tokens.get(i).startsWith("-")) i++;
                continue;
            }
            if (word.equals("nice")) {                                // nice [-n 优先级] cmd
                i++;
                while (i < tokens.size() && tokens.get(i).startsWith("-")) {
                    if (tokens.get(i).equals("-n") && i + 1 < tokens.size()) i++;
                    i++;
                }
                continue;
            }
            if (word.equals("timeout")) {                             // timeout [选项] 时长 cmd
                i++;
                while (i < tokens.size() && tokens.get(i).startsWith("-")) i++;
                if (i < tokens.size()) i++;
                continue;
            }
            if (word.equals("env")) {                                 // env [-i] [VAR=x] cmd：带 = 的词它一律当赋值，名字合不合法不管
                i++;
                while (i < tokens.size()) {
                    String t = tokens.get(i);
                    if (t.startsWith("-") || t.indexOf('=') > 0) { i++; continue; }
                    break;
                }
                continue;
            }
            break;
        }
        return i;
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
