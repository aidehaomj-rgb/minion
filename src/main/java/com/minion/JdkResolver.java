package com.minion;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 启动决策纯逻辑（自举启动器 Boot 使用）：JDK8 探测、决策表、派生命令构造。
 * 全部方法无 I/O 副作用（文件存在性判断除外），单测用临时目录伪造。
 */
public final class JdkResolver {

    /** 决策结果 */
    public enum Plan { RUN_DIRECT, RUN_WITH_WARN, RELAUNCH, ERROR_NO_JVM }

    /** 决策结果包装：RELAUNCH 携带目标 java.exe 与是否开新控制台 */
    public static final class Decision {
        public final Plan plan;
        public final String javaExe;
        public final boolean newConsole;

        private Decision(Plan plan, String javaExe, boolean newConsole) {
            this.plan = plan; this.javaExe = javaExe; this.newConsole = newConsole;
        }
        public static Decision runDirect()       { return new Decision(Plan.RUN_DIRECT, null, false); }
        public static Decision runWithWarn()     { return new Decision(Plan.RUN_WITH_WARN, null, false); }
        public static Decision relaunch(String javaExe, boolean newConsole) {
            return new Decision(Plan.RELAUNCH, javaExe, newConsole);
        }
        public static Decision error()           { return new Decision(Plan.ERROR_NO_JVM, null, false); }
    }

    private JdkResolver() { }

    /** 当前 JVM 是否为 JDK 8：java.version 以 "1.8" 开头 */
    public static boolean isJdk8Version(String javaVersion) {
        return javaVersion != null && javaVersion.startsWith("1.8");
    }

    /**
     * 当前 JVM 启动参数是否已显式给出非空 -Xmx 与非空 -XX:MaxMetaspaceSize=（两者都是 JVM 启动后不可再改的参数）。
     * 齐备时直接沿用当前 JVM 无需 relaunch 补内存默认；仅 -Xms 不算。
     */
    public static boolean hasExplicitHeapAndMetaspace(List<String> inputArgs) {
        if (inputArgs == null || inputArgs.isEmpty()) return false;
        boolean hasXmx = false, hasMetaMax = false;
        for (String arg : inputArgs) {
            if (arg == null) continue;
            if (arg.startsWith("-Xmx") && arg.length() > 4) hasXmx = true;
            if (arg.startsWith("-XX:MaxMetaspaceSize=") && arg.length() > "-XX:MaxMetaspaceSize=".length()) hasMetaMax = true;
        }
        return hasXmx && hasMetaMax;
    }

    /** 当前 file.encoding 与系统原生文件名编码一致（未被启动脚本强改成非原生编码）时才允许免 relaunch。 */
    public static boolean isNativeFileEncoding(String fileEncoding, String sunJnuEncoding) {
        return fileEncoding != null && !fileEncoding.isEmpty()
                && sunJnuEncoding != null && !sunJnuEncoding.isEmpty()
                && fileEncoding.equalsIgnoreCase(sunJnuEncoding);
    }

    /** 该 JDK 目录（JAVA_HOME 或安装根目录）是否含 JavaFX：jre\lib\ext\jfxrt.jar 存在 */
    public static boolean hasJfx(Path javaHomeOrJdkDir) {
        return Files.exists(javaHomeOrJdkDir.resolve("jre").resolve("lib").resolve("ext").resolve("jfxrt.jar"));
    }

    /**
     * 按 bat 同序探测 JDK8 java.exe：MINION_JAVA（存在即信任，不校验 jfxrt）→
     * JAVA_HOME（含 jfxrt）→ 候选目录（含 jfxrt，首中即停）。未命中返回 null。
     */
    public static Path findJdk8(Map<String, String> env, List<Path> candidateDirs) {
        String explicit = env.get("MINION_JAVA");
        if (explicit != null && !explicit.isEmpty() && Files.exists(Paths.get(explicit))) {
            return Paths.get(explicit);
        }
        String javaHome = env.get("JAVA_HOME");
        if (javaHome != null && !javaHome.isEmpty() && hasJfx(Paths.get(javaHome))) {
            return Paths.get(javaHome).resolve("bin").resolve("java.exe");
        }
        for (Path dir : candidateDirs) {
            if (hasJfx(dir)) return dir.resolve("bin").resolve("java.exe");
        }
        return null;
    }

