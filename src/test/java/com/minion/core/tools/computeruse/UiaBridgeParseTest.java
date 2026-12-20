package com.minion.core.tools.computeruse;

import org.junit.Test;

import static org.junit.Assert.*;

/** W12：UIA 桥输出的解析、脚本自身的约束。喂进去的文本就是 PowerShell 脚本的真实行格式（开发机 200% 缩放上实测的数据）。 */
public class UiaBridgeParseTest {
    // C: ref, depth, runtimeId, name, typeId, typeName, automationId, className, x, y, w, h, enabled, offscreen, patterns, hwnd
    private static final String ROOT = "C\t1\t0\t42.26152354\t无标题 - 记事本\t50032\tWindow\t\tNotepad\t147\t147\t2160\t1257\tTrue\tFalse\t\t26152354";
    private static final String EDIT = "C\t2\t1\t42.19664444\t\t50033\tPane\t15\tEdit\t160\t244\t2134\t1105\tTrue\tFalse\t\t19664444";
    private static final String STATUS = "C\t3\t1\t42.17370970\t\t50033\tPane\t1025\tmsctls_statusbar32\t160\t1349\t2134\t42\tTrue\tFalse\t\t17370970";
    private static final String TREE = ROOT + "\r\n" + EDIT + "\r\n" + STATUS + "\r\nS\t3\t0\r\nZ\r\n";

    @Test public void treeLinesBecomeControls() {
        UiaBridge.Result r = UiaBridge.parse(TREE);
        assertTrue(r.complete);
        assertNull(r.error);
        assertEquals(3, r.controls.size());
        assertEquals(3, r.count);
        assertFalse(r.truncated);
        UiaBridge.Control root = r.controls.get(0), edit = r.controls.get(1);
        assertEquals(1, root.ref);
        assertEquals(0, root.depth);
        assertEquals("Window", root.controlType);
        assertEquals("无标题 - 记事本", root.name);
        assertEquals("坐标保持 UIA 给的物理像素，换算在外面做", 147, root.x);
        assertEquals(2160, root.w);
        assertEquals(26152354L, root.hwnd);
        assertEquals(2, edit.ref);
        assertEquals(1, edit.depth);
        assertEquals("42.19664444", edit.runtimeId);
        assertEquals("15", edit.automationId);
        assertEquals("Edit", edit.className);
        assertEquals(50033, edit.typeId);
        assertEquals(2134, edit.w);
        assertEquals("承载控件的窗口句柄留给 WM_SETTEXT 兜底用", 19664444L, edit.hwnd);
        assertTrue(edit.enabled);
        assertFalse(edit.offscreen);
        assertFalse("这台机器上传统控件没有任何 Pattern", edit.supports("Invoke"));
        assertFalse(edit.supports("Value"));
    }

    @Test public void patternsAreRecognisedBySuffixSoInvokeAndInvokeXyzCannotBeConfused() {
        UiaBridge.Result r = UiaBridge.parse("C\t1\t0\t42.1\t确定\t50000\tButton\tok\tButton\t10\t10\t100\t40\tTrue\tFalse\tInvoke,Value,\t77\nZ\n");
        assertTrue(r.controls.get(0).supports("Invoke"));
        assertTrue(r.controls.get(0).supports("Value"));
        assertFalse(r.controls.get(0).supports("InvokeX"));
        assertFalse(r.controls.get(0).supports("Val"));
    }

    @Test public void disabledOffscreenAndTruncatedFlagsAreKept() {
        UiaBridge.Result r = UiaBridge.parse("C\t1\t0\t42.1\t保存\t50000\tButton\t\tx\t0\t0\t10\t10\tFalse\tTrue\t\t0\nS\t300\t1\nZ\n");
        assertFalse(r.controls.get(0).enabled);
        assertTrue(r.controls.get(0).offscreen);
        assertTrue(r.truncated);
        assertEquals(300, r.count);
    }

    @Test public void bomCrlfAndStrayLinesAreTolerated() {
        UiaBridge.Result r = UiaBridge.parse("\uFEFF" + TREE.replace("\r\n", "\n") + "\n#< CLIXML\n<Objs Version=\"1.1.0.1\"><S S=\"Error\">x</S></Objs>\n\n");
        assertTrue(r.complete);
        assertEquals(3, r.controls.size());
        assertNull("PowerShell 夹带的进度信息不算报错", r.error);
    }

