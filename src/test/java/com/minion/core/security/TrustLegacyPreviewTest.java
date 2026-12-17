package com.minion.core.security;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * 旧信任记录里的明文（2026-12-17 审计）：2026-12-13 WP3 之前批准的 MCP 服务器把启动参数原样记在 trust.json 的 preview 里，
 * 写在参数里的密钥就一直留在文件里。现在读入时从第一个带凭据的词起截掉，文件跟着重写；指纹和批准时间不动，
 * 没有凭据的记录一个字不改、文件不写
 */
public class TrustLegacyPreviewTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String TOKEN = "tok-legacy-123", FP = repeat("a1", 64), FP2 = repeat("b2", 64);
    private static final String CUT = "…（后面的参数含凭据，已略去）";
    private static final String LEGACY_PREVIEW = "npx -y mcp-remote https://x/mcp --header Authorization: Bearer " + TOKEN + " --verbose";

    /** 12-13 之前批准的 MCP 服务器：启动参数里的密钥原样在 preview 里；同一个文件里还有一条普通参数的记录 */
    private static final String LEGACY = "{\"mcp\":{"
            + "\"gw\":{\"fingerprint\":\"" + FP + "\",\"approvedAt\":\"2026-12-01T10:00:00Z\",\"preview\":\"" + LEGACY_PREVIEW + "\"},"
            + "\"plain\":{\"fingerprint\":\"" + FP2 + "\",\"approvedAt\":\"2026-12-02T10:00:00Z\",\"preview\":\"node server.js --port 8080\"}}}";
    /** 同一个文件里另有一条 Hook 记录：它的摘要就是命令本身 */
    private static final String HOOK_PREVIEW = "curl -H Authorization: Bearer " + TOKEN + " https://x";
    private static final String WITH_HOOK = LEGACY.substring(0, LEGACY.length() - 1) + ",\"hook\":{\"h\":{\"fingerprint\":\"" + FP
            + "\",\"approvedAt\":\"2026-12-01T10:00:00Z\",\"preview\":\"" + HOOK_PREVIEW + "\"}}}";

    private static String repeat(String hex, int chars) {
        StringBuilder out = new StringBuilder();
        while (out.length() < chars) out.append(hex);
        return out.substring(0, chars);
    }

    private Path root(String name) throws Exception { return tmp.newFolder(name).toPath(); }
    private static Path file(Path root) { return root.resolve(".minion").resolve(ProjectTrustStore.FILE_NAME); }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static TrustedExecutable mcp(String id, String... args) {
        return TrustedExecutable.of(TrustedExecutable.TYPE_MCP, id, "user", "node", java.util.Arrays.asList(args),
                Collections.<String, String>emptyMap(), "", Collections.<Path>emptyList());
    }

    private static String cut(String preview) {
        return ProjectTrustStore.cutLegacyPreview(TrustedExecutable.TYPE_MCP, preview);
    }

    @Test public void aLegacyMcpPreviewIsCutBeforeAnyoneReadsIt() throws Exception {
        Path root = root("cut");
        write(file(root), LEGACY);
        ProjectTrustStore store = ProjectTrustStore.load(root);
        ProjectTrustStore.CheckResult gw = store.check(mcp("gw", "anything"));
        assertEquals("npx -y mcp-remote https://x/mcp --header" + CUT, gw.approvedPreview);
        assertEquals(FP, gw.recorded);
        assertEquals("2026-12-01T10:00:00Z", gw.approvedAt);
        assertFalse(gw.trusted);
        assertEquals("node server.js --port 8080", store.check(mcp("plain", "anything")).approvedPreview);
        assertFalse(store.corrupted());
    }

    @Test public void thePlaintextIsGoneFromTheFileAfterLoading() throws Exception {
        Path root = root("rewrite");
        write(file(root), LEGACY);
        assertTrue("原来的确有明文（夹具自检）", read(file(root)).contains(TOKEN));
        ProjectTrustStore.load(root);
        String after = read(file(root));
        assertFalse("trust.json 里不该再有密钥", after.contains(TOKEN));
        assertTrue("截掉之后的那一句在文件里", after.contains(CUT));
        assertTrue("指纹和批准时间原样", after.contains(FP) && after.contains("2026-12-01T10:00:00Z"));
        assertTrue("普通参数的记录原样", after.contains("node server.js --port 8080"));
        // 第二次读：没有可截的了，文件不再动
        byte[] once = Files.readAllBytes(file(root));
        ProjectTrustStore.load(root);
        assertArrayEquals(once, Files.readAllBytes(file(root)));
    }

    @Test public void recordsWithoutCredentialsLeaveTheFileAlone() throws Exception {
        Path root = root("untouched");
        String clean = "{\"mcp\":{\"a\":{\"fingerprint\":\"" + FP + "\",\"approvedAt\":\"t\",\"preview\":\"node server.js --port 8080\"},"
                + "\"b\":{\"fingerprint\":\"" + FP + "\",\"approvedAt\":\"t\"},"
                + "\"c\":{\"fingerprint\":\"" + FP + "\",\"approvedAt\":\"t\",\"preview\":null}}}";
        write(file(root), clean);
        ProjectTrustStore store = ProjectTrustStore.load(root);
        assertEquals(clean, read(file(root)));
        assertEquals("node server.js --port 8080", store.check(mcp("a", "x")).approvedPreview);
        assertNull(store.check(mcp("b", "x")).approvedPreview);
        assertNull(store.check(mcp("c", "x")).approvedPreview);
    }

    @Test public void aCorruptedStoreIsNotRewritten() throws Exception {
        Path root = root("corrupt");
        String broken = "{\"mcp\":{\"gw\":{\"fingerprint\":\"" + FP + "\",\"preview\":\"--token " + TOKEN + "\"}";   // 不是完整的 JSON
        write(file(root), broken);
        ProjectTrustStore store = ProjectTrustStore.load(root);
        assertTrue(store.corrupted());
        assertEquals(broken, read(file(root)));
    }

    /** 只有 MCP 的记录截：Hook 的摘要就是命令本身，不在凭据迁移的范围里（命令在 hooks 配置里本来就是明文） */
    @Test public void otherTypesKeepTheirPreviews() throws Exception {
        Path root = root("hook");
        write(file(root), WITH_HOOK);
        ProjectTrustStore.load(root);
        String after = read(file(root));
        assertTrue(after, after.contains(HOOK_PREVIEW));
        assertFalse(after, after.contains(LEGACY_PREVIEW));
        assertEquals("--token abc", ProjectTrustStore.cutLegacyPreview(TrustedExecutable.TYPE_HOOK, "--token abc"));
    }

    @Test public void everyWayOfWritingACredentialIsCutAndOrdinaryPreviewsAreKept() {
        String[][] carried = {
                {"node s.js --api-key=k", "node s.js"}, {"node s.js --api-key:k", "node s.js"},
                {"node s.js --token t", "node s.js"}, {"node s.js --token", "node s.js"},
                {"node s.js --auth t", "node s.js"}, {"node s.js --auth none", "node s.js"},
                {"node s.js --header Authorization: Bearer t", "node s.js --header"},
                {"node s.js -H Cookie: sid=1", "node s.js -H"},
                {"node s.js Password=pw;User Id=u", "node s.js"},
                {"node s.js host=h user=u password=pw", "node s.js host=h user=u"},
                {"node s.js https://u:p@h/x?token=t", "node s.js"},
                {"node s.js jdbc:mysql://root:pw@h/db", "node s.js"}};
        for (String[] pair : carried)
            assertEquals(pair[0] + " -> " + cut(pair[0]), pair[1] + CUT, cut(pair[0]));
        assertEquals(CUT, cut("--token abc"));   // 第一个词就带凭据：整条摘要都略去
        String[] ordinary = {"node server.js --port 8080", "npx -y @scope/server --stdio",
                "python C:\\My Scripts\\server.py --config c.json",
                "node s.js --keyring C:/keys --token-file tok.txt --header X-Tenant: acme", "node s.js Mode=read;Timeout=30",
                "node s.js user=app", "node s.js https://h/x?mode=fast", "", "node s.js --api-keys", "node s.js --monkey",
                "node s.js --auth-mode oauth", "node s.js AccessKeyId=id"};
        for (String preview : ordinary) assertEquals(preview, cut(preview));
        assertNull(cut(null));
    }
}
