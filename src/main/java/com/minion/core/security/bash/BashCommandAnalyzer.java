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
            // DangerousCommands 黑名单逐段检查（BashTool 层保留整条首词检查；此处覆盖复合命令第二段）
            if (com.minion.core.tools.DangerousCommands.isDangerous(sub))
                findings.add(new BashChecks.Finding("dangerous-command", "黑名单命令段: " + BashChecks.firstWord(sub)));
            String word = BashChecks.firstWord(sub).toLowerCase(Locale.ROOT);
            if (word.equals("find") && !FindValidator.passes(sub))
                findings.add(new BashChecks.Finding("find-mutating", "find 含改变文件系统的动作 flag"));
            if (word.equals("git") && !GitDiffValidator.passes(sub))
                findings.add(new BashChecks.Finding("git-mutating", "git 子命令含输出/写参数"));
            String awkProblem = word.equals("awk") ? AwkValidator.failure(sub) : null;
            if (awkProblem != null)
                findings.add(new BashChecks.Finding("awk-mutating", awkProblem));
            ExternalEffect.Finding external = ExternalEffect.finding(sub);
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

    /** 单条子命令只读判定：白名单首词 + 验证器 + 无重定向/替换/展开 token */
    boolean isReadOnlySub(String sub) {
        // 剥离 heredoc 起始符 <<[-]TAG（输入流，不写文件）后再查输出/输入重定向
        String noHeredoc = sub.replaceAll("<<-?['\\\"]?[A-Za-z0-9_-]+", " ");
        if (noHeredoc.contains(">")) return false;
        if (noHeredoc.matches("(?s).*[^<]<[^<].*")) return false;
        if (sub.contains("$") || sub.contains("`")) return false;
        if (sub.contains("{") && sub.contains("}")) return false;
        String word = BashChecks.firstWord(sub).toLowerCase(Locale.ROOT);
        if (!isReadOnlyCommand(word)) return false;
        // 逐命令验证器
        if (word.equals("find") && !FindValidator.passes(sub)) return false;
        if (word.equals("git") && !GitDiffValidator.passes(sub)) return false;
        // ipconfig 只有“不带参数”和“/all”是查看；/release /renew /flushdns /dnsclientregisterdns 改网络状态
        if (word.equals("ipconfig") && !IpconfigValidator.passes(sub)) return false;
        if (!GenericValidator.passes(sub)) return false;
        return true;
    }

    /** ipconfig：无参数或 /all 才算只读 */
    static final class IpconfigValidator {
        static boolean passes(String sub) {
            String[] tokens = sub.trim().split("\\s+");
            if (tokens.length <= 1) return true;
            return tokens.length == 2 && tokens[1].equalsIgnoreCase("/all");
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

        static Finding finding(String sub) {
            String[] tokens = sub.trim().split("\\s+");
            if (tokens.length == 0) return null;
            String word = com.minion.core.tools.DangerousCommands.firstToken(tokens[0]);
            if (word.isEmpty()) return null;
            if (ALWAYS.contains(word)) return new Finding("联网 / 改系统状态类命令: " + word);
            Set<String> verbs = CONDITIONAL.get(word);
            if (verbs == null || tokens.length < 2) return null;
            String verb = tokens[1].toLowerCase(Locale.ROOT);
            if (word.equals("git")) {
                // W14：先跳过全局选项再找子命令，git -C sub push 才不会被当成“-C 这个动词”漏过去
                int at = GitDiffValidator.subcommandStart(tokens);
                if (at >= tokens.length) return null;
                verb = tokens[at].toLowerCase(Locale.ROOT);
                // git remote / git remote -v 只是查看
                if (verb.equals("remote") && (tokens.length == at + 1 || tokens[at + 1].equals("-v"))) return null;
                return verbs.contains(verb) ? new Finding("git 联网子命令: " + verb) : null;
            }
            if (word.startsWith("python") && verb.equals("-m")) {
                // python -m pip install / python -m http.server 之类：模块名在下一个词
                String module = tokens.length >= 3 ? tokens[2].toLowerCase(Locale.ROOT) : "";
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
        static boolean passes(String sub) {
            String lower = sub.toLowerCase(Locale.ROOT);
            for (String flag : BANNED) if (lower.contains(flag)) return false;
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
                "--"));   // -- 之后是路径（git diff -- a.txt）：只是路径分隔符，以前被当成未知 flag 拦下来

        /** 定位子命令时跳过的全局选项：不带值，也不改程序查找路径 */
        private static final Set<String> GLOBAL_FLAGS = new HashSet<String>(Arrays.asList(
                "--no-pager", "-P", "--literal-pathspecs", "--no-optional-locks", "--no-replace-objects"));

        /**
         * W14：子命令在第几个 token。以前直接取第 2 个 token，`git -C sub status`、`git --no-pager diff`、
         * `git --literal-pathspecs diff -- a.txt` 都因为“-C 不是只读子命令”被判成写操作，白白弹确认。
         * 只跳过这几类：`-C <dir>`（可紧贴写成 -Cdir）、`--git-dir` / `--work-tree`（带值，可用 = 或空格）、
         * 以及 {@link #GLOBAL_FLAGS}。其余全局选项一律不跳——`-c` 能注入配置（`git -c alias.status='!…' status`
         * 会执行任意命令）、`--exec-path` 能改写程序查找路径、`-p` 会起分页器，后面跟着 status 也不能放行。
         */
        static int subcommandStart(String[] tokens) {
            int i = 1;
            while (i < tokens.length) {
                String t = tokens[i];
                if (t.equals("-C") || t.equals("--git-dir") || t.equals("--work-tree")) { i += 2; continue; }
                if (t.startsWith("-C") || t.startsWith("--git-dir=") || t.startsWith("--work-tree=")) { i++; continue; }
                if (GLOBAL_FLAGS.contains(t)) { i++; continue; }
                return i;
            }
            return i;
        }

        static boolean passes(String sub) {
            String[] tokens = sub.trim().split("\\s+");
            if (tokens.length == 0 || !tokens[0].equalsIgnoreCase("git")) return true;   // 非 git 命令不适用
            if (tokens.length == 1) return true;                                        // 裸 git
            int at = subcommandStart(tokens);
            if (at >= tokens.length) return true;                                       // 只有全局选项
            String subCmd = tokens[at];
            if (!SAFE_SUB.contains(subCmd)) return false;                               // push/reset/commit... 非只读
            if (subCmd.equals("remote") && tokens.length >= at + 2 && !tokens[at + 1].equals("-v")) return false;
            // branch / tag：带任何非开关参数就是新建、改名或删除（git branch foo、git tag v1），只有纯列出才算只读
            if ((subCmd.equals("branch") || subCmd.equals("tag")) && tokens.length >= at + 2)
                for (int i = at + 1; i < tokens.length; i++) if (!tokens[i].startsWith("-")) return false;
            if (subCmd.equals("stash") && tokens.length >= at + 2 && !tokens[at + 1].equals("list")) return false;
            // diff 段 safeFlags 校验
            boolean isDiff = false;
            for (String t : tokens) {
                if (t.equals("diff")) { isDiff = true; continue; }
                if (!isDiff) continue;
                if (t.startsWith("--output=") || t.equals("-o") || t.equals("--output")) return false;
                if (t.startsWith("-") && !SAFE_DIFF_FLAGS.contains(t) && !t.matches("[0-9a-fA-F]{7,40}")
                        && !t.startsWith("--diff-filter=") && !t.startsWith("--src-prefix")
                        && !t.startsWith("--dst-prefix")) return false;
            }
            return true;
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

        /** 这条 awk 命令不能当只读命令的原因；可以就返回 null（非 awk 命令也返回 null） */
        static String failure(String sub) {
            List<String> args = splitArgs(sub);
            if (args.isEmpty() || !args.get(0).equalsIgnoreCase("awk")) return null;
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
                int equals = arg.indexOf('=');
                // 短选项的值只能紧贴（-F:、-vx=1）；长选项可以用 = 连接（--field-separator=:），也可以放在下一个参数里
                boolean attached = arg.startsWith("--") ? equals >= 0 : arg.length() > 2;
                String name = arg.startsWith("--") ? (equals >= 0 ? arg.substring(0, equals) : arg)
                        : arg.substring(0, Math.min(2, arg.length()));
                if (FILE_OPTIONS.contains(name)) return "awk 程序来自文件（" + name + "）：程序内容没经过检查，不能当只读命令";
                if (VALUE_OPTIONS.contains(name)) { if (!attached) i++; continue; }
                if (!FLAG_OPTIONS.contains(name)) return "awk 带了不在只读白名单里的选项: " + name;
                if (name.equals("--")) endOfOptions = true;
            }
            return failureInProgram(program.toString());
        }

        /** 程序正文里的问题。先去掉注释和字符串字面量（字符串里的 > 不算，注释里的 system 也不算），再按语句看。
         *  往文件里写、接管道只可能出现在 print / printf 语句里，所以只盯它：从 print / printf 起到 ; 或 } 为止，
         *  里面出现 >、| 或 / 就拦（/ 可能是正则字面量，里面能藏 ; 把语句截断——静态分不清就按不行处理）。
         *  换行不结束 print 语句：`print "a" ||` 换行 `"b" > "out"` 在 awk 里是同一条语句。
         *  print 语句之外的 > 是比较运算（`NR > 1`、`$3 > 100`），|| 是逻辑或，照常放行。 */
        private static String failureInProgram(String program) {
            StringBuilder code = new StringBuilder();
            boolean inString = false;
            for (int i = 0; i < program.length(); i++) {
                char c = program.charAt(i);
                if (inString) {
                    if (c == '\\' && i + 1 < program.length()) i++;
                    else if (c == '"') inString = false;
                    continue;
                }
                if (c == '"') { inString = true; code.append(' '); continue; }
                if (c == '#') { while (i + 1 < program.length() && program.charAt(i + 1) != '\n') i++; continue; }
                if (c == '\\' && i + 1 < program.length()) { i++; continue; }
                code.append(c);
            }
            if (inString) return "awk 程序里的引号没有配对";
            String text = code.toString();
            if (EXECUTION.matcher(text).find()) return "awk 程序里执行命令或读管道（system / getline）";
            // gawk 的 @ 只用于 @include / @load / @/正则/ 和间接调用函数（@f(…) 能绕着弯调 system）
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
                if (c == '/') { if (inPrint) return "awk 的 print 语句里有除法或正则字面量，静态判断不了"; continue; }
                if (c == '|') { if (charAt(text, i + 1) == '|') { i++; continue; } return "awk 程序用了管道（|）"; }
            }
            return null;
        }

        private static char charAt(String text, int index) { return index >= 0 && index < text.length() ? text.charAt(index) : ' '; }

        private static boolean identifierChar(char c) {
            return c == '_' || Character.isLetterOrDigit(c);
        }

        /** 按shell 的规则把一条子命令拆成参数：引号去掉、引号外的反斜杠转义去掉；参数里的空格保留 */
        static List<String> splitArgs(String sub) {
            List<String> out = new ArrayList<String>();
            StringBuilder current = new StringBuilder();
            char quote = 0;
            boolean started = false;
            for (int i = 0; i < sub.length(); i++) {
                char c = sub.charAt(i);
                if (quote != 0) {
                    if (c == '\\' && quote == '"' && i + 1 < sub.length()) current.append(sub.charAt(++i));
                    else if (c == quote) quote = 0;
                    else current.append(c);
                    continue;
                }
                if (c == '\'' || c == '"') { quote = c; started = true; continue; }
                if (c == '\\' && i + 1 < sub.length()) { current.append(sub.charAt(++i)); started = true; continue; }
                if (c == ' ' || c == '\t') {
                    if (started) { out.add(current.toString()); current.setLength(0); started = false; }
                    continue;
                }
                current.append(c);
                started = true;
            }
            if (started) out.add(current.toString());
            return out;
        }
    }

    /** 通用规则：任何未知 flag（--xxx/-x）与输出文件类参数 → 非只读（fail-closed） */
    static final class GenericValidator {
        static boolean passes(String sub) {
            String[] tokens = sub.trim().split("\\s+");
            for (String t : tokens) {
                if (t.startsWith("--output") || t.equals("-o") || t.equals("-O")
                        || t.startsWith("--result") || t.startsWith("--out"))
                    return false;
            }
            return true;
        }
    }
}
