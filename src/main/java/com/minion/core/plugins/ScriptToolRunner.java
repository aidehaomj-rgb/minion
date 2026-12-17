package com.minion.core.plugins;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.ToolOutput;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.TruncatedOutput;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 声明式脚本工具的执行器（2026-12-07 内网效能升级 W7）。{@link ScriptPluginTool} 与技能脚本工具共用这一份。
 *
 * <p>调用协议：校验后的 JSON 参数写进临时 UTF-8 文件，路径经环境变量 {@code MINION_INPUT_JSON} 和第 1 个命令行参数
 * 传给脚本（Win7 的 GBK 命令行放不下也不该放中文和长参数）；另给只读上下文 {@code MINION_WORKSPACE}（工作区根）、
 * {@code MINION_PLUGIN_DIR}（声明所在的包目录）、{@code MINION_ENTRY}（入口脚本）。脚本的标准输出可以是纯文本，
 * 也可以是一个约定 JSON：{@code {"ok":true,"output":"...","artifacts":["..."]}}。工作目录是工作区当前目录，而且一定在批准的工作区里面
 * （WP15 第 4 条：执行器自己核对，见 {@link #workingDirectory}）。
 *
 * <p>进程治理：子进程 {@code ProcessCleanup.track} 挂进 Windows Job，超时或被中断时整棵树强杀；脚本正常退出后
 * 关掉 Job，它留在后台的子孙进程一并结束（要长跑请走后台任务，不要在脚本工具里起）。输出走 {@link TruncatedOutput}
 * （内存头尾 + 超限落盘）。这不是 OS 沙箱：脚本以当前用户的全部权限运行，靠的是批准前的信任复核与每次调用的确认。
 *
 * <p>环境变量（WP15）：子进程的环境从零搭——只带系统基础项和声明里写明的变量（{@link ScriptToolEnvironment}），
 * 宿主里的密钥、代理凭据、各种 token 默认都到不了脚本。{@code plugins.scriptTools.fullHostEnv=true} 退回 WP15 之前的做法（继承宿主的全部环境）。
 *
 * <p>插件的用户配置（WP16）：声明里写了 {@code userConfig} 的工具，每次运行时才从装载好的配置里取出那几项的值放进环境
 * （{@link ScriptToolDeclaration#configEnv()}）。别的配置项、没声明的密钥都到不了脚本。
 *
 * <p>持久数据（WP16 第 5 条）：所属插件在 manifest 里写了 {@code "pluginData": true} 时，另给 {@code MINION_PLUGIN_DATA}
 * （它跨版本的数据目录，与只读的包目录分开）——状态写在那里，不写进 {@code MINION_PLUGIN_DIR}。
 */
public final class ScriptToolRunner {
    /** stderr 进内存的上限（stdout 走 TruncatedOutput，超限落盘） */
    static final int MAX_STDERR_CHARS = 16000;
    private static final int PROBE_BYTES = 8192;
    /** .cmd / .bat 入口经一层固定的 ASCII 包装脚本调用：入口与输入文件的路径只经环境变量传递，
     *  带空格、中文的路径不会被 cmd 的引号规则拆碎，包装文件本身也不用管编码 */
    private static final String CMD_WRAPPER = "@echo off\r\ncall \"%MINION_ENTRY%\" \"%MINION_INPUT_JSON%\"\r\n";
    /** 路径同样只经环境变量传；输出统一 UTF-8；脚本里的错误按退出码 1 结束 */
    private static final String POWERSHELL_WRAPPER = "$ErrorActionPreference='Stop';"
            + "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8;"
            + "try { & $env:MINION_ENTRY $env:MINION_INPUT_JSON;"
            + " if ($null -ne $LASTEXITCODE) { exit $LASTEXITCODE } else { exit 0 } }"
            + " catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }";

    /** 一次执行的结果 */
    public static final class Outcome {
        public int exitCode = -1;
        public boolean timedOut;
        /** 脚本的标准输出（约定 JSON 回执时已换成回执里的 output） */
        public String stdout = "";
        public String stderr = "";
        /** 标准输出是约定的 JSON 回执 */
        public boolean receipt;
        public boolean receiptOk;
        public List<ToolResult.Artifact> artifacts = new ArrayList<ToolResult.Artifact>();
        public boolean ok() { return !timedOut && exitCode == 0 && (!receipt || receiptOk); }
    }

    private final PythonRuntime python;
    /** Git Bash 路径（null = 找不到） */
    private final Supplier<String> bash;
    /** WP15：true = 子进程继承宿主的全部环境（WP15 之前的做法）；false = 只带系统基础项和声明里写明的变量 */
    private final boolean fullHostEnv;
    /** 宿主的环境从哪里读（生产环境就是当前进程的环境；测试里换成带假密钥的） */
    private final Supplier<Map<String, String>> hostEnv;

    public ScriptToolRunner(PythonRuntime python, Supplier<String> bash) {
        this(python, bash, false);
    }

    /** @param fullHostEnv 见 {@link #fullHostEnv}：配置键 plugins.scriptTools.fullHostEnv */
    public ScriptToolRunner(PythonRuntime python, Supplier<String> bash, boolean fullHostEnv) {
        this(python, bash, fullHostEnv, ScriptToolEnvironment::hostEnvironment);
    }

    ScriptToolRunner(PythonRuntime python, Supplier<String> bash, boolean fullHostEnv, Supplier<Map<String, String>> hostEnv) {
        this.python = python;
        this.bash = bash;
        this.fullHostEnv = fullHostEnv;
        this.hostEnv = hostEnv;
    }

    /** 这个执行器起的子进程是不是继承宿主的全部环境 */
    public boolean inheritsFullHostEnv() { return fullHostEnv; }

    /**
     * 执行一次。参数须已通过 {@link ScriptToolDeclaration#validate}；调用方负责信任复核与确认。
     *
     * @throws IOException 运行时缺失、进程起不来、临时文件写不了
     * @throws InterruptedException 等待期间线程被中断（子进程树已清理后再抛）
     */
    public Outcome run(ScriptToolDeclaration d, JsonObject args, Workspace workspace, Path tmpDir)
            throws IOException, InterruptedException {
        Path dir = tmpDir == null ? Paths.get(System.getProperty("java.io.tmpdir"))
                : tmpDir.toAbsolutePath().normalize();
        Files.createDirectories(dir);
        Path input = Files.createTempFile(dir, "script-input-", ".json");
        Path wrapper = null;
        try {
            Files.write(input, args.toString().getBytes(StandardCharsets.UTF_8));
            Launch launch = launch(d, input.toString(), dir);
            wrapper = launch.wrapper;
            ProcessBuilder pb = launch.builder;
            pb.directory(workingDirectory(workspace).toFile());
            pb.redirectErrorStream(false);
            Map<String, String> env = pb.environment();
            env.put("MINION_INPUT_JSON", input.toString());
            env.put("MINION_ENTRY", d.entry.toString());
            env.put("MINION_PLUGIN_DIR", d.dir.toString());
            env.put("MINION_WORKSPACE", workspace.workDir());
            return await(d, pb.start(), tmpDir);
        } finally {
            Files.deleteIfExists(input);
            if (wrapper != null) Files.deleteIfExists(wrapper);
        }
    }

    /**
     * WP15 第 4 条（2026-12-17 审计修复第四批）：脚本的工作目录固定在批准的工作区里。会话的当前目录在工作区内就用它（和 Bash 一样跟着 cd）；
     * 不在里面（工作区根目录刚被改掉、当前目录是通到工作区外面的链接）就退回工作区根目录——不把脚本放到批准范围之外起。
     * 这是执行器这一层能强制的唯一一条路径约束：脚本以当前用户的全部权限运行，读写别的路径、联网这里拦不住（没有 OS 沙箱），批准材料里照实写明。
     */
    static Path workingDirectory(Workspace workspace) {
        Path cwd = workspace.cwd();
        return PathsGuard.inside(workspace.workDir(), cwd) ? cwd
                : Paths.get(workspace.workDir()).toAbsolutePath().normalize();
    }

    private static final class Launch {
        final ProcessBuilder builder;
        final Path wrapper;
        Launch(ProcessBuilder builder, Path wrapper) { this.builder = builder; this.wrapper = wrapper; }
    }

    /** 按声明的运行时拼命令行；路径里有空格、中文也不经过任何 shell 的引号规则 */
    private Launch launch(ScriptToolDeclaration d, String input, Path tmpDir) throws IOException {
        String entry = d.entry.toString();
        ProcessBuilder pb;
        Path wrapper = null;
        Path pythonExe = null;
        if ("python".equals(d.runtime)) {
            Path exe = python == null ? null : python.resolve();
            if (exe == null) throw new IOException(PythonRuntime.notFoundMessage());
            // -B：不写字节码缓存。脚本目录里出现 __pycache__ / .pyc 这份声明就不可信了（PluginPackageVerifier 那一套口径），
            // 自己起进程时就不能往里写（2026-12-09 审计 P0-2）
            pb = new ProcessBuilder(exe.toString(), "-B", "-X", "utf8", "-u", entry, input);
            pythonExe = exe;
        } else if ("bash".equals(d.runtime)) {
            String bashExe = bash == null ? null : bash.get();
            if (bashExe == null)
                throw new IOException("未找到 Git Bash：runtime=bash 的脚本工具需要它（重装 Git，或改用别的运行时）");
            pb = new ProcessBuilder(bashExe, slash(entry), slash(input));
        } else if ("powershell".equals(d.runtime)) {
            pb = new ProcessBuilder(powershell(), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-Command", POWERSHELL_WRAPPER);
        } else {
            if (entry.toLowerCase(Locale.ROOT).endsWith(".exe")) {
                pb = new ProcessBuilder(entry, input);
            } else {
                wrapper = Files.createTempFile(tmpDir, "script-tool-", ".cmd");
                Files.write(wrapper, CMD_WRAPPER.getBytes(StandardCharsets.US_ASCII));
                pb = new ProcessBuilder(comspec(), "/d", "/c", wrapper.toString());
            }
        }
        prepareEnvironment(pb, d);   // WP15：先定好子进程的环境，再补 Python 自己的那几项（Conda 的 DLL 目录要接在定好的 PATH 前面）
        // WP16：声明读取的插件用户配置到这里才变成值——只加进子进程的环境，不进命令行、日志和信任材料
        pb.environment().putAll(d.configEnv());
        // WP16 第 5 条：插件声明了数据目录时，路径经 MINION_PLUGIN_DATA 交给脚本（和 MINION_PLUGIN_DIR 一样只在子进程的环境里）
        if (d.pluginData != null) pb.environment().put(PluginDataStore.ENV, d.pluginData.toString());
        if (pythonExe != null) PythonRuntime.prepareEnvironment(pb, pythonExe);
        // 评测子进程里：配置覆盖项（可能有明文 model.key）不交给脚本工具起的进程（2026-12-10 复核）
        com.minion.core.config.ConfigOverrides.hideFromChildren(pb);
        return new Launch(pb, wrapper);
    }

    /** WP15：子进程的环境从这里定。默认从零搭——只带系统基础项和声明里写明的变量；
     *  fullHostEnv=true 是 WP15 之前的做法：宿主有什么就带什么（宿主环境取自 {@link #hostEnv}，测试里换成带假密钥的） */
    private void prepareEnvironment(ProcessBuilder pb, ScriptToolDeclaration d) {
        Map<String, String> host = hostEnv.get();
        Map<String, String> base = fullHostEnv ? host : ScriptToolEnvironment.visible(host, d);
        pb.environment().clear();
        pb.environment().putAll(base);
    }

    private static Outcome await(ScriptToolDeclaration d, Process process, Path tmpDir)
            throws IOException, InterruptedException {
        ProcessCleanup.track(process);
        final TruncatedOutput out = TruncatedOutput.open(tmpDir, "script-tool");
        // 结果交不回去的路径（被中断、等待期间出错）以前不关输出：落盘文件的 writer 一直开着、文件也留在会话临时目录里
        //（2026-12-09 审计 P1 #13）。现在一律在 finally 里收尾：交得回去就留着文件给 Read，交不回去就关掉并删掉
        boolean returned = false;
        try {
            final StringBuilder err = new StringBuilder();
            Thread stdout = reader(process.getInputStream(), false, out, err, "minion-script-out");
            Thread stderr = reader(process.getErrorStream(), true, out, err, "minion-script-err");
            stdout.start();
            stderr.start();
            Outcome o = new Outcome();
            boolean finished;
            try {
                finished = process.waitFor(d.timeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException cancelled) {
                ProcessCleanup.terminate(process);
                ProcessCleanup.release(process);
                joinQuietly(stdout, 2000);
                joinQuietly(stderr, 2000);
                Thread.currentThread().interrupt();   // waitFor 抛出时已清掉中断标志：清理完再置回去，调用方照取消处理
                throw cancelled;
            }
            if (finished) o.exitCode = process.exitValue();
            else {
                o.timedOut = true;
                ProcessCleanup.terminate(process);   // 整棵进程树
                process.waitFor(5, TimeUnit.SECONDS);
            }
            // 进程已经结束：关掉它的 Job，脚本留在后台的子孙进程一并结束，输出管道随之关闭
            ProcessCleanup.release(process);
            joinQuietly(stdout, 5000);
            joinQuietly(stderr, 5000);
            if (stdout.isAlive() || stderr.isAlive()) {   // 宿主不允许嵌套 Job 时子孙进程可能还占着管道：再收一次
                ProcessCleanup.terminate(process);
                joinQuietly(stdout, 2000);
                joinQuietly(stderr, 2000);
            }
            out.close();
            o.stdout = out.finish();
            o.stderr = err.toString().trim();
            readReceipt(o);
            returned = true;
            return o;
        } finally {
            ProcessCleanup.release(process);   // 超时分支的 waitFor 再被中断时，上面那行 release 走不到
            out.close();
            if (!returned) out.discard();
        }
    }

    private static Thread reader(InputStream in, boolean isError, TruncatedOutput out, StringBuilder err, String name) {
        Thread t = new Thread(() -> {
            ToolOutput.Stream live = ToolOutput.stream();
            try (BufferedInputStream bin = new BufferedInputStream(in)) {
                Charset cs = detect(bin);
                BufferedReader br = new BufferedReader(new InputStreamReader(bin, cs));
                char[] buffer = new char[4096];
                int n;
                while ((n = br.read(buffer)) >= 0) {
                    String chunk = new String(buffer, 0, n);
                    if (isError) {
                        synchronized (err) {
                            int keep = Math.min(n, Math.max(0, MAX_STDERR_CHARS - err.length()));
                            err.append(chunk, 0, keep);
                        }
                    } else out.append(chunk);
                    live.emit(chunk, isError);
                }
            } catch (IOException ignored) {
            } catch (RuntimeException unexpected) {
                System.err.println("[minion] 脚本工具输出读取线程异常退出: " + unexpected);
            } finally {
                live.flush();
            }
        }, name);
        t.setDaemon(true);
        return t;
    }

    /** 输出编码探测：开头一段按严格 UTF-8 解得通就是 UTF-8（python / powershell / bash 的输出都是），
     *  否则按中文 Windows 的控制台代码页 GBK 解（cmd / bat 脚本的 echo）。纯 ASCII 两种解法结果相同。 */
    static Charset detect(BufferedInputStream bin) throws IOException {
        bin.mark(PROBE_BYTES);
        byte[] probe = new byte[PROBE_BYTES];
        int n = bin.read(probe);
        while (n >= 0 && n < probe.length) {
            int available = bin.available();
            if (available <= 0) break;
            int more = bin.read(probe, n, Math.min(available, probe.length - n));
            if (more <= 0) break;
            n += more;
        }
        bin.reset();
        return looksUtf8(probe, Math.max(0, n)) ? StandardCharsets.UTF_8 : Charset.forName("GBK");
    }

    private static boolean looksUtf8(byte[] bytes, int n) {
        if (decodes(bytes, 0, n)) return true;
        if (n < 4) return false;
        // 探测段的末尾可能正好切在多字节字符中间：找到最后一个起始字节，序列不完整就截到它之前再试
        int lead = -1;
        for (int i = n - 1; i >= n - 4; i--) if ((bytes[i] & 0xC0) != 0x80) { lead = i; break; }
        if (lead < 0) return false;
        int first = bytes[lead] & 0xFF;
        int expected = (first & 0xE0) == 0xC0 ? 2 : (first & 0xF0) == 0xE0 ? 3 : (first & 0xF8) == 0xF0 ? 4 : 1;
        if (lead + expected <= n) return false;   // 最后一个序列是完整的：解不通不是截断造成的
        return decodes(bytes, 0, lead);
    }

    private static boolean decodes(byte[] bytes, int offset, int length) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, length));
            return true;
        } catch (CharacterCodingException notUtf8) {
            return false;
        }
    }

    /** stdout 是约定 JSON 回执时拆开它：ok / output / error / artifacts */
    private static void readReceipt(Outcome o) {
        String text = o.stdout.trim();
        if (!text.startsWith("{")) return;
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(text);
        } catch (RuntimeException notJson) {
            return;   // 不是回执：按纯文本处理
        }
        if (!parsed.isJsonObject()) return;
        JsonObject receipt = parsed.getAsJsonObject();
        if (!receipt.has("ok") || !receipt.get("ok").isJsonPrimitive() || !receipt.get("ok").getAsJsonPrimitive().isBoolean())
            return;
        o.receipt = true;
        o.receiptOk = receipt.get("ok").getAsBoolean();
        String output = string(receipt, "output");
        if (output != null) o.stdout = output;
        String error = string(receipt, "error");
        if (error != null && !error.trim().isEmpty())
            o.stderr = o.stderr.isEmpty() ? error.trim() : error.trim() + "\n" + o.stderr;
        if (!receipt.has("artifacts") || !receipt.get("artifacts").isJsonArray()) return;
        for (JsonElement item : receipt.getAsJsonArray("artifacts")) {
            if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString())
                o.artifacts.add(new ToolResult.Artifact(item.getAsString(), ""));
            else if (item.isJsonObject()) {
                String path = string(item.getAsJsonObject(), "path");
                if (path != null) o.artifacts.add(new ToolResult.Artifact(path, string(item.getAsJsonObject(), "title")));
            }
        }
    }

    private static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    private static void joinQuietly(Thread thread, long millis) {
        try {
            thread.join(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String slash(String windowsPath) { return windowsPath.replace('\\', '/'); }

    private static String comspec() {
        String value = System.getenv("ComSpec");
        return value == null || value.trim().isEmpty() ? "cmd.exe" : value.trim();
    }

    private static String powershell() {
        String root = System.getenv("SystemRoot");
        Path full = Paths.get(root == null ? "C:\\Windows" : root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        return Files.isRegularFile(full) ? full.toString() : "powershell";
    }
}
