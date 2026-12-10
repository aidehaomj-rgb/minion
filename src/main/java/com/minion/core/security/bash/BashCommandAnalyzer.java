package com.minion.core.security.bash;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Bash 命令安全分析器（开发说明 v2.4 §4.4）：拆分 → 校验 → 只读判定 → 前缀建议。
 *
 * <p>结果三态：simple（干净子命令列表）/ too-complex（含展开/替换/控制流等 → 整体 ask）/
 * parse-failed（拆分失败 → 整条命令单元素，同样整体 ask；与参考一致不降级 deny）。
 *
 * <p>只读判定 = 白名单首词 + 逐命令验证器 + 无重定向/替换。fail-closed：未知 flag、
 * 输出文件类参数、含 $ 或花括号展开的 token 一律非只读；验证器与白名单可经
 * {@code bash.readonlyCommands} 扩展但只能收紧（新增命令默认非只读直到有验证器）。
 */
public final class BashCommandAnalyzer {

    /** 分析结论 */
    public static final class Analysis {
        public enum Kind { SIMPLE, TOO_COMPLEX, PARSE_FAILED }
        public final Kind kind;
        public final List<String> subCommands;
        public final List<BashChecks.Finding> findings;
        public final boolean readOnly;
        Analysis(Kind kind, List<String> subCommands, List<BashChecks.Finding> findings, boolean readOnly) {
            this.kind = kind;
            this.subCommands = subCommands;
            this.findings = findings;
            this.readOnly = readOnly;
        }
        public boolean asks() { return kind != Kind.SIMPLE || !findings.isEmpty(); }
    }

    /** 默认只读命令白名单（首词；可经配置扩展——扩展只收紧）。
     *  2026-12-02：去掉 sed（-i 原地改文件）、python / java（执行任意代码），它们以前让
     *  `sed -i s/a/b/ f.txt`、`python -c "shutil.rmtree('src')"` 被判成只读、零确认执行；
     *  加入 git（只读子命令由 GitDiffValidator 判）和 Windows 的查看类命令 */
    private static final Set<String> DEFAULT_READONLY = new HashSet<String>(Arrays.asList(
            "ls", "cat", "head", "tail", "grep", "egrep", "fgrep", "find", "pwd", "echo",
            "which", "where", "wc", "file", "stat", "du", "df", "whoami", "hostname", "date",
            "uname", "env", "printenv", "type", "command", "id", "groups", "tty", "true",
            "rg", "sort", "uniq", "cut", "awk", "diff", "cmp", "md5sum", "sha1sum",
            "sha256sum", "basename", "dirname", "realpath", "readlink", "git",
            "dir", "tree", "tasklist", "ver", "ipconfig", "systeminfo", "findstr", "vol", "cd"));

    private final Set<String> readonlyCommands;

    public BashCommandAnalyzer() { this(new String[0]); }

    /** extraReadonly 为用户配置追加（仅当对应验证器覆盖时才可能只读；git/find/awk/sed 等自带验证） */
    public BashCommandAnalyzer(String[] extraReadonly) {
        this.readonlyCommands = new HashSet<String>(DEFAULT_READONLY);
        if (extraReadonly != null)
            for (String c : extraReadonly) if (c != null && !c.trim().isEmpty()) readonlyCommands.add(c.trim().toLowerCase(Locale.ROOT));
    }

    public boolean isReadOnlyCommand(String word) {
        return word != null && readonlyCommands.contains(word.trim().toLowerCase(Locale.ROOT));
    }

    /** 分析整条命令（可能含多段子命令） */
    public Analysis analyze(String command) {
        if (command == null || command.trim().isEmpty())
            return new Analysis(Analysis.Kind.PARSE_FAILED,
                    Arrays.asList(command == null ? "" : command), new ArrayList<BashChecks.Finding>(), false);
        BashCommandSplitter.Result split = BashCommandSplitter.split(command);
        List<BashChecks.Finding> all = new ArrayList<BashChecks.Finding>();
        // 无引号 tag 的 heredoc 正文会做参数展开/命令替换：正文中的 $( 与反引号必须触发询问
        for (int h = 0; h < split.heredocBodies.size(); h++) {
            if (h < split.heredocQuoted.size() && Boolean.TRUE.equals(split.heredocQuoted.get(h))) continue;
            String body = split.heredocBodies.get(h);
            if (body.contains("$(") || body.contains("`"))
                all.add(new BashChecks.Finding("heredoc-substitution", "无引号 heredoc 正文含命令替换"));
        }
        boolean anySubstitution = false;
        for (String sub : split.subCommands) {
            List<BashChecks.Finding> findings = BashChecks.runAll(sub);
            // env X=1 cmd / command cmd：包装后面真正要执行的那条照常过下面所有检查；包装形式本身不算只读（isReadOnlyArgs）。
            // 按引号规则拆出来的参数，这里只用来还原包装；黑名单判断仍交给 DangerousCommands 的口径。
            // 这里用宽松的还原（认带路径的包装 /usr/bin/env、C:\…\env.exe，也认裸赋值 FOO=1 cmd、nice / timeout / nohup / time）：
            // 后台子 Agent 只拦「带告警的」命令，包装后面的子解释器、xargs、eval 以前被路径或赋值前缀挡住就看不到
            ShellWords.Unwrapped unwrapped = ShellWords.unwrapLoose(shellWords(sub));
            List<String> target = unwrapped.target;
            String effective = unwrapped.wrapped ? String.join(" ", target) : sub;
            // DangerousCommands 黑名单逐段检查（BashTool 层保留整条首词检查；此处覆盖复合命令第二段）
            String effectiveToken = com.minion.core.tools.DangerousCommands.effectiveToken(effective);
            if (com.minion.core.tools.DangerousCommands.isDangerous(effective) || unwrapped.opaque)
                findings.add(new BashChecks.Finding("dangerous-command", com.minion.core.tools.DangerousCommands.UNREADABLE.equals(effectiveToken)
                        ? "env / command 带了认不出的选项，看不到里面要执行的命令" : "黑名单命令段: " + effectiveToken));
            // 被包住的命令按首词查的几类告警（子解释器、xargs、eval/exec/source）原来只看命令的第一个词
            if (unwrapped.wrapped && !target.isEmpty()) {
                String inner = String.join(" ", target);
                BashChecks.checkInterpreter(inner, findings);
                BashChecks.checkXargs(inner, findings);
                BashChecks.checkDangerousBuiltins(inner, findings);
            }
            // 告警按命令名认：去掉包装之后真正要执行的那条，首词再归一（去路径、去 .exe）
            String name = commandName(target);
            if (name.equals("find") && !FindValidator.passes(target))
                findings.add(new BashChecks.Finding("find-mutating", "find 含改变文件系统的动作 flag"));
            if (name.equals("git") && !GitDiffValidator.passes(target))
                findings.add(new BashChecks.Finding("git-mutating", "git 子命令含输出/写参数"));
            String awkProblem = name.equals("awk") ? AwkValidator.failure(target) : null;
            if (awkProblem != null)
                findings.add(new BashChecks.Finding("awk-mutating", awkProblem));
            // rg --pre calc x：和 find -exec 一样是让别的程序替它干活，带告警（交互路径要确认；后台子 Agent 只拦带告警的）。
            // rg 的只读判定没有单独的验证器，就是靠这条告警让它不算只读（见 OutputOptionValidator.rgSpawnsProgram）
            String rgProgram = name.equals("rg") ? OutputOptionValidator.rgSpawnsProgram(target) : null;
            if (rgProgram != null)
                findings.add(new BashChecks.Finding("external-effect", rgProgram));
            // sed 脚本里执行命令、读写文件的几个命令同样带告警（sed 本来就不只读，这条是给后台子 Agent 那条路用的）
            String sedProblem = name.equals("sed") ? SedValidator.failure(target) : null;
            if (sedProblem != null)
                findings.add(new BashChecks.Finding("sed-mutating", sedProblem));
            ExternalEffect.Finding external = ExternalEffect.finding(target);
            if (external != null)
                findings.add(new BashChecks.Finding("external-effect", external.reason));
            all.addAll(findings);
            for (BashChecks.Finding f : findings)
                if (f.check.startsWith("command-substitution") || f.check.startsWith("process-substitution")
                        || f.check.startsWith("parameter-expansion") || f.check.startsWith("brace-expansion"))
                    anySubstitution = true;
        }
        if (anySubstitution)
            return new Analysis(Analysis.Kind.TOO_COMPLEX, split.subCommands, all, false);
        boolean readOnly = all.isEmpty() && allReadOnly(split.subCommands) && !hasRedirectOrPipeEffect(command);
        return new Analysis(Analysis.Kind.SIMPLE, split.subCommands, all, readOnly);
    }

