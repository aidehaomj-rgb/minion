package com.minion.core.plugins;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16 第 5 条：插件的数据根本身——和只读的版本缓存分开、按插件名隔离、路径防护、容量、用过的版本与回退提醒、清除。
 * 这里只测数据根（纯文件逻辑，容量用可注入的小限值）；装载、脚本工具 / Hook / MCP 怎么拿到它见 {@link PluginDataWiringTest}。
 */
public class PluginDataStoreTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path root() throws IOException {
        return tmp.newFolder("data").toPath();
    }

    private static PluginDataStore small(Path root, long warn, long max, int entries) {
        return new PluginDataStore(root, warn, max, entries);
    }

    private static void write(Path file, byte[] content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content);
    }

    /** 写一个 UTF-8 文本文件，返回它 */
    private static Path write(Path file, String content) throws IOException {
        write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static Path markerFile(Path dir) {
        return dir.resolve(PluginDataStore.MARKER);
    }

    /** 不合格的那一句；现在能用（null）就在这里以断言失败报出来——不让后面的 contains 抛空指针把断言失败变成异常 */
    private static String problemOf(PluginDataStore store, String plugin) {
        String problem = store.problem(plugin);
        assertNotNull("插件 " + plugin + " 的数据目录现在应当不可用，实际是可用的", problem);
        return problem;
    }

    private static JsonObject json(Path file) throws IOException {
        return JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static byte[] filler(int size) {
        return new byte[size];
    }

    @Test public void theDataRootIsASiblingOfTheVersionCache() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        PluginDataStore store = PluginDataStore.create(jar);
        assertEquals(jar.resolve(".minion").resolve("plugins").resolve("data").toAbsolutePath().normalize(), store.root());
        assertEquals(jar.resolve(".minion").resolve("plugins").resolve("data").resolve("demo").toAbsolutePath().normalize(),
                store.dir("demo"));
        assertEquals(PluginDataStore.ENV, "MINION_PLUGIN_DATA");
    }

    @Test public void checkingCreatesNothing() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        assertNull(store.problem("demo"));
        assertTrue(store.notes("demo", "1.0.0").isEmpty());
        assertEquals(new PluginDataStore.Usage(0, 0, false).text(), store.usage("demo").text());
        assertNull(store.marker("demo"));
        assertEquals("核对不建任何东西", 0, root.toFile().list().length);
        assertTrue(store.names().isEmpty());
    }

    /**
     * 建一个指到别处的目录链接：能建符号链接就建符号链接；Windows 上没那个权限时建 junction（不要特权，效果一样：写进去的落到别处）。
     * 两种都建不了返回 false（调用方跳过）
     */
    private static boolean redirect(Path link, Path target) throws Exception {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException noPrivilege) {
            if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return false;
        }
        Process maker = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).start();
        try (java.io.InputStream in = maker.getInputStream()) {
            while (in.read() >= 0) { }
        }
        return maker.waitFor() == 0 && Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    @Test public void provisionCreatesTheDirectoryAndWritesTheMarker() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        Path dir = store.provision("demo", "1.0.0");
        assertEquals(root.resolve("demo").toAbsolutePath().normalize(), dir);
        assertTrue(Files.isDirectory(dir));
        JsonObject marker = json(markerFile(dir));
        assertEquals("demo", marker.get("plugin").getAsString());
        assertEquals(PluginDataStore.FORMAT, marker.get("format").getAsInt());
        assertTrue(marker.get("created").getAsString().startsWith("20"));
        assertEquals("[\"1.0.0\"]", marker.get("versions").toString());
        assertEquals(marker, store.marker("demo"));
        assertNull("别的插件还是没有", store.marker("other"));
    }

    @Test public void provisioningAgainDoesNotRewriteAnUnchangedMarkerAndRecordsNewVersionsFirst() throws Exception {
        PluginDataStore store = new PluginDataStore(root());
        store.provision("demo", "1.0.0");
        byte[] before = Files.readAllBytes(markerFile(store.dir("demo")));
        store.provision("demo", "1.0.0");
        assertArrayEquals("同一个版本再装载一次：标记不动", before, Files.readAllBytes(markerFile(store.dir("demo"))));
        store.provision("demo", "1.1.0");
        assertEquals("[\"1.1.0\",\"1.0.0\"]", json(markerFile(store.dir("demo"))).get("versions").toString());
        store.provision("demo", "1.0.0");
        assertEquals("回到旧版本不重排、也不重复记", "[\"1.1.0\",\"1.0.0\"]",
                json(markerFile(store.dir("demo"))).get("versions").toString());
        store.provision("demo", null);
        store.provision("demo", "");
        assertEquals("版本不知道就不记", "[\"1.1.0\",\"1.0.0\"]",
                json(markerFile(store.dir("demo"))).get("versions").toString());
    }

    @Test public void theVersionHistoryIsCapped() throws Exception {
        PluginDataStore store = new PluginDataStore(root());
        for (int i = 0; i < PluginDataStore.MAX_VERSIONS + 5; i++) store.provision("demo", "1.0." + i);
        JsonArray versions = json(markerFile(store.dir("demo"))).getAsJsonArray("versions");
        assertEquals(PluginDataStore.MAX_VERSIONS, versions.size());
        assertEquals("1.0." + (PluginDataStore.MAX_VERSIONS + 4), versions.get(0).getAsString());
        assertEquals("5", versions.get(versions.size() - 1).getAsString().substring(4));
    }

    @Test public void aMarkerOfAnotherPluginOrANewerFormatOrCorruptContentIsRefused() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        Path dir = root.resolve("demo");
        write(markerFile(dir), "{\"plugin\":\"other\",\"format\":1,\"versions\":[]}");
        assertTrue(problemOf(store, "demo").contains("标记属于插件「other」，不是 demo"));
        try {
            store.provision("demo", "1.0.0");
            fail("标记属于别的插件：不发放");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("标记属于插件「other」"));
        }
        write(markerFile(dir), "{\"plugin\":\"demo\",\"format\":99,\"versions\":[]}");
        assertTrue(problemOf(store, "demo").contains("比这个 minion 认识的（" + PluginDataStore.FORMAT + "）新"));
        write(markerFile(dir), "{\"plugin\":\"demo\",\"format\":1,\"versions\":[]}");
        assertNull(store.problem("demo"));
        write(markerFile(dir), "not json at all");
        assertTrue(problemOf(store, "demo").contains("不是合法的 JSON"));
        write(markerFile(dir), "[]");
        assertTrue(problemOf(store, "demo").contains("不是 JSON 对象"));
        write(markerFile(dir), "{\"plugin\":\"demo\",\"format\":1,\"versions\":\"1.0.0\"}");
        assertNull("versions 不是数组按没有处理，不算不可用", store.problem("demo"));
        write(markerFile(dir), filler(65 * 1024));
        assertTrue(problemOf(store, "demo").contains("超过 64 KB"));
    }

    @Test public void unsafePluginNamesAreRejectedBeforeAnythingIsTouched() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        String[] bad = {null, "", ".", "..", "-demo", ".demo", "de/mo", "de\\mo", "de mo", "DEMO:", "中文",
                "a" + new String(new char[128]).replace('\0', 'b')};
        for (String name : bad) {
            String problem = store.problem(name);
            assertNotNull("「" + name + "」不该当数据目录的名字", problem);
            assertTrue(problem, problem.contains("不能当数据目录的名字"));
            try {
                store.dir(name);
                fail("「" + name + "」不该过");
            } catch (IOException refused) {
                assertTrue(refused.getMessage(), refused.getMessage().contains("不能当数据目录的名字"));
            }
        }
        assertNull(store.problem("a"));
        assertNull(store.problem("Demo_1-x.y"));
        assertEquals("名字不合规的不留任何东西", 0, root.toFile().list().length);
    }

    @Test public void anExistingDirectoryIsAdoptedButAFileInTheWayIsNot() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        write(root.resolve("demo/keep.txt"), "kept");
        assertNull("先有目录、后声明：收编", store.problem("demo"));
        Path dir = store.provision("demo", "1.0.0");
        assertEquals("kept", new String(Files.readAllBytes(dir.resolve("keep.txt")), StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(markerFile(dir)));

        write(root.resolve("blocked"), "not a directory");
        assertTrue(problemOf(store, "blocked").contains("不是一个目录"));
        try {
            store.provision("blocked", "1.0.0");
            fail("挡路的是文件：不发放");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("不是一个目录"));
        }
        assertEquals("挡路的文件没被动", "not a directory",
                new String(Files.readAllBytes(root.resolve("blocked")), StandardCharsets.UTF_8));
    }

    @Test public void aDataDirectoryThatRedirectsElsewhereIsRefused() throws Exception {
        Path root = root();
        Path real = tmp.newFolder("elsewhere").toPath();
        PluginDataStore store = new PluginDataStore(root);
        Path link = root.resolve("demo");
        Assume.assumeTrue("这台机器上既建不了符号链接也建不了 junction", redirect(link, real));
        assertTrue(problemOf(store, "demo").contains("插件 demo 的数据目录是符号链接或重解析点"));
        try {
            store.provision("demo", "1.0.0");
            fail("指到别处的目录：不往里写");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("不往里写"));
        }
        assertEquals("链接背后的目录里什么都没写", 0, real.toFile().list().length);
        assertEquals("指到别处的条目不列进清单", java.util.Collections.emptyList(), store.names());

        // 数据根自己指到别处也一样
        Path plugins = Files.createDirectories(tmp.newFolder("plugins").toPath());
        Path rootLink = plugins.resolve("data");
        Assume.assumeTrue(redirect(rootLink, real));
        PluginDataStore viaRoot = new PluginDataStore(rootLink);
        assertTrue(problemOf(viaRoot, "demo").contains("数据根是符号链接或重解析点"));
    }

    @Test public void aLinkHiddenInsideADataDirectoryIsNeitherCountedNorFollowedWhenPurging() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        Path dir = store.provision("demo", "1.0.0");
        Path outside = tmp.newFolder("outside").toPath();
        write(outside.resolve("precious.txt"), "must survive");
        Assume.assumeTrue("这台机器上既建不了符号链接也建不了 junction",
                redirect(dir.resolve("looks-like-a-folder"), outside));
        assertEquals("目录里的链接不算这个目录的地方（只有标记一个文件）", 1, store.usage("demo").files);
        assertTrue(store.purge("demo"));
        assertFalse(Files.exists(dir));
        assertTrue("清除没有顺着链接删到别处", Files.exists(outside.resolve("precious.txt")));
        assertEquals("must survive", new String(Files.readAllBytes(outside.resolve("precious.txt")), StandardCharsets.UTF_8));
    }

    @Test public void theMarkerItselfMayNotBeASymbolicLink() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        Path dir = Files.createDirectories(root.resolve("demo"));
        Path elsewhere = tmp.newFolder("elsewhere").toPath();
        Path target = write(elsewhere.resolve("marker.json"), "{\"plugin\":\"demo\",\"format\":1,\"versions\":[\"9.9.9\"]}");
        try {
            Files.createSymbolicLink(markerFile(dir), target);
        } catch (IOException | UnsupportedOperationException noPrivilege) {
            Assume.assumeNoException("这台机器上建不了符号链接", noPrivilege);
        }
        assertTrue(problemOf(store, "demo").contains("标记是符号链接"));
    }

    @Test public void overTheWarnLineIsANoteAndOverTheLimitIsAProblem() throws Exception {
        Path root = root();
        PluginDataStore store = small(root, 1024, 2048, 1000);
        Path dir = store.provision("demo", "1.0.0");
        long markerBytes = Files.size(markerFile(dir));
        write(dir.resolve("state.bin"), filler((int) (1024 - markerBytes + 400)));   // 合计 = 1024 + 400：过警戒线、没过上限
        assertNull(store.problem("demo"));
        List<String> notes = store.notes("demo", "1.0.0");
        assertEquals(1, notes.size());
        assertTrue(notes.get(0), notes.get(0).contains("超过警戒线 1.0 KiB"));
        assertTrue(notes.get(0), notes.get(0).contains("/plugin data purge"));
        write(dir.resolve("state.bin"), filler((int) (2048 - markerBytes + 100)));   // 合计 = 2048 + 100：过上限
        assertTrue(problemOf(store, "demo").contains("超过上限 2.0 KiB"));
        assertTrue(problemOf(store, "demo").contains("清理之后才恢复"));
        assertTrue("过上限时不再另提醒警戒线", store.notes("demo", "1.0.0").isEmpty());
        try {
            store.provision("demo", "1.0.0");
            fail("过上限：不发放");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("数据目录不可用："));
            assertTrue(refused.getMessage(), refused.getMessage().contains("超过上限"));
        }
        Files.delete(dir.resolve("state.bin"));
        assertNull("清掉之后恢复", store.problem("demo"));
    }

    @Test public void tooManyFilesCountAsOverTheLimit() throws Exception {
        Path root = root();
        PluginDataStore store = small(root, 1L << 30, 1L << 30, 3);
        Path dir = store.provision("demo", "1.0.0");           // 标记 1 个
        write(dir.resolve("a"), filler(1));
        write(dir.resolve("nested/b"), filler(1));
        assertNull("正好到数：不算超", store.problem("demo"));
        assertEquals(3, store.usage("demo").files);
        assertFalse(store.usage("demo").truncated);
        write(dir.resolve("c"), filler(1));
        assertTrue(problemOf(store, "demo").contains("文件超过 3 个，统计不完"));
        assertTrue(problemOf(store, "demo").contains("不再发放"));
        assertTrue(store.usage("demo").truncated);
        assertTrue(store.usage("demo").text().contains("没有统计完"));
    }

    @Test public void aRollbackIsNotedOnlyWhenTheInstalledVersionIsOlderThanTheHighestRecorded() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        store.provision("demo", "1.0.0");
        store.provision("demo", "1.2.0");
        assertTrue(store.notes("demo", "1.2.0").isEmpty());
        assertTrue(store.notes("demo", "1.3.0").isEmpty());
        assertTrue(store.notes("demo", null).isEmpty());
        List<String> notes = store.notes("demo", "1.0.0");
        assertEquals(1, notes.size());
        assertTrue(notes.get(0), notes.get(0).contains("回退：数据目录曾被插件 1.2.0 用过，现在装的是 1.0.0"));
        assertTrue(notes.get(0), notes.get(0).contains("新版写的数据旧版不一定读得懂"));
    }

    @Test public void usageCountsTheMarkerAndEveryOtherFile() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        Path dir = store.provision("demo", "1.0.0");
        write(dir.resolve("state/one.bin"), filler(10));
        write(dir.resolve("two.bin"), filler(5));
        PluginDataStore.Usage usage = store.usage("demo");
        assertEquals(3, usage.files);
        assertEquals(Files.size(markerFile(dir)) + 15, usage.bytes);
        assertFalse(usage.truncated);
        assertEquals(PluginDataStore.describe(Files.size(markerFile(dir)) + 15) + "（3 个文件）", usage.text());
    }

    @Test public void purgeRemovesOnlyThatPluginsDirectory() throws Exception {
        Path root = root();
        PluginDataStore store = new PluginDataStore(root);
        Path demo = store.provision("demo", "1.0.0");
        Path other = store.provision("other", "2.0.0");
        write(demo.resolve("deep/state.bin"), filler(10));
        write(root.resolve("leftover/old.bin"), filler(1));     // 卸载了的插件留下的
        assertEquals(java.util.Arrays.asList("demo", "leftover", "other"), store.names());
        assertTrue(store.purge("demo"));
        assertFalse(Files.exists(demo));
        assertTrue(Files.isDirectory(other));
        assertTrue(Files.isDirectory(root.resolve("leftover")));
        assertFalse("已经没有了", store.purge("demo"));
        assertEquals(java.util.Arrays.asList("leftover", "other"), store.names());
        Path again = store.provision("demo", "1.0.1");
        assertFalse("清掉之后是全新的：旧版本记录没了", Files.exists(again.resolve("deep")));
        assertEquals("[\"1.0.1\"]", json(markerFile(again)).get("versions").toString());
    }

    @Test public void describeUsesPlainUnits() {
        assertEquals("0 B", PluginDataStore.describe(0));
        assertEquals("512 B", PluginDataStore.describe(512));
        assertEquals("1.5 KiB", PluginDataStore.describe(1536));
        assertEquals("3.0 MiB", PluginDataStore.describe(3L * 1024 * 1024));
    }
}
