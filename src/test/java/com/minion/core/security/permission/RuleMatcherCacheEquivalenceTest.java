package com.minion.core.security.permission;

import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** 通配正则缓存：匹配结果与逐次编译完全一致，缓存有界，并发下结果不变。 */
public class RuleMatcherCacheEquivalenceTest {

    private static final String[] RULES = {
            "git * origin *", "mvn * clean", "src/*/java/*.java", "dir/**", "a\\*b*", "git *",
            "npm run *", "python * --version", "ls *", "cat *.md", "*.log", "x*y*z", "grep -r *", "ping *",
            "curl * localhost", "tasklist *", "where *", "echo *", "set *", "cd *", "dir *",
            "type *", "find *", "sort *", "wc *", "head *", "tail *", "diff *", "cp *", "mv *",
            "rm *", "mkdir *", "touch *", "chmod *", "chown *", "sudo *", "apt *", "yum *", "brew *",
            "docker *", "kubectl *", "git commit *", "git checkout *", "git push *", "git pull *",
            "mvn * test", "gradle *", "javac *", "java -jar *", "mvn * install", "mvn * package", "make *", "cargo *"
    };
    private static final String[] TARGETS = {
            "git push origin main", "git status", "git", "mvn clean", "mvn -q clean install", "mvn clean install",
            "npm run build", "ls", "ls -la src", "cat README.md", "app.log", "xyz", "grep -r foo", "echo hi",
            "", "ping 127.0.0.1", "cargo build --release", "java -jar minion.jar"
    };

    // ---- 不经缓存的参照实现：与 RuleMatcher.matches / wildcard 的拼法逐行相同，只是每次直接 Pattern.compile ----

    private static boolean containsUnescapedStar(String rule) {
        for (int i = 0; i < rule.length(); i++) {
            if (rule.charAt(i) == '*' && (i == 0 || rule.charAt(i - 1) != '\\')) return true;
        }
        return false;
    }

    private static boolean isSingleCommand(String value) {
        return !(value.contains("&&") || value.contains("||") || value.contains(";")
                || value.contains("|") || value.contains("`") || value.contains("\n") || value.contains("\r"));
    }

    private static String unescapeStars(String rule) {
        if (!rule.contains("\\*")) return rule;
        StringBuilder out = new StringBuilder(rule.length());
        for (int i = 0; i < rule.length(); i++) {
            if (rule.charAt(i) == '\\' && i + 1 < rule.length() && rule.charAt(i + 1) == '*') { out.append('*'); i++; continue; }
            out.append(rule.charAt(i));
        }
        return out.toString();
    }

    private static boolean uncachedWildcard(String value, String rule) {
        if (rule.endsWith(" *")) {
            String head = rule.substring(0, rule.length() - 2);
            if (!containsUnescapedStar(head))
                return isSingleCommand(value) && (value.equals(head) || value.startsWith(head + " "));
        }
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < rule.length(); i++) {
            char c = rule.charAt(i);
            if (c == '\\' && i + 1 < rule.length() && rule.charAt(i + 1) == '*') { regex.append("\\*"); i++; continue; }
            if (c == '*') { regex.append(".*"); continue; }
            regex.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(regex.append('$').toString()).matcher(value).matches();
    }

    private static boolean uncachedMatches(String content, String ruleContent) {
        if (ruleContent == null || ruleContent.isEmpty()) return true;
        if (content == null) return false;
        String value = content.trim();
        String rule = ruleContent.trim();
        if (rule.endsWith(":*")) {
            String head = rule.substring(0, rule.length() - 2);
            return isSingleCommand(value) && (value.equals(head) || value.startsWith(head + " "));
        }
        if (containsUnescapedStar(rule)) return uncachedWildcard(value, rule);
        return value.equals(unescapeStars(rule));
    }

    private static boolean[] serialResults() {
        boolean[] out = new boolean[RULES.length * TARGETS.length];
        for (int r = 0; r < RULES.length; r++)
            for (int t = 0; t < TARGETS.length; t++) out[r * TARGETS.length + t] = RuleMatcher.matches(TARGETS[t], RULES[r]);
        return out;
    }

