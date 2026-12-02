package com.minion.core.security.permission;

import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/** 文件类权限规则的路径匹配。2026-12-01 审查：带目录前缀的通配规则以前只拿最后一段文件名去匹配，
 *  目录前缀从不参与——用户保存的 `Edit(src/main/*)` 实际上成了“任意目录下的任意文件”，整工具放行。 */
public class RuleMatcherTest {
    @Test public void aDirectoryPrefixInAWildcardRuleMustMatchToo() {
        Path main = Paths.get("D:/work/src/main/Foo.java");
        Path test = Paths.get("D:/work/src/test/Foo.java");
        Path docs = Paths.get("D:/work/docs/Foo.java");
        Path nested = Paths.get("D:/work/src/a/b/Foo.java");
        assertTrue(RuleMatcher.pathMatches(main, null, "src/main/*"));
        assertTrue(RuleMatcher.pathMatches(main, null, "./src/main/*"));
        assertFalse("目录前缀必须参与匹配", RuleMatcher.pathMatches(test, null, "src/main/*"));
        assertFalse(RuleMatcher.pathMatches(docs, null, "src/main/*"));
        // 与 gitignore 一致：src/* 匹配 src 下的一层条目，条目是目录时其内容也算在内
        assertTrue(RuleMatcher.pathMatches(nested, null, "src/*"));
        assertFalse("别的目录下的同名文件不算", RuleMatcher.pathMatches(Paths.get("D:/work/docs/src-main/Foo.java"), null, "src/main/*"));
        assertTrue("目录段里的星号匹配一层", RuleMatcher.pathMatches(nested, null, "src/*/b/*"));
        assertFalse("目录段里的星号不跨层", RuleMatcher.pathMatches(Paths.get("D:/work/src/a/c/d/b/Foo.java"), null, "src/*/b/*"));
    }

    @Test public void aBareFileNameWildcardStillMatchesInAnyDirectory() {
        assertTrue(RuleMatcher.pathMatches(Paths.get("D:/work/a/notes.md"), null, "*.md"));
        assertFalse(RuleMatcher.pathMatches(Paths.get("D:/work/a/notes.txt"), null, "*.md"));
        assertTrue(RuleMatcher.pathMatches(Paths.get("D:/work/a/Report-1.docx"), null, "Report-*.docx"));
    }

    @Test public void directoryPrefixAndAnyLayerSemanticsAreUnchanged() {
        Path inside = Paths.get("D:/work/src/deep/Foo.java");
        Path outside = Paths.get("D:/work/docs/Foo.java");
        assertTrue(RuleMatcher.pathMatches(inside, null, "src/**"));
        assertTrue(RuleMatcher.pathMatches(inside, null, "./src/**"));
        assertFalse(RuleMatcher.pathMatches(outside, null, "src/**"));
        assertTrue(RuleMatcher.pathMatches(inside, null, "**/Foo.java"));
        assertFalse(RuleMatcher.pathMatches(inside, null, "**/Bar.java"));
    }

    @Test public void theRealPathIsCheckedWhenTheLexicalPathDoesNotMatch() {
        Path lexical = Paths.get("D:/work/link.java");
        Path real = Paths.get("D:/work/src/main/Real.java");
        assertTrue(RuleMatcher.pathMatches(lexical, real, "src/main/*"));
        assertFalse(RuleMatcher.pathMatches(lexical, Paths.get("D:/work/elsewhere/Real.java"), "src/main/*"));
    }
}
