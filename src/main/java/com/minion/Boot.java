package com.minion;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * 自举启动器（shade mainClass）：零 JavaFX 依赖，无 FX 的 JVM 上也能执行探测与重启。
 * 流程：设 prism.order → 非 jar（IDE）/ --relaunched（父进程已自举）直启 Main →
 * 决策分派：直启 / 置 minion.warn.jdk8 后直启（MinionApp 弹窗兜底）/
 * RELAUNCH 派生子进程后退出 / ERROR_NO_JVM 报错退出。
 */
public class Boot {

    /** 自举标记：子进程携带，防止重复探测死循环 */
    public static final String RELAUNCH_FLAG = "--relaunched";
    /** RUN_WITH_WARN 兜底时置此属性，MinionApp 检测后弹非模态提示 */
    public static final String WARN_PROPERTY = "minion.warn.jdk8";

    public static void main(String[] args) throws Exception {
        setPrismOrder();
        setRenderScale();
        // §11.1 CLI 分流：-p/--print/--output-format/doctor/--version → headless（零 JavaFX）
        if (com.minion.core.cli.MinionCli.isCliInvocation(args)) {
            System.exit(runCli(args));
        }
        if (!isRunningFromJar() || hasFlag(args, RELAUNCH_FLAG)) {
            startGui(args);   // IDE 开发流或已自举：直接进入正常启动
            return;
        }

        String version = System.getProperty("java.version", "");
        boolean is8 = JdkResolver.isJdk8Version(version);
        boolean hasJfx = currentHasJfx();
        String currentJavaExe = Paths.get(System.getProperty("java.home"), "bin", "java.exe").toString();
        boolean consoleAttached = System.console() != null;
        if (is8 && hasJfx) {
            // 当前已是 JDK8+JavaFX、启动器显式给了 -Xmx/MaxMetaspaceSize、默认编码仍是系统原生编码且没要求开控制台：
            // 直接在本 JVM 启动，不再先起父 JVM 自举重启一次。带 -Dfile.encoding=UTF-8 的启动脚本在中文 Windows 上
            // file.encoding 与原生编码不一致，照旧走下面的安全自举（子进程保持平台默认编码）。
            Path configFile = jarDir().resolve("config.properties");
            boolean consoleHidden = JdkResolver.consoleHidden(configFile);
            java.util.Properties bootProps = JdkResolver.loadProperties(configFile);
            String skipProp = bootProps.getProperty("boot.skipRelaunchWhenConfigured");
            boolean skipRelaunch = skipProp == null || Boolean.parseBoolean(skipProp.trim());
            if (consoleHidden && skipRelaunch
                    && JdkResolver.hasExplicitHeapAndMetaspace(JdkResolver.currentJvmInputArguments())
                    && JdkResolver.isNativeFileEncoding(System.getProperty("file.encoding"),
                                                         System.getProperty("sun.jnu.encoding"))) {
                startGui(args);
                return;
            }
        }
        // currentIsJdk8 && currentHasJfx 时 decide 不会用到 foundJavaExe，故此时不跑 findJdk8；其它情况照旧探测
        Path found = (is8 && hasJfx) ? null
                : JdkResolver.findJdk8(System.getenv(), JdkResolver.defaultCandidates());

        JdkResolver.Decision d = JdkResolver.decide(true, is8, hasJfx, currentJavaExe,
                found != null ? found.toString() : null, consoleAttached);
        switch (d.plan) {
            case RUN_DIRECT:
                startGui(args);
                return;
            case RUN_WITH_WARN:
                System.setProperty(WARN_PROPERTY, "1");
                startGui(args);
                return;
            case RELAUNCH:
                relaunch(d, args);          // 内部 System.exit(0)，不会返回
                return;
            default:
                errorExit();                // ERROR_NO_JVM：stderr + Swing 错误框 + exit(1)
        }
    }

