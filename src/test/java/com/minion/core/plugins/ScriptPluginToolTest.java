package com.minion.core.plugins;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 2026-12-07 内网效能升级 W7（开发说明的 ScriptPluginToolTest）：插件包里 tools/&lt;名&gt;.json 声明的脚本工具。
 * 调用协议（参数走 UTF-8 临时文件）、成果回执、脚本被篡改后拒绝执行、超时强杀整棵进程树、entry 越界直接拒绝。
 * 包目录与工作区目录故意带空格和中文；Python / Git Bash 没装的机器跳过对应运行时。
 */
public class ScriptPluginToolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PARAMETERS = "{\"type\":\"object\",\"properties\":{"
            + "\"name\":{\"type\":\"string\",\"description\":\"文件名\"},\"body\":{\"type\":\"string\"}},\"required\":[\"name\"]}";

    /** 最近一次 tool() 造出来的工作区根与会话临时目录 */
    private Path work, scratch;

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 带空格和中文的包目录 */
    private Path pkg() throws IOException {
        return tmp.newFolder("pkg 中文 空格").toPath();
    }

    private ScriptToolDeclaration declare(Path pkg, String name, String runtime, String entry, String extra)
            throws IOException {
        Path file = pkg.resolve("tools").resolve(name + ".json");
        write(file, "{\"name\":\"" + name + "\",\"description\":\"测试用的脚本工具\",\"runtime\":\"" + runtime
                + "\",\"entry\":\"" + entry + "\",\"parameters\":" + PARAMETERS + extra + "}");
        return ScriptToolDeclaration.parse(file, pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user");
    }

    private ScriptPluginTool tool(ScriptToolDeclaration d, ProjectTrustStore store, boolean readOnlySkipConfirm)
            throws IOException {
        work = tmp.newFolder("工作区 空间").toPath();
        scratch = tmp.newFolder("会话 临时目录").toPath();
        return new ScriptPluginTool(d, store, readOnlySkipConfirm,
                new ScriptToolRunner(new PythonRuntime(""), BashTool::findGitBashPublic),
                new Workspace(work.toString()), scratch);
    }

    private static JsonObject args(String name) {
        return JsonParser.parseString("{\"name\":\"" + name + "\",\"body\":\"会议纪要 正文\"}").getAsJsonObject();
    }

    private static Path python() {
        return new PythonRuntime("").resolve();
    }

    private static boolean await(long millis, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    private static final String PYTHON_SCRIPT =
            "# -*- coding: utf-8 -*-\n"
            + "import io, json, os, sys\n"
            + "with io.open(sys.argv[1], 'r', encoding='utf-8') as f:\n"
            + "    data = json.load(f)\n"
            + "assert sys.argv[1] == os.environ['MINION_INPUT_JSON'], 'argv and env disagree'\n"
            + "assert os.path.isdir(os.environ['MINION_PLUGIN_DIR']), 'MINION_PLUGIN_DIR'\n"
            + "target = os.path.join(os.environ['MINION_WORKSPACE'], data['name'] + '.txt')\n"
            + "with io.open(target, 'w', encoding='utf-8') as f:\n"
            + "    f.write(data['body'])\n"
            + "receipt = {'ok': True, 'output': u'\\u6536\\u5230\\uff1a' + data['name'] + ' cwd=' + os.getcwd(),\n"
            + "           'artifacts': [{'path': os.path.relpath(target), 'title': u'\\u516c\\u6587'}]}\n"
            + "sys.stdout.write(json.dumps(receipt, ensure_ascii=False))\n";

    /** Python 脚本工具：中文参数、中文路径下正确收发 JSON；成果路径带回工具结果 */
    @Test public void pythonScriptRoundTripsChineseArgumentsAndReportsArtifacts() throws Exception {
        Path exe = python();
        Assume.assumeTrue("本机没有 Python，跳过", exe != null);
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo_args.py"), PYTHON_SCRIPT);
        ScriptToolDeclaration d = declare(pkg, "doc_check", "python", "scripts/echo_args.py", ",\"readOnly\":true");
        assertEquals("plugin_demo_doc_check", d.toolName);
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        ScriptPluginTool tool = tool(d, store, true);

        ToolResult r = tool.execute(args("测试 文件"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("收到：测试 文件"));
        assertTrue("脚本的工作目录是工作区当前目录: " + r.output,
                r.output.toLowerCase().contains(("cwd=" + work).toLowerCase()));
        assertEquals(1, r.artifacts.size());
        assertEquals("公文", r.artifacts.get(0).title);
        Path produced = work.resolve(r.artifacts.get(0).path);
        assertEquals("会议纪要 正文", new String(Files.readAllBytes(produced), StandardCharsets.UTF_8));
        assertTrue(r.output, r.output.contains("[成果文件]") && r.output.contains(r.artifacts.get(0).path));
        assertTrue("临时输入文件用完即删", noLeftover(scratch, "script-input-"));
    }

    private static boolean noLeftover(Path dir, String prefix) {
        String[] names = dir.toFile().list();
        if (names == null) return true;
        for (String name : names) if (name.startsWith(prefix)) return false;
        return true;
    }

    /** 批准后脚本内容变了：指纹失配，不起进程；改回原样则旧批准继续有效 */
    @Test public void tamperedScriptIsRefused() throws Exception {
        if (!windows()) return;
        Path pkg = pkg();
        String v1 = "@echo off\r\necho v1> \"%MINION_PLUGIN_DIR%\\ran.txt\"\r\n";
        write(pkg.resolve("scripts/echo.cmd"), v1);
        ScriptToolDeclaration d = declare(pkg, "stamp", "cmd", "scripts/echo.cmd", "");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        Path marker = pkg.resolve("ran.txt");
        ScriptPluginTool tool = tool(d, store, true);

        // 脚本目录里后来多了一个公共模块：要执行的代码可能变了，旧批准不作数
        write(pkg.resolve("scripts/common.py"), "# v1\n");
        ToolResult helperAdded = tool.execute(args("x"));
        assertFalse(helperAdded.output, helperAdded.ok);
        assertTrue(helperAdded.noSideEffect);
        assertTrue(helperAdded.output, helperAdded.output.contains("重新批准前不执行"));
        assertFalse("被拒绝的调用没有起过进程", Files.exists(marker));
        store.approve(d.spec());

        write(pkg.resolve("scripts/echo.cmd"), "@echo off\r\necho v2> \"%MINION_PLUGIN_DIR%\\ran.txt\"\r\n");
        ToolResult tampered = tool.execute(args("x"));
        assertFalse(tampered.output, tampered.ok);
        assertTrue(tampered.output, tampered.output.contains("/plugin approve demo"));
        assertFalse("改过的脚本一个字节都不执行", Files.exists(marker));

        // 脚本目录里出现 Python 字节码缓存（2026-12-09 审计 P0-2）：它不进指纹，Python 却拿它代替同名的 .py 执行。
        // 每次调用都重新枚举脚本目录，出现即不可信；原因要说出来，删掉之后旧批准继续有效
        Path pycache = pkg.resolve("scripts/__pycache__");
        write(pycache.resolve("common.cpython-37.pyc"), "x");
        write(pkg.resolve("scripts/echo.cmd"), v1);
        ToolResult cached = tool.execute(args("x"));
        assertFalse(cached.output, cached.ok);
        assertTrue(cached.output, cached.output.contains("Python 字节码缓存"));
        assertTrue(cached.noSideEffect);
        deleteTree(pycache);
        ToolResult restored = tool.execute(args("x"));
        assertTrue(restored.output, restored.ok);
        assertTrue(Files.isRegularFile(marker));
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        List<Path> paths = new ArrayList<Path>();
        try (java.util.stream.Stream<Path> walk = Files.walk(path)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(paths::add);
        }
        for (Path p : paths) Files.delete(p);
    }

    /** 脚本目录里带着字节码缓存的声明，解析时就不认（消息里说明原因）；去掉之后认 */
    @Test public void aDeclarationNextToBytecodeCacheIsSkipped() throws Exception {
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo.cmd"), "@echo off\r\n");
        write(pkg.resolve("tools/stamp.json"), "{\"name\":\"stamp\",\"description\":\"测试用的脚本工具\",\"runtime\":\"cmd\","
                + "\"entry\":\"scripts/echo.cmd\",\"parameters\":" + PARAMETERS + "}");
        write(pkg.resolve("scripts/__pycache__/common.cpython-37.pyc"), "x");
        List<String> issues = new ArrayList<String>();
        assertTrue(ScriptToolDeclaration.loadTools(pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user", issues).isEmpty());
        assertEquals(1, issues.size());
        assertTrue(issues.get(0), issues.get(0).contains("已跳过") && issues.get(0).contains("Python 字节码缓存（scripts/__pycache__）"));
        deleteTree(pkg.resolve("scripts/__pycache__"));
        write(pkg.resolve("scripts/common.pyc"), "x");                         // 散着的 .pyc 也一样
        issues.clear();
        assertTrue(ScriptToolDeclaration.loadTools(pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user", issues).isEmpty());
        assertTrue(issues.get(0), issues.get(0).contains("Python 字节码缓存（common.pyc）"));
        Files.delete(pkg.resolve("scripts/common.pyc"));
        assertEquals(1, ScriptToolDeclaration.loadTools(pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user", issues).size());
    }

    /**
     * 2026-12-10 复核：入口就在包目录根上时，以前同目录的字节码缓存没人看——Python 跑 tool.py 之前会先找
     * {@code __pycache__/tool.<版本>.pyc}，对得上源码的时间和大小就拿它代替源码。能盖过入口的那一个出现即不可信；
     * 包根里别的缓存盖不过入口（Hook 的脚本 import 同目录模块就会写出来），不算
     */
    @Test public void aCacheThatCouldShadowARootEntryIsSkipped() throws Exception {
        Path pkg = pkg();
        write(pkg.resolve("echo.cmd"), "@echo off\r\n");
        write(pkg.resolve("tools/stamp.json"), "{\"name\":\"stamp\",\"description\":\"测试用的脚本工具\",\"runtime\":\"cmd\","
                + "\"entry\":\"echo.cmd\",\"parameters\":" + PARAMETERS + "}");
        List<String> issues = new ArrayList<String>();
        write(pkg.resolve("__pycache__/helper.cpython-37.pyc"), "x");
        assertEquals("别的名字的缓存盖不过入口", 1,
                ScriptToolDeclaration.loadTools(pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user", issues).size());
        assertTrue(issues.toString(), issues.isEmpty());

        write(pkg.resolve("__pycache__/echo.cpython-37.pyc"), "x");
        issues.clear();
        assertTrue(ScriptToolDeclaration.loadTools(pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user", issues).isEmpty());
        assertEquals(1, issues.size());
        assertTrue(issues.get(0), issues.get(0).contains("已跳过")
                && issues.get(0).contains("Python 字节码缓存（__pycache__/echo.cpython-37.pyc）"));

        Files.delete(pkg.resolve("__pycache__/echo.cpython-37.pyc"));
        assertEquals("删掉之后认", 1,
                ScriptToolDeclaration.loadTools(pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user", issues).size());
    }

    /** 同上，运行时的那一半：批准之后包根里出现能盖过入口的缓存，每次调用前重新枚举时发现，不起进程；删掉后旧批准继续有效 */
    @Test public void aCacheThatAppearsBesideTheRootEntryVoidsTheApprovalUntilRemoved() throws Exception {
        if (!windows()) return;
        Path pkg = pkg();
        String body = "@echo off\r\necho v1> \"%MINION_PLUGIN_DIR%\\ran.txt\"\r\n";
        write(pkg.resolve("echo.cmd"), body);
        ScriptToolDeclaration d = declare(pkg, "stamp", "cmd", "echo.cmd", "");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        ScriptPluginTool tool = tool(d, store, true);
        assertTrue(tool.execute(args("x")).output, tool.execute(args("x")).ok);

        write(pkg.resolve("__pycache__/helper.cpython-37.pyc"), "x");       // 别的名字：盖不过入口
        assertTrue("与入口无关的缓存不影响", tool.execute(args("x")).ok);
        write(pkg.resolve("__pycache__/echo.cpython-37.pyc"), "x");
        ToolResult cached = tool.execute(args("x"));
        assertFalse(cached.output, cached.ok);
        assertTrue(cached.output, cached.output.contains("Python 字节码缓存（__pycache__/echo.cpython-37.pyc）"));
        assertTrue(cached.noSideEffect);

        deleteTree(pkg.resolve("__pycache__"));
        assertTrue("删掉之后旧批准继续有效", tool.execute(args("x")).ok);
    }

    /** 审计 P0-2：minion 起的 Python 不往脚本目录写字节码缓存。入口 import 了同目录的公共模块，
     *  以前第一次运行就在 scripts/__pycache__ 下生成 .pyc；现在脚本目录里出现字节码缓存这份声明就不可信，
     *  所以必须自己先不写 */
    @Test public void pythonScriptDoesNotLeaveBytecodeCacheBehind() throws Exception {
        Path exe = python();
        Assume.assumeTrue("本机没有 Python，跳过", exe != null);
        Path pkg = pkg();
        write(pkg.resolve("scripts/common.py"), "# -*- coding: utf-8 -*-\nVALUE = u'common'\n");
        write(pkg.resolve("scripts/echo_args.py"), PYTHON_SCRIPT
                + "import common\nassert common.VALUE == 'common', 'sibling module'\n"
                + "assert os.environ.get('PYTHONDONTWRITEBYTECODE') == '1', 'PYTHONDONTWRITEBYTECODE not passed'\n");
        ScriptToolDeclaration d = declare(pkg, "doc_check", "python", "scripts/echo_args.py", ",\"readOnly\":true");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        String approved = d.spec().fingerprint();
        ScriptPluginTool tool = tool(d, store, true);

        ToolResult r = tool.execute(args("测试 文件"));
        assertTrue(r.output, r.ok);
        assertFalse("没有留下 __pycache__", Files.exists(pkg.resolve("scripts/__pycache__")));
        assertNotNull("脚本目录还核对得了", d.spec());
        assertEquals("旧批准继续有效", approved, d.spec().fingerprint());
        assertTrue(store.isTrusted(d.spec()));
        assertTrue("第二次调用照旧", tool.execute(args("再来 一次")).ok);
    }

    /** 没批准过：有信任库就绝不执行 */
    @Test public void unapprovedToolNeverRuns() throws Exception {
        if (!windows()) return;
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo.cmd"), "@echo off\r\necho ran> \"%MINION_PLUGIN_DIR%\\ran.txt\"\r\n");
        ScriptToolDeclaration d = declare(pkg, "stamp", "cmd", "scripts/echo.cmd", "");
        ScriptPluginTool tool = tool(d, ProjectTrustStore.load(tmp.newFolder("jar").toPath()), true);
        ToolResult r = tool.execute(args("x"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("/plugin approve demo"));
        assertFalse(Files.exists(pkg.resolve("ran.txt")));
    }

    /** entry 越出包目录、绝对路径、运行时与扩展名对不上、不认识的运行时：声明直接不认 */
    @Test public void badDeclarationsAreRejected() throws Exception {
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo.cmd"), "@echo off\r\n");
        write(pkg.resolve("evil.py"), "print('evil')\n");
        String[][] bad = {
                {"a", "python", "../../evil.py", "越出了包目录"},
                {"b", "python", "../evil.py", "越出了包目录"},
                {"c", "python", pkg.resolve("evil.py").toString().replace('\\', '/'), "相对路径"},
                {"d", "python", "scripts/echo.cmd", "须是 .py"},
                {"e", "node", "scripts/echo.cmd", "runtime 只支持"},
                {"f", "cmd", "scripts/missing.cmd", "不存在"},
                {"g", "cmd", "scripts", "不存在"}};
        for (String[] c : bad) {
            try {
                declare(pkg, c[0], c[1], c[2], "");
                fail(c[0] + " 应当被拒绝");
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains(c[3]));
            }
        }
        // 以数字开头的 name
        try {
            declare(pkg, "9bad", "cmd", "scripts/echo.cmd", "");
            fail("以数字开头的 name 应当被拒绝");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("name 须以字母开头"));
        }
        // schema 里 required 引用了没声明的参数
        try {
            Path file = pkg.resolve("tools/x.json");
            write(file, "{\"name\":\"x\",\"description\":\"d\",\"runtime\":\"cmd\",\"entry\":\"scripts/echo.cmd\","
                    + "\"parameters\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"required\":[\"b\"]}}");
            ScriptToolDeclaration.parse(file, pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user");
            fail("required 里的 b 没有声明");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("声明过的参数名"));
        }
        // 超时越界
        try {
            declare(pkg, "y", "cmd", "scripts/echo.cmd", ",\"timeoutSeconds\":0");
            fail("timeoutSeconds=0 应当被拒绝");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("timeoutSeconds"));
        }
        ScriptToolDeclaration ok = declare(pkg, "fine", "cmd", "scripts/echo.cmd", "");
        assertEquals("plugin_demo_fine", ok.toolName);
        assertEquals("plugin:demo:tool:fine", ok.spec().id);
    }

    /** 按 schema 校验参数：必填、类型、枚举、additionalProperties=false 时的未声明参数 */
    @Test public void argumentsAreValidatedAgainstTheSchema() throws Exception {
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo.cmd"), "@echo off\r\n");
        ScriptToolDeclaration d = declare(pkg, "check", "cmd", "scripts/echo.cmd", "");
        assertTrue(d.validate(args("x")).ok);
        assertEquals("缺少必填参数: name", d.validate(JsonParser.parseString("{\"body\":\"b\"}").getAsJsonObject()).message);
        assertEquals("参数 name: 须是 string 类型",
                d.validate(JsonParser.parseString("{\"name\":3}").getAsJsonObject()).message);
        Path file = pkg.resolve("tools/strict.json");
        write(file, "{\"name\":\"strict\",\"description\":\"d\",\"runtime\":\"cmd\",\"entry\":\"scripts/echo.cmd\","
                + "\"parameters\":{\"type\":\"object\",\"properties\":{\"level\":{\"type\":\"integer\",\"enum\":[1,2,3]},"
                + "\"flag\":{\"type\":\"boolean\"}},\"required\":[\"level\"],\"additionalProperties\":false}}");
        ScriptToolDeclaration strict = ScriptToolDeclaration.parse(file, pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user");
        assertTrue(strict.validate(JsonParser.parseString("{\"level\":2}").getAsJsonObject()).ok);
        assertEquals("参数 level: 须是 integer 类型",
                strict.validate(JsonParser.parseString("{\"level\":1.5}").getAsJsonObject()).message);
        assertEquals("参数 level: 取值须在 [1,2,3] 之内",
                strict.validate(JsonParser.parseString("{\"level\":9}").getAsJsonObject()).message);
        assertEquals("参数 flag: 须是 boolean 类型",
                strict.validate(JsonParser.parseString("{\"level\":1,\"flag\":\"yes\"}").getAsJsonObject()).message);
        assertEquals("未声明的参数: extra（可用: level, flag）",
                strict.validate(JsonParser.parseString("{\"level\":1,\"extra\":1}").getAsJsonObject()).message);
        assertTrue("没写 additionalProperties 的按 JSON Schema 默认口径放行未声明参数",
                d.validate(JsonParser.parseString("{\"name\":\"x\",\"extra\":1}").getAsJsonObject()).ok);
        assertFalse("工具的 validateInput 就是这份校验", tool(d, null, false).validateInput(new JsonObject()).ok);
    }

    /** 免确认只认「声明只读 + 批准仍然有效 + 配置打开」；声明 highRisk=true 或没有信任库的永远确认 */
    @Test public void onlyApprovedReadOnlyToolsMaySkipConfirmation() throws Exception {
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo.cmd"), "@echo off\r\n");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        ScriptToolDeclaration plain = declare(pkg, "plain", "cmd", "scripts/echo.cmd", "");
        ScriptToolDeclaration readOnly = declare(pkg, "reader", "cmd", "scripts/echo.cmd", ",\"readOnly\":true");
        ScriptToolDeclaration cautious = declare(pkg, "cautious", "cmd", "scripts/echo.cmd", ",\"readOnly\":true,\"highRisk\":true");
        assertTrue(new ScriptPluginTool(plain, store, true, null, null, null).isHighRisk(new JsonObject()));
        assertTrue("没批准：不免确认", new ScriptPluginTool(readOnly, store, true, null, null, null).isHighRisk(new JsonObject()));
        assertTrue("配置关着：不免确认", new ScriptPluginTool(readOnly, store, false, null, null, null).isHighRisk(new JsonObject()));
        store.approve(readOnly.spec());
        store.approve(cautious.spec());
        assertFalse(new ScriptPluginTool(readOnly, store, true, null, null, null).isHighRisk(new JsonObject()));
        assertTrue("声明 highRisk=true 的永远确认", new ScriptPluginTool(cautious, store, true, null, null, null).isHighRisk(new JsonObject()));
        assertTrue("没有信任库（复核关闭）：不免确认", new ScriptPluginTool(readOnly, null, true, null, null, null).isHighRisk(new JsonObject()));
        for (ScriptToolDeclaration d : new ScriptToolDeclaration[]{plain, readOnly, cautious}) {
            ScriptPluginTool tool = new ScriptPluginTool(d, store, true, null, null, null);
            assertFalse("脚本工具不自述只读（拿写锁、计划回合不跑）", tool.isReadOnly(new JsonObject()));
            assertFalse(tool.isConcurrencySafe(new JsonObject()));
        }
        assertTrue(new ScriptPluginTool(plain, store, true, null, null, null).isDestructive(new JsonObject()));
        assertFalse(new ScriptPluginTool(readOnly, store, true, null, null, null).isDestructive(new JsonObject()));
        ScriptPluginTool tool = new ScriptPluginTool(readOnly, store, true, null, null, null);
        assertEquals("plugin_demo_reader（插件 demo 的脚本工具：cmd scripts/echo.cmd）", tool.riskDetail(new JsonObject()));
        assertEquals("demo", tool.ownerKey());
        assertTrue(tool.description().startsWith("脚本工具（插件 demo）：测试用的脚本工具"));
    }

    /** 改名后的 ping 当泄漏的孙进程：用 CSV 格式的 tasklist 按全名找（默认表格会截断长进程名） */
    private Path leakExe() throws Exception {
        String systemRoot = System.getenv("SystemRoot");
        Path ping = Paths.get(systemRoot == null ? "C:\\Windows" : systemRoot, "System32", "ping.exe");
        Assume.assumeTrue("找不到 ping.exe，跳过", Files.isRegularFile(ping));
        Path leak = tmp.getRoot().toPath().resolve("leak" + System.nanoTime() + ".exe");
        Files.copy(ping, leak);
        return leak;
    }

    private static boolean running(Path exe) throws Exception {
        String name = exe.getFileName().toString();
        Process p = new ProcessBuilder("tasklist", "/FI", "IMAGENAME eq " + name, "/FO", "CSV", "/NH")
                .redirectErrorStream(true).start();
        String out;
        try (InputStream in = p.getInputStream()) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) >= 0) buffer.write(b, 0, n);
            out = new String(buffer.toByteArray(), Charset.defaultCharset());
        }
        p.waitFor();
        return out.contains("\"" + name + "\"");
    }

    private void killQuietly(Path exe) throws Exception {
        new ProcessBuilder("taskkill", "/IM", exe.getFileName().toString(), "/F")
                .redirectErrorStream(true).start().waitFor();
    }

    /** 这个进程已经不在了（给 await 用；等待期间线程被中断就当作还在） */
    private static BooleanSupplier dead(Path exe) {
        return () -> {
            try {
                return !running(exe);
            } catch (Exception failed) {
                return false;
            }
        };
    }

    /** 超时强杀：脚本起了后台孙进程又自己拖时间，超时后整棵树都要没 */
    @Test public void timeoutKillsTheWholeProcessTree() throws Exception {
        if (!windows()) return;
        Path leak = leakExe();
        Path pkg = pkg();
        write(pkg.resolve("scripts/slow.cmd"), "@echo off\r\nstart /b \"\" \"" + leak + "\" -n 60 127.0.0.1\r\n"
                + "ping -n 40 127.0.0.1 >nul\r\n");
        ScriptToolDeclaration d = declare(pkg, "slow", "cmd", "scripts/slow.cmd", ",\"timeoutSeconds\":2");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        try {
            long started = System.currentTimeMillis();
            ToolResult r = tool(d, store, false).execute(args("x"));
            long elapsed = System.currentTimeMillis() - started;
            assertFalse(r.ok);
            assertTrue(r.output, r.output.contains("脚本超过 2 秒没有结束，已终止"));
            assertTrue("超时后应及时返回: " + elapsed + "ms", elapsed < 20_000);
            assertTrue("脚本拉起的后台进程随整棵树一起结束", await(10_000, dead(leak)));
        } finally {
            killQuietly(leak);
        }
    }

    /** 审计 P1 #13：等待期间线程被中断——进程树清掉之外，输出落盘文件也要关掉并删除，不在会话临时目录里留半截文件
     *  （以前这条路径不关输出：writer 一直开着，文件留在目录里） */
    @Test public void anInterruptedRunLeavesNoDumpFileBehind() throws Exception {
        if (!windows()) return;
        Path pkg = pkg();
        write(pkg.resolve("scripts/slow.cmd"), "@echo off\r\necho started\r\nping -n 60 127.0.0.1 >nul\r\n");
        ScriptToolDeclaration d = declare(pkg, "slow", "cmd", "scripts/slow.cmd", "");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        ScriptPluginTool tool = tool(d, store, false);
        final java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread run = new Thread(() -> {
            try {
                tool.execute(args("x"));
                failure.set(new AssertionError("被中断的调用不该正常返回"));
            } catch (InterruptedException cancelled) { /* 预期 */
            } catch (Throwable t) { failure.set(t); }
        }, "minion-script-test-run");
        run.start();
        assertTrue("落盘文件应及时建出来", await(15_000, () -> dumpExists(scratch)));
        run.interrupt();
        run.join(30_000);
        assertFalse("被中断的调用应及时结束", run.isAlive());
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertTrue("被中断的调用不留落盘文件: " + java.util.Arrays.toString(scratch.toFile().list()),
                noLeftover(scratch, "script-tool-"));
        assertTrue("临时输入文件用完即删", noLeftover(scratch, "script-input-"));
    }

    private static boolean dumpExists(Path dir) {
        String[] names = dir.toFile().list();
        if (names == null) return false;
        for (String name : names) if (name.startsWith("script-tool-") && name.endsWith(".txt")) return true;
        return false;
    }

    /** 脚本正常退出时留在后台的孙进程也一并结束（Job 随进程关闭），输出管道不被拖住 */
    @Test public void backgroundChildrenDieWhenTheScriptReturns() throws Exception {
        if (!windows()) return;
        Path leak = leakExe();
        Path pkg = pkg();
        write(pkg.resolve("scripts/leaky.cmd"), "@echo off\r\nstart /b \"\" \"" + leak + "\" -n 60 127.0.0.1\r\necho done\r\n");
        ScriptToolDeclaration d = declare(pkg, "leaky", "cmd", "scripts/leaky.cmd", "");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        try {
            long started = System.currentTimeMillis();
            ToolResult r = tool(d, store, false).execute(args("x"));
            assertTrue(r.output, r.ok);
            assertTrue("孙进程占着管道时也不能白等: " + (System.currentTimeMillis() - started) + "ms",
                    System.currentTimeMillis() - started < 15_000);
            assertTrue(await(10_000, dead(leak)));
        } finally {
            killQuietly(leak);
        }
    }

    /** cmd 运行时：.cmd 经固定包装脚本调用，带空格中文的入口与输入文件路径经环境变量传递不被拆碎 */
    @Test public void cmdRuntimeHandlesSpacedChinesePaths() throws Exception {
        if (!windows()) return;
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo args.cmd"), "@echo off\r\necho arg=%~1\r\necho entry=%MINION_ENTRY%\r\n"
                + "echo dir=%MINION_PLUGIN_DIR%\r\necho workspace=%MINION_WORKSPACE%\r\necho cwd=%CD%\r\n");
        ScriptToolDeclaration d = declare(pkg, "echo", "cmd", "scripts/echo args.cmd", "");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        ScriptPluginTool tool = tool(d, store, false);
        ToolResult r = tool.execute(args("x"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("arg=") && r.output.contains("script-input-") && r.output.contains(".json"));
        assertTrue(r.output, r.output.contains("entry=" + d.entry));
        assertTrue(r.output, r.output.contains("dir=" + pkg.toAbsolutePath().normalize()));
        assertTrue(r.output, r.output.contains("workspace=" + work));
        assertTrue("脚本的工作目录是工作区当前目录", r.output.toLowerCase().contains(("cwd=" + work).toLowerCase()));
        assertTrue("临时输入文件与包装脚本用完即删",
                noLeftover(scratch, "script-input-") && noLeftover(scratch, "script-tool-"));
    }

    /** PowerShell 运行时：输出统一 UTF-8，脚本的 exit 码原样带回 */
    @Test public void powershellRuntimeOutputsUtf8AndKeepsTheExitCode() throws Exception {
        if (!windows()) return;
        Path pkg = pkg();
        // Win7 的 PowerShell 2.0 没有 Get-Content -Raw：用 .NET 直接读；.ps1 带 BOM，中文才不会被按 ANSI 读坏
        write(pkg.resolve("scripts/echo.ps1"), "\uFEFFparam([string]$InputJson)\n"
                + "$text = [System.IO.File]::ReadAllText($InputJson, [System.Text.Encoding]::UTF8)\n"
                + "$r = $text | ConvertFrom-Json\n"
                + "Write-Output (\"收到：\" + $r.name)\n"
                + "exit 3\n");
        ScriptToolDeclaration d = declare(pkg, "ps", "powershell", "scripts/echo.ps1", "");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        ToolResult r = tool(d, store, false).execute(args("测试"));
        assertFalse("脚本 exit 3", r.ok);
        assertTrue(r.output, r.output.startsWith("脚本退出码 3"));
        assertTrue(r.output, r.output.contains("收到：测试"));
    }

    /** bash 运行时（随包 Git Bash）：路径参数经 MSYS 转换后仍可用，中文原样 */
    @Test public void bashRuntimePassesChineseArgumentsThrough() throws Exception {
        Assume.assumeTrue("本机没有 Git Bash，跳过", BashTool.findGitBashPublic() != null);
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo.sh"), "#!/usr/bin/env bash\ncat \"$1\"\nprintf '\\nworkspace=%s\\n' \"$MINION_WORKSPACE\"\n");
        ScriptToolDeclaration d = declare(pkg, "sh", "bash", "scripts/echo.sh", "");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        ToolResult r = tool(d, store, false).execute(args("测试"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("\"name\":\"测试\"") && r.output.contains("\"body\":\"会议纪要 正文\""));
    }

    /** 输出编码探测：合法 UTF-8 按 UTF-8 解，其余按 GBK；探测段切在多字节字符中间也不误判，探测不吞内容 */
    @Test public void outputEncodingIsDetected() throws Exception {
        assertEquals(StandardCharsets.UTF_8, ScriptToolRunner.detect(new BufferedInputStream(
                new ByteArrayInputStream("收到：测试".getBytes(StandardCharsets.UTF_8)))));
        assertEquals(StandardCharsets.UTF_8, ScriptToolRunner.detect(new BufferedInputStream(
                new ByteArrayInputStream("plain ascii".getBytes(StandardCharsets.UTF_8)))));
        Charset gbk = Charset.forName("GBK");
        assertEquals(gbk, ScriptToolRunner.detect(new BufferedInputStream(new ByteArrayInputStream("收到：测试".getBytes(gbk)))));
        byte[] text = "中文输出abc".getBytes(StandardCharsets.UTF_8);
        byte[] longUtf8 = new byte[9000];
        for (int i = 0; i < longUtf8.length; i++) longUtf8[i] = text[i % text.length];
        BufferedInputStream in = new BufferedInputStream(new ByteArrayInputStream(longUtf8));
        assertEquals("探测段末尾切在多字节字符中间也算 UTF-8", StandardCharsets.UTF_8, ScriptToolRunner.detect(in));
        int total = 0, n;
        while (total < longUtf8.length && (n = in.read(longUtf8, total, longUtf8.length - total)) >= 0) total += n;
        assertEquals("探测之后整段内容仍在流里", 9000, total);
    }

    /** 纯文本输出 + 非零退出码；长得像 JSON 但不是回执的输出按纯文本处理 */
    @Test public void plainTextAndNonReceiptOutputArePassedThrough() throws Exception {
        if (!windows()) return;
        Path pkg = pkg();
        write(pkg.resolve("scripts/plain.cmd"), "@echo off\r\necho hello\r\necho {\"x\":1}\r\nexit /b 7\r\n");
        ScriptToolDeclaration d = declare(pkg, "plain", "cmd", "scripts/plain.cmd", "");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        store.approve(d.spec());
        ToolResult r = tool(d, store, false).execute(args("x"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.startsWith("脚本退出码 7"));
        assertTrue(r.output, r.output.contains("hello") && r.output.contains("{\"x\":1}"));
        assertNull(r.artifacts);
    }

    /** tools 目录里的坏声明只跳过自己；技能来源的声明工具名与编号带 skill 前缀 */
    @Test public void badDeclarationsAreSkippedAndSkillToolsGetTheirPrefix() throws Exception {
        Path pkg = pkg();
        write(pkg.resolve("scripts/echo.cmd"), "@echo off\r\n");
        List<String> issues = new ArrayList<String>();
        for (int i = 0; i < 17; i++)
            write(pkg.resolve("tools/t" + i + ".json"), "{\"name\":\"t" + i + "\",\"description\":\"d\",\"runtime\":\"cmd\","
                    + "\"entry\":\"scripts/echo.cmd\",\"parameters\":" + PARAMETERS + "}");
        write(pkg.resolve("tools/broken.json"), "{\"name\":\"broken\"}");
        write(pkg.resolve("tools/notjson.json"), "{not json");
        List<ScriptToolDeclaration> all = ScriptToolDeclaration.loadTools(pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user", issues);
        assertEquals(17, all.size());
        assertEquals(issues.toString(), 2, issues.size());
        assertTrue(issues.get(0), issues.get(0).contains("插件 demo 的脚本工具 tools/broken.json 已跳过：缺少 description"));
        assertTrue(issues.get(1), issues.get(1).contains("tools/notjson.json 已跳过：不是合法的 JSON"));
        assertEquals(16, ScriptToolDeclaration.MAX_PER_PACKAGE);

        Path skill = tmp.newFolder("skillpkg").toPath();
        write(skill.resolve("scripts/echo.cmd"), "@echo off\r\n");
        write(skill.resolve("tools/echo.json"), "{\"name\":\"echo\",\"description\":\"d\",\"runtime\":\"cmd\","
                + "\"entry\":\"scripts/echo.cmd\",\"parameters\":" + PARAMETERS + "}");
        ScriptToolDeclaration s = ScriptToolDeclaration.loadTools(skill, ScriptToolDeclaration.KIND_SKILL, "doc-tools", "user", issues).get(0);
        assertEquals("skill_doc_tools_echo", s.toolName);
        assertEquals("skill:doc-tools", s.ownerKey());
        assertEquals("skill:doc-tools:tool:echo", s.spec().id);
    }

    /** W8：所属插件的权限声明记录每次执行前与脚本指纹一起复核——声明变了、批准撤销了，脚本批准还在也不执行 */
    @Test public void thePluginsPermissionRecordIsRecheckedBeforeEveryRun() throws Exception {
        Assume.assumeTrue("脚本用 cmd 运行时，只在 Windows 上跑", windows());
        Path pkg = pkg();
        write(pkg.resolve("scripts/stamp.cmd"), "@echo off\r\necho ran> \"%MINION_WORKSPACE%\\ran.txt\"\r\necho done\r\n");
        ScriptToolDeclaration d = declare(pkg, "stamp", "cmd", "scripts/stamp.cmd", ",\"readOnly\":true");
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder("jar").toPath());
        d.permissionSpec = PluginPermissions.parse(JsonParser.parseString(
                "{\"fsRead\":[\"workspace\"],\"fsWrite\":[],\"exec\":true,\"network\":[],\"mcp\":false}")).spec(pkg, "demo");
        store.approve(d.spec());                       // 脚本自己批准了
        ScriptPluginTool tool = tool(d, store, true);  // 只读免确认开着
        Path ran = work.resolve("ran.txt");

        ToolResult refused = tool.execute(args("测试"));
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.output, refused.output.contains("所属插件的权限声明在批准之后发生了变化"));
        assertFalse("权限声明没批准：脚本没跑", Files.exists(ran));
        assertTrue("权限声明没批准：即使只读也不免确认", tool.isHighRisk(args("测试")));

        store.approve(d.permissionSpec);
        assertFalse("权限声明批准后，只读工具按配置免确认", tool.isHighRisk(args("测试")));
        assertTrue(tool.execute(args("测试")).ok);
        assertTrue(Files.exists(ran));

        // 批准被撤销：下次调用不执行（脚本自己的批准还在）
        assertTrue(store.remove(com.minion.core.security.TrustedExecutable.TYPE_PLUGIN, PluginPermissions.id("demo")));
        Files.delete(ran);
        refused = tool.execute(args("测试"));
        assertFalse(refused.output, refused.ok);
        assertFalse("权限声明撤销后脚本没跑", Files.exists(ran));
    }
}
