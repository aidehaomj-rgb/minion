package com.minion.core.mcp;

import com.minion.core.security.SecretStore;
import com.minion.core.security.TrustedExecutable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * MCP 启动参数里以前不收的几种写法（2026-12-17 审计，认法在 {@code ArgSecrets}）：冒号写法（{@code --api-key:值}）、
 * {@code --header "Authorization: Bearer …"}、{@code --auth} 后面的凭据（认证方式不动）、{@code Password=…;} 这样的连接串。
 * 以前这几种写法的密钥留在 mcp.json 里。DPAPI 走可注入的 mock，不依赖本机 crypt32；不起任何子进程
 */
public class McpArgFormsCredentialsTest {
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

    private static final class BrokenDpapi implements SecretStore.Dpapi {
        public byte[] protect(byte[] plain) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
        public byte[] unprotect(byte[] blob) throws Exception { throw new IllegalStateException("DPAPI 不可用"); }
    }

    private static final String KEY = "sk-colon-111", PW = "pw-colon-222", HEADER_VALUE = "Authorization: Bearer tok-hdr-333",
            GKEY = "g-key-444", ATOKEN = "tok-auth-555", SCHEME_TOKEN = "tok-scheme-666", PW2 = "pw-ado-777",
            PW3 = "pw-libpq-888";
    private static final String[] SECRETS = {KEY, PW, "tok-hdr-333", GKEY, ATOKEN, SCHEME_TOKEN, PW2, PW3};
    private static final String[] NAMES = {"colon", "hdr", "auth", "scheme", "conn", "plain"};

    private static final List<String> COLON = Arrays.asList("serve", "--api-key:" + KEY, "--password:" + PW);
    private static final List<String> HEADER = Arrays.asList("mcp-remote", "https://remote.internal/mcp", "--header",
            HEADER_VALUE, "--headers=X-Goog-Api-Key: " + GKEY, "--header", "X-Tenant: acme");
    private static final List<String> AUTH = Arrays.asList("serve", "--auth", ATOKEN, "--auth-mode", "oauth");
    /** 方案名和凭据写在同一个参数里是凭据；分成两个参数（--auth Bearer 值）分不清方案名后面跟的是不是凭据，不收 */
    private static final List<String> SCHEME = Arrays.asList("serve", "--auth=Bearer " + SCHEME_TOKEN);
    private static final List<String> CONN = Arrays.asList("serve", "Host=db.internal;Database=app;User Id=app;Password=" + PW2 + ";",
            "host=db.internal user=app password=" + PW3, "Endpoint=https://s3.internal;Timeout=30");
    /** --auth 后面是认证方式：不是凭据，方式后面跟着的普通参数也不动 */
    private static final List<String> MODE = Arrays.asList("serve", "--auth", "none", "--authorization=basic", "--auth-mode", "oauth", "mcp-serve");
    /** 一个密钥都没有的启动参数：普通参数里有 key、有 token，普通的键值对，普通的头，都不动 */
    private static final List<String> PLAIN = Arrays.asList("--keyring", "C:/keys", "--token-file", "tok.txt", "--private-key-file", "id.pem",
            "--header", "X-Tenant: acme", "--auth-mode", "oauth", "Mode=read;Timeout=30", "user=app", "https://plain.internal/x?mode=fast");

    private static final List<List<String>> ARGUMENTS = Arrays.asList(COLON, HEADER, AUTH, SCHEME, CONN, PLAIN);
    /** 落盘的 JSON 里等号是转义写法：反斜杠、u、003d 六个字符（Gson 默认这么写） */
    private static final String EQ = "" + (char) 92 + "u003d";

    /** 旧版本的 mcp.json：几种写法的密钥和普通参数混在一起 */
    private static final String PLAIN_JSON = json(NAMES, ARGUMENTS);
    private static final String MODE_JSON = json(new String[]{"mode", "plain"}, Arrays.asList(MODE, PLAIN));