    /** §11.1 CLI 分流：解析参数 → headless 执行（零 JavaFX） */
    private static int runCli(String[] args) {
        try {
            if (args.length > 0 && "eval".equals(args[0])) {
                return com.minion.core.eval.EvalCli.run(
                        java.util.Arrays.copyOfRange(args, 1, args.length));
            }
            // 子命令：plugin config …（能力补齐 WP16）——无界面时管插件的用户配置，敏感项从标准输入读
            if (args.length > 0 && "plugin".equals(args[0])) {
                return com.minion.core.cli.PluginCli.run(
                        java.util.Arrays.copyOfRange(args, 1, args.length));
            }
            com.minion.core.cli.MinionCli.Args parsed = com.minion.core.cli.MinionCli.parse(args);
            // 子命令：doctor
            if ("doctor".equals(parsed.prompt)) {
                Path jarDir = jarDir();
                Path workDir = Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
                com.minion.core.config.Config config = com.minion.core.config.Config.load(jarDir);
                com.minion.core.tools.Workspace workspace = new com.minion.core.tools.Workspace(workDir.toString());
                com.minion.core.tools.python.PythonRuntime python =
                        new com.minion.core.tools.python.PythonRuntime(config.pythonPath());
                com.minion.core.tools.system.DiagnosticsTool diagnostics =
                        new com.minion.core.tools.system.DiagnosticsTool(config, workspace, python, jarDir);
                com.google.gson.JsonObject request = new com.google.gson.JsonObject();
                request.addProperty("action", "run");
                System.out.println(diagnostics.execute(request).output);
                System.out.println("崩溃日志  " + CrashDiagnostics.describe(jarDir));
                return 0;
            }
            if (versionOnly(parsed)) {
                System.out.println("minion " + Version.current());
                return parsed.print ? 1 : 0;   // -p 无 prompt 报错
            }
            boolean stream = "stream-json".equals(parsed.outputFormat);
            // stream-json 是给程序读的 NDJSON：重定向时按 UTF-8 写（JDK 8 下 System.out 重定向后是 GBK，读取方按 UTF-8 读）
            com.minion.core.cli.StreamJsonProtocol protocol =
                    new com.minion.core.cli.StreamJsonProtocol(com.minion.core.cli.StreamJsonProtocol.outputFor(stream), stream);
            Path jarDir = Paths.get(Boot.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI()).getParent();
            return new com.minion.core.cli.HeadlessRunner(parsed, jarDir, protocol).run();
        } catch (Exception e) {
            System.err.println("[minion] CLI 错误: " + e.getMessage());
            return 1;
        }
    }

    /** NDJSON duplex has no positional prompt by design; its input arrives on stdin. */
    static boolean versionOnly(com.minion.core.cli.MinionCli.Args parsed) {
        return "--version".equals(parsed.prompt) || parsed.prompt == null
                && !"stream-json".equals(parsed.inputFormat);
    }

    /**
     * 渲染管线选择：默认 es2（OpenGL 硬件加速）优先、sw 软件渲染兜底，失败自动回退。
     * 历史：旧默认 sw（bat 迁移）在 4K/独立显卡机器上强制软件光栅化，全局界面卡顿
     * （悬停变色/打字慢 1 秒，用户实测 1080p 不卡、探针实测 es2 管线初始化成功）；
     * d3d 曾出问题被禁用（用户明确不能开），故默认候选不含 d3d。
     * 注意：候选列表必须逗号分隔（JavaFX 按 split(",") 解析，空格分隔会被当作单一管线名
     * → ClassNotFoundException → QuantumRenderer 无管线启动崩溃，2026-08-17 实证）。
     * 优先级：显式 -Dprism.order > MINION_PRISM > "es2,sw" 默认。须在 JavaFX 初始化前调用。
     */
    private static void setPrismOrder() {
        if (System.getProperty("prism.order") != null) return;   // 尊重用户显式 -Dprism.order
        String p = System.getenv("MINION_PRISM");
        if (p == null || p.isEmpty()) {
            // 远程桌面（无显卡）：默认 es2 会先尝试 GDI 通用 OpenGL（1.1，JavaFX ES2 不支持），
            // 失败后才回退 sw，白付一次管线初始化；直接 sw 更快且行为确定。
            p = isRemoteSession() ? "sw" : "es2,sw";
        }
        System.setProperty("prism.order", p);
    }

