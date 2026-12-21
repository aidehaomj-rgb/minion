package com.minion.core.tools.computeruse;

import com.minion.core.tools.ProcessCleanup;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Win7 原生 UIA 控件通道（W12）：用系统自带的 Windows PowerShell + .NET 的 UIAutomationClient，零第三方依赖。
 *  <p>脚本以 -EncodedCommand 传入（UTF-16LE 的 base64，不落盘），请求走环境变量，结果是以制表符分隔的 UTF-8 行。
 *  脚本只用 PowerShell 2.0 就有的语法（Win7 默认就是 2.0），并且只通过自建的 StreamWriter 写标准输出：
 *  javaw 起的子进程没有控制台，PowerShell 自己的输出编码是 OEM 代码页，不能直接用。
 *  <p>坐标：UIA 给的 BoundingRectangle 一律是物理像素，和本进程（DPI 不感知）的逻辑坐标差一个缩放。
 *  {@link Control} 里原样保留物理值，换算由 {@link DpiMapper} 在外面做。 */
public final class UiaBridge implements UiaClient {
    static final long DEFAULT_TIMEOUT_MS = 30000;
    /** 脚本长度上限：UTF-16LE 再 base64 后约 2.7 倍，要留在 CreateProcess 的 32767 字符命令行以内 */
    private static final int SCRIPT_LIMIT = 11000;
    /** 环境变量单个值的上限是 32767 个字符，这里留足余量 */
    static final int VALUE_LIMIT = 8000;
    private static final int OUTPUT_LIMIT = 4 << 20;
    /** UIA 的 RuntimeId 是点分整数数组（兼容部分 provider 生成的负整数段，如 42.-1）。 */
    private static final Pattern RUNTIME_ID = Pattern.compile("-?\\d+(?:\\.-?\\d+)*");

    /** 归一化 runtimeId：null / 空白 / 非法格式一律为 ""，合法的点分整数格式 trim 后保留。 */
    static String normalizeRuntimeId(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        return RUNTIME_ID.matcher(trimmed).matches() ? trimmed : "";
    }

    /** 所有操作共用的请求：每种操作只用其中一部分。 */
    public static final class Request {
        final String op;
        final long hwnd;
        int depth = 6;
        int maxControls = 300;
        String runtimeId = "";
        String typeId = "";
        String automationId = "";
        String className = "";
        String value = "";
        String scroll = "";

        private Request(String op, long hwnd) {
            this.op = op;
            this.hwnd = hwnd;
        }

        public static Request tree(long hwnd, int depth, int maxControls) {
            Request r = new Request("tree", hwnd);
            r.depth = depth;
            r.maxControls = maxControls;
            return r;
        }

        /** 按 ui_tree 时记下的身份再找一次控件并核对，然后 locate（算中心点并做命中检查）/ invoke / setValue。
         *  target 为 null 时身份字段留空，不抛 NPE（调用方应自行保证 target 非空）。 */
        public static Request act(String op, long hwnd, Control target, String value) {
            Request r = new Request(op, hwnd);
            r.runtimeId = normalizeRuntimeId(target == null ? null : target.runtimeId);
            r.typeId = target == null ? "" : Integer.toString(target.typeId);
            r.automationId = target == null || target.automationId == null ? "" : target.automationId;
            r.className = target == null || target.className == null ? "" : target.className;
            r.value = value == null ? "" : value;
            if ("scroll".equals(op) || "range".equals(op)) r.scroll = r.value;
            return r;
        }

        void put(Map<String, String> env) {
            env.put("MINION_UIA_OP", op);
            env.put("MINION_UIA_HWND", Long.toString(hwnd));
            env.put("MINION_UIA_DEPTH", Integer.toString(depth));
            env.put("MINION_UIA_MAX", Integer.toString(maxControls));
            env.put("MINION_UIA_RUNTIME", runtimeId);
            env.put("MINION_UIA_TYPE", typeId);
            env.put("MINION_UIA_AUTOMATIONID", automationId);
            env.put("MINION_UIA_CLASS", className);
            env.put("MINION_UIA_VALUE", value);
            env.put("MINION_UIA_SCROLL", scroll);
        }
    }

