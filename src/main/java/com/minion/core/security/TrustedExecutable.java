package com.minion.core.security;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 一项待信任复核的可执行配置（v2.4 §10.9）：Hook 命令、MCP stdio 启动命令、
 * LSP server 命令、statusLine、apiKeyHelper、Skill 内联 shell、插件声明命令。
 *
 * <p>指纹 = SHA-256(scope、type、id、command、args、env、cwd、引用脚本 realpath+内容哈希)，
 * 任一变化即指纹变化——git pull/外部编辑/插件升级后的新内容必须重新批准。
 * 引用脚本从命令串中按 shell 规则分词提取（仅取真实存在的文件；sh 与 cmd 两套规则各看前 16 个词）。
 */
public final class TrustedExecutable {

    public static final String TYPE_HOOK = "hook";
    public static final String TYPE_MCP = "mcp";
    public static final String TYPE_PLUGIN = "plugin";
    public static final String TYPE_LSP = "lsp";
    public static final String TYPE_STATUSLINE = "statusline";
    public static final String TYPE_SKILL_SHELL = "skillshell";
    public static final String TYPE_APIKEYHELPER = "apikeyhelper";

    /** 引用脚本提取上限（每一套分词规则各看这么多词）；超出部分不纳入指纹（命令串本身已整体入指纹） */
    private static final int MAX_SCRIPT_TOKENS = 16;

    public final String type;
    public final String id;
    /** 作用域：project / user / local / enterprise（入指纹；作用域变化≠同一信任） */
    public final String scope;
    public final String command;
    public final List<String> args;
    public final Map<String, String> env;
    public final String cwd;
    /** 内容纳入指纹的脚本（realpath + SHA-256；缺失记 MISSING） */
    public final List<Path> referencedScripts;

