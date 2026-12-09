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
        for (String d : DANGEROUS) {
            if (token.equals(d) || token.startsWith(d + "/")) return true;
        }
        return false;
    }

    /** 真正要执行的命令的首词：env X=1 rm …、command rm … 按里面的 rm 算（2026-12-09 审计核实时发现，
     *  以前只看第一个词，前面加个 env X=1 就绕过整张黑名单）。包装后面没有要执行的命令（env、command -v git）
     *  返回空串；包装带了认不出的选项返回 {@link #UNREADABLE}。
     *
     *  <p>按空白切词、不按 shell 规则去反斜杠转义：C:\Windows\System32\rm.exe 这种写法在 cmd 里是路径，
     *  黑名单两个都要认（原样保留 firstToken 的口径）。 */
    public static String effectiveToken(String command) {
        if (command == null) return "";
        String trimmed = command.trim();
        if (trimmed.isEmpty()) return "";
        java.util.List<String> words = new java.util.ArrayList<String>();
        for (String w : trimmed.split("\\s+")) words.add(firstToken(w));
        com.minion.core.security.bash.ShellWords.Unwrapped unwrapped =
                com.minion.core.security.bash.ShellWords.unwrap(words);
        if (unwrapped.opaque) return UNREADABLE;
        return unwrapped.target.isEmpty() ? "" : unwrapped.target.get(0);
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
