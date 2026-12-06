package com.minion.core.tools.ssh;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Conservative allowlist for explicitly requested read-only SSH inspection. */
final class SshReadOnlyGuard {
    private static final Pattern SHELL_META = Pattern.compile("[\\r\\n;&|><$`\\\\'\"(){}!~#\\x00]");
    private static final Set<String> COMMANDS = new HashSet<String>(Arrays.asList(
            "cat", "date", "df", "egrep", "fgrep", "find", "free", "grep", "head", "hostname",
            "hostnamectl", "id", "ip", "journalctl", "last", "ls", "lsblk", "lscpu", "lsmem",
            "netstat", "ps", "pwd", "ss", "stat", "systemctl", "tail", "uname", "uptime", "w",
            "wc", "who", "whoami"));
    private static final Set<String> WRITE_ARGUMENTS = new HashSet<String>(Arrays.asList(
            "add", "change", "delete", "del", "flush", "replace", "restore", "save", "set", "stop",
            "start", "restart", "reload", "enable", "disable", "kill", "remove", "rm",
            "netns", "exec", "-b", "-batch", "--batch"));

    private SshReadOnlyGuard() { }

    static String validate(String command) {
        if (command == null || command.trim().isEmpty()) return "command不能为空";
        String value = command.trim();
        if (value.length() > 4000) return "只读巡检命令超过4000字符";
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7f) return "只读巡检拒绝控制字符及换行";
        }
        if (SHELL_META.matcher(value).find()) return "只读巡检拒绝引号、管道、重定向、命令替换、反斜杠及多命令";
        String[] tokens = value.split("\\s+");
        String executable = tokens[0]; int slash = Math.max(executable.lastIndexOf('/'), executable.lastIndexOf('\\'));
        if (slash >= 0) executable = executable.substring(slash + 1);
        executable = executable.toLowerCase(Locale.ROOT);
        if (!COMMANDS.contains(executable)) return "只读巡检不允许命令: " + executable;
        for (int i = 1; i < tokens.length; i++) {
            String token = tokens[i].toLowerCase(Locale.ROOT);
            if (token.equals("-delete") || token.equals("-exec") || token.equals("-execdir")
                    || token.equals("-ok") || token.equals("-okdir") || token.equals("-fls")
                    || token.startsWith("-fprint"))
                return "只读巡检拒绝find写入/执行参数: " + token;
            if (token.startsWith("--vacuum") || token.equals("--rotate") || token.equals("--flush")
                    || token.equals("--sync")) return "只读巡检拒绝journalctl维护参数: " + token;
        }
        if ("hostnamectl".equals(executable)) {
            for (int i = 1; i < tokens.length; i++) {
                String token = tokens[i].toLowerCase(Locale.ROOT);
                if (token.startsWith("-")) continue;
                if (!"status".equals(token)) return "hostnamectl只读巡检仅支持status或无参数";
            }
        }
        if ("systemctl".equals(executable)) {
            boolean operation = false;
            for (int i = 1; i < tokens.length; i++) {
                String token = tokens[i].toLowerCase(Locale.ROOT);
                if (token.startsWith("-")) continue;
                if (!Arrays.asList("status", "is-active", "is-enabled", "list-units", "list-unit-files", "show").contains(token)) {
                    // Unit names may follow an already accepted operation.
                    if (!operation) return "systemctl只读巡检仅支持status/is-active/is-enabled/list/show";
                } else operation = true;
            }
            if (!operation) return "systemctl只读巡检缺少只读操作";
        }
        if ("ip".equals(executable)) {
            for (int i = 1; i < tokens.length; i++) {
                String token = tokens[i].toLowerCase(Locale.ROOT);
                if (WRITE_ARGUMENTS.contains(token) || token.startsWith("-b=") || token.startsWith("--batch="))
                    return "ip只读巡检拒绝修改参数: " + token;
            }
        }
        return "";
    }
}
