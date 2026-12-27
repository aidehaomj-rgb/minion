package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.google.gson.JsonArray;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * P3-B：离线签名打包工具 SitePackSigner。最要紧的是第一组：它自带的解析器和序列化器算出的规范化字节，
 * 必须和 minion 验签用的 SiteManifest.canonicalSiteBytes 逐字节相同，否则它签出来的包一个都导不进去。
 * 档案目录是测试自己的临时目录（BrowserSession.setSites），不碰 BrowserSiteStore.shared()；会话是替身，不连 Chrome。
 */
public class SitePackSignerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String PUBLIC = "public-key.txt", PRIVATE = "private-key-pkcs8.txt";
    /** X.509 SubjectPublicKeyInfo（RSA 2048）固定的开头，用来确认公钥文件确实是这种格式 */
    private static final String X509_RSA_2048_HEAD = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8A";
    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    /** 一份办公 OA 的档案：键是乱的、带缩进和三种空白；JSON 字符串里的反斜杠写成 ~（见 json） */
    private static final String OA = json("{\r\n  \"name\": \"办公OA\",\n"
            + "\t\"origins\": [\"http://oa\"],   \"id\": \"oa\",\n"
            + "  \"entryUrl\": \"http://oa/todo\",\n"
            + "  \"notes\": \"待办在左侧~n办理请假\",\n"
            + "  \"paths\": {\"待办\": \"/todo\"},\n"
            + "  \"selectors\": {\"用户名\": \"#user\"},\n"
            + "  \"timeouts\": {\"defaultLocatorMs\": 8000}\n}");

    private Path ws, sitesDir;
    private BrowserSiteStore store;
    private StubSession session;
    private BrowserConfig config;
    private StubManager manager;

    /** 会话替身：只报当前页面的地址 / 标题和「是不是扁平连接」，不连浏览器 */
    private static class StubSession extends BrowserSession {
        StubSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public String currentPageUrl() { return "http://oa/todo"; }
        @Override public String currentPageTitle() { return "待办 - 办公OA"; }
        @Override public boolean isFlatten() { return true; }
    }

    private static class StubManager extends BrowserManager {
        final StubSession stub;
        StubManager(BrowserConfig config, StubSession stub) { super(config); this.stub = stub; }
        @Override public BrowserSession session() { return stub; }
    }

    @Before public void setUp() throws Exception {
        ws = tmp.newFolder("ws").toPath();
        sitesDir = tmp.getRoot().toPath().resolve("sites");   // 还不存在：导入被拒时不该把它建出来
        store = new BrowserSiteStore(sitesDir);
        session = new StubSession();
        session.setSites(store);
        config = new BrowserConfig();
        manager = new StubManager(config, session);
    }

    // ==================== 搭东西的小工具 ====================

    /** 源码里不写「反斜杠 u」这种转义（Java 编译器先把它当字符转义处理）：JSON 文本里用 ~ 代表反斜杠 */
    private static String json(String withTildes) { return withTildes.replace('~', '\\'); }
    private static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
    private static byte[] read(Path file) throws IOException { return Files.readAllBytes(file); }

    private static Path write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
        return file;
    }

    /** 生成一对密钥，把公钥填进配置、打开开关；返回密钥目录 */
    private Path keys() throws Exception {
        Path dir = tmp.newFolder("keys").toPath();
        SitePackSigner.generateKeyPair(dir, false);
        config.siteManifestEnabled = true;
        config.siteManifestPublicKey = text(read(dir.resolve(PUBLIC)));
        return dir;
    }

    private Path siteFile() throws IOException { return write(tmp.newFolder("in").toPath().resolve("site.json"), utf8(OA)); }

    /** 带确认通道的工具，通道一律放行 */
    private BrowserActionTool gated() throws IOException {
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        return new BrowserActionTool(manager, new Workspace(ws.toString()), null,
                new ConfirmGate(Config.load(tmp.newFolder().toPath()), ui).forSession("sess-pack"));
    }

    private static JsonObject siteSave(Path pack) {
        JsonObject o = new JsonObject();
        o.addProperty("action", "site_save");
        o.addProperty("siteManifestPath", pack.toString());
        o.addProperty("userConfirmed", true);
        return o;
    }

    private static JsonObject object(String output) {
        try {
            return JsonParser.parseString(output).getAsJsonObject();
        } catch (RuntimeException notJson) {
            throw new AssertionError("输出不是 JSON 对象: " + output, notJson);
        }
    }

    private static JsonObject ok(ToolResult r) {
        assertTrue("应当成功: " + r.output, r.ok);
        return object(r.output);
    }

    private static JsonObject siteGet(String id) {
        JsonObject o = new JsonObject();
        o.addProperty("action", "site_get");
        o.addProperty("siteId", id);
        return o;
    }

    private static String repeat(char c, int times) { char[] a = new char[times]; Arrays.fill(a, c); return new String(a); }
    private static String repeat(String part, int times) { StringBuilder out = new StringBuilder(); for (int i = 0; i < times; i++) out.append(part); return out.toString(); }

    /** 「嵌套 n 层」的数组：[[[…]]] */
    private static String nested(int levels) { return repeat('[', levels) + "1" + repeat(']', levels); }

    /** 「嵌套 n 层」的对象：{"a":{"a":{…"a":1}…}} */
    private static String nestedObjects(int levels) { return repeat("{\"a\":", levels) + "1" + repeat("}", levels); }

    /** 断言这个输入被拒，说明是中文、写清了原因 */
    private static IOException refused(String input) {
        byte[] bytes = input == null ? null : utf8(input);
        try {
            SitePackSigner.canonicalize(bytes);
        } catch (IOException expected) {
            assertTrue("说明不能是空的", expected.getMessage().trim().isEmpty() == false);
            assertTrue("说明要用中文写清原因: " + expected.getMessage(), CJK.matcher(expected.getMessage()).find());
            return expected;
        }
        throw new AssertionError("应当拒绝: " + input);
    }

    // ==================== 1. 规范化字节一致性（最要紧的一组） ====================

    @Test public void canonicalBytesAreExactlyWhatSiteManifestComputes() throws Exception {
        String[] inputs = {
                // 键乱序：按码位排，大写在小写前面，空键排最前
                "{\"z\":1,\"a\":2,\"M\":3,\"m\":4,\"\":5,\"中\":6,\"é\":7,\"aa\":8,\"A\":9}",
                // 多层嵌套的对象和数组，空的对象和数组，布尔和 null
                "{\"list\":[{\"b\":[1,[2,[3,{\"c\":[true,false,null]}]]],\"a\":{}},[],{}],\"empty\":{},\"none\":[]}",
                // 中文和带 emoji 代理对的字符串：原样写的和转义写的
                "{\"notes\":\"中文 和表情 \uD83D\uDE00 结束\",\"wink\":\"~uD83D~uDE00\"}",
                // 换行、回车、制表用短写法；其余控制字符是反斜杠 u 加四位小写十六进制
                "{\"ctl\":\"~n~r~t~b~f~u0000~u0001~u001f\"}",
                // 数字保留原始字面量
                "{\"n\":[1.50,1e3,-0.00,0.00,-0,123456789012345678901234567890,0,-9223372036854775808,9223372036854775807,1E+2,-1.5e-3,0e0,10,1e309]}",
                // 带缩进和四种空白的输入
                "{\r\n\t\"b\" : [ 1 , 2 ] ,\r\n  \"a\" :\t{ \"x\" : \"y\" } \n}",
                // 斜杠和 uXXXX 转义（大写小写的十六进制都认）
                "{\"s\":\"a~/b~~c~/d\",\"u\":\"~u4E2D~u6587~u00e9~u0041~u0009\"}",
                // 落单的代理项：高位的、低位的、后面不是低位的
                "{\"lone\":\"~ud800\",\"tail\":\"x~udc00\",\"broken\":\"~ud83dx\",\"pairThenLone\":\"~ud83d~ude00~udfff\"}",
                // 空的对象、只有空串的值、键本身带转义
                "{}",
                json("{\"a~\"b\":\"\",\"~u4e2d\":\"\"," + "\"\\\\\":\"~n\"}")};
        for (String input : inputs) {
            byte[] mine = SitePackSigner.canonicalize(utf8(input));
            byte[] theirs = SiteManifest.canonicalSiteBytes(JsonParser.parseString(input).getAsJsonObject());
            assertArrayEquals("和 SiteManifest.canonicalSiteBytes 不一致: " + input, theirs, mine);
            assertArrayEquals("规范化是确定的，再做一次不变: " + input, mine, SitePackSigner.canonicalize(mine));
            assertEquals("规范化以后仍是同一个值: " + input, JsonParser.parseString(input), JsonParser.parseString(text(mine)));
            assertTrue("根必须是一个对象: " + input, mine.length >= 2 && mine[0] == '{' && mine[mine.length - 1] == '}');
        }
    }

    @Test public void canonicalBytesAreCompactSortedAndKeepTheExactNumberLiterals() throws Exception {
        assertEquals("{\"a\":1.50,\"b\":1e3,\"c\":-0.00,\"d\":0.00,\"e\":-0,\"f\":123456789012345678901234567890}",
                text(SitePackSigner.canonicalize(utf8("{\"f\":123456789012345678901234567890,\"e\":-0,\"d\":0.00,\"c\":-0.00,\"b\":1e3,\"a\":1.50}"))));
        assertEquals("{\"\":5,\"A\":9,\"M\":3,\"a\":2,\"aa\":8,\"m\":4,\"z\":1,\"é\":7,\"中\":6}",
                text(SitePackSigner.canonicalize(utf8("{ \"z\" : 1 , \"a\" : 2 , \"M\" : 3 , \"m\" : 4 , \"\" : 5 , \"中\" : 6 , \"é\" : 7 , \"aa\" : 8 , \"A\" : 9 }"))));
        assertEquals("{\"f\":false,\"list\":[],\"n\":null,\"o\":{},\"t\":true}",
                text(SitePackSigner.canonicalize(utf8("{\"o\":{}  ,  \"list\":[   ] ,\"f\":false,\"t\":true,\"n\":null}"))));
        // 引号、反斜杠转义；斜杠的转义还原成斜杠；控制字符用反斜杠 u 加四位小写十六进制；落单的代理项同样
        assertEquals("{\"x\":\"a\\\"b\\\\c/d\\u0001\\ud800\",\"中\":\"\\t\"}",
                text(SitePackSigner.canonicalize(utf8(json("{\"中\":\"~u0009\",\"x\":\"a~\"b~~c~/d~u0001~uD800\"}")))));
        // 合法的代理对原样输出：UTF-8 的四字节
        assertArrayEquals(utf8("{\"x\":\"\uD83D\uDE00\"}"), SitePackSigner.canonicalize(utf8(json("{\"x\":\"~uD83D~uDE00\"}"))));
        // 非 ASCII 原样输出：UTF-8 的三字节
        assertArrayEquals(new byte[]{'{','\"','x','\"',':','\"',(byte) 0xE4,(byte) 0xB8,(byte) 0xAD,'\"','}'}, SitePackSigner.canonicalize(utf8("{\"x\":\"中\"}")));
    }

    // ==================== 2. 端到端 ====================

    @Test public void aPackSignedByTheToolImportsThroughSiteSaveAndVerifiesUnderSiteManifest() throws Exception {
        Path keys = keys();
        Path site = siteFile();
        Path packFile = ws.resolve("site-pack.json");
        SitePackSigner.sign(keys.resolve(PRIVATE), site, packFile);

        // 包是一个对象：format、site、signature 三个键；site 那一段就是签名的原文，逐字节相同；末尾不带换行
        byte[] pack = read(packFile);
        byte[] head = utf8("{\"format\":\"" + SiteManifest.FORMAT + "\",\"site\":");
        byte[] canonical = SitePackSigner.canonicalize(utf8(OA));
        assertFalse("site 是规范化以后的，不是原文件", Arrays.equals(utf8(OA), canonical));
        assertArrayEquals(head, Arrays.copyOfRange(pack, 0, head.length));
        assertArrayEquals(canonical, Arrays.copyOfRange(pack, head.length, head.length + canonical.length));
        assertEquals("末尾不带换行", '}', (char) pack[pack.length - 1]);
        JsonObject top = JsonParser.parseString(text(pack)).getAsJsonObject();
        assertEquals(new HashSet<String>(Arrays.asList("format", "site", "signature")), top.keySet());
        assertEquals("minion-site-pack-v1", top.get("format").getAsString());
        assertEquals("SitePackSigner 自己的 FORMAT 和 SiteManifest.FORMAT 是同一个值", SiteManifest.FORMAT, SitePackSigner.FORMAT);

        // 直接用 SiteManifest.load 加公钥验一遍
        SiteManifest.Verified verified = SiteManifest.load(pack, config.siteManifestPublicKey);
        assertEquals("oa", verified.siteId());
        assertEquals(Arrays.asList("name", "entryUrl", "notes", "origins", "paths", "selectors", "timeouts"), verified.appliedFields);
        assertEquals("办公OA", verified.patch.get("name").getAsString());

        // 经真实的 BrowserActionTool.execute 导入
        ToolResult r = gated().execute(siteSave(packFile));
        JsonObject out = ok(r);
        assertEquals("ok", out.get("manifestImport").getAsString());
        assertTrue(out.get("verified").getAsBoolean());
        assertEquals("oa", out.get("siteId").getAsString());
        assertTrue(out.get("saved").getAsBoolean());
        assertTrue(out.get("created").getAsBoolean());
        assertEquals(Collections.singletonList("oa.json"), names(sitesDir));
        // 经 site_get 读回各字段
        JsonObject back = ok(gated().execute(siteGet("oa")));
        assertEquals("办公OA", back.get("name").getAsString());
        assertEquals(Collections.singletonList("http://oa"), strings(back.getAsJsonArray("origins")));
        assertEquals("http://oa/todo", back.get("entryUrl").getAsString());
        assertTrue("备注带日期追加，后面是包里的原文", back.get("notes").getAsString().endsWith("待办在左侧\n办理请假"));
        assertEquals("/todo", back.getAsJsonObject("paths").get("待办").getAsString());
        assertEquals("#user", back.getAsJsonObject("selectors").get("用户名").getAsString());
        assertEquals(8000L, back.getAsJsonObject("timeouts").get("defaultLocatorMs").getAsLong());
    }

    @Test public void changingOneCharacterOfTheSiteInThePackIsCaughtAsSignatureInvalid() throws Exception {
        Path keys = keys();
        Path packFile = ws.resolve("site-pack.json");
        SitePackSigner.sign(keys.resolve(PRIVATE), siteFile(), packFile);
        assertTrue(text(read(packFile)).contains("办公OA"));
        Path tampered = write(ws.resolve("tampered.json"), utf8(text(read(packFile)).replace("办公OA", "办公OB")));
        ToolResult r = gated().execute(siteSave(tampered));
        assertFalse("应当拒绝: " + r.output, r.ok);
        assertTrue("拒绝必须是没有副作用的: " + r.output, r.noSideEffect);
        JsonObject out = object(r.output);
        assertEquals("rejected", out.get("manifestImport").getAsString());
        assertEquals("signature_invalid", out.get("errorCode").getAsString());
        assertTrue("档案库目录没有被建出来", Files.notExists(sitesDir));
        // 对照：没改的那一份导得进去
        assertEquals("ok", ok(gated().execute(siteSave(packFile))).get("manifestImport").getAsString());
    }

    // ==================== 3. 密钥对 ====================

    @Test public void generateKeyPairRefusesToOverwriteExistingFilesUnlessForced() throws Exception {
        Path dir = tmp.newFolder("keys").toPath();
        Files.createDirectories(dir.resolve("nested"));
        SitePackSigner.generateKeyPair(dir.resolve("nested"), false);   // 目录不存在就建
        Path pub = dir.resolve("nested").resolve(PUBLIC), priv = dir.resolve("nested").resolve(PRIVATE);
        byte[] firstPublic = read(pub), firstPrivate = read(priv);
        // 两个文件都是单行、不换行，能恢复成 RSA 公钥（X.509）和 RSA 私钥（PKCS#8），而且是配对的
        for (byte[] one : new byte[][]{firstPublic, firstPrivate}) {
            String line = text(one);
            assertFalse(line, line.contains("\n") || line.contains("\r"));
            assertEquals(line, line.trim());
        }
        assertEquals(X509_RSA_2048_HEAD, text(firstPublic).substring(0, X509_RSA_2048_HEAD.length()));
        KeyFactory rsa = KeyFactory.getInstance("RSA");
        RSAPublicKey publicKey = (RSAPublicKey) rsa.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(text(firstPublic))));
        RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) rsa.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(text(firstPrivate))));
        assertEquals(publicKey.getModulus(), privateKey.getModulus());
        assertEquals("RSA 2048", 2048, publicKey.getModulus().bitLength());

        // 公钥文件已经存在、私钥不存在：不带 force 时报错，谁都不动，也不补出私钥
        Path other = tmp.newFolder("other").toPath();
        write(other.resolve(PUBLIC), utf8("keep-me"));
        try {
            SitePackSigner.generateKeyPair(other, false);
            fail("公钥文件已经存在，不带 force 应当报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(PUBLIC));
        }
        assertEquals("keep-me", text(read(other.resolve(PUBLIC))));
        assertTrue("不带 force 时不许写任何文件", Files.notExists(other.resolve(PRIVATE)));
        // 私钥文件已经存在、公钥不存在：同样报错，原文件内容不变
        Path again = tmp.newFolder("again").toPath();
        SitePackSigner.generateKeyPair(again, false);
        Files.delete(again.resolve(PUBLIC));
        byte[] kept = read(again.resolve(PRIVATE));
        try {
            SitePackSigner.generateKeyPair(again, false);
            fail("私钥文件已经存在，不带 force 应当报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(PRIVATE));
        }
        assertArrayEquals(kept, read(again.resolve(PRIVATE)));
        assertTrue("不带 force 时不许补出公钥", Files.notExists(again.resolve(PUBLIC)));

        // 带 force：两个都写、都覆盖，而且新换上的仍然配对
        SitePackSigner.generateKeyPair(other, true);
        assertEquals("覆盖成功", false, "keep-me".equals(text(read(other.resolve(PUBLIC)))));
        RSAPublicKey second = (RSAPublicKey) rsa.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(text(read(other.resolve(PUBLIC))))));
        RSAPrivateCrtKey secondPrivate = (RSAPrivateCrtKey) rsa.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(text(read(other.resolve(PRIVATE))))));
        assertEquals(second.getModulus(), secondPrivate.getModulus());
        SitePackSigner.generateKeyPair(dir.resolve("nested"), true);
        assertFalse("公钥换成了新的", Arrays.equals(firstPublic, read(pub)));
        assertFalse("私钥换成了新的", Arrays.equals(firstPrivate, read(priv)));
        RSAPublicKey third = (RSAPublicKey) rsa.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(text(read(pub)))));
        assertEquals(third.getModulus(), ((RSAPrivateCrtKey) rsa.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(text(read(priv)))))).getModulus());
    }

    // ==================== 4. 自带的解析器 ====================

    @Test public void duplicateKeysAreRefused() throws Exception {
        for (String input : new String[]{"{\"a\":1,\"a\":2}", "{\"a\":1,\"b\":0,\"a\":2}", "{\"o\":{\"x\":1,\"x\":2}}",
                "{\"l\":[{\"x\":1,\"x\":2}]}", json("{\"a\":1,\"~u0061\":2}"), "{\"\":1,\"\":2}"})
            assertTrue(input, refused(input).getMessage().contains("重复"));
        // 键相同、值也相同照样算重复；大小写不同的键是两个键
        refused("{\"a\":1,\"a\":1}");
        assertEquals("{\"A\":1,\"a\":2}", text(SitePackSigner.canonicalize(utf8("{\"a\":2,\"A\":1}"))));
    }

    @Test public void nestingIsLimitedTo32Levels() throws Exception {
        // 根对象算第 1 层：正好 32 层通过（数组的、对象的）
        String deepest = "{\"a\":" + nested(31) + "}";
        assertEquals("{\"a\":" + nested(31) + "}", text(SitePackSigner.canonicalize(utf8(deepest))));
        assertEquals(nestedObjects(32), text(SitePackSigner.canonicalize(utf8(nestedObjects(32)))));
        // 33 层拒绝；数组的、对象的、混着的都一样
        for (String input : new String[]{"{\"a\":" + nested(32) + "}", nestedObjects(33), "{\"a\":[" + nested(31) + "]}", "[" + nested(32) + "]"})
            assertTrue(input.length() + "", refused(input).getMessage().contains("嵌套"));
        // 和 minion 那边同一个口径：32 层的包读得回来
        assertEquals("{\"a\":" + nested(31) + "}", text(SiteManifest.canonicalSiteBytes(JsonParser.parseString(deepest).getAsJsonObject())));
    }

    @Test public void trailingContentAndNonObjectRootsAreRefused() throws Exception {
        for (String input : new String[]{"{\"a\":1} {\"b\":2}", "{\"a\":1}x", "{\"a\":1},", "{\"a\":1}]", "1 {}", "null {}",
                "{\"a\":1}{", "{\"a\":1}\uFEFF"})
            assertTrue(input, refused(input).getMessage().contains("多余"));
        for (String input : new String[]{"[1]", "\"a\"", "1", "null", "true", "[]", "[{\"a\":1}]"})
            assertTrue(input, refused(input).getMessage().contains("对象"));
        for (String input : new String[]{"", "   \r\n\t"})
            assertTrue(input, refused(input).getMessage().contains("对象"));
        refused(null);
        // 开头带 BOM 的（记事本另存 UTF-8 常带）：说明要点名，别只说「不是合法的值」
        String bom = refused("\uFEFF{\"a\":1}").getMessage();
        assertTrue(bom, bom.contains("BOM"));
        // 写了一半的、截断的
        for (String input : new String[]{"{", "{\"a\"", "{\"a\":", "{\"a\":1", "{\"a\":1,", "{\"a\":1,", "{\"a\":[", "{\"a\":{\"b\":1}"})
            refused(input);
    }

    @Test public void numbersMustFollowTheJsonGrammar() throws Exception {
        for (String bad : new String[]{"01", "1.", ".5", "+1", "1e", "1e+", "1e-", "1E", "-", "-.", "00", "-01", "0x10", "1.2.3", "1..2", "0.", ".",
                "NaN", "Infinity", "-Infinity", "1_000", "0b1", "--1", "1.5e5.5"})
            refused("{\"n\":" + bad + "}");
        // 空格、逗号、括号都会结束一个数字，所以写法不对的一眼看得出来
        for (String bad : new String[]{"{\"n\":1 .5}", "{\"n\":[1.5 .5]}", "{\"n\":1,2}"})
            refused(bad);
        // 照规矩写的都收：0 开头的只有 0 自己，负号在最前，指数可以带正负号
        for (String good : new String[]{"0", "-0", "10", "1.5", "1.50", "0.0", "1e5", "1E5", "1e+5", "1e-5", "1.5E-5", "123456789012345678901234567890"})
            assertEquals("{\"n\":" + good + "}", text(SitePackSigner.canonicalize(utf8("{ \"n\" : " + good + " }"))));
    }

    @Test public void anythingElseThatIsNotStrictJsonIsRefused() throws Exception {
        // 字符串里没转义的控制字符、不认识的转义、位数不对的 u 转义
        for (String input : new String[]{"{\"a\":\"x\ny\"}", "{\"a\":\"x\ty\"}", "{\"a\":\"x\u0001y\"}",
                json("{\"a\":\"~xb\"}"), json("{\"a\":\"~u12\"}"), json("{\"a\":\"~u12G4\"}"), json("{\"a\":\"~U0041\"}"), json("{\"a\":\"~\"}"), "{\"a\":\"没有闭合"})
            refused(input);
        // 单引号、没加引号的键、尾随的逗号、注释
        for (String input : new String[]{"{'a':1}", "{a:1}", "{\"a\":1,}", "{\"a\":1,\"b\":2,}", "[{\"a\":1,}]", "{\"a\":[1,2,]}",
                "/* 说明 */{\"a\":1}", "{\"a\":1/* 说明 */}", "{// 说明\n\"a\":1}"})
            refused(input);
        // 只有四种空白算空白：BOM、全角空格、不换行空格都不算
        for (String input : new String[]{"\uFEFF{\"a\":1}", "{\uFEFF\"a\":1}", "{\u3000\"a\":1}", "{\u00A0\"a\":1}", "{\u2028\"a\":1}"})
            refused(input);
        // 不是合法的 UTF-8：落单的后续字节、过长的那种编码（0xC0 0x80）。这两个要直接拿字节喂
        try {
            SitePackSigner.canonicalize(new byte[]{'{','\"','a','\"',':','\"',(byte) 0x80,'\"','}'});
            fail("不是合法的 UTF-8 应当报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("UTF-8"));
        }
        try {
            SitePackSigner.canonicalize(new byte[]{'{','\"','a','\"',':','\"',(byte) 0xC0,(byte) 0x80,'\"','}'});
            fail("过长的那种 UTF-8 编码应当报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("UTF-8"));
        }
        // 只认小写的 true / false / null
        for (String input : new String[]{"{\"a\":True}", "{\"a\":TRUE}", "{\"a\":False}", "{\"a\":NULL}", "{\"a\":Null}", "{\"a\":tru}", "{\"a\":nul}"})
            refused(input);
    }

    // ==================== 5. 命令行入口 ====================

    @Test public void theCommandLineRunsGenkeyAndSignAndRejectsBadArguments() throws Exception {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream(), errBytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBytes, true, "UTF-8"), err = new PrintStream(errBytes, true, "UTF-8");
        Path keys = tmp.newFolder("keys").toPath();
        assertEquals(0, SitePackSigner.run(new String[]{"genkey", keys.toString()}, out, err));
        assertTrue(Files.isRegularFile(keys.resolve(PUBLIC)));
        assertTrue(Files.isRegularFile(keys.resolve(PRIVATE)));
        String said = text(outBytes.toByteArray());
        assertTrue(said, said.contains("browser.siteManifestPublicKey"));
        assertTrue(said, said.contains("不要外发") && said.contains("不要提交到代码库"));
        assertEquals("成功时标准错误上什么都没有", "", text(errBytes.toByteArray()));

        Path site = siteFile();
        Path packFile = ws.resolve("pack.json");
        assertEquals(0, SitePackSigner.run(new String[]{"sign", keys.resolve(PRIVATE).toString(), site.toString(), packFile.toString()}, out, err));
        JsonObject pack = JsonParser.parseString(text(read(packFile))).getAsJsonObject();
        assertEquals("顶层恰好三个键", new HashSet<String>(Arrays.asList("format", "site", "signature")), pack.keySet());
        assertEquals("minion-site-pack-v1", pack.get("format").getAsString());
        assertEquals(SiteManifest.FORMAT, pack.get("format").getAsString());
        SiteManifest.Verified verified = SiteManifest.load(read(packFile), text(read(keys.resolve(PUBLIC))));
        assertEquals("oa", verified.siteId());
        // 输出文件可以覆盖
        write(packFile, utf8("旧的"));
        assertEquals(0, SitePackSigner.run(new String[]{"sign", keys.resolve(PRIVATE).toString(), site.toString(), packFile.toString()}, out, err));
        assertEquals("minion-site-pack-v1", JsonParser.parseString(text(read(packFile))).getAsJsonObject().get("format").getAsString());

        // 参数不对：非 0，标准输出上没有成功提示，标准错误上有用法
        String missing = tmp.getRoot().toPath().resolve("no-such-dir").toString();
        String[][] bad = {{}, {"genkey"}, {"genkey", missing.toString(), "--wrong"}, {"genkey", keys.toString(), "extra"},
                {"sign"}, {"sign", missing.toString()}, {"sign", missing.toString(), missing.toString()}, {"sign", missing.toString(), missing.toString(), missing.toString(), "extra"},
                {"help"}, {""}, {"GENKEY", keys.toString()}, {"genkey ", keys.toString()}, {"sign", keys.resolve(PRIVATE).toString(), site.toString(), missing.toString(), missing.toString()}};
        for (String[] one : bad) {
            outBytes.reset();
            int code = SitePackSigner.run(one, out, err);
            assertTrue("参数 " + Arrays.toString(one) + " 应当非 0", code != 0);
            assertEquals("出错时标准输出上什么都没有: " + Arrays.toString(one), 0, outBytes.size());
        }
        String usage = text(errBytes.toByteArray());
        assertTrue(usage, usage.contains("用法") && usage.contains("genkey") && usage.contains("sign"));
        // 目标文件已经存在、不带 force：非 0
        outBytes.reset();
        assertTrue(SitePackSigner.run(new String[]{"genkey", keys.toString()}, out, err) != 0);
        assertTrue(SitePackSigner.run(new String[]{"genkey", keys.toString(), "--force"}, out, err) == 0);
        outBytes.reset();
        // 输入不是合法的 JSON：非 0，也不留输出文件
        Path broken = write(tmp.newFolder("broken").toPath().resolve("site.json"), utf8("{\"id\":"));
        Path outPack = tmp.getRoot().toPath().resolve("never.json");
        assertTrue(SitePackSigner.run(new String[]{"sign", keys.resolve(PRIVATE).toString(), broken.toString(), outPack.toString()}, out, err) != 0);
        assertTrue(Files.notExists(outPack));
        assertEquals(0, outBytes.size());
    }

    @Test public void nothingTheToolPrintsOrThrowsCarriesThePrivateKey() throws Exception {
        Path keys = keys();
        String privateBase64 = text(read(keys.resolve(PRIVATE)));
        List<String> seen = new ArrayList<String>();
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream(), errBytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBytes, true, "UTF-8"), err = new PrintStream(errBytes, true, "UTF-8");
        Path site = siteFile();
        Path packFile = ws.resolve("pack.json");
        SitePackSigner.run(new String[]{"sign", keys.resolve(PRIVATE).toString(), site.toString(), packFile.toString()}, out, err);
        Path fresh = tmp.newFolder("fresh").toPath();
        SitePackSigner.run(new String[]{"genkey", fresh.toString()}, out, err);
        SitePackSigner.run(new String[]{"genkey", fresh.toString()}, out, err);                 // 已存在
        SitePackSigner.run(new String[]{"sign", fresh.resolve(PRIVATE).toString(), site.toString(), packFile.toString()}, out, err);
        SitePackSigner.run(new String[]{}, out, err);
        SitePackSigner.run(new String[]{"genkey"}, out, err);
        seen.add(text(outBytes.toByteArray()));
        seen.add(text(errBytes.toByteArray()));
        // 异常文字里：私钥文件读不成、用错、输入坏
        Path pubAsPrivate = keys.resolve(PUBLIC);
        try {
            SitePackSigner.sign(pubAsPrivate, site, packFile);
            fail("公钥不是私钥");
        } catch (IOException expected) { seen.add(expected.getMessage()); }
        Path garbage = write(tmp.newFolder("garbage").toPath().resolve("k.txt"), utf8("这不是私钥 " + privateBase64.substring(0, 20)));
        try {
            SitePackSigner.sign(garbage, site, packFile);
            fail("不是 Base64");
        } catch (IOException expected) { seen.add(expected.getMessage()); }
        try {
            SitePackSigner.sign(tmp.getRoot().toPath().resolve("missing.txt"), site, packFile);
            fail("文件不存在");
        } catch (IOException expected) { seen.add(expected.getMessage()); }
        try {
            SitePackSigner.sign(keys.resolve(PRIVATE), write(tmp.newFolder("bad").toPath().resolve("site.json"), utf8("[1]")), packFile);
            fail("根不是对象");
        } catch (IOException expected) { seen.add(expected.getMessage()); }
        try {
            SitePackSigner.generateKeyPair(keys, false);
            fail("已存在");
        } catch (IOException expected) { seen.add(expected.getMessage()); }
        // 任何一段文字里都不许出现私钥的任何 24 个连续字符，也不许回显私钥文件的内容
        for (String one : seen) {
            for (int at = 0; at + 24 <= privateBase64.length(); at++)
                assertFalse("私钥的内容出现在提示或异常文字里", one.contains(privateBase64.substring(at, at + 24)));
            assertFalse("不许回显私钥文件的内容", one.contains(privateBase64.substring(0, 20)));
        }
    }

    // ==================== 6. 私钥文件和出错时的说明 ====================

    @Test public void aPrivateKeyFileBrokenIntoLinesAndPaddedWithWhitespaceStillSigns() throws Exception {
        Path keys = keys();
        String base64 = text(read(keys.resolve(PRIVATE)));
        StringBuilder broken = new StringBuilder("\uFEFF  ");
        for (int at = 0; at < base64.length(); at += 64)
            broken.append(" \t").append(base64.substring(at, Math.min(base64.length(), at + 64))).append("  \r\n");
        broken.append('\n');
        Path wrapped = write(tmp.newFolder("wrapped").toPath().resolve("private.txt"), utf8(broken.toString()));
        Path site = siteFile(), packFile = ws.resolve("wrapped.json");
        SitePackSigner.sign(wrapped, site, packFile);
        SiteManifest.Verified verified = SiteManifest.load(read(packFile), config.siteManifestPublicKey);
        assertEquals("oa", verified.siteId());
        // 和没折行的私钥签出来的包一模一样
        Path straight = ws.resolve("straight.json");
        SitePackSigner.sign(keys.resolve(PRIVATE), site, straight);
        assertArrayEquals(read(straight), read(packFile));
    }

    @Test public void unusableKeysAndBadInputAreReportedAsIoExceptionsWithChineseReasons() throws Exception {
        Path keys = keys();
        Path site = siteFile();
        Path out = tmp.getRoot().toPath().resolve("out.json");
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(new ECGenParameterSpec("secp256r1"));
        List<Path> badKeys = Arrays.asList(
                keys.resolve(PUBLIC),                                                                                 // 公钥不是私钥
                write(tmp.newFolder("ec").toPath().resolve("ec.txt"), utf8(Base64.getEncoder().encodeToString(ec.generateKeyPair().getPrivate().getEncoded()))),
                write(tmp.newFolder("empty").toPath().resolve("empty.txt"), new byte[0]),                            // 空文件
                write(tmp.newFolder("not-b64").toPath().resolve("k.txt"), utf8("这不是 Base64")));
        for (Path badKey : badKeys) {
            try {
                SitePackSigner.sign(badKey, site, out);
                fail("应当报错: " + badKey);
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), CJK.matcher(expected.getMessage()).find());
            }
            assertTrue("出错时不留输出文件: " + badKey, Files.notExists(out));
        }
        // 输入坏了：说明里说清是哪一处
        for (String input : new String[]{"{\"id\":\"oa\",", "{\"id\":\"oa\"} {", "[{\"id\":\"oa\"}]", "", "{\"id\":\"oa\",\"id\":\"b\"}"}) {
            Path broken = write(tmp.getRoot().toPath().resolve("in" + input.hashCode()).resolve("site.json"), utf8(input));
            try {
                SitePackSigner.sign(keys.resolve(PRIVATE), broken, out);
                fail("应当报错: " + input);
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), CJK.matcher(expected.getMessage()).find());
            }
            assertTrue(Files.notExists(out));
        }
        // 读不了、写不了哪个文件要说清楚
        Path missingKey = tmp.getRoot().toPath().resolve("missing-key.txt"), missingInput = tmp.getRoot().toPath().resolve("missing-input.txt");
        try {
            SitePackSigner.sign(missingKey, site, out);
            fail("私钥文件不存在");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("私钥文件") && expected.getMessage().contains("missing-key.txt"));
        }
        try {
            SitePackSigner.sign(keys.resolve(PRIVATE), missingInput, out);
            fail("输入文件不存在");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("site.json") && expected.getMessage().contains("missing-input.txt"));
        }
        try {
            SitePackSigner.sign(keys.resolve(PRIVATE), site, tmp.getRoot().toPath().resolve("no-such-dir").resolve("pack.json"));
            fail("输出目录不存在");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("能力包") && expected.getMessage().contains("pack.json"));
        }
    }

    // ==================== 7. 工具是独立的 ====================

    @Test public void theToolStandsAloneOnTheJdk() throws Exception {
        Path source = Paths.get("src/main/java/com/minion/core/tools/browser/SitePackSigner.java");
        assertTrue("找不到源码: " + source.toAbsolutePath(), Files.isRegularFile(source));
        String code = text(read(source));
        List<String> imports = new ArrayList<String>();
        for (String line : code.split("\n")) {
            String t = line.trim();
            if (t.startsWith("import ")) imports.add(t);
        }
        assertFalse("一条 import 都没有读到", imports.isEmpty());
        for (String one : imports)
            assertTrue("只能 import JDK 标准库: " + one, one.startsWith("import java.") || one.startsWith("import javax."));
        int minion = 0;
        for (int at = code.indexOf("com.minion"); at >= 0; at = code.indexOf("com.minion", at + 1)) minion++;
        assertEquals("除了 package 那一行，源码里不许出现 minion 的类名", 1, minion);
        // 只用 Java 8 的 API：这几样是 Java 11 以后才有的
        for (String newer : new String[]{"readAllBytes", "readString", "writeString", "isBlank", "strip(", "List.of(", "Map.of(", "Set.of(", " var ", "copyOf(", "repeat(", "transferTo("})
            assertFalse("不是 Java 8 的 API: " + newer, code.contains(newer));
        assertTrue("读文件自己用 InputStream 加缓冲循环", code.contains("InputStream") && code.contains("ByteArrayOutputStream"));
        // 单独编译（不带上任何别的源码、也不带类路径）
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Assume.assumeNotNull("这台机器上的 JVM 没有自带编译器", compiler);
        Path classes = tmp.newFolder("classes").toPath();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<JavaFileObject>();
        Boolean compiled;
        try (StandardJavaFileManager files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            compiled = compiler.getTask(null, files, diagnostics, Arrays.asList("-encoding", "UTF-8", "-d", classes.toString()),
                    null, files.getJavaFileObjects(source.toFile())).call();
        }
        assertTrue("单独编译失败: " + diagnostics.getDiagnostics(), Boolean.TRUE.equals(compiled));
        assertTrue(Files.isRegularFile(classes.resolve("com/minion/core/tools/browser/SitePackSigner.class")));
        // 编译出来的类只靠 JDK 就能跑：类加载器的上一级是启动类加载器，minion 和 Gson 的类都看不到
        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()}, null)) {
            Class<?> signer = loader.loadClass("com.minion.core.tools.browser.SitePackSigner");
            assertSame(loader, signer.getClassLoader());
            try {
                loader.loadClass("com.google.gson.JsonObject");
                fail("这个类加载器不应当看得到 Gson");
            } catch (ClassNotFoundException expected) { }
            Path keys = tmp.newFolder("keys").toPath();
            signer.getMethod("generateKeyPair", Path.class, boolean.class).invoke(null, keys, false);
            Path site = write(tmp.newFolder("in").toPath().resolve("site.json"), utf8(OA));
            Path packFile = ws.resolve("alone.json");
            signer.getMethod("sign", Path.class, Path.class, Path.class).invoke(null, keys.resolve(PRIVATE), site, packFile);
            assertEquals("oa", SiteManifest.load(read(packFile), text(read(keys.resolve(PUBLIC)))).siteId());
        }
    }

    private static List<String> strings(JsonArray array) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < array.size(); i++) out.add(array.get(i).getAsString());
        return out;
    }

    private static List<String> names(Path dir) throws IOException {
        List<String> out = new ArrayList<String>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Iterator<Path> it = files.iterator(); it.hasNext(); ) out.add(it.next().getFileName().toString());
        }
        Collections.sort(out);
        return out;
    }
}