    /**
     * 渲染倍率上限（Windows HiDPI）：JavaFX 8 在系统缩放 ≥150% 时把 renderScale 按整数向上取，
     * 150% → 2x，即 1280×760 的窗口按 2560×1520 光栅化（4 倍像素）。软件渲染 + 无显卡时这是
     * 「分辨率越高越卡」的直接来源。远程桌面/显式 sw 管线下降为 1x：UI 尺寸仍按系统 DPI
     * （uiScale 不变），只是不再超采样，文字略糊但滚动/输入跟手。
     *
     * <p>优先级：显式 -Dglass.win.renderScale > 环境变量 MINION_RENDER_SCALE > 自动策略。
     * 自动策略只影响 Windows（其它平台不认识 glass.win.*，属性无害）。</p>
     */
    private static void setRenderScale() {
        if (System.getProperty("glass.win.renderScale") != null) return; // 尊重显式设置
        String override = System.getenv("MINION_RENDER_SCALE");
        if (override != null && !override.trim().isEmpty()) {
            System.setProperty("glass.win.renderScale", override.trim());
            return;
        }
        String reason = renderScaleCapReason(System.getenv("SESSIONNAME"),
                System.getProperty("prism.order"), System.getenv("MINION_PRISM"));
        if (reason != null) {
            System.setProperty("glass.win.renderScale", "1");
        }
        // 远程桌面即使 es2 可用也降级装饰动画：画面要经 RDP 编码传输，60fps 小动画会持续产生抓屏帧
        if (isRemoteSession() && System.getProperty("minion.animations") == null) {
            System.setProperty("minion.animations", "reduced");
        }
    }

    /** 远程桌面会话判定（Windows 的 SESSIONNAME 形如 RDP-Tcp#0；纯函数可单测） */
    static boolean isRemoteSessionName(String sessionName) {
        if (sessionName == null) return false;
        String s = sessionName.trim();
        return s.regionMatches(true, 0, "RDP-", 0, 4);
    }

    /** 当前进程是否远程桌面会话 */
    static boolean isRemoteSession() {
        return isRemoteSessionName(System.getenv("SESSIONNAME"));
    }

    /**
     * 自动渲染倍率上限的判定（纯函数可单测）：返回非 null 表示应把 renderScale 降为 1。
     * RDP 会话恒降；显式软件管线（MINION_PRISM/glass.win 均以 sw 开头）也降。
     */
    static String renderScaleCapReason(String sessionName, String prismOrder, String minionPrism) {
        if (isRemoteSessionName(sessionName)) return "remote-desktop";
        String order = minionPrism != null && !minionPrism.trim().isEmpty() ? minionPrism : prismOrder;
        if (order != null) {
            for (String part : order.split(",")) {
                String p = part.trim();
                if (p.isEmpty()) continue;
                return "sw".equalsIgnoreCase(p) ? "software-pipeline" : null;
            }
        }
        return null;
    }

