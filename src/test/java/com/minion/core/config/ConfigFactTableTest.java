package com.minion.core.config;

import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.*;

/**
 * 配置事实表的漂移检查（2026-12-13 WP1）：同一个键的出厂模板、离线预设、代码回落、开关目录、环境变量映射
 * 必须对得上。改了一处没改另一处，这里会红，并指出是哪个键、哪两处不一致。
 *
 * <p>已知且有意保留的分歧、只在一处出现的键，都登记在下面的表里并写明原因——没有登记的才算漂移。
 * 每次运行把事实表写到 target/config-facts.md，docs/superpowers/specs 里的配置事实表文档由它出数据。
 */
public class ConfigFactTableTest {
    private static ConfigFactScanner.Facts facts;

    /** 已知且有意保留的「代码回落 ≠ 出厂模板」：键 → 原因 */
    static final Map<String, String> KNOWN_FALLBACK_DIVERGENCE = new LinkedHashMap<String, String>();
    /** 只在代码里读取、有意不进出厂模板和开关目录的键：键 → 原因 */
    static final Map<String, String> CODE_ONLY = new LinkedHashMap<String, String>();
    /** 出厂模板里有、但不经 Config 读取的键：键 → 谁在读 */
    static final Map<String, String> NOT_READ_VIA_CONFIG = new LinkedHashMap<String, String>();
    /** 开关目录里有、不经 config.get 但确实有人消费的键：键 → 谁在读 */
    static final Map<String, String> CATALOG_CONSUMED_ELSEWHERE = new LinkedHashMap<String, String>();
    /** 必须在开关目录里的键：/config 要能回答它们现在的值和来源。hooks.disableAll 2026-12-13 审查整改接线后才进这里
     *  （接线之前进目录等于向用户承诺一个不存在的总闸）；ConfigFactScanner 能找到它的消费方，所以不在 CODE_ONLY 里 */
    static final String[] MUST_BE_IN_CATALOG = {
            "credentials.protect", "trace.enabled", "plugins.requireSignature", "team.enabled", "lsp.enabled",
            "memory.autoApproveVerified", "memory.llmRecall.enabled", "permission.engine.v2", "secret.store.v2",
            "trust.store.v2", "mcp.ssl.trustStorePassword", "hooks.disableAll"};
    /** 离线预设里写了、但对应开关没有读取点的键（设了不生效；清理预设另行决定） */
    static final Set<String> PRESET_NO_OP = new LinkedHashSet<String>(Arrays.asList(
            "bash.autoBackground", "bash.sessionEnv.enabled", "glob.ccSemantics", "hooks.enabled",
            "hooks.timeoutBehavior", "session.cleanupPeriodDays", "tools.maxConcurrency",
            "recovery.autoRetry.maxAttempts", "recovery.ticketQuery.timeoutMs"));