    @Test public void locateResultCarriesTheHitTestAndThePhysicalCenter() {
        UiaBridge.Result r = UiaBridge.parse("T\t0\t1\t42.19664444\t\t50033\tPane\t15\tEdit\t160\t244\t2134\t1105\tTrue\tFalse\t\t19664444\n"
                + "H\t1\t1227\t796\t\tControlType.Pane\t15\tEdit\nZ\n");
        assertTrue(r.complete);
        assertEquals("42.19664444", r.target.runtimeId);
        assertEquals(160, r.target.x);
        assertTrue(r.inside);
        assertArrayEquals("实测：记事本编辑区的物理像素中心点", new int[] {1227, 796}, new int[] {r.centerX, r.centerY});
        assertEquals("ControlType.Pane", r.hitType);
        assertEquals("Edit", r.hitClass);
        assertEquals("", r.action);
    }

    @Test public void coveredControlsReportWhatIsNowAtThatPoint() {
        UiaBridge.Result r = UiaBridge.parse("T\t0\t1\t42.9\t删除\t50000\tButton\t\tx\t0\t0\t10\t10\tTrue\tFalse\t\t0\n"
                + "H\t0\t5\t5\t确认删除吗\tControlType.Window\t\t#32770\nZ\n");
        assertFalse(r.inside);
        assertEquals("确认删除吗", r.hitName);
        assertEquals("#32770", r.hitClass);
    }

    @Test public void errorLinesAreReportedAndStillComplete() {
        UiaBridge.Result r = UiaBridge.parse("E\tcontrol changed: class\nZ\n");
        assertTrue(r.complete);
        assertEquals("control changed: class", r.error);
        r = UiaBridge.parse("E\tno ValuePattern: use click_control then Keyboard\nZ\n");
        assertEquals("no ValuePattern: use click_control then Keyboard", r.error);
    }

    @Test public void missingEndMarkerMeansTheScriptDidNotFinish() {
        UiaBridge.Result r = UiaBridge.parse(ROOT + "\n" + EDIT + "\n");
        assertFalse("只有前半截输出：进程被杀或还没写完", r.complete);
        assertNull(r.error);
        assertFalse("已收到的控件保留，供排查", r.controls.isEmpty());
        assertFalse(UiaBridge.parse("").complete);
        assertFalse(UiaBridge.parse(null).complete);
    }

    @Test public void malformedLinesAreSkippedRatherThanFatal() {
        String valid = "C\t2\t1\t42.2\t名\t50033\tPane\t\tEdit\t1\t2\t3\t4\tTrue\tFalse\t\t\n";
        UiaBridge.Result r = UiaBridge.parse("C\t1\t0\n"                       // 字段数不够：丢弃
                + "C\tx\ty\tz\t名\t字\n"                                       // 字段数不够：丢弃
                + valid
                + "C\t3\t1\t42.3\t名\t50033\tPane\t\tEdit\t1\t2\t3\t4\tTrue\tFalse\n"   // 少两列：丢弃
                + "C\t4\t1\t42.4\t名\t50033\tPane\t\tEdit\t左\t上\t3\t4\tTrue\tFalse\t\t\n"   // 数字字段坏了：按 0
                + "Z\n");
        assertTrue(r.complete);
        assertEquals(2, r.controls.size());
        UiaBridge.Control c = r.controls.get(0);
        assertEquals(2, c.ref);
        assertEquals("字段够数的正常解析，不受坏行影响", 1, c.x);
        assertEquals(0, c.hwnd);
        assertTrue(c.enabled);
        UiaBridge.Control broken = r.controls.get(1);
        assertEquals("数字字段坏了按 0", 0, broken.x);
        assertEquals(3, broken.w);
    }

    @Test public void actionResultsAreRecorded() {
        UiaBridge.Result r = UiaBridge.parse("T\t0\t0\t42.3\t确定\t50000\tButton\t\tx\t0\t0\t10\t10\tTrue\tFalse\tInvoke,\t0\nR\tinvoke\nZ\n");
        assertEquals("invoke", r.action);
        assertEquals("setValue", UiaBridge.parse("R\tsetValue\nZ\n").action);
    }