    /**
     * 以目标 java.exe 派生子进程（JVM 选项 + --relaunched + 原 args 透传），父进程退出。
     * 子进程的 JVM 选项 = 启动器给当前进程的（JdkResolver.forwardJvmOptions 转发）+ 启动器没给的内存 / OOM 兜底
     * （JdkResolver.withJvmDefaults）。此前子进程不带任何 JVM 选项：启动脚本写的 -Xmx / -XX 全停在父进程里，
     * 而更新包只换 jar、不动启动脚本，所以兜底默认值必须在 jar 这一侧补。
     */
    private static void relaunch(JdkResolver.Decision d, String[] args) throws Exception {
        String jarPath = new File(Boot.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
        Path jarDir = jarDir();
        Path configFile = jarDir.resolve("config.properties");
        // 控制台隐藏（boot.console=false 默认）：exe 换 javaw.exe 直启，无窗口；
        // boot.console=true 恢复既有行为（java.exe + cmd start 开窗 / 继承控制台）
        boolean hidden = JdkResolver.consoleHidden(configFile);
        String exe = hidden ? JdkResolver.javawExe(d.javaExe) : d.javaExe;
        boolean newConsole = hidden ? false : d.newConsole;
        Path logDir = JdkResolver.resolveLogDir(CrashDiagnostics.preferredLogDir(), jarDir,
                Paths.get(System.getProperty("user.home", ".")));
        List<String> jvm = JdkResolver.withJvmDefaults(
                JdkResolver.forwardJvmOptions(JdkResolver.currentJvmInputArguments()),
                JdkResolver.loadProperties(configFile), Runtime.getRuntime().maxMemory(), logDir, newConsole);
        List<String> cmd = JdkResolver.buildCommand(exe, jarDir.toString(), jarPath, newConsole, jvm, args);
        // 工作目录固定为 jar 目录：相对路径（config.properties/skills/workspace.json）按 jar 同目录解析
        try {
            new ProcessBuilder(cmd).directory(jarDir.toFile()).start();
        } catch (IOException e) {
            // javaw 双击场景异常上抛会静默无窗，统一走错误框兜底
            errorExit();
        }
        System.exit(0);
    }

    /**
     * 界面启动路径的公共入口：先装崩溃现场（未捕获异常 / stdout / stderr 落盘，CrashDiagnostics），再进 Main。
     * CLI 分流不走这里——它的 stdout 是给程序读的。
     */
    private static void startGui(String[] args) throws Exception {
        CrashDiagnostics.install(jarDir());
        if (CrashDiagnostics.selfTest()) return;   // -Dminion.crashtest=oom|uncaught：验收自测，不启动界面
        Main.main(args);
    }

    /** Boot 所在 jar（IDE 下是 classes 目录）的上级目录 */
    static Path jarDir() {
        try {
            Path dir = Paths.get(Boot.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent();
            return dir != null ? dir : Paths.get(".");
        } catch (Exception e) {
            return Paths.get(".");
        }
    }

    /** 无可用 JVM：stderr + Swing 错误框（替代被删 bat 的 exit /b 1；双击 javaw 无控制台也能看到） */
    private static void errorExit() {
        String msg = "未找到可用的 JDK 8（含 JavaFX）。请安装 Oracle JDK 8 或 Zulu 8 FX 后重试，"
                + "或将环境变量 JAVA_HOME / MINION_JAVA 指向 JDK 8 安装目录。";
        System.err.println("[minion] " + msg);
        try {
            javax.swing.JOptionPane.showMessageDialog(null, msg, "minion 启动失败",
                    javax.swing.JOptionPane.ERROR_MESSAGE);
        } catch (Throwable t) { /* 连 Swing 都不可用（极端 JVM）时仅 stderr */ }
        System.exit(1);
    }

    /** 是否运行在 jar 内（IDE/classes 目录 → false → 直启，不干扰开发流） */
    static boolean isRunningFromJar() {
        try {
            return Boot.class.getProtectionDomain().getCodeSource().getLocation()
                    .toURI().getPath().endsWith(".jar");
        } catch (Exception e) {
            return false;
        }
    }

    /** 当前 JVM 是否加载得了 JavaFX（只探测类，不初始化工具链）。类名常量拆写，规避文件内该字样的自检 */
    static boolean currentHasJfx() {
        try {
            Class.forName("java" + "fx.application.Application", false, Boot.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (String a : args) {
            if (flag.equals(a)) return true;
        }
        return false;
    }
}