    /** 全部子命令都通过白名单+验证器才只读 */
    private boolean allReadOnly(List<String> subCommands) {
        for (String sub : subCommands) {
            if (!isReadOnlySub(sub)) return false;
        }
        return true;
    }

    /** 首词归一：小写、去 .exe（awk.exe / git.exe 和 awk / git 是同一个程序）；gawk / nawk / mawk 按 awk 算。
     *  带路径的词（./git、/usr/bin/awk）原样保留——白名单里没有它，照样不算只读：同名的可执行文件放在哪儿都行，
     *  白名单只能认 PATH 里按名字找出来的那一个 */
    static String commandWord(List<String> args) {
        if (args.isEmpty()) return "";
        String word = ShellWords.stripExe(args.get(0).toLowerCase(Locale.ROOT));
        return AWK_ALIASES.contains(word) ? "awk" : word;
    }

    /** 告警用的命令名：和 {@link #commandWord} 一样归一，再去掉路径前缀——/usr/bin/sed、./rg、C:\\…\\find.exe 和
     *  sed、rg、find 是同一个程序。只给告警用（后台子 Agent 只拦带告警的，路径前缀以前让这几类告警整段看不到，
     *  2026-12-10 终审）；只读判定不能去路径，还是走 commandWord */
    static String commandName(List<String> args) {
        if (args.isEmpty()) return "";
        String name = ShellWords.commandName(args.get(0));
        return AWK_ALIASES.contains(name) ? "awk" : name;
    }

    private static final Set<String> AWK_ALIASES = new HashSet<String>(Arrays.asList("gawk", "nawk", "mawk"));

    static List<String> shellWords(String sub) { return ShellWords.split(sub); }

    /** 单条子命令只读判定：白名单首词 + 验证器 + 无重定向/替换/展开 token */
    boolean isReadOnlySub(String sub) {
        // 剥离 heredoc 起始符 <<[-]TAG（输入流，不写文件）后再查输出/输入重定向
        String noHeredoc = sub.replaceAll("<<-?['\\\"]?[A-Za-z0-9_-]+", " ");
        if (noHeredoc.contains(">")) return false;
        if (noHeredoc.matches("(?s).*[^<]<[^<].*")) return false;
        if (sub.contains("$") || sub.contains("`")) return false;
        if (sub.contains("{") && sub.contains("}")) return false;
        return isReadOnlyArgs(shellWords(sub));
    }

    /** 拆成参数之后的只读判定。验证器看的都是去掉引号的参数——以前按空白切、引号留着，
     *  {@code git diff '--output=x'} 里的词是 {@code '--output=x'}，不是任何选项的样子（2026-12-09 审计 P0-1） */
    private boolean isReadOnlyArgs(List<String> args) {
        if (args.isEmpty()) return false;
        ShellWords.Unwrapped unwrapped = ShellWords.unwrap(args);
        if (unwrapped.wrapped) {
            // env、env X=1、env -i、command -v git 只打印信息；包装后面跟着要执行的命令就不算只读——
            // 那条命令自己是什么危险程度，由 analyze() 里对 target 的检查说话。以前没有这一段，
            // env X=1 rm -rf x、command git push 都是只读命令。
            // 只读判定用的还原（unwrap）里包装是 env / command 两个；没有命令时也还得在只读白名单里才算
            if (unwrapped.opaque || !unwrapped.target.isEmpty()) return false;
            return isReadOnlyCommand(commandWord(args));
        }
        String word = commandWord(args);
        if (!isReadOnlyCommand(word)) return false;
        // 逐命令验证器
        if (word.equals("find") && !FindValidator.passes(args)) return false;
        if (word.equals("git") && !GitDiffValidator.passes(args)) return false;
        if (word.equals("awk") && AwkValidator.failure(args) != null) return false;
        // ipconfig 只有“不带参数”和“/all”是查看；/release /renew /flushdns /dnsclientregisterdns 改网络状态
        if (word.equals("ipconfig") && !IpconfigValidator.passes(args)) return false;
        if (!OutputOptionValidator.passes(word, args)) return false;
        if (!GenericValidator.passes(args)) return false;
        return true;
    }

    /** ipconfig：无参数或 /all 才算只读 */
    static final class IpconfigValidator {
        static boolean passes(String sub) { return passes(shellWords(sub)); }
        static boolean passes(List<String> args) {
            if (args.size() <= 1) return true;
            return args.size() == 2 && args.get(1).equalsIgnoreCase("/all");
        }
    }

    /** 管道本身允许只读链（ls | grep）；重定向出文件则非只读（> 目标在上层已拦） */
    private boolean hasRedirectOrPipeEffect(String command) {
        String[] lines = command.split("\n", -1);
        for (String line : lines) {
            String t = line.trim();
            if (t.contains(">") || t.contains(">>")) {
                // 2>&1 / >&2 这类 fd 复制不产生文件
                String noFdDup = t.replaceAll("\\d*>&\\d*", "");
                if (noFdDup.contains(">")) return true;
            }
        }
        return false;
    }

    // ==================== 前缀提取（确认 UI 规则建议用，参考 prefix.ts 语义） ====================

    /** 按子命令首词取最长公共前缀建议；wrapper（nice/env/timeout）递归解包 ≤2 层 */
    public String suggestPrefix(String command) {
        if (command == null || command.trim().isEmpty()) return null;
        BashCommandSplitter.Result split = BashCommandSplitter.split(command);
        if (split.subCommands.isEmpty()) return null;
        // 词对齐最长公共前缀（npm run test && npm run lint → npm run；git status → git）
        return commonPrefixOfTokens(split.subCommands);
    }

    private static String unwrapWrapper(String word, int depth) {
        if (depth > 2) return word;
        if (word.equals("nice") || word.equals("env") || word.equals("timeout") || word.equals("nohup") || word.equals("sudo"))
            return word;   // 简化：wrapper 的真实下词需要 token 级解析，保守只返回 wrapper 自身
        return word;
    }

