package com.minion.core.tools;

import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.Assert.*;

/** 2026-12-07 W2：Grep 的 type 取值 → 扩展名。登记过的类型名按表展开，其余取值当扩展名本身（兼容旧写法） */
public class GrepTypeExtensionsTest {
    @Test public void typeNamesExpandToExtensions() {
        assertEquals(set("ts", "tsx"), GrepTool.typeExtensions("ts"));
        assertEquals(set("py", "pyw", "pyi"), GrepTool.typeExtensions(".py"));
        assertEquals(set("yml", "yaml"), GrepTool.typeExtensions("yml"));
        assertEquals(set("java", "xml"), GrepTool.typeExtensions("java,xml"));
        assertEquals(set("java", "xml"), GrepTool.typeExtensions("java xml"));
        assertEquals(set("pptx"), GrepTool.typeExtensions("pptx"));
        assertTrue(GrepTool.typeExtensions("").isEmpty());
        assertTrue(GrepTool.typeExtensions(null).isEmpty());
    }

    private static Set<String> set(String... values) {
        return new LinkedHashSet<String>(Arrays.asList(values));
    }
}