    static {
        String budget = "模板值是出厂值；代码回落 0（不限）只在模板里也没有这个键时才用得上（自建 jar 漏打模板）。"
                + "对齐与否另行决定";
        for (String key : new String[]{"agent.child.maxTokensPerRun", "agent.run.maxChildren", "agent.run.maxManualRetries",
                "agent.run.maxRequests", "agent.run.maxTokens", "agent.run.maxWallMillis"})
            KNOWN_FALLBACK_DIVERGENCE.put(key, budget);

        CODE_ONLY.put("agent.child.roundLimit", "子 Agent 轮次上限（夹 1..1000）");
        CODE_ONLY.put("attribution.commit", "提交归因");
        CODE_ONLY.put("bash.readonlyCommands", "Bash 工具的只读命令清单");
        CODE_ONLY.put("gd.converter.args", "国产 Office 转换器的参数（设置页）");
        CODE_ONLY.put("gd.converter.format", "国产 Office 转换器的格式（设置页）");
        CODE_ONLY.put("gd.converter.path", "国产 Office 转换器的路径（设置页）");
        for (String key : new String[]{"model.compressThreshold", "model.maxContextTokens", "model.maxOutputTokens",
                "model.name", "model.provider", "model.reasoningEffort", "model.thinking", "model.url"})
            CODE_ONLY.put(key, "无界面进程（-p / eval）的模型兜底配置与 --config 覆盖项：model.json 没有带密钥的模型时才读");
        CODE_ONLY.put("model.key", "同上；是秘密，可以来自 config.properties 或 MINION_MODEL_KEY，不进任何展示");
        CODE_ONLY.put("notify.traySound", "托盘通知声音");
        CODE_ONLY.put("output.style", "settings.json 的 outputStyle 映射到它");
        CODE_ONLY.put("retry.baseMs", "retry.profile=cc 时的退避起点");
        CODE_ONLY.put("retry.capMs", "retry.profile=cc 时的退避上限");
        CODE_ONLY.put("retry.max", "retry.profile=cc 时的最大重试次数");
        CODE_ONLY.put("team.lease.heartbeatMs", "团队执行租约心跳");
        CODE_ONLY.put("team.lease.ttlMs", "团队执行租约有效期");
        CODE_ONLY.put("tools.webfetch.intranet.allowlist", "内网站点白名单，配合 tools.webfetch.intranet.enabled");
        CODE_ONLY.put("ui.taskStrip.expanded", "任务条展开状态（界面自己持久化）");
        CODE_ONLY.put("llm.escalatedMaxTokens", "输出截断后升档的目标上限");
        CODE_ONLY.put("llm.maxContinueRecovery", "输出截断后的续写次数上限");
        CODE_ONLY.put("memory.dream.minHours", "空闲整理的最小间隔小时数");
        CODE_ONLY.put("microcompact.idleMinutes", "microcompact 的闲置阈值分钟数");
        CODE_ONLY.put("toolResults.budget.chars", "工具结果预算的字符数，配合 toolResults.budget.enabled");

        NOT_READ_VIA_CONFIG.put("boot.console", "启动器 Boot 在 Config 之前直接读 jar 同目录的 config.properties");
        for (String key : new String[]{"boot.heap.minMB", "boot.heap.maxMB", "boot.metaspace.maxMB",
                "boot.oom.heapDump", "boot.oom.exit"})
            NOT_READ_VIA_CONFIG.put(key, "JdkResolver 直接读（Boot 在 Config 之前运行，选 JVM 参数时还拿不到 Config）");
        NOT_READ_VIA_CONFIG.put("agent.task.tokenBudget",
                "没有任何代码读它（V55 起取消累计 token 上限，留在模板里只为老文档引用）；清理候选");
        NOT_READ_VIA_CONFIG.put("recovery.autoRetry.maxAttempts",
                "预留未接线键（UNWIRED）：生产只做账本观测/宿主事实/人工核对，不自动重试；Config getter 仅测试/预留读取");
        NOT_READ_VIA_CONFIG.put("recovery.ticketQuery.timeoutMs",
                "预留未接线键（UNWIRED）：生产不自动查票；Config getter 仅测试/预留读取，隔离测试经显式传参构造查询器");

        CATALOG_CONSUMED_ELSEWHERE.put("permissions.managedOnly",
                "RuleStore 直接解析企业策略 settings.json 的 permissions.managedOnly，只认企业层；/config 显示的值不代表它");
    }

    @BeforeClass public static void scan() throws IOException {
        facts = ConfigFactScanner.scan(ConfigFactScanner.repoRoot());
    }