    /** 词对齐最长公共前缀（跨子命令） */
    private static String commonPrefixOfTokens(List<String> subs) {
        List<String[]> tokenLists = new ArrayList<String[]>();
        for (String s : subs) tokenLists.add(s.trim().split("\\s+"));
        if (tokenLists.isEmpty()) return null;
        if (tokenLists.size() == 1) return tokenLists.get(0)[0];   // 单命令只取首词
        int min = Integer.MAX_VALUE;
        for (String[] t : tokenLists) min = Math.min(min, t.length);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < min && i < 3; i++) {   // 最多 3 列，防超长前缀
            String token = tokenLists.get(0)[i];
            boolean same = true;
            for (String[] t : tokenLists) if (!t[i].equals(token)) { same = false; break; }
            if (!same) break;
            if (sb.length() > 0) sb.append(' ');
            sb.append(token);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    // ==================== 逐命令验证器 ====================

    /**
     * 联网 / 装包 / 改系统状态类命令：离开本机或改动本机配置，不论交互与否都要过人
     * （交互执行 → 弹确认；后台子 Agent 这类非交互路径 → 拒绝）。以前 curl -d @.env、wget、pip install、
     * npm install、net user、certutil、sc stop 都是“简单命令、无告警”，零确认直接跑（2026-12-02 审查）。
     */
    static final class ExternalEffect {
        static final class Finding { final String reason; Finding(String r) { reason = r; } }

        private static final Set<String> ALWAYS = new HashSet<String>(Arrays.asList(
                "curl", "wget", "certutil", "bitsadmin", "npx", "bcdedit", "diskpart", "vssadmin", "netsh",
                "rundll32", "regsvr32", "mshta", "wscript", "cscript", "schtasks", "winget", "choco", "scoop",
                "ftp", "tftp", "telnet", "nc", "ncat", "ssh", "scp", "sftp", "msbuild"));
        private static final Map<String, Set<String>> CONDITIONAL = new HashMap<String, Set<String>>();

        static {
            CONDITIONAL.put("pip", set("install", "uninstall", "download"));
            CONDITIONAL.put("pip3", set("install", "uninstall", "download"));
            CONDITIONAL.put("npm", set("install", "i", "add", "update", "up", "uninstall", "remove", "rm",
                    "publish", "exec", "x", "init", "link", "ln"));
            CONDITIONAL.put("yarn", set("add", "remove", "install", "publish", "dlx"));
            CONDITIONAL.put("pnpm", set("add", "remove", "install", "publish", "dlx"));
            CONDITIONAL.put("net", set("user", "localgroup", "group", "share", "start", "stop", "accounts",
                    "sessions", "password", "time", "file", "computer"));
            CONDITIONAL.put("sc", set("config", "delete", "start", "stop", "create", "failure", "boot", "flag", "sdset"));
            CONDITIONAL.put("reg", set("add", "delete", "import", "export", "load", "unload", "restore", "restorekey"));
            CONDITIONAL.put("wmic", set("delete", "call"));
            CONDITIONAL.put("git", set("push", "pull", "fetch", "clone", "remote"));
            CONDITIONAL.put("python", set("-m"));
            CONDITIONAL.put("python3", set("-m"));
        }

        private static Set<String> set(String... values) {
            return new HashSet<String>(Arrays.asList(values));
        }

        /** tokens 是去掉引号、去掉了 env / command 包装之后的参数（首词在 0 号位） */
        static Finding finding(List<String> tokens) {
            if (tokens.isEmpty()) return null;
            String word = com.minion.core.tools.DangerousCommands.firstToken(tokens.get(0));
            if (word.isEmpty()) return null;
            if (ALWAYS.contains(word)) return new Finding("联网 / 改系统状态类命令: " + word);
            Set<String> verbs = CONDITIONAL.get(word);
            if (verbs == null || tokens.size() < 2) return null;
            String verb = tokens.get(1).toLowerCase(Locale.ROOT);
            if (word.equals("git")) {
                // W14：先跳过全局选项再找子命令，git -C sub push 才不会被当成“-C 这个动词”漏过去。
                // 子命令前面还有能让 git 去读别处配置的全局选项时另带一条告警；联网类的子命令照旧按子命令报
                String untrusted = GitDiffValidator.untrustedGlobal(tokens);
                Finding global = untrusted == null ? null : new Finding("git " + untrusted);
                int at = GitDiffValidator.verbStart(tokens);
                if (at >= tokens.size()) return global;
                verb = tokens.get(at).toLowerCase(Locale.ROOT);
                // git remote / git remote -v 只是查看（-v 后面还跟了别的词就不是，与 GitDiffValidator 同口径）
                if (verb.equals("remote") && GitDiffValidator.listsRemotes(tokens.subList(at + 1, tokens.size()))) return global;
                return verbs.contains(verb) ? new Finding("git 联网子命令: " + verb) : global;
            }
            if (word.startsWith("python") && verb.equals("-m")) {
                // python -m pip install / python -m http.server 之类：模块名在下一个词
                String module = tokens.size() >= 3 ? tokens.get(2).toLowerCase(Locale.ROOT) : "";
                if (module.equals("pip") || module.equals("http") || module.equals("ensurepip"))
                    return new Finding("python -m " + module + ": 装包或起服务");
                return null;
            }
            return verbs.contains(verb) ? new Finding(word + " " + verb + ": 改系统状态 / 装包") : null;
        }
    }

    /** find：封禁改变文件系统的动作 flag（-delete/-exec/-execdir/-ok/-okdir 及 fprint 族） */
    static final class FindValidator {
        private static final String[] BANNED = {"-delete", "-exec", "-execdir", "-ok", "-okdir",
                "-fprint", "-fprint0", "-fls", "-fprintf"};
        static boolean passes(String sub) { return passes(shellWords(sub)); }
        static boolean passes(List<String> args) {
            for (String arg : args) {
                String lower = arg.toLowerCase(Locale.ROOT);
                for (String flag : BANNED) if (lower.contains(flag)) return false;
            }
            return true;
        }
    }

    /** git 只读子命令白名单：status/log/diff/show/blame/ls-files/rev-parse/describe/shortlog/branch/remote -v/tag list/stash list/help；
     *  git 整词不在 DEFAULT_READONLY——push/reset/commit/clean/checkout 等一律非只读。
     *  diff 段再过 safeFlags；--output=/-o 与任何未知 flag → 非只读 */
    static final class GitDiffValidator {
        private static final Set<String> SAFE_SUB = new HashSet<String>(Arrays.asList(
                "status", "log", "diff", "show", "blame", "ls-files", "rev-parse", "describe",
                "shortlog", "branch", "remote", "tag", "help"));
        private static final Set<String> SAFE_DIFF_FLAGS = new HashSet<String>(Arrays.asList(
                "--stat", "--name-only", "--name-status", "-p", "--patch", "--shortstat",
                "--numstat", "--raw", "--cached", "--staged", "HEAD", "--summary", "--check",
                "--color", "--no-color", "-U0", "-U1", "-U3", "--word-diff", "--ignore-all-space",
                "-w", "--ignore-space-change", "-b", "--exit-code", "--quiet", "--merge-base",
                "--no-ext-diff", "--no-textconv",   // 反向开关：明确关掉外部 diff / 文本转换
                "--"));   // -- 之后是路径（git diff -- a.txt）：只是路径分隔符，以前被当成未知 flag 拦下来

        /** 定位子命令时跳过的全局选项：不带值，也不改程序查找路径 */
        private static final Set<String> GLOBAL_FLAGS = new HashSet<String>(Arrays.asList(
                "--no-pager", "-P", "--literal-pathspecs", "--no-optional-locks", "--no-replace-objects"));

        /**
         * W14：子命令在第几个 token。以前直接取第 2 个 token，`git -C sub status`、`git --no-pager diff`、
         * `git --literal-pathspecs diff -- a.txt` 都因为“-C 不是只读子命令”被判成写操作，白白弹确认。
         * 只跳过 `-C <dir>`（可紧贴写成 -Cdir）和 {@link #GLOBAL_FLAGS}。其余全局选项一律不跳：`-c` 能注入配置
         * （`git -c alias.status='!…' status` 会执行任意命令）、`--exec-path` 能改写程序查找路径、`-p` 会起分页器；
         * `--git-dir` / `--work-tree` 2026-12-10 起也不跳了——它们让 git 去读别的目录里的仓库配置，
         * 那份配置里的 core.fsmonitor / diff.external 会让只读子命令去跑程序（见 {@link #untrustedGlobal}）。
         */
        static int subcommandStart(List<String> tokens) {
            int i = 1;
            while (i < tokens.size()) {
                String t = tokens.get(i);
                if (t.equals("-C")) { i += 2; continue; }
                if (t.startsWith("-C")) { i++; continue; }
                if (GLOBAL_FLAGS.contains(t)) { i++; continue; }
                return i;
            }
            return i;
        }

        /** 值放在下一个词里的全局选项（也可以用 = 连接、或紧贴着写） */
        private static boolean globalWithValue(String t) {
            return t.equals("-C") || t.equals("-c") || t.equals("--git-dir") || t.equals("--work-tree")
                    || t.equals("--namespace") || t.equals("--super-prefix") || t.equals("--config-env")
                    || t.equals("--exec-path") || t.equals("--list-cmds");
        }

        /** 找真正要执行的子命令（给告警用）：全局选项都跳过，带值的连值一起跳。只读判定不用这一份（见 {@link #subcommandStart}） */
        static int verbStart(List<String> tokens) {
            int i = 1;
            while (i < tokens.size()) {
                String t = tokens.get(i);
                if (globalWithValue(t)) i += 2;
                else if (t.startsWith("-")) i++;
                else break;
            }
            return Math.min(i, tokens.size());
        }

        /** 子命令前面的全局选项里，会让 git 读别处的配置、或者去跑别的程序的。没有就返回 null。
         *
         * <p>仓库自己的配置能让 git 跑程序：core.fsmonitor（status / diff / commit 都会调）、diff.external 与
         * textconv / clean / smudge 过滤器、alias 的 ! 命令、core.pager。所以“用哪个仓库、带哪些配置”不能由命令行随手指定：
         * 本作 WriteTool 新建非 .git 目录里的文件是零确认的，模型可以先写一个带 core.fsmonitor 的假仓库，
         * 再 `git --git-dir=<假仓库> --work-tree=. status`——以前在后台子 Agent 里连告警都没有（2026-12-10 复核，待定 #19） */
        static String untrustedGlobal(List<String> tokens) {
            for (int i = 1; i < tokens.size(); i++) {
                String t = tokens.get(i);
                String name = optionName(t);
                if (name.equals("--git-dir"))
                    return "--git-dir：仓库（连同它的配置里的 fsmonitor / diff.external）来自别的目录";
                if (name.equals("--work-tree"))
                    return "--work-tree：工作区来自别的目录";
                if (t.startsWith("-c") || name.equals("--config-env"))
                    return "-c / --config-env：命令行注入配置（alias 的 ! 命令、core.fsmonitor、diff.external 能让 git 去跑别的程序）";
                if (name.equals("--exec-path"))
                    return "--exec-path：改写 git 自己的子程序查找路径";
                if (globalWithValue(t)) i++;
                else if (!t.startsWith("-")) return null;     // 到子命令了
            }
            return null;
        }

        static boolean passes(String sub) { return passes(shellWords(sub)); }

        static boolean passes(List<String> tokens) {
            if (tokens.isEmpty() || !commandName(tokens).equals("git")) return true;   // 非 git 命令不适用（git.exe、/usr/bin/git 也归这里）
            if (tokens.size() == 1) return true;                                        // 裸 git
            // git status --help / git log --help：不开 man 就开浏览器（Windows 版 Git Bash 默认开系统浏览器）。
            // 长选项可以只写前缀，--hel 也算
            for (String t : tokens) if (t.length() >= 4 && "--help".startsWith(t)) return false;
            int at = subcommandStart(tokens);
            if (at >= tokens.size()) return true;                                       // 只有全局选项
            String subCmd = tokens.get(at);
            if (!SAFE_SUB.contains(subCmd)) return false;                               // push/reset/commit... 非只读
            List<String> rest = tokens.subList(at + 1, tokens.size());
            if (subCmd.equals("help")) return listsHelp(rest);                          // 带主题的 git help <topic> 会开 man / 浏览器
            if (subCmd.equals("remote")) return listsRemotes(rest);
            if (subCmd.equals("branch") || subCmd.equals("tag")) return listsRefs(rest, subCmd.equals("branch"));
            if (subCmd.equals("stash")) return rest.size() == 1 && rest.get(0).equals("list");
            // diff 段 safeFlags 校验；log / show / diff / blame 另外不许起外部程序、不许写输出文件
            boolean isDiff = subCmd.equals("diff");
            for (String t : rest) {
                if (t.equals("diff")) { isDiff = true; continue; }
                if (DIFF_LIKE.contains(subCmd) && externalOrWriting(t)) return false;
                if (!isDiff) continue;
                if (t.startsWith("-") && !SAFE_DIFF_FLAGS.contains(t) && !t.matches("[0-9a-fA-F]{7,40}")
                        && !t.startsWith("--diff-filter=") && !t.startsWith("--src-prefix")
                        && !t.startsWith("--dst-prefix")) return false;
            }
            return true;
        }

        /** 会起外部程序、会写输出文件的 diff 族开关 */
        private static final String[] EXTERNAL_OR_WRITING = {"--ext-diff", "--textconv", "--output", "--show-signature"};
        /** 与上面几个同前缀、但是独立的开关：--text 是「二进制文件当文本」，不是 --textconv 的缩写 */
        private static final Set<String> SAFE_EXACT = new HashSet<String>(Arrays.asList(
                "--text", "--show-notes", "--show-pulls", "--show-linear-break",
                "--output-indicator-new", "--output-indicator-old", "--output-indicator-context"));

        /** git remote / git remote -v 只是查看。后面跟了别的任何词都不是：
         *  {@code git remote -v set-url origin <url>}（2026-12-09 审计实测：真会改写 .git/config）、-v add / remove / update，
         *  git remote show 还会去联网问远端。以前只看 -v 后面那一个词 */
        static boolean listsRemotes(List<String> rest) {
            for (String t : rest) if (!t.equals("-v") && !t.equals("--verbose")) return false;
            return true;
        }

        /** git help / git help -a / git help -c / git help -g 只是往终端里列东西。带上主题（git help git、git help commit）
         *  或者 -m / -w / -i 就去开 man / 浏览器——以前 git help <topic> 是只读命令，零确认拉起系统浏览器（2026-12-10 复核） */
        private static final Set<String> HELP_LISTING = new HashSet<String>(Arrays.asList(
                "-a", "--all", "-c", "--config", "-g", "--guides"));

        static boolean listsHelp(List<String> rest) {
            for (String t : rest) if (!HELP_LISTING.contains(t)) return false;
            return true;
        }

        /** branch 的只读开关：列出、过滤、排版。--column / --color / --abbrev 的值是可选的、只能用 = 连接：
         *  不带 = 时 git 不拿下一个词当值，那个词是分支名（实测 git branch --color always 建出了分支 always） */
        private static final Set<String> BRANCH_FLAGS = new HashSet<String>(Arrays.asList(
                "-a", "--all", "-r", "--remotes", "-l", "--list", "-v", "-vv", "--verbose", "-q", "--quiet",
                "--show-current", "--omit-empty", "-i", "--ignore-case", "--no-color", "--no-column",
                "--abbrev", "--no-abbrev", "--column", "--color"));
        /** 值放在下一个参数里的 branch 开关：提交号、排序键、格式。
         *  --contains / --merged 这几个本身就强制进入列出模式，下一个词算不算它们的值都只是列出 */
        private static final Set<String> BRANCH_VALUED = new HashSet<String>(Arrays.asList(
                "--format", "--sort", "--points-at", "--contains", "--no-contains", "--merged", "--no-merged"));
        /** tag 的只读开关。-n / -n&lt;num&gt;（--num）是列出时顺带显示注解；--column / --color 同 branch */
        private static final Set<String> TAG_FLAGS = new HashSet<String>(Arrays.asList(
                "-l", "--list", "--no-color", "--no-column", "--omit-empty", "-i", "--ignore-case", "--column", "--color"));
        private static final Set<String> TAG_VALUED = new HashSet<String>(Arrays.asList(
                "--points-at", "--contains", "--no-contains", "--merged", "--no-merged", "--sort", "--format"));

        /** branch / tag 只有「列出」才算只读，按明确的白名单判。以前是「非开关参数才算写」：
         *  git branch --set-upstream-to=… / --unset-upstream / --edit-description、git tag -v（验签会起 gpg）、
         *  -d / -D / -m / -f 全是开关，以前一路放行（审计实测 --set-upstream-to 真会写 .git/config）。
         *  非开关的词只在 --list 之后才是匹配模式（git branch --list 'feat/*'）；不带 --list 时是分支名——
         *  git branch foo 是新建（实测 git branch 'feat/nope' 不报错，建了个分支） */
        static boolean listsRefs(List<String> rest, boolean branch) {
            Set<String> flags = branch ? BRANCH_FLAGS : TAG_FLAGS;
            Set<String> valued = branch ? BRANCH_VALUED : TAG_VALUED;
            boolean listing = false, expectingValue = false, endOfOptions = false;
            for (String t : rest) {
                if (expectingValue) { expectingValue = false; continue; }     // 上一个开关的值：提交号、排序键、格式
                if (endOfOptions) { if (!listing) return false; continue; }   // -- 之后：--list 时是匹配模式，否则是分支名 / 标签名
                if (t.equals("--")) { endOfOptions = true; continue; }
                if (t.startsWith("-")) {
                    boolean attached = t.indexOf('=') >= 0;
                    String name = optionName(t);
                    if (valued.contains(name)) { if (!attached) expectingValue = true; continue; }
                    if (!branch && (t.matches("-n[0-9]*") || t.matches("--num(=[0-9]+)?"))) continue;
                    if (!flags.contains(name)) return false;
                    if (t.equals("-l") || t.equals("--list")) listing = true;
                    continue;
                }
                if (!listing) return false;
            }
            return true;
        }

        /** log / show / diff / blame：按 diff 机制走、可能带外部程序开关的几条 */
        private static final Set<String> DIFF_LIKE = new HashSet<String>(Arrays.asList("log", "show", "diff", "blame"));

        /** 让 git 去跑仓库配置里的程序（外部 diff、文本转换、验签的 gpg），或者把输出写进文件的开关。
         *  长选项可以缩写，所以按前缀比：--ext、--textc、--out 都算。--no-ext-diff 这类反向开关不受影响 */
        static boolean externalOrWriting(String token) {
            if (token.startsWith("--")) {
                String name = optionName(token);
                if (name.length() <= 2 || SAFE_EXACT.contains(name)) return false;   // "--" 是选项结束符，不是任何选项的缩写
                for (String bad : EXTERNAL_OR_WRITING) if (bad.startsWith(name)) return true;
                return false;
            }
            return token.startsWith("-o");     // -o file
        }
    }

    /**
     * W14：awk 专用验证器。awk 的程序能写文件、起进程，以前只要首词是 awk 就算只读——
     * `awk -f evil.awk file`（程序来自文件，内容根本没看过）、`awk 'BEGIN{system("…")}'` 都是零确认。
     * 拦这几类：程序来自文件（-f / --file、-E / --exec、-i / --include）；程序里执行命令或读管道（system、getline）；
     * 程序里的输出重定向和管道（print / printf 语句里的 {@code >}、{@code >>}、{@code |}，以及任何不在 print 语句里的单个 |）；
     * gawk 的 @include / @load；不在白名单里的选项（fail-closed）。
     * print / printf 语句之外的 {@code >} 是比较运算（`NR > 1`、`$3 > 100`）——awk 的重定向只能出现在 print 语句里——照常放行。
     */
    static final class AwkValidator {
        /** 程序来自文件的选项 */
        private static final Set<String> FILE_OPTIONS = new HashSet<String>(Arrays.asList(
                "-f", "--file", "-E", "--exec", "-i", "--include"));
        /** 带一个值的选项（值可紧贴、可用 = 连接、也可以是下一个参数） */
        private static final Set<String> VALUE_OPTIONS = new HashSet<String>(Arrays.asList(
                "-F", "--field-separator", "-v", "--assign"));
        /** 不带值的选项 */
        private static final Set<String> FLAG_OPTIONS = new HashSet<String>(Arrays.asList(
                "-b", "--characters-as-bytes", "-n", "--non-decimal-data", "-N", "--use-lc-numeric",
                "-r", "--re-interval", "-s", "--no-optimize", "-S", "--sandbox", "--posix", "--traditional",
                "-O", "--optimize", "--"));
        private static final java.util.regex.Pattern EXECUTION = java.util.regex.Pattern.compile("\\b(?:system|getline)\\b");

        /** 这条 awk 命令不能当只读命令的原因；可以就返回 null（非 awk 命令也返回 null）。
         *  args 是去掉引号的参数；gawk / nawk / mawk / awk.exe / 带路径的 /usr/bin/awk 也归这里管（首词归一见 commandName） */
        static String failure(String sub) { return failure(shellWords(sub)); }

        static String failure(List<String> args) {
            if (args.isEmpty() || !commandName(args).equals("awk")) return null;
            StringBuilder program = new StringBuilder();
            boolean programSeen = false, endOfOptions = false;
            for (int i = 1; i < args.size(); i++) {
                String arg = args.get(i);
                // gawk 用 GNU getopt：程序后面长得像选项的参数照样按选项解析。所以不管出现在程序前还是程序后，
                // 只要像选项就按选项对待（-- 之后的才算数据文件名）
                if (endOfOptions || arg.isEmpty() || arg.charAt(0) != '-') {
                    if (!programSeen) { program.append(arg).append('\n'); programSeen = true; }   // 第一个操作数是程序，其余是数据文件
                    continue;
                }
                if (arg.startsWith("--")) {
                    // 长选项可以用 = 连接（--field-separator=:），也可以放在下一个参数里（--field-separator :）
                    String name = optionName(arg);
                    if (FILE_OPTIONS.contains(name)) return "awk 程序来自文件（" + name + "）：程序内容没经过检查，不能当只读命令";
                    if (VALUE_OPTIONS.contains(name)) { if (name.length() == arg.length()) i++; continue; }
                    if (!FLAG_OPTIONS.contains(name)) return "awk 带了不在只读白名单里的选项: " + name;
                    if (name.equals("--")) endOfOptions = true;
                    continue;
                }
                if (arg.equals("-")) return "awk 带了不在只读白名单里的选项: -";
                // 短选项一个字母一个字母地拆：-bf 是 -b 加 -f。以前只看前两个字符，-bf evil.awk 被当成 -b 放行，
                // 程序其实来自文件（2026-12-09 审计实测）。带值的短选项（-F、-v）后面紧贴的是它的值，或是下一个参数
                for (int k = 1; k < arg.length(); k++) {
                    String name = "-" + arg.charAt(k);
                    if (FILE_OPTIONS.contains(name)) return "awk 程序来自文件（" + name + "）：程序内容没经过检查，不能当只读命令";
                    if (VALUE_OPTIONS.contains(name)) { if (k == arg.length() - 1) i++; break; }
                    if (!FLAG_OPTIONS.contains(name)) return "awk 带了不在只读白名单里的选项: " + name;
                }
            }
            return failureInProgram(program.toString());
        }

        /** 程序正文里的问题。先去掉注释和字符串字面量（字符串里的 > 不算，注释里的 system 也不算），再按语句看。
         *  往文件里写、接管道只可能出现在 print / printf 语句里，所以只盯它：从 print / printf 起到 ; 或 } 为止，
         *  里面出现 > 或 | 就拦。
         *  换行不结束 print 语句：`print "a" ||` 换行 `"b" > "out"` 在 awk 里是同一条语句。
         *  print 语句之外的 > 是比较运算（`NR > 1`、`$3 > 100`），|| 是逻辑或，照常放行。
         *
         *  <p>带斜杠的程序只认一种：整段只由正则字面量、!、()、&&、|| 组成（见 {@link #isRegexOnly}）。
         *  其余一律不认——正则字面量里的 # 和引号会让上面的注释 / 字符串状态机读错位：
         *  {@code awk '/#/ || system("calc")' f} 里 # 后面全被当成注释，{@code /a"b/ && system("calc") || /"x/} 里
         *  引号配错了对，system 都没被看到（2026-12-09 审计实测，零确认执行）。斜杠到底是正则还是除法，静态分不清就不猜。 */
        private static String failureInProgram(String program) {
            if (program.indexOf('/') >= 0)
                return isRegexOnly(program) ? null
                        : "awk 程序里有斜杠：分不清是正则字面量还是除法，正则里的 # 和引号会骗过静态检查";
            StringBuilder code = new StringBuilder();
            boolean inString = false, escapedInCode = false;
            for (int i = 0; i < program.length(); i++) {
                char c = program.charAt(i);
                if (inString) {
                    if (c == '\\' && i + 1 < program.length()) i++;
                    else if (c == '"') inString = false;
                    continue;
                }
                if (c == '"') { inString = true; code.append(' '); continue; }
                if (c == '#') { while (i + 1 < program.length() && program.charAt(i + 1) != '\n') i++; continue; }
                if (c == '\\' && i + 1 < program.length()) { escapedInCode = true; i++; continue; }
                code.append(c);
            }
            if (inString) return "awk 程序里的引号没有配对";
            // 代码里（字符串、注释之外）的反斜杠：awk 源码里它只能是续行或者非法转义，不在只读范围
            if (escapedInCode) return "awk 程序代码里有反斜杠：分不清是续行还是别的，不在只读范围";
            String text = code.toString();
            if (EXECUTION.matcher(text).find()) return "awk 程序里执行命令或读管道（system / getline）";
            // gawk 的 @ 只用于 @include / @load 和间接调用函数（@f(…) 能绕着弯调 system）
            if (text.indexOf('@') >= 0) return "awk 程序里用了 @：引用别的程序文件或间接调用函数";
            boolean inPrint = false;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (!inPrint && c == 'p' && !identifierChar(charAt(text, i - 1))) {
                    if (text.startsWith("printf", i) && !identifierChar(charAt(text, i + 6))) { inPrint = true; i += 5; continue; }
                    if (text.startsWith("print", i) && !identifierChar(charAt(text, i + 5))) { inPrint = true; i += 4; continue; }
                }
                if (c == ';' || c == '}') { inPrint = false; continue; }
                if (c == '>') { if (inPrint) return "awk 程序往文件里写（print / printf 的 > 重定向）"; continue; }
                if (c == '|') { if (charAt(text, i + 1) == '|') { i++; continue; } return "awk 程序用了管道（|）"; }
            }
            return null;
        }

        /** 整段程序只由正则字面量、!、()、&&、|| 组成（awk '/a/'、awk '/a/ && !/b/'）时它只能是在做匹配。
         *  里面没有名字、数字、字符串、注释，斜杠不可能是除号（除号两边得有操作数）；每个正则到下一个斜杠为止，
         *  和 awk 自己的读法一致，所以 / 和 / 之间的 # 和引号骗不了谁。正则里不认转义（\/）、不认换行；
         *  操作数后面的斜杠是除号，不算正则。 */
        private static boolean isRegexOnly(String program) {
            boolean expectOperand = true;   // 该来操作数了：开头、!、(、&&、|| 之后
            int i = 0, n = program.length();
            while (i < n) {
                char c = program.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') { i++; continue; }
                if (c == '/') {
                    if (!expectOperand) return false;
                    int end = program.indexOf('/', i + 1);
                    if (end < 0) return false;
                    for (int k = i + 1; k < end; k++)
                        if (program.charAt(k) == '\\' || program.charAt(k) == '\n' || program.charAt(k) == '\r') return false;
                    i = end + 1; expectOperand = false; continue;
                }
                if (c == '!') { if (!expectOperand) return false; i++; continue; }
                if (c == '(') { if (!expectOperand) return false; i++; continue; }
                if (c == ')') { if (expectOperand) return false; i++; continue; }
                if ((c == '&' || c == '|') && i + 1 < n && program.charAt(i + 1) == c) {
                    if (expectOperand) return false;
                    i += 2; expectOperand = true; continue;
                }
                return false;   // 名字、数字、引号、注释符、其它任何符号
            }
            return !expectOperand;
        }

        private static char charAt(String text, int index) { return index >= 0 && index < text.length() ? text.charAt(index) : ' '; }

        private static boolean identifierChar(char c) {
            return c == '_' || Character.isLetterOrDigit(c);
        }

        /** 按shell 的规则把一条子命令拆成参数：引号去掉、引号外的反斜杠转义去掉；参数里的空格保留 */
        static List<String> splitArgs(String sub) { return ShellWords.split(sub); }
    }

