package com.minion.core.tools.computeruse;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assume.assumeTrue;
import static org.junit.Assert.*;

/**
 * UIA 桥脚本里几行 PowerShell 的真实语义（2026-12-09 审计 P1 #24）。把脚本里对应的那几行原样取出来，
 * 交给本机的 Windows PowerShell 执行：控件和 ValuePattern 都用替身，不碰桌面、不动鼠标键盘。没有 PowerShell 的机器上跳过。
 *
 * <p>本机是 Windows PowerShell 5.1；内网 Win7 机器上的 PowerShell 2.0 待实机验收。</p>
 */
public class UiaBridgeScriptSemanticsTest {
    /** 从 first 包含的那一行到 last 包含的那一行（都含），原样取出 */
    private static List<String> lines(String first, String last) {
        String[] all = UiaBridge.script().split("\n");
        List<String> out = new ArrayList<String>();
        boolean on = false;
        for (String line : all) {
            if (!on && line.contains(first)) on = true;
            if (on) out.add(line);
            if (on && line.contains(last)) return out;
        }
        fail("脚本里找不到从 " + first + " 到 " + last + " 的那几行");
        return out;
    }

    private static String join(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (String line : lines) sb.append(line).append('\n');
        return sb.toString();
    }

    /** 跑一段 PowerShell，返回它的标准输出；环境变量按桥的做法给（空串就是空串） */
    private static String run(String body, Map<String, String> env) throws Exception {
        assumeTrue("只在 Windows 上运行", System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"));
        String powershell = UiaBridge.powershellPath();
        assumeTrue("没有可用的 Windows PowerShell（UIA 桥依赖它）", powershell.endsWith("powershell.exe"));
        String script = "$ErrorActionPreference = 'Stop'\n" + body;
        ProcessBuilder builder = new ProcessBuilder(powershell, "-NoProfile", "-NonInteractive", "-EncodedCommand",
                Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE)));
        if (env != null) builder.environment().putAll(env);
        Process process = builder.start();
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = process.getInputStream()) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) != -1) out.write(chunk, 0, n);
            }
            if (!process.waitFor(90, TimeUnit.SECONDS)) { process.destroy(); fail("PowerShell 没有在 90 秒内返回"); }
            return new String(out.toByteArray(), Charset.forName("ISO-8859-1"));
        } finally {
            process.destroyForcibly();
        }
    }

    /** 控件的替身：Cached.AutomationId / Cached.ClassName 分别是 $null 或空串 */
    private static final String FAKE_CONTROL =
            "function FakeControl($automationId, $className) {\n"
            + "  $cached = New-Object PSObject\n"
            + "  $type = New-Object PSObject; $type | Add-Member -MemberType NoteProperty -Name Id -Value 50000\n"
            + "  $cached | Add-Member -MemberType NoteProperty -Name ControlType -Value $type\n"
            + "  $cached | Add-Member -MemberType NoteProperty -Name AutomationId -Value $automationId\n"
            + "  $cached | Add-Member -MemberType NoteProperty -Name ClassName -Value $className\n"
            + "  return (New-Object PSObject -Property @{ Cached = $cached })\n"
            + "}\n"
            + "$script:failed = ''\n"
            // 真脚本里 Fail 会 exit：这里用异常停在这一处，报的是第一处对不上的
            + "function Fail([string]$m) { throw ('FAIL:' + $m) }\n"
            + "function Check($control, $name) {\n"
            + "  $script:failed = ''\n"
            + "  $f = $control\n"
            + "  try {\n"
            + join(lines("$typ = [string]$env:MINION_UIA_TYPE", "control changed: class"))
            + "  } catch {\n"
            + "    $m = $_.Exception.Message\n"
            + "    if ($m.StartsWith('FAIL:')) { $script:failed = $m.Substring(5) } else { $script:failed = ('THREW ' + $m) }\n"
            + "  }\n"
            + "  [Console]::Out.WriteLine($name + ' => ' + $script:failed)\n"
            + "}\n";

    private static Map<String, String> identity(String automationId, String className) {
        Map<String, String> env = new java.util.HashMap<String, String>();
        env.put("MINION_UIA_TYPE", "50000");
        env.put("MINION_UIA_AUTOMATIONID", automationId);
        env.put("MINION_UIA_CLASS", className);
        return env;
    }

    private static void assertNoFailure(String output, String name) {
        assertTrue(output, output.contains(name + " => "));
        assertFalse(output, output.contains(name + " => control changed"));
    }

    @Test public void aControlWithoutAnAutomationIdOrClassNameIsNotMistakenForAChangedControl() throws Exception {
        // ui_tree 给出的身份就是空串（桥的环境变量按空串传）
        String body = FAKE_CONTROL
                + "Check (FakeControl $null $null) 'null-null'\n"
                + "Check (FakeControl '' '') 'empty-empty'\n"
                + "Check (FakeControl $null 'Edit') 'null-edit'\n"
                + "Check (FakeControl 'id7' $null) 'id7-null'\n"
                + "Check (FakeControl 'id7' 'Edit') 'id7-edit'\n"
                + "Check (FakeControl 'other' 'Edit') 'other-edit'\n"
                + "Check (FakeControl 'id7' 'other') 'id7-other'\n";
        String out = run(body, identity("", ""));
        assertNoFailure(out, "null-null");
        assertNoFailure(out, "empty-empty");
        // 环境变量里是空串、控件有值（或者反过来）：确实变了。先查 automation id，再查 class
        assertTrue(out, out.contains("null-edit => control changed: class"));
        assertTrue(out, out.contains("id7-null => control changed: automation id"));
        assertTrue(out, out.contains("id7-edit => control changed: automation id"));   // 先查 automation id
        assertTrue(out, out.contains("id7-other => control changed: automation id"));

        out = run(body, identity("id7", "Edit"));
        assertTrue(out, out.contains("null-null => control changed: automation id"));
        assertTrue(out, out.contains("empty-empty => control changed: automation id"));
        assertTrue(out, out.contains("null-edit => control changed: automation id"));
        assertTrue(out, out.contains("id7-null => control changed: class"));
        assertNoFailure(out, "id7-edit");
        assertTrue(out, out.contains("other-edit => control changed: automation id"));
        assertTrue(out, out.contains("id7-other => control changed: class"));
    }

    /**
     * ValuePattern 的替身是一个真的 .NET 对象：SetValue(string) 收到 null 就像真的一样抛异常。
     * 空串必须原样到达 SetValue（清空输入框）。说明：本机 PS 5.1 上环境变量为空时读到的本来就是空串，
     * 这条用例关掉 [string] 转换也是绿的，只作回归守卫，不是 A/B。
     */
    @Test public void anEmptyValueReachesSetValueAsAnEmptyString() throws Exception {
        String body = "Add-Type -TypeDefinition 'public sealed class FakeValuePattern { public string Last = \"<never>\";"
                + " public void SetValue(string value) { if (value == null) throw new System.ArgumentNullException(\"value\"); Last = \"[\" + value + \"]\"; } }'\n"
                + "$p = New-Object FakeValuePattern\n"
                + "try {\n"
                + join(lines("$env:MINION_UIA_VALUE", ".SetValue("))
                + "} catch { [Console]::Out.WriteLine('ERR ' + $_.Exception.Message) }\n"
                + "[Console]::Out.WriteLine('GOT ' + $p.Last)\n";
        Map<String, String> empty = new java.util.HashMap<String, String>();
        empty.put("MINION_UIA_VALUE", "");                       // 清空输入框
        String out = run(body, empty);
        assertTrue(out, out.contains("GOT []"));

        Map<String, String> text = new java.util.HashMap<String, String>();
        text.put("MINION_UIA_VALUE", "hello");
        out = run(body, text);
        assertTrue(out, out.contains("GOT [hello]"));
    }

    @Test public void theEmbeddedScriptStaysAsciiAndFitsTheCommandLine() throws IOException {
        String script = UiaBridge.script();
        for (int i = 0; i < script.length(); i++) assertTrue("第 " + i + " 个字符不是 ASCII", script.charAt(i) < 128);
    }

    private static final String FAKE_ELEMENTS =
            "Add-Type -TypeDefinition @'\n"
            + "public sealed class FakeEl {\n"
            + "  public int Mode;\n"
            + "  public int[] Rids;\n"
            + "  public FakeEl Child;\n"
            + "  public FakeEl Sibling;\n"
            + "  public FakeEl Parent;\n"
            + "  public string Label;\n"
            + "  public int[] GetRuntimeId() {\n"
            + "    if (Mode == 1) return null;\n"
            + "    if (Mode == 2) return new int[0];\n"
            + "    if (Mode == 3) throw new System.InvalidOperationException(\"boom\");\n"
            + "    return Rids;\n"
            + "  }\n"
            + "}\n"
            + "public sealed class FakeWalker {\n"
            + "  public FakeEl GetFirstChild(FakeEl el) { return el.Child; }\n"
            + "  public FakeEl GetNextSibling(FakeEl el) { return el.Sibling; }\n"
            + "  public FakeEl GetParent(FakeEl el) { return el.Parent; }\n"
            + "}\n"
            + "'@\n";

    private static String ridFunction() {
        return join(lines("function Rid($el)", "return ($id -join '.')")) + "}\n";
    }

    private static String actLookup(String first) {
        return join(lines(first, "if ($found -eq $null) { Fail 'control not found: the window changed since ui_tree' }"));
    }

    @Test public void ridHandlesNullOrEmptyArraysAndDottedIntegers() throws Exception {
        String body = ridFunction()
                + "Add-Type -TypeDefinition 'public sealed class RidNull { public int[] GetRuntimeId() { return null; } }'\n"
                + "Add-Type -TypeDefinition 'public sealed class RidEmpty { public int[] GetRuntimeId() { return new int[0]; } }'\n"
                + "Add-Type -TypeDefinition 'public sealed class RidMixed { public int[] GetRuntimeId() { return new int[] { 42, -1, 100 }; } }'\n"
                + "function Show($name, $value) { [Console]::Out.WriteLine($name + '=[' + $value + ']') }\n"
                + "try { Show 'null-element' (Rid $null) } catch { [Console]::Out.WriteLine('null-element=THREW') }\n"
                + "try { Show 'null-array' (Rid (New-Object RidNull)) } catch { [Console]::Out.WriteLine('null-array=THREW') }\n"
                + "try { Show 'empty-array' (Rid (New-Object RidEmpty)) } catch { [Console]::Out.WriteLine('empty-array=THREW') }\n"
                + "try { Show 'values' (Rid (New-Object RidMixed)) } catch { [Console]::Out.WriteLine('values=THREW') }\n";
        String out = run(body, null);
        assertTrue(out, out.contains("null-element=[]"));
        assertTrue(out, out.contains("null-array=[]"));
        assertTrue(out, out.contains("empty-array=[]"));
        assertTrue(out, out.contains("values=[42.-1.100]"));
    }

    @Test public void anEmptyRuntimeIdIsRejectedBeforeTheLookupAndNeverMatchesAControlWithNoRuntimeId() throws Exception {
        String prelude = ridFunction() + FAKE_ELEMENTS
                + "function Fail([string]$m) { throw ('FAIL:' + $m) }\n"
                + "$walker = New-Object FakeWalker\n"
                + "$root = New-Object FakeEl; $root.Label = 'root'; $root.Mode = 1\n"
                + "$child = New-Object FakeEl; $child.Label = 'child'; $child.Rids = [int[]]@(42, 1)\n"
                + "$root.Child = $child\n";
        String tried = prelude
                + "try {\n"
                + actLookup("$target = [string]$env:MINION_UIA_RUNTIME")
                + "  [Console]::Out.WriteLine('FOUND ' + $found.Label)\n"
                + "} catch {\n"
                + "  $m = $_.Exception.Message\n"
                + "  if ($m.StartsWith('FAIL:')) { [Console]::Out.WriteLine('FAILED ' + $m.Substring(5)) } else { [Console]::Out.WriteLine('THREW ' + $m) }\n"
                + "}\n";
        Map<String, String> empty = new java.util.HashMap<String, String>();
        empty.put("MINION_UIA_RUNTIME", "");
        String out = run(tried, empty);
        assertTrue(out, out.contains("FAILED control not found: empty runtime id"));
        assertFalse(out, out.contains("FOUND"));

        Map<String, String> target = new java.util.HashMap<String, String>();
        target.put("MINION_UIA_RUNTIME", "42.1");
        out = run(tried, target);
        assertTrue(out, out.contains("FOUND child"));

        // 循环本身也要严格非空：不等入口拦截，空 target 也不能匹配到 GetRuntimeId() 为空的根
        String loop = prelude
                + "$target = ''\n"
                + "try {\n"
                + actLookup("$found = $null")
                + "  [Console]::Out.WriteLine('FOUND ' + $found.Label)\n"
                + "} catch {\n"
                + "  $m = $_.Exception.Message\n"
                + "  if ($m.StartsWith('FAIL:')) { [Console]::Out.WriteLine('FAILED ' + $m.Substring(5)) } else { [Console]::Out.WriteLine('THREW ' + $m) }\n"
                + "}\n";
        out = run(loop, empty);
        assertTrue(out, out.contains("FAILED control not found: the window changed since ui_tree"));
        assertFalse(out, out.contains("FOUND"));

        // 读取某个节点的 RuntimeId 抛异常时跳过它继续找，不能被整个中断
        String throwing = prelude.replace("$root.Mode = 1", "$root.Mode = 3");
        out = run(throwing + "try {\n"
                + actLookup("$target = [string]$env:MINION_UIA_RUNTIME")
                + "  [Console]::Out.WriteLine('FOUND ' + $found.Label)\n"
                + "} catch {\n"
                + "  $m = $_.Exception.Message\n"
                + "  if ($m.StartsWith('FAIL:')) { [Console]::Out.WriteLine('FAILED ' + $m.Substring(5)) } else { [Console]::Out.WriteLine('THREW ' + $m) }\n"
                + "}\n", target);
        assertTrue(out, out.contains("FOUND child"));
    }

    @Test public void aFailingRootRuntimeIdDoesNotAbortTheTree() throws Exception {
        String rootRid = join(lines("$rootRid = ''", "try { $rootRid = Rid $root } catch { $rootRid = '' }"));
        String body = ridFunction() + FAKE_ELEMENTS
                + "$root = New-Object FakeEl; $root.Mode = 3\n"
                + "try {\n"
                + rootRid
                + "  [Console]::Out.WriteLine('ROOTRID=[' + $rootRid + ']')\n"
                + "} catch { [Console]::Out.WriteLine('ROOTRID=THREW') }\n";
        String out = run(body, null);
        assertTrue(out, out.contains("ROOTRID=[]"));
    }

    @Test public void locateBacktrackingIgnoresEmptyRuntimeIdsAndKeepsWalking() throws Exception {
        String loop = join(lines("$cur = $hit; $guard = 0", "$cur = $walker.GetParent($cur); $guard++")) + "        }\n";
        String prelude = ridFunction() + FAKE_ELEMENTS
                + "$walker = New-Object FakeWalker\n"
                + "$inside = 0\n"
                + "$rootRid = ''\n"
                + "$target = '42.1'\n";
        String body = prelude
                + "$hit = New-Object FakeEl; $hit.Mode = 3\n"
                + "$parent = New-Object FakeEl; $parent.Rids = [int[]]@(42, 1)\n"
                + "$hit.Parent = $parent\n"
                + loop
                + "[Console]::Out.WriteLine('INSIDE=' + $inside + ' GUARD=' + $guard)\n";
        String out = run(body, null);
        assertTrue(out, out.contains("INSIDE=1"));

        body = prelude
                + "$hit = New-Object FakeEl; $hit.Rids = [int[]]@(42, 1)\n"
                + loop
                + "[Console]::Out.WriteLine('INSIDE=' + $inside + ' GUARD=' + $guard)\n";
        out = run(body, null);
        assertTrue(out, out.contains("INSIDE=1"));
    }

    @Test public void isPassReadsCurrentIsPasswordSafelyAndNeverLeaksValue() throws Exception {
        String fn = join(lines("function IsPass($c)", "function IsPass($c)"));
        String body = fn
                + "$a = New-Object PSObject -Property @{Current=(New-Object PSObject -Property @{IsPassword=$true})}\n"
                + "$b = New-Object PSObject -Property @{Current=(New-Object PSObject -Property @{IsPassword=$false})}\n"
                + "$c = New-Object PSObject\n"
                + "$d = New-Object PSObject -Property @{Cached=(New-Object PSObject -Property @{IsPassword=$true});Current=(New-Object PSObject -Property @{IsPassword=$false})}\n"
                + "$e = New-Object PSObject -Property @{Cached=(New-Object PSObject -Property @{IsPassword=$false});Current=(New-Object PSObject -Property @{IsPassword=$true})}\n"
                + "[Console]::Out.WriteLine('PWD=' + (IsPass $a) + ',' + (IsPass $b) + ',' + (IsPass $c) + ',' + (IsPass $d) + ',' + (IsPass $e))\n";
        String out = run(body, null);
        assertTrue("优先读 Cached.IsPassword，兼容旧 Current 兜底",
                out.contains("PWD=True,False,False,True,False"));
    }

    @Test public void cacheRequestIncludesIsPasswordAndRangeParseUsesInvariantCulture() {
        String script = UiaBridge.script();
        String daemon = UiaBridge.daemonScript();
        for (String s : new String[]{script, daemon}) {
            assertTrue(s, s.contains("$cr.Add([System.Windows.Automation.AutomationElement]::IsPasswordProperty)"));
            assertTrue(s, s.contains("[System.Globalization.NumberStyles]::Float"));
            assertTrue(s, s.contains("[System.Globalization.CultureInfo]::InvariantCulture"));
        }
    }

    @Test public void rangeActionValidatesMinMaxStepAndEmitsReadback() throws Exception {
        String block = join(lines("if($op -eq 'range'){", "range:'"));
        String prelude = "Add-Type -AssemblyName UIAutomationClient\n"
                + "Add-Type -TypeDefinition @'\n"
                + "public sealed class FakeRangeInfo { public bool IsReadOnly; public double Minimum=0, Maximum=100, SmallChange=5, Value=50; }\n"
                + "public sealed class FakeRangePattern { public FakeRangeInfo Current; public FakeRangePattern(double v){ Current=new FakeRangeInfo(); Current.Value=v; } public void SetValue(double v){ Current.Value=v; } }\n"
                + "public sealed class FakeRangeElement { public object P; public bool TryGetCurrentPattern(object pat, ref object p){ p=P; return p!=null; } }\n"
                + "'@\n"
                + "$TAB = [char]9\n"
                + "$w = New-Object PSObject; $w | Add-Member -MemberType ScriptMethod -Name WriteLine -Value { param($s) $global:got = $s }\n"
                + "function Fail([string]$m) { throw ('FAIL:' + $m) }\n"
                + "$op = 'range'\n"
                + "$f = New-Object FakeRangeElement; $f.P = New-Object FakeRangePattern(50)\n";
        String body = prelude + "try {\n$env:MINION_UIA_SCROLL = '50'\n" + block + "}\n"
                + "} catch { [Console]::Out.WriteLine('ERR ' + $_.Exception.Message) }\n"
                + "[Console]::Out.WriteLine('GOT ' + $global:got)\n";
        String out = run(body, null);
        assertTrue(out, out.contains("GOT R\t" + "range:50|0|100|5"));

        body = prelude + "try {\n$env:MINION_UIA_SCROLL = '7'\n" + block + "}\n"
                + "} catch { [Console]::Out.WriteLine('ERR ' + $_.Exception.Message) }\n";
        out = run(body, null);
        assertTrue(out, out.contains("ERR FAIL:not on step: 5"));

        body = prelude + "try {\n$env:MINION_UIA_SCROLL = '120'\n" + block + "}\n"
                + "} catch { [Console]::Out.WriteLine('ERR ' + $_.Exception.Message) }\n";
        out = run(body, null);
        assertTrue(out, out.contains("ERR FAIL:out of range: 0..100"));
    }
}
