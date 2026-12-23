package com.minion.gui.theme;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** modern.css 资源可加载性、JavaFX 8 语法安全、八主题语义令牌与 Wave 2 预留类检查。 */
public class ModernCssLoadAndTokensTest {

    private static final Pattern RULE = Pattern.compile("([^{}]+)\\{([^}]*)\\}");
    private static final Pattern TOKEN = Pattern.compile("(-wb-[a-z0-9-]+)\\s*:\\s*([^;]+);");
    private static final Pattern THEME_CLASS = Pattern.compile("\\.ui-modern\\.theme-([a-z]+)");

    private static String readCss() throws IOException {
        URL url = ModernCssLoadAndTokensTest.class.getResource(Theme.MODERN);
        assertNotNull("classpath 必须能找到 " + Theme.MODERN, url);
        StringBuilder css = new StringBuilder();
        try (InputStream in = url.openStream()) {
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line; (line = reader.readLine()) != null; ) css.append(line).append('\n');
        }
        return css.toString();
    }

    @Test public void modernCssIsOnClasspathAndUsesOnlyJavaFx8Syntax() throws IOException {
        String css = readCss();
        assertFalse("禁止 var(", css.contains("var("));
        assertFalse("禁止 calc(", css.contains("calc("));
        assertFalse("禁止 CSS 关键帧动画", css.contains("@keyframes"));
        assertFalse("禁止 animation 属性", Pattern.compile("(?m)^\\s*animation\\s*:").matcher(css).find());
        assertTrue(Theme.class.getResourceAsStream(Theme.MODERN) != null);
        assertNotNull(Theme.class.getResource(Theme.MODERN));

        // 全部规则必须挂在 .minion-workbench.ui-modern 作用域下，classic 不加载也不受影响
        Matcher m = RULE.matcher(stripComments(css));
        int count = 0;
        while (m.find()) {
            String selectors = m.group(1).trim();
            if (selectors.startsWith("@")) continue;
            for (String selector : selectors.split(",")) {
                assertTrue("选择器缺少 .minion-workbench.ui-modern 作用域: " + selector,
                        selector.trim().startsWith(".minion-workbench.ui-modern"));
                count++;
            }
        }
        assertTrue(count > 50);
    }

    @Test public void eightThemesDefineBrandFocusAndMarkTokens() throws IOException {
        String css = stripComments(readCss());
        Map<String, String> expectedBrand = new HashMap<String, String>();
        expectedBrand.put("obsidian", "#90BDFF");
        expectedBrand.put("graphite", "#A6C8FF");
        expectedBrand.put("mist", "#A9D4FF");
        expectedBrand.put("aurora", "#67DFD4");
        expectedBrand.put("twilight", "#C6ADFF");
        expectedBrand.put("light", "#164FB8");
        expectedBrand.put("paper", "#5840A5");
        expectedBrand.put("cyber", "#55E8FF");

        Set<String> foundThemeIds = new HashSet<String>();
        Matcher cm = THEME_CLASS.matcher(css);
        while (cm.find()) foundThemeIds.add(cm.group(1));
        assertTrue(foundThemeIds.containsAll(expectedBrand.keySet()));
        for (Theme.Variant v : Theme.Variant.values()) assertTrue(foundThemeIds.contains(v.id));

        for (Map.Entry<String, String> entry : expectedBrand.entrySet()) {
            Map<String, String> tokens = themeBlockTokens(css, entry.getKey());
            String brand = entry.getValue();
            assertEquals("品牌色 " + entry.getKey(), brand.toUpperCase(), tokens.get("-wb-accent").trim().toUpperCase());
            assertEquals("焦点色 " + entry.getKey(), brand.toUpperCase(), tokens.get("-wb-focus").trim().toUpperCase());
            boolean light = "light".equals(entry.getKey()) || "paper".equals(entry.getKey());
            assertMarkToken(tokens, "-wb-mark-running", light ? "#164FB8" : "#90BDFF");
            assertMarkToken(tokens, "-wb-mark-wait", light ? "#994000" : "#FFB469");
            assertMarkToken(tokens, "-wb-mark-failed", light ? "#A62035" : "#FF9FAD");
            assertMarkToken(tokens, "-wb-mark-paused", light ? "#303F56" : "#D7DFEF");
            assertMarkToken(tokens, "-wb-mark-completed", light ? "#14643D" : "#79E5AB");
            assertMarkToken(tokens, "-wb-mark-completed-read", light ? "#2E7D50" : "#5B9F81");
        }
    }

    @Test public void commonMarkTokensMatchDarkAndLightPalettesAndLegacyDotsUntouched() throws IOException {
        String css = stripComments(readCss());
        Map<String, String> base = tokensInBlock(css, "\\.minion-workbench\\.ui-modern");
        assertMarkToken(base, "-wb-mark-running", "#90BDFF");
        assertMarkToken(base, "-wb-mark-wait", "#FFB469");
        assertMarkToken(base, "-wb-mark-failed", "#FF9FAD");
        assertMarkToken(base, "-wb-mark-paused", "#D7DFEF");
        assertMarkToken(base, "-wb-mark-completed", "#79E5AB");
        assertMarkToken(base, "-wb-mark-completed-read", "#5B9F81");
        assertEquals("#F6F8FF", base.get("-wb-ink"));
        assertEquals("#D7DFEF", base.get("-wb-secondary"));
        assertEquals("#BAC8DE", base.get("-wb-muted"));
        assertEquals("#67DFD4", base.get("-wb-data"));
        assertEquals("#79E5AB", base.get("-wb-v2-success"));

        Map<String, String> lightTokens = tokensInBlock(css,
                ".minion-workbench.ui-modern.theme-light,\\s*\\.minion-workbench.ui-modern.theme-paper");
        assertMarkToken(lightTokens, "-wb-mark-running", "#164FB8");
        assertMarkToken(lightTokens, "-wb-mark-wait", "#994000");
        assertMarkToken(lightTokens, "-wb-mark-failed", "#A62035");
        assertMarkToken(lightTokens, "-wb-mark-paused", "#303F56");
        assertMarkToken(lightTokens, "-wb-mark-completed", "#14643D");
        assertMarkToken(lightTokens, "-wb-mark-completed-read", "#2E7D50");
        assertEquals("#121B2D", lightTokens.get("-wb-ink"));
        assertEquals("#303F56", lightTokens.get("-wb-secondary"));
        assertEquals("#46566C", lightTokens.get("-wb-muted"));
        assertEquals("#006668", lightTokens.get("-wb-data"));
        assertEquals("#14643D", lightTokens.get("-wb-v2-success"));

        // 四阶底色与旧 -wb-dot-* 键不在 modern.css 覆写，保持 workbench.css 各主题原值
        for (String keep : new String[]{"-wb-rail", "-wb-canvas", "-wb-reader", "-wb-surface", "-wb-elevated",
                "-wb-dot-running", "-wb-dot-done"}) {
            assertFalse("不应覆盖 " + keep, tokensContainKey(css, keep));
        }
    }

    @Test public void componentSpecsAndWave2ReservedClassesPresent() throws IOException {
        String css = stripComments(readCss());
        for (String cls : new String[]{
                ".v2-btn-primary", ".v2-btn-secondary", ".v2-btn-ghost", ".v2-btn-danger", ".v2-btn-danger-confirm",
                ".v2-task-capsule", ".v2-capsule-expanded", ".v2-beam-host", ".v2-status-mark",
                ".v2-workspace-current-tag", ".v2-tool-done-mark", ".dialog-pane", ".settings-workbench",
                ".settings-row", ".settings-label", ".settings-card", ".text-field:focused", ".tab:selected"}) {
            assertTrue("modern.css 缺少选择器/类 " + cls, css.contains(cls));
        }
        assertTrue(css.contains("32px"));
        assertTrue(css.contains("36px"));
        assertTrue(css.contains("24px"));
        assertTrue(css.contains("44px"));
        assertTrue(css.contains("128px"));
        assertTrue(css.contains("52px"));
        assertTrue(css.contains("Consolas"));
        assertTrue(css.contains("Microsoft YaHei UI"));
        assertFalse("字重不使用 600/700 数值", css.contains("font-weight: 600") || css.contains("font-weight: 700"));
    }

    @Test public void semanticLogColorsUseThemeTokensAcrossAllThemesNotOnlyLight() throws IOException {
        String css = stripComments(readCss());
        String[][] expected = {
                {".log-error", "-wb-danger"},
                {".log-warn", "-wb-v2-amber"},
                {".log-tool", "-wb-v2-purple"},
        };
        for (String[] pair : expected) {
            String key = pair[1];
            // 通用作用域规则（非 theme-light/theme-paper 专属）必须存在且使用对应 token
            boolean foundRule = false;
            Matcher rm = RULE.matcher(css);
            while (rm.find()) {
                for (String sel : rm.group(1).split(",")) {
                    if (sel.trim().equals(".minion-workbench.ui-modern " + pair[0])) {
                        foundRule = true;
                        assertTrue("规则须使用 token " + key + ": " + rm.group(2), rm.group(2).contains("-fx-text-fill: " + key));
                        assertFalse("不能回退写死 hex", rm.group(2).contains("#"));
                    }
                }
            }
            assertTrue("modern.css 缺少通用 .log-* 规则: " + pair[0], foundRule);

            Map<String, String> base = tokensInBlock(css, "\\.minion-workbench\\.ui-modern");
            assertNotNull("基础块须定义 " + key, base.get(key));
            Map<String, String> light = tokensInBlock(css,
                    "\\.minion-workbench\\.ui-modern\\.theme-light,\\s*\\.minion-workbench\\.ui-modern\\.theme-paper");
            assertNotNull("浅色公共块须定义 " + key, light.get(key));
        }
    }

    private static String stripComments(String css) {
        return css.replaceAll("(?s)/\\*.*?\\*/", "");
    }

    private static Map<String, String> themeBlockTokens(String css, String id) {
        Map<String, String> tokens = tokensInBlock(css,
                "(?m)^\\.minion-workbench\\.ui-modern\\.theme-" + id);
        assertNotNull("主题块必须定义 -wb-accent: " + id, tokens.get("-wb-accent"));
        return tokens;
    }

    private static Map<String, String> tokensInBlock(String css, String selectorRegex) {
        Map<String, String> tokens = new HashMap<String, String>();
        Pattern p = Pattern.compile(selectorRegex + "\\s*\\{([^}]*)\\}");
        Matcher m = p.matcher(css);
        assertTrue("找不到规则块: " + selectorRegex, m.find());
        do {
            Matcher tm = TOKEN.matcher(m.group(1));
            while (tm.find()) tokens.put(tm.group(1), tm.group(2).trim());
        } while (m.find());
        return tokens;
    }

    private static boolean tokensContainKey(String css, String key) {
        Matcher m = TOKEN.matcher(css);
        while (m.find()) if (m.group(1).equals(key)) return true;
        return false;
    }

    private static void assertMarkToken(Map<String, String> tokens, String key, String hex) {
        assertEquals(key, hex.toUpperCase(), tokens.get(key).toUpperCase());
    }
}
