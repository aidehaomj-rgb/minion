package com.minion.core.plugins;

import com.google.gson.JsonObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP17：插件 API 契约的规则本身（{@link PluginApiContract}，宿主版本由测试给）——
 * {@code minionVersion} 认版本号和约束、预发布按语义化版本比先后、不满足时的建议分清「宿主太旧」还是「宿主太新」；
 * {@code apiVersion} 只认这个宿主实现的那一代；不认识的字段对声明了 {@code apiVersion} 的包是错误、对旧包只是提醒；
 * {@code lspServers} / {@code statusLine} 按不支持拒绝。
 */
public class PluginApiContractRulesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String NEEDS_NEWER = "：换新一点的 minion，或装这个插件的旧版本";
    private static final String NEEDS_OLDER = "：换旧一点的 minion，或装这个插件的新版本";
    private static final String NEEDS_OTHER = "：换一个版本合适的 minion，或装这个插件的别的版本";

    private PluginManifest manifest(String body) throws Exception {
        Path dir = tmp.newFolder("p" + System.nanoTime()).toPath();
        Files.createDirectories(dir.resolve(".minion-plugin"));
        Files.write(dir.resolve(".minion-plugin/plugin.json"),
                ("{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"d\"" + body + "}").getBytes(StandardCharsets.UTF_8));
        return PluginManifest.load(dir);
    }

    /** 契约检查不许抛异常：写错的 manifest 要报成一条原因，不是炸掉安装——抛了也在这里以断言失败报出来 */
    private static String problems(PluginManifest m, String hostVersion) {
        try {
            return String.join(" | ", PluginApiContract.problems(m, hostVersion));
        } catch (RuntimeException e) {
            throw new AssertionError("契约检查不该抛异常（写错的 manifest 要报成一条原因）: " + e, e);
        }
    }

    /** minionVersion 写成 jsonValue（一段 JSON：带引号的字符串、数字、true、[]……） */
    private String withMinionVersion(String jsonValue) throws Exception {
        return problems(manifest(",\"minionVersion\":" + jsonValue), "2.4.25");
    }

    private String wanting(String requirement, String hostVersion) throws Exception {
        return problems(manifest(",\"minionVersion\":\"" + requirement + "\""), hostVersion);
    }

    private static String refused(String requirement, String advice) {
        return "[plugin.host-version] 插件 demo 要 minion " + requirement + "，这里是 2.4.25" + advice;
    }

    @Test public void minionVersionTakesAVersionOrAConstraint() throws Exception {
        String[] satisfied = {"*", "x", "2.4.25", "=2.4.25", "2.x", "2.4.x", "2.4.*", "^2.4.0", "~2.4.0", "~2.4",
                ">=2.4.0 <3", ">=2.4.25", ">= 2.4.25", ">=2.4 || <1"};
        for (String ok : satisfied) assertEquals("要 " + ok + "：2.4.25 应当满足", "", wanting(ok, "2.4.25"));
        for (String no : new String[]{"2.4.26", "2.5", "3", "^2.5.0", "~2.5.0", ">=2.5.0", ">2.4.25", ">=2.5 <3"})
            assertEquals("要 " + no + "：下限比这个宿主新", refused(no, NEEDS_NEWER), wanting(no, "2.4.25"));
        for (String no : new String[]{"2.4.24", "2.4", "2"})
            assertEquals("要 " + no + "：这个宿主比它要的新", refused(no, NEEDS_OLDER), wanting(no, "2.4.25"));
        for (String no : new String[]{"2.5.x", "3.x"})
            assertEquals("要 " + no + "：只有范围写法，看不出上下限，说居中的那一句", refused(no, NEEDS_OTHER), wanting(no, "2.4.25"));
        assertEquals("不写就没有这一条", "", problems(manifest(""), "2.4.25"));
        assertEquals("写成 null 等于没声明", "", problems(manifest(",\"minionVersion\":null"), "2.4.25"));
    }

    @Test public void theAdviceSaysWhetherTheHostIsTooOldOrTooNew() throws Exception {
        assertEquals("上限已经过了：这个宿主太新", refused("<=2.4.24", NEEDS_OLDER), wanting("<=2.4.24", "2.4.25"));
        assertEquals("正好卡在严格的上限上：也算太新", refused("<2.4.25", NEEDS_OLDER), wanting("<2.4.25", "2.4.25"));
        assertEquals(refused("<2.4", NEEDS_OLDER), wanting("<2.4", "2.4.25"));
        assertEquals("同一段里下限不比上限低：说约束本身不对",
                refused(">=3 <=2", "：这个版本约束没有哪个 minion 版本满足（下限不比上限低），请插件作者改正"), wanting(">=3 <=2", "2.4.25"));
        assertEquals("宿主正落在 || 隔开的两段之间：说居中的那一句", refused(">=2.5 || <2", NEEDS_OTHER), wanting(">=2.5 || <2", "2.4.25"));
        assertEquals("宿主报的版本不成样子：照样报一条，不抛异常",
                "[plugin.host-version] 插件 demo 要 minion ^2.4.0，这里的 minion 报自己的版本是 dev（不是版本号），没法比：换一个正式发布的 minion",
                wanting("^2.4.0", "dev"));
        assertEquals("宿主版本是 null 也一样",
                "[plugin.host-version] 插件 demo 要 minion ^2.4.0，这里的 minion 报自己的版本是 null（不是版本号），没法比：换一个正式发布的 minion",
                wanting("^2.4.0", null));
    }

    @Test public void aMinionVersionThatIsNotAVersionOrAConstraintIsAManifestError() throws Exception {
        for (String bad : new String[]{"\"abc\"", "\"latest\"", "\"\"", "\"  \"", "\"2.4.x.1\"", "\"^\"", "\"x.2\"", "\">=x\"",
                "\"~2.x\"", "\">=\"", "\"2.4..25\"", "\"1.2.3.4\"", "true", "[]", "{}"})
            assertEquals("minionVersion 写 " + bad, "[plugin.manifest] minionVersion 须是版本号或版本约束（如 2.4.25、^2.4.0、>=2.4.25 <3），现在是: "
                            + bad, withMinionVersion(bad));
        assertEquals("数字写法按文本算：是个真的版本号，只是这个 minion 太旧", refused("123", NEEDS_NEWER), withMinionVersion("123"));
    }

    @Test public void preReleasesAreOrderedLikeSemVer() throws Exception {
        assertEquals("", wanting(">=2.5.0-rc.1", "2.5.0-rc.2"));
        assertEquals("", wanting("^2.5.0-rc.1", "2.5.0-rc.2"));
        assertEquals("", wanting(">=2.5.0-rc.1", "2.5.0"));
        assertTrue("预发布按先后比", wanting(">=2.5.0-rc.3", "2.5.0-rc.2").startsWith("[plugin.host-version]"));
        assertTrue("正式版比预发布新：要正式版的插件不能装在预发布上", wanting(">=2.5.0", "2.5.0-rc.2").startsWith("[plugin.host-version]"));
        assertTrue("光写版本号是精确匹配：差一个预发布段也不行", wanting("2.5.0-rc.1", "2.5.0-rc.2").startsWith("[plugin.host-version]"));
        assertEquals("构建信息不参与比较", "", wanting("2.4.25+build.7", "2.4.25"));
    }

    @Test public void apiVersionMustBeTheGenerationThisHostImplements() throws Exception {
        for (String ok : new String[]{"\"1\"", "1", "\"1.0\"", "\"1.0.0\"", "\" 1 \""})
            assertEquals("apiVersion 写 " + ok + "：和 1 是同一代", "", problems(manifest(",\"apiVersion\":" + ok), "2.4.25"));
        for (String newer : new String[]{"\"2\"", "\"1.1\""})
            assertEquals("apiVersion 写 " + newer + "：要更新的宿主",
                    "[plugin.api-version] 插件 demo 按 minion 插件 API " + newer.replace("\"", "") + " 写的，这个 minion 实现的是 API 1" + NEEDS_NEWER,
                    problems(manifest(",\"apiVersion\":" + newer), "2.4.25"));
        assertEquals("apiVersion 写 0：要更旧的宿主",
                "[plugin.api-version] 插件 demo 按 minion 插件 API 0 写的，这个 minion 实现的是 API 1" + NEEDS_OLDER,
                problems(manifest(",\"apiVersion\":\"0\""), "2.4.25"));
        for (String bad : new String[]{"true", "[]", "{}", "\"\"", "\"v1\"", "\"latest\"", "\"1.x\""})
            assertTrue("apiVersion 写 " + bad, problems(manifest(",\"apiVersion\":" + bad), "2.4.25")
                    .startsWith("[plugin.api-version] apiVersion 须是一个版本号（如 \"1\"），现在是: "));
        assertEquals("不写 = 旧包，按 API 1 对待，不算错", "", problems(manifest(""), "2.4.25"));
        assertEquals("写成 null 也等于没声明", "", problems(manifest(",\"apiVersion\":null"), "2.4.25"));
    }

    @Test public void unknownFieldsAreErrorsForVersionedPluginsAndOnlyNotesForLegacyOnes() throws Exception {
        PluginManifest legacy = manifest(",\"zzz\":true,\"frobnicate\":{\"x\":1}");
        assertEquals("旧包：不算不合格", "", problems(legacy, "2.4.25"));
        assertEquals(1, PluginApiContract.notes(legacy).size());
        assertTrue(PluginApiContract.notes(legacy).get(0), PluginApiContract.notes(legacy).get(0).equals(
                "插件 demo 的 manifest 里有这个 minion 不认识的字段: frobnicate、zzz"
                        + "（没有声明 apiVersion，按旧包只提醒；声明 apiVersion \"1\" 之后这就是错误）"));
        assertEquals("apiVersion 写成 null 的也算旧包", 1, PluginApiContract.notes(manifest(",\"apiVersion\":null,\"zzz\":1")).size());

        PluginManifest versioned = manifest(",\"apiVersion\":\"1\",\"frobnicate\":true");
        assertEquals("声明了 apiVersion：不认识的字段就是错误",
                "[plugin.unknown-field] 插件 demo 声明了 apiVersion，manifest 里却有这个 minion 不认识的字段: frobnicate"
                        + "（插件 API 1 认识的字段: apiVersion、author、dependencies、description、homepage、integrity、keywords、license、"
                        + "lspServers、mcpServers、minionVersion、name、permissions、pluginData、repository、statusLine、userConfig、version）",
                problems(versioned, "2.4.25"));
        assertTrue("声明了 apiVersion 就不再只是提醒", PluginApiContract.notes(versioned).isEmpty());

        assertEquals("元数据类的字段只认、不用", "", problems(manifest(
                ",\"apiVersion\":\"1\",\"author\":\"a\",\"homepage\":\"h\",\"repository\":\"r\",\"license\":\"MIT\",\"keywords\":[\"k\"]"), "2.4.25"));
        assertTrue(PluginApiContract.notes(manifest(",\"author\":\"a\",\"keywords\":[]")).isEmpty());
    }

    @Test public void lspServersAndStatusLineAreReportedAsUnsupported() throws Exception {
        List<String> problems = PluginApiContract.problems(
                manifest(",\"lspServers\":{\"java\":\"jdtls\",\"python\":\"pyright\"},\"statusLine\":\"echo hi\""), "2.4.25");
        assertEquals(2, problems.size());
        assertEquals("[plugin.unsupported] 插件 demo 声明了 lspServers（java、python）：这个 minion 没有它的执行接线，不会启动；去掉这一项再装",
                problems.get(0));
        assertEquals("[plugin.unsupported] 插件 demo 声明了 statusLine：这个 minion 没有它的执行接线，不会执行；去掉这一项再装",
                problems.get(1));
        assertEquals("[plugin.unsupported] 插件 demo 声明了 lspServers：这个 minion 没有它的执行接线，不会启动；去掉这一项再装",
                problems(manifest(",\"lspServers\":[]"), "2.4.25"));
        assertEquals("写成 null 等于没声明", "", problems(manifest(",\"lspServers\":null,\"statusLine\":null"), "2.4.25"));
    }

    @Test public void aPluginWithoutAManifestDeclaresNothingAgainstTheContract() throws Exception {
        PluginManifest inferred = PluginManifest.load(tmp.newFolder("bare").toPath());
        assertNull(inferred.raw);
        assertEquals("", problems(inferred, "2.4.25"));
        assertTrue(PluginApiContract.notes(inferred).isEmpty());
    }

    @Test public void everyProblemCarriesACode() throws Exception {
        PluginManifest everything = manifest(",\"apiVersion\":\"2\",\"minionVersion\":\"999\",\"frobnicate\":1,\"statusLine\":\"x\"");
        List<String> problems = PluginApiContract.problems(everything, "2.4.25");
        assertEquals(java.util.Arrays.asList(
                refused("999", NEEDS_NEWER),
                "[plugin.api-version] 插件 demo 按 minion 插件 API 2 写的，这个 minion 实现的是 API 1" + NEEDS_NEWER,
                "[plugin.unknown-field] 插件 demo 声明了 apiVersion，manifest 里却有这个 minion 不认识的字段: frobnicate"
                        + "（插件 API 1 认识的字段: apiVersion、author、dependencies、description、homepage、integrity、keywords、license、"
                        + "lspServers、mcpServers、minionVersion、name、permissions、pluginData、repository、statusLine、userConfig、version）",
                "[plugin.unsupported] 插件 demo 声明了 statusLine：这个 minion 没有它的执行接线，不会执行；去掉这一项再装"), problems);
        assertEquals("1", PluginApiContract.API_VERSION);
        assertEquals(18, PluginApiContract.MANIFEST_KEYS.size());
    }
}