    /**
     * sed（2026-12-10 复核，待定 #20 按复核建议定向拦）：sed 不在只读白名单里，交互路径每次都要确认，这一条补的是「带告警」——
     * 后台子 Agent 只拦带告警的，{@code sed -n 'w .bashrc' f}、{@code sed 'e cmd' f} 以前在那里直接执行。
     * 只认脚本里的 e（GNU 扩展：把模式空间当 shell 命令执行）、r / R（读文件）、w / W（写文件），以及 s 命令的 e / w 标志；
     * 常规的 {@code sed -n '1,5p'}、{@code sed -i 's/a/b/g'} 不带告警。程序来自文件（-f / --file）看不到内容，也带告警。
     *
     * <p>按 sed 的语法把脚本拆成一条条命令来看：跳过地址（/正则/、\\c正则c、连同它们后面的 I / M 标志、行号、$、first,second）、!、注释，
     * s / y 命令跳过它的三段分隔内容（正则段认方括号）、a / i / c 命令跳过它的文本、b / t 的标签跳到分号。
     * 认不出的写法（跨行的 s 命令、没闭合的正则、不是 sed 命令的字母）不猜着往下跳，直接带告警：跳过去的那段里可能正藏着 e / w。
     * 终审补的（2026-12-10）：e / r / R / w / W 后面不用空格（'ecalc'、'w.bashrc'）；长选项认 GNU 的缩写（--ex、--fi）；
     * 终审后自查又补的：地址后面的 I / M 标志、正则段里的方括号、认不出就带告警（规则都是开发机 Git Bash 的 sed 4.9 实测）。
     */
    static final class SedValidator {
        static final String FROM_FILE = "sed 程序来自文件（-f）：内容没经过检查，不能放行";
        static final String EXECUTE = "sed 脚本里的 e 命令（或 s 命令的 e 标志）会执行 shell 命令";
        static final String READ_FILE = "sed 脚本里的 r / R 命令会读文件";
        static final String WRITE_FILE = "sed 脚本里的 w / W 命令（或 s 命令的 w 标志）会写文件";
        static final String UNREADABLE = "sed 脚本里有认不出的写法（跨行、没闭合，或者不是 sed 的命令），看不出后面还有没有 e / w";