    /** 一个控件。x/y/w/h 是 UIA 给的物理像素；hwnd 是承载它的窗口句柄（0 = 不是 HWND 承载的控件）。 */
    public static final class Control {
        int ref;
        int depth;
        String runtimeId = "";
        String name = "";
        int typeId;
        String controlType = "";
        String automationId = "";
        String className = "";
        int x, y, w, h;
        boolean enabled = true;
        boolean offscreen;
        boolean password;
        String patterns = "";
        long hwnd;

        boolean supports(String pattern) {
            return patterns.contains(pattern + ",");
        }
    }

    /** 一次调用的结果。complete 为 false 表示脚本没走到结尾（被杀、超时、PowerShell 没起来）。 */
    public static final class Result {
        boolean complete;
        String error;
        final List<Control> controls = new ArrayList<Control>();
        int count;
        boolean truncated;
        Control target;
        /** locate：中心点处最上层的控件是不是目标自己或它的子孙控件 */
        boolean inside;
        /** locate：实际检查的物理像素中心点 */
        int centerX, centerY;
        String hitName = "", hitType = "", hitAutomationId = "", hitClass = "";
        String action = "";

        static Result failure(String message) {
            Result r = new Result();
            r.error = message;
            return r;
        }
    }

    private final String powershell;
    private UiaDaemon daemon;
    /** 单测用：换成一段故意不结束的脚本来验证超时处理 */
    String scriptOverride;

    public UiaBridge() {
        this(powershellPath());
    }

    /** 指定 powershell.exe 的路径（单测用）。 */
    UiaBridge(String powershell) {
        this.powershell = powershell;
    }