    /** 启动决策表（与设计文档一致） */
    public static Decision decide(boolean fromJar, boolean currentIsJdk8, boolean currentHasJfx,
                                  String currentJavaExe, String foundJavaExe, boolean consoleAttached) {
        if (!fromJar) return Decision.runDirect();                    // IDE 开发流
        if (currentIsJdk8 && currentHasJfx) {
            return consoleAttached ? Decision.runDirect()             // 终端直启
                    : Decision.relaunch(currentJavaExe, true);        // 双击 javaw → 开新控制台
        }
        if (foundJavaExe != null) {
            return Decision.relaunch(foundJavaExe, !consoleAttached); // 切 JDK8；无控制台才开新窗
        }
        if (currentHasJfx) return Decision.runWithWarn();             // 兜底：能跑则跑 + 弹窗
        return Decision.error();                                      // 无可用 JVM
    }

    /**
     * RELAUNCH 派生命令构造：newConsole=true 走 cmd /c start 开新控制台（cmd 首个引号参数为窗口标题）；
     * false 直接派生（继承当前控制台）。--relaunched 标记防循环，原 args 透传。
     * 注意：newConsole=true 的 cmd start 形态下，无空格参数若含 cmd 元字符（& | %）会被 cmd 解析
     * （直接派生形态无此问题）；当前 Main 不解析 CLI 参数，纯潜伏风险。
     */
    public static List<String> buildCommand(String javaExe, String jarDir, String jarPath,
                                            boolean newConsole, String[] originalArgs) {
        return buildCommand(javaExe, jarDir, jarPath, newConsole,
                java.util.Collections.<String>emptyList(), originalArgs);
    }

    /**
     * 同上，另带 JVM 选项：插在 java.exe 与 -jar 之间（JVM 选项必须排在 -jar 前）。
     * 空串 / null 跳过。
     */
    public static List<String> buildCommand(String javaExe, String jarDir, String jarPath,
                                            boolean newConsole, List<String> jvmOptions, String[] originalArgs) {
        List<String> cmd = new ArrayList<String>();
        if (newConsole) {
            cmd.add("cmd"); cmd.add("/c"); cmd.add("start");
            cmd.add("\"Minion\"");
            cmd.add("/D"); cmd.add(jarDir);
        }
        cmd.add(javaExe);
        if (jvmOptions != null) {
            for (String o : jvmOptions) if (o != null && !o.isEmpty()) cmd.add(o);
        }
        cmd.add("-jar"); cmd.add(jarPath);
        cmd.add("--relaunched");
        if (originalArgs != null) {
            for (String a : originalArgs) cmd.add(a);
        }
        return cmd;
    }

    /** 启动器传给当前 JVM 的输入参数（-X / -XX / -D / -agent* / -ea …）；拿不到时返回空表 */
    public static List<String> currentJvmInputArguments() {
        try {
            List<String> args = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments();
            return args == null ? new ArrayList<String>() : new ArrayList<String>(args);
        } catch (Throwable t) {
            return new ArrayList<String>();
        }
    }

