package com.minion.core.tools.confirm;

import com.minion.core.security.bash.ShellWords;

/**
 * Bash 的内容级「放行」规则（{@code Bash(mvn:*)}、{@code Bash(git status)} 这类）对照的是哪一条命令。
 * 拒绝 / 询问规则不经过这里，照旧按原命令全文判（只会更严）。
 *
 * <p>2026-12-10 复核（P0 的同族问题，旧引擎的 {@link CommandWhitelist} 上一轮已经改成这个口径，v2 引擎没有）：
 * 放行规则以前按原命令全文的字符串前缀匹配，于是
 * <ul>
 *   <li>规则 {@code Bash(env:*)} 放行 {@code env X=1 rm -rf /}。用户对任意一条 {@code env …} 点过「允许并写规则」
 *       就会存下这条规则——确认卡上建议的规则就是命令的首词；</li>
 *   <li>规则 {@code Bash(git:*)} 放行 {@code git status $(calc)}、{@code git log > 任意文件}：前缀规则只排除了
 *       {@code && || ; |} 和换行，没管命令替换和重定向。</li>
 * </ul>
 */
final class BashRuleTarget {

    private BashRuleTarget() { }

    /** 真正要执行的命令：去掉 env / command / 赋值前缀之后的那一条（没有包装就是原命令）。
     *  返回 null 表示不该让任何内容级放行规则生效：包装认不出里面是什么，或者命令里带着规则没预料的东西
     *  （见 {@link #plain}）。整工具放行和 bypass 不受影响 */
    static String forAllow(String command) {
        if (command == null) return null;
        if (!plain(command)) return null;
        ShellWords.Unwrapped unwrapped = ShellWords.unwrapLoose(ShellWords.split(command));
        if (unwrapped.opaque) return null;
        if (!unwrapped.wrapped) return command.trim();
        return unwrapped.target.isEmpty() ? null : String.join(" ", unwrapped.target);
    }

    /** 确认卡上建议的规则、旧白名单回落时用的首词：按真正要执行的命令取（规则 mvn:* 才能覆盖 env X=1 mvn …；
     *  建议 env:* 的话，存下来的规则对被 env 包住的命令一条都不生效）。看不清包装里是什么时退回原命令的首词 */
    static String prefixWord(String command) {
        ShellWords.Unwrapped unwrapped = ShellWords.unwrapLoose(ShellWords.split(command));
        String effective = unwrapped.opaque || unwrapped.target.isEmpty() ? command : String.join(" ", unwrapped.target);
        return com.minion.core.tools.DangerousCommands.firstToken(effective);
    }

    /** 单条简单命令：引号外没有命令分隔 / 管道 / 后台、变量和命令替换、进程替换，也没有往文件里的输出重定向
     *  （{@code 2>&1} 这种描述符复制、{@code > /dev/null} 不算）。引号里的内容是数据，不当命令语法看；
     *  双引号里的 {@code $} 和反引号照常展开，所以照旧算。没闭合的引号不算简单命令 */
    static boolean plain(String command) {
        StringBuilder skeleton = new StringBuilder(command.length());
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quote == '\'') {
                if (c == '\'') quote = 0;
                else skeleton.append(' ');
                continue;
            }
            if (quote == '"') {
                if (c == '\\' && i + 1 < command.length() && "\"$\\`".indexOf(command.charAt(i + 1)) >= 0) { skeleton.append("  "); i++; }
                else if (c == quote) quote = 0;
                else if (c == '$' || c == '`') skeleton.append(c);
                else skeleton.append(' ');
                continue;
            }
            if (c == '\'' || c == '"') { quote = c; skeleton.append(' '); continue; }
            if (c == '\\' && i + 1 < command.length()) { skeleton.append("  "); i++; continue; }   // 转义的下一个字符是字面量
            skeleton.append(c);
        }
        if (quote != 0) return false;
        // 先去掉描述符复制（2>&1、>&2、>&-）和丢进黑洞的输出（> /dev/null、>nul）
        String rest = skeleton.toString()
                .replaceAll("[0-9]*>&(?:[0-9]+|-)", " ")
                .replaceAll("(?i)>{1,2}\\s*(/dev/null|nul)(?=\\s|$)", " ");
        if (rest.indexOf(';') >= 0 || rest.indexOf('|') >= 0 || rest.indexOf('&') >= 0 || rest.indexOf('$') >= 0
                || rest.indexOf('`') >= 0 || rest.indexOf('\n') >= 0 || rest.indexOf('\r') >= 0) return false;
        if (rest.contains("<(") || rest.contains(">(")) return false;
        return rest.indexOf('>') < 0;     // 剩下的 > 都是往文件里写
    }
}