    static String powershellPath() {
        String root = System.getenv("SystemRoot");
        Path full = Paths.get(root == null || root.trim().isEmpty() ? "C:\\Windows" : root.trim(),
                "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        return Files.isRegularFile(full) ? full.toString() : "powershell";
    }

    @Override public synchronized Result run(Request request, long timeoutMillis) {
        if (request != null && Win32Gui.isHung(new com.sun.jna.Pointer(request.hwnd)))
            return Result.failure("window not responding (IsHungAppWindow=true): " + Long.toHexString(request.hwnd));
        if (scriptOverride == null) {
            try {
                if (daemon == null) {
                    String persistent = daemonScript();
                    if (persistent.length() > SCRIPT_LIMIT) throw new IllegalStateException("常驻 UIA 脚本超出命令行上限");
                    UiaDaemon started = new UiaDaemon(powershell, persistent);
                    started.start();
                    daemon = started;
                }
                return daemon.roundTrip(request, timeoutMillis);
            } catch (Throwable startupFailure) {
                if (daemon != null) daemon.close();
                daemon = null;
                com.minion.core.diagnostics.DiagnosticLog.warn("computeruse", "常驻 UIA 桥启动失败，未发送请求，回退一次性桥: " + startupFailure);
            }
        }
        return runOneShot(request, timeoutMillis);
    }

    private Result runOneShot(Request request, long timeoutMillis) {
        if (request.value.length() > VALUE_LIMIT)
            return Result.failure("value 太长（超过 " + VALUE_LIMIT + " 字符），环境变量放不下");
        String script = scriptOverride != null ? scriptOverride : script();
        if (script.length() > SCRIPT_LIMIT) return Result.failure("UIA 桥脚本超出命令行长度上限");
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        ProcessBuilder builder = new ProcessBuilder(powershell, "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
        request.put(builder.environment());
        Process process;
        try {
            process = builder.start();
        } catch (IOException | RuntimeException e) {
            return Result.failure("无法启动 Windows PowerShell（UIA 桥）：" + e.getMessage());
        }
        ProcessCleanup.track(process);
        Text out = new Text(), err = new Text();
        Thread stdout = reader(process.getInputStream(), out, StandardCharsets.UTF_8, "minion-uia-out");
        Thread stderr = reader(process.getErrorStream(), err, Charset.defaultCharset(), "minion-uia-err");
        stdout.start();
        stderr.start();
        boolean finished;
        try {
            finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException cancelled) {
            ProcessCleanup.terminate(process);
            ProcessCleanup.release(process);
            joinQuietly(stdout);
            joinQuietly(stderr);
            Thread.currentThread().interrupt();   // waitFor 抛出时已清掉中断标志：清理完再置回去，调用方照取消处理
            return Result.failure("UIA 桥被中断");
        }
        if (!finished) {
            ProcessCleanup.terminate(process);   // 整棵进程树
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        // 进程已经结束：关掉它的 Job，万一来不及退出的子孙进程一并结束，输出管道随之关闭
        ProcessCleanup.release(process);
        joinQuietly(stdout);
        joinQuietly(stderr);
        if (!finished) return Result.failure("UIA 桥超时（" + timeoutMillis + " 毫秒内没有返回），已终止");
        Result result = parse(out.text);
        if (result.complete) return result;
        if (result.error == null) result.error = "UIA 桥没有正常返回（exit=" + exit(process) + "）";
        String hint = clean(err.text).trim();
        if (!hint.isEmpty()) result.error += "；PowerShell：" + (hint.length() > 400 ? hint.substring(hint.length() - 400) : hint);
        return result;
    }

    private static int exit(Process process) {
        try {
            return process.exitValue();
        } catch (IllegalThreadStateException stillRunning) {
            return -1;
        }
    }

    private static final class Text {
        volatile String text = "";
    }

    /** 读完一个流并按给定字符集解码（最多留 4 MB）；错误字符替换掉，不因为编码问题丢掉整份结果。 */
    private static Thread reader(final InputStream in, final Text sink, final Charset charset, String name) {
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                try {
                    byte[] chunk = new byte[8192];
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        if (data.size() < OUTPUT_LIMIT) data.write(chunk, 0, Math.min(n, OUTPUT_LIMIT - data.size()));
                    }
                } catch (IOException closed) {
                } finally {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                    byte[] bytes = data.toByteArray();
                    try {
                        sink.text = charset.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
                                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                                .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                    } catch (java.nio.charset.CharacterCodingException unexpected) {
                        sink.text = new String(bytes, charset);
                    }
                }
            }
        }, name);
        thread.setDaemon(true);
        return thread;
    }

    /** 去掉 PowerShell 启动时夹带在 stderr 里的 CLIXML 进度信息，只留真正的报错。 */
    static String clean(String stderr) {
        if (stderr == null) return "";
        StringBuilder out = new StringBuilder();
        for (String line : stderr.split("\r?\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#< CLIXML") || t.startsWith("<Objs") || t.startsWith("</Objs")) continue;
            out.append(t).append(' ');
        }
        return out.toString().trim();
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(5000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** 把脚本的制表符分隔输出解析成结果。纯函数：单测直接喂文本。 */
    static Result parse(String stdout) {
        Result r = new Result();
        if (stdout == null) return r;
        for (String line : stdout.split("\r?\n")) {
            if (!line.isEmpty() && line.charAt(0) == '\uFEFF') line = line.substring(1);   // 万一带 BOM
            if (line.isEmpty()) continue;
            String[] f = line.split("\t", -1);
            if ("C".equals(f[0])) {
                Control c = control(f);
                if (c != null) r.controls.add(c);
            } else if ("S".equals(f[0])) {
                r.count = (int) number(f, 1);
                r.truncated = "1".equals(field(f, 2));
            } else if ("T".equals(f[0])) {
                r.target = control(f);
            } else if ("H".equals(f[0])) {
                r.inside = "1".equals(field(f, 1));
                r.centerX = (int) number(f, 2);
                r.centerY = (int) number(f, 3);
                r.hitName = field(f, 4);
                r.hitType = field(f, 5);
                r.hitAutomationId = field(f, 6);
                r.hitClass = field(f, 7);
            } else if ("R".equals(f[0])) {
                r.action = field(f, 1);
            } else if ("E".equals(f[0])) {
                r.error = field(f, 1);
            } else if ("Z".equals(f[0])) {
                r.complete = true;
            }
            // 其余（PowerShell 夹带的输出等）忽略
        }
        return r;
    }

    // C/T, ref, depth, runtimeId, name, typeId, typeName, automationId, className, x, y, w, h, enabled, offscreen, patterns, hwnd
    private static Control control(String[] f) {
        if (f.length < 17) return null;
        Control c = new Control();
        c.ref = (int) number(f, 1);
        c.depth = (int) number(f, 2);
        c.runtimeId = normalizeRuntimeId(field(f, 3));
        c.name = field(f, 4);
        c.typeId = (int) number(f, 5);
        c.controlType = field(f, 6);
        c.automationId = field(f, 7);
        c.className = field(f, 8);
        c.x = (int) number(f, 9);
        c.y = (int) number(f, 10);
        c.w = (int) number(f, 11);
        c.h = (int) number(f, 12);
        c.enabled = !"False".equals(field(f, 13));
        c.offscreen = "True".equals(field(f, 14));
        c.patterns = field(f, 15);
        c.hwnd = number(f, 16);
        c.password = "True".equalsIgnoreCase(field(f, 17)) || "1".equals(field(f, 17));
        return c;
    }

    private static String field(String[] f, int index) {
        return index < f.length ? f[index] : "";
    }

    private static long number(String[] f, int index) {
        try {
            return Long.parseLong(field(f, index).trim());
        } catch (NumberFormatException notANumber) {
            return 0;
        }
    }

    static String daemonScript() {
        String oneShot = script();
        int operation = oneShot.indexOf("\ntry {\n");
        if (operation < 0) throw new IllegalStateException("UIA 脚本缺少操作入口");
        operation++;
        String prefix = oneShot.substring(0, operation), body = oneShot.substring(operation);
        String oldFail = "function Fail([string]$m) {\n"
                + "$w.WriteLine('E' + $TAB + (Clean $m))\n"
                + "$w.WriteLine('Z')\n"
                + "$w.Flush()\n"
                + "exit 1\n"
                + "}";
        prefix = prefix.replace(oldFail, "function Fail([string]$m) { throw $m }");
        body = body.replace("Fail ($_.Exception.Message)",
                "$script:w.WriteLine('E' + $script:TAB + (Clean $_.Exception.Message))");
        return prefix + "function Invoke-MinionRequest {\n" + body + "\n}\n"
                + "$n=@('OP','HWND','DEPTH','MAX','RUNTIME','TYPE','AUTOMATIONID','CLASS','VALUE','SCROLL')\n"
                + "while (($line = [Console]::In.ReadLine()) -ne $null) {\n"
                + "if ($line -eq '__MINION_CLOSE__') { break }\n"
                + "$p=$line.Split([char]9)\n"
                + "for($i=0;$i -lt $n.Length;$i++){\n"
                + "$d=[System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String($p[$i]))\n"
                + "[System.Environment]::SetEnvironmentVariable(('MINION_UIA_'+$n[$i]),$d)\n"
                + "}\n"
                + "Invoke-MinionRequest\n"
                + "}\n";
    }

    static String script() {
        StringBuilder sb = new StringBuilder();
        // 行首缩进只为人眼可读：输出时去掉，省下的字符给 SCRIPT_LIMIT 留余量（PowerShell 不靠缩进定语句）。
        for (String line : SCRIPT) {
            int start = 0;
            while (start < line.length() && (line.charAt(start) == ' ' || line.charAt(start) == '\t')) start++;
            sb.append(line.substring(start)).append('\n');
        }
        return sb.toString();
    }

    /** UIA 桥脚本。保持纯 ASCII，不依赖任何代码页。行格式见 parse()。 */
    private static final String[] SCRIPT = {
        "$ErrorActionPreference = 'Stop'",
        "$ProgressPreference = 'SilentlyContinue'",
        "$TAB = [char]9",
        "$w = New-Object System.IO.StreamWriter -ArgumentList ([Console]::OpenStandardOutput()), (New-Object System.Text.UTF8Encoding -ArgumentList $false)",
        "$w.AutoFlush = $true",
        "function Fail([string]$m) {",
        "  $w.WriteLine('E' + $TAB + (Clean $m))",
        "  $w.WriteLine('Z')",
        "  $w.Flush()",
        "  exit 1",
        "}",
        "function Clean([string]$s) {",
        "  if ($s -eq $null) { return '' }",
        "  $s = ($s -replace '[\\t\\r\\n\\x00-\\x1f]', ' ')",
        "  if ($s.Length -gt 160) { $s = $s.Substring(0, 160) }",
        "  return $s",
        "}",
        "function Rid($el) {",
        "  if ($el -eq $null) { return '' }",
        "  $id = $el.GetRuntimeId()",
        "  if ($id -eq $null -or $id.Length -eq 0) { return '' }",
        "  return ($id -join '.')",
        "}",
        "function IsPass($c) { try { if ($c.Cached -ne $null) { return [bool]$c.Cached.IsPassword } } catch { }; try { return [bool]$c.Current.IsPassword } catch { return $false } }",
        "function Props($c) {",
        "  $r = $c.Cached.BoundingRectangle",
        "  if ($r.IsEmpty) { $x=0; $y=0; $bw=0; $bh=0 } else {",
        "    $x=[int][Math]::Floor($r.X); $y=[int][Math]::Floor($r.Y)",
        "    $bw=[int][Math]::Ceiling($r.Right)-$x; $bh=[int][Math]::Ceiling($r.Bottom)-$y",
        "  }",
        "  $p=$null; $s=''",
        "  if ($c.TryGetCachedPattern([System.Windows.Automation.InvokePattern]::Pattern,[ref]$p)) { $s += 'Invoke,' }",
        "  if ($c.TryGetCachedPattern([System.Windows.Automation.ValuePattern]::Pattern,[ref]$p)) { $s += 'Value,' }",
        "  if ($c.TryGetCachedPattern([System.Windows.Automation.TogglePattern]::Pattern,[ref]$p)) { $s += 'Toggle,' }",
        "  if ($c.TryGetCachedPattern([System.Windows.Automation.SelectionItemPattern]::Pattern,[ref]$p)) { $s += 'Select,' }",
        "  if ($c.TryGetCachedPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern,[ref]$p)) { $s += 'Expand,' }",
        "  if ($c.TryGetCachedPattern([System.Windows.Automation.ScrollPattern]::Pattern,[ref]$p)) { $s += 'Scroll,' }",
        "  if ($c.TryGetCachedPattern([System.Windows.Automation.RangeValuePattern]::Pattern,[ref]$p)) { $s += 'Range,' }",
        "  return ($x,$y,$bw,$bh,$s,$c.Cached.IsEnabled,$c.Cached.IsOffscreen)",
        "}",
        "function Line([string]$tag,[string]$ref,$d,[string]$rid,$c) {",
        "  $pr=Props $c",
        "  $ct=$c.Cached.ControlType.ProgrammaticName",
        "  if ($ct.StartsWith('ControlType.')) { $ct=$ct.Substring(12) }",
        "  $w.WriteLine($tag+$TAB+$ref+$TAB+$d+$TAB+$rid+$TAB+(Clean $c.Cached.Name)+$TAB+",
        "    $c.Cached.ControlType.Id+$TAB+$ct+$TAB+(Clean $c.Cached.AutomationId)+$TAB+(Clean $c.Cached.ClassName)+$TAB+",
        "    $pr[0]+$TAB+$pr[1]+$TAB+$pr[2]+$TAB+$pr[3]+$TAB+$pr[5]+$TAB+$pr[6]+$TAB+$pr[4]+",
        "    $TAB+$c.Cached.NativeWindowHandle+$TAB+(IsPass $c))",
        "  return $pr",
        "}",
        "try {",
        "  Add-Type -AssemblyName UIAutomationClient",
        "  Add-Type -AssemblyName UIAutomationTypes",
        "  $op=$env:MINION_UIA_OP",
        "  $maxControls=300;[void][int]::TryParse($env:MINION_UIA_MAX,[ref]$maxControls)",
        "  if($maxControls -lt 1 -or $maxControls -gt 2000){$maxControls=300}",
        "  $maxDepth=6;[void][int]::TryParse($env:MINION_UIA_DEPTH,[ref]$maxDepth)",
        "  if($maxDepth -lt 1 -or $maxDepth -gt 30){$maxDepth=6}",
        "  $h=[Int64]0",
        "  if(-not [Int64]::TryParse($env:MINION_UIA_HWND,[ref]$h)){Fail 'bad hwnd'}",
        "  $root=$null",
        "  try{$root=[System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]$h)}catch{$root=$null}",
        "  if($root -eq $null){Fail 'window not found: invalid handle or the window was closed'}",
        "  $cr=New-Object System.Windows.Automation.CacheRequest",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::NameProperty)",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::ControlTypeProperty)",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::AutomationIdProperty)",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::ClassNameProperty)",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::BoundingRectangleProperty)",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::IsEnabledProperty)",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::IsOffscreenProperty)",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::NativeWindowHandleProperty)",
        "  $cr.Add([System.Windows.Automation.AutomationElement]::IsPasswordProperty)",
        "  $cr.Add([System.Windows.Automation.InvokePattern]::Pattern)",
        "  $cr.Add([System.Windows.Automation.ValuePattern]::Pattern)",
        "  $cr.Add([System.Windows.Automation.TogglePattern]::Pattern)",
        "  $cr.Add([System.Windows.Automation.SelectionItemPattern]::Pattern)",
        "  $cr.Add([System.Windows.Automation.ExpandCollapsePattern]::Pattern)",
        "  $cr.Add([System.Windows.Automation.ScrollPattern]::Pattern)",
        "  $cr.Add([System.Windows.Automation.RangeValuePattern]::Pattern)",
        "  $walker=[System.Windows.Automation.TreeWalker]::ControlViewWalker",
        "  $rootRid = ''",
        "  try { $rootRid = Rid $root } catch { $rootRid = '' }",
        "  if($op -eq 'tree'){",
        "    $count=0;$visited=0;$truncated=0",
        "    $stack=New-Object System.Collections.Stack",
        "    $stack.Push(@($root,0))",
        "    while($stack.Count -gt 0){",
        "      $pair=$stack.Pop();$el=$pair[0];$d=$pair[1]",
        "      $visited++",
        "      if($count -ge $maxControls -or $visited -ge ($maxControls*8)){$truncated=1;break}",
        "      $rid=''",
        "      try{$rid=Rid $el;$nc=$el.GetUpdatedCache($cr);[void](Line 'C' ($count+1) $d $rid $nc);$count++}catch{$truncated=1;continue}",
        "      if($d -lt $maxDepth){",
        "        $children=New-Object System.Collections.ArrayList;$over=0",
        "        try{$child=$walker.GetFirstChild($el);while($child -ne $null){[void]$children.Add($child);if($children.Count -ge 400){$over=1;break};$child=$walker.GetNextSibling($child)}}catch{$over=1}",
        "        if($over -eq 1){$truncated=1}",
        "        for($i=$children.Count-1;$i -ge 0;$i--){$stack.Push(@($children[$i],($d+1)))}",
        "      }",
        "    }",
        "    $w.WriteLine('S'+$TAB+$count+$TAB+$truncated)",
        "  }else{",
        "    $target = [string]$env:MINION_UIA_RUNTIME",
        "    if ([string]::IsNullOrEmpty($target)) { Fail 'control not found: empty runtime id' }",
        "    $found = $null",
        "    $stack=New-Object System.Collections.Stack",
        "    $stack.Push(@($root,0))",
        "    $visited=0",
        "    while($stack.Count -gt 0){",
        "      $pair=$stack.Pop();$el=$pair[0];$d=$pair[1]",
        "      $visited++",
        "      if($visited -gt 4000){break}",
        "      $same=$false",
        "      try{$rid=Rid $el;$same=($rid -ne '' -and $rid -ceq $target)}catch{$same=$false}",
        "      if($same){$found=$el;break}",
        "      if($d -lt 40){",
        "        try{$child=$walker.GetFirstChild($el);while($child -ne $null){$stack.Push(@($child,($d+1)));$child=$walker.GetNextSibling($child)}}catch{}",
        "      }",
        "    }",
        "    if ($found -eq $null) { Fail 'control not found: the window changed since ui_tree' }",
        "    $f=$found.GetUpdatedCache($cr)",
        // 环境变量为空时 PowerShell 里读到的是 $null，控件自己的 AutomationId / ClassName 也可能是 $null 或空串：
        // 两边都转成字符串再比，免得 $null 与 '' 被判成“变了”。右边以前漏了转换：没有 AutomationId / ClassName 的控件
        // 一律被判成“变了”，动作根本做不了（2026-12-09 审计 P1 #24）
        "    $typ = [string]$env:MINION_UIA_TYPE; $aid = [string]$env:MINION_UIA_AUTOMATIONID; $cls = [string]$env:MINION_UIA_CLASS",
        "    if ($typ -ne [string]$f.Cached.ControlType.Id) { Fail 'control changed: type' }",
        "    if ($aid -ne [string]$f.Cached.AutomationId) { Fail 'control changed: automation id' }",
        "    if ($cls -ne [string]$f.Cached.ClassName) { Fail 'control changed: class' }",
        "    $fr=Line 'T' 0 $d (Rid $found) $f",
        "    if($op -eq 'locate'){",
        "      $inside=0;$cx=0;$cy=0;$hit=$null",
        "      if($fr[2] -gt 0 -and $fr[3] -gt 0){",
        "        $cx=[int][Math]::Floor($fr[0]+($fr[2]/2));$cy=[int][Math]::Floor($fr[1]+($fr[3]/2))",
        "        $hit=[System.Windows.Automation.AutomationElement]::FromPoint((New-Object System.Windows.Point -ArgumentList $cx,$cy))",
        "        $cur = $hit; $guard = 0",
        "        while($cur -ne $null -and $guard -lt 60){",
        "          $rid=''",
        "          try{$rid=Rid $cur}catch{$rid=''}",
        "          if ($rid -ne '' -and $rid -ceq $target) { $inside = 1; break }",
        "          if ($rootRid -ne '' -and $rid -ceq $rootRid) { break }",
        "          $cur = $walker.GetParent($cur); $guard++",
        "        }",
        "      }",
        "      $hn='';$ht='';$ha='';$hc=''",
        "      if($fr[2] -le 0 -or $fr[3] -le 0){$ht='offscreen'}",
        "      elseif($hit -eq $null){$ht='nothing'}",
        "      else{",
        "        $hr=$hit.GetUpdatedCache($cr)",
        "        $hn=Clean $hr.Cached.Name;$ht=$hr.Cached.ControlType.ProgrammaticName;$ha=Clean $hr.Cached.AutomationId;$hc=Clean $hr.Cached.ClassName",
        "      }",
        "      $w.WriteLine('H'+$TAB+$inside+$TAB+$cx+$TAB+$cy+$TAB+$hn+$TAB+$ht+$TAB+$ha+$TAB+$hc)",
        "    }",
        "    if($op -eq 'invoke'){",
        "      $p=$null",
        "      if(-not $f.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern,[ref]$p)){Fail 'no InvokePattern: use click_control'}",
        "      $p.Invoke()",
        "      $w.WriteLine('R'+$TAB+'invoke')",
        "    }",
        "    if($op -eq 'toggle'){",
        "      $p=$null",
        "      if(-not $f.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern,[ref]$p)){Fail 'no TogglePattern'}",
        "      $p.Toggle()",
        "      $w.WriteLine('R'+$TAB+('toggle:'+$p.Current.ToggleState))",
        "    }",
        "    if($op -eq 'select'){",
        "      $p=$null",
        "      if(-not $f.TryGetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern,[ref]$p)){Fail 'no SelectionItemPattern'}",
        "      $p.Select()",
        "      $w.WriteLine('R'+$TAB+('select:'+$p.Current.IsSelected))",
        "    }",
        "    if($op -eq 'expand' -or $op -eq 'collapse'){",
        "      $p=$null",
        "      if(-not $f.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern,[ref]$p)){Fail 'no ExpandCollapsePattern'}",
        "      if($op -eq 'expand'){$p.Expand()}else{$p.Collapse()}",
        "      $w.WriteLine('R'+$TAB+($op+':'+$p.Current.ExpandCollapseState))",
        "    }",
        "    if($op -eq 'scroll'){",
        "      $p=$null",
        "      if(-not $f.TryGetCurrentPattern([System.Windows.Automation.ScrollPattern]::Pattern,[ref]$p)){Fail 'no ScrollPattern'}",
        "      $q=([string]$env:MINION_UIA_SCROLL).Split(':')",
        "      $n=3;if($q.Length -gt 1){[void][int]::TryParse($q[1],[ref]$n)}",
        "      if($n -lt 1){$n=1};if($n -gt 30){$n=30}",
        "      $h=[System.Windows.Automation.ScrollAmount]::NoAmount;$v=$h",
        "      if($q[0] -eq 'down'){$v=[System.Windows.Automation.ScrollAmount]::SmallIncrement}",
        "      elseif($q[0] -eq 'up'){$v=[System.Windows.Automation.ScrollAmount]::SmallDecrement}",
        "      elseif($q[0] -eq 'right'){$h=[System.Windows.Automation.ScrollAmount]::SmallIncrement}",
        "      elseif($q[0] -eq 'left'){$h=[System.Windows.Automation.ScrollAmount]::SmallDecrement}",
        "      else{Fail 'bad direction'}",
        "      for($i=0;$i -lt $n;$i++){$p.Scroll($h,$v)}",
        "      $w.WriteLine('R'+$TAB+('scroll:'+$p.Current.VerticalScrollPercent+'/'+$p.Current.HorizontalScrollPercent))",
        "    }",
        "    if($op -eq 'range'){",
        "      $p=$null",
        "      if(-not $f.TryGetCurrentPattern([System.Windows.Automation.RangeValuePattern]::Pattern,[ref]$p)){Fail 'no RangeValuePattern'}",
        "      if($p.Current.IsReadOnly){Fail 'the control is read-only'}",
        "      $v=0.0;if(-not [double]::TryParse([string]$env:MINION_UIA_SCROLL,[System.Globalization.NumberStyles]::Float,[System.Globalization.CultureInfo]::InvariantCulture,[ref]$v)){Fail 'bad range value'}",
        "      $a=$p.Current.Minimum;$b=$p.Current.Maximum;$s=$p.Current.SmallChange",
        "      if($v -lt $a -or $v -gt $b){Fail ('out of range: '+$a+'..'+$b)}",
        "      if($s -gt 0 -and [Math]::Abs((($v-$a)/$s)-[Math]::Round(($v-$a)/$s)) -gt 0.000001){Fail ('not on step: '+$s)}",
        "      $p.SetValue($v)",
        "      $w.WriteLine('R'+$TAB+('range:'+$p.Current.Value+'|'+$a+'|'+$b+'|'+$s))",
        "    }",
        "    if($op -eq 'setValue'){",
        "      $p=$null",
        "      if(-not $f.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern,[ref]$p)){Fail 'no ValuePattern: use click_control then Keyboard'}",
        "      if($p.Current.IsReadOnly){Fail 'the control is read-only'}",
        // 环境变量为空时读到的是空串还是 $null 跟 PowerShell / .NET 的版本有关（本机 PS 5.1 上是空串）。
        // 转成字符串，保证交给 SetValue 的一定是个字符串（[string]$null 是空串）；清空输入框就是靠它
        "      $val = [string]$env:MINION_UIA_VALUE",
        "      $p.SetValue($val)",
        "      $w.WriteLine('R'+$TAB+'setValue')",
        "    }",
        "  }",
        "} catch {",
        "  Fail ($_.Exception.Message)",
        "}",
        "$w.WriteLine('Z')",
        "$w.Flush()",
    };
}
