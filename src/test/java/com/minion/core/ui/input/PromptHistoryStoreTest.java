package com.minion.core.ui.input;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** 2.4.44 M1 历史输入（空输入时上、下键翻已发送的正文）的落盘：纯 Java，不起 JavaFX，全部在临时目录里。
 *  文件只存用户自己发过的文本（UTF-8 的 JSON），先写同目录临时文件再原子替换；上限 200 条、单条 32KiB、相邻去重。 */
public class PromptHistoryStoreTest {
    private static final String EMPTY_FILE = "{\"version\":1,\"entries\":[]}";

    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path dir;
    private Path file;

    @Before public void paths() throws Exception {
        dir = temp.newFolder("history").toPath();
        file = dir.resolve("prompt-history.json");
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        java.util.Arrays.fill(chars, c);
        return new String(chars);
    }

    private static List<String> listing(Path directory) throws IOException {
        List<String> names = new ArrayList<String>();
        for (Path p : Files.newDirectoryStream(directory)) names.add(p.getFileName().toString());
        Collections.sort(names);
        return names;
    }

    // ===== 落盘与读回 =====

    @Test public void entriesRoundTripThroughDiskOldestFirst() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        assertTrue(store.add("第一条 中文"));
        assertTrue(store.add("emoji 😀 表情"));
        assertTrue(store.add("<tag> & \"quote\" '单引号'"));
        assertEquals(Arrays.asList("第一条 中文", "emoji 😀 表情", "<tag> & \"quote\" '单引号'"), store.entries());
        assertEquals("另开一个实例读回，顺序不变（旧 → 新）", store.entries(), PromptHistoryStore.open(file).entries());
    }

    @Test public void theFileHoldsOnlyTheSentTextAsUtf8Json() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        store.add("<b>原文</b> & 部分");
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        assertEquals("只有版本号和正文，文字原样可读（不转成 \\u003c 这类转义）",
                "{\"version\":1,\"entries\":[\"<b>原文</b> & 部分\"]}", text);
    }

    @Test public void quotesBackslashesAndLineBreaksSurviveTheRoundTrip() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        String tricky = "她说：\"好\"\\路径\r\n第二行\t末尾";
        store.add(tricky);
        assertEquals(Collections.singletonList(tricky), PromptHistoryStore.open(file).entries());
    }

    @Test public void fieldsWrittenByANewerVersionAreIgnoredNotTreatedAsCorrupt() throws Exception {
        String newer = "{\"version\":2,\"entries\":[\"新版本记的\"],\"savedAt\":\"2026-12-28\",\"extra\":{\"x\":[1,2]}}";
        Files.write(file, newer.getBytes(StandardCharsets.UTF_8));
        PromptHistoryStore store = PromptHistoryStore.open(file);
        assertEquals(Collections.singletonList("新版本记的"), store.entries());
        assertEquals("读得懂就不动文件", newer, new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        store.add("旧版本追加");
        assertEquals(Arrays.asList("新版本记的", "旧版本追加"), PromptHistoryStore.open(file).entries());
    }

    @Test public void nothingIsWrittenUntilSomethingIsRecorded() throws Exception {
        Path fresh = dir.resolve("fresh").resolve("prompt-history.json");
        PromptHistoryStore store = PromptHistoryStore.open(fresh);
        assertTrue(store.enabled());
        assertTrue(store.entries().isEmpty());
        assertFalse("只打开不落盘，目录也不建", Files.exists(fresh.getParent()));
        store.add("第一条");
        assertTrue(Files.isRegularFile(fresh));
    }

    // ===== 原子替换 =====

    @Test public void atomicReplaceLeavesNoTemporaryFileBehind() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        for (int i = 0; i < 5; i++) store.add("第" + i + "条");
        assertEquals("同目录下只留目标文件，临时文件都收走", Collections.singletonList("prompt-history.json"), listing(dir));
    }

    @Test public void aFailedWriteKeepsThePreviousFileIntactAndDoesNotThrow() throws Exception {
        assumeTrue("只读文件挡不住 root 写入，这条只在 Windows 上验", System.getProperty("os.name", "").toLowerCase().startsWith("windows"));
        PromptHistoryStore store = PromptHistoryStore.open(file);
        store.add("旧的一条");
        byte[] before = Files.readAllBytes(file);
        assertTrue(file.toFile().setReadOnly());
        try {
            store.add("新的一条");                                  // 写不进去：不抛，旧文件原样留着
            assertArrayEquals(before, Files.readAllBytes(file));
            assertEquals(Collections.singletonList("prompt-history.json"), listing(dir));
            assertEquals(Collections.singletonList("旧的一条"), PromptHistoryStore.open(file).entries());
        } finally {
            file.toFile().setWritable(true);
        }
    }

    // ===== 上限与去重 =====

    @Test public void entryCountIsCappedAtTwoHundredKeepingTheNewest() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        for (int i = 0; i < 250; i++) assertTrue(store.add("第" + i + "条"));
        List<String> entries = store.entries();
        assertEquals(PromptHistoryStore.MAX_ENTRIES, entries.size());
        assertEquals(200, PromptHistoryStore.MAX_ENTRIES);
        assertEquals("最旧的被裁掉", "第50条", entries.get(0));
        assertEquals("最新的排在最后", "第249条", entries.get(entries.size() - 1));
        assertEquals(entries, PromptHistoryStore.open(file).entries());
    }

    @Test public void anEntryOverThirtyTwoKibIsNotRecordedButOneExactlyAtTheLimitIs() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        String atLimit = repeat('中', 10922) + "ab";                // 10922 × 3 + 2 = 32768 字节
        assertEquals(32 * 1024, atLimit.getBytes(StandardCharsets.UTF_8).length);
        assertTrue(store.add(atLimit));
        String over = atLimit + "c";
        assertFalse("超限的整条不记，不截半截", store.add(over));
        assertEquals(Collections.singletonList(atLimit), store.entries());
        assertEquals(Collections.singletonList(atLimit), PromptHistoryStore.open(file).entries());
    }

    @Test public void adjacentDuplicatesAreCollapsedButRepeatsLaterOnAreKept() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        store.add("甲");
        assertFalse("与上一条相同：不重复记", store.add("甲"));
        store.add("乙");
        store.add("乙");
        store.add("甲");                                             // 隔了一条之后再发：算新的一条
        assertEquals(Arrays.asList("甲", "乙", "甲"), store.entries());
        assertEquals(store.entries(), PromptHistoryStore.open(file).entries());
    }

    @Test public void blankEntriesAreIgnored() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        assertFalse(store.add(null));
        assertFalse(store.add(""));
        assertFalse(store.add("   "));
        assertFalse(store.add("\n\t"));
        assertTrue(store.entries().isEmpty());
        assertFalse("没有可记的就不建文件", Files.exists(file));
    }

    // ===== 开关关着 =====

    @Test public void aDisabledStoreNeitherReadsNorWrites() throws Exception {
        PromptHistoryStore on = PromptHistoryStore.open(file);
        on.add("开着时记的");
        byte[] before = Files.readAllBytes(file);
        PromptHistoryStore off = PromptHistoryStore.open(null);       // input.promptHistory.enabled=false
        assertFalse(off.enabled());
        assertFalse(off.add("关着时发的"));
        assertTrue("关着时不读磁盘", off.entries().isEmpty());
        assertArrayEquals("关着时不写磁盘", before, Files.readAllBytes(file));
    }

    // ===== 损坏文件 =====

    @Test public void aCorruptFileLoadsAsAnEmptyHistoryAndIsRebuilt() throws Exception {
        String[] broken = {
                "not json at all",
                "{\"entries\":[\"a\",",
                "{\"version\":1,\"entries\":[\"a\"]} 多出来的尾巴",
                "{\"version\":1}",                                       // 缺 entries
                "[]",                                                    // 形状不对
                "{\"entries\":\"a\"}",
                "{\"entries\":[1,2]}",
                "{\"entries\":[\"a\",null]}",
                "{\"entries\":[[\"a\"]]}",
                "{\"entries\":[\"a\"],\"entries\":[\"b\"]}",             // 同名字段重复
                "{", "",
                "{\"entries\":[\"a\"]"};                                 // 没收尾
        for (String text : broken) {
            Files.write(file, text.getBytes(StandardCharsets.UTF_8));
            PromptHistoryStore store = PromptHistoryStore.open(file);
            assertTrue("读不了照样可用: " + text, store.enabled());
            assertEquals("当作空历史: " + text, Collections.<String>emptyList(), store.entries());
            assertEquals("重建: " + text, EMPTY_FILE, new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            assertTrue(store.add("重建之后"));
            assertEquals(Collections.singletonList("重建之后"), PromptHistoryStore.open(file).entries());
            Files.delete(file);
        }
        Files.write(file, new byte[]{0, 1, 2, 3, (byte) 0xFF, '{', 0});
        PromptHistoryStore binary = PromptHistoryStore.open(file);
        assertTrue(binary.enabled());
        assertTrue(binary.entries().isEmpty());
        assertEquals(EMPTY_FILE, new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    @Test public void aDeeplyNestedFileDoesNotOverflowTheStack() throws Exception {
        Files.write(file, (repeat('[', 50000) + repeat(']', 50000)).getBytes(StandardCharsets.US_ASCII));
        PromptHistoryStore store = PromptHistoryStore.open(file);
        assertTrue(store.entries().isEmpty());
        assertEquals(EMPTY_FILE, new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    @Test public void aLeadingByteOrderMarkIsTolerated() throws Exception {
        String json = "{\"version\":1,\"entries\":[\"带 BOM\"]}";
        Files.write(file, (((char) 0xFEFF) + json).getBytes(StandardCharsets.UTF_8));
        assertEquals(Collections.singletonList("带 BOM"), PromptHistoryStore.open(file).entries());
    }

    @Test public void entriesOutsideTheLimitsAreDroppedOnLoad() throws Exception {
        StringBuilder json = new StringBuilder("{\"version\":1,\"entries\":[");   // 手改过的文件
        for (int i = 0; i < 250; i++) {                                // 超条数
            if (i > 0) json.append(',');
            json.append("\"第").append(i).append("条\"");
        }
        json.append(",\"\", \"   \",\"第249条\",\"")                     // 空白条、相邻重复
                .append(repeat('x', 32 * 1024 + 1)).append("\"]}");   // 超限的一条
        Files.write(file, json.toString().getBytes(StandardCharsets.UTF_8));
        List<String> entries = PromptHistoryStore.open(file).entries();
        assertEquals(200, entries.size());
        assertEquals("第50条", entries.get(0));
        assertEquals("第249条", entries.get(199));
    }

    @Test public void aCorruptFileWrittenLaterIsRebuiltOnTheNextWrite() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        store.add("甲");
        Files.write(file, "坏掉的".getBytes(StandardCharsets.UTF_8));
        store.add("乙");
        assertEquals("内存里的不丢，坏文件被重写", Arrays.asList("甲", "乙"), PromptHistoryStore.open(file).entries());
    }

    // ===== 多个实例共用一个文件 =====

    @Test public void changesFromAnotherProcessAreAdoptedBeforeTheNextWrite() throws Exception {
        PromptHistoryStore first = PromptHistoryStore.open(file);
        PromptHistoryStore second = PromptHistoryStore.open(file);   // 两个实例都先打开了空历史
        first.add("甲");
        second.add("乙");                                             // 乙那个实例写之前先看盘：甲已在，原样采用后再追加
        assertEquals(Arrays.asList("甲", "乙"), PromptHistoryStore.open(file).entries());
        first.add("丙");
        assertEquals(Arrays.asList("甲", "乙", "丙"), PromptHistoryStore.open(file).entries());
    }

    @Test public void aFileRemovedBehindTheStoresBackIsWrittenAgainFromMemory() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        store.add("甲");
        store.add("乙");
        Files.delete(file);                                           // 被杀毒软件隔离、同步工具挪走：不算历史空了
        store.add("丙");
        assertEquals(Arrays.asList("甲", "乙", "丙"), PromptHistoryStore.open(file).entries());
    }

    // ===== 其它 =====

    @Test public void snapshotsAreDefensiveCopies() throws Exception {
        PromptHistoryStore store = PromptHistoryStore.open(file);
        store.add("甲");
        List<String> snapshot = store.entries();
        snapshot.add("改不动");
        snapshot.remove(0);
        assertEquals(Collections.singletonList("甲"), store.entries());
    }

    @Test public void anUnwritableLocationNeverThrows() throws Exception {
        Path blocker = dir.resolve("blocker");
        Files.write(blocker, "占位".getBytes(StandardCharsets.UTF_8));   // 该当目录的位置是个文件：建不了目录
        PromptHistoryStore store = PromptHistoryStore.open(blocker.resolve("nested").resolve("prompt-history.json"));
        assertTrue("落不了盘也照常在内存里可用", store.enabled());
        assertTrue(store.add("不落盘"));
        assertEquals(Collections.singletonList("不落盘"), store.entries());
    }
}