    private static String json(String[] names, List<List<String>> argumentLists) {
        StringBuilder out = new StringBuilder("{\"servers\":[");
        for (int i = 0; i < names.length; i++) {
            if (i > 0) out.append(',');
            out.append("{\"name\":\"").append(names[i]).append("\",\"transport\":\"stdio\",\"command\":\"node\",\"enabled\":true,\"args\":")
                    .append(args(argumentLists.get(i))).append(",\"env\":{},\"headers\":{}}");
        }
        return out.append("]}").toString();
    }

    private static String args(List<String> args) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) out.append(',');
            out.append('"').append(args.get(i)).append('"');
        }
        return out.append(']').toString();
    }

    private static SecretStore vault(Path jar, SecretStore.Dpapi dpapi) { return new SecretStore(jar, true, dpapi); }

    private static McpStore load(Path jar, String json, SecretStore secrets, boolean protect) throws Exception {
        Files.createDirectories(jar);
        Files.write(jar.resolve(McpStore.FILE_NAME), json.getBytes(StandardCharsets.UTF_8));
        return McpStore.load(jar, secrets, protect);
    }

    private static String read(Path jar) throws Exception {
        return new String(Files.readAllBytes(jar.resolve(McpStore.FILE_NAME)), StandardCharsets.UTF_8);
    }

    private static McpServer named(McpStore store, String name) {
        for (McpServer s : store.list()) if (name.equals(s.name)) return s;
        throw new AssertionError("没有这台服务器: " + name);
    }

    private static List<String> original(String name) { return ARGUMENTS.get(Arrays.asList(NAMES).indexOf(name)); }

    /** stdio 启动声明的信任指纹（与 McpManager.trustCheck 同口径，不含引用脚本） */
    private static String fingerprint(McpStore store, String name) {
        McpServer declared = store.declared(named(store, name));
        return TrustedExecutable.of(TrustedExecutable.TYPE_MCP, name, "user", declared.command, declared.args,
                declared.env, "", Collections.<Path>emptyList()).fingerprint();
    }

    private static void assertNoPlaintext(String onDisk) {
        for (String secret : SECRETS) assertFalse("文件里还有明文 " + secret, onDisk.contains(secret));
    }

    private static void assertOriginalArguments(McpStore store) {
        for (String name : NAMES) assertEquals(name, original(name), named(store, name).args);
    }

    @Test public void colonHeaderAuthAndConnectionStringCredentialsMoveIntoTheVault() throws Exception {
        Path jar = tmp.newFolder("forms").toPath();
        SecretStore secrets = vault(jar, new MockDpapi());
        McpStore store = load(jar, PLAIN_JSON, secrets, true);
        // 内存里与迁移前逐个相同：连接、设置窗口这些读取方不用改
        assertOriginalArguments(store);
        assertNull(store.credentialWarning());
        String onDisk = read(jar);
        assertNoPlaintext(onDisk);
        // 只收值：选项名、头的名字、认证方式留在文件里（--auth=Bearer 值 的方案名算值的一部分，一起收）
        assertTrue(onDisk, onDisk.contains("\"--api-key:secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"--password:secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"--header\",\"Authorization: secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("X-Goog-Api-Key: secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"--header\",\"X-Tenant: acme\""));
        assertTrue(onDisk, onDisk.contains("\"--auth\",\"secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"--auth-mode\",\"oauth\""));
        assertTrue(onDisk, onDisk.contains("\"--auth" + EQ + "secret:cred.mcp."));
        // 连接串整个一格收起来（分号隔开的和空白隔开的都认）；没有凭据的键值对原样
        List<String> declared = store.declared(named(store, "conn")).args;
        assertTrue(declared.get(1), declared.get(1).startsWith("secret:cred.mcp.conn-"));
        assertTrue(declared.get(2), declared.get(2).startsWith("secret:cred.mcp.conn-"));
        assertEquals(CONN.get(3), declared.get(3));
        assertEquals(PLAIN, store.declared(named(store, "plain")).args);
        assertEquals(8, secrets.list().size());
        // 重启再读：逐个相同
        McpStore again = McpStore.load(jar, secrets, true);
        assertOriginalArguments(again);
        assertNull(again.credentialWarning());
    }

    /** 轮换密钥：声明没变，身份不变，不用重新批准；改了别的（头的值里租户那一段、认证方式、主机）才要 */
    @Test public void rotationKeepsTheTrustIdentityAndOtherEditsBreakItForEveryForm() throws Exception {
        Path jar = tmp.newFolder("identity").toPath();
        SecretStore secrets = vault(jar, new MockDpapi());
        McpStore store = load(jar, PLAIN_JSON, secrets, true);
        String colon = fingerprint(store, "colon"), header = fingerprint(store, "hdr"), auth = fingerprint(store, "auth"),
                scheme = fingerprint(store, "scheme"), conn = fingerprint(store, "conn");
        named(store, "colon").args.set(1, "--api-key:sk-rotated-1");
        named(store, "hdr").args.set(3, "Authorization: Bearer tok-rotated-2");
        named(store, "hdr").args.set(4, "--headers=X-Goog-Api-Key: g-rotated-3");
        named(store, "auth").args.set(2, "tok-rotated-4");
        named(store, "scheme").args.set(1, "--auth=Bearer tok-rotated-5");
        named(store, "conn").args.set(1, "Host=db.internal;Database=app;User Id=app;Password=pw-rotated-6;");
        named(store, "conn").args.set(2, "host=db.internal user=app password=pw-rotated-7");
        store.save();
        String saved = read(jar);
        for (String rotated : new String[]{"sk-rotated-1", "tok-rotated-2", "g-rotated-3", "tok-rotated-4", "tok-rotated-5",
                "pw-rotated-6", "pw-rotated-7"})
            assertFalse(rotated, saved.contains(rotated));
        McpStore reloaded = McpStore.load(jar, secrets, true);
        assertEquals(Arrays.asList("serve", "--api-key:sk-rotated-1", "--password:" + PW), named(reloaded, "colon").args);
        assertEquals(colon, fingerprint(reloaded, "colon"));
        assertEquals(header, fingerprint(reloaded, "hdr"));
        assertEquals(auth, fingerprint(reloaded, "auth"));
        assertEquals(scheme, fingerprint(reloaded, "scheme"));
        assertEquals(conn, fingerprint(reloaded, "conn"));

        named(reloaded, "hdr").args.set(5, "X-Tenant: other");
        assertNotEquals(header, fingerprint(reloaded, "hdr"));
        named(reloaded, "auth").args.set(4, "none");
        assertNotEquals(auth, fingerprint(reloaded, "auth"));
        named(reloaded, "conn").args.set(1, "Host=other.internal;Database=app;User Id=app;Password=pw-rotated-6;");
        assertNotEquals(conn, fingerprint(reloaded, "conn"));
    }

    @Test public void authModesAndOrdinaryPairsAndHeadersAreNotCredentials() throws Exception {
        Path jar = tmp.newFolder("modes").toPath();
        SecretStore secrets = vault(jar, new MockDpapi());
        McpStore store = load(jar, MODE_JSON, secrets, true);
        assertEquals(MODE, named(store, "mode").args);
        assertEquals(PLAIN, named(store, "plain").args);
        assertEquals("什么都没收", 0, secrets.list().size());
        assertEquals("文件一个字都不用改", MODE_JSON, read(jar));
        assertNull(store.credentialWarning());
        assertFalse(McpStore.hasSecretArgument(MODE));
        assertFalse(McpStore.hasSecretArgument(PLAIN));
    }

    /** 回滚演练：开着收口迁移成引用 → 关掉收口，引用还原成明文写回文件，参数逐个回到迁移前的样子 → 再开，再迁移一遍 */
    @Test public void rollingProtectionBackReturnsTheExactOriginalArgumentsAndOnItGoesAgain() throws Exception {
        Path jar = tmp.newFolder("drill").toPath();
        SecretStore secrets = vault(jar, new MockDpapi());
        McpStore store = load(jar, PLAIN_JSON, secrets, true);
        assertNoPlaintext(read(jar));
        McpStore off = McpStore.load(jar, secrets, false);
        assertOriginalArguments(off);
        String restored = read(jar);
        assertFalse(restored, restored.contains("secret:cred.mcp."));
        for (String secret : SECRETS) assertTrue("还原后的文件里应当有 " + secret, restored.contains(secret));
        McpStore on = McpStore.load(jar, secrets, true);
        assertNoPlaintext(read(jar));
        assertOriginalArguments(on);
        assertEquals("来回一遍之后密钥条目不多不少", 8, secrets.list().size());
        assertEquals("再迁移一遍之后的声明和第一遍相同", store.declared(named(store, "hdr")).args,
                on.declared(named(on, "hdr")).args);
    }

    /** 引用的条目不在了：只有那一格在内存里是空的，占位原样留在文件里（冒号写法、头、连接串三种格子各一个） */
    @Test public void unresolvedReferencesOfTheNewFormsBlankOnlyTheirValueAndKeepTheirPlaceholders() throws Exception {
        Path jar = tmp.newFolder("unresolved").toPath();
        String json = "{\"servers\":[{\"name\":\"gw\",\"transport\":\"stdio\",\"command\":\"node\",\"enabled\":true,\"args\":["
                + "\"serve\",\"--api-key:secret:cred.mcp.gw.a.1-api-key\",\"--header\",\"Authorization: secret:cred.mcp.gw.a.3-header\","
                + "\"secret:cred.mcp.gw.a.4-dbpassword\",\"--verbose\"],\"env\":{},\"headers\":{}}]}";
        SecretStore secrets = vault(jar, new MockDpapi());
        secrets.set("cred.mcp.gw.a.3-header", "Bearer tok-hdr-333");   // 只剩头这一条还在
        McpStore store = load(jar, json, secrets, true);
        assertEquals(Arrays.asList("serve", "--api-key:", "--header", HEADER_VALUE, "", "--verbose"), named(store, "gw").args);
        String warning = store.credentialWarning();
        assertTrue(warning, warning.contains("2 项凭据无法解密"));
        store.save();
        String onDisk = read(jar);
        assertTrue(onDisk, onDisk.contains("\"--api-key:secret:cred.mcp.gw.a.1-api-key\""));
        // 解开的那一格存盘时按它自己结构上的名字写引用（既有行为）；解不开的两格占位原样
        assertTrue(onDisk, onDisk.contains("\"Authorization: secret:cred.mcp."));
        assertTrue(onDisk, onDisk.contains("\"secret:cred.mcp.gw.a.4-dbpassword\""));
        assertEquals(Arrays.asList("serve", "--api-key:", "--header", HEADER_VALUE, "", "--verbose"),
                named(McpStore.load(jar, secrets, true), "gw").args);
    }

    /** /doctor 里「MCP 启动参数里的密钥」的计数看得见这几种写法（密钥都在子进程命令行里） */
    @Test public void theDoctorCountSeesEveryForm() {
        assertTrue(McpStore.hasSecretArgument(Arrays.asList("serve", "--api-key:" + KEY)));
        assertTrue(McpStore.hasSecretArgument(Arrays.asList("--header", "Authorization: Bearer x")));
        assertTrue(McpStore.hasSecretArgument(Arrays.asList("--headers=Cookie: sid=1")));
        assertTrue(McpStore.hasSecretArgument(Arrays.asList("--auth", ATOKEN)));
        assertTrue(McpStore.hasSecretArgument(Arrays.asList("host=h password=p")));
        assertTrue(McpStore.hasSecretArgument(Arrays.asList("https://u:p@h/x")));
        assertTrue(McpStore.hasSecretArgument(Arrays.asList("jdbc:mysql://root:pw@h/db")));
        assertTrue(McpStore.hasSecretArgument(Arrays.asList("--token", "t")));
        assertFalse(McpStore.hasSecretArgument(null));
        assertFalse(McpStore.hasSecretArgument(Collections.<String>emptyList()));
        assertFalse(McpStore.hasSecretArgument(Arrays.asList("serve", "", "--port", "8080")));
    }

    @Test public void vaultUnavailableLeavesTheNewFormsInPlaintext() throws Exception {
        Path jar = tmp.newFolder("vault-down").toPath();
        McpStore store = load(jar, PLAIN_JSON, vault(jar, new BrokenDpapi()), true);
        assertOriginalArguments(store);
        String onDisk = read(jar);
        for (String secret : SECRETS) assertTrue(secret, onDisk.contains(secret));
        assertTrue(store.credentialWarning(), store.credentialWarning().contains("密钥库不可用"));
    }
}
