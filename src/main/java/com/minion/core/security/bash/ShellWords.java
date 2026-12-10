package com.minion.core.security.bash;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 按 shell 的规则把一条命令拆成参数（引号去掉、引号外的反斜杠转义去掉、引号里的空白保留），
 * 以及 env / command 包装的还原。
 *
 * <p>只读判定里的验证器都要看拆出来的参数：{@code git diff '--output=x'}、{@code git diff "-o" x}
 * 带着引号时，按空白切出来的词不是选项的样子，以前就这么漏过去（2026-12-09 审计 P0-1）。
 * env 和 command 在只读白名单里，以前没有验证器——{@code env X=1 rm -rf x}、{@code command git push}
 * 都被当成只读命令零确认执行；现在包装本身不算只读，被包住的命令照常过黑名单和各验证器。
 *
 * <p>不做变量展开、glob、波浪线展开——含这些的命令在别处已经不算只读。引号没闭合时后面的内容
 * 照常进当前的这个词（分析器另有「引号未闭合」的告警）。
 *
 * <p>包装有两种还原（2026-12-10 复核）：只读判定用严格的 {@link #unwrap}（只认首词本来就是 env / command 这种名字的包装）；
 * 危险检查用宽松的 {@link #unwrapLoose}（先按命令名归一，带路径的包装 /usr/bin/env、C:\…\env.exe 也认）——
 * 后台子 Agent 只拦「带告警的」命令，这些形式以前把后面的黑名单命令、子解释器挡住了。裸赋值前缀 FOO=1 cmd、
 * nice / timeout / nohup / time 两种还原都剥。
 */
public final class ShellWords {

    private ShellWords() {}

    /** 按空白拆分；单引号里全是字面量，双引号里只有反斜杠 + {@code "$\`} 和换行是转义（POSIX shell 的规则） */
    public static List<String> split(String command) {
        List<String> out = new ArrayList<String>();
        if (command == null) return out;
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean started = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"' && i + 1 < command.length()
                        && "\"\\$`".indexOf(command.charAt(i + 1)) >= 0) current.append(command.charAt(++i));
                else if (c == quote) quote = 0;
                else current.append(c);
                continue;
            }
            if (c == '\'' || c == '"') { quote = c; started = true; continue; }
            if (c == '\\' && i + 1 < command.length()) { current.append(command.charAt(++i)); started = true; continue; }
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

    /** cmd.exe 的分词规则（Windows 上的 hook、statusLine 是经 cmd /c 跑的）：只有双引号算引号，反斜杠是字面量
     *  （C:\dir\hook.py 不会像在 bash 里那样被吃掉），^ 转义下一个字符。只用来找命令行里的文件路径 */
    public static List<String> splitCmd(String command) {
        List<String> out = new ArrayList<String>();
        if (command == null) return out;
        StringBuilder current = new StringBuilder();
        boolean quoted = false, started = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (c == '"') { quoted = !quoted; started = true; continue; }
            if (c == '^' && !quoted && i + 1 < command.length()) { current.append(command.charAt(++i)); started = true; continue; }
            if (!quoted && (c == ' ' || c == '\t')) {
                if (started) { out.add(current.toString()); current.setLength(0); started = false; }
                continue;
            }
            current.append(c);
            started = true;
        }
        if (started) out.add(current.toString());
        return out;
    }

    /** 反斜杠当字面量的分词（引号外的反斜杠不是转义）：黑名单判定除了按 bash 规则，还按这一套再看一遍——
     *  C:\Windows\System32\rm.exe 这种写法在 cmd 里是路径。只用来认命令名 */
    public static List<String> splitLiteral(String command) {
        List<String> out = new ArrayList<String>();
        if (command == null) return out;
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean started = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else current.append(c);
                continue;
            }
            if (c == '\'' || c == '"') { quote = c; started = true; continue; }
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

    /** NAME=VALUE，NAME 是合法的变量名：shell 把这种词当赋值前缀（FOO=1 rm -rf x 里的 FOO=1）。
     *  env 的口径宽得多，见 {@link #envAssignment} */
    public static boolean isAssignment(String word) {
        int eq = word.indexOf('=');
        if (eq <= 0) return false;
        if (!Character.isLetter(word.charAt(0)) && word.charAt(0) != '_') return false;
        for (int i = 1; i < eq; i++)
            if (!Character.isLetterOrDigit(word.charAt(i)) && word.charAt(i) != '_') return false;
        return true;
    }

    /** env 把「带 = 的词」一律放进环境——名字合不合法它不管（实测 GNU coreutils 8.32：env a-b=1 printenv a-b 输出 1，
     *  后面的命令照常执行）。所以 env 后面凡是带 = 的词都当赋值跳过，再往后的才是要执行的命令。
     *  以前按「合法变量名」判，env a-b=1 rm -rf x 被当成要执行 a-b=1（2026-12-10 复核） */
    public static boolean envAssignment(String word) { return word.indexOf('=') >= 0; }

    /** 去掉包装之后的样子 */
    public static final class Unwrapped {
        /** 这条命令是 env / command 包装 */
        public final boolean wrapped;
        /** 包装带了认不出的选项（env -S "…" 之类），看不到里面要执行的命令 */
        public final boolean opaque;
        /** 真正要执行的命令（首词在 0 号位）；包装后面没有要执行的命令（env、env X=1、command -v git）时为空表；
         *  没有包装时就是原参数 */
        public final List<String> target;
        Unwrapped(boolean wrapped, boolean opaque, List<String> target) {
            this.wrapped = wrapped;
            this.opaque = opaque;
            this.target = target;
        }
    }

    private static final List<String> NONE = new ArrayList<String>();

    /** 最多剥 4 层包装：env A=1 command env B=2 cmd */
    private static final int MAX_DEPTH = 4;

    /** 包装：后面跟着的才是要执行的命令。只读判定用这一份——带路径的首词（/usr/bin/env、./env）不认 */
    public static Unwrapped unwrap(List<String> args) { return unwrap(args, false); }

    /** 同 {@link #unwrap}，但认包装之前先把首词按命令名归一（去路径、去 .exe、小写）：/usr/bin/env X=1 rm、
     *  C:\Windows\System32\env.exe X=1 rm 和 env X=1 rm 是同一条命令。只给「危险检查」用——只读判定不能用它，
     *  /tmp/env 是随便一个叫 env 的程序，不在只读白名单里 */
    public static Unwrapped unwrapLoose(List<String> args) { return unwrap(args, true); }

    /** 命令名归一：小写、去路径前缀（\ 与 /）、去结尾的 .exe */
    public static String commandName(String word) {
        String token = word.toLowerCase(Locale.ROOT);
        int cut = Math.max(token.lastIndexOf('\\'), token.lastIndexOf('/'));
        if (cut >= 0) token = token.substring(cut + 1);
        return stripExe(token);
    }

    private static boolean isWrapper(String head) {
        return head.equals("command") || head.equals("env") || head.equals("nohup")
                || head.equals("nice") || head.equals("timeout") || head.equals("time");
    }

    private static Unwrapped unwrap(List<String> args, boolean loose) {
        List<String> rest = args;
        boolean wrapped = false;
        int layers = 0;
        while (layers < MAX_DEPTH && !rest.isEmpty()) {
            // 裸赋值前缀：FOO=1 rm -rf x（shell 语法，和 env 的赋值一个意思）。只有赋值、后面没有命令的不算包装：
            // 那只是在设一个变量，按「不在只读白名单里的命令」处理，和以前一样
            int assigned = 0;
            while (assigned < rest.size() && isAssignment(rest.get(assigned))) assigned++;
            if (assigned > 0) {
                if (assigned >= rest.size()) return new Unwrapped(false, false, NONE);
                wrapped = true;
                rest = rest.subList(assigned, rest.size());
            }
            String head = loose ? commandName(rest.get(0)) : stripExe(rest.get(0).toLowerCase(Locale.ROOT));
            if (!isWrapper(head)) break;
            wrapped = true;
            layers++;
            if (head.equals("command")) {
                int i = 1;
                while (i < rest.size() && rest.get(i).equals("-p")) i++;
                if (i >= rest.size()) return new Unwrapped(true, false, NONE);                       // command：只报用法
                String next = rest.get(i);
                if (next.equals("-v") || next.equals("-V")) return new Unwrapped(true, false, NONE);  // 只查命令在不在，不执行
                if (next.startsWith("-")) return new Unwrapped(true, true, rest);
                rest = rest.subList(i, rest.size());
            } else if (head.equals("env")) {
                int i = 1;
                boolean endOfOptions = false;
                while (i < rest.size()) {
                    String a = rest.get(i);
                    if (!endOfOptions && a.equals("--")) { endOfOptions = true; i++; continue; }
                    if (!endOfOptions && (a.equals("-i") || a.equals("-0") || a.equals("--null"))) { i++; continue; }
                    if (!endOfOptions && (a.equals("-u") || a.equals("--unset"))) { i += 2; continue; }
                    if (!endOfOptions && a.startsWith("--unset=")) { i++; continue; }
                    // 其余选项一律不认：--chdir=/x、--split-string="…" 这些也带 =，不能当赋值跳过（后者会把整条命令拼进一个词里）
                    if (!endOfOptions && a.startsWith("-")) break;
                    if (envAssignment(a)) { i++; continue; }
                    break;
                }
                if (i > rest.size()) i = rest.size();
                if (i >= rest.size()) return new Unwrapped(true, false, NONE);                       // env、env X=1：只打印环境
                if (rest.get(i).startsWith("-")) return new Unwrapped(true, true, rest);
                rest = rest.subList(i, rest.size());
            } else if (head.equals("nohup")) {
                if (rest.size() == 1) return new Unwrapped(true, false, NONE);
                if (rest.get(1).startsWith("-")) return new Unwrapped(true, true, rest);
                rest = rest.subList(1, rest.size());
            } else if (head.equals("nice")) {
                // nice [-n N] 命令：-n / --adjustment 的值可以在下一个参数，也可以用 = 或紧贴着写
                int i = 1;
                while (i < rest.size()) {
                    String a = rest.get(i);
                    if (a.equals("--")) { i++; break; }
                    if (a.equals("-n") || a.equals("--adjustment")) { i += 2; break; }
                    if (a.startsWith("--adjustment=") || (a.startsWith("-n") && a.length() > 2) || a.matches("-[0-9]+")) { i++; break; }
                    if (a.equals("-h") || a.equals("--help")) return new Unwrapped(true, false, NONE);
                    break;
                }
                if (i >= rest.size()) return new Unwrapped(true, false, NONE);
                if (rest.get(i).startsWith("-")) return new Unwrapped(true, true, rest);
                rest = rest.subList(i, rest.size());
            } else if (head.equals("timeout")) {
                // timeout [选项] 时长 命令
                int i = 1;
                while (i < rest.size()) {
                    String a = rest.get(i);
                    if (a.equals("--")) { i++; break; }
                    if (a.equals("-k") || a.equals("--kill-after") || a.equals("-s") || a.equals("--signal")) { i += 2; continue; }
                    if (a.startsWith("--kill-after=") || a.startsWith("--signal=")) { i++; continue; }
                    if (a.equals("--preserve-status") || a.equals("--foreground") || a.equals("-v") || a.equals("--verbose")) { i++; continue; }
                    break;
                }
                if (i >= rest.size() || rest.get(i).startsWith("-")) return new Unwrapped(true, i < rest.size(), i < rest.size() ? rest : NONE);
                i++;                                                                 // 时长
                if (i >= rest.size()) return new Unwrapped(true, false, NONE);
                rest = rest.subList(i, rest.size());
            } else {
                // time [-p] 命令（shell 关键字）；/usr/bin/time 的选项里 -o / -f 带值，认不出的一律按认不出处理
                int i = 1;
                while (i < rest.size() && (rest.get(i).equals("-p") || rest.get(i).equals("--portability"))) i++;
                if (i >= rest.size()) return new Unwrapped(true, false, NONE);
                if (rest.get(i).startsWith("-")) return new Unwrapped(true, true, rest);
                rest = rest.subList(i, rest.size());
            }
        }
        // 剥到层数上限还是包装（env A=1 env B=2 env C=3 env D=4 env E=5 rm …）：看不到底，按认不出处理
        if (layers >= MAX_DEPTH && !rest.isEmpty()
                && isWrapper(loose ? commandName(rest.get(0)) : stripExe(rest.get(0).toLowerCase(Locale.ROOT))))
            return new Unwrapped(true, true, rest);
        return new Unwrapped(wrapped, false, rest);
    }

    /** 去掉结尾的 .exe：awk.exe / git.exe 和 awk / git 是同一个程序 */
    public static String stripExe(String word) {
        return word.length() > 4 && word.endsWith(".exe") ? word.substring(0, word.length() - 4) : word;
    }
}
