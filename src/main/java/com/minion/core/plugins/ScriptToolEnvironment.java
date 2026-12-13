package com.minion.core.plugins;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 脚本工具子进程的环境变量（2026-12-14 能力补齐 WP15）。
 *
 * <p>以前子进程原样继承宿主的全部环境：模型密钥（{@code MINION_MODEL_KEY}）、代理凭据、各种 token 都在脚本眼皮底下。
 * 现在从零搭：只有「系统基础项」和这份声明里写明的变量（{@link ScriptToolDeclaration#env}）才带过去，其余一律不带——
 * 不是「先全拷过来再删掉几个已知的秘密」，所以不会因为叫不出名字而漏掉哪一个。
 *
 * <p>这不是沙箱：脚本仍以当前用户的全部权限运行，自己去读用户配置文件、调系统接口都拦不住。这里管的只是「别把密钥白送」。
 * 变量名按不分大小写比对（Windows 的环境变量名不分大小写；本机 Zulu 8 的 ProcessBuilder 环境表却按大小写查，
 * 所以哪里都不依赖那张表自己的查法），带给脚本时保留宿主里的写法。
 */
public final class ScriptToolEnvironment {
    /**
     * 系统基础项（名字统一按大写比对）：系统目录与可执行搜索路径、临时目录、用户目录的位置、编码与终端。
     * 都是路径 / 编码这一类，不是秘密。JAVA_HOME、MAVEN_HOME、代理、各种 token 都不在里面——要用就在声明里写。
     */
    static final Set<String> SAFE = new HashSet<String>();

    static {
        // 系统与进程：Windows 的套接字、加密、命令解释器都要靠这几项找到系统目录
        for (String name : new String[]{"SYSTEMROOT", "WINDIR", "SYSTEMDRIVE", "COMSPEC", "PATH", "PATHEXT", "TEMP", "TMP", "OS",
                "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE", "PROCESSOR_IDENTIFIER", "PROCESSOR_LEVEL", "PROCESSOR_REVISION",
                // 系统级安装位置
                "PROGRAMDATA", "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMW6432",
                "COMMONPROGRAMFILES", "COMMONPROGRAMFILES(X86)", "COMMONPROGRAMW6432",
                // 用户目录的位置（Python 的用户级包、PowerShell 的配置、Git Bash 的 HOME 都从这里找）
                "USERPROFILE", "HOME", "HOMEDRIVE", "HOMEPATH", "APPDATA", "LOCALAPPDATA",
                // 编码、时区、终端
                "LANG", "LC_ALL", "LC_CTYPE", "TZ", "TERM"})
            SAFE.add(name);
    }

    private ScriptToolEnvironment() { }

    /** 宿主当前的环境（整个进程期间不会变） */
    public static Map<String, String> hostEnvironment() { return System.getenv(); }

    /** hostEnv 里有没有这个变量（不分大小写） */
    static boolean present(Map<String, String> hostEnv, String name) {
        if (hostEnv == null || name == null) return false;
        String wanted = name.toUpperCase(Locale.ROOT);
        for (Map.Entry<String, String> variable : hostEnv.entrySet())
            if (variable.getKey() != null && variable.getKey().toUpperCase(Locale.ROOT).equals(wanted) && variable.getValue() != null)
                return true;
        return false;
    }

    /**
     * 脚本看得到的那一部分宿主环境：系统基础项 + 这份声明里写明的、宿主环境里有的变量。名字保留宿主里的写法。
     * 声明里写明而宿主没有的不会出现在结果里（必填的在装载和健康检查那一层就拦下了）。
     *
     * @param declaration   工具声明；null = 只带系统基础项
     */
    public static Map<String, String> visible(Map<String, String> hostEnv, ScriptToolDeclaration declaration) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (hostEnv == null) return out;
        Set<String> declared = new HashSet<String>();
        if (declaration != null) for (String name : declaration.env.keySet()) declared.add(name.toUpperCase(Locale.ROOT));
        for (Map.Entry<String, String> variable : hostEnv.entrySet()) {
            if (variable.getKey() == null || variable.getValue() == null) continue;
            String upper = variable.getKey().toUpperCase(Locale.ROOT);
            if (SAFE.contains(upper) || declared.contains(upper)) out.put(variable.getKey(), variable.getValue());
        }
        return out;
    }
}