    /**
     * 自举重启要带给子进程的 JVM 选项：启动器给的 -X / -XX / -D / -agent* / 断言开关原样转发，顺序不变。
     * 此前一个都不转发——启动脚本里的 -Xmx、-XX:HeapDumpPath… 全停在只活一瞬的父进程里，真正跑应用的
     * 子进程拿到的是 JVM 的默认值（堆上限 = 物理内存 / 4，随机器变，8GB 机器 1.9GB、4GB 机器 1GB）。
     * 唯一不转发的 -D 是 file.encoding：应用进程一直按平台默认编码运行（中文 Windows = GBK），
     * 个别读子进程输出的地方（PythonRuntime 读 where 的输出）依赖这一点；让它生效等于换掉全部现网实例的
     * 默认编码，不是自举修复该顺手做的事。
     */
    public static List<String> forwardJvmOptions(List<String> inputArguments) {
        List<String> out = new ArrayList<String>();
        if (inputArguments == null) return out;
        for (String a : inputArguments) {
            if (a == null || a.isEmpty()) continue;
            String s = a.trim();
            if (s.startsWith("-D")) {
                int eq = s.indexOf('=');
                String key = eq < 0 ? s.substring(2) : s.substring(2, eq);
                if (key.trim().equals("file.encoding")) continue;
                out.add(s);
            } else if (s.startsWith("-X") || s.startsWith("-javaagent:") || s.startsWith("-agentlib:")
                    || s.startsWith("-agentpath:") || s.equals("-ea") || s.equals("-da")
                    || s.equals("-enableassertions") || s.equals("-disableassertions")) {
                out.add(s);
            }
        }
        return out;
    }

    /** 默认值键（jar 同目录 config.properties；Boot 在 Config 之前运行，所以直接读 java.util.Properties） */
    public static final String KEY_HEAP_MIN_MB = "boot.heap.minMB";
    public static final String KEY_HEAP_MAX_MB = "boot.heap.maxMB";
    public static final String KEY_METASPACE_MAX_MB = "boot.metaspace.maxMB";
    public static final String KEY_OOM_HEAP_DUMP = "boot.oom.heapDump";
    public static final String KEY_OOM_EXIT = "boot.oom.exit";
    public static final long DEFAULT_HEAP_MIN_MB = 512L;
    public static final long DEFAULT_HEAP_MAX_MB = 1536L;
    public static final long DEFAULT_METASPACE_MAX_MB = 256L;
    /** {@link CrashDiagnostics#LOG_DIR_PROPERTY} */
    static final String KEY_LOG_DIR = CrashDiagnostics.LOG_DIR_PROPERTY;

