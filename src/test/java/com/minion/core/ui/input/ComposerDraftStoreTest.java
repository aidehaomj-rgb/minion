package com.minion.core.ui.input;

import com.minion.core.ui.input.ComposerDraftStore.Chip;
import com.minion.core.ui.input.ComposerDraftStore.Saved;
import org.junit.Before;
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

/** 2.4.44 M3 输入框草稿跨重启落盘的存储：纯 Java，不起 JavaFX，全部在临时目录里。
 *  每个会话一个文件（会话编号的哈希命名），UTF-8 的 JSON，先写同目录临时文件再原子替换；
 *  只存正文、光标、粘贴块计数和文本型的块，图片 / 上传文档 / IDE 选区的内容不落盘；超过 256KiB 不落盘。 */
public class ComposerDraftStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path dir;

    @Before public void paths() throws Exception { dir = temp.newFolder("drafts").toPath(); }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        java.util.Arrays.fill(chars, c);
        return new String(chars);
    }

    private static List<String> listing(Path directory) throws Exception {
        List<String> names = new ArrayList<String>();
        for (Path p : Files.newDirectoryStream(directory)) names.add(p.getFileName().toString());
        Collections.sort(names);
        return names;
    }

    /** 一份带三类文本型块的草稿 */
    private static Saved sample(String text) {
        return new Saved(text, 2, 5, 7, Arrays.asList(
                new Chip("COMMAND", "/plan", null),
                new Chip("SKILL", "/skill:review", null),
                new Chip("PASTE", "很长的粘贴正文", "[粘贴块7]")), Collections.<String>emptyList());
    }

    private static Saved plain(String text) {
        return new Saved(text, 0, 0, 0, Collections.<Chip>emptyList(), Collections.<String>emptyList());
    }

    private static void assertSameDraft(Saved expected, Saved actual) {
        assertNotNull(actual);
        assertEquals(expected.text, actual.text);
        assertEquals(expected.anchor, actual.anchor);
        assertEquals(expected.caret, actual.caret);
        assertEquals(expected.pasteSeq, actual.pasteSeq);
        assertEquals(expected.missing, actual.missing);
        assertEquals(expected.chips.size(), actual.chips.size());
        for (int i = 0; i < expected.chips.size(); i++) {
            assertEquals("type", expected.chips.get(i).type, actual.chips.get(i).type);
            assertEquals("content", expected.chips.get(i).content, actual.chips.get(i).content);
            assertEquals("placeholder", expected.chips.get(i).placeholder, actual.chips.get(i).placeholder);
        }
    }

    private static String jsonOf(ComposerDraftStore store, String sessionId) throws Exception {
        return new String(Files.readAllBytes(store.fileFor(sessionId)), StandardCharsets.UTF_8);
    }

    // ===== 落盘与读回 =====

    @Test public void savedDraftsRoundTripWithEveryField() throws Exception {
        String text = "她说：\"好\"\\路径\r\n第二行\t中文 😀 </b> & '单引号'";
        ComposerDraftStore writer = ComposerDraftStore.open(dir);
        assertTrue(writer.save("sid-1", sample(text)));
        assertSameDraft(sample(text), ComposerDraftStore.open(dir).load("sid-1"));
        assertNull("别的会话没有草稿", ComposerDraftStore.open(dir).load("sid-2"));
    }

    @Test public void writesAreAtomicAndLeaveOnlyTheTargetFileBehind() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        store.save("sid", sample("第一版"));
        store.save("sid", sample("第二版"));                         // 同一会话再存：替换前一份
        List<String> names = listing(dir);
        assertEquals(1, names.size());
        assertTrue(names.get(0), names.get(0).matches("[0-9a-f]{64}\\.json"));
        assertEquals(Collections.singletonList(store.fileFor("sid").getFileName().toString()), names);
        String json = jsonOf(store, "sid");
        assertTrue(json, json.startsWith("{\"version\":1,\"text\":\"第二版\""));
        assertEquals("第二版", store.load("sid").text);
        assertEquals("另开一个实例读到的是整份新内容", "第二版", ComposerDraftStore.open(dir).load("sid").text);
    }

    @Test public void theFileIsUtf8JsonWithTheTextReadable() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        store.save("sid", sample("<b>原文</b> & 部分"));
        String json = jsonOf(store, "sid");
        assertFalse("不带 BOM", json.startsWith("\uFEFF"));
        assertTrue(json, json.contains("\"text\":\"<b>原文</b> & 部分\""));
        assertTrue(json, json.contains("\"chips\":[{\"type\":\"COMMAND\",\"content\":\"/plan\"}"));
    }

    // ===== 会话编号与路径安全 =====

    @Test public void filesAreNamedByTheHashOfTheSessionIdSoNoIdCanEscapeTheFolder() throws Exception {
        Path parent = dir.getParent();
        List<String> before = listing(parent);
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        String[] ids = {"sid-1", "../../evil", "..", ".", "a/b\\c", "C:\\Windows\\x", "", "会话😀", "drafts", "a/b", "a_b", "a\\b"};
        for (String id : ids) assertTrue(id, store.save(id, sample("草稿：" + id)));
        List<String> names = listing(dir);
        assertEquals("一个会话一个文件，替换字符不会撞名", ids.length, names.size());
        for (String name : names) assertTrue(name, name.matches("[0-9a-f]{64}\\.json"));
        assertEquals("会话编号再怪也只在草稿目录里建文件", before, listing(parent));
        ComposerDraftStore reader = ComposerDraftStore.open(dir);
        for (String id : ids) assertEquals(id, "草稿：" + id, reader.load(id).text);
    }

    @Test public void nullSessionIdsAreIgnoredWithoutTouchingTheDisk() throws Exception {
        Path fresh = dir.resolve("never-created");
        ComposerDraftStore store = ComposerDraftStore.open(fresh);
        assertFalse(store.save(null, sample("x")));
        assertNull(store.load(null));
        store.delete(null);
        assertFalse("打开存储本身不建目录、不读不写", Files.exists(fresh));
    }

    // ===== 体积上限 =====

    @Test public void draftsOver256KiBAreNotWritten() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        int max = ComposerDraftStore.MAX_BYTES;
        assertEquals(256 * 1024, max);
        assertTrue("正好 256KiB 还落盘", store.save("exact", plain(repeat('a', max))));
        assertFalse("多一个字节就不落盘", store.save("over", plain(repeat('a', max + 1))));
        assertNull(store.load("over"));
        assertFalse(Files.exists(store.fileFor("over")));
        assertTrue("按 UTF-8 字节算：汉字一个字三个字节", store.save("han-ok", plain(repeat('汉', max / 3))));
        assertFalse(store.save("han-over", plain(repeat('汉', max / 3 + 1))));
    }

    @Test public void theLimitCountsChipContentsTogetherWithTheText() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        int max = ComposerDraftStore.MAX_BYTES;
        assertFalse("正文没超，加上块正文就超了", store.save("sid", new Saved(repeat('b', max - 1024), 0, 0, 0,
                Collections.singletonList(new Chip("PASTE", repeat('c', 2048), null)), Collections.<String>emptyList())));
        assertNull(store.load("sid"));
        assertTrue(store.save("sid", new Saved(repeat('b', max - 1024), 0, 0, 0,
                Collections.singletonList(new Chip("PASTE", repeat('c', 1024), null)), Collections.<String>emptyList())));
    }

    @Test public void anOversizeDraftLeavesTheEarlierSmallerOneUntouched() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        store.save("sid", plain("之前存下的小草稿"));
        assertFalse(store.save("sid", plain(repeat('a', ComposerDraftStore.MAX_BYTES + 1))));
        assertEquals("超限的那份不落盘，也不把原来的删掉", "之前存下的小草稿", store.load("sid").text);
    }

    // ===== 删除 =====

    @Test public void deleteRemovesTheSavedDraftAndIsHarmlessWhenRepeated() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        store.save("sid", plain("x"));
        store.save("keep", plain("y"));
        store.delete("sid");
        assertNull(store.load("sid"));
        assertEquals("y", store.load("keep").text);
        store.delete("sid");
        store.delete("never-there");
        assertEquals(Collections.singletonList(store.fileFor("keep").getFileName().toString()), listing(dir));
    }

    // ===== 损坏文件 =====

    @Test public void corruptFilesAreMovedAsideAsBakAndNeverBlockReading() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        String[] corrupt = {"{not json", "{\"version\":1,\"text\":\"截断", "[]", "null", "not even quoted",
                "{\"version\":1,\"text\":5}", "{\"version\":1}", "{\"version\":1,\"text\":\"a\",\"caret\":\"x\"}",
                "{\"version\":1,\"text\":\"a\"} trailing", "{\"version\":1,\"text\":\"a\",\"chips\":\"x\"}"};
        for (String bad : corrupt) {
            Path file = store.fileFor("sid");
            Files.write(file, bad.getBytes(StandardCharsets.UTF_8));
            assertNull(bad, store.load("sid"));
            Path bak = file.resolveSibling(file.getFileName() + ".bak");
            assertTrue(bad, Files.exists(bak));
            assertEquals(new String(Files.readAllBytes(bak), StandardCharsets.UTF_8), bad);
            assertFalse("原件不在了", Files.exists(file));
        }
        assertEquals("坏文件都隔离到同一个 .bak（后一个盖前一个）", 1, listing(dir).size());
        assertTrue("隔离之后照常可写", store.save("sid", plain("重新写")));
        assertEquals("重新写", ComposerDraftStore.open(dir).load("sid").text);
    }

    @Test public void aDraftWithoutAnyTextIsTreatedAsCorrupt() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        Files.write(store.fileFor("empty"), new byte[0]);
        assertNull(store.load("empty"));
        assertTrue(Files.exists(store.fileFor("empty").resolveSibling(store.fileFor("empty").getFileName() + ".bak")));
        Files.write(store.fileFor("huge"), repeat('x', ComposerDraftStore.MAX_BYTES * 8).getBytes(StandardCharsets.UTF_8));
        assertNull("大得离谱的文件不当草稿读", store.load("huge"));
        assertFalse(Files.exists(store.fileFor("huge")));
    }

    @Test public void fieldsFromANewerVersionAreIgnoredNotTreatedAsCorrupt() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        String newer = "{\"version\":9,\"text\":\"新版本写的\",\"anchor\":1,\"caret\":2,\"pasteSeq\":3,"
                + "\"chips\":[{\"type\":\"PASTE\",\"content\":\"正文\",\"placeholder\":\"[粘贴块3]\",\"length\":99}],"
                + "\"missing\":[\"a.png\"],\"savedAt\":\"2026-12-28\",\"extra\":{\"x\":[1,2]}}";
        Files.write(store.fileFor("sid"), newer.getBytes(StandardCharsets.UTF_8));
        assertSameDraft(new Saved("新版本写的", 1, 2, 3,
                Collections.singletonList(new Chip("PASTE", "正文", "[粘贴块3]")), Collections.singletonList("a.png")),
                store.load("sid"));
        assertEquals("不认识的字段不算坏文件", Collections.singletonList(store.fileFor("sid").getFileName().toString()), listing(dir));
    }

    // ===== 回退开关 =====

    @Test public void aSwitchedOffStoreWritesNothingAndRemovesWhatWasAlreadyThere() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        assertTrue("打开即启用（composer.draft.persist.enabled 默认 true）", store.enabled());
        store.save("sid", sample("关掉开关之前落的盘"));
        store.enabled(false);
        assertNull("关着时不读", store.load("sid"));
        assertFalse("这个会话已经落盘的那份删掉", Files.exists(store.fileFor("sid")));
        assertFalse("关着时不写", store.save("sid", sample("关着之后写的")));
        assertFalse(Files.exists(store.fileFor("sid")));
        store.delete("sid");

        Path fresh = dir.resolve("never-created");
        ComposerDraftStore off = ComposerDraftStore.open(fresh);
        off.enabled(false);
        assertFalse(off.save("sid", sample("x")));
        assertNull(off.load("sid"));
        assertFalse("关着时连目录都不建", Files.exists(fresh));

        off.enabled(true);
        assertTrue(off.save("sid", sample("重新打开")));
        assertEquals("重新打开", off.load("sid").text);
    }

    // ===== 附件类块 =====

    @Test public void onlyPlainTextChipsArePersistable() {
        assertTrue(ComposerDraftStore.persistable("COMMAND"));
        assertTrue(ComposerDraftStore.persistable("SKILL"));
        assertTrue(ComposerDraftStore.persistable("PASTE"));
        assertFalse("图片的二进制", ComposerDraftStore.persistable("IMAGE"));
        assertFalse("上传文档提取出来的正文", ComposerDraftStore.persistable("FILE"));
        assertFalse("IDE 选区是外部文件内容的副本", ComposerDraftStore.persistable("SELECTION"));
        assertFalse(ComposerDraftStore.persistable(null));
        assertFalse(ComposerDraftStore.persistable(""));
        assertFalse(ComposerDraftStore.persistable("image"));
    }

    @Test public void imageDocumentAndSelectionContentsNeverReachTheDisk() throws Exception {
        String base64 = "U0VDUkVUX0JJTkFSWV9ET19OT1RfV1JJVEVfVEhJUw==";
        Saved saved = new Saved("正文", 0, 1, 0, Arrays.asList(
                new Chip("PASTE", "粘贴的长文本", "[粘贴块1]"),
                new Chip("IMAGE", "data:image/png;base64," + base64, null),
                new Chip("FILE", "上传文档里提取出来的机密正文", null),
                new Chip("SELECTION", "```X.java:3-5\nIDE 选区的代码\n```", null)),
                Arrays.asList("图.png", "报告.pdf"));
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        assertTrue(store.save("sid", saved));
        String json = jsonOf(store, "sid");
        assertFalse(json, json.contains(base64));
        assertFalse(json, json.contains("机密正文"));
        assertFalse(json, json.contains("IDE 选区的代码"));
        assertTrue(json, json.contains("粘贴的长文本"));
        assertTrue("恢复不出来的附件只留名字", json.contains("图.png") && json.contains("报告.pdf"));
        Saved loaded = ComposerDraftStore.open(dir).load("sid");
        assertEquals(1, loaded.chips.size());
        assertEquals("PASTE", loaded.chips.get(0).type);
        assertEquals(Arrays.asList("图.png", "报告.pdf"), loaded.missing);
    }

    @Test public void chipTypesThatCannotBeRestoredAreDroppedWhenLoading() throws Exception {
        ComposerDraftStore store = ComposerDraftStore.open(dir);
        String json = "{\"version\":1,\"text\":\"x\",\"anchor\":0,\"caret\":1,\"pasteSeq\":0,\"chips\":["
                + "{\"type\":\"COMMAND\",\"content\":\"/plan\"},"
                + "{\"type\":\"IMAGE\",\"content\":\"data:image/png;base64,AAAA\"},"
                + "{\"type\":\"FUTURE\",\"content\":\"以后才有的块\"},"
                + "{\"type\":\"PASTE\",\"content\":\"正文\"},\"凑数的\"]}";
        Files.write(store.fileFor("sid"), json.getBytes(StandardCharsets.UTF_8));
        Saved loaded = store.load("sid");
        assertEquals(2, loaded.chips.size());
        assertEquals("/plan", loaded.chips.get(0).content);
        assertEquals("正文", loaded.chips.get(1).content);
        assertNull("没有占位符的粘贴块（发送时置于正文之前）照旧没有占位符", loaded.chips.get(1).placeholder);
    }

    @Test public void restoredTextKeepsTheOriginalAndNamesEveryAttachmentThatCouldNotBeSaved() {
        List<String> lost = Arrays.asList("a.png", "b.pdf");
        assertEquals("正文\n[需重新添加附件:a.png]\n[需重新添加附件:b.pdf]",
                ComposerDraftStore.restoredText(new Saved("正文", 1, 2, 0, Collections.<Chip>emptyList(), lost)));
        assertEquals("正文本来是空的：占位说明顶在最前面，不带空行",
                "[需重新添加附件:a.png]\n[需重新添加附件:b.pdf]",
                ComposerDraftStore.restoredText(new Saved("", 0, 0, 0, Collections.<Chip>emptyList(), lost)));
        assertEquals("没有丢附件时正文原样", "正文",
                ComposerDraftStore.restoredText(new Saved("正文", 0, 1, 0, Collections.<Chip>emptyList(), Collections.<String>emptyList())));
        assertEquals("", ComposerDraftStore.restoredText(null));
    }

    @Test public void caretAndAnchorAreClampedIntoTheRestoredText() {
        Saved saved = new Saved("abc", -5, 99, 0, Collections.<Chip>emptyList(), Collections.<String>emptyList());
        assertEquals(0, ComposerDraftStore.clampPosition(saved, -5));
        assertEquals(3, ComposerDraftStore.clampPosition(saved, 99));
        assertEquals(2, ComposerDraftStore.clampPosition(saved, 2));
        assertEquals("没有草稿时落在开头", 0, ComposerDraftStore.clampPosition(null, 7));
    }

    // ===== 写不了的情况 =====

    @Test public void anUnwritableLocationNeverThrows() throws Exception {
        Path root = temp.getRoot().toPath();
        Files.write(root.resolve("not-a-folder"), new byte[0]);
        Path blocked = root.resolve("not-a-folder").resolve("drafts");   // 父路径是个普通文件
        ComposerDraftStore store = ComposerDraftStore.open(blocked);
        assertFalse(store.save("sid", sample("x")));
        assertNull(store.load("sid"));
        store.delete("sid");
        store.enabled(false);
        assertFalse(store.save("sid", sample("x")));
        assertEquals(Arrays.asList("drafts", "not-a-folder"), listing(root));
    }

    @Test public void aStoreWithoutAFolderIsOff() {
        ComposerDraftStore store = ComposerDraftStore.open(null);
        assertFalse(store.enabled());
        assertFalse(store.save("sid", sample("x")));
        assertNull(store.load("sid"));
    }
}