        static String failure(String sub) { return failure(shellWords(sub)); }

        /** 这条 sed 命令的问题；没有就返回 null（非 sed 命令也返回 null）。args 是去掉引号的参数。
         *  程序名去路径认：/usr/bin/sed、./sed.exe 和 sed 是同一个程序（2026-12-10 终审） */
        static String failure(List<String> args) {
            if (args.isEmpty() || !commandName(args).equals("sed")) return null;
            boolean scriptSeen = false;
            for (int i = 1; i < args.size(); i++) {
                String t = args.get(i);
                if (t.equals("--")) {
                    if (!scriptSeen && i + 1 < args.size()) { scriptSeen = true; String why = scriptFlagged(args.get(++i)); if (why != null) return why; }
                    continue;
                }
                if (t.length() > 1 && t.charAt(0) == '-') {
                    if (t.startsWith("--")) {
                        String name = optionName(t);                    // --expression=… → --expression
                        // GNU 的长选项可以只写到不引起歧义为止：--ex '…'、--e=…、--fi=… 都认（开发机 Git Bash 的 sed 4.9 实测）。
                        // 以前只比全名，缩写形式的长选项被当成「不带脚本」跳过去
                        if (abbreviated(name, "--file")) return FROM_FILE;
                        if (abbreviated(name, "--expression")) {
                            // 值用 = 连接，或者在下一个词
                            String why = scriptFlagged(name.length() == t.length()
                                    ? (i + 1 < args.size() ? args.get(++i) : null) : t.substring(name.length() + 1));
                            if (why != null) return why;
                            scriptSeen = true;
                        } else if (abbreviated(name, "--line-length") && name.length() == t.length() && i + 1 < args.size()) i++;   // 值在下一个词
                        // 别的长选项（-i / --in-place、-n、-E …）不带脚本
                        continue;
                    }
                    // 短选项串：-ne '…' 是 -n 加 -e；代码也可以紧贴着（-e'p'）
                    for (int k = 1; k < t.length(); k++) {
                        char c = t.charAt(k);
                        if (c == 'e') {
                            String why = scriptFlagged(k == t.length() - 1 ? (i + 1 < args.size() ? args.get(++i) : null) : t.substring(k + 1));
                            if (why != null) return why;
                            scriptSeen = true;
                            break;
                        }
                        if (c == 'f') return FROM_FILE;
                        // -i.bak：后面是备份后缀（-if 这种 -i 加 -f 的写法照常往下认）
                        if (c == 'i' && (k == t.length() - 1 || !Character.isLetter(t.charAt(k + 1)))) break;
                        // -l 行长：值紧贴着（-l72），或者在下一个词（-l 72）——那个词不是脚本
                        if (c == 'l') { if (k == t.length() - 1 && i + 1 < args.size()) i++; break; }
                    }
                    continue;
                }
                // 没给 -e / --expression / -f / --file 时，第一个非选项参数才是脚本；给了之后非选项参数都是数据文件，不当脚本看。
                // 以前一律多看一遍：文件名以 e / r / w 开头（errors.log、readme.txt、words.txt）就被当成命令了（2026-12-10 终审）
                if (!scriptSeen) { scriptSeen = true; String why = scriptFlagged(t); if (why != null) return why; }
            }
            return null;
        }