    @Test public void fixedExpectations() {
        assertTrue(RuleMatcher.matches("git push origin main", "git * origin *"));
        assertFalse(RuleMatcher.matches("git push", "git * origin *"));
        assertTrue("「词 + 空格 + 星」也匹配裸词", RuleMatcher.matches("git", "git *"));
        assertTrue(RuleMatcher.matches("mvn -q clean", "mvn * clean"));
        assertFalse("星与 clean 之间还有一个空格，所以不带中间词时不匹配", RuleMatcher.matches("mvn clean", "mvn * clean"));
        assertFalse(RuleMatcher.matches("mvn clean install", "mvn * clean"));
        assertTrue(RuleMatcher.matches("a*b", "a\\*b*"));
        assertFalse(RuleMatcher.matches("axb", "a\\*b*"));
        assertTrue(RuleMatcher.matches("dir/sub/x", "dir/**"));
        assertFalse(RuleMatcher.matches(null, "dir/**"));
    }

    /** 同一批规则反复判定（第二轮起命中缓存）与逐次编译的参照实现一致 */
    @Test public void cachedResultsAgreeWithUncachedCompile() {
        for (int round = 0; round < 3; round++) {
            for (String rule : RULES) {
                for (String target : TARGETS) {
                    assertEquals("round=" + round + " rule=" + rule + " target=" + target,
                            uncachedMatches(target, rule), RuleMatcher.matches(target, rule));
                }
            }
        }
    }

    /** 路径规则里的文件名通配同样走缓存，结果不变 */
    @Test public void pathWildcardResultsUnchanged() {
        Path p = Paths.get("build", "src", "main", "java", "Foo.java").toAbsolutePath();
        assertTrue(RuleMatcher.pathMatches(p, null, "src/*/java/*.java"));
        assertFalse(RuleMatcher.pathMatches(p, null, "src/*/kotlin/*.java"));
        assertTrue(RuleMatcher.pathMatches(Paths.get("x.log").toAbsolutePath(), null, "*.log"));
        assertFalse(RuleMatcher.pathMatches(Paths.get("x.txt").toAbsolutePath(), null, "*.log"));
        assertTrue(RuleMatcher.pathMatches(Paths.get("a", "logs", "x.log").toAbsolutePath(), null, "**/x.log"));
    }

    /** 8 个线程同时判定，结果与主线程串行结果一致 */
    @Test public void concurrentMatchingIsConsistent() throws Exception {
        final boolean[] expected = serialResults();
        final CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Void>> futures = new ArrayList<Future<Void>>();
        try {
            for (int w = 0; w < 8; w++) {
                futures.add(pool.submit(new Callable<Void>() {
                    @Override public Void call() throws Exception {
                        start.await();
                        for (int i = 0; i < 2000; i++) {
                            int r = i % RULES.length, t = (i * 7) % TARGETS.length;
                            assertEquals("rule=" + RULES[r] + " target=" + TARGETS[t], expected[r * TARGETS.length + t],
                                    RuleMatcher.matches(TARGETS[t], RULES[r]));
                        }
                        return null;
                    }
                }));
            }
            start.countDown();
            for (Future<Void> f : futures) f.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /** 缓存严格有界：600 条不同的通配规则之后，条目数不超过 512 */
    @Test public void cacheIsBounded() throws Exception {
        for (int i = 0; i < 600; i++) assertTrue(RuleMatcher.matches("r" + i + "x", "r" + i + "*x"));
        Field field = RuleMatcher.class.getDeclaredField("REGEX_CACHE");
        field.setAccessible(true);
        Map<?, ?> cache = (Map<?, ?>) field.get(null);
        assertTrue("cache size " + cache.size(), cache.size() <= 512);
        assertTrue("cache size " + cache.size(), cache.size() >= 500);
        assertEquals("有界之后结果不变", true, RuleMatcher.matches("r599x", "r599*x"));
        assertEquals(false, RuleMatcher.matches("r599y", "r599*x"));
    }
}
