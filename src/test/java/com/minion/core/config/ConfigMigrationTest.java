package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** P3-5：旧 config.properties 的导入解析按 java.util.Properties 的结构规则来，同时不丢本程序自己文件里的键和值。 */
public class ConfigMigrationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String STANDARD =
            "# 外部工具导出的 properties\n"
            + "hooks.timeoutBehavior: deny\n"
            + "brand.new.key = 42\n"
            + "long.value=第一段\\\n"
            + "    第二段\n"
            + "brand.bare.token\n";

    private static String onDisk(Path dir) throws IOException {
        return new String(Files.readAllBytes(dir.resolve(Config.EXTERNAL_FILE_NAME)), StandardCharsets.UTF_8);
    }

    private Path configDirWith(String text) throws IOException {
        Path dir = tmp.newFolder().toPath();
        Files.write(dir.resolve(Config.EXTERNAL_FILE_NAME), text.getBytes(StandardCharsets.UTF_8));
        return dir;
    }

    @Test public void parseReadsColonWhitespaceAndContinuationLinesInFileOrder() {
        Map<String, String> parsed = ConfigMigration.parse(STANDARD);
        assertEquals(new ArrayList<String>(Arrays.asList("hooks.timeoutBehavior", "brand.new.key", "long.value", "brand.bare.token")),
                new ArrayList<String>(parsed.keySet()));
        assertEquals("deny", parsed.get("hooks.timeoutBehavior"));
        assertEquals("42", parsed.get("brand.new.key"));
        assertEquals("第一段第二段", parsed.get("long.value"));
        assertEquals("", parsed.get("brand.bare.token"));
        assertEquals("空格分隔也认", "v", ConfigMigration.parse("brand.space.key v\n").get("brand.space.key"));
        assertEquals("空文本", new LinkedHashMap<String, String>(), ConfigMigration.parse(null));
    }

    @Test public void importTurnsStandardPropertiesIntoConfigLinesWithoutDroppingBaseKeysOrComments() throws Exception {
        Path dir = configDirWith("# 原有说明\nhooks.timeoutBehavior=ask\nlegacy.unknown.custom=keep-me\n");
        String merged = ConfigMigration.importInto(dir, STANDARD);
        assertEquals(merged, onDisk(dir));
        assertTrue("落成本程序读得了的单行 key=value：" + merged, merged.contains("hooks.timeoutBehavior=deny\n"));
        assertTrue(merged.contains("long.value=第一段第二段\n"));
        assertTrue(merged.contains("brand.new.key=42\n"));
        assertTrue("磁盘上原有的键与注释都在", merged.contains("# 原有说明\n") && merged.contains("legacy.unknown.custom=keep-me\n"));
        assertFalse("同名键原位替换，不留第二份", merged.contains("hooks.timeoutBehavior=ask"));
        Map<String, String> after = ConfigMigration.parse(merged);
        assertEquals("deny", after.get("hooks.timeoutBehavior"));
        assertEquals("keep-me", after.get("legacy.unknown.custom"));
        assertEquals("第一段第二段", after.get("long.value"));
        assertEquals("本程序自己读出来也是这个值", "deny", Config.load(dir).get("hooks.timeoutBehavior", "__MISSING__"));
        assertEquals("42", Config.load(dir).get("brand.new.key", "__MISSING__"));
    }

    /** 本程序自己导出的文件：值里的反斜杠是字面量（Windows 路径就是这么写的），导入导出一个字符都不能变 */
    @Test public void literalBackslashesInValuesSurviveImportUnchanged() throws Exception {
        String mine = ""
                + "tool.chrome.path=C:\\Program Files\\Chrome\\chrome.exe\n"
                + "tool.data.dir=D:\\data\\\n"
                + "tool.unc=\\\\server\\share\\x.exe\n"
                + "tool.temp=E:\\temp\\new\\result\n"
                + "tool.doubled=a\\\\b\n"
                + "after.path.key=1\n";
        Map<String, String> parsed = ConfigMigration.parse(mine);
        assertEquals("C:\\Program Files\\Chrome\\chrome.exe", parsed.get("tool.chrome.path"));
        assertEquals("行尾一个反斜杠、下一行是独立属性行：是字面量，不吞下一行", "D:\\data\\", parsed.get("tool.data.dir"));
        assertEquals("1", parsed.get("after.path.key"));
        assertEquals("\\\\server\\share\\x.exe", parsed.get("tool.unc"));
        assertEquals("E:\\temp\\new\\result", parsed.get("tool.temp"));
        assertEquals("a\\\\b", parsed.get("tool.doubled"));

        Path empty = tmp.newFolder().toPath();
        ConfigMigration.importInto(empty, mine);
        assertEquals("写回的文件和导入的逐行一样", mine, onDisk(empty));

        Path existing = configDirWith("# 说明\ntool.chrome.path=old\nlegacy.unknown.custom=keep-me\n");
        String merged = ConfigMigration.importInto(existing, mine);
        for (String line : mine.split("\n")) {
            String whole = line + "\n";
            assertTrue("导入的每一行原样落盘：" + merged + "\n缺：" + line, merged.startsWith(whole) || merged.contains("\n" + whole));
        }
        assertTrue(merged.contains("# 说明\n") && merged.contains("legacy.unknown.custom=keep-me\n"));
        String exported = ConfigMigration.exportAll(empty);
        assertTrue("读回再导出不漂移：" + exported, exported.startsWith(mine));
    }

    @Test public void aTrailingBackslashIsAContinuationOnlyWhenTheNextLineLooksLikeOne() {
        String text = ""
                + "a.indented=part1\\\n"
                + "    part2\n"
                + "b.bare=part3\\\n"
                + "part4\n"
                + "c.property.next=D:\\dir\\\n"
                + "d.next=value\n"
                + "e.comment.next=D:\\dir\\\n"
                + "# 注释\n"
                + "f.blank.next=D:\\dir\\\n"
                + "\n"
                + "g.eof=D:\\dir\\\n";
        Map<String, String> parsed = ConfigMigration.parse(text);
        assertEquals("part1part2", parsed.get("a.indented"));
        assertEquals("part3part4", parsed.get("b.bare"));
        assertEquals("下一行是独立属性行：字面量", "D:\\dir\\", parsed.get("c.property.next"));
        assertEquals("value", parsed.get("d.next"));
        assertEquals("下一行是注释：字面量", "D:\\dir\\", parsed.get("e.comment.next"));
        assertEquals("下一行是空行：字面量", "D:\\dir\\", parsed.get("f.blank.next"));
        assertEquals("最后一行：字面量", "D:\\dir\\", parsed.get("g.eof"));
        assertEquals(7, parsed.size());
    }

    @Test public void aLaterDuplicateKeyOverridesTheEarlierOneAndKeepsItsFirstPosition() {
        Map<String, String> parsed = ConfigMigration.parse("first.key=1\nsecond.key: 2\nfirst.key=3\n");
        assertEquals(Arrays.asList("first.key", "second.key"), new ArrayList<String>(parsed.keySet()));
        assertEquals("3", parsed.get("first.key"));
        assertEquals("2", parsed.get("second.key"));
    }

    @Test public void exportAllReportsEveryKeyOfAFileWrittenWithColons() throws Exception {
        Path dir = configDirWith("brand.colon.key: kept\n");
        String exported = ConfigMigration.exportAll(dir);
        Map<String, String> parsed = ConfigMigration.parse(exported);
        assertEquals("kept", parsed.get("brand.colon.key"));
        for (FeatureWiringStatusCatalog.Row row : FeatureWiringStatusCatalog.rows(Config.load(dir)))
            assertEquals("没出现在文件里的键导出解析值：" + row.key, row.value, parsed.get(row.key));
        assertEquals("导出不改文件", "brand.colon.key: kept\n", onDisk(dir));
    }

    @Test public void mergingOverAMultiLineBaseValueReplacesItAsAWhole() {
        String base = "# 说明\nlong.value=旧的一\\\n"
                + "    段\n"
                + "keep.me=1\n";
        String merged = ConfigMigration.mergePreservingUnknown(base, new LinkedHashMap<String, String>(java.util.Collections.singletonMap("long.value", "新值")));
        assertEquals("# 说明\nlong.value=新值\nkeep.me=1\n", merged);
        String untouched = ConfigMigration.mergePreservingUnknown(base, new LinkedHashMap<String, String>(java.util.Collections.singletonMap("other.key", "x")));
        assertEquals(base + "other.key=x\n", untouched);
    }
}
