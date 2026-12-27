package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * P2-1：site_save 从带 RSA 签名的站点能力包导入（browser.siteManifestEnabled，默认关）。全部走 BrowserAction.execute 的生产入口。
 * 档案目录是测试自己的临时目录（BrowserSession.setSites），不碰 BrowserSiteStore.shared()；会话是替身，不连 Chrome。
 */
public class SiteManifestImportTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String DAY = "[" + java.time.LocalDate.now() + "] ";
    private static final String FORMAT = "minion-site-pack-v1";
    private static final int LIMIT = 128 * 1024;
    /** 设计里点名「出现就拒绝」的全部字段名 */
    private static final String[] SENSITIVE = {"login", "script", "scripts", "command", "commands", "credential", "credentials", "password", "passwd",
            "token", "cookie", "cookies", "header", "headers", "javascript", "eval", "execute", "exec", "shell", "bash", "secret", "secrets", "apikey", "authorization"};
    /** 办公 OA 的档案：能力包 site 里认的全部八个字段 */
    private static final String OA = "{\"id\":\"oa\",\"name\":\"办公OA\",\"origins\":[\"http://oa\"],\"entryUrl\":\"http://oa/todo\",\"notes\":\"待办在左侧\","
            + "\"paths\":{\"待办\":\"/todo\"},\"selectors\":{\"用户名\":\"#user\"},\"timeouts\":{\"defaultLocatorMs\":8000}}";

    private static KeyPair keys, otherKeys;
    private static String publicKey, otherPublicKey, ecPublicKey;

    /** 签名用的密钥对整个类只生成一次 */
    @BeforeClass public static void generateKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        otherKeys = generator.generateKeyPair();
        publicKey = Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
        otherPublicKey = Base64.getEncoder().encodeToString(otherKeys.getPublic().getEncoded());
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(new ECGenParameterSpec("secp256r1"));
        ecPublicKey = Base64.getEncoder().encodeToString(ec.generateKeyPair().getPublic().getEncoded());
    }

    /** 会话替身：只报当前页面的地址 / 标题和「是不是扁平连接」，不连浏览器 */
    private static class SiteSession extends BrowserSession {
        volatile String pageUrl = "http://oa/todo", pageTitle = "待办 - 办公OA";
        SiteSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public String currentPageUrl() { return pageUrl; }
        @Override public String currentPageTitle() { return pageTitle; }
        @Override public boolean isFlatten() { return true; }
    }

    private static class SiteManager extends BrowserManager {
        final SiteSession stub;
        SiteManager(BrowserConfig config, SiteSession stub) { super(config); this.stub = stub; }
        @Override public BrowserSession session() { return stub; }
    }

    private Path ws, sitesDir;
    private BrowserSiteStore store;
    private SiteSession session;
    private BrowserConfig config;
    private SiteManager manager;
    private Workspace workspace;

    @Before public void setUp() throws Exception {
        ws = tmp.newFolder("ws").toPath();
        sitesDir = tmp.getRoot().toPath().resolve("sites");   // 还不存在：没存过东西之前不该把它建出来
        store = new BrowserSiteStore(sitesDir);
        session = new SiteSession();
        session.setSites(store);
        config = new BrowserConfig();
        config.siteManifestEnabled = true;
        config.siteManifestPublicKey = publicKey;
        manager = new SiteManager(config, session);
        workspace = new Workspace(ws.toString());
    }

    // ==================== 搭东西的小工具 ====================

    /** 办公 OA 已有的档案：入口、备注、一个不要点的字样、路径、选择器、sso 登录方式 */
    private BrowserSite oa() throws Exception {
        BrowserSite site = BrowserSite.of("oa", "办公OA", "http://oa");
        site.entryUrl = "http://oa/home";
        site.notes = "待办在左侧第二个菜单";
        site.denyClickText.add("删除");
        site.paths.put("待办", "/todo");
        site.selectors.put("用户名", "#user");
        site.login = new BrowserSite.Login();
        site.login.mode = "sso";
        site.login.urlPatterns.add("https://sso.corp/*");
        site.login.successHints.add("退出");
        store.save(site);
        return site;
    }

    private static JsonObject site(String id) {
        JsonObject site = new JsonObject();
        site.addProperty("id", id);
        site.addProperty("name", "办公OA");
        site.add("origins", array("http://oa"));
        return site;
    }

    private static JsonArray array(String... items) {
        JsonArray out = new JsonArray();
        for (String item : items) out.add(item);
        return out;
    }

    /** 对 site 子对象的规范化字节签名（SHA256withRSA），Base64 */
    private static String sign(JsonObject site, PrivateKey key) throws Exception {
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        signature.update(SiteManifest.canonicalSiteBytes(site));
        return Base64.getEncoder().encodeToString(signature.sign());
    }

    private static JsonObject pack(String siteJson, KeyPair by) throws Exception {
        return pack(JsonParser.parseString(siteJson).getAsJsonObject(), by);
    }

    private static JsonObject pack(JsonObject site, KeyPair by) throws Exception {
        JsonObject out = new JsonObject();
        out.addProperty("format", FORMAT);
        out.add("site", site);
        out.addProperty("signature", sign(site, by.getPrivate()));
        return out;
    }

    private Path write(String name, JsonElement content) throws IOException {
        return write(name, content.toString());
    }

    /** 原样写盘：内容不在这里再解析一遍（两万层嵌套的东西解析起来会把测试自己的栈打穿） */
    private Path write(String name, String content) throws IOException {
        Path file = ws.resolve(name);
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static String repeat(char c, int times) {
        char[] out = new char[times];
        Arrays.fill(out, c);
        return new String(out);
    }

    /** 顶层塞一个垫底的键，让整份包正好 totalBytes 字节 */
    private static JsonObject padded(JsonObject pack, int totalBytes) {
        pack.addProperty("pad", "");
        int base = pack.toString().getBytes(StandardCharsets.UTF_8).length;
        StringBuilder pad = new StringBuilder();
        for (int i = base; i < totalBytes; i++) pad.append('x');
        pack.addProperty("pad", pad.toString());
        assertEquals(totalBytes, pack.toString().getBytes(StandardCharsets.UTF_8).length);
        return pack;
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.add(String.valueOf(pairs[i]), element(pairs[i + 1]));
        return o;
    }

    private static JsonElement element(Object value) {
        if (value instanceof JsonElement) return (JsonElement) value;
        if (value instanceof Boolean) return new JsonPrimitive((Boolean) value);
        if (value instanceof Number) return new JsonPrimitive((Number) value);
        return new JsonPrimitive(String.valueOf(value));
    }

    /** site_save + siteManifestPath 的参数，后面接其余参数 */
    private static JsonObject importArgs(Object path, Object... pairs) {
        JsonObject o = json("action", "site_save", "siteManifestPath", path);
        for (int i = 0; i < pairs.length; i += 2) o.add(String.valueOf(pairs[i]), element(pairs[i + 1]));
        return o;
    }

    /** 带确认通道的工具；ui 记下弹过的卡 */
    private BrowserActionTool gated(FakeConfirmUi ui) throws IOException {
        return new BrowserActionTool(manager, workspace, null,
                new ConfirmGate(Config.load(tmp.newFolder().toPath()), ui).forSession("sess-m"));
    }

    private static FakeConfirmUi approve() { return new FakeConfirmUi(ConfirmUi.Decision.APPROVE); }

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

    /** 能力包导入的拒绝回执：没有副作用、manifestImport=rejected、errorCode 和 code 是同一个码、ok=false，说明里提到点名的那几个词 */
    private static JsonObject refused(ToolResult r, String code, String... words) {
        assertFalse("应当拒绝: " + r.output, r.ok);
        assertTrue("拒绝必须是没有副作用的: " + r.output, r.noSideEffect);
        JsonObject out = object(r.output);
        assertEquals(r.output, "rejected", out.get("manifestImport").getAsString());
        assertEquals(r.output, code, out.get("errorCode").getAsString());
        assertEquals("errorCode 和 code 是同一个值: " + r.output, code, out.get("code").getAsString());
        assertFalse(r.output, out.get("ok").getAsBoolean());
        String message = out.get("message").getAsString();
        assertTrue("说明不能是空的: " + r.output, !message.trim().isEmpty());
        for (String word : words) assertTrue("说明里应当提到 " + word + "：" + r.output, message.contains(word));
        return out;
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

    private static String canon(JsonObject site) {
        return new String(SiteManifest.canonicalSiteBytes(site), StandardCharsets.ISO_8859_1);
    }

    private static JsonObject one(String key, String value) {
        JsonObject out = new JsonObject();
        out.addProperty(key, value);
        return out;
    }

    /** 回执（含嵌套）里有没有名字带 manifest 的键 */
    private static boolean anyManifestKey(JsonElement element) {
        if (element == null || !element.isJsonObject()) return false;
        for (java.util.Map.Entry<String, JsonElement> e : element.getAsJsonObject().entrySet()) {
            if (e.getKey().toLowerCase(Locale.ROOT).contains("manifest")) return true;
            if (anyManifestKey(e.getValue())) return true;
        }
        return false;
    }

    /** 卡片文案里「。存在 <文件>」之前的部分：两个档案库的文件路径不一样，比文案只比前面 */
    private static String cardHead(String card) {
        int at = card.indexOf("。存在 ");
        assertTrue("卡片文案里应当有「。存在」：" + card, at >= 0);
        return card.substring(0, at);
    }

    // ==================== 1. 验签通过的导入 ====================

    @Test public void aValidSignatureImportsANewSiteAndSavesExactlyOneFile() throws Exception {
        Path file = write("oa-pack.json", pack(OA, keys));
        FakeConfirmUi ui = approve();
        JsonObject out = ok(gated(ui).execute(importArgs(file.toString(), "userConfirmed", true)));
        assertTrue(out.get("saved").getAsBoolean());
        assertTrue(out.get("created").getAsBoolean());
        assertEquals("ok", out.get("manifestImport").getAsString());
        assertEquals("oa", out.get("siteId").getAsString());
        assertTrue(out.get("verified").getAsBoolean());
        assertEquals(Arrays.asList("name", "entryUrl", "notes", "origins", "paths", "selectors", "timeouts"), strings(out.getAsJsonArray("appliedFields")));
        assertEquals(Collections.emptyList(), strings(out.getAsJsonArray("ignoredFields")));
        assertEquals("弹了一张卡，写明是新建哪个档案", 1, ui.asked.size());
        assertTrue(ui.asked.get(0), ui.asked.get(0).contains("新建站点档案「办公OA（oa）」"));
        // 成功输出 = 原有的那些键 + 追加的五个，没有别的
        Set<String> keys = new HashSet<String>(out.keySet());
        for (String key : new String[]{"manifestImport", "siteId", "verified", "appliedFields", "ignoredFields"}) assertTrue("缺 " + key, keys.remove(key));
        assertTrue("原有的键照旧: " + keys, keys.containsAll(Arrays.asList("saved", "created", "changed", "ignored", "site", "hint")));
        assertTrue("没有多出来的键: " + keys, new HashSet<String>(Arrays.asList("saved", "created", "changed", "ignored", "site", "hint", "targetId")).containsAll(keys));
        // 经 site_get 读回各字段
        JsonObject back = ok(gated(ui).execute(json("action", "site_get", "siteId", "oa")));
        assertEquals("办公OA", back.get("name").getAsString());
        assertEquals(Collections.singletonList("http://oa"), strings(back.getAsJsonArray("origins")));
        assertEquals("http://oa/todo", back.get("entryUrl").getAsString());
        assertEquals("备注和手写档案同一条路：带日期追加", DAY + "待办在左侧", back.get("notes").getAsString());
        assertEquals("/todo", back.getAsJsonObject("paths").get("待办").getAsString());
        assertEquals("#user", back.getAsJsonObject("selectors").get("用户名").getAsString());
        assertEquals(8000L, back.getAsJsonObject("timeouts").get("defaultLocatorMs").getAsLong());
        assertEquals("包里没有的字段是空的", 0, back.getAsJsonArray("denyClickText").size());
        assertTrue("login 从来不从包里读", back.get("login") == null || back.get("login").isJsonNull());
        // 档案库目录里只有这一个文件，没有别的
        assertEquals(Collections.singletonList("oa.json"), names(sitesDir));
    }

    @Test public void tamperingWithTheSiteAfterSigningIsCaughtAndNothingIsCreated() throws Exception {
        String[][] edits = {{"notes", "待办在右侧"}, {"denyClickText", "[\"全部删除\"]"}, {"origins", "[\"http://evil\"]"}, {"timeouts", null}};
        for (String[] edit : edits) {
            JsonObject site = JsonParser.parseString(OA).getAsJsonObject();
            JsonObject pack = pack(site, keys);
            if (edit[1] == null) site.remove(edit[0]);
            else site.add(edit[0], JsonParser.parseString(edit[1]));
            ToolResult r = gated(approve()).execute(importArgs(write("tampered.json", pack).toString(), "userConfirmed", true));
            refused(r, "signature_invalid", "签名");
            assertTrue("档案库目录没有被建出来：" + edit[0], Files.notExists(sitesDir));
        }
    }

    @Test public void aPackSignedByAnotherKeyIsRefused() throws Exception {
        Path file = write("other.json", pack(OA, otherKeys));
        refused(gated(approve()).execute(importArgs(file.toString(), "userConfirmed", true)), "signature_invalid", "签名");
        assertTrue(Files.notExists(sitesDir));
        // 反过来：包是正主签的，配置里是另一把公钥
        config.siteManifestPublicKey = otherPublicKey;
        file = write("right.json", pack(OA, keys));
        refused(gated(approve()).execute(importArgs(file.toString(), "userConfirmed", true)), "signature_invalid", "签名");
        assertTrue(Files.notExists(sitesDir));
    }

    @Test public void aMissingPublicKeyIsReportedBeforeTheFileIsRead() throws Exception {
        Path file = write("oa.json", pack(OA, keys));
        config.siteManifestPublicKey = "";
        // 路径根本不存在：没去读文件，报的是公钥缺失
        refused(gated(approve()).execute(importArgs(ws.resolve("no-such-file.json").toString(), "userConfirmed", true)),
                "manifest_public_key_missing", "siteManifestPublicKey");
        config.siteManifestPublicKey = "  \r\n\t ";
        refused(gated(approve()).execute(importArgs(ws.resolve("no-such-file.json").toString(), "userConfirmed", true)),
                "manifest_public_key_missing", "siteManifestPublicKey");
        assertTrue(Files.notExists(sitesDir));
        // 不是 Base64、是 Base64 但不是公钥、是公钥但不是 RSA
        for (String bad : new String[]{"not base64!!", Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8)), ecPublicKey}) {
            config.siteManifestPublicKey = bad;
            refused(gated(approve()).execute(importArgs(file.toString(), "userConfirmed", true)), "signature_invalid", "siteManifestPublicKey");
        }
        assertTrue(Files.notExists(sitesDir));
        // 粘贴进来的公钥带换行：认
        config.siteManifestPublicKey = publicKey.substring(0, 24) + "\r\n" + publicKey.substring(24, 80) + "\n" + publicKey.substring(80);
        assertEquals("ok", ok(gated(approve()).execute(importArgs(file.toString(), "userConfirmed", true))).get("manifestImport").getAsString());
    }

    // ==================== 2. 默认关 ====================

    @Test public void withTheSwitchOffTheImportIsRefusedWithoutReadingTheFile() throws Exception {
        config.siteManifestEnabled = false;
        // 文件不存在：读了的话报的会是「读不到文件」
        Path file = ws.resolve("does-not-exist.json");
        refused(gated(approve()).execute(importArgs(file.toString(), "userConfirmed", true)), "manifest_disabled", "siteManifestEnabled");
        refused(gated(approve()).execute(importArgs(new JsonArray(), "userConfirmed", true)), "manifest_disabled", "siteManifestEnabled");
        assertTrue(Files.notExists(sitesDir));
        // 出厂值：关、没有公钥
        BrowserConfig defaults = new BrowserConfig();
        assertFalse(defaults.siteManifestEnabled);
        assertEquals("", defaults.siteManifestPublicKey);
        // 两个字段跟着 copy / copyFrom 走
        BrowserConfig on = new BrowserConfig();
        on.siteManifestEnabled = true;
        on.siteManifestPublicKey = publicKey;
        assertTrue(on.copy().siteManifestEnabled);
        assertEquals(publicKey, on.copy().siteManifestPublicKey);
        BrowserConfig onto = new BrowserConfig();
        onto.copyFrom(on);
        assertTrue(onto.siteManifestEnabled);
        assertEquals(publicKey, onto.siteManifestPublicKey);
    }

    @Test public void withTheSwitchOffAndNoPathSiteSaveBehavesAsBefore() throws Exception {
        config.siteManifestEnabled = false;
        JsonObject site = new JsonObject();
        site.addProperty("name", "办公OA");
        site.add("origins", array("http://oa"));
        ToolResult r = gated(approve()).execute(json("action", "site_save", "site", site, "userConfirmed", true));
        JsonObject out = ok(r);
        assertTrue(out.get("saved").getAsBoolean());
        assertFalse("输出里没有任何 manifest 相关键的名称: " + r.output, anyManifestKey(out));
        assertFalse("文字里也没有: " + r.output, r.output.toLowerCase(Locale.ROOT).contains("manifest"));
        // siteManifestPath 给了空白 = 没带：照旧是普通的一次 site_save
        r = gated(approve()).execute(json("action", "site_save", "siteId", "oa", "site", site, "siteManifestPath", "   ", "userConfirmed", true));
        out = ok(r);
        assertFalse(out.get("created").getAsBoolean());
        assertFalse(anyManifestKey(out));
        assertFalse(r.output.toLowerCase(Locale.ROOT).contains("manifest"));
        // 开关开着、siteManifestPath 是空白（或者 null）：也当没带，报的仍是原来那句，不带任何 manifest 相关键
        config.siteManifestEnabled = true;
        for (Object blank : new Object[]{" \t ", JsonNull.INSTANCE}) {
            r = gated(approve()).execute(json("action", "site_save", "siteManifestPath", blank));
            assertFalse(r.output, r.ok);
            assertTrue(r.output, r.output.contains("site_save 需要 site"));
            assertFalse(r.output.toLowerCase(Locale.ROOT).contains("manifest"));
        }
    }

    // ==================== 3. 字段：敏感的拒绝、未知的不认、类型不对的拒绝 ====================

    @Test public void sensitiveFieldsInOrAroundTheSiteAreRejectedByName() throws Exception {
        // site 里带：签名是对的也拒绝
        for (String name : SENSITIVE) {
            JsonObject site = site("oa");
            site.add(name, new JsonObject());
            ToolResult r = gated(approve()).execute(importArgs(write("s.json", pack(site, keys)).toString(), "userConfirmed", true));
            refused(r, "manifest_rejected", "「" + name + "」");
            assertTrue("没建目录: " + name, Files.notExists(sitesDir));
        }
        // 比较前不分大小写、去首尾空白；说明里点的是原文
        for (String spelled : new String[]{"LOGIN", " Token ", "\tPassword\n", " Credentials"}) {
            JsonObject site = site("oa");
            site.addProperty(spelled, "x");
            ToolResult r = gated(approve()).execute(importArgs(write("s.json", pack(site, keys)).toString(), "userConfirmed", true));
            refused(r, "manifest_rejected", "「" + spelled + "」");
        }
        // 顶层（和 format / site / signature 并列）出现这些名字同样拒绝：签名不用变
        for (String name : SENSITIVE) {
            JsonObject pack = pack(site("oa"), keys);
            pack.addProperty(name, "x");
            ToolResult r = gated(approve()).execute(importArgs(write("t.json", pack).toString(), "userConfirmed", true));
            refused(r, "manifest_rejected", "「" + name + "」");
        }
        assertTrue(Files.notExists(sitesDir));
    }

    /** 下划线 / 连字符 / 空格隔开的写法一样点名拒绝（api_key、Api-Key、PASS-WORD、pass word），说明里点的是原名；不含敏感词的带下划线字段照旧只是进 ignoredFields */
    @Test public void sensitiveFieldsAreRecognizedHoweverTheyAreSpelled() throws Exception {
        for (String spelled : new String[]{"api_key", "Api-Key", "PASS-WORD", "pass word", "PASSWORD "}) {
            // site 里带：签名是对的也拒绝
            JsonObject site = site("oa");
            site.addProperty(spelled, "x");
            ToolResult r = gated(approve()).execute(importArgs(write("s.json", pack(site, keys)).toString(), "userConfirmed", true));
            refused(r, "manifest_rejected", "「" + spelled + "」");
            assertTrue("没建目录: " + spelled, Files.notExists(sitesDir));
            // 顶层（和 format / site / signature 并列）这样写同样拒绝：签名不用变
            JsonObject pack = pack(site("oa"), keys);
            pack.addProperty(spelled, "x");
            r = gated(approve()).execute(importArgs(write("t.json", pack).toString(), "userConfirmed", true));
            refused(r, "manifest_rejected", "「" + spelled + "」");
            assertTrue("没建目录: " + spelled, Files.notExists(sitesDir));
        }
        // 不含敏感词的带下划线 / 连字符的字段：不是敏感字段，照旧忽略、原名记进 ignoredFields
        JsonObject site = site("oa");
        site.addProperty("generated_by", "某个工具");
        site.addProperty("updated-at", "2020-01-01");
        JsonObject out = ok(gated(approve()).execute(importArgs(write("ignored.json", pack(site, keys)).toString(), "userConfirmed", true)));
        assertEquals("ok", out.get("manifestImport").getAsString());
        assertEquals(Arrays.asList("name", "origins"), strings(out.getAsJsonArray("appliedFields")));
        assertEquals(Arrays.asList("generated_by", "updated-at"), strings(out.getAsJsonArray("ignoredFields")));
        assertEquals(Collections.singletonList("oa.json"), names(sitesDir));
    }

    @Test public void whitelistedFieldsOfTheWrongTypeAreRefusedAndUnknownOnesAreIgnored() throws Exception {
        String[][] wrong = {{"id", "5"}, {"id", "null"}, {"name", "5"}, {"name", "[\"n\"]"}, {"entryUrl", "null"}, {"notes", "true"},
                {"origins", "[]"}, {"origins", "\"http://oa\""}, {"origins", "[5]"}, {"origins", "{\"a\":1}"},
                {"paths", "{\"a\":5}"}, {"paths", "[\"/a\"]"}, {"selectors", "{\"a\":null}"}, {"selectors", "\"#a\""},
                {"timeouts", "{\"a\":\"8000\"}"}, {"timeouts", "{\"a\":8000.5}"}, {"timeouts", "{\"a\":9223372036854775808}"},
                {"timeouts", "8000"}, {"timeouts", "[8000]"}};
        for (String[] one : wrong) {
            JsonObject site = site("oa");
            site.add(one[0], JsonParser.parseString(one[1]));
            ToolResult r = gated(approve()).execute(importArgs(write("t.json", pack(site, keys)).toString(), "userConfirmed", true));
            refused(r, "manifest_rejected", one[0]);
            assertTrue("没建目录: " + one[0] + "=" + one[1], Files.notExists(sitesDir));
        }
        // 不认识的字段：忽略、原名记进 ignoredFields（denyClickText 也在内）；顶层的未知键直接忽略、不记录
        JsonObject pack = pack("{\"id\":\"oa\",\"name\":\"办公OA\",\"origins\":[\"http://oa\"],\"denyClickText\":[\"删除\"],\"updatedAt\":\"2020-01-01\",\"whoKnows\":1}", keys);
        pack.addProperty("description", "导出的一份");
        pack.addProperty("generatedBy", "某个工具");
        JsonObject out = ok(gated(approve()).execute(importArgs(write("ignored.json", pack).toString(), "userConfirmed", true)));
        assertEquals(Arrays.asList("name", "origins"), strings(out.getAsJsonArray("appliedFields")));
        assertEquals(Arrays.asList("denyClickText", "updatedAt", "whoKnows"), strings(out.getAsJsonArray("ignoredFields")));
        assertEquals("包里的 denyClickText 不生效", 0, store.get("oa").denyClickText.size());
    }

    // ==================== 4. 和原来那一段 site_save 接上之后 ====================

    @Test public void contentThatFailsBrowserSiteProblemsIsRefusedAndTheOldFileIsUntouched() throws Exception {
        oa();
        Path saved = sitesDir.resolve("oa.json");
        byte[] before = Files.readAllBytes(saved);
        String[] bad = {"{\"id\":\"oa\",\"origins\":[\"不是地址\"]}", "{\"id\":\"oa\",\"entryUrl\":\"http://evil/x\"}",
                "{\"id\":\"oa\",\"timeouts\":{\"wait_text\":999999}}", "{\"id\":\"oa\",\"timeouts\":{\"wait_text\":500}}", "{\"id\":\"oa\",\"paths\":{\"待办\":\"todo\"}}", "{\"id\":\"oa\",\"name\":\"\"}"};
        for (String content : bad) {
            ToolResult r = gated(approve()).execute(importArgs(write("bad.json", pack(content, keys)).toString(), "userConfirmed", true));
            assertFalse(r.output, r.ok);
            assertTrue(r.output, r.output.contains("站点档案不合规，没有保存"));
            assertArrayEquals("旧站点文件的字节前后完全相同：" + content, before, Files.readAllBytes(saved));
        }
        // 用户看到卡了也没用：不合规的在确认之前就拦下
        assertEquals(Collections.singletonList("oa.json"), names(sitesDir));
    }

    @Test public void updatingAnExistingSiteOnlyTouchesTheFieldsThePackCarries() throws Exception {
        BrowserSite old = oa();
        String content = "{\"id\":\"oa\",\"notes\":\"SQL 查询要等 20 秒\",\"paths\":{\"新建画布\":\"/canvas/new\"},\"denyClickText\":[\"作废\",\"全部删除\"]}";
        Path file = write("update.json", pack(content, keys));
        JsonObject out = ok(gated(approve()).execute(importArgs(file.toString(), "siteId", "oa", "userConfirmed", true)));
        assertFalse(out.get("created").getAsBoolean());
        assertEquals("ok", out.get("manifestImport").getAsString());
        assertEquals("oa", out.get("siteId").getAsString());
        assertEquals(Arrays.asList("notes", "paths"), strings(out.getAsJsonArray("appliedFields")));
        assertEquals("denyClickText 不从包里读：忽略，名字记下来", Collections.singletonList("denyClickText"), strings(out.getAsJsonArray("ignoredFields")));
        BrowserSite back = store.get("oa");
        assertEquals("包里没带的字段保持原值", "办公OA", back.name);
        assertEquals("http://oa/home", back.entryUrl);
        assertEquals(Collections.singletonList("http://oa"), back.origins);
        assertEquals("旧的 login 不变", "sso", back.login.mode);
        assertEquals(Collections.singletonList("https://sso.corp/*"), back.login.urlPatterns);
        assertEquals(Collections.singletonList("退出"), back.login.successHints);
        assertEquals("包里的 denyClickText 不生效，旧的照旧", Collections.singletonList("删除"), back.denyClickText);
        assertEquals(old.notes + "\n" + DAY + "SQL 查询要等 20 秒", back.notes);
        assertEquals("/todo", back.paths.get("待办"));
        assertEquals("/canvas/new", back.paths.get("新建画布"));
        assertEquals("#user", back.selectors.get("用户名"));
    }

    @Test public void thePackMustCarryAValidIdAndOriginsForANewSite() throws Exception {
        // 不带 id：当前页面就在这个站点上（手写时能按页面推出 oa），导入也不推
        refused(gated(approve()).execute(importArgs(write("a.json", pack("{\"name\":\"办公OA\",\"origins\":[\"http://oa\"]}", keys)).toString(), "userConfirmed", true)),
                "manifest_rejected", "id");
        // id 的规矩和档案文件名是同一条：小写字母 / 数字 / 下划线 / 连字符，开头是字母或数字，最长 40
        for (String id : new String[]{"OA", "-oa", "_oa", "a b", "a.b", "中文", "oa/", repeat('a', 41)}) {
            JsonObject site = site(id);
            refused(gated(approve()).execute(importArgs(write("a.json", pack(site, keys)).toString(), "userConfirmed", true)), "manifest_rejected", "id");
        }
        assertTrue(Files.notExists(sitesDir));
        // 新建站点（档案库里还没有这个 id）而包里没有 origins：不从当前页面取
        refused(gated(approve()).execute(importArgs(write("a.json", pack("{\"id\":\"new1\",\"name\":\"新站\"}", keys)).toString(), "userConfirmed", true)),
                "manifest_rejected", "origins");
        assertTrue(Files.notExists(sitesDir));
        // 已有的站点不带 origins 也行：只改带了的字段
        oa();
        assertEquals("ok", ok(gated(approve()).execute(importArgs(write("a.json", pack("{\"id\":\"oa\",\"notes\":\"只有备注\"}", keys)).toString(), "userConfirmed", true)))
                .get("manifestImport").getAsString());
        assertEquals(Collections.singletonList("http://oa"), store.get("oa").origins);
        // 参数里另带了 siteId、和包里的 id 不一致
        refused(gated(approve()).execute(importArgs(write("a.json", pack(site("oa"), keys)).toString(), "siteId", "hr", "userConfirmed", true)),
                "manifest_rejected", "siteId");
        assertNull("没有换一个 id 存下来", store.get("hr"));
        // siteId 一致、或者不带 siteId，都可以
        assertEquals("ok", ok(gated(approve()).execute(importArgs(write("a.json", pack(site("oa"), keys)).toString(), "siteId", "oa", "userConfirmed", true)))
                .get("manifestImport").getAsString());
        // name 可以缺：新站点的名字取 origins 第一项的主机名——不拿当前页面的标题（替身的当前页是 http://oa/todo、标题「待办 - 办公OA」，和 hr.corp 不相干）
        JsonObject defaulted = ok(gated(approve()).execute(importArgs(write("a.json", pack("{\"id\":\"hr3\",\"origins\":[\"http://hr.corp\"]}", keys)).toString(), "userConfirmed", true)));
        assertEquals("ok", defaulted.get("manifestImport").getAsString());
        assertEquals("默认取的 name 也记在 changed 里", Arrays.asList("name", "origins"), strings(defaulted.getAsJsonArray("changed")));
        assertEquals("但它不算包里带了的字段", Collections.singletonList("origins"), strings(defaulted.getAsJsonArray("appliedFields")));
        assertEquals("hr", store.get("hr3").name);
        // 正好 40 个字符的 id 合法
        assertEquals("ok", ok(gated(approve()).execute(importArgs(write("a.json", pack(site(repeat('a', 40)), keys)).toString(), "userConfirmed", true)))
                .get("manifestImport").getAsString());
        assertNotNull(store.get(repeat('a', 40)));
    }

    @Test public void theConfirmCardCannotBeBypassed() throws Exception {
        String path = write("oa.json", pack(OA, keys)).toString();
        // 不带 userConfirmed：不弹卡、不存
        FakeConfirmUi ui = approve();
        ToolResult r = gated(ui).execute(importArgs(path));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("站点档案没有保存") && r.output.contains("userConfirmed=true"));
        assertTrue("没带 userConfirmed 就不弹卡", ui.asked.isEmpty());
        // 用户在卡上拒绝
        ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        r = gated(ui).execute(importArgs(path, "userConfirmed", true));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("用户没有确认"));
        assertEquals(1, ui.asked.size());
        assertTrue("弹的那张卡写明是从能力包导入：" + ui.asked.get(0), ui.asked.get(0).contains("从已验签的能力包导入，新建站点档案「办公OA（oa）」"));
        // 没有确认通道的会话（后台子 Agent）
        r = new BrowserActionTool(manager, workspace).execute(importArgs(path, "userConfirmed", true));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("没有用户确认通道"));
        // quickNote 不能让导入免确认（免确认的开关开着或关着都一样）
        ui = approve();
        refused(gated(ui).execute(importArgs(path, "quickNote", true, "userConfirmed", true, "siteId", "oa")), "manifest_rejected", "quickNote");
        config.siteQuickNoteEnabled = false;
        refused(gated(ui).execute(importArgs(path, "quickNote", true, "userConfirmed", true, "siteId", "oa")), "manifest_rejected", "quickNote");
        // site / appendNote 不能和能力包同用
        refused(gated(ui).execute(importArgs(path, "site", new JsonObject(), "userConfirmed", true)), "manifest_rejected", "site");
        refused(gated(ui).execute(importArgs(path, "appendNote", "一句话", "userConfirmed", true)), "manifest_rejected", "appendNote");
        assertTrue("一次都没弹卡", ui.asked.isEmpty());
        assertTrue(Files.notExists(sitesDir));
        // 同一份包：用户同意了才存（site 给了 null、appendNote 是空白，都不算带）
        JsonObject out = ok(gated(ui).execute(importArgs(path, "site", JsonNull.INSTANCE, "appendNote", "   ", "userConfirmed", true)));
        assertEquals("ok", out.get("manifestImport").getAsString());
        assertEquals(1, ui.asked.size());
        assertEquals(Collections.singletonList("oa.json"), names(sitesDir));
    }

    /** 包里不带 name 的新站点：名字取 origins 第一项的主机名，不拿当前页面的标题——浏览器没连上、标题取不到（空串）的时候也一样，不再报 Index: 0, Size: 0 */
    @Test public void aNewSiteWithoutANameTakesTheHostOfTheFirstOriginEvenWhenThePageTitleIsMissing() throws Exception {
        session.pageTitle = "";   // 浏览器没连上：当前页面的标题取不到
        Path file = write("hr.json", pack("{\"id\":\"hr\",\"origins\":[\"http://hr.corp:8080\",\"http://other.corp\"]}", keys));
        FakeConfirmUi ui = approve();
        JsonObject out = ok(gated(ui).execute(importArgs(file.toString(), "userConfirmed", true)));
        assertTrue(out.get("saved").getAsBoolean());
        assertTrue(out.get("created").getAsBoolean());
        assertEquals("ok", out.get("manifestImport").getAsString());
        assertEquals("取到的 name 不算包里带了的字段", Collections.singletonList("origins"), strings(out.getAsJsonArray("appliedFields")));
        assertEquals("取到的 name 也记在 changed 里", Arrays.asList("name", "origins"), strings(out.getAsJsonArray("changed")));
        assertEquals("名字是 origins 第一项的主机名（不带端口，也不取第二项）", "hr", store.get("hr").name);
        assertEquals("档案库里只有这一个文件", Collections.singletonList("hr.json"), names(sitesDir));
        assertEquals("site_get 读回来的也是它", "hr",
                ok(gated(approve()).execute(json("action", "site_get", "siteId", "hr"))).get("name").getAsString());
        // 已有的站点：包里不带 name 就不动旧的名字（当前页面是什么标题都不相干）
        session.pageTitle = "某个不相干的页面";
        out = ok(gated(approve()).execute(importArgs(write("hr2.json", pack("{\"id\":\"hr\",\"notes\":\"再记一句\"}", keys)).toString(), "userConfirmed", true)));
        assertFalse(out.get("created").getAsBoolean());
        assertEquals(Collections.singletonList("notes"), strings(out.getAsJsonArray("appliedFields")));
        assertEquals("旧的名字不变", "hr", store.get("hr").name);
        assertEquals(Collections.singletonList("hr.json"), names(sitesDir));
        // 主机名推不出合法的名字（IPv6 字面量）：不设，照旧交给后面的默认规则（当前页面的标题）
        out = ok(gated(approve()).execute(importArgs(write("v6.json", pack("{\"id\":\"v6\",\"origins\":[\"http://[::1]:8080\"]}", keys)).toString(), "userConfirmed", true)));
        assertEquals(Collections.singletonList("origins"), strings(out.getAsJsonArray("appliedFields")));
        assertEquals("推不出主机名就还是原来的默认规则", "某个不相干的页面", store.get("v6").name);
    }

    /** 确认卡上写明是从能力包导入：只在前面加一句，其余文字和不带能力包的 site_save 一字不差；包文件的路径不上卡片 */
    @Test public void theConfirmCardSaysTheSiteComesFromACapabilityPack() throws Exception {
        Path file = write("oa-pack.json", pack(OA, keys));
        FakeConfirmUi importing = approve();
        assertTrue(ok(gated(importing).execute(importArgs(file.toString(), "userConfirmed", true))).get("saved").getAsBoolean());
        assertEquals(1, importing.asked.size());
        String card = importing.asked.get(0);
        assertTrue("新建的卡片写明来源：" + card, card.contains("从已验签的能力包导入，新建站点档案「办公OA（oa）」：http://oa。"));
        assertFalse("包文件的路径不上卡片：" + card, card.contains(file.toString()) || card.contains("oa-pack.json"));
        // 修改已有的站点：「站点档案没有保存：…」这类回执里的卡片文案同样带着这一句
        ToolResult r = gated(approve()).execute(importArgs(file.toString()));
        assertFalse(r.output, r.ok);
        assertTrue(r.output, r.output.contains("站点档案没有保存：从已验签的能力包导入，修改站点档案「办公OA（oa）」"));
        // 同一份档案不带能力包（另一个空的档案库，同样是新建）：文案里没有这一句，其余和导入的卡片一字不差
        BrowserSiteStore plain = new BrowserSiteStore(tmp.getRoot().toPath().resolve("plain"));
        session.setSites(plain);
        FakeConfirmUi handwritten = approve();
        assertTrue(ok(gated(handwritten).execute(json("action", "site_save", "siteId", "oa", "site", JsonParser.parseString(OA), "userConfirmed", true)))
                .get("saved").getAsBoolean());
        assertEquals(1, handwritten.asked.size());
        assertFalse("不带能力包的卡片没有这一句：" + handwritten.asked.get(0), handwritten.asked.get(0).contains("能力包"));
        // 卡片在 what 前面本来就有确认门自己的「! 高危操作 」：那一句紧跟在它后面（上面的 contains 钉着），去掉之后和不带能力包的卡片一字不差
        assertEquals(cardHead(handwritten.asked.get(0)), cardHead(card).replace("从已验签的能力包导入，", ""));
        assertEquals("不带能力包的那次也存下了同一份档案", "办公OA", plain.get("oa").name);
        assertEquals(1, plain.list().size());
    }

    // ==================== 5. 文件路径 ====================

    @Test public void pathsOutsideTheWorkspaceMissingFilesAndOversizedPacksAreRejected() throws Exception {
        JsonObject good = pack(OA, keys);
        Path outside = tmp.newFolder("outside").toPath().resolve("pack.json");
        Files.write(outside, good.toString().getBytes(StandardCharsets.UTF_8));
        Path sibling = tmp.getRoot().toPath().resolve("pack.json");
        Files.write(sibling, good.toString().getBytes(StandardCharsets.UTF_8));
        // siteManifestPath 不是字符串（数组 / 对象 / 数字）：不当成没带，按类型不对拒绝
        for (JsonElement bad : new JsonElement[]{new JsonArray(), new JsonObject(), new JsonPrimitive(5)})
            refused(gated(approve()).execute(importArgs(bad, "userConfirmed", true)), "manifest_rejected", "siteManifestPath");
        // 工作区外的绝对路径；用 .. 越出去（相对写法、带工作区前缀的写法、正反斜杠）
        for (String raw : new String[]{outside.toString(), "../pack.json", "..\\pack.json",
                ws.resolve("..").resolve("pack.json").toString(), ws.resolve("sub").resolve("..").resolve("..").resolve("pack.json").toString()}) {
            refused(gated(approve()).execute(importArgs(raw, "userConfirmed", true)), "manifest_rejected", "工作区");
        }
        // 不存在的文件
        Path missing = ws.resolve("missing.json");
        refused(gated(approve()).execute(importArgs(missing.toString(), "userConfirmed", true)), "manifest_rejected");
        assertTrue("读不到也不会去建它", Files.notExists(missing));
        // 扩展名不是 .json
        for (String name : new String[]{"pack.txt", "pack.json.bak", "pack"}) {
            Path file = write(name, good);
            refused(gated(approve()).execute(importArgs(file.toString(), "userConfirmed", true)), "manifest_rejected", ".json");
        }
        // 名字像文件的目录
        Path dir = Files.createDirectory(ws.resolve("dir.json"));
        refused(gated(approve()).execute(importArgs(dir.toString(), "userConfirmed", true)), "manifest_rejected");
        // 超过 128KB
        Path big = write("big.json", padded(pack(OA, keys), LIMIT + 1));
        refused(gated(approve()).execute(importArgs(big.toString(), "userConfirmed", true)), "manifest_rejected", "128KB");
        assertTrue("全是拒绝：档案库目录没有被建出来", Files.notExists(sitesDir));
        // 没配工作区
        BrowserActionTool noWorkspace = new BrowserActionTool(session, null);
        noWorkspace.setClosedLoopConfig(config);
        refused(noWorkspace.execute(importArgs(write("oa.json", good).toString(), "userConfirmed", true)), "manifest_rejected", "工作区");
        assertTrue(Files.notExists(sitesDir));
        // 正好 128KB 读得下；后缀不分大小写
        Path exact = write("exact.json", padded(pack(OA, keys), LIMIT));
        assertEquals("ok", ok(gated(approve()).execute(importArgs(exact.toString(), "userConfirmed", true))).get("manifestImport").getAsString());
        assertEquals("ok", ok(gated(approve()).execute(importArgs(write("UPPER.JSON", good).toString(), "userConfirmed", true))).get("manifestImport").getAsString());
        // 工作区里的相对路径
        Files.createDirectory(ws.resolve("packs"));
        Path relative = write("packs/oa.json", good);
        assertEquals(relative, ws.resolve("packs").resolve("oa.json"));
        assertEquals("ok", ok(gated(approve()).execute(importArgs("packs/oa.json", "userConfirmed", true))).get("manifestImport").getAsString());
        assertEquals("ok", ok(gated(approve()).execute(importArgs("./packs/../packs/oa.json", "userConfirmed", true))).get("manifestImport").getAsString());
        assertEquals(Collections.singletonList("oa.json"), names(sitesDir));
        // 被别的程序锁住的文件读不出来（Windows 按字节范围锁；别的系统上读不受锁影响，不测这一段）
        if (File.separatorChar == '\\') {
            Path lockedFile = write("locked.json", good);
            try (FileChannel channel = FileChannel.open(lockedFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
                 FileLock lock = channel.lock()) {
                assertNotNull(lock);
                refused(gated(approve()).execute(importArgs(lockedFile.toString(), "userConfirmed", true)), "manifest_rejected", "读不出来");
            }
        }
    }

    @Test public void aSymbolicLinkIsRefusedEvenWhenItPointsInsideTheWorkspace() throws Exception {
        Path real = write("real.json", pack(OA, keys));
        Path link = ws.resolve("link.json");
        try {
            Files.createSymbolicLink(link, real);
        } catch (FileSystemException | UnsupportedOperationException noPrivilege) {
            Assume.assumeNoException("这台机器上建不了符号链接", noPrivilege);
        }
        try {
            refused(gated(approve()).execute(importArgs(link.toString(), "userConfirmed", true)), "manifest_rejected", "符号链接");
            assertTrue(Files.notExists(sitesDir));
        } finally {
            Files.deleteIfExists(link);
        }
    }

    // ==================== 6. 包的格式 ====================

    @Test public void malformedPacksAreRefusedWithTheirOwnCodes() throws Exception {
        String site = site("oa").toString(), signature = sign(site("oa"), keys.getPrivate());
        String with = String.format("{\"format\":\"%s\",\"site\":%s,\"signature\":\"%s\"}", FORMAT, site, signature);
        String[][] cases = {
                {"not json", "manifest_rejected"}, {"", "manifest_rejected"}, {"[]", "manifest_rejected"},
                {"{\"site\":" + site + ",\"signature\":\"" + signature + "\"}", "manifest_rejected"},
                {"{\"format\":\"minion-site-pack-v2\",\"site\":" + site + ",\"signature\":\"" + signature + "\"}", "manifest_rejected"},
                {"{\"format\":1,\"site\":" + site + ",\"signature\":\"" + signature + "\"}", "manifest_rejected"},
                {"{\"format\":\"" + FORMAT + "\",\"signature\":\"" + signature + "\"}", "manifest_rejected"},
                {"{\"format\":\"" + FORMAT + "\",\"site\":[],\"signature\":\"" + signature + "\"}", "manifest_rejected"},
                {"{\"format\":\"" + FORMAT + "\",\"site\":null,\"signature\":\"" + signature + "\"}", "manifest_rejected"},
                {"{\"format\":\"" + FORMAT + "\",\"site\":" + site + "}", "signature_invalid"},
                {"{\"format\":\"" + FORMAT + "\",\"site\":" + site + ",\"signature\":123}", "signature_invalid"},
                {"{\"format\":\"" + FORMAT + "\",\"site\":" + site + ",\"signature\":\"not base64!!\"}", "signature_invalid"},
                {"{\"format\":\"" + FORMAT + "\",\"site\":" + site + ",\"signature\":\"\"}", "signature_invalid"},
                {with + " trailing", "manifest_rejected"}};
        for (String[] one : cases) {
            ToolResult r = gated(approve()).execute(importArgs(write("m.json", one[0]).toString(), "userConfirmed", true));
            refused(r, one[1]);
            assertTrue("没建目录: " + one[0], Files.notExists(sitesDir));
        }
        // 重复的键按 JSON 的规矩取最后一个：验的、用的都是最后那一份（前面那份的签名验不过它）
        refused(gated(approve()).execute(importArgs(write("m.json",
                String.format("{\"format\":\"%s\",\"site\":%s,\"site\":%s,\"signature\":\"%s\"}", FORMAT, site, OA, signature)).toString(), "userConfirmed", true)),
                "signature_invalid", "签名");
        // 签错了地方：签的是整份包，不是 site 子对象
        JsonObject whole = new JsonObject();
        whole.addProperty("format", FORMAT);
        whole.add("site", site("oa"));
        whole.addProperty("signature", sign(whole, keys.getPrivate()));
        refused(gated(approve()).execute(importArgs(write("m.json", whole).toString(), "userConfirmed", true)), "signature_invalid", "签名");
        // 顶层一个不认识的键里嵌套很深（两万层）：解析之前就按嵌套太深拒绝，不把解析器的栈打穿；
        // 深度在限度里的照常（它不在 site 里，不影响签名）
        for (int depth : new int[]{20000, 20}) {
            StringBuilder deep = new StringBuilder(with.substring(0, with.length() - 1)).append(",\"extra\":");
            for (int i = 0; i < depth; i++) deep.append('[');
            for (int i = 0; i < depth; i++) deep.append(']');
            deep.append('}');
            ToolResult r = gated(approve()).execute(importArgs(write("m.json", deep.toString()).toString(), "userConfirmed", true));
            if (depth > 32) refused(r, "manifest_rejected", "嵌套");
            else assertEquals("ok", ok(r).get("manifestImport").getAsString());
        }
        // 带 UTF-8 BOM 的文件（PowerShell 5.1 的 Out-File / Set-Content -Encoding UTF8 就这么写）照常认
        Path bom = write("bom.json", "\uFEFF" + with);
        assertArrayEquals(new byte[]{(byte) 0xef, (byte) 0xbb, (byte) 0xbf}, Arrays.copyOf(Files.readAllBytes(bom), 3));
        assertEquals("ok", ok(gated(approve()).execute(importArgs(bom.toString(), "userConfirmed", true))).get("manifestImport").getAsString());
    }

    // ==================== 7. 规范化字节 ====================

    @Test public void canonicalBytesDependOnContentNotOnKeyOrder() throws Exception {
        String a = "{\"id\":\"oa\",\"name\":\"n\",\"origins\":[\"http://b\",\"http://a\"],\"paths\":{\"b\":\"/b\",\"a\":\"/a\"},\"timeouts\":{\"z\":8000,\"a\":1000,\"defaultLocatorMs\":5000}}";
        String b = "{\"timeouts\":{\"defaultLocatorMs\":5000,\"a\":1000,\"z\":8000},\"paths\":{\"a\":\"/a\",\"b\":\"/b\"},\"origins\":[\"http://b\",\"http://a\"],\"name\":\"n\",\"id\":\"oa\"}";
        byte[] canonical = SiteManifest.canonicalSiteBytes(JsonParser.parseString(a).getAsJsonObject());
        assertArrayEquals(canonical, SiteManifest.canonicalSiteBytes(JsonParser.parseString(b).getAsJsonObject()));
        assertEquals("键按 compareTo 排序，紧凑输出，没有空白",
                "{\"id\":\"oa\",\"name\":\"n\",\"origins\":[\"http://b\",\"http://a\"],\"paths\":{\"a\":\"/a\",\"b\":\"/b\"},\"timeouts\":{\"a\":1000,\"defaultLocatorMs\":5000,\"z\":8000}}",
                new String(canonical, StandardCharsets.UTF_8));
        // 按码位比：大写排在小写前面
        assertEquals("{\"B\":2,\"C\":3,\"a\":1,\"b\":4}", canon(JsonParser.parseString("{\"a\":1,\"B\":2,\"C\":3,\"b\":4}").getAsJsonObject()));
        // 对 a 签的名，b 那份（键的书写顺序不同）验得过
        JsonObject siteB = JsonParser.parseString(b).getAsJsonObject();
        JsonObject pack = new JsonObject();
        pack.addProperty("format", FORMAT);
        pack.add("site", siteB);
        pack.addProperty("signature", sign(JsonParser.parseString(a).getAsJsonObject(), keys.getPrivate()));
        assertEquals("ok", ok(gated(approve()).execute(importArgs(write("order.json", pack).toString(), "userConfirmed", true))).get("manifestImport").getAsString());
        // 数组的顺序是内容的一部分：换了顺序，同一把签名验不过
        String c = b.replace("[\"http://b\",\"http://a\"]", "[\"http://a\",\"http://b\"]");
        assertFalse(Arrays.equals(canonical, SiteManifest.canonicalSiteBytes(JsonParser.parseString(c).getAsJsonObject())));
        Path saved = sitesDir.resolve("oa.json");
        byte[] before = Files.readAllBytes(saved);
        pack.add("site", JsonParser.parseString(c).getAsJsonObject());
        refused(gated(approve()).execute(importArgs(write("order.json", pack).toString(), "userConfirmed", true)), "signature_invalid", "签名");
        assertArrayEquals(before, Files.readAllBytes(saved));
    }

    @Test public void canonicalBytesEscapeStringsAndKeepNumberLiterals() throws Exception {
        String notes = "引号\" 反斜杠\\ 换行\n 回车\r 制表\t 控制\u0001\u001f 斜杠/ 中文";
        JsonObject site = one("id", "oa");
        site.addProperty("notes", notes);
        // 只有换行 / 回车 / 制表用短写法；其余控制字符是反斜杠 u 加四位十六进制（小写）；非 ASCII 原样输出
        assertArrayEquals(
                "{\"id\":\"oa\",\"notes\":\"引号\\\" 反斜杠\\\\ 换行\\n 回车\\r 制表\\t 控制\\u0001\\u001f 斜杠/ 中文\"}".getBytes(StandardCharsets.UTF_8),
                SiteManifest.canonicalSiteBytes(site));
        assertEquals("{\"x\":\"\\u0008\\u000c\\u001f\"}", canon(one("x", "\b\f\u001f")));
        // 转义是单射：换行和「反斜杠 n」、落单的代理项和「?」得到的字节不同
        assertEquals("{\"x\":\"\\n\"}", canon(one("x", "\n")));
        assertEquals("{\"x\":\"\\\\n\"}", canon(one("x", "\\n")));
        assertEquals("{\"x\":\"\\ud800\"}", canon(one("x", "\ud800")));
        assertFalse(Arrays.equals(SiteManifest.canonicalSiteBytes(one("x", "\ud800")), SiteManifest.canonicalSiteBytes(one("x", "?"))));
        // 合法的增补字符原样输出（UTF-8 四字节）
        assertArrayEquals("{\"x\":\"\ud83d\ude00\"}".getBytes(StandardCharsets.UTF_8), SiteManifest.canonicalSiteBytes(one("x", "\ud83d\ude00")));
        // 数字按原始字面量输出：写法不同、值相同，字节不同
        assertEquals("{\"timeouts\":{\"a\":8000,\"b\":8000.0,\"big\":12345678901234567890,\"c\":1e3,\"d\":-0,\"e\":0.500}}", canon(JsonParser.parseString(
                "{\"timeouts\":{\"big\":12345678901234567890,\"e\":0.500,\"d\":-0,\"c\":1e3,\"b\":8000.0,\"a\":8000}}").getAsJsonObject()));
        JsonObject built = new JsonObject();
        built.addProperty("a", 8000);
        built.addProperty("b", 8000L);
        built.addProperty("c", 8000.5d);
        built.addProperty("d", "8000");
        assertEquals("{\"a\":8000,\"b\":8000,\"c\":8000.5,\"d\":\"8000\"}", canon(built));
        // 嵌套的数组 / 对象、布尔、null
        assertEquals("{\"a\":[1,[2,{\"c\":[]}]],\"b\":true,\"n\":null,\"o\":{}}",
                canon(JsonParser.parseString("{\"o\":{},\"n\":null,\"b\":true,\"a\":[1,[2,{\"c\":[]}]]}").getAsJsonObject()));
        // 规范化之后仍是同一个值的合法 JSON
        assertEquals(site, JsonParser.parseString(new String(SiteManifest.canonicalSiteBytes(site), StandardCharsets.UTF_8)));
        // 带这些字符的档案签得了、也验得过
        site.add("origins", array("http://oa"));
        JsonObject back = ok(gated(approve()).execute(importArgs(write("esc.json", pack(site, keys)).toString(), "userConfirmed", true)));
        assertEquals("ok", back.get("manifestImport").getAsString());
        assertEquals(DAY + notes, store.get("oa").notes);
    }

    // ==================== 8. 别的开关、帮助 ====================

    @Test public void theTargetPathSwitchDoesNotRewriteTheManifestCodes() throws Exception {
        config.targetPathEnabled = true;
        JsonObject tampered = JsonParser.parseString(OA).getAsJsonObject();
        JsonObject pack = pack(tampered, keys);
        tampered.addProperty("name", "改过的名字");
        refused(gated(approve()).execute(importArgs(write("t.json", pack).toString(), "userConfirmed", true)), "signature_invalid");
        // 路径里带着别的错误码会认的词：说明不回显路径，码还是自己的
        refused(gated(approve()).execute(importArgs("不存在的/not_found.json", "userConfirmed", true)), "manifest_rejected");
        assertEquals("ok", ok(gated(approve()).execute(importArgs(write("t.json", pack(OA, keys)).toString(), "userConfirmed", true))).get("manifestImport").getAsString());
    }

    @Test public void helpTopicSiteExplainsTheCapabilityPack() throws Exception {
        JsonObject out = ok(gated(approve()).execute(json("action", "help", "topic", "site")));
        String help = out.get("help").getAsString();
        for (String word : new String[]{"siteManifestPath", "browser.siteManifestEnabled", "browser.siteManifestPublicKey", "denyClickText 和 login 永远不从包里读",
                "ignoredFields", "确认卡", "quickNote", "appendNote",
                // P2-1 补丁的两点：不带 name 的新站点取 origins 第一项的主机名；确认卡上写明来源
                "名字取 origins 第一项的主机名", "卡片上写明是从已验签的能力包导入", "旧的名字不变"}) {
            assertTrue("topic=site 缺少 " + word + "：" + help, help.contains(word));
        }
    }
}
