package com.minion.core.tools.plugin;

import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * README「浏览器工具」一节的配置块和 {@link BrowserConfig} 对不对得上（内网浏览器方案 BR20，2026-12-16）。
 * tools.json 的浏览器插件段不经过 {@code Config} / {@code FeatureFlags}，没有配置事实表替它守着；README 的配置块是
 * 唯一逐个写着出厂值的地方——重写之前它只列了 9 个键、漏了 8 个。这里钉两件事：配置块里每个键的出厂值等于 {@code BrowserConfig}
 * 的字段默认值；除插件自己的启用开关之外，每个字段都写进了配置块。
 * 只读仓库根目录的 {@code README.md}，不写任何文件、不连浏览器。
 */
public class BrowserReadmeDefaultsTest {
    private static final String SECTION_START = "## 浏览器工具";
    private static final String SECTION_END = "## MCP 工具扩展";
    /** 配置块里的一行：缩进 4 格、键=值、空格、# 注释 */
    private static final Pattern ENTRY = Pattern.compile("^ {4}([A-Za-z]+)=(\\S*)\\s+#.*$");

    /** 仓库根目录（surefire 给的 basedir；别的方式跑时退到当前目录） */
    private static Path repoRoot() {
        String basedir = System.getProperty("basedir");
        return Paths.get(basedir != null && !basedir.trim().isEmpty() ? basedir.trim() : System.getProperty("user.dir", "."));
    }

    /** README 的「浏览器工具」一节（从它的标题到下一节标题之前） */
    static List<String> browserSection() throws IOException {
        Path readme = repoRoot().resolve("README.md");
        Assume.assumeTrue("不在仓库里跑（找不到 " + readme + "），这一项跳过", Files.isRegularFile(readme));
        List<String> lines = Files.readAllLines(readme, StandardCharsets.UTF_8);
        int start = -1, end = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (start < 0) {
                if (line.startsWith(SECTION_START)) start = i;
            } else if (end < 0 && line.startsWith(SECTION_END)) {
                end = i;
                break;
            }
        }
        assertTrue("README 里找不到「浏览器工具」一节（它后面跟着的那节是「MCP 工具扩展」）", start >= 0 && end > start);
        return lines.subList(start, end);
    }

    /** 配置块里的「键 → 写在 README 上的出厂值」，按出现的顺序 */
    static Map<String, String> documented() throws IOException {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (String line : browserSection()) {
            Matcher m = ENTRY.matcher(line);
            if (m.matches()) out.put(m.group(1), m.group(2));
        }
        return out;
    }

    private static Set<String> fieldNames() {
        Set<String> names = new HashSet<String>();
        for (Field field : BrowserConfig.class.getFields()) names.add(field.getName());
        return names;
    }

    @Test public void everyKeyInTheReadmeCarriesTheFactoryDefaultOfBrowserConfig() throws Exception {
        Map<String, String> documented = documented();
        assertFalse("README「浏览器工具」的配置块是空的（或者不是「    键=值   # 注释」的写法）", documented.isEmpty());
        BrowserConfig defaults = new BrowserConfig();
        Set<String> names = fieldNames();
        for (Map.Entry<String, String> entry : documented.entrySet()) {
            assertTrue("README 配置块里的「" + entry.getKey() + "」不是 BrowserConfig 的字段（字段有 " + names + "）",
                    names.contains(entry.getKey()));
            assertEquals("README 里 " + entry.getKey() + " 写的出厂值和 BrowserConfig 对不上",
                    String.valueOf(BrowserConfig.class.getField(entry.getKey()).get(defaults)), entry.getValue());
        }
    }

    @Test public void everyBrowserConfigFieldIsDocumentedExceptThePluginSwitch() throws Exception {
        Map<String, String> documented = documented();
        for (Field field : BrowserConfig.class.getFields()) {
            if ("enabled".equals(field.getName())) continue;   // 插件自己的启用开关（设置页的勾选），不写在这个配置块里
            assertTrue("BrowserConfig." + field.getName() + " 没有写进 README「浏览器工具」的配置块（现在写着的是 " + documented.keySet() + "）",
                    documented.containsKey(field.getName()));
        }
    }
}
