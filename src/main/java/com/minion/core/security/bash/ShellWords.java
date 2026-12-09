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
 * 照常进当前这个词（分析器另有「引号未闭合」的告警）。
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

    /** NAME=VALUE，NAME 是合法的环境变量名（env 只把这种当成赋值，别的都当要执行的命令） */
    public static boolean isAssignment(String word) {
        int eq = word.indexOf('=');
        if (eq <= 0) return false;
        if (!Character.isLetter(word.charAt(0)) && word.charAt(0) != '_') return false;
        for (int i = 1; i < eq; i++)
            if (!Character.isLetterOrDigit(word.charAt(i)) && word.charAt(i) != '_') return false;
        return true;
    }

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
    public static Unwrapped unwrap(List<String> args) {
        List<String> rest = args;
        boolean wrapped = false;
        for (int depth = 0; depth < 4 && !rest.isEmpty(); depth++) {
            String head = stripExe(rest.get(0).toLowerCase(Locale.ROOT));
            if (head.equals("command")) {
                int i = 1;
                while (i < rest.size() && rest.get(i).equals("-p")) i++;
                if (i >= rest.size()) return new Unwrapped(true, false, NONE);                       // command：只报用法
                String next = rest.get(i);
                if (next.equals("-v") || next.equals("-V")) return new Unwrapped(true, false, NONE);  // 只查命令在不在，不执行
                if (next.startsWith("-")) return new Unwrapped(true, true, rest);
                wrapped = true; rest = rest.subList(i, rest.size());
                continue;
            }
            if (head.equals("env")) {
                int i = 1;
                boolean endOfOptions = false;
                while (i < rest.size()) {
                    String a = rest.get(i);
                    if (!endOfOptions && a.equals("--")) { endOfOptions = true; i++; continue; }
                    if (!endOfOptions && (a.equals("-i") || a.equals("-0") || a.equals("--null"))) { i++; continue; }
                    if (!endOfOptions && (a.equals("-u") || a.equals("--unset"))) { i += 2; continue; }
                    if (!endOfOptions && a.startsWith("--unset=")) { i++; continue; }
                    if (isAssignment(a)) { i++; continue; }
                    break;
                }
                if (i > rest.size()) i = rest.size();
                if (i >= rest.size()) return new Unwrapped(true, false, NONE);                       // env、env X=1：只打印环境
                if (rest.get(i).startsWith("-")) return new Unwrapped(true, true, rest);
                wrapped = true; rest = rest.subList(i, rest.size());
                continue;
            }
            break;
        }
        return new Unwrapped(wrapped, false, rest);
    }

    /** 去掉结尾的 .exe：awk.exe / git.exe 和 awk / git 是同一个程序 */
    public static String stripExe(String word) {
        return word.length() > 4 && word.endsWith(".exe") ? word.substring(0, word.length() - 4) : word;
    }
}
