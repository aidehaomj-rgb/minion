package com.minion.core.mcp;

import com.google.gson.JsonPrimitive;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.TrustGate;
import com.minion.core.security.TrustedExecutable;
import com.minion.core.security.SecretStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * MCP 启动参数与地址里的凭据收口（2026-12-13 WP3）：写明白的凭据选项（--api-key、--token 这类名单）和带口令 / 密钥参数的
 * 地址进密钥库，普通参数里有 key 也不动；信任指纹按落盘声明算——轮换密钥不用重新批准，批准弹窗和信任记录里也只有引用。
 * DPAPI 走可注入的 mock，不依赖本机 crypt32；不起任何子进程
 */
public class McpArgCredentialsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 简单可逆 mock：XOR 定长密钥（仅测试 DPAPI 通道，非加密强度） */
    private static final class MockDpapi implements SecretStore.Dpapi {
        public byte[] protect(byte[] plain) {
            byte[] out = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) out[i] = (byte) (plain[i] ^ 0x5A);
            return out;
        }
        public byte[] unprotect(byte[] blob) { return protect(blob); }
    }

    /** DPAPI 不可用、又没设主密码：密钥库用不了 */
    private static final class BrokenDpapi implements SecretStore.Dpapi {
        public byte[] protect(byte[] plain) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
        public byte[] unprotect(byte[] blob) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
    }

    private static final String KEY = "sk-arg-111", TOKEN = "tok-arg-222", PASSWORD = "pw-arg-333", QUERY = "k-arg-444",
            URLTOKEN = "t-arg-555", ENV = "e-arg-666";
    private static final String[] SECRETS = {KEY, TOKEN, PASSWORD, QUERY, URLTOKEN, ENV};
    /** 落盘的 JSON 里等号是转义写法：反斜杠、u、003d 六个字符（Gson 默认这么写） */
    private static final String EQ = "" + (char) 92 + "u003d";

    private static final List<String> GW_ARGS = Arrays.asList("serve", "--api-key=" + KEY, "--token", TOKEN,
            "--keyring", "C:/keys", "--keyboard-layout", "us", "--private-key-file", "id.pem", "-k", "keep-me",
            "--AccessToken=" + QUERY);
    private static final List<String> DB_ARGS = Arrays.asList("postgres://ro:" + PASSWORD + "@db.internal:5432/app?sslmode=require",
            "https://files.internal/x?api_key=" + QUERY + "&mode=fast", "https://plain.internal/x?mode=fast");

    /** 旧版本的 mcp.json：密钥写在启动参数里、地址里，和普通参数混在一起 */
    private static final String PLAIN = "{\"servers\":["
            + "{\"name\":\"gw\",\"transport\":\"stdio\",\"command\":\"node\",\"enabled\":true,\"args\":" + args(GW_ARGS) + ","
            + "\"env\":{\"PATH\":\"C:/bin\",\"MY_TOKEN\":\"" + ENV + "\"},\"headers\":{}},"
            + "{\"name\":\"db\",\"transport\":\"stdio\",\"command\":\"mcp-remote\",\"enabled\":false,\"args\":" + args(DB_ARGS) + ","
            + "\"env\":{},\"headers\":{}},"
            + "{\"name\":\"remote\",\"transport\":\"streamable\",\"url\":\"https://mcp.example/mcp?token=" + URLTOKEN + "\","
            + "\"enabled\":true,\"env\":{},\"headers\":{}},"
            + "{\"name\":\"plain-remote\",\"transport\":\"streamable\",\"url\":\"https://mcp.example/mcp\",\"enabled\":true,"
            + "\"env\":{},\"headers\":{}}"
            + "]}";

    private static String args(List<String> args) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) out.append(',');
            out.append('"').append(args.get(i)).append('"');
        }
        return out.append(']').toString();
    }

    private Path jar(String name) throws Exception { return tmp.newFolder(name).toPath(); }
    private static Path file(Path jar) { return jar.resolve(McpStore.FILE_NAME); }

    private static void write(Path file, String text) throws Exception {
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static SecretStore vault(Path jar, SecretStore.Dpapi dpapi) { return new SecretStore(jar, true, dpapi); }

    /** stdio 启动声明的信任指纹（与 McpManager.trustCheck 同口径，不含引用脚本） */
    private static String fingerprint(String command, McpServer declared) {
        return TrustedExecutable.of(TrustedExecutable.TYPE_MCP, declared.name, "user", command, declared.args,
                declared.env, "", java.util.Collections.<Path>emptyList()).fingerprint();
    }

    @Test public void explicitSecretOptionsAndCredentialedUrlsMoveIntoTheVaultWhileOrdinaryArgsStay() throws Exception {
        Path jar = jar("migrate");
        write(file(jar), PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        McpStore store = McpStore.load(jar, secrets, true);
        McpServer gw = store.list().get(0), db = store.list().get(1);
        // 内存里与迁移前逐个相同：连接、设置窗口这些读取方不用改
        assertEquals(GW_ARGS, gw.args);
        assertEquals("C:/bin", gw.env.get("PATH"));
        assertEquals(ENV, gw.env.get("MY_TOKEN"));
        assertEquals(DB_ARGS, db.args);
        assertEquals("https://mcp.example/mcp?token=" + URLTOKEN, store.list().get(2).url);
        assertEquals("https://mcp.example/mcp", store.list().get(3).url);
        assertNull(store.credentialWarning());
        // 文件里一个密钥都没有
        String onDisk = read(file(jar));
        for (String secret : SECRETS) assertFalse(secret, onDisk.contains(secret));
        assertEquals(7, secrets.list().size());
        // 选项名留在文件里，值换成引用；普通参数原样
        assertTrue(onDisk, onDisk.contains("\"--api-key" + EQ + "secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"--token\",\"secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"--AccessToken" + EQ + "secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"MY_TOKEN\":\"secret:cred.mcp."));
        for (String ordinary : new String[]{"\"--keyring\",\"C:/keys\"", "\"--keyboard-layout\",\"us\"",
                "\"--private-key-file\",\"id.pem\"", "\"-k\",\"keep-me\"", "\"https://plain.internal/x?mode" + EQ + "fast\"",
                "\"PATH\":\"C:/bin\"", "\"url\":\"https://mcp.example/mcp\""})
            assertTrue(ordinary, onDisk.contains(ordinary));
        // 重启再读：逐个相同
        McpStore again = McpStore.load(jar, secrets, true);
        assertEquals(GW_ARGS, again.list().get(0).args);
        assertEquals(gw.env, again.list().get(0).env);
        assertEquals(DB_ARGS, again.list().get(1).args);
        assertEquals(store.list().get(2).url, again.list().get(2).url);
        assertNull(again.credentialWarning());
    }

    /** 同一个选项出现两次：两把各存各的 */
    @Test public void repeatedOptionsKeepTheirOwnValues() throws Exception {
        Path jar = jar("repeated");
        List<String> original = Arrays.asList("--token", "first-token", "--token", "second-token");
        write(file(jar), "{\"servers\":[{\"name\":\"two\",\"transport\":\"stdio\",\"command\":\"node\",\"enabled\":true,\"args\":"
                + args(original) + ",\"env\":{},\"headers\":{}}]}");
        SecretStore secrets = vault(jar, new MockDpapi());
        McpStore store = McpStore.load(jar, secrets, true);
        assertEquals(original, store.list().get(0).args);
        assertEquals(original, McpStore.load(jar, secrets, true).list().get(0).args);
        assertFalse(read(file(jar)).contains("first-token") || read(file(jar)).contains("second-token"));
        assertEquals(2, secrets.list().size());
    }

    @Test public void trustIdentityFollowsTheDeclarationNotTheSecretValue() throws Exception {
        Path jar = jar("identity");
        write(file(jar), PLAIN);
        SecretStore secrets = vault(jar, new MockDpapi());
        McpStore store = McpStore.load(jar, secrets, true);
        McpServer gw = store.list().get(0);
        McpServer before = store.declared(gw);
        assertTrue(before.args.get(1), before.args.get(1).startsWith("--api-key=secret:cred.mcp."));
        assertTrue(before.env.get("MY_TOKEN"), before.env.get("MY_TOKEN").startsWith("secret:cred.mcp."));
        assertEquals(gw.command, store.declared(gw).command);
        String approved = fingerprint("node", before);
        assertFalse(TrustedExecutable.of(TrustedExecutable.TYPE_MCP, gw.name, "user", "node", before.args, before.env, "",
                java.util.Collections.<Path>emptyList()).preview().contains(KEY));

        // 轮换密钥：声明没变，身份不变，不用重新批准
        gw.args.set(1, "--api-key=sk-rotated-999");
        gw.env.put("MY_TOKEN", "e-rotated-999");
        store.save();
        assertFalse(read(file(jar)).contains("sk-rotated-999"));
        McpStore reloaded = McpStore.load(jar, secrets, true);
        McpServer rotated = reloaded.list().get(0);
        assertEquals("sk-rotated-999", rotated.args.get(1).substring("--api-key=".length()));
        McpServer afterRotation = reloaded.declared(rotated);
        assertEquals(before.args, afterRotation.args);
        assertEquals(before.env, afterRotation.env);
        assertEquals(approved, fingerprint("node", afterRotation));

        // 改别的参数、改 env 变量名、改命令：声明变了，要重新批准
        rotated.args.set(rotated.args.indexOf("us"), "de");
        assertNotEquals(approved, fingerprint("node", reloaded.declared(rotated)));
        rotated.args.set(rotated.args.indexOf("de"), "us");
        rotated.env.put("MY_TOKEN2", rotated.env.remove("MY_TOKEN"));
        assertNotEquals(approved, fingerprint("node", reloaded.declared(rotated)));
        assertNotEquals(approved, fingerprint("nodejs", before));

        // 收口关着：文件里是明文，身份就是明文（与以前逐字相同）
        McpStore off = McpStore.load(jar, secrets, false);
        McpServer plain = off.list().get(0);
        assertEquals(plain.args, off.declared(plain).args);
        assertEquals(plain.env, off.declared(plain).env);
        assertTrue(plain.args.get(1).endsWith("sk-rotated-999"));
    }

    /** 真实路径（闸门一律拒绝，零子进程）：批准弹窗拿到的摘要和信任规格里只有引用，没有密钥 */
    @Test public void theApprovalPromptOnlyEverSeesReferences() throws Exception {
        Path jar = jar("prompt");
        write(file(jar), PLAIN);
        McpStore store = McpStore.load(jar, vault(jar, new MockDpapi()), true);
        McpManager manager = new McpManager(store);
        List<TrustedExecutable> asked = new ArrayList<TrustedExecutable>();
        List<String> summaries = new ArrayList<String>();
        CountDownLatch failed = new CountDownLatch(1);
        manager.addListener(server -> { if (server.state == McpServer.State.FAILED) failed.countDown(); });
        manager.setTrustGate(new TrustGate(ProjectTrustStore.load(jar), true, (spec, reason, summary) -> {
            asked.add(spec);
            summaries.add(summary);
            return false;
        }));
        try {
            manager.ensureConnectedAsync("gw");
            if (!failed.await(30, TimeUnit.SECONDS)) fail("等待连接失败状态超时");
            assertEquals(1, asked.size());
            String preview = summaries.get(0);
            assertEquals(asked.get(0).preview(), preview);
            assertTrue(preview, preview.contains("--api-key=secret:cred.mcp.") && preview.contains("--token secret:cred.mcp."));
            for (String secret : SECRETS) {
                assertFalse(secret, preview.contains(secret));
                assertFalse(secret, asked.get(0).env.toString().contains(secret));
            }
            assertEquals(McpServer.State.FAILED, store.list().get(0).state);
            assertFalse("拒绝时信任记录不落盘", Files.exists(jar.resolve(".minion").resolve("trust.json")));
        } finally {
            manager.shutdown();
        }
    }

    /** 引用的条目不在了：只有那一格在内存里是空的，占位原样留在文件里；引用字符串不会被当成参数交给子进程 */
    @Test public void anUnresolvableReferenceBlanksOnlyThatValueAndKeepsItsPlaceholder() throws Exception {
        Path jar = jar("unresolved");
        write(file(jar), "{\"servers\":[{\"name\":\"gw\",\"transport\":\"stdio\",\"command\":\"node\",\"enabled\":true,"
                + "\"args\":[\"serve\",\"--api-key=secret:cred.mcp.gw.a.0-api-key\",\"--token\","
                + "\"secret:cred.mcp.gw.a.1-token\",\"--verbose\"],"
                + "\"env\":{\"MY_TOKEN\":\"secret:cred.mcp.gw.e.my-token-000000\"},\"headers\":{}}]}");
        SecretStore secrets = vault(jar, new MockDpapi());
        secrets.set("cred.mcp.gw.a.1-token", TOKEN);           // 只剩这一条还在
        McpStore store = McpStore.load(jar, secrets, true);
        McpServer gw = store.list().get(0);
        assertEquals(Arrays.asList("serve", "--api-key=", "--token", TOKEN, "--verbose"), gw.args);
        assertEquals("", gw.env.get("MY_TOKEN"));
        String warning = store.credentialWarning();
        assertTrue(warning, warning.contains("2 项凭据无法解密") && warning.contains("cred.mcp.gw.a.0-api-key"));
        store.save();
        String onDisk = read(file(jar));
        assertTrue(onDisk, onDisk.contains("\"--api-key" + EQ + "secret:cred.mcp.gw.a.0-api-key\""));
        assertTrue(onDisk, onDisk.contains("\"--token\",\"secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"MY_TOKEN\":\"secret:cred.mcp.gw.e.my-token-000000\""));
        // 重新填上就接得回去
        gw.args.set(1, "--api-key=sk-retyped");
        store.save();
        assertEquals("serve", McpStore.load(jar, secrets, true).list().get(0).args.get(0));
        assertEquals("--api-key=sk-retyped", McpStore.load(jar, secrets, true).list().get(0).args.get(1));
    }

    @Test public void vaultUnavailableLeavesEverythingInPlaintext() throws Exception {
        Path jar = jar("vault-down");
        write(file(jar), PLAIN);
        McpStore store = McpStore.load(jar, vault(jar, new BrokenDpapi()), true);
        assertEquals(GW_ARGS, store.list().get(0).args);
        assertEquals(DB_ARGS, store.list().get(1).args);
        assertTrue(store.credentialWarning(), store.credentialWarning().contains("密钥库不可用"));
        assertTrue(read(file(jar)).contains(KEY));
    }

    @Test public void onlyExplicitOptionNamesCountAsSecretOptions() {
        String[] ordinary = {"--key", "--key=sk-x", "--keyring", "--keyring=C:/k", "--keyboard-layout", "us",
                "--private-key-file", "id.pem", "-k", "keep-me", "--token-file", "tok.txt", "--api-keys", "-v", "-",
                "serve", "C:\\keys\\x", "", "--monkey", "--public-key"};
        for (String arg : ordinary) assertNull(arg, McpStore.optionName(new JsonPrimitive(arg)));
        assertNull("不是字符串的元素", McpStore.optionName(new JsonPrimitive(42)));
        assertEquals("api-key", McpStore.optionName(new JsonPrimitive("--api-key")));
        assertEquals("api-key", McpStore.optionName(new JsonPrimitive("--api-key=sk-x")));
        assertEquals("api-key", McpStore.optionName(new JsonPrimitive("--API_KEY")));
        assertEquals("api-key", McpStore.optionName(new JsonPrimitive("-ApiKey=v")));
        assertEquals("api-key", McpStore.optionName(new JsonPrimitive("--apiKey")));
        assertEquals("access-token", McpStore.optionName(new JsonPrimitive("--AccessToken=x")));
        assertEquals("token", McpStore.optionName(new JsonPrimitive("--token")));
        assertEquals("access-token", McpStore.optionName(new JsonPrimitive("--access_token=x")));
        assertEquals("auth-token", McpStore.optionName(new JsonPrimitive("--AUTH-TOKEN")));
        assertEquals("password", McpStore.optionName(new JsonPrimitive("--password")));
        assertEquals("secret", McpStore.optionName(new JsonPrimitive("--secret")));
    }

    @Test public void onlyAddressesThatCarryCredentialsAreRedacted() {
        String[] ordinary = {"C:\\keys\\x", "https://example.com/path#x", "https://user@host/x", "https://user:@host",
                "https://host/x?keyword=a&monkey=b&tokens=c", "serve.js", "--verbose", "http://[::1]:8080/x", ""};
        for (String plain : ordinary) assertNull(plain, McpStore.redactUrl(plain));
        assertNull(McpStore.redactUrl(null));
        assertEquals("https://u:***@h/x", McpStore.redactUrl("https://u:p@h/x"));
        assertEquals("jdbc:mysql://root:***@h/db", McpStore.redactUrl("jdbc:mysql://root:pw@h/db"));
        assertEquals("https://h/x?keyword=a&api_key=***&mode=fast", McpStore.redactUrl("https://h/x?keyword=a&api_key=k-1&mode=fast"));
        assertEquals("https://u:***@h/x?token=***&y=1#frag", McpStore.redactUrl("https://u:p@h/x?token=t&y=1#frag"));
        assertEquals("只打码密钥参数的值", "https://h/x?apiKey=***&keyword=a", McpStore.redactUrl("https://h/x?apiKey=k&keyword=a"));
        // 轮换密钥：打码后的样子不变，所以密钥名（引用的身份）也不变
        assertEquals(McpStore.redactUrl("https://u:old@h/x?token=old"), McpStore.redactUrl("https://u:new@h/x?token=new"));
        assertNotEquals(McpStore.redactUrl("https://u:p@h/x"), McpStore.redactUrl("https://u:p@other/x"));
    }

    /** 两处算 stdio 信任规格的地方都按落盘声明算（SDK 的 mcp 控制请求没有弹窗路径，这里查装配） */
    @Test public void bothTrustSpecSitesGoThroughTheDeclaredView() throws Exception {
        String manager = read(Paths.get("src/main/java/com/minion/core/mcp/McpManager.java"));
        String sdk = read(Paths.get("src/main/java/com/minion/core/cli/SdkControlHandlers.java"));
        assertTrue(manager, manager.contains("McpServer declared = store.declared(s);"));
        assertTrue(manager, manager.contains("s.command, declared.args, declared.env, \"\","));
        assertTrue(sdk, sdk.contains("McpServer declared = mcp.declared(s);"));
        assertTrue(sdk, sdk.contains("s.command, declared.args, declared.env,"));
    }
}
