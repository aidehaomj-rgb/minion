package com.minion.core.tools.python;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Win7 兼容 Python 运行时：优先显式配置，再探测 Anaconda、python.org 默认安装位置与 PATH。 */
public final class PythonRuntime {
    public static final int MAX_OUTPUT_CHARS = 60_000;
    private final String configuredPath;
    /** 找到过一次就记住：探测要列目录/起 where 进程，不该每执行一次代码都重来 */
    private volatile Path resolved;

    public PythonRuntime(String configuredPath) { this.configuredPath = configuredPath == null ? "" : configuredPath.trim(); }

    public Path resolve() {
        Path cached = resolved;
        if (cached != null) return cached;
        Set<String> candidates = new LinkedHashSet<String>();
        add(candidates, configuredPath);
        add(candidates, System.getenv("MINION_PYTHON"));
        String conda = System.getenv("CONDA_PREFIX");
        if (conda != null) add(candidates, Paths.get(conda, "python.exe").toString());
        String home = System.getProperty("user.home", "");
        add(candidates, Paths.get(home, "Anaconda3", "python.exe").toString());
        add(candidates, Paths.get(home, "Miniconda3", "python.exe").toString());
        add(candidates, "C:\\ProgramData\\Anaconda3\\python.exe");
        add(candidates, "C:\\Anaconda3\\python.exe");
        for (String candidate : pythonOrgInstalls()) add(candidates, candidate);
        for (String c : candidates) {
            try {
                Path p = Paths.get(c).toAbsolutePath().normalize();
                if (Files.isRegularFile(p)) {
                    resolved = p;
                    return p;
                }
            } catch (Exception ignored) { }
        }
        Path onPath = findOnPath();
        if (onPath != null) resolved = onPath;
        return onPath;
    }

    /** python.org 安装包的默认位置：'仅为我安装'在 %LOCALAPPDATA%\Programs，'为所有用户'在 Program Files；
     *  目录名形如 Python312 / Python39（第二个数字是两位时按数值比，3.12 高于 3.9），多个版本取最高的。
     *  装在这里的 Python 不在 PATH 上——PATH 上通常只有应用商店的占位程序。 */
    static List<String> pythonOrgInstalls() {
        return pythonOrgInstalls(System.getenv("LOCALAPPDATA"), System.getenv("ProgramFiles"));
    }

    static List<String> pythonOrgInstalls(String localAppData, String programFiles) {
        List<String[]> found = new ArrayList<String[]>();
        collectInstalls(found, localAppData, "Programs");
        collectInstalls(found, programFiles, "");
        Collections.sort(found, new Comparator<String[]>() {
            public int compare(String[] a, String[] b) { return b[0].compareTo(a[0]); }
        });
        List<String> out = new ArrayList<String>();
        for (String[] item : found) out.add(item[1]);
        return out;
    }

    private static final Pattern INSTALL_DIR = Pattern.compile("Python(\\d)(\\d{1,2})");

