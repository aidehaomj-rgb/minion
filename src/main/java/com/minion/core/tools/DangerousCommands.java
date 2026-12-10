package com.minion.core.tools;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** 危险命令检测：首 token 小写前缀匹配 */
public class DangerousCommands {

    private static final Set<String> DANGEROUS = new HashSet<String>(Arrays.asList(
            "rm", "del", "rd", "rmdir", "format", "mkfs", "dd",
            "shutdown", "taskkill", "pkill", "killall", "fdisk", "mkfs.ext4"));

    /** 包装认不出来（env / command 带了这里不认识的选项）时 {@link #effectiveToken} 返回它：
     *  看不到要执行什么，按危险处理 */
    public static final String UNREADABLE = "?";

    /** 取命令第一个 token（空白分割；剥离引号包装、路径前缀、.exe 扩展名后返回） */
    public static String firstToken(String command) {
        if (command == null) return "";
        String trimmed = command.trim();
        if (trimmed.isEmpty()) return "";
        int i = 0;
        while (i < trimmed.length() && !Character.isWhitespace(trimmed.charAt(i))) i++;
        String token = trimmed.substring(0, i);
        // 剥离引号包装（"rm" / 'rm' 等可绕过首 token 检测）
        if (token.length() >= 2
                && (token.charAt(0) == '"' || token.charAt(0) == '\'')
                && token.charAt(token.length() - 1) == token.charAt(0)) {
            token = token.substring(1, token.length() - 1);
        }
        token = token.toLowerCase();
        // basename 匹配：去 \ 与 / 路径前缀（\rm、/usr/bin/rm）、去 .exe 后缀（rm.exe）
        int backslash = token.lastIndexOf('\\');
        int slash = token.lastIndexOf('/');
        int cut = Math.max(backslash, slash);
        if (cut >= 0) token = token.substring(cut + 1);
        if (token.endsWith(".exe")) token = token.substring(0, token.length() - 4);
        return token;
    }

    public static boolean isDangerous(String command) {
        String token = effectiveToken(command);
        if (token.isEmpty()) return false;
        if (token.equals(UNREADABLE)) return true;
        return blacklisted(token);
    }

    /** 真正要执行的命令的首词：env X=1 rm …、command rm …、FOO=1 rm … 按里面的 rm 算（2026-12-09 审计核实时发现，
     *  以前只看第一个词，前面加个 env X=1 就绕过整张黑名单）。包装后面没有要执行的命令（env、command -v git）
     *  返回空串；包装带了认不出的选项返回 {@link #UNREADABLE}。
     *
     * <p>按两套规则各拆一遍（{@link #targetTokens}）：只要有一套看到黑名单命令、或者认不出，就按那一种算，
     *  另一套说了什么不管——宁可多确认一次。两套都没看到黑名单时返回 bash 规则那一种（它是真会执行的那条）。
     *
     * <p>先拆词、还原包装，最后才把目标命令的首词归一（去路径、去 .exe）。以前是先把每个词都归一一遍再还原包装：
     *  env X=/a/mvn rm -rf / 里 X=/a/mvn 被截成 mvn，不再像赋值，mvn 成了「要执行的命令」——黑名单认不出 rm，
     *  用户白名单里只要有 mvn 就零确认执行 rm -rf /（2026-12-10 复核）。 */
    public static String effectiveToken(String command) {
        String[] tokens = targetTokens(command);
        if (blacklisted(tokens[0]) || UNREADABLE.equals(tokens[0])) return tokens[0];
        if (blacklisted(tokens[1]) || UNREADABLE.equals(tokens[1])) return tokens[1];
        return tokens[0];
    }

    /** 两套分词规则下真正要执行的命令的首词：[0] 按 bash 规则（引号外的反斜杠是转义），[1] 反斜杠当字面量
     *  （C:\Windows\System32\rm.exe 这种写法在 cmd 里是路径，黑名单两个都要认）。认不出时是 {@link #UNREADABLE} */
    public static String[] targetTokens(String command) {
        if (command == null || command.trim().isEmpty()) return new String[]{"", ""};
        return new String[]{tokenOf(com.minion.core.security.bash.ShellWords.split(command)),
                tokenOf(com.minion.core.security.bash.ShellWords.splitLiteral(command))};
    }

    private static String tokenOf(java.util.List<String> words) {
        com.minion.core.security.bash.ShellWords.Unwrapped unwrapped =
                com.minion.core.security.bash.ShellWords.unwrapLoose(words);
        if (unwrapped.opaque) return UNREADABLE;
        return unwrapped.target.isEmpty() ? "" : com.minion.core.security.bash.ShellWords.commandName(unwrapped.target.get(0));
    }

    /** 这个首词在不在黑名单里（沿用原来的口径：整词相等，或者后面直接跟一个 /） */
    public static boolean blacklisted(String token) {
        if (token == null || token.isEmpty()) return false;
        for (String d : DANGEROUS) {
            if (token.equals(d) || token.startsWith(d + "/")) return true;
        }
        return false;
    }

    /** 远端 exec 扩展集：服务/电源/用户/包管理/提权类。与本地集合区别：本地 BashTool 在开发者
     *  自己的机器上跑，systemctl/apt 等不常见；远端多为 Linux 服务器，停服/重启/装包是高频
     *  破坏操作，必须确认。sudo 常见于破坏性命令前缀（sudo rm/sudo dd 等），一并粗粒度拦截。
     *  首 token 匹配粗粒度（systemctl status 也会确认）——宁可多确认一次，不让 rm -rf 漏网。 */
    private static final Set<String> REMOTE_EXTRA = new HashSet<String>(Arrays.asList(
            "systemctl", "service", "halt", "poweroff", "reboot", "userdel", "groupdel",
            "sudo", "apt", "apt-get", "yum", "dnf", "zypper"));

    /** 远端危险判定 = 本地集合 ∪ 远端扩展集；规则同 isDangerous（首 token 前缀匹配）。
     *  只用于 SshExecTool.isHighRisk（命中 → 确认窗），非硬拦截。 */
    public static boolean isDangerousRemote(String command) {
        String token = effectiveToken(command);
        if (token.isEmpty()) return false;
        if (token.equals(UNREADABLE)) return true;
        for (String d : DANGEROUS) {
            if (token.equals(d) || token.startsWith(d + "/")) return true;
        }
        for (String d : REMOTE_EXTRA) {
            if (token.equals(d) || token.startsWith(d + "/")) return true;
        }
        return false;
    }
}
