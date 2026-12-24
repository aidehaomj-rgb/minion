package com.minion.core.tools;

import com.google.gson.JsonObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 命令执行：工作路径内、默认超时 120s、输出头尾截断（头 18k + 尾 12k，超限落盘）。危险命令需确认。 */
public class BashTool implements Tool {

    public static final int DEFAULT_TIMEOUT = 120;
    /** §3.2 超时上限（bash.maxTimeout 秒，默认 600=600000ms） */
    public static final int MAX_TIMEOUT = 600;
    /** 命令进程已退出后，给输出读取线程收尾的时间：正常几毫秒就读完，超了说明有后台子进程占着管道 */
    private static final long READER_GRACE_MILLIS = 300;
    /** 命令已结束但管道仍被孤儿占着：组杀重试的总窗口 / 每次杀完等管道关闭的时间（见 reapOrphans） */
    private static final long ORPHAN_WINDOW_MILLIS = 3000;
    private static final long ORPHAN_RETRY_MILLIS = 300;

    // 纯 cd 命令识别：整命令只有 cd [dir]，不含 && / | 等复合语法
    private static final Pattern CD_PATTERN =
            Pattern.compile("^cd(?:[ \\t]+(\\S+))?[ \\t]*$");
    // Only a single, unquoted command without shell expansions, redirects or
    // separators qualifies. Python, rg (--pre), find (-exec), scripts and pipes
    // remain potentially mutating even when they look like a query.
    private static final Pattern SIMPLE_READ_ARGS =
            Pattern.compile("[\\p{L}\\p{N}_./:\\-+,= \\t]+");
    private static final List<String> SIMPLE_READ_COMMANDS = Arrays.asList(
            "pwd", "ls", "dir", "cat", "head", "tail", "wc", "stat", "grep", "echo", "true", "false");

    public static boolean provablyReadOnly(String command) {
        if (command == null) return false;
        String trimmed = command.trim();
        if (trimmed.isEmpty() || !SIMPLE_READ_ARGS.matcher(trimmed).matches()) return false;
        String name = trimmed.split("[ \\t]+", 2)[0];
        return SIMPLE_READ_COMMANDS.contains(name);
    }

    private final Workspace workspace;
    /** 会话临时目录（jarDir/.session/tmp/<sessionId>；null = 落盘降级为纯内存截断） */
    private final Path tmpDir;
    /** 可空：bash.analyzer.enabled / bash.readonlyCommands 配置来源 */
    private final com.minion.core.config.Config config;

    public BashTool(Workspace workspace) { this(workspace, null, null); }

    public BashTool(Workspace workspace, Path tmpDir) { this(workspace, tmpDir, null); }

    /** config 供 bash.analyzer.enabled 与 bash.readonlyCommands 读取（null = 分析器默认启用） */
    public BashTool(Workspace workspace, Path tmpDir, com.minion.core.config.Config config) {
        this.workspace = workspace;
        this.tmpDir = tmpDir;
        this.config = config;
    }

    @Override
    public String name() { return "Bash"; }

    /** §2.1/§2.2：按命令分析结果判定——可证明只读才并行；写入、未知参数、解析失败一律 false（fail-closed） */
    @Override
    public boolean isReadOnly(com.google.gson.JsonObject args) {
        return args != null && args.has("command") && !args.get("command").isJsonNull()
                && provablyReadOnly(args.get("command").getAsString());
    }

    @Override
    public boolean isConcurrencySafe(com.google.gson.JsonObject args) { return isReadOnly(args); }

