package com.minion.core.config;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * 企业安全键锁定（2026-12-13 WP4）：企业策略（%ProgramData%\minion\settings.json）的 management.lockedKeys 列出的键
 * 只认企业策略给的值——各层 settings、环境变量、--config、会话内存覆盖、config.properties 都不让改；
 * 没有锁定时每个键的优先级与以前逐个相同；策略里的毛病（名单外的键、别的层冒名声明、文件读不了）都要看得见。
 * 企业策略文件读不了时进入受限模式：有安全默认的键一律锁到收紧的那一头，不当成「没有锁定」放开（2026-12-13 审查整改）。
 */
public class LockedKeysTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String LOCK = "management.lockedKeys";
    private int fixtures;   // 一项测试里建几套目录时名字不重复

    /** 一套目录：jar 目录（用户层）、工作区（项目层 / 本地层）、企业策略目录、CLI --settings 文件 */
    private final class Fixture {
        final Path jar = folder("jar"), work = folder("ws"), policy = folder("policy");
        final Map<String, String> env = new HashMap<String, String>();
        Fixture() throws IOException { env.put("ProgramData", policy.toString()); }
        void enterprise(String... pairs) throws IOException { settings(policy.resolve("minion"), "settings.json", pairs); }
        void user(String... pairs) throws IOException { settings(jar.resolve(".minion"), "settings.json", pairs); }
        void project(String... pairs) throws IOException { settings(work.resolve(".minion"), "settings.json", pairs); }
        void local(String... pairs) throws IOException { settings(work.resolve(".minion"), "settings.local.json", pairs); }
        Path cliFile(String... pairs) throws IOException { return settings(folder("cli"), "settings.json", pairs); }
        SettingsChain chain(Path cli) {
            return SettingsChain.load(jar, work, cli == null ? null : Collections.singletonList(cli), env);
        }
        /** 装好链的配置；overrides 是命令行 --config */
        Config config(Path cli, String... overrides) throws IOException {
            Config c = Config.load(jar);
            c.attachSettingsChain(chain(cli));
            ConfigOverrides.apply(c, Arrays.asList(overrides));
            return c;
        }
        Config config(String... overrides) throws IOException { return config(null, overrides); }
        Path folder(String name) throws IOException { return tmp.newFolder(name + "-" + (++fixtures)).toPath(); }
    }

    /** 写一份 settings 文件：键值对写成 key=value，嵌套的键用点；值以 [ 开头当 JSON 数组 */
    private static Path settings(Path dir, String fileName, String... pairs) throws IOException {
        JsonObject root = new JsonObject();
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            String[] parts = pair.substring(0, eq).split("\\.");
            JsonObject at = root;
            for (int i = 0; i < parts.length - 1; i++) {
                if (!at.has(parts[i])) at.add(parts[i], new JsonObject());
                at = at.getAsJsonObject(parts[i]);
            }
            String value = pair.substring(eq + 1);
            at.add(parts[parts.length - 1], value.startsWith("[") ? JsonParser.parseString(value) : new JsonPrimitive(value));
        }
        Files.createDirectories(dir);
        Path file = dir.resolve(fileName);
        Files.write(file, new Gson().toJson(root).getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static String notes(Config c) { return String.join("\n", c.lockedKeys().notes()); }

    @Test public void withoutALockEveryLayerKeepsItsOldPrecedence() throws Exception {
        Fixture f = new Fixture();
        f.enterprise("team.enabled=true");                 // 有企业策略，但没有声明锁定键
        f.project("team.enabled=false");
        Config c = f.config();
        FeatureFlags flags = new FeatureFlags(c);
        assertFalse(c.isLocked("team.enabled"));
        assertFalse("项目层照旧压过企业策略", c.teamEnabled());
        assertEquals("settings:项目", flags.source("team.enabled"));
        assertNull(flags.ignoredFor("team.enabled"));
        assertTrue(c.lockedKeys().notes().isEmpty());
        assertFalse(c.lockedKeys().hasProblems());
        // --config 没锁定时照旧最高
        assertTrue(f.config("team.enabled=true").teamEnabled());
        // 根本没有企业策略文件的环境：一样
        Fixture bare = new Fixture();
        bare.project("team.enabled=false");
        Config plain = bare.config("team.enabled=true");
        assertFalse(plain.isLocked("team.enabled"));
        assertTrue(plain.teamEnabled());
        assertTrue(plain.lockedKeys().notes().isEmpty());
    }

    @Test public void lockedKeysTakeTheEnterpriseValueOverEveryOtherSource() throws Exception {
        Fixture f = new Fixture();
        f.enterprise(LOCK + "=[\"team.enabled\",\"lsp.enabled\",\"credentials.protect\",\"plugins.requireSignature\"]",
                "team.enabled=false", "lsp.enabled=true", "credentials.protect=true", "plugins.requireSignature=true");
        f.user("team.enabled=true");
        f.project("team.enabled=true", "lsp.enabled=false", "credentials.protect=false", "trace.enabled=false");
        f.local("team.enabled=true");
        Path cli = f.cliFile("team.enabled=true");
        f.env.put("MINION_TEAM_ENABLED", "true");
        f.env.put("MINION_LSP_ENABLED", "false");
        Config c = f.config(cli, "team.enabled=true", "lsp.enabled=false");
        FeatureFlags flags = new FeatureFlags(c);
        flags.override("team.enabled", "true");            // 会话内存覆盖

        assertFalse(c.teamEnabled());
        assertTrue(c.lspEnabled());
        assertTrue(c.credentialsProtect());
        assertTrue(c.pluginsRequireSignature());
        assertFalse(flags.enabled("team.enabled"));
        assertEquals("企业策略（已锁定）", flags.source("team.enabled"));
        assertFalse("--config 在锁定键上不生效，也就不报", c.isTransient("team.enabled"));
        assertEquals("true", c.transientSetting("team.enabled"));
        assertEquals("用户、项目、本地、CLI、环境变量、--config", flags.ignoredFor("team.enabled"));
        String shown = flags.render("team.enabled");
        assertTrue(shown, shown.contains("企业策略（已锁定）"));
        assertTrue(shown, shown.contains("[企业锁定；已忽略：用户、项目、本地、CLI、环境变量、--config]"));
        c.set("team.enabled", "true");                     // 写进 config.properties 也不算
        assertFalse(c.teamEnabled());

        // 没锁定的键：优先级与以前相同（这里项目层压过出厂值）
        assertFalse(c.traceEnabled());
        assertEquals("settings:项目", flags.source("trace.enabled"));
        assertNull(flags.ignoredFor("trace.enabled"));
    }

    @Test public void lockedKeysDeclaredByAnyOtherLayerDoNotCount() throws Exception {
        Fixture f = new Fixture();                         // 没有企业策略文件
        f.project(LOCK + "=[\"team.enabled\"]", "team.enabled=false");
        f.env.put("MINION_TEAM_ENABLED", "true");
        Config c = f.config();
        assertFalse(c.isLocked("team.enabled"));
        assertTrue("项目层冒名声明的锁定不算数：环境变量照旧最高", c.teamEnabled());
        assertTrue(c.lockedKeys().hasProblems());
        assertTrue(notes(c), notes(c).contains("只有企业策略能声明 management.lockedKeys") && notes(c).contains("项目："));
    }

    @Test public void aListedKeyWithoutAnEnterpriseValueUsesTheSafeDefault() throws Exception {
        Fixture f = new Fixture();
        f.enterprise(LOCK + "=[\"plugins.requireSignature\",\"memory.autoApproveVerified\",\"hooks.disableAll\",\"nope.key\"]");
        f.project("plugins.requireSignature=false", "hooks.disableAll=false");
        Config c = f.config("hooks.disableAll=false");
        c.set("memory.autoApproveVerified", "true");
        assertTrue("不落到项目层的 false", c.pluginsRequireSignature());
        assertFalse("不落到 config.properties 的 true", c.memoryAutoApproveVerified());
        assertTrue("应急总闸列了没给值：锁在拉下的一头，项目层和 --config 都压不过", c.hooksDisableAll());
        assertFalse(c.isTransient("hooks.disableAll"));
        String notes = notes(c);
        assertTrue(notes, notes.contains("已锁定 plugins.requireSignature=true（企业策略没给值，用安全默认）"));
        assertTrue(notes, notes.contains("已锁定 hooks.disableAll=true（企业策略没给值，用安全默认）"));
        assertTrue(notes, notes.contains("不能锁定的键") && notes.contains("nope.key"));
        assertFalse("名单外的键不生效", notes.contains("已锁定 nope.key"));
        assertTrue(c.lockedKeys().hasProblems());
    }

    /** trace.enabled 开着留痕、关着少落盘，两头都有道理：企业策略列了它却不写值，不替企业猜（2026-12-13 审查意见） */
    @Test public void aListedKeyWithoutASafeDefaultIsNotGuessed() throws Exception {
        Fixture f = new Fixture();
        f.enterprise(LOCK + "=[\"trace.enabled\",\"team.enabled\"]", "team.enabled=false");
        f.project("trace.enabled=false");
        Config c = f.config();
        assertFalse("没有锁定", c.isLocked("trace.enabled"));
        assertEquals("settings:项目", new FeatureFlags(c).source("trace.enabled"));
        assertTrue("同一份策略里别的键照常生效", c.isLocked("team.enabled"));
        String notes = notes(c);
        assertTrue(notes, notes.contains("management.lockedKeys 列了 trace.enabled 却没给值") && notes.contains("请在企业策略里写明"));
        assertFalse(notes, notes.contains("已锁定 trace.enabled"));
        assertTrue(c.lockedKeys().hasProblems());
    }

    /** 安全默认一律是收紧的那一头；名单里的键都是 Config 里真有读取点的；没有安全默认的键在名单里的值是 null */
    @Test public void safeDefaultsAreAlwaysTheTightenedSideAndEveryLockableKeyIsReal() throws Exception {
        Map<String, String> expected = new LinkedHashMap<String, String>();
        expected.put("credentials.protect", "true");
        expected.put("trace.enabled", null);
        expected.put("plugins.requireSignature", "true");
        expected.put("team.enabled", "false");
        expected.put("memory.autoApproveVerified", "false");
        expected.put("memory.llmRecall.enabled", "false");
        expected.put("lsp.enabled", "false");
        expected.put("hooks.disableAll", "true");
        assertEquals(expected, LockedKeys.LOCKABLE);
        Set<String> tightenByEnabling = new LinkedHashSet<String>(Arrays.asList(
                "credentials.protect", "plugins.requireSignature", "hooks.disableAll"));
        for (Map.Entry<String, String> lockable : LockedKeys.LOCKABLE.entrySet()) {
            String key = lockable.getKey();
            if (lockable.getValue() == null) continue;
            assertEquals("安全默认只能是收紧的那一头: " + key, tightenByEnabling.contains(key) ? "true" : "false",
                    lockable.getValue());
        }
        String source = new String(Files.readAllBytes(Paths.get("src/main/java/com/minion/core/config/Config.java")),
                StandardCharsets.UTF_8);
        for (String key : LockedKeys.LOCKABLE.keySet())
            assertTrue("Config 里没有读 " + key, source.contains("\"" + key + "\""));
    }

    /**
     * 企业策略文件在、却读不了（2026-12-13 审查整改）：以前不加任何锁定——受管控的机器上策略一坏就全放开。
     * 现在进入受限模式：有安全默认的可锁定键一律锁到收紧的那一头；trace.enabled 猜不出，不锁，但要说出来
     */
    @Test public void aBrokenEnterprisePolicyEnterRestrictedModeInsteadOfUnlockingEverything() throws Exception {
        Fixture f = new Fixture();
        Files.createDirectories(f.policy.resolve("minion"));
        Files.write(f.policy.resolve("minion").resolve("settings.json"), "not json".getBytes(StandardCharsets.UTF_8));
        f.user("team.enabled=true");
        f.project("team.enabled=true", "lsp.enabled=true", "credentials.protect=false", "trace.enabled=false",
                "hooks.disableAll=false");
        Config c = f.config("team.enabled=true");
        assertFalse("策略读不了不等于放开：锁到收紧的那一头，用户层、项目层、--config 都压不过", c.teamEnabled());
        assertFalse(c.lspEnabled());
        assertTrue(c.credentialsProtect());
        assertTrue(c.pluginsRequireSignature());
        assertTrue("Hook 应急总闸在受限模式下是拉下的", c.hooksDisableAll());
        assertFalse(c.memoryAutoApproveVerified());
        assertFalse(c.memoryLlmRecallEnabled());
        assertFalse(c.isTransient("team.enabled"));
        assertEquals("企业策略（已锁定）", new FeatureFlags(c).source("team.enabled"));
        assertEquals("trace.enabled 没有可猜的安全默认：不锁定，照旧按各层取值", false, c.traceEnabled());
        assertEquals("settings:项目", new FeatureFlags(c).source("trace.enabled"));

        assertTrue(c.lockedKeys().restricted());
        assertTrue(c.lockedKeys().hasProblems());
        String notes = notes(c);
        assertTrue(notes, notes.contains("企业策略文件读不了") && notes.contains("受限模式") && notes.contains("修好策略文件后恢复"));
        assertTrue(notes, notes.contains("已锁定 team.enabled=false（企业策略读不了，用安全默认）"));
        assertTrue(notes, notes.contains("已锁定 hooks.disableAll=true（企业策略读不了，用安全默认）"));
        assertTrue(notes, notes.contains("trace.enabled 没有可猜的安全默认：没有锁定"));
        assertFalse(notes, notes.contains("已锁定 trace.enabled"));
        assertEquals("受限模式锁的正是有安全默认的那 7 个键",
                without(new ArrayList<String>(LockedKeys.LOCKABLE.keySet()), "trace.enabled"), c.lockedKeys().keys());
        // 根本没有企业策略文件的环境不受影响：照旧没有锁定
        Fixture bare = new Fixture();
        bare.project("team.enabled=true");
        assertFalse(bare.config().lockedKeys().restricted());
        assertTrue(bare.config().teamEnabled());
    }

    private static List<String> without(List<String> keys, String drop) {
        List<String> out = new ArrayList<String>(keys);
        out.remove(drop);
        return out;
    }

    @Test public void theDeclarationAcceptsCommaSeparatedTextAndNothingIsLockedBeforeTheChainIsAttached()
            throws Exception {
        Fixture f = new Fixture();
        f.enterprise(LOCK + "=team.enabled, lsp.enabled", "team.enabled=false", "lsp.enabled=true");
        assertFalse("链还没装配：没有任何锁定，与以前相同", Config.load(f.jar).isLocked("team.enabled"));
        Config c = f.config();
        assertTrue(c.isLocked("team.enabled") && c.isLocked("lsp.enabled"));
        assertFalse(c.teamEnabled());
        assertEquals(Arrays.asList("已锁定 team.enabled=false", "已锁定 lsp.enabled=true"), c.lockedKeys().notes());
        assertEquals(Arrays.asList("team.enabled", "lsp.enabled"), c.lockedKeys().keys());
        assertFalse(c.lockedKeys().hasProblems());
    }

    /** 界面启动最前面那一步：只记下企业锁定，不装配链——链上别的键这时不生效 */
    @Test public void theStartupLockAppliesOnlyTheLockAndLeavesTheChainOff() throws Exception {
        Fixture f = new Fixture();
        f.enterprise(LOCK + "=[\"credentials.protect\"]", "credentials.protect=true", "trace.enabled=false");
        f.project("credentials.protect=false", "trace.enabled=false");
        Config c = Config.load(f.jar);
        c.lockTo(f.chain(null));
        assertNull(c.settingsChain());
        assertTrue("锁定键在读配置文件之前就认", c.credentialsProtect());
        assertTrue("没锁定的键：链没装配，仍是出厂值", c.traceEnabled());
        assertNull(new FeatureFlags(c).ignoredFor("credentials.protect"));   // 链没装配，列不出被忽略的层
        if (!SettingsChain.enterprisePolicyPresent()) {      // 本机没有企业策略文件时：这一步什么都不变
            c.applyEnterpriseLock();
            assertTrue(c.credentialsProtect());
        }
    }

    /** 说明与键清单：doctor、/config、SDK 的 get_settings、命令行标准错误给人看的都是这两样 */
    @Test public void notesAndKeysListExactlyWhatIsLocked() throws Exception {
        Fixture f = new Fixture();
        f.enterprise(LOCK + "=[\"team.enabled\"]", "team.enabled=false");
        Config c = f.config();
        assertEquals(Collections.singletonList("已锁定 team.enabled=false"), c.lockedKeys().notes());
        assertEquals(Collections.singletonList("team.enabled"), c.lockedKeys().keys());
    }
}