    private TrustedExecutable(String type, String id, String scope, String command,
            List<String> args, Map<String, String> env, String cwd, List<Path> referencedScripts) {
        this.type = type;
        this.id = id;
        this.scope = scope;
        this.command = command;
        this.args = args == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(args));
        this.env = env == null ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(new TreeMap<String, String>(env));
        this.cwd = cwd == null ? "" : cwd;
        this.referencedScripts = referencedScripts == null ? Collections.<Path>emptyList()
                : Collections.unmodifiableList(new ArrayList<Path>(referencedScripts));
    }

    public static TrustedExecutable of(String type, String id, String scope, String command,
            List<String> args, Map<String, String> env, String cwd, List<Path> referencedScripts) {
        return new TrustedExecutable(type, id, scope, command, args, env, cwd, referencedScripts);
    }

    /** v1 指纹规范：逐字段拼接后 SHA-256（hex）；字段分隔 \n、列表 \u0001、脚本段 realpath\u0002hash */
    public String fingerprint() {
        StringBuilder c = new StringBuilder(256);
        c.append("v1\n").append(n(scope)).append('\n').append(n(type)).append('\n').append(n(id)).append('\n')
                .append(n(command)).append('\n');
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) c.append('\u0001');
            c.append(n(args.get(i)));
        }
        c.append('\n');
        boolean first = true;
        for (Map.Entry<String, String> e : env.entrySet()) {   // TreeMap：键序稳定
            if (!first) c.append('\u0001');
            first = false;
            c.append(n(e.getKey())).append('=').append(n(e.getValue()));
        }
        c.append('\n').append(n(cwd)).append('\n');
        List<String> scriptLines = new ArrayList<String>();
        for (Path p : referencedScripts) {
            String real;
            try { real = p.toRealPath().toString(); }
            catch (java.io.IOException missing) { real = p.toAbsolutePath().normalize().toString() + ":GONE"; }
            scriptLines.add(real + '\u0002' + ProjectTrustStore.scriptHash(p));
        }
        java.util.Collections.sort(scriptLines);
        for (String line : scriptLines) c.append(line).append('\n');
        return sha256Hex(c.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** 展示摘要（信任对话框 / 变更对比用）：命令 + 参数，截断 200 字符 */
    public String preview() {
        StringBuilder sb = new StringBuilder();
        sb.append(n(command));
        for (String a : args) sb.append(' ').append(a);
        String s = sb.toString();
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    /** 稳定短 id：event|matcher|command 等长键压成 24 位 hex，避免 trust.json 出现超长键 */
    public static String shortId(String raw) {
        return sha256Hex(raw.getBytes(StandardCharsets.UTF_8)).substring(0, 24);
    }

    /**
     * 从命令串（含参数）提取引用脚本：按 shell 的规则分词（引号里的空白不算分隔、引号去掉），取真实存在的普通文件
     * （≤16 个）。脚本路径变化或内容变化都会改变指纹。
     *
     * <p>2026-12-09 审计 P0-3：以前按空白切词再剥引号，带空格的路径被切碎——{@code python "C:\My Scripts\hook.py"}
     * 取出来是 C:\My 和 Scripts\hook.py，哪个都不是文件，脚本内容不进指纹：批准之后把它改掉不用重新批准。
     * 以前还把超过 4MiB 的文件直接丢掉，现在多大的都进指纹——哈希本来就是流式的，结果按 mtime + size 缓存。
     *
     * <p>命令串可能经 sh / Git Bash 跑（反斜杠是转义、单引号也是引号），在 Windows 上也可能经 cmd /c 跑
     * （反斜杠是字面量、只有双引号算引号）。这里不知道调用方用哪个，所以两套规则都分一遍、取并集：
     * Windows 插件钩子的 {@code C:\dir\hook.py} 按 cmd 规则才取得出来，{@code python "My Scripts\hook.py"} 两套结果相同。
     */
    public static List<Path> referencedScripts(String commandLike, Path root) {
        List<Path> out = new ArrayList<Path>();
        if (commandLike == null || root == null) return out;
        // 上限按每套规则各算（2026-12-10 复核）：以前两套分词接在一起数 16 个词，cmd 那套排在后面——
        // 命令一长，只有按 cmd 规则才取得出来的 Windows 反斜杠路径就轮不到看，脚本内容不进指纹
        collect(root, com.minion.core.security.bash.ShellWords.split(commandLike), out);
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"))
            collect(root, com.minion.core.security.bash.ShellWords.splitCmd(commandLike), out);
        return out;
    }

    /** 命令和参数本来就分开的调用方（MCP stdio 的配置）走这一份：命令是一个词、每个参数是一个词，不在里面再分词。
     *  args 为 null 时按命令串算 */
    public static List<Path> referencedScripts(String command, List<String> args, Path root) {
        if (args == null) return referencedScripts(command, root);
        List<Path> out = new ArrayList<Path>();
        if (root == null) return out;
        List<String> tokens = new ArrayList<String>();
        if (command != null && !command.isEmpty()) tokens.add(command);
        for (String a : args) if (a != null && !a.isEmpty()) tokens.add(a);
        collect(root, tokens, out);
        return out;
    }

    /** 一套分词的前 {@link #MAX_SCRIPT_TOKENS} 个词里，真实存在的普通文件收进来（去重） */
    private static void collect(Path root, List<String> tokens, List<Path> out) {
        for (int i = 0; i < tokens.size() && i < MAX_SCRIPT_TOKENS; i++) {
            String t = tokens.get(i);
            if (t.isEmpty()) continue;
            Path p = resolve(root, t);
            if (p != null && !out.contains(p)) out.add(p);
        }
    }

    private static Path resolve(Path root, String token) {
        try {
            Path p = Paths.get(token);
            if (!p.isAbsolute()) p = root.resolve(p);
            p = p.toAbsolutePath().normalize();
            return Files.isRegularFile(p) ? p : null;
        } catch (Exception e) { return null; }
    }

    private static String n(String s) { return s == null ? "" : s; }

    /** SHA-256 hex（公共工具：HookSystem 校验和、UI 展示、测试） */
    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder s = new StringBuilder(d.length * 2);
            for (byte b : d) s.append(String.format(Locale.ROOT, "%02x", b & 255));
            return s.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