    /** 读一个 properties 文件：缺失 / 读失败 / 格式错一律返回空表（调用方按默认值处理） */
    public static java.util.Properties loadProperties(Path file) {
        java.util.Properties p = new java.util.Properties();
        try {
            if (!Files.isRegularFile(file)) return p;
            java.io.InputStream in = Files.newInputStream(file);
            try {
                p.load(in);
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return new java.util.Properties();
        }
        return p;
    }

    private static long mb(java.util.Properties p, String key, long fallback) {
        String v = p.getProperty(key);
        if (v == null) return fallback;
        try {
            long n = Long.parseLong(v.trim());
            return n < 0 ? fallback : n;
        } catch (NumberFormatException bad) {
            return fallback;
        }
    }

    private static boolean flag(java.util.Properties p, String key, boolean fallback) {
        String v = p.getProperty(key);
        return v == null ? fallback : Boolean.parseBoolean(v.trim());
    }

    private static boolean hasAny(List<String> options, String... prefixes) {
        for (String o : options) for (String p : prefixes) if (o.startsWith(p)) return true;
        return false;
    }

    /** 是否出现了某个 -XX 选项（+ / - / = 三种写法都算），name 形如 HeapDumpPath */
    private static boolean hasXX(List<String> options, String name) {
        for (String o : options) {
            if (!o.startsWith("-XX:")) continue;
            String rest = o.substring(4);
            if (!rest.isEmpty() && (rest.charAt(0) == '+' || rest.charAt(0) == '-')) rest = rest.substring(1);
            int eq = rest.indexOf('=');
            if ((eq < 0 ? rest : rest.substring(0, eq)).trim().equals(name)) return true;
        }
        return false;
    }

    /**
     * 启动器没给的内存 / OOM 选项由默认值补上（启动器给了的原样保留，不覆盖）。原地追加并返回同一个 List。
     *
     * <p>取值理由（8GB 内网机器）：堆上限 1536MB 低于无 -Xmx 时的实测 1.9GB，给 Metaspace / 直接内存 / JVM 自身
     * 留余量，也不至于把机器拖进 swap；再被父进程（启动器起的那个 JVM）自己的堆上限封顶，不越过启动器的意图。
     * OOM 时先转储堆再退出：OOM 之后 JVM 状态不可信，继续跑比退出更危险，现场留在 logs\ 里。</p>
     *
     * @param options             已转发的启动器选项
     * @param boot                jar 同目录 config.properties
     * @param parentMaxHeapBytes  父进程的堆上限（Runtime.maxMemory()）
     * @param logDir              崩溃现场目录；null = 没有可写目录，不设转储路径
     * @param viaCmd              经 cmd /c start 派生：% 在 cmd 里是变量引用前缀，带 %p 的 ErrorFile 只在直接派生时给
     */
    public static List<String> withJvmDefaults(List<String> options, java.util.Properties boot,
                                               long parentMaxHeapBytes, Path logDir, boolean viaCmd) {
        java.util.Properties p = boot == null ? new java.util.Properties() : boot;
        long minMB = mb(p, KEY_HEAP_MIN_MB, DEFAULT_HEAP_MIN_MB);
        long maxMB = mb(p, KEY_HEAP_MAX_MB, DEFAULT_HEAP_MAX_MB);
        long metaMB = mb(p, KEY_METASPACE_MAX_MB, DEFAULT_METASPACE_MAX_MB);
        long parentMaxMB = parentMaxHeapBytes / (1024L * 1024);
        // 子进程最终的堆上限：启动器自己给了 -Xmx 就以它为准；否则只在父进程的默认堆上限高于默认值时压到默认值，
        // 小内存机器（默认堆本来就低于 1536MB）不动，仍是 JVM 自己按物理内存算出来的那个数
        long maxHeapMB = -1;   // -1 = 启动器的 -Xmx 解析不出，不能确认，下面涉及堆大小的默认值都不加
        String launcherMax = firstWithPrefix(options, "-Xmx");
        if (launcherMax != null) {
            maxHeapMB = parseSizeMB(launcherMax.substring(4));
        } else if (maxMB > 0 && parentMaxMB >= maxMB) {
            options.add("-Xmx" + maxMB + "m");
            maxHeapMB = maxMB;
        } else {
            maxHeapMB = parentMaxMB;
        }
        // -Xms 必须小于最终的 -Xmx，否则 JVM 拒绝启动
        if (minMB > 0 && maxHeapMB > minMB && !hasAny(options, "-Xms")) options.add("-Xms" + minMB + "m");
        if (metaMB > 0 && !hasAny(options, "-XX:MaxMetaspaceSize=")) options.add("-XX:MaxMetaspaceSize=" + metaMB + "m");
        if (flag(p, KEY_OOM_HEAP_DUMP, true) && !hasXX(options, "HeapDumpOnOutOfMemoryError") && !hasXX(options, "HeapDumpPath")) {
            options.add("-XX:+HeapDumpOnOutOfMemoryError");
            // 固定文件名：每次 OOM 覆盖上一次，磁盘占用有界（转储可达堆上限大小）
            if (logDir != null) options.add("-XX:HeapDumpPath=" + logDir.resolve("heapdump.hprof"));
        }
        if (flag(p, KEY_OOM_EXIT, true) && !hasXX(options, "ExitOnOutOfMemoryError")) options.add("-XX:+ExitOnOutOfMemoryError");
        if (logDir != null) {
            // JVM 原始崩溃（SIGSEGV 一类）的报告默认落在工作目录；挪进 logs\。致命错误很少，文件也小，不设上限
            if (!viaCmd && !hasXX(options, "ErrorFile")) options.add("-XX:ErrorFile=" + logDir.resolve("hs_err_pid%p.log"));
            if (!hasAny(options, "-D" + KEY_LOG_DIR + "=")) options.add("-D" + KEY_LOG_DIR + "=" + logDir);
        }
        return options;
    }

    private static String firstWithPrefix(List<String> options, String prefix) {
        for (String o : options) if (o.startsWith(prefix)) return o;
        return null;
    }

    /** 解析 -Xmx/-Xms 的取值（512m / 2g / 1048576k / 纯数字 = MB）；认不出返回 -1 */
    static long parseSizeMB(String value) {
        if (value == null) return -1;
        String s = value.trim().toLowerCase(java.util.Locale.ROOT);
        long scale = 1;   // 纯数字按 MB
        try {
            if (s.endsWith("g")) { scale = 1024L; s = s.substring(0, s.length() - 1); }
            else if (s.endsWith("m")) s = s.substring(0, s.length() - 1);
            else if (s.endsWith("k")) { scale = -1024L; s = s.substring(0, s.length() - 1); }
            long n = Long.parseLong(s.trim());
            if (scale < 0) return n % 1024 == 0 ? n / 1024 : -1;   // 不是整 MB 就当认不出，默认值宁可跳过
            return n * scale;
        } catch (RuntimeException bad) {
            return -1;
        }
    }

    /**
     * 崩溃现场目录：-Dminion.log.dir 指定了就先用它；否则 jar 同目录 logs\；建不出来或写不进去
     * （只读目录 / 磁盘满）退到用户目录 .minion\logs；都不行返回 null，调用方降级为不落盘、照常启动。
     */
    public static Path resolveLogDir(Path preferred, Path jarDir, Path userHome) {
        if (preferred != null && writableDir(preferred)) return preferred;
        if (jarDir != null && writableDir(jarDir.resolve("logs"))) return jarDir.resolve("logs");
        if (userHome != null && writableDir(userHome.resolve(".minion").resolve("logs"))) {
            return userHome.resolve(".minion").resolve("logs");
        }
        return null;
    }

    private static boolean writableDir(Path dir) {
        java.nio.file.Path probe = null;
        try {
            Files.createDirectories(dir);
            probe = Files.createTempFile(dir, ".probe-", ".tmp");
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            if (probe != null) try { Files.deleteIfExists(probe); } catch (IOException ignored) { }
        }
    }

    /** 默认候选目录（与 bat 清单一致；%LOCALAPPDATA% 展开） */
    public static List<Path> defaultCandidates() {
        List<Path> list = new ArrayList<Path>();
        list.add(Paths.get("D:\\javame\\jdk1.8"));
        String local = System.getenv("LOCALAPPDATA");
        if (local != null && !local.isEmpty()) {
            list.add(Paths.get(local, "Programs", "Zulu", "zulu-8"));
        }
        list.add(Paths.get("C:\\Program Files\\Zulu\\zulu-8"));
        list.add(Paths.get("C:\\Program Files\\Java\\jdk1.8"));
        list.add(Paths.get("C:\\Program Files (x86)\\Java\\jdk1.8"));
        return list;
    }

    /**
     * javaw.exe 路径：java.exe 同目录推导（JDK 标准布局，仅文件名不同）；
     * 输入 null 或非 .exe 返回 null（无法推导）。
     */
    public static String javawExe(String javaExe) {
        if (javaExe == null) return null;
        File f = new File(javaExe);
        if (!f.getName().toLowerCase().endsWith(".exe")) return null;
        return new File(f.getParent(), "javaw.exe").getPath();
    }

    /**
     * 控制台是否隐藏：读 jar 同目录 config.properties 的 boot.console 键
     * （Boot 在 Main 前运行，不依赖 Config 类）。文件缺失 / 键缺失 / 非法值
     * 一律按默认隐藏（true）；值 true（可见控制台）返回 false。
     */
    public static boolean consoleHidden(Path configFile) {
        String v = loadProperties(configFile).getProperty("boot.console");
        if (v == null) return true;
        return !Boolean.parseBoolean(v.trim());
    }
}