        static String scriptFlagged(String script) {
            if (script == null) return null;
            int i = 0, n = script.length();
            while (i < n) {
                char c = script.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == ';' || c == '{' || c == '}') { i++; continue; }
                if (c == '\\' && i + 1 < n && script.charAt(i + 1) == 'n') { i += 2; continue; }   // 脚本里的 \n 也是换行（分隔命令）
                if (c == '#') { i = endOfLine(script, i); continue; }
                i = afterAddress(script, i);
                while (i < n && (script.charAt(i) == ' ' || script.charAt(i) == '\t')) i++;
                if (i < n && script.charAt(i) == '!') { i++; while (i < n && (script.charAt(i) == ' ' || script.charAt(i) == '\t')) i++; }
                if (i >= n) break;
                char command = script.charAt(i);
                if (command == '{' || command == '}') { i++; continue; }     // 带地址的块：1,3{ r file }
                // GNU sed 里这几个命令的名字后面不用空格：'ecalc' 就是 e 执行 calc，'w.bashrc' 就是往 .bashrc 里写。
                // 以前要求后面紧跟空白才算，sed -n 'ecalc' f、sed -n 'w.bashrc' f 零告警（2026-12-10 终审）
                if (command == 'e') return EXECUTE;
                if (command == 'r' || command == 'R' || command == 'w' || command == 'W')
                    return command == 'r' || command == 'R' ? READ_FILE : WRITE_FILE;
                if (command == 's' || command == 'y') {
                    int flagsAt = afterThreeDelimiters(script, i);
                    // 跨行、没闭合：读不下去了。以前接着从下一行看，跨行的 s 命令的 e 标志就落在看不到的地方
                    if (flagsAt < 0) return UNREADABLE;
                    if (command == 's') {
                        int end = flagsAt;
                        while (end < n && " \t\n\r;}".indexOf(script.charAt(end)) < 0) end++;
                        String flags = script.substring(flagsAt, end);
                        if (flags.indexOf('e') >= 0) return EXECUTE;
                        if (flags.indexOf('w') >= 0 || flags.indexOf('W') >= 0) return WRITE_FILE;
                    }
                    i = endOfCommand(script, flagsAt);
                    continue;
                }
                // a / i / c 的文本：单行写法到行尾；a\ 换行 的写法里文本在下一行起、行尾一个反斜杠接着下一行——
                // endOfLine 把「反斜杠 + 换行」当续行一路跳到不带反斜杠的行尾，正好是这条规则（sed 4.9 实测，见 SedValidatorTest）
                if (command == 'a' || command == 'i' || command == 'c') { i = endOfLine(script, i); continue; }
                // 剩下的都是不带外部效果的命令。不是其中任何一个 = 认不出的写法，多半是前面读错了位（正则、文本没按 sed 的规则跳）。
                // 不猜着往下跳：跳过去的那一段里可能正藏着 e / w
                if (KNOWN_COMMANDS.indexOf(command) < 0) return UNREADABLE;
                i = endOfCommand(script, i);
            }
            return null;
        }