    @Test public void embeddedScriptIsAsciiAndFitsTheCommandLine() {
        String script = UiaBridge.script();
        assertTrue("脚本长度=" + script.length(), script.length() <= 11000);
        for (char c : script.toCharArray()) assertTrue("脚本里有非 ASCII 字符：不依赖代码页的约定被破坏 (U+" + Integer.toHexString(c) + ")", c >= 0 && c < 128);
        String encoded = java.util.Base64.getEncoder().encodeToString(script.getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
        assertTrue("编码后 " + encoded.length() + " 字符，要给命令行其余部分留余量", encoded.length() < 30000);
        for (String must : new String[] {"-AssemblyName UIAutomationClient", "ControlViewWalker", "TryGetCurrentPattern",
                "GetUpdatedCache", "New-Object System.Text.UTF8Encoding -ArgumentList $false", "New-Object System.Collections.Stack"})
            assertTrue("脚本应包含 " + must, script.contains(must));
        for (String must : new String[] {"function Rid($el)", "if ($el -eq $null) { return '' }",
                "if ($id -eq $null -or $id.Length -eq 0) { return '' }",
                "if ([string]::IsNullOrEmpty($target)) { Fail 'control not found: empty runtime id' }",
                "$rid -ne '' -and $rid -ceq $target", "$rootRid -ne '' -and $rid -ceq $rootRid"})
            assertTrue("脚本应包含加固片段 " + must, script.contains(must));
        assertFalse("Win7 的 PowerShell 2.0 没有 ConvertTo-Json，脚本里不能出现", script.contains("ConvertTo-Json"));
        assertFalse("Win7 的 .NET 2.0 没有 IsNullOrWhiteSpace，脚本里不能出现", script.contains("IsNullOrWhiteSpace"));
        assertFalse("没有控制台的子进程里这个 setter 会抛异常", script.contains("[Console]::OutputEncoding"));
    }

    @Test public void powershellIsResolvedFromTheSystemDirectory() {
        String path = UiaBridge.powershellPath().replace('/', '\\');
        assertTrue(path, path.endsWith("powershell.exe"));
    }

    @Test public void stderrNoiseIsStripped() {
        assertEquals("", UiaBridge.clean(null));
        assertEquals("", UiaBridge.clean("#< CLIXML\r\n<Objs Version=\"1.1.0.1\">x</Objs>\r\n"));
        assertEquals("与“1”个参数调用“FromHandle”时发生异常 already loaded", UiaBridge.clean("\r\n#< CLIXML\r\n与“1”个参数调用“FromHandle”时发生异常\nalready loaded\n"));
    }

    @Test public void persistentScriptIsAsciiBoundedAndDoesNotExitBetweenRequests() {
        String script = UiaBridge.daemonScript();
        assertTrue("长度=" + script.length(), script.length() <= 11000);
        assertTrue(script.matches("[\\x00-\\x7F]+"));
        assertTrue(script.contains("while (($line = [Console]::In.ReadLine())"));
        assertTrue(script.contains("function Invoke-MinionRequest"));
        assertFalse(script.contains("exit 1"));
        assertTrue("失败必须抛出给单请求 catch", script.contains("function Fail([string]$m) { throw $m }"));
        assertFalse("操作入口里的 Fail 必须被替换成直接写 E 行", script.contains("Fail ($_.Exception.Message)"));
        assertTrue(script.contains("$script:w.WriteLine('E' + $script:TAB + (Clean $_.Exception.Message))"));
        assertTrue("常驻脚本也要带上空 runtimeId 拦截", script.contains("control not found: empty runtime id"));
        assertTrue("常驻脚本也要带上 Rid 加固", script.contains("if ($id -eq $null -or $id.Length -eq 0) { return '' }"));
    }

    @Test public void requestCarriesTheControlIdentityForReverification() {
        UiaBridge.Control c = UiaBridge.parse(TREE).controls.get(1);
        java.util.Map<String, String> env = new java.util.HashMap<String, String>();
        UiaBridge.Request.act("setValue", 26152354L, c, "你好").put(env);
        assertEquals("setValue", env.get("MINION_UIA_OP"));
        assertEquals("26152354", env.get("MINION_UIA_HWND"));
        assertEquals("42.19664444", env.get("MINION_UIA_RUNTIME"));
        assertEquals("50033", env.get("MINION_UIA_TYPE"));
        assertEquals("15", env.get("MINION_UIA_AUTOMATIONID"));
        assertEquals("Edit", env.get("MINION_UIA_CLASS"));
        assertEquals("你好", env.get("MINION_UIA_VALUE"));
        env.clear();
        UiaBridge.Request.tree(7L, 3, 50).put(env);
        assertEquals("tree", env.get("MINION_UIA_OP"));
        assertEquals("3", env.get("MINION_UIA_DEPTH"));
        assertEquals("50", env.get("MINION_UIA_MAX"));
        assertEquals("", env.get("MINION_UIA_VALUE"));
    }

    @Test public void runtimeIdsAreNormalisedAndInvalidOnesBecomeEmpty() {
        assertEquals("42.19664444", UiaBridge.normalizeRuntimeId("42.19664444"));
        assertEquals("42.-1", UiaBridge.normalizeRuntimeId("42.-1"));
        assertEquals("-1.-2", UiaBridge.normalizeRuntimeId("-1.-2"));
        assertEquals(" 42.1 前后空白被去掉", "42.1", UiaBridge.normalizeRuntimeId(" 42.1 "));
        assertEquals("", UiaBridge.normalizeRuntimeId(null));
        assertEquals("", UiaBridge.normalizeRuntimeId(""));
        assertEquals("", UiaBridge.normalizeRuntimeId("   "));
        for (String bad : new String[] {"42..1", "abc", "42.1a", "42.", ".42", "42 .1", "42.-1x", "42,1"})
            assertEquals("非法 runtimeId 应归一为空: " + bad, "", UiaBridge.normalizeRuntimeId(bad));
    }

    @Test public void parsedControlsNormaliseRuntimeIds() {
        UiaBridge.Result r = UiaBridge.parse(
                "C\t1\t0\t 42.19664444 \t记事本\t50032\tWindow\t\tNotepad\t0\t0\t10\t10\tTrue\tFalse\t\t1\n"
                + "C\t2\t1\t42..1\t坏控件\t50033\tPane\t\tEdit\t0\t0\t10\t10\tTrue\tFalse\t\t2\n"
                + "S\t2\t0\nZ\n");
        assertEquals("42.19664444", r.controls.get(0).runtimeId);
        assertEquals("非法格式不参与身份匹配", "", r.controls.get(1).runtimeId);
    }

    @Test public void requestActNormalisesRuntimeIdAndFallsBackNullFields() {
        UiaBridge.Control c = new UiaBridge.Control();
        c.typeId = 50033;
        c.runtimeId = " 42.-1 ";
        c.automationId = null;
        c.className = null;
        UiaBridge.Request r = UiaBridge.Request.act("locate", 1L, c, null);
        java.util.Map<String, String> env = new java.util.HashMap<String, String>();
        r.put(env);
        assertEquals("42.-1", env.get("MINION_UIA_RUNTIME"));
        assertEquals("", env.get("MINION_UIA_AUTOMATIONID"));
        assertEquals("", env.get("MINION_UIA_CLASS"));
        assertEquals("", env.get("MINION_UIA_VALUE"));

        c.runtimeId = "bad..id";
        c.automationId = "15";
        c.className = "Edit";
        env.clear();
        UiaBridge.Request.act("setValue", 2L, c, "值").put(env);
        assertEquals("非法 runtimeId 不下发给桥", "", env.get("MINION_UIA_RUNTIME"));
        assertEquals("15", env.get("MINION_UIA_AUTOMATIONID"));
        assertEquals("Edit", env.get("MINION_UIA_CLASS"));

        env.clear();
        UiaBridge.Request.act("locate", 3L, null, null).put(env);
        assertEquals("target 为 null 不抛 NPE，身份字段留空", "", env.get("MINION_UIA_RUNTIME"));
        assertEquals("", env.get("MINION_UIA_TYPE"));
        assertEquals("", env.get("MINION_UIA_AUTOMATIONID"));
        assertEquals("", env.get("MINION_UIA_CLASS"));
        assertEquals("", env.get("MINION_UIA_VALUE"));
    }

    @Test public void daemonEncodeCarriesScrollAndRangeSlotAndRequestUsesScrollEnv() {
        UiaBridge.Control c = UiaBridge.parse(TREE).controls.get(1);
        UiaBridge.Request range = UiaBridge.Request.act("range", 7L, c, "50.0");
        java.util.Map<String, String> env = new java.util.HashMap<String, String>();
        range.put(env);
        assertEquals("50.0", env.get("MINION_UIA_SCROLL"));
        String encoded = new UiaDaemon("powershell", "script").encode(range);
        String[] parts = encoded.split("\t", -1);
        assertEquals("常驻桥必须发满 10 个槽位（含 SCROLL/RANGE）", 10, parts.length);
        String last = new String(java.util.Base64.getDecoder().decode(parts[9]), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals("50.0", last);
        UiaBridge.Request scroll = UiaBridge.Request.act("scroll", 7L, c, "down:4");
        assertEquals("down:4", scroll.scroll);
    }
}
