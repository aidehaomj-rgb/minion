package com.minion.core.plugins;

import com.google.gson.JsonObject;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 2026-12-14 能力补齐 WP15：脚本工具子进程的环境变量从零搭。
 * 只有系统基础项和声明里写明的变量到得了脚本；模型密钥、代理凭据、各种 token（连同大小写变体）都到不了。
 * 变量名进批准材料和指纹，值哪儿都不进；声明的必填变量在宿主里没有值时报出来、不放行。
 * 宿主环境用注入的假表（带假密钥），不起真模型、不出本机；真起进程的那几条只用 cmd，别的系统上跳过。
 */
public class ScriptToolEnvironmentTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PARAMETERS = "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}}}";
    private static final String SECRET = "ghp_fake_token_value", MODEL_KEY = "sk-fake-model-key-value", DECLARED = "visible-when-declared";
    /** 把它看得到的几个变量原样打出来（没定义的变量 cmd 原样留着 %名字%） */
    private static final String ENV_SCRIPT = "@echo off\r\necho secret=[%GITHUB_TOKEN%]\r\necho declared=[%WP15_ONLY_FOR_TEST%]\r\n"
            + "echo key=[%MINION_MODEL_KEY%]\r\necho dir=%MINION_PLUGIN_DIR%\r\necho path=[%PATH%]\r\n";
    private static final String FAIL_SCRIPT = "@echo off\r\necho boom\r\nexit /b 3\r\n";

    /** 一份带假密钥（各种大小写写法都有）的宿主环境 */
    private static Map<String, String> fakeHost() {
        Map<String, String> host = new LinkedHashMap<String, String>();
        host.put("Path", "C:\\Windows\\system32");                // 系统基础项：宿主里的写法是 Path
        host.put("SystemRoot", "C:\\Windows");
        host.put("TEMP", "C:\\Temp");
        host.put("USERPROFILE", "C:\\Users\\someone");
        host.put("JAVA_HOME", "C:\\Java");                        // 不是系统基础项：没声明就看不到
        host.put("MINION_MODEL_KEY", MODEL_KEY);
        host.put("minion_config", "model.key=secret");
        host.put("GITHUB_TOKEN", SECRET);
        host.put("openai_api_key", "sk-fake");
        host.put("HTTPS_PROXY", "http://user:password@proxy:8080");
        return host;
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 一项 cmd 脚本工具（envJson 为 null = 不声明任何变量） */
    private ScriptToolDeclaration declare(Path pkg, String name, String envJson, String scriptFile, String scriptText)
            throws IOException {
        write(pkg.resolve("scripts").resolve(scriptFile), scriptText);
        Path file = pkg.resolve("tools").resolve(name + ".json");
        write(file, "{\"name\":\"" + name + "\",\"description\":\"测试用的脚本工具\",\"runtime\":\"cmd\",\"entry\":\"scripts/" + scriptFile
                + "\",\"parameters\":" + PARAMETERS + (envJson == null ? "" : ",\"env\":" + envJson) + "}");
        return ScriptToolDeclaration.parse(file, pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user");
    }

    private ScriptToolDeclaration declare(Path pkg, String name, String envJson) throws IOException {
        return declare(pkg, name, envJson, "env.cmd", ENV_SCRIPT);
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static List<String> upperNames(Map<String, String> env) {
        List<String> names = new ArrayList<String>();
        for (String name : env.keySet()) names.add(name.toUpperCase(Locale.ROOT));
        return names;
    }

    // ==================== 子进程看得到什么 ====================

    @Test public void aScriptOnlySeesSystemBasicsAndWhatItDeclares() throws Exception {
        ScriptToolDeclaration plain = declare(tmp.newFolder("pkg").toPath(), "plain", null);
        Map<String, String> visible = ScriptToolEnvironment.visible(fakeHost(), plain);
        assertEquals(Arrays.asList("PATH", "SYSTEMROOT", "TEMP", "USERPROFILE"), upperNames(visible));
        assertEquals("系统基础项保留宿主里的写法", "C:\\Windows\\system32", visible.get("Path"));
        for (String value : visible.values())
            assertFalse("没有声明就看不到: " + value,
                    value.contains("fake") || value.contains("password") || value.contains("secret") || value.contains("Java"));
        // 声明了的才带过去；声明了而宿主没有的不会凭空出现
        ScriptToolDeclaration needsJava = declare(tmp.newFolder("pkg2").toPath(), "java",
                "{\"JAVA_HOME\":\"required\",\"MAVEN_OPTS\":\"optional\"}");
        visible = ScriptToolEnvironment.visible(fakeHost(), needsJava);
        assertEquals(Arrays.asList("PATH", "SYSTEMROOT", "TEMP", "USERPROFILE", "JAVA_HOME"), upperNames(visible));
        assertEquals("C:\\Java", visible.get("JAVA_HOME"));
    }

    @Test public void declaredNamesAreMatchedWithoutRegardToCaseAndKeptAsTheHostSpellsThem() throws Exception {
        Path pkg = tmp.newFolder("pkg").toPath();
        // 声明里写小写、宿主里是大写（JAVA_HOME 不是系统基础项：认不出就带不过去）
        Map<String, String> host = fakeHost();
        ScriptToolDeclaration lower = declare(pkg, "lower", "{\"java_home\":\"required\"}");
        assertEquals("C:\\Java", ScriptToolEnvironment.visible(host, lower).get("JAVA_HOME"));
        assertTrue(lower.missingEnv(host).isEmpty());
        // 反过来：宿主里写小写、声明里是大写；带过去时保留宿主里的写法
        host.remove("JAVA_HOME");
        host.put("java_home", "C:\\Java-Lower");
        ScriptToolDeclaration upper = declare(pkg, "upper", "{\"JAVA_HOME\":\"required\"}");
        Map<String, String> visible = ScriptToolEnvironment.visible(host, upper);
        assertEquals("C:\\Java-Lower", visible.get("java_home"));
        assertFalse(visible.containsKey("JAVA_HOME"));
        assertTrue(upper.missingEnv(host).isEmpty());
    }

    @Test public void requiredVariablesMissingFromTheHostAreReportedByNameOnly() throws Exception {
        Path pkg = tmp.newFolder("pkg").toPath();
        ScriptToolDeclaration d = declare(pkg, "build",
                "{\"MAVEN_HOME\":\"required\",\"JAVA_HOME\":\"required\",\"MAVEN_OPTS\":\"optional\"}");
        List<String> missing = d.missingEnv(fakeHost());
        assertEquals(Arrays.asList("MAVEN_HOME"), missing);
        assertTrue(d.envNote(), d.envNote().contains("JAVA_HOME（必填）、MAVEN_HOME（必填）、MAVEN_OPTS（可选）"));
        assertTrue(declare(pkg, "plain2", null).missingEnv(fakeHost()).isEmpty());
        assertTrue("可选的缺了不算缺", declare(pkg, "plain3", "{\"MAVEN_HOME\":\"optional\"}").missingEnv(fakeHost()).isEmpty());
    }

    // ==================== 声明进指纹和批准材料，值不进 ====================

    @Test public void envNamesEnterTheFingerprintAndTheApprovalTextButValuesNeverDo() throws Exception {
        Path pkg = tmp.newFolder("pkg").toPath();
        ScriptToolDeclaration plain = declare(pkg, "a", null);
        ScriptToolDeclaration java = declare(pkg, "b", "{\"JAVA_HOME\":\"required\"}");
        // 指纹还含声明的 id 和脚本目录，所以比的是同一个包里同名的那条声明：只改 env 那一段
        ScriptToolDeclaration optional = declare(pkg, "b", "{\"JAVA_HOME\":\"optional\"}");
        assertNotEquals("增减环境变量算换了要执行的东西", plain.spec().fingerprint(),
                declare(pkg, "a", "{\"JAVA_HOME\":\"required\"}").spec().fingerprint());
        assertEquals("必填改成可选不改变脚本能读到什么，不用重新批准", java.spec().fingerprint(), optional.spec().fingerprint());
        assertEquals("同样的声明指纹不变", java.spec().fingerprint(), declare(pkg, "b", "{\"JAVA_HOME\":\"required\"}").spec().fingerprint());
        assertEquals("指纹里只有名字", Collections.singletonMap("JAVA_HOME", ""), java.spec().env);
        assertTrue("没声明 env 的工具指纹和 WP15 之前一样（不用重新批准）", plain.spec().env.isEmpty());
        String detail = PluginLoader.scriptToolDetail(java, 1);
        assertTrue(detail, detail.contains("从宿主环境读取（值不显示）: JAVA_HOME（必填）"));
        assertFalse(PluginLoader.scriptToolDetail(plain, 1).contains("从宿主环境读取"));
    }

    @Test public void badEnvDeclarationsAreRejected() throws Exception {
        Path pkg = tmp.newFolder("pkg").toPath();
        String[][] bad = {
                {"[\"JAVA_HOME\"]", "env 须是 JSON 对象"},
                {"{\"JAVA HOME\":\"required\"}", "变量名"},
                {"{\"MINION_ENTRY\":\"required\"}", "MINION_"},
                {"{\"JAVA_HOME\":\"required\",\"java_home\":\"optional\"}", "重复声明"},
                {"{\"JAVA_HOME\":\"yes\"}", "required"},
                {"{\"JAVA_HOME\":true}", "required"},
        };
        int at = 0;
        for (String[] item : bad) {
            try { declare(pkg, "bad" + at++, item[0]); fail("应当拒绝: " + item[0]); }
            catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains(item[1])); }
        }
        StringBuilder tooMany = new StringBuilder("{");
        for (int i = 0; i <= ScriptToolDeclaration.MAX_ENV; i++)
            tooMany.append(i == 0 ? "" : ",").append("\"VAR_").append(i).append("\":\"optional\"");
        try { declare(pkg, "toomany", tooMany.append("}").toString()); fail("最多 32 个"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("最多声明")); }
    }

    // ==================== 真起一个 cmd 进程 ====================

    /** 宿主环境 = 本机真实的环境 + 几个假密钥（cmd 自己要靠真实的环境才起得来） */
    private static Map<String, String> realHostPlusSecrets() {
        Map<String, String> host = new LinkedHashMap<String, String>(System.getenv());
        host.put("GITHUB_TOKEN", SECRET);
        host.put("WP15_ONLY_FOR_TEST", DECLARED);
        host.put("MINION_MODEL_KEY", MODEL_KEY);
        return host;
    }

    /** 一次测试里可以造好几个工具：信任库、工作区、临时目录每次都是新的 */
    private ScriptPluginTool tool(ScriptToolDeclaration d, boolean fullHostEnv) throws IOException {
        ProjectTrustStore store = ProjectTrustStore.load(tmp.newFolder().toPath());
        store.approve(d.spec());
        final Map<String, String> environment = realHostPlusSecrets();
        return new ScriptPluginTool(d, store, false, new ScriptToolRunner(new PythonRuntime(""), null, fullHostEnv, () -> environment),
                new Workspace(tmp.newFolder().toPath().toString()), tmp.newFolder().toPath());
    }

    /** cmd 里没定义的变量可能原样留着 %名字%，也可能被 call 的二次解析吃成空；两种都说明「没带过来」，所以只认假值不出现 */
    @Test public void aRealScriptCannotSeeSecretsUnlessTheyAreDeclared() throws Exception {
        Assume.assumeTrue("只在 Windows 上跑 cmd 脚本", windows());
        Path pkg = tmp.newFolder("pkg").toPath();                 // 路径不带中文：cmd 回显中文要看代码页，和这里要验的事无关
        String output = tool(declare(pkg, "silent", null), false).execute(new JsonObject()).output;
        assertTrue(output, output.contains("secret=[") && output.contains("declared=[") && output.contains("key=["));
        assertFalse(output + " —— 假密钥一个都不能出现", output.contains(SECRET) || output.contains(MODEL_KEY) || output.contains(DECLARED));
        assertTrue("Minion 自己的变量照常有", output.contains("dir=" + pkg.toAbsolutePath().normalize()));
        assertFalse("系统基础项（PATH）照常有", output.contains("path=[]"));
        // 声明了才带过去；确认卡上写着它要读什么（只有名字）
        ScriptToolDeclaration declared = declare(pkg, "declared", "{\"WP15_ONLY_FOR_TEST\":\"optional\",\"GITHUB_TOKEN\":\"required\"}");
        ScriptPluginTool given = tool(declared, false);
        String card = given.riskDetail(new JsonObject());
        assertTrue(card, card.contains("GITHUB_TOKEN（必填）") && card.contains("WP15_ONLY_FOR_TEST（可选）"));   // 按名字排序
        assertFalse(card.contains(DECLARED));
        String result = given.execute(new JsonObject()).output;
        assertTrue(result, result.contains("declared=[" + DECLARED + "]") && result.contains("secret=[" + SECRET + "]"));
        assertFalse(result + " —— 没声明的仍然看不到", result.contains(MODEL_KEY));
    }

    @Test public void theEscapeHatchRestoresTheFullHostEnvironment() throws Exception {
        Assume.assumeTrue("只在 Windows 上跑 cmd 脚本", windows());
        String legacy = tool(declare(tmp.newFolder("pkg").toPath(), "legacy", null), true).execute(new JsonObject()).output;
        assertTrue("写了 fullHostEnv=true 就是 WP15 之前的做法：宿主有什么脚本就看得到什么",
                legacy.contains("secret=[" + SECRET + "]") && legacy.contains("key=[" + MODEL_KEY + "]") && legacy.contains("declared=[" + DECLARED + "]"));
    }

    @Test public void aFailingScriptThatDeclaredNothingIsToldAboutTheEnvironment() throws Exception {
        Assume.assumeTrue("只在 Windows 上跑 cmd 脚本", windows());
        Path pkg = tmp.newFolder("pkg").toPath();
        ScriptToolDeclaration plain = declare(pkg, "fail", null, "fail.cmd", FAIL_SCRIPT);
        ToolResult failed = tool(plain, false).execute(new JsonObject());
        assertFalse(failed.ok);
        assertTrue(failed.output, failed.output.contains("脚本退出码 3"));
        assertTrue(failed.output, failed.output.contains("没有继承宿主的全部环境变量"));
        assertFalse("退回老做法时不多嘴", tool(plain, true).execute(new JsonObject()).output.contains("没有继承宿主的全部环境变量"));
        assertFalse("声明过变量的不再多嘴", tool(declare(pkg, "fail2", "{\"WP15_ONLY_FOR_TEST\":\"optional\"}", "fail.cmd", FAIL_SCRIPT), false)
                .execute(new JsonObject()).output.contains("没有继承宿主的全部环境变量"));
        assertFalse("成功的时候不多嘴", tool(declare(pkg, "ok", null), false).execute(new JsonObject()).output.contains("没有继承宿主的全部环境变量"));
    }

    /** 每次起脚本进程都先经 ScriptToolEnvironment 定环境；不许哪天又直接拿继承来的环境用 */
    @Test public void theRunnerAlwaysNarrowsTheChildEnvironmentBeforeStartingTheProcess() throws IOException {
        String source = new String(Files.readAllBytes(Paths.get("src/main/java/com/minion/core/plugins/ScriptToolRunner.java")),
                StandardCharsets.UTF_8);
        assertTrue(source.contains("fullHostEnv ? host : ScriptToolEnvironment.visible(host, d)"));
        assertTrue(source.contains("pb.environment().clear()"));
        assertTrue(source.indexOf("prepareEnvironment(pb, d)") < source.indexOf("PythonRuntime.prepareEnvironment(pb, pythonExe)"));
    }
}