        /** 不执行命令、不读写文件的命令（b / t 的标签、q 的退出码、l 的行长、v 的版本号都到命令尾为止） */
        private static final String KNOWN_COMMANDS = "dDgGhHlLnNPpQqbtT:=xFLzv";

        /** 跳过地址（最多两个，逗号分开）之后的下标；当前位置不是地址就原样返回 */
        private static int afterAddress(String s, int i) {
            for (int which = 0; which < 2; which++) {
                int at = skipBlanks(s, i);
                int next = afterOneAddress(s, at);
                if (next == at) return i;
                i = next;
                int comma = skipBlanks(s, i);
                if (comma < s.length() && s.charAt(comma) == ',') { i = comma + 1; continue; }
                break;
            }
            return i;
        }

        private static int afterOneAddress(String s, int i) {
            int n = s.length();
            if (i >= n) return i;
            char c = s.charAt(i);
            if (c == '/') return afterRegex(s, i + 1, '/');
            if (c == '\\') {
                char delimiter = i + 1 < n ? s.charAt(i + 1) : ' ';
                return " \t\n\r".indexOf(delimiter) >= 0 ? i : afterRegex(s, i + 2, delimiter);
            }
            if (c == '$') return i + 1;
            if (Character.isDigit(c) || c == '+' || c == '~') {            // 行号；第二个地址还可以是 +N、~N
                while (i < n && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '+' || s.charAt(i) == '~')) i++;
            }
            return i;
        }

        /** 正则地址闭合的地方往后的下标。闭合后可以跟 GNU 的匹配标志，可以连写：/HI/I e cmd、/HI/MIe cmd、\%HI%I e cmd。
         *  以前不认，/HI/I 被当成一条叫 I 的命令、后面的 e 跟着跳过去，零告警（2026-12-10 终审）。
         *  标志只有大写的 I（不分大小写）和 M（多行）：小写 i 是插入命令，/x/i 后面是文本；小写 m sed 直接报错（sed 4.9 实测） */
        private static int afterRegex(String s, int from, char delimiter) {
            int end = afterPart(s, from, delimiter, true);
            if (end == from - 1) return end;                 // 没闭合
            while (end < s.length() && (s.charAt(end) == 'I' || s.charAt(end) == 'M')) end++;
            return end;
        }

        /** GNU 长选项的缩写：--ex 是 --expression，--fi 是 --file（写到了不引起歧义为止） */
        private static boolean abbreviated(String name, String full) {
            return name.length() >= 3 && full.startsWith(name);
        }

        /** 从 from 起找这一段的结束分隔符，返回它后面一位；到行尾还没找到就回到 from - 1（等于没有这一段）。
         *  regex = 正则段（地址、s 的第一段、y 的第一段）：方括号里的分隔符不算结束。开发机 Git Bash 的 sed 4.9 实测：
         *  /a[/]b/、s,x[/]y,z,、y,z[/]z,abc, 都是一条完整命令；方括号里的规则同 sed——紧跟在 [ 或 [^ 后面的 ] 是普通字符，
         *  [: … :]、[. … .]、[= … =] 是字符类，中间那个 ] 不闭合；反斜杠在方括号里不转义。
         *  替换段（s 的第二段、y 的第二段）不是正则，方括号不认（s,a[,]b, 在 sed 里是报错的）。
         *  以前两边都不认方括号，正则读到方括号里的分隔符就断了，后面的 e / w 跟着被当成别的东西跳过去（2026-12-10 终审后自查） */
        private static int afterPart(String s, int from, char delimiter, boolean regex) {
            boolean bracket = false, inClass = false;
            for (int j = from; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c == '\n') return from - 1;
                if (bracket) {
                    if (c == '[' && j + 1 < s.length() && ":.=".indexOf(s.charAt(j + 1)) >= 0) { inClass = true; j++; }
                    else if (c == ']') { if (inClass) inClass = false; else bracket = false; }
                    continue;
                }
                if (c == '\\' && j + 1 < s.length()) { j++; continue; }
                if (c == delimiter) return j + 1;
                if (regex && c == '[') {
                    bracket = true;
                    if (j + 1 < s.length() && s.charAt(j + 1) == ']') j++;                                     // []…]：紧跟的 ] 是普通字符
                    else if (j + 2 < s.length() && s.charAt(j + 1) == '^' && s.charAt(j + 2) == ']') j += 2;   // [^]…]
                }
            }
            return from - 1;
        }

        /** s / y 命令第三个分隔符后面一位（标志段开始的地方）；跨行或者没闭合返回 -1。s\|…|…| 这种写法分隔符前面带反斜杠 */
        private static int afterThreeDelimiters(String s, int i) {
            int at = i + 1;
            if (at >= s.length()) return -1;
            if (s.charAt(at) == '\\') { if (at + 1 >= s.length()) return -1; at++; }
            char delimiter = s.charAt(at);
            int second = afterPart(s, at + 1, delimiter, true);       // 正则 / 源串
            if (second == at) return -1;
            int third = afterPart(s, second, delimiter, false);       // 替换 / 目标串
            return third == second - 1 ? -1 : third;
        }

        private static int skipBlanks(String s, int i) {
            while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
            return i;
        }

        /** 到行尾（含换行）；转义的换行是续行，不算 */
        private static int endOfLine(String s, int i) {
            for (; i < s.length(); i++) {
                if (s.charAt(i) == '\\' && i + 1 < s.length()) { i++; continue; }
                if (s.charAt(i) == '\n') return i + 1;
            }
            return s.length();
        }

        /** 到下一条命令：分号、换行，或者脚本里写的 \n */
        private static int endOfCommand(String s, int i) {
            for (; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == ';' || c == '\n') return i;
                if (c == '\\' && i + 1 < s.length()) {
                    if (s.charAt(i + 1) == 'n') return i + 2;
                    i++;
                }
            }
            return s.length();
        }
    }

    /** 通用规则：任何未知 flag（--xxx/-x）与输出文件类参数 → 非只读（fail-closed） */
    static final class GenericValidator {
        static boolean passes(String sub) { return passes(shellWords(sub)); }
        static boolean passes(List<String> tokens) {
            for (String t : tokens) {
                if (t.startsWith("--output") || t.startsWith("-o") || t.equals("-O")
                        || t.startsWith("--result") || t.startsWith("--out"))
                    return false;
            }
            return true;
        }
    }

    /** 个别命令自己的输出文件 / 起外部程序的选项。以前只认 {@code -o} 和 {@code --output} 整词，
     *  短选项的值紧贴着写（sort -oout.txt）、和别的短选项串在一起（sort -no out.txt）就漏过去。 */
    static final class OutputOptionValidator {
        static boolean passes(String word, List<String> args) {
            if (word.equals("sort")) {
                // -o FILE / -oFILE / -ro FILE：结果写进 FILE；--compress-program=PROG：排序时真的会起 PROG
                for (int i = 1; i < args.size(); i++) {
                    String t = args.get(i);
                    if (t.startsWith("--")) {
                        String name = optionName(t);
                        if (name.length() > 2 && ("--output".startsWith(name) || "--compress-program".startsWith(name)))
                            return false;   // 含缩写：sort --o=x
                    } else if (t.length() > 1 && t.charAt(0) == '-' && t.indexOf('o', 1) >= 0) {
                        return false;
                    }
                }
            } else if (word.equals("file")) {
                // -C / --compile：把 magic 规则编译成 .mgc 写回磁盘。短选项串里 C 排在带值的 m / P 前面才算
                for (int i = 1; i < args.size(); i++) {
                    String t = args.get(i);
                    if (t.startsWith("--")) {
                        String name = optionName(t);
                        if (name.length() > 2 && "--compile".startsWith(name)) return false;
                    } else if (t.length() > 1 && t.charAt(0) == '-') {
                        for (int k = 1; k < t.length(); k++) {
                            char c = t.charAt(k);
                            if (c == 'C') return false;
                            if (c == 'm' || c == 'P') break;   // 这两个带值，后面是它们的值
                        }
                    }
                }
            } else if (word.equals("uniq")) {
                // uniq [选项] [输入 [输出]]：第二个操作数是输出文件，uniq in out 会把结果写进 out。
                // 以前是只读命令、零确认（2026-12-10 复核）
                int operands = 0;
                boolean endOfOptions = false;
                for (int i = 1; i < args.size(); i++) {
                    String t = args.get(i);
                    if (endOfOptions || t.equals("-") || t.isEmpty() || t.charAt(0) != '-') { operands++; continue; }
                    if (t.equals("--")) { endOfOptions = true; continue; }
                    String name = optionName(t);
                    if (t.startsWith("--")) {
                        if (UNIQ_VALUED.contains(name)) { if (name.length() == t.length()) i++; continue; }   // 值在下一个词
                        if (!UNIQ_FLAGS.contains(name)) return false;
                        continue;
                    }
                    // 短选项串：-ci 是 -c 加 -i；-f2 是带值的 -f，-f 2 的值在下一个词；-D 后面紧贴的是可选的分组方式
                    for (int k = 1; k < t.length(); k++) {
                        char c = t.charAt(k);
                        if (c == 'f' || c == 's' || c == 'w') { if (k == t.length() - 1) i++; break; }
                        if (c == 'D') break;
                        if ("cdiuz".indexOf(c) < 0) return false;
                    }
                }
                if (operands > 1) return false;
            }
            return true;
        }

        private static final Set<String> UNIQ_VALUED = new HashSet<String>(Arrays.asList(
                "--skip-fields", "--skip-chars", "--check-chars"));
        private static final Set<String> UNIQ_FLAGS = new HashSet<String>(Arrays.asList(
                "--count", "--repeated", "--unique", "--ignore-case", "--zero-terminated", "--all-repeated", "--group"));

        /** rg 里会让它去 PATH 里起别的程序的选项；没有就返回 null。
         *  --pre COMMAND：每个要搜的文件先交给 COMMAND 处理，等于执行任意程序；--hostname-bin 同理；
         *  --search-zip / -z：搜压缩包时去起 gzip / xz 之类的解压程序。以前 rg 没有验证器，rg --pre calc x 是只读命令、
         *  零确认（2026-12-10 复核）。ripgrep 的长选项不接受缩写，按全名比 */
        static String rgSpawnsProgram(List<String> args) {
            String zip = "--search-zip / -z：搜压缩包时去 PATH 里起 gzip / xz 之类的解压程序";
            for (int i = 1; i < args.size(); i++) {
                String t = args.get(i);
                if (t.equals("--")) break;
                String name = optionName(t);
                if (name.equals("--pre")) return "--pre：每个要搜的文件先交给指定的程序处理，等于执行任意程序";
                if (name.equals("--hostname-bin")) return "--hostname-bin：去 PATH 里起取主机名的程序";
                if (name.equals("--search-zip")) return zip;
                if (t.length() > 1 && t.charAt(0) == '-' && t.charAt(1) != '-') {
                    // 短选项串里出现 z（-nz 是 -n 加 -z）；先碰到带值的字母就停，后面是它的值（-ez、-tz、-gz）
                    for (int k = 1; k < t.length(); k++) {
                        char c = t.charAt(k);
                        if (c == 'z') return zip;
                        if ("efrtgmABCjMT".indexOf(c) >= 0) break;
                    }
                }
            }
            return null;
        }
    }

    /** 长选项的名字（--output=x → --output；没有 = 就是它自己）。长选项在 git / GNU 工具里都能缩写，
     *  所以判断某个选项是不是危险选项要看前缀：{@code "--output".startsWith(name)} */
    static String optionName(String token) {
        int equals = token.indexOf('=');
        return equals >= 0 ? token.substring(0, equals) : token;
    }
}