    private static Map<String, String> notes() {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : KNOWN_FALLBACK_DIVERGENCE.entrySet())
            out.put(e.getKey(), "代码回落与模板不同（有意）：" + e.getValue());
        for (Map.Entry<String, String> e : CODE_ONLY.entrySet()) out.put(e.getKey(), "只在代码里：" + e.getValue());
        for (Map.Entry<String, String> e : NOT_READ_VIA_CONFIG.entrySet()) out.put(e.getKey(), e.getValue());
        for (Map.Entry<String, String> e : CATALOG_CONSUMED_ELSEWHERE.entrySet()) out.put(e.getKey(), e.getValue());
        for (String key : FeatureFlags.UNWIRED) out.put(key, "**未接线**：目录里有、实现里没有读取点");
        for (String key : PRESET_NO_OP) out.put(key, out.get(key) + "；离线预设里写了它，不生效");
        return out;
    }

    /** 开关目录里、扫描找不到消费方的键（扣除登记过的「别处消费」） */
    private static Set<String> catalogWithoutConsumer() {
        Set<String> out = new TreeSet<String>();
        for (String key : facts.catalog.keySet())
            if (!facts.consumed(key) && !CATALOG_CONSUMED_ELSEWHERE.containsKey(key)) out.add(key);
        return out;
    }

    @Test public void everyPlaceThatDefinesADefaultAgreesWithTheOthers() throws IOException {
        List<String> problems = new ArrayList<String>();
        for (String key : facts.reads.keySet())
            if (!facts.template.containsKey(key) && !facts.catalog.containsKey(key) && !CODE_ONLY.containsKey(key))
                problems.add("代码读了 " + key + "（" + facts.readers(key) + "），但出厂模板和开关目录里都没有它"
                        + "：写进 src/resource/config.properties 或开关目录，或者在 CODE_ONLY 里登记原因");
        for (String key : facts.template.keySet())
            if (!facts.consumed(key) && !NOT_READ_VIA_CONFIG.containsKey(key))
                problems.add("出厂模板里有 " + key + "=" + facts.template.get(key) + "，但没有任何代码消费它"
                        + "：删掉它，或者在 NOT_READ_VIA_CONFIG 里登记谁在读");
        for (String key : facts.allKeys()) {
            String template = facts.template.get(key), fallback = facts.accessorFallback(key);
            FeatureFlags.Flag flag = facts.catalog.get(key);
            String catalogDefault = flag == null ? null : flag.legacyDefault;
            if (template != null && fallback != null && !template.equals(fallback)
                    && !KNOWN_FALLBACK_DIVERGENCE.containsKey(key))
                problems.add(key + "：出厂模板是 " + template + "，Config 取值器的代码回落是 " + fallback);
            if (template != null && catalogDefault != null && !template.equals(catalogDefault))
                problems.add(key + "：出厂模板是 " + template + "，开关目录的默认值是 " + catalogDefault);
            if (template == null && catalogDefault != null && fallback != null && !catalogDefault.equals(fallback))
                problems.add(key + "：开关目录的默认值是 " + catalogDefault + "，代码回落是 " + fallback);
        }
        for (String key : facts.preset.keySet())
            if (!facts.template.containsKey(key) && !facts.catalog.containsKey(key) && !facts.read(key)
                    && !facts.prefixConsumed(key))
                problems.add("离线预设里有 " + key + "，但出厂模板、开关目录和代码里都没有它");
        for (Map.Entry<String, String> e : facts.env.entrySet())
            if (!facts.consumed(e.getKey()) && !FeatureFlags.UNWIRED.contains(e.getKey()))
                problems.add("环境变量 " + e.getValue() + " 映射到 " + e.getKey() + "，但没有任何代码消费这个键");
        for (String key : MUST_BE_IN_CATALOG)
            if (!facts.catalog.containsKey(key)) problems.add(key + " 必须在开关目录里（/config 要能显示它的值和来源）");

        Path out = Paths.get("target/config-facts.md");
        Files.createDirectories(out.getParent());
        Files.write(out, ConfigFactScanner.render(facts, notes()).getBytes(StandardCharsets.UTF_8));
        assertTrue(String.join("\n", problems), problems.isEmpty());
    }

    /** 目录里没有读取点的开关要与 FeatureFlags.UNWIRED 一字不差：新加的假开关、接了线忘删的，都在这里现形 */
    @Test public void switchesWithoutAReaderAreDeclaredAsUnwired() {
        assertEquals("开关目录里没有消费方的键，与 FeatureFlags.UNWIRED 不一致",
                FeatureFlags.UNWIRED, catalogWithoutConsumer());
        for (String key : FeatureFlags.UNWIRED) assertTrue("UNWIRED 里只能放目录里有的键: " + key, facts.catalog.containsKey(key));
        Set<String> presetNoOp = new TreeSet<String>();
        for (String key : facts.preset.keySet()) if (FeatureFlags.UNWIRED.contains(key)) presetNoOp.add(key);
        assertEquals("离线预设里写了没有读取点的开关", PRESET_NO_OP, presetNoOp);
    }

    @Test public void offlinePresetKeepsEverySecuritySwitchOn() {
        for (String key : new String[]{"permission.engine.v2", "bash.analyzer.enabled", "secret.store.v2",
                "credentials.protect", "ssh.strictHostKey", "trust.store.v2"})
            assertEquals("离线预设里的 " + key + " 不能低于出厂值", "true", facts.preset.get(key));
        for (Map.Entry<String, String> e : facts.preset.entrySet()) {
            FeatureFlags.Flag flag = facts.catalog.get(e.getKey());
            if (flag == null || !"true".equals(flag.legacyDefault) && !"false".equals(flag.legacyDefault)) continue;
            assertTrue("离线预设里的 " + e.getKey() + " 应是 true/false：" + e.getValue(),
                    "true".equals(e.getValue()) || "false".equals(e.getValue()));
        }
    }
}
