package com.minion.gui.theme;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 主题令牌齐备性（路线图 T12 起）：workbench.css 里每个主题块都必须定义与基础块相同的一组 -wb-* 令牌，
 * 漏一个就会回落到基础块的取值，换主题时出现“只有某个控件没换色”。同时核对枚举与样式表一一对应。
 */
public class ThemeTokensTest {
    private static final Pattern BLOCK = Pattern.compile("\\.minion-workbench(\\.theme-([a-z]+))?\\s*\\{([^}]*)\\}");
    private static final Pattern TOKEN = Pattern.compile("(-wb-[a-z0-9-]+)\\s*:");

    /** 主题 id（null = 基础块）→ 令牌名集合 */
    private static Map<String, TreeSet<String>> blocks() throws IOException {
        StringBuilder css = new StringBuilder();
        try (InputStream in = Theme.class.getResourceAsStream(Theme.WORKBENCH)) {
            assertNotNull("样式表资源", in);
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line; (line = reader.readLine()) != null; ) css.append(line).append('\n');
        }
        Map<String, TreeSet<String>> out = new LinkedHashMap<String, TreeSet<String>>();
        Matcher matcher = BLOCK.matcher(css);
        while (matcher.find()) {
            TreeSet<String> tokens = out.get(matcher.group(2));
            if (tokens == null) { tokens = new TreeSet<String>(); out.put(matcher.group(2), tokens); }
            Matcher token = TOKEN.matcher(matcher.group(3));
            while (token.find()) tokens.add(token.group(1));
        }
        return out;
    }

    @Test public void everyThemeDefinesTheWholeBaseTokenSet() throws IOException {
        Map<String, TreeSet<String>> blocks = blocks();
        TreeSet<String> base = blocks.get(null);
        assertNotNull("基础块", base);
        assertTrue("基础块本身要有足够的令牌", base.size() >= 40);
        for (Map.Entry<String, TreeSet<String>> block : blocks.entrySet()) {
            if (block.getKey() == null) continue;
            TreeSet<String> missing = new TreeSet<String>(base);
            missing.removeAll(block.getValue());
            assertTrue("主题 " + block.getKey() + " 缺少令牌: " + missing, missing.isEmpty());
            TreeSet<String> extra = new TreeSet<String>(block.getValue());
            extra.removeAll(base);
            assertTrue("主题 " + block.getKey() + " 有基础块没有的令牌: " + extra, extra.isEmpty());
        }
    }

    @Test public void theEnumAndTheStylesheetListTheSameThemes() throws IOException {
        List<String> ids = new ArrayList<String>();
        for (Theme.Variant variant : Theme.Variant.values()) ids.add(variant.id);
        for (String id : ids)
            assertTrue("样式表里没有主题块: " + id, blocks().containsKey(id) || "graphite".equals(id));   // 石墨灰就是基础块
        for (String id : blocks().keySet())
            assertTrue("样式表里有枚举之外的主题块: " + id, id == null || ids.contains(id));
    }

    @Test public void cyberIsAdditiveAndTheDefaultStaysObsidian() {
        assertEquals(Theme.Variant.OBSIDIAN, Theme.Variant.values()[0]);
        assertEquals("深夜黑", Theme.Variant.values()[0].label);
        assertEquals(Theme.Variant.CYBER, Theme.variant("cyber"));
        assertEquals(Theme.Variant.CYBER, Theme.variant(" Cyber "));
        assertEquals("深空电光青", Theme.Variant.CYBER.label);
        assertEquals(Theme.Variant.OBSIDIAN, Theme.variant("no-such-theme"));
        assertEquals(Theme.Variant.OBSIDIAN, Theme.variant(null));
    }
}