    @Override
    public String description() {
        // 2026-11-29 用户实测：模型把整页 HTML 压成一行再用 grep 的 .{0,N} 抠上下文，一条 45～120 秒，
        // 占了一次搜索任务一半以上的时间（Git Bash 的 grep 在 UTF-8 环境下走慢路径，同一条命令快慢差 55 倍）。
        // 不能全局改 shell 环境（中文文件名会变成问号），改为直接告诉模型该用哪个工具
        return "在工作目录执行 shell 命令（默认超时120秒）。只有查看类命令免确认（ls/cat/grep/git status 等只读命令），"
                + "其余命令、联网或装包、改系统设置都会弹确认卡等用户点允许；需要确认的命令集中一次发，不要拆成很多条。"
                + "打开网页不得用 start、Start-Process、chrome.exe 等重复拉起；"
                + "有 Browser 工具时用 Browser(open)，否则用 OpenUrl 且每个 URL 只执行一次。"
                + "读网页内容用 WebFetch（已转成带链接的纯文本）；解析 HTML/JSON/超长行文件用 Python 工具"
                + "——把文件压成一行再用 grep 的 .{0,N} 抠上下文，UTF-8 环境下几百 KB 就要跑几十秒。"
                // 2026-12-11 实测：36MB 中文文件 随包 rg 0.058s vs bash grep 0.368s（快 6.3 倍且中文不乱码）；
                // bash grep 在 UTF-8 下走慢路径是已知问题，Grep 工具走随包 rg.exe 时不受影响。
                + "在文件里搜索内容/正则优先用 Grep 工具（随包 rg，比 bash grep 快数倍且中文正确），"
                + "不要用 Bash 跑 grep/rg/find 搜文件——那条命令还要额外吃一次 shell 启动开销。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = SchemaGenerator.objectSchema("执行 shell 命令",
                new String[]{"command", "timeoutSeconds", "description", "run_in_background", "sandbox"},
                new String[]{"command"});
        JsonObject bg = new JsonObject();
        bg.addProperty("type", "boolean");
        bg.addProperty("description", "true=立即返回后台任务 id（用 TaskOutput 取增量输出/TaskStop 终止）");
        schema.getAsJsonObject("properties").add("run_in_background", bg);
        JsonObject sandbox = new JsonObject();
        sandbox.addProperty("type", "boolean");
        sandbox.addProperty("description", "本机不支持 OS 沙箱：true 会在执行前直接报错");
        schema.getAsJsonObject("properties").add("sandbox", sandbox);
        return schema;
    }

    /** §3.2 后台执行委托（SessionManager 装配时注入会话 ProcessTool；null=未接线走前台） */
    private volatile com.minion.core.tools.dev.ProcessTool background;

    /** 根循环工具线程登记的前台命令作用域（值为主循环 AgentLoop 实例；子 Agent 直接调工具、! 直执均不带此标记，
     *  保证引导硬打断只杀主根循环的前台 shell，不误杀子 Agent 或其它来源的 shell）。 */
    private static final ThreadLocal<Object> FOREGROUND_SCOPE = new ThreadLocal<Object>();
    private static final java.util.concurrent.ThreadPoolExecutor FOREGROUND_CANCELLATIONS =
            new java.util.concurrent.ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<Runnable>(128),
                    r -> { Thread t = new Thread(r, "minion-bash-steer-cancel"); t.setDaemon(true); return t; },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private final java.util.Map<Object, java.util.List<ActiveShell>> activeForegroundShells =
            new java.util.HashMap<Object, java.util.List<ActiveShell>>();

    private static final class ActiveShell {
        final Process process;
        volatile int pid = -1;
        ActiveShell(Process process) { this.process = process; }
    }

    public static void enterForegroundScope(Object scope) {
        if (scope == null) FOREGROUND_SCOPE.remove();
        else FOREGROUND_SCOPE.set(scope);
    }

    public static void exitForegroundScope() { FOREGROUND_SCOPE.remove(); }

    private ActiveShell trackForegroundShell(Process process) {
        Object scope = FOREGROUND_SCOPE.get();
        if (scope == null) return null;
        ActiveShell tracked = new ActiveShell(process);
        synchronized (activeForegroundShells) {
            java.util.List<ActiveShell> list = activeForegroundShells.get(scope);
            if (list == null) { list = new java.util.ArrayList<ActiveShell>(); activeForegroundShells.put(scope, list); }
            list.add(tracked);
        }
        return tracked;
    }

    private void untrackForegroundShell(ActiveShell tracked) {
        if (tracked == null) return;
        synchronized (activeForegroundShells) {
            for (java.util.Iterator<java.util.Map.Entry<Object, java.util.List<ActiveShell>>> it =
                         activeForegroundShells.entrySet().iterator(); it.hasNext(); ) {
                java.util.List<ActiveShell> list = it.next().getValue();
                list.remove(tracked);
                if (list.isEmpty()) it.remove();
            }
        }
    }

    /** 指定作用域当前在册的前台 shell 数（诊断与测试核对作用域隔离用，不做任何取消动作）。 */
    public int activeForegroundCount(Object scope) {
        if (scope == null) return 0;
        synchronized (activeForegroundShells) {
            java.util.List<ActiveShell> list = activeForegroundShells.get(scope);
            int n = 0;
            if (list != null) for (ActiveShell s : list) if (s.process.isAlive()) n++;
            return n;
        }
    }

    /**
     * 运行中引导硬打断：在后台守护线程上按 MSYS 进程组 / Windows Job / taskkill 强杀本根循环正在跑的前台 shell 进程树。
     * 不阻塞调用方（可能是 JavaFX UI 线程）；不依赖工作线程响应 interrupt。
     */
    public int cancelForegroundForScope(final Object scope, final String reason) {
        if (scope == null) return 0;
        final java.util.List<ActiveShell> victims = new java.util.ArrayList<ActiveShell>();
        synchronized (activeForegroundShells) {
            java.util.List<ActiveShell> list = activeForegroundShells.get(scope);
            if (list != null) for (ActiveShell s : list) if (s.process.isAlive()) victims.add(s);
        }
        if (victims.isEmpty()) return 0;
        try {
            FOREGROUND_CANCELLATIONS.execute(new Runnable() {
                @Override public void run() {
                    for (ActiveShell s : victims) if (s.process.isAlive()) killTree(s.process, s.pid);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            for (ActiveShell s : victims) try { s.process.destroyForcibly(); } catch (Exception ignored) { }
        }
        return victims.size();
    }

    public void setBackgroundRunner(com.minion.core.tools.dev.ProcessTool processTool) {
        this.background = processTool;
    }

    @Override
    public boolean isHighRisk(JsonObject args) {
        if (args==null||!args.has("command")) return false;
        if(!args.get("command").isJsonPrimitive())return true;
        String command;
        try{command=args.get("command").getAsString();}catch(RuntimeException malformed){return true;}
        boolean highRisk;
        if (config != null && !config.bashAnalyzerEnabled())highRisk=DangerousCommands.isDangerous(command);
        else {
            com.minion.core.security.bash.BashCommandAnalyzer.Analysis a = analyzer().analyze(command);
            highRisk=DangerousCommands.isDangerous(command)||a.asks()
                    ||(!a.readOnly&&!com.minion.core.tools.confirm.ConfirmGate.isNonInteractive());
        }
        if(highRisk)return true;
        return System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("win")
                &&windowsAnalyzerRisk(command,findGitBash()==null);
    }
    static boolean windowsAnalyzerRisk(String command,boolean cmdFallback) {
        String lower=command.toLowerCase(Locale.ROOT);
        boolean cmd=cmdFallback||lower.contains("cmd /c")||lower.contains("cmd.exe");
        boolean ps=lower.contains("powershell")||lower.contains("pwsh");
        if(cmd&&new com.minion.core.security.cmd.CmdCommandAnalyzer().analyze(command).dangerous)return true;
        return ps&&new com.minion.core.security.powershell.PowerShellCommandAnalyzer().analyze(command).dangerous;
    }

    private com.minion.core.security.bash.BashCommandAnalyzer analyzer;
    private com.minion.core.security.bash.BashCommandAnalyzer analyzer() {
        if (analyzer == null) {
            String raw = config == null ? "" : config.get("bash.readonlyCommands", "");
            String[] extra = raw.trim().isEmpty() ? new String[0] : raw.trim().split("[,; \\t]+");
            analyzer = new com.minion.core.security.bash.BashCommandAnalyzer(extra);
        }
        return analyzer;
    }

    @Override
    public ToolResult execute(JsonObject args) throws Exception {
        String command = args.has("command") ? args.get("command").getAsString() : "";
        if (command.isEmpty()) return ToolResult.errorWithoutSideEffects("缺少 command 参数");
        // §3.2：sandbox=true 明确拒绝（Win7 无 OS 沙箱）；省略时按普通权限流程，不静默忽略安全参数
        if (args.has("sandbox") && !args.get("sandbox").isJsonNull()
                && "true".equalsIgnoreCase(args.get("sandbox").getAsString()))
            return ToolResult.errorWithoutSideEffects("本机（Windows 7）不支持 OS 级沙箱，sandbox=true 已拒绝执行；"
                    + "请去掉 sandbox 参数按普通权限流程执行（危险命令会走确认）");
        // §3.2 run_in_background：委托会话后台进程机制（唯一真源：ProcessTool 账本/输出/取消围栏）
        if (args.has("run_in_background") && !args.get("run_in_background").isJsonNull()
                && "true".equalsIgnoreCase(args.get("run_in_background").getAsString())) {
            com.minion.core.tools.dev.ProcessTool process = background;
            if (process == null)
                return ToolResult.errorWithoutSideEffects("后台执行未接线；请直接使用 Process 工具 start");
            JsonObject start = new JsonObject();
            start.addProperty("action", "start");
            start.addProperty("command", command);
            return process.execute(start);
        }
        final int timeout;
        try {
            timeout = args.has("timeoutSeconds") ? args.get("timeoutSeconds").getAsInt() : DEFAULT_TIMEOUT;
        } catch (NumberFormatException e) {
            return ToolResult.errorWithoutSideEffects("参数 timeoutSeconds 格式错误: " + e.getMessage());
        }
        if (timeout < 1) return ToolResult.errorWithoutSideEffects("timeoutSeconds 非法: " + timeout);
        if (timeout > MAX_TIMEOUT)
            return ToolResult.errorWithoutSideEffects("timeoutSeconds 超过上限 " + MAX_TIMEOUT
                    + "s（bash.maxTimeout）；长时间任务请用 run_in_background 或 Process 工具");

        // 纯 cd 命令直接改会话级 cwd（跨命令持久化）；复合命令（含 && 等）走 shell 原样执行
        String trimmed = command.trim();
        Matcher cdM = CD_PATTERN.matcher(trimmed);
        if (cdM.matches()) {
            Path target = workspace.cd(cdM.group(1));
            if (target == null) {
                return ToolResult.errorWithoutSideEffects("cd 失败: 目录不存在或在工作路径之外(cd 仅限工作区内),当前目录: " + workspace.cwd());
            }
            return ToolResult.success("当前目录: " + target);
        }

        // pid 探针文件：bash 启动时把自身 pid（$$）写进来，超时后据此按进程组清杀
        File pidFile = File.createTempFile("minion-pid", ".tmp");
        pidFile.deleteOnExit();
        // 命令脚本：探针 + 用户命令写入临时脚本再执行。不能用 bash -c 内嵌探针——
        // JDK8 Windows ProcessBuilder 不转义 -c 参数中的双引号，命令行会被拆碎（已实测）
        File scriptFile = File.createTempFile("minion-cmd", ".sh");
        scriptFile.deleteOnExit();
        Files.write(scriptFile.toPath(), probe(command, pidFile).getBytes(StandardCharsets.UTF_8));
        List<String> cmd = buildShellCommand(command, scriptFile);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workspace.cwd().toFile());
        pb.redirectErrorStream(true);
        // 命令可能跑插件里的 Python 脚本（技能让模型执行自己的脚本）：Python 不写字节码缓存
        // （2026-12-09 审计 P0-2，见 PythonRuntime.NO_BYTECODE_ENV——插件目录里出现 __pycache__ 整个插件就不装载了）
        com.minion.core.tools.python.PythonRuntime.noBytecode(pb);
        // 评测子进程里：配置覆盖项（可能有明文 model.key）不交给命令起的进程——评测跑在 bypassPermissions 下，
        // 用例里一句 echo %MINION_CONFIG% 就读走了（2026-12-10 复核）
        com.minion.core.config.ConfigOverrides.hideFromChildren(pb);
        long start = System.currentTimeMillis();
        final Process process = pb.start();
        final ActiveShell trackedShell = trackForegroundShell(process);
        ProcessCleanup.track(process); // 原生孙进程也纳入取消/超时清理；宿主禁止嵌套 Job 时沿用既有组杀。
        final TruncatedOutput out;
        boolean finished = false;
        boolean interrupted = false;
        int exitCode = -1;
        try {
        out = TruncatedOutput.open(tmpDir, "bash");

        Thread reader = new Thread(() -> {
            ToolOutput.Stream live = ToolOutput.stream();
            try {
                // 探测输出编码：Git Bash 输出 UTF-8，cmd /c 输出 GBK，混用硬解码会乱码
                BufferedInputStream bin = new BufferedInputStream(process.getInputStream());
                Charset cs = detectCharset(bin);
                BufferedReader br = new BufferedReader(new InputStreamReader(bin, cs));
                String line;
                while ((line = br.readLine()) != null) {
                    out.append(line);
                    out.append("\n");
                    live.emit(line + "\n", false);
                }
            } catch (IOException ignored) {
            } catch (RuntimeException unexpected) {
                // append/落盘意外异常不静默吞掉：留一行 stderr 便于排查截断文件
                System.err.println("[minion] bash 输出读取线程异常退出: " + unexpected);
            } finally {
                live.flush();
                out.close();   // 确保 join 后落盘文件内容完整可见
            }
        }, "minion-bash-reader");
        reader.setDaemon(true); // 双保险：子进程万一杀不掉（管道不 EOF），也不拖住 JVM 退出（关窗残留根因之一）
        reader.start();

        // bash 启动后立即把 pid 读入内存（轮询等探针写入，一般毫秒级完成）：
        // killTree 依赖探针文件在 e2e 关闭场景会被提前删除（实测 join 等待期间文件
        // 丢失 → readPid=-1 → 组杀跳过 → 孤儿逃逸），必须用内存 pid 兜底组杀
        final int bashPid = isWindows() && findGitBash() == null ? -1 : awaitPid(pidFile);
        if (trackedShell != null) trackedShell.pid = bashPid;

        // 超时判定：单线程 waitFor(timeout) 权威判定，返回 false 即截止时进程仍存活，
        // 保证"命令超时"报告必然对应真实超时。旧实现用 killer 线程 isAlive() + 共享
        // boolean[]：跨线程无 happens-before，且未收割的残留进程会让 isAlive 误判。
        // 中断（退出清理 shutdownNow）视同截止：同样走进程树清理，绝不留下孤儿子进程——
        // 旧实现 waitFor 抛 InterruptedException 直接上抛，killTree 不执行，bash 子进程
        // 变孤儿继续运行（占 CPU），reader 线程阻塞读管道拖住 JVM 无法退出（关窗残留根因）
        try {
            finished = process.waitFor(timeout, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (finished) {
            exitCode = process.exitValue();
        } else {
            // 进程树强杀：只杀直接子进程（destroyForcibly）会留下持有 stdout 管道的孤儿
            // 孙进程——reader 的 join 被拖满（实测 +5s），进程本身还继续跑（如 find /）
            killTree(process, bashPid);
            try {
                process.waitFor();
            } catch (InterruptedException e) {
                interrupted = true; // 清理等待再被中断：killTree 已尽力，不再等
            }
            if (!interrupted) exitCode = process.exitValue();
        }
        // 进程已退出时 reader 几毫秒就能把剩下的输出读完；读完不了只可能是后台子进程还占着 stdout 管道
        //（如 `(sleep 30 &)`），等满 5 秒也只是在等它——先组杀再收尾，命令不再白等 5 秒。
        // 超时路径的组杀已经做过，这里照旧给 reader 最多 5 秒把输出读完。
        try {
            reader.join(finished ? READER_GRACE_MILLIS : 5000);
        } catch (InterruptedException e) {
            interrupted = true; // reader 已 daemon，不等也不阻塞 JVM 退出
        }
        // 命令进程已退出（或超时路径已组杀）但 reader 仍在读 → 有子进程持有 stdout 管道（trap 'wait' EXIT 管不到的
        // 后台任务，如 `(sleep 30 &)`）。一次组杀不一定杀得中：有界窗口内重试到管道真正关闭，见 reapOrphans。
        // 被中断（退出清理）时也至少杀这一次，绝不留下孤儿
        if (reader.isAlive()) {
            reapOrphans(() -> killTree(process, bashPid), reader, ORPHAN_WINDOW_MILLIS, ORPHAN_RETRY_MILLIS);
            if (Thread.currentThread().isInterrupted()) interrupted = true;
        }
        } finally {
            untrackForegroundShell(trackedShell);
            scriptFile.delete();
            pidFile.delete(); // 正常完成路径清理探针文件（超时路径在 killTree 内已删）
            ProcessCleanup.release(process); // 正常退出或异常均关闭 Job，并清理仍持有管道的后代。
        }
        if (interrupted) {
            Thread.currentThread().interrupt(); // 恢复中断位：上层（AgentLoop/会话池）依赖它感知退出
            throw new InterruptedException("Bash 执行被中断（已清理子进程）: " + command);
        }
        if (!finished) {
            // 诊断字段：实际耗时 + 退出码（退出码 0 = 命令实际已自然完成，属假超时）
            long elapsedSec = (System.currentTimeMillis() - start) / 1000;
            return ToolResult.error("命令超时（" + timeout + "s），已终止: " + command
                    + "（实际耗时 " + elapsedSec + "s，退出码 " + exitCode + "）\n"
                    + out.finish());
        }
        if (exitCode != 0) {
            return ToolResult.error("exit code " + exitCode + "（命令失败，输出如下）\n"
                    + out.finish());
        }
        return ToolResult.success(out.finish());
    }

    /** 构造命令。Windows 优先 Git Bash，否则 cmd /c；Unix 用 setsid + /bin/sh。
     *  Git Bash / Unix 分支执行命令脚本（内含 pid 探针）：bash 把自身 pid（$$，
     *  MSYS 下即 Windows pid）写入探针文件，超时后 Java 据此按进程组整体清杀——
     *  原生 JVM spawn 的 MSYS bash 自成进程组（已实测），Unix 靠 setsid 使其成为组长。
     *  cmd /c 分支无探针，超时只能杀直接子进程（降级） */
    private static List<String> buildShellCommand(String command, File scriptFile) {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            String bash = findGitBash();
            if (bash != null) return Arrays.asList(bash, scriptFile.getAbsolutePath());
            return Arrays.asList("cmd", "/c", command);
        }
        // setsid 使命令成为独立进程组组长：超时 kill 才能按进程组整体清杀（kill -9 -pid），
        // 否则孙进程会成为孤儿。命令输出走管道，脱离控制终端无副作用
        return Arrays.asList("setsid", "/bin/sh", scriptFile.getAbsolutePath());
    }

    /** 命令脚本内容：bash 先注册 EXIT trap 等待所有后台任务，再写 pid 到探针文件，
     *  最后执行用户命令。文件路径加引号防空格；脚本内容走文件不进 stdout，不污染命令输出。
     *  trap 'wait' EXIT：bash 退出前（含 exit 语句）等待全部后台子进程结束——`sleep 30 &`
     *  这类后台任务不会在 bash 退出后成孤儿（孤儿持有 stdout 管道拖住 reader、进程残留
     *  占资源，实测：bash 退出后组杀失效，必须让 bash 保持存活直到任务完成或超时组杀） */
    private String probe(String command, File pidFile) {
        // §3.3 shell 快照（bash.snapshot.enabled 默认 false）：新 shell 先 source 快照
        // 恢复 函数/shopt/set/alias/PATH；快照缺失/损坏静默跳过（降级现状）
        String source = "";
        Path snapshot = shellSnapshot;
        if (snapshot != null && Files.isRegularFile(snapshot)) {
            String s = snapshot.toString().replace("\\", "/").replace("\"", "\\\"");
            source = ". \"" + s + "\" 2>/dev/null || true\n";
        }
        return "trap 'wait' EXIT\n"
                + source
                + "echo \"$$\" > \"" + pidFile.getAbsolutePath() + "\"\n"
                + command + "\n";
    }

    /** §3.3 会话快照文件（SessionManager 装配时按开关注入；null=不加载） */
    private volatile Path shellSnapshot;

    public void setShellSnapshot(Path snapshotFile) { this.shellSnapshot = snapshotFile; }

    /** 强杀整个进程树：按进程组整体杀（kill -9 -<pid>，负 pid = 进程组）。
     *  Windows 上 taskkill /T 因 MSYS fork 的 Windows 父链断裂找不到孙进程（已实测），
     *  必须用 MSYS 原生的组杀；直接 destroyForcibly 只杀直接子进程，持有 stdout 管道的
     *  孙进程会变孤儿继续运行 */
    private static void killTree(Process process, int pid) {
        if (pid > 0) {
            String[] cmd = null;
            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                String bash = findGitBash();
                if (bash != null) cmd = new String[]{bash, "-c", "kill -9 -" + pid};
            } else {
                cmd = new String[]{"kill", "-9", "--", "-" + pid};
            }
            if (cmd != null) {
                try {
                    Process k = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                    if (!k.waitFor(5, TimeUnit.SECONDS)) k.destroyForcibly();
                } catch (Exception ignored) { }
            }
            if (os.contains("win")) sweepGroupByPgid(pid);   // 组杀竞态兜底（组长已退出时 kill -PGID 报错逃逸）
        }
        ProcessCleanup.terminate(process); // Windows cmd 分支也清理整棵进程树。
    }

    /** 持有 stdout 管道的孤儿没杀干净时，在有界窗口内反复组杀，直到管道关闭（reader 结束）或窗口用尽。
     *  以前只杀一次再死等 3 秒：2026-12-02 全量回归 `(sleep 30 &)` 那条耗时 4396ms，组成正好是
     *  “基线 + 300ms 宽限 + 组杀 + join 等满 3000ms”，即组杀落空了一次、兜底扫尾又是空转（见 sweepGroupByPgid）；
     *  当时先断言耗时，孤儿有没有留下没被记下来。落空的原因没能在加压下复现（忠实复刻产品时序的探针 28 次、
     *  计时插桩 24 次全部杀中），所以这里不猜原因：管道没关就再杀。正常情况第一次就杀中，join 立刻返回，不比以前慢。 */
    static void reapOrphans(Runnable killStep, Thread reader, long windowMillis, long retryMillis) {
        long deadline = System.currentTimeMillis() + windowMillis;
        while (reader.isAlive()) {
            if (System.currentTimeMillis() >= deadline) return;
            killStep.run();
            try {
                reader.join(Math.max(1L, retryMillis));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // 清理等待被中断：killStep 已尽力，不再等
                return;
            }
        }
    }

    /** 兜底扫尾：ps -W 解析同 PGID 成员的 WINPID 并 taskkill（仅限本组，不误伤他人）。
     *  实测负载下 `(cmd &)` 的 bash 组长先退出，kill -9 -PGID 报 "No such process"
     *  而孤儿子进程逃逸——按 PGID 逐成员杀可覆盖该窗口。
     *  2026-12-03 修正：以前写的是 `ps -o pid,pgid,winpid -W`，Git for Windows 自带的 ps 不支持 -o
     *  （报 "unknown option -- o"，输出被静默丢弃），这条兜底从加上起一直是空转。默认长格式固定有
     *  PID PPID PGID WINPID 等列，这里按表头找列、不写死列号；ps / awk 用绝对路径，不依赖用户的 PATH。 */
    static void sweepGroupByPgid(int pgid) {
        try {
            String bash = findGitBash();
            if (bash == null) return;
            Process p = new ProcessBuilder(bash, "-c",
                    "/usr/bin/ps -W | /usr/bin/awk -v pg=PGID -v wp=WINPID -v g=" + pgid
                    + " 'NR == 1 { for (i = 1; i <= NF; i++) { if ($i == pg) p = i; if ($i == wp) w = i } next }"
                    + " p && w && $p == g { print $w }'")
                    .redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            try (java.io.InputStream in = p.getInputStream()) {
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            if (!p.waitFor(3, TimeUnit.SECONDS)) { p.destroyForcibly(); return; }
            for (String line : out.toString("UTF-8").split("\n")) {
                String winpid = line.trim();
                if (!winpid.matches("\\d+")) continue;
                try {
                    Process k = new ProcessBuilder("taskkill", "/F", "/PID", winpid)
                            .redirectErrorStream(true).start();
                    k.waitFor(3, TimeUnit.SECONDS);
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) {
            // 扫尾失败不阻断主清理路径
        }
    }

    /** 轮询读探针文件里的 shell pid（bash 启动后毫秒级写入）；3 秒内读不到返回 -1。
     *  bash 写的 pid 是执行脚本的最终 bash（MSYS 下即 Windows pid），组杀靠它。
     *  2026-12-11：轮询间隔由固定 50ms 改为 2ms 起、指数退避到 50ms 封顶。实测 bash 从启动到写出 pid
     *  约 100ms，固定 50ms 步长会让这条命令多等 0～50ms（平均 25ms）才发现 pid 已就绪。短命令（ls/pwd/
     *  git status 等总耗时 100ms 出头）这段空等是净损失；长命令的等待被 waitFor 吸收，收益为零。
     *  指数退避保证 pid 迟迟不出现时（极少见）总读取次数与原实现同量级，不放大磁盘压力。 */
    private static int awaitPid(File pidFile) {
        long end = System.currentTimeMillis() + 3000;
        long interval = 2;
        while (System.currentTimeMillis() < end) {
            int pid = readPid(pidFile);
            if (pid > 0) return pid;
            try {
                Thread.sleep(interval);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // 保留中断位：上层依赖它感知退出
                return readPid(pidFile);
            }
            if (interval < 50) interval = Math.min(50, interval * 2);
        }
        return -1;
    }

    /** 读探针文件里的 shell pid；文件缺失/内容非法/写入未完成返回 -1。
     *  2026-12-11：要求内容以换行结尾。探针用 echo "$$" 写出，内容必为 "<pid>\n"；轮询间隔调密后
     *  （见 awaitPid），读到"已 truncate 但只写了半截"的 pid（如把 12345 读成 123）会被 parseInt
     *  正常解析并拿去组杀，所以没有结尾换行一律按未就绪处理。仍只取首行，与原实现一致。 */
    private static int readPid(File pidFile) {
        try {
            byte[] raw = Files.readAllBytes(pidFile.toPath());
            if (raw.length == 0) return -1;
            char last = (char) (raw[raw.length - 1] & 0xFF);
            if (last != '\n' && last != '\r') return -1; // 写入未完成
            String text = new String(raw, StandardCharsets.UTF_8);
            int lineEnd = text.indexOf('\n');
            return Integer.parseInt((lineEnd >= 0 ? text.substring(0, lineEnd) : text).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /** 已解析的 bash 路径缓存（"" 表示已解析过但未找到）：每次执行都重新解析太浪费 */
    private static volatile String cachedBash;

    /** Git Bash 路径探测（/doctor 与组杀共用；null=未安装） */
    public static String findGitBashPublic() { return findGitBash(); }

    private static String findGitBash() {
        if (cachedBash != null) return cachedBash.isEmpty() ? null : cachedBash;
        String found = locateGitBash();
        cachedBash = found == null ? "" : found;
        return found;
    }

    private static String locateGitBash() {
        String[] candidates = {
                "C:\\Program Files\\Git\\bin\\bash.exe",
                "C:\\Program Files (x86)\\Git\\bin\\bash.exe"};
        for (String c : candidates) {
            if (new File(c).exists()) return c;
        }
        // Git 装在非标准位置（如 E:\javame\Git）时沿 PATH 查找 bash.exe。
        // 从 Git Bash 启动的 Java 收到 POSIX 格式 PATH（冒号分隔、/c/ 挂载点），
        // 从 cmd 启动则收到 Windows 格式（分号分隔），两种都要兼容。
        String path = System.getenv("PATH");
        if (path != null) {
            String sep = path.indexOf(';') >= 0 ? ";" : ":";
            for (String dir : path.split(java.util.regex.Pattern.quote(sep))) {
                if (dir.trim().isEmpty()) continue;
                File bash = new File(toWindowsPath(dir.trim()), "bash.exe");
                if (bash.isFile() && !isWslLauncher(bash.getAbsolutePath())) return bash.getAbsolutePath();
            }
        }
        // 最后兜底：读注册表定位 Git 安装目录（双击 .bat 启动时 PATH 只有注册表项，
        // 前两步会落空）。新版 Git 写 GitForWindows\InstallPath，老版本（Inno Setup）
        // 写 Uninstall\Git_is1\InstallLocation。
        String reg = regQuery("HKLM\\SOFTWARE\\GitForWindows", "InstallPath");
        if (reg == null) reg = regQuery("HKCU\\SOFTWARE\\GitForWindows", "InstallPath");
        if (reg == null) reg = regQuery(
                "HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Git_is1", "InstallLocation");
        if (reg == null) reg = regQuery(
                "HKLM\\SOFTWARE\\WOW6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\Git_is1",
                "InstallLocation");
        if (reg != null) {
            if (reg.endsWith("\\")) reg = reg.substring(0, reg.length() - 1);
            String[] sub = {reg + "\\bin\\bash.exe", reg + "\\usr\\bin\\bash.exe"};
            for (String s : sub) {
                if (new File(s).isFile()) return s;
            }
        }
        return null;
    }

    /** Windows System32/WindowsApps bash.exe is WSL, not a Git Bash shell. */
    private static boolean isWslLauncher(String path) {
        String lower = path == null ? "" : path.toLowerCase(java.util.Locale.ROOT).replace('/', '\\');
        return lower.endsWith("\\windows\\system32\\bash.exe")
                || lower.contains("\\windowsapps\\bash.exe")
                || lower.contains("\\wsl\\");
    }

    /** 读注册表字符串值（reg query 输出随控制台代码页，GBK/UTF-8 用探测解码） */
    private static String regQuery(String key, String value) {
        try {
            Process p = new ProcessBuilder("reg", "query", key, "/v", value)
                    .redirectErrorStream(true).start();
            BufferedInputStream bin = new BufferedInputStream(p.getInputStream());
            Charset cs = detectCharset(bin); // mark/reset 探测后字节原位返回
            BufferedReader br = new BufferedReader(new InputStreamReader(bin, cs));
            String line, out = null;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.regionMatches(true, 0, value, 0, value.length())) {
                    int idx = line.lastIndexOf("REG_SZ");
                    if (idx >= 0) out = line.substring(idx + "REG_SZ".length()).trim();
                }
            }
            // reg query 正常毫秒级完成；waitFor 带超时防极端卡死阻塞工具线程
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** MSYS 挂载路径 /e/javame/Git/usr/bin → E:/javame/Git/usr/bin；Windows 路径原样返回 */
    private static String toWindowsPath(String p) {
        if (p.length() >= 3 && p.charAt(0) == '/' && p.charAt(2) == '/') {
            return p.charAt(1) + ":" + p.substring(2).replace('/', '\\');
        }
        return p;
    }

    /** 探测输出编码：前 8KB 按 UTF-8 严格解码，非法则 Windows 回退 GBK（cmd /c 默认输出） */
    private static Charset detectCharset(BufferedInputStream in) throws IOException {
        in.mark(8192);
        byte[] probe = new byte[8192];
        int n = in.read(probe);
        in.reset();
        if (n <= 0) return StandardCharsets.UTF_8;
        CharsetDecoder strict = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        // endOfInput=false：探测截断在多字节字符中间时不算错误，只看已完整读入的部分
        CoderResult r = strict.decode(ByteBuffer.wrap(probe, 0, n), CharBuffer.allocate(n), false);
        if (!r.isError()) return StandardCharsets.UTF_8;
        if (isWindows()) {
            try {
                return Charset.forName("GBK");
            } catch (Exception ex) {
                return Charset.defaultCharset();
            }
        }
        return Charset.defaultCharset();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
