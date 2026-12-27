package com.minion.core.diagnostics;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** P2-3 跨工具诊断 ring buffer（进程级、内存定容、只存元数据，默认关 diagnostic.ring.enabled=false）。
 *  这里直接测实例和进程级单例；工具入口、真实回合和生产装配在 DiagnosticRingWiringTest。 */
public class DiagnosticRingBufferTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String ON = "diagnostic.ring.enabled";
    private static final String CAPACITY = "diagnostic.ring.capacity";
    private static final String SECRET = "SECRET_PASSWORD_TOKEN_123";
    private static final Pattern HEX8 = Pattern.compile("[0-9a-f]{8}");
    private static final List<String> EVENT_KEYS = Arrays.asList("seq", "at", "tool", "ms", "ok", "errCode", "session");
    private static final List<String> SNAPSHOT_KEYS = Arrays.asList("capacity", "size", "droppedCount", "scope", "events");

    @Before public void resetBefore() { DiagnosticRingBuffer.clearForTests(); }
    @After public void resetAfter() { DiagnosticRingBuffer.clearForTests(); }

    @Test public void oldestEventsAreEvictedWhenTheRingIsFullAndCountedAsDropped() {
        DiagnosticRingBuffer ring = new DiagnosticRingBuffer(32);
        for (int i = 0; i < 50; i++) ring.record("Tool" + i, i, true, "{}", "s");
        assertEquals(32, ring.capacity());
        assertEquals(32, ring.size());
        assertEquals(18, ring.droppedCount());
        JsonObject snapshot = ring.snapshotJson();
        List<JsonObject> events = events(snapshot);
        assertEquals(32, events.size());
        long previous = 0;
        for (JsonObject event : events) {
            long seq = event.get("seq").getAsLong();
            assertTrue("seq 严格递增", seq > previous);
            previous = seq;
            assertTrue("最老的 18 条不在列表里: " + event.get("tool").getAsString(),
                    Integer.parseInt(event.get("tool").getAsString().substring(4)) >= 18);
        }
        assertEquals(50, previous);
        assertEquals("Tool18", events.get(0).get("tool").getAsString());
        assertEquals("Tool49", events.get(31).get("tool").getAsString());
        assertEquals(18, snapshot.get("droppedCount").getAsLong());

        ring.record("Tool50", 50, false, null, "s");
        assertEquals(32, ring.size());
        assertEquals(19, ring.droppedCount());
        List<JsonObject> after = events(ring.snapshotJson());
        assertEquals("Tool19", after.get(0).get("tool").getAsString());
        assertEquals("Tool50", after.get(31).get("tool").getAsString());
        assertFalse(after.get(31).get("ok").getAsBoolean());
    }

    @Test public void toolNameIsSanitizedCutToFortyCharsAndNegativeDurationBecomesZero() {
        DiagnosticRingBuffer ring = new DiagnosticRingBuffer(64);
        ring.record("Read/File<Write>|x=中文 tool", -5, true, "{}", "s");
        JsonObject event = last(ring);
        assertEquals("Read_File_Write__x____tool", event.get("tool").getAsString());
        assertEquals(0, event.get("ms").getAsLong());
        assertTrue(event.get("ms").getAsJsonPrimitive().isNumber());

        ring.record("A-Za-z0-9_.:lo/ng", 0, true, "{}", "s");
        assertEquals("A-Za-z0-9_.:lo_ng", last(ring).get("tool").getAsString());
        assertEquals(0, last(ring).get("ms").getAsLong());

        String forty = repeat('x', 40);
        ring.record(forty, 7, true, "{}", "s");
        assertEquals(forty, last(ring).get("tool").getAsString());
        ring.record(forty + "12345", 1234, true, "{}", "s");
        assertEquals(forty, last(ring).get("tool").getAsString());
        assertEquals(1234, last(ring).get("ms").getAsLong());

        ring.record(null, 1, false, "{}", "s");
        assertEquals("", last(ring).get("tool").getAsString());
        assertEquals("", last(ring).get("tool").getAsString().trim());
        assertFalse(last(ring).get("ok").getAsBoolean());
    }

    @Test public void errCodeComesOnlyFromTopLevelErrorCodeOrCodeAndOnlyWhenItIsALegalShortCode() {
        String head = "{\"errorCode\":\"ambiguousTarget\",\"pad\":\"";
        int pad = 65536 - head.length() - 2;
        String[] rejected = {
                "{\"error\":\"" + SECRET + "\"}",
                "{\"message\":\"java.lang.RuntimeException: " + SECRET + "\",\"error\":\"" + SECRET + "\"}",
                "工具执行异常: java.lang.RuntimeException: " + SECRET,
                "[{\"errorCode\":\"arrayIsNotAnObject\"}]",
                "{\"result\":{\"errorCode\":\"nestedIsNotTopLevel\"}}",
                "{\"errorCode\":\"" + repeat('e', 41) + "\"}",
                "{\"errorCode\":\"has space\"}",
                "{\"errorCode\":\"has/slash\"}",
                "{\"errorCode\":\"\"}",
                "{\"errorCode\":42}",
                "{\"errorCode\":[\"arrayValue\"]}",
                "{\"errorCode\":\"unterminated",
                null, "", "   ",
                // 去掉首尾空白后超过 65536：不解析
                head + repeat('x', pad + 1) + "\"}",
                // 嵌套很深（在 65536 以内）：解析器栈溢出也只当取不到，不往外抛
                "{\"a\":" + repeat('[', 30000) + repeat(']', 30000) + "}",
        };
        DiagnosticRingBuffer ring = new DiagnosticRingBuffer(64);
        for (String result : rejected) ring.record("T", 1, false, result, "s");
        List<JsonObject> events = events(ring.snapshotJson());
        assertEquals(rejected.length, events.size());
        for (JsonObject event : events) assertEquals("errCode 只收合法短码", "", event.get("errCode").getAsString());
        String text = ring.snapshotJson().toString();
        assertFalse(text, text.contains(SECRET));
        assertFalse(text, text.contains("unterminated"));

        DiagnosticRingBuffer legal = new DiagnosticRingBuffer(64);
        // 去掉首尾空白后正好 65536：在限度内，照常解析
        legal.record("T", 1, false, head + repeat('x', pad) + "\"}", "s");
        legal.record("T", 1, false, "{\"errorCode\":\"ambiguousTarget\",\"message\":\"" + SECRET + "\"}", "s");
        legal.record("T", 1, false, "  {\"code\":\"not_found\"}\n", "s");
        legal.record("T", 1, false, "{\"errorCode\":\"target-Stale:1\",\"code\":\"errorCodeWins\"}", "s");
        legal.record("T", 1, false, "{\"errorCode\":\"has.dot\"}", "s");
        legal.record("T", 1, false, "{\"code\":42}", "s");
        List<String> codes = new ArrayList<String>();
        for (JsonObject event : events(legal.snapshotJson())) codes.add(event.get("errCode").getAsString());
        assertEquals(Arrays.asList("ambiguousTarget", "ambiguousTarget", "not_found", "target-Stale:1", "", ""), codes);
        String legalText = legal.snapshotJson().toString();
        assertFalse(legalText, legalText.contains(SECRET));
        assertFalse(legalText, legalText.contains("errorCodeWins"));
    }

    @Test public void sessionIsKeptAsEightHexCharsOfSha256OrADashWhenEmpty() throws Exception {
        DiagnosticRingBuffer ring = new DiagnosticRingBuffer(64);
        String raw = "会话原文-7f3e91c0-不要出现在导出里";
        ring.record("T", 1, true, "{}", raw);
        ring.record("T", 1, true, "{}", raw);
        ring.record("T", 1, true, "{}", "another-session");
        ring.record("T", 1, true, "{}", null);
        ring.record("T", 1, true, "{}", "");
        List<String> sessions = new ArrayList<String>();
        for (JsonObject event : events(ring.snapshotJson())) sessions.add(event.get("session").getAsString());
        String expected = sha256Hex(raw).substring(0, 8);
        assertTrue(expected, HEX8.matcher(expected).matches());
        assertEquals(expected, sessions.get(0));
        assertEquals("同一个会话号哈希稳定", expected, sessions.get(1));
        assertTrue(sessions.get(2), HEX8.matcher(sessions.get(2)).matches());
        assertNotEquals(expected, sessions.get(2));
        assertEquals("-", sessions.get(3));
        assertEquals("-", sessions.get(4));
        String text = ring.snapshotJson().toString();
        assertFalse(text, text.contains(raw));
        assertFalse(text, text.contains("不要出现在导出里"));
        assertFalse(text, text.contains("7f3e91c0"));
        assertFalse(text, text.contains("another-session"));
    }

    @Test public void eventsCarryExactlySevenMetadataFieldsAndNeverBodiesPathsUrlsOrMessages() throws Exception {
        String path = "C:\\Users\\zhang\\secret-project\\季度报表.xlsx";
        String url = "https://oa.intranet.example.local/login?ticket=ST-123456";
        String message = "导出失败：文件被占用，请联系管理员";
        DiagnosticRingBuffer ring = new DiagnosticRingBuffer(64);
        ring.record("FileBatch", 9, false, "{\"error\":\"" + path + " " + url + " " + message + "\"}", "s");
        ring.record("Read", 0, true, "{\"content\":\"" + path + "\"}", "s");
        List<JsonObject> events = events(ring.snapshotJson());
        assertEquals(2, events.size());
        for (JsonObject event : events) assertEquals(EVENT_KEYS, keys(event));
        String text = ring.snapshotJson().toString();
        for (String leak : new String[]{path, "secret-project", "季度报表", "zhang", url, "oa.intranet.example.local",
                "ST-123456", message, "文件被占用", "content", "error"})
            assertFalse("缓冲里不得出现 " + leak, text.contains(leak));

        // 入口就没有「工具参数」这一项：record 只收 工具名 / 耗时 / 成败 / 结果 JSON / 会话号
        Method record = DiagnosticRingBuffer.class.getMethod("record",
                String.class, long.class, boolean.class, String.class, String.class);
        assertEquals(5, record.getParameterTypes().length);
    }

    @Test public void snapshotHasFiveKeysOrderedEventsAndHandsOutCopies() {
        DiagnosticRingBuffer ring = new DiagnosticRingBuffer(40);
        JsonObject empty = ring.snapshotJson();
        assertEquals(SNAPSHOT_KEYS, keys(empty));
        assertEquals(40, empty.get("capacity").getAsInt());
        assertEquals(0, empty.get("size").getAsInt());
        assertEquals(0, empty.get("droppedCount").getAsLong());
        assertEquals("process_recent_tools", empty.get("scope").getAsString());
        assertEquals(0, empty.getAsJsonArray("events").size());

        ring.record("A", 1, true, "{}", "s");
        ring.record("B", 2, false, null, "s");
        JsonObject snapshot = ring.snapshotJson();
        assertEquals(SNAPSHOT_KEYS, keys(snapshot));
        assertEquals(40, snapshot.get("capacity").getAsInt());
        assertEquals(2, snapshot.get("size").getAsInt());
        assertEquals(0, snapshot.get("droppedCount").getAsLong());
        List<JsonObject> events = events(snapshot);
        assertEquals("A", events.get(0).get("tool").getAsString());
        assertEquals("B", events.get(1).get("tool").getAsString());
        assertEquals(1, events.get(0).get("seq").getAsLong());
        assertEquals(2, events.get(1).get("seq").getAsLong());

        // 给出去的是副本：改它不影响缓冲里的内容
        snapshot.getAsJsonArray("events").remove(0);
        events.get(1).addProperty("extra", 1);
        snapshot.addProperty("extra", 1);
        JsonObject again = ring.snapshotJson();
        assertEquals(SNAPSHOT_KEYS, keys(again));
        assertEquals(2, again.get("size").getAsInt());
        assertEquals(2, events(again).size());
        assertEquals("A", events(again).get(0).get("tool").getAsString());
        assertFalse(events(again).get(1).has("extra"));
    }

    @Test public void capacityIsClampedTo32And1024ForInstancesAndForTheGlobalBuffer() {
        assertEquals(32, new DiagnosticRingBuffer(5).capacity());
        assertEquals(32, new DiagnosticRingBuffer(0).capacity());
        assertEquals(32, new DiagnosticRingBuffer(-1).capacity());
        assertEquals(32, new DiagnosticRingBuffer(32).capacity());
        assertEquals(256, new DiagnosticRingBuffer(256).capacity());
        assertEquals(1024, new DiagnosticRingBuffer(1024).capacity());
        assertEquals(1024, new DiagnosticRingBuffer(5000).capacity());

        assertSame(DiagnosticRingBuffer.global(), DiagnosticRingBuffer.global());
        assertEquals(256, DiagnosticRingBuffer.global().capacity());
        DiagnosticRingBuffer.configure(5);
        assertEquals(32, DiagnosticRingBuffer.global().capacity());
        DiagnosticRingBuffer.configure(5000);
        assertEquals(1024, DiagnosticRingBuffer.global().capacity());
        DiagnosticRingBuffer.configure(300);
        assertEquals(300, DiagnosticRingBuffer.global().capacity());

        for (int i = 0; i < 40; i++) DiagnosticRingBuffer.global().record("G" + i, i, true, "{}", "s");
        assertEquals(40, DiagnosticRingBuffer.global().size());
        assertEquals(0, DiagnosticRingBuffer.global().droppedCount());
        // 调小只留最新的那些条，被挤掉的计入丢弃数；调大不丢
        DiagnosticRingBuffer.configure(32);
        assertEquals(32, DiagnosticRingBuffer.global().capacity());
        assertEquals(32, DiagnosticRingBuffer.global().size());
        assertEquals(8, DiagnosticRingBuffer.global().droppedCount());
        List<JsonObject> kept = events(DiagnosticRingBuffer.global().snapshotJson());
        assertEquals("G8", kept.get(0).get("tool").getAsString());
        assertEquals("G39", kept.get(31).get("tool").getAsString());
        assertEquals(40, kept.get(31).get("seq").getAsLong());
        DiagnosticRingBuffer.configure(64);
        assertEquals(64, DiagnosticRingBuffer.global().capacity());
        assertEquals(32, DiagnosticRingBuffer.global().size());
        assertEquals(8, DiagnosticRingBuffer.global().droppedCount());
        DiagnosticRingBuffer.global().record("G40", 1, true, "{}", "s");
        assertEquals(33, DiagnosticRingBuffer.global().size());
        assertEquals(8, DiagnosticRingBuffer.global().droppedCount());

        DiagnosticRingBuffer local = new DiagnosticRingBuffer(64);
        for (int i = 0; i < 10; i++) local.record("L" + i, i, true, "{}", "s");
        local.capacity(32);
        assertEquals(32, local.capacity());
        assertEquals(10, local.size());
        assertEquals(0, local.droppedCount());
        local.capacity(5000);
        assertEquals(1024, local.capacity());
        assertEquals(10, local.size());
        local.capacity(5);
        assertEquals(32, local.capacity());
        assertEquals(10, local.size());
    }

    @Test public void clearForTestsEmptiesTheGlobalBufferRestartsSequenceAndLeavesOtherInstancesAlone() {
        DiagnosticRingBuffer.configure(64);
        for (int i = 0; i < 70; i++) DiagnosticRingBuffer.global().record("C" + i, i, true, "{}", "s");
        assertEquals(64, DiagnosticRingBuffer.global().size());
        assertEquals(6, DiagnosticRingBuffer.global().droppedCount());
        DiagnosticRingBuffer keep = new DiagnosticRingBuffer(48);
        keep.record("K", 1, true, "{}", "s");

        DiagnosticRingBuffer.clearForTests();
        assertEquals(256, DiagnosticRingBuffer.global().capacity());
        assertEquals(0, DiagnosticRingBuffer.global().size());
        assertEquals(0, DiagnosticRingBuffer.global().droppedCount());
        assertEquals(0, events(DiagnosticRingBuffer.global().snapshotJson()).size());

        DiagnosticRingBuffer.global().record("A", 1, true, "{}", "s");
        JsonObject event = events(DiagnosticRingBuffer.global().snapshotJson()).get(0);
        assertEquals(1, event.get("seq").getAsLong());

        assertEquals(48, keep.capacity());
        assertEquals(1, keep.size());
        assertEquals("K", events(keep.snapshotJson()).get(0).get("tool").getAsString());
    }

    @Test public void configReadsBothKeysWithTheDocumentedDefaultsAndClampsTheCapacity() throws Exception {
        Config fresh = Config.load(tmp.newFolder("cfg-fresh").toPath());
        assertFalse(fresh.diagnosticRingEnabled());
        assertEquals(256, fresh.diagnosticRingCapacity());
        Config on = Config.load(tmp.newFolder("cfg-set").toPath());
        on.set(ON, "true");
        assertTrue(on.diagnosticRingEnabled());
        on.set(ON, "TRUE");
        assertTrue(on.diagnosticRingEnabled());
        on.set(ON, "false");
        assertFalse(on.diagnosticRingEnabled());
        String[][] cases = {{"abc", "256"}, {"", "256"}, {"5", "32"}, {"-7", "32"}, {"0", "32"}, {"32", "32"},
                {"48", "48"}, {"1024", "1024"}, {"1025", "1024"}, {"5000", "1024"}, {" 96 ", "96"}, {"3.5", "256"}};
        for (String[] c : cases) {
            on.set(CAPACITY, c[0]);
            assertEquals("diagnostic.ring.capacity=" + c[0], Integer.parseInt(c[1]), on.diagnosticRingCapacity());
        }
    }

    @Test public void bothKeysAreRegisteredInFeatureFlagsAndDefaultsAgreeWithTemplateAndPreset() throws Exception {
        Properties tpl = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/config.properties")) { assertNotNull(in); tpl.load(in); }
        Properties preset = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/replica-offline.properties")) { assertNotNull(in); preset.load(in); }
        Config fresh = Config.load(tmp.newFolder("cfg-flags").toPath());
        String[][] expected = {{ON, "false"}, {CAPACITY, "256"}};
        for (String[] e : expected) {
            String key = e[0], d = e[1];
            assertTrue("FeatureFlags 目录里要有 " + key, FeatureFlags.known(key));
            assertTrue("有读取点 " + key, FeatureFlags.wired(key));
            assertEquals("FeatureFlags 默认值 " + key, d, flag(key).legacyDefault);
            assertEquals("模板 " + key, d, tpl.getProperty(key));
            assertEquals("离线预设 " + key, d, preset.getProperty(key));
            assertEquals("Config 回退值 " + key, d, fresh.get(key, null));
        }
        assertFalse(fresh.diagnosticRingEnabled());
        assertEquals(256, fresh.diagnosticRingCapacity());
    }

    // ==================== 辅助 ====================

    private static FeatureFlags.Flag flag(String key) {
        for (FeatureFlags.Flag f : FeatureFlags.catalog()) if (f.key.equals(key)) return f;
        throw new AssertionError("FeatureFlags 目录里没有 " + key);
    }

    private static List<JsonObject> events(JsonObject snapshot) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonElement e : snapshot.getAsJsonArray("events")) out.add(e.getAsJsonObject());
        return out;
    }

    private static JsonObject last(DiagnosticRingBuffer ring) {
        List<JsonObject> events = events(ring.snapshotJson());
        return events.get(events.size() - 1);
    }

    private static List<String> keys(JsonObject o) {
        List<String> out = new ArrayList<String>();
        for (Map.Entry<String, JsonElement> e : o.entrySet()) out.add(e.getKey());
        return out;
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }

    private static String sha256Hex(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }
}