    private static void collectInstalls(List<String[]> found, String root, String sub) {
        if (root == null || root.trim().isEmpty()) return;
        Path dir = sub.isEmpty() ? Paths.get(root) : Paths.get(root, sub);
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir, "Python*")) {
            for (Path child : children) {
                Matcher m = INSTALL_DIR.matcher(child.getFileName().toString());
                Path exe = child.resolve("python.exe");
                if (m.matches() && Files.isRegularFile(exe)) {
                    // 排序键：主版本与补零到两位的次版本，字符串比较即数值顺序
                    found.add(new String[]{m.group(1) + String.format("%02d", Integer.parseInt(m.group(2))), exe.toString()});
                }
            }
        } catch (Exception ignored) { }
    }

    public RunResult status(Path cwd) throws IOException {
        Path python = require();
        String code = "import sys\nmods=['pandas','numpy','openpyxl','xlrd','matplotlib','sqlite3','PyPDF2','pdfminer','docx','pptx','PIL','flask','requests','PyInstaller']\n"
                + "print('executable='+sys.executable)\nprint('version='+sys.version.replace('\\n',' '))\n"
                + "results=[]\n"
                + "for m in mods:\n"
                + " try:\n  x=__import__(m); v=getattr(x,'__version__','ok'); results.append(m+':ok('+str(v)+')')\n"
                + " except Exception as e: results.append(m+':error('+type(e).__name__+': '+str(e)+')')\n"
                + "print('modules='+','.join(results))\n"
                + "print('sqlite_dll='+__import__('os').path.join(sys.prefix,'Library','bin','sqlite3.dll'))";
        return run(Arrays.asList(python.toString(), "-X", "utf8", "-c", code), cwd, 30);
    }

    public RunResult runCode(String code, Path cwd, int timeoutSeconds) throws IOException {
        Path tmpDir = cwd.resolve(".minion").resolve("tmp");
        Files.createDirectories(tmpDir);
        Path script = Files.createTempFile(tmpDir, "python-", ".py");
        try {
            Files.write(script, code.getBytes(StandardCharsets.UTF_8));
            return run(Arrays.asList(require().toString(), "-X", "utf8", "-u", script.toString()), cwd, timeoutSeconds);
        } finally { Files.deleteIfExists(script); }
    }

    public RunResult runFile(Path script, List<String> arguments, Path cwd, int timeoutSeconds) throws IOException {
        List<String> cmd = new ArrayList<String>();
        cmd.add(require().toString()); cmd.add("-X"); cmd.add("utf8"); cmd.add("-u"); cmd.add(script.toString());
        if (arguments != null) cmd.addAll(arguments);
        return run(cmd, cwd, timeoutSeconds);
    }

    public Path require() throws IOException {
        Path p = resolve();
        if (p == null) throw new IOException(NOT_FOUND);
        if (!Files.isRegularFile(p)) {
            // 记住的解释器被卸载/移走了：重新探测一次，再找不到就按未配置处理
            resolved = null;
            p = resolve();
            if (p == null) throw new IOException(NOT_FOUND);
        }
        return p;
    }

    /** 让 Python 不往源码目录写字节码缓存（__pycache__ / .pyc）。minion 起的进程一律带上（2026-12-09 审计 P0-2）：
     *  字节码缓存不进签名、清单和指纹，Python 却拿它代替同名的 .py 执行，所以插件包、技能脚本目录里不允许有它
     *  （PluginPackageVerifier / ScriptToolDeclaration 见到就按不可信处理）——那就先得保证不是自己写进去的。
     *  脚本工具、Python 工具、hook、MCP 子进程、Bash / Process 工具起的命令都带：它们都可能跑插件里的 Python 脚本。
     *  代价是这些进程不缓存字节码，启动时多编译一遍；要生成 .pyc 的（compileall、安装包）是自己显式写的，不受影响 */
    public static final String NO_BYTECODE_ENV = "PYTHONDONTWRITEBYTECODE";

    public static void noBytecode(ProcessBuilder pb) {
        pb.environment().put(NO_BYTECODE_ENV, "1");
    }

    /** 给外面自己起的 Python 子进程补上与 {@link #run} 相同的环境（UTF-8 输出、Conda 的 DLL 路径、不写字节码）；
     *  2026-12-07 W7 的脚本工具用它。 */
    public static void prepareEnvironment(ProcessBuilder pb, Path executable) {
        Map<String, String> env = pb.environment();
        env.put("PYTHONIOENCODING", "utf-8");
        env.put("PYTHONUTF8", "1");
        noBytecode(pb);
        configurePythonEnvironment(env, executable);
    }

    /** 「未找到 Python」的提示原文（脚本工具等自己起进程的调用方复用） */
    public static String notFoundMessage() { return NOT_FOUND; }

    static final String NOT_FOUND = "未找到 Python。请在设置中配置 python.path"
            + "（例如 C:\\ProgramData\\Anaconda3\\python.exe，或 python.org 默认安装的 "
            + "C:\\Users\\<用户名>\\AppData\\Local\\Programs\\Python\\Python312\\python.exe）";

    private static RunResult run(List<String> command, Path cwd, int timeoutSeconds) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        pb.environment().put("PYTHONUTF8", "1");
        noBytecode(pb);
        // 评测子进程里：配置覆盖项（可能有明文 model.key）不交给它起的进程（2026-12-10 复核）
        com.minion.core.config.ConfigOverrides.hideFromChildren(pb);
        configurePythonEnvironment(pb.environment(), command.isEmpty() ? null : Paths.get(command.get(0)));
        Process process = pb.start();
        final StringBuilder out = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (out) {
                        if (out.length() < MAX_OUTPUT_CHARS) out.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) { }
        }, "minion-python-reader");
        reader.setDaemon(true); reader.start();
        boolean finished;
        try { finished = process.waitFor(Math.max(1, timeoutSeconds), TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); finished = false; }
        if (!finished) {
            killTree(process);
            // kill 后确认死亡（有界等待），防 taskkill 尚未生效即返回造成进程句柄滞留
            try { process.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return new RunResult(-1, text(out) + "\n[Python 执行超时，已终止]", true);
        }
        try { reader.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return new RunResult(process.exitValue(), text(out), false);
    }

    private static String text(StringBuilder sb) {
        synchronized (sb) {
            String s = sb.toString();
            return s.length() >= MAX_OUTPUT_CHARS ? s + "\n[输出已截断]" : s;
        }
    }

    private static void killTree(Process process) {
        com.minion.core.tools.ProcessCleanup.terminate(process);
    }

    private static Path findOnPath() {
        for (String name : new String[]{"python.exe", "python3.exe"}) {
            if (Thread.currentThread().isInterrupted()) return null;
            Process p = null;
            try {
                p = new ProcessBuilder("where", name).redirectErrorStream(true).start();
                String first = null;
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    first = br.readLine();
                }
                if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); continue; }
                if (first != null && Files.isRegularFile(Paths.get(first.trim()))) return Paths.get(first.trim()).toAbsolutePath();
            } catch (InterruptedException interrupted) {
                if (p != null) p.destroyForcibly();
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception ignored) {
                if (p != null) p.destroyForcibly();
            }
        }
        return null;
    }

    private static void add(Set<String> set, String value) { if (value != null && !value.trim().isEmpty()) set.add(value.trim()); }

    /**
     * Conda 在 Windows 7/Python 3.7 下依靠 PATH 查找 sqlite3.dll、OpenSSL 等本机 DLL。
     * 从 IDE/JAR 启动时通常没有执行 activate.bat，因此在每个 Python 子进程中显式补齐。
     */
    static void configurePythonEnvironment(Map<String, String> env, Path executable) {
        if (env == null || executable == null) return;
        // 宿主的全局缓存重定向会让项目测试读取项目外的旧字节码，破坏源码与验证回执的绑定。
        // 恢复 Python 默认的项目内 __pycache__；清缓存时也只需处理项目内文件。
        env.remove("PYTHONPYCACHEPREFIX");
        Path prefix = executable.toAbsolutePath().normalize().getParent();
        if (prefix == null) return;
        List<Path> candidates = Arrays.asList(prefix, prefix.resolve("DLLs"),
                prefix.resolve("Library").resolve("bin"), prefix.resolve("Scripts"),
                prefix.resolve("Library").resolve("usr").resolve("bin"));
        StringBuilder path = new StringBuilder();
        for (Path candidate : candidates) {
            if (!Files.isDirectory(candidate)) continue;
            if (path.length() > 0) path.append(File.pathSeparator);
            path.append(candidate);
        }
        String old = env.get("PATH");
        if (old == null) old = env.get("Path");
        if (old != null && !old.isEmpty()) {
            if (path.length() > 0) path.append(File.pathSeparator);
            path.append(old);
        }
        if (path.length() > 0) env.put("PATH", path.toString());
        if (Files.isDirectory(prefix.resolve("conda-meta")) && !env.containsKey("CONDA_PREFIX")) {
            env.put("CONDA_PREFIX", prefix.toString());
        }
    }

    public static final class RunResult {
        public final int exitCode; public final String output; public final boolean timedOut;
        public RunResult(int exitCode, String output, boolean timedOut) { this.exitCode = exitCode; this.output = output; this.timedOut = timedOut; }
        public boolean ok() { return exitCode == 0 && !timedOut; }
    }
}
