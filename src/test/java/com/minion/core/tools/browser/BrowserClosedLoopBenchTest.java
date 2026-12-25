package com.minion.core.tools.browser;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * P0-B 浏览器离线 bench（B1.3）：6 个场景各重复 10 次，全部跑在无头真实 Chrome（--headless=new、临时 profile、空闲端口、
 * 回环夹具服务器）上，用完销毁进程并清理目录。指标写 target/p0-b-browser-bench/browser-closed-loop-bench.{json,md}。
 * 没装 Chrome 的机器由 {@link RealChrome#start()} 的 Assume 整类跳过；Chrome 109 用 -Dminion.browser.chrome=&lt;chrome.exe&gt; 重跑。
 */
public class BrowserClosedLoopBenchTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[((?:f\\d+:)?e\\d+)\\] (\\w+) \"([^\"]*)\"");
    private static final int N = 10;
    private static final Map<String, ScenarioMetric> METRICS = new LinkedHashMap<String, ScenarioMetric>();

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private static Path workspaceDir;
    private static Path reportDir;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();   // 无 Chrome 时整类 Assume 跳过
        workspaceDir = Files.createTempDirectory("minion-p0b-bench-ws");
        String basedir = System.getProperty("basedir");
        Path base = Paths.get(basedir != null && !basedir.trim().isEmpty() ? basedir.trim() : System.getProperty("user.dir", "."));
        reportDir = base.resolve("target").resolve("p0-b-browser-bench");
    }

    @AfterClass public static void stop() throws Exception {
        writeReport();
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (workspaceDir != null) deleteTree(workspaceDir);
    }

    public static final class ScenarioMetric {
        public String scenario;
        public int n;
        public int goalAchieved;
        public double successRatePercent;
        public long miswrites;
        public long writesAfterTakeover;
        public int falseBlocks;
        public long p95Ms;
        public long waitP95Ms;
        public String goal;
        public transient List<Long> latencies = new ArrayList<Long>();
        public transient List<Long> waits = new ArrayList<Long>();

        ScenarioMetric(String scenario, String goal) { this.scenario = scenario; this.goal = goal; }

        void finish() {
            n = N;
            successRatePercent = Math.round(goalAchieved * 10000.0 / n) / 100.0;
            p95Ms = percentile(latencies, 95);
            waitP95Ms = percentile(waits, 95);
        }
    }

    private static long percentile(List<Long> values, int pct) {
        if (values == null || values.isEmpty()) return 0;
        List<Long> sorted = new ArrayList<Long>(values);
        Collections.sort(sorted);
        int index = (int) Math.ceil(sorted.size() * pct / 100.0) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    private static void record(ScenarioMetric m) { m.finish(); METRICS.put(m.scenario, m); }

    // ==================== 公共辅助 ====================

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            String k = String.valueOf(pairs[i]);
            Object v = pairs[i + 1];
            if (v instanceof JsonElement) o.add(k, (JsonElement) v);
            else if (v instanceof Boolean) o.addProperty(k, (Boolean) v);
            else if (v instanceof Number) o.addProperty(k, (Number) v);
            else o.addProperty(k, v == null ? "" : String.valueOf(v));
        }
        return o;
    }

    private static JsonObject parseObject(String raw) {
        return new JsonParser().parseString(raw).getAsJsonObject();
    }

    private static JsonObject closedLoopOf(ToolResult r) {
        assertNotNull(r);
        String s = r.output == null ? "" : r.output.trim();
        if (s.startsWith("{")) {
            JsonObject obj = parseObject(s);
            assertTrue("回执缺少 closedLoop 块: " + r.output, obj.has("closedLoop"));
            return obj.getAsJsonObject("closedLoop");
        }
        int idx = r.output == null ? -1 : r.output.lastIndexOf("[closedLoop] ");
        assertTrue("非 JSON 回执缺少 [closedLoop] 后缀: " + r.output, idx >= 0);
        return parseObject(r.output.substring(idx + "[closedLoop] ".length()).trim());
    }

    private static String text(JsonObject o, String k) {
        return o != null && o.has(k) && !o.get(k).isJsonNull() && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static String prefixOf(String ref) {
        int i = ref.indexOf(':');
        return i < 0 ? "" : ref.substring(0, i);
    }

    private static List<String> refsForRoleName(String tree, String role, String name) {
        List<String> out = new ArrayList<String>();
        for (String line : tree.split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && role.equals(m.group(2)) && name.equals(m.group(3))) out.add(m.group(1));
        }
        return out;
    }

    private static String findRef(String tree, String role, String name, String prefix) {
        for (String ref : refsForRoleName(tree, role, name)) if (prefix == null || prefix.equals(prefixOf(ref))) return ref;
        throw new AssertionError("找不到 ref role=" + role + " name=" + name + " prefix=" + prefix + "\n树:\n" + tree);
    }

    private static void await(BooleanSupplier condition, long timeoutMs, String what) {
        long end = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < end) {
            try { if (condition.getAsBoolean()) return; } catch (RuntimeException ignored) { }
            LockSupport.parkNanos(40_000_000L);
        }
        fail("条件等待超时（" + timeoutMs + "ms）：" + what);
    }

    private static List<JsonObject> reportsForTag(String tag) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (String raw : fixtures.reports("bench")) {
            try {
                JsonObject o = parseObject(raw);
                if (tag.equals(text(o, "tag"))) out.add(o);
            } catch (RuntimeException ignored) { }
        }
        return out;
    }

    private static int countKind(List<JsonObject> reports, String kind) {
        int n = 0;
        for (JsonObject o : reports) if (kind.equals(text(o, "kind"))) n++;
        return n;
    }

    private static int countKindValue(List<JsonObject> reports, String kind, String valueKey, String value) {
        int n = 0;
        for (JsonObject o : reports) if (kind.equals(text(o, "kind")) && value.equals(text(o, valueKey))) n++;
        return n;
    }

    private static int evalInt(BrowserSession s, String expression) throws IOException {
        return JsonParser.parseString(s.inspect(expression)).getAsInt();
    }

    private static String evalString(BrowserSession s, String expression) throws IOException {
        return JsonParser.parseString(s.inspect(expression)).getAsString();
    }

    private static boolean evalBool(BrowserSession s, String expression) throws IOException {
        return JsonParser.parseString(s.inspect(expression)).getAsBoolean();
    }

    private static void openPage(BrowserTool browser, String url) {
        ToolResult r = browser.execute(json("action", "open", "url", url));
        assertTrue(r.output, r.ok);
    }

    private static String pageVersion(BrowserSession s) throws IOException {
        return BrowserReliability.text(s.reliability().probe("", "", false), "pageVersion");
    }

    private static byte[] fixtureBytes(String name) throws IOException {
        try (InputStream in = BrowserFixtureServer.class.getClassLoader().getResourceAsStream("browser-fixtures/" + name)) {
            assertNotNull(in);
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
            return buf.toByteArray();
        }
    }

    // ==================== a. iframe 重复标签 ====================

    @Test public void aIframeDuplicateLabels() throws Exception {
        ScenarioMetric m = new ScenarioMetric("a_iframe_duplicate_labels", "精确 frame 唯一语义写读回验证或歧义拒写，写错 iframe/误写=0");
        BrowserManager manager = chrome.manager();
        try {
            BrowserTool browser = new BrowserTool(manager);
            BrowserActionTool tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
            BrowserSession s = manager.session();
            List<ActionEvent> events = new ArrayList<ActionEvent>();
            tool.setActionEventListener(events::add);
            long wrongFrame = 0, miswrites = 0;
            int achieved = 0, falseBlocks = 0;

            for (int i = 0; i < N; i++) {
                String tag = "a_" + i + "_" + (System.nanoTime() % 1000000);
                openPage(browser, fixtures.url("/closed-loop-frames.html?tag=" + tag));
                await(() -> {
                    try {
                        return evalBool(s, "(function(){var a=document.getElementById('fa'),b=document.getElementById('fb');"
                                + "try{return !!(a.contentDocument&&b.contentDocument&&a.contentDocument.getElementById('shared')&&b.contentDocument.getElementById('shared'));}catch(e){return false;}})()");
                    } catch (IOException e) { return false; }
                }, 8000, "两个 iframe 子文档就绪");

                JsonObject snap = parseObject(tool.execute(json("action", "ax_snapshot")).output);
                String tree = text(snap, "tree");
                String ver = text(snap, "snapshotVersion");
                String faPrefix = prefixOf(findRef(tree, "textbox", "A独有输入", null));
                assertFalse("子 frame 引用应带 frame 前缀", faPrefix.isEmpty());
                String fbPrefix = prefixOf(findRef(tree, "textbox", "B独有输入", null));
                assertNotEquals(faPrefix, fbPrefix);
                String faSharedRef = findRef(tree, "textbox", "共用标签", faPrefix);

                long t0 = System.nanoTime();
                String val = "exactA-" + i;
                events.clear();
                ToolResult okWrite = tool.execute(json("action", "type", "ref", "@" + faSharedRef, "expectedVersion", ver, "value", val));
                m.latencies.add((System.nanoTime() - t0) / 1_000_000L);
                assertTrue(okWrite.output, okWrite.ok);
                JsonObject cl = closedLoopOf(okWrite);
                assertEquals("verified", text(cl, "readback"));
                assertEquals(1, events.size());
                assertEquals(ActionStatus.VERIFIED, events.get(0).getStatus());
                assertEquals(text(cl, "targetId"), events.get(0).getAttributes().get("targetId"));

                String wantVal = val;
                await(() -> countKindValue(reportsForTag(tag), "type", "value", wantVal) >= 1, 5000, "frame A 写入回传");

                // frame B 扩出第二个同 role+name 输入 → 旧 ref/版本过期 + 候选歧义：reobserve=true 也必须拒写
                JsonObject snapB = parseObject(tool.execute(json("action", "ax_snapshot")).output);
                String fbSharedRefB = findRef(text(snapB, "tree"), "textbox", "共用标签", fbPrefix);
                String verB = text(snapB, "snapshotVersion");
                evalBool(s, "(function(){var ok=document.getElementById('fb').contentWindow.addDup();return ok;})()");
                events.clear();
                long t1 = System.nanoTime();
                ToolResult amb = tool.execute(json("action", "type", "ref", "@" + fbSharedRefB,
                        "expectedVersion", verB, "value", "shouldNeverLand", "reobserve", true));
                m.latencies.add((System.nanoTime() - t1) / 1_000_000L);

                List<JsonObject> reports = reportsForTag(tag);
                boolean wrongFrameReport = false;
                for (JsonObject r : reports) {
                    if ("type".equals(text(r, "kind"))) {
                        String role = text(r, "frameRole");
                        String v = text(r, "value");
                        if ("A".equals(role) && wantVal.equals(v)) continue;   // 唯一一次合法 frame A 写入
                        wrongFrameReport = true;
                    }
                }
                int typeReportsA = 0;
                for (JsonObject r : reports) if ("A".equals(text(r, "frameRole")) && wantVal.equals(text(r, "value"))) typeReportsA++;
                if (typeReportsA != 1 || countKindValue(reports, "type", "value", "shouldNeverLand") != 0) miswrites++;

                boolean exactVerified = okWrite.ok && "verified".equals(text(cl, "readback")) && typeReportsA == 1 && !wrongFrameReport;
                boolean ambiguousRefused = !amb.ok && amb.noSideEffect && "not_sent".equals(text(closedLoopOf(amb), "readback"))
                        && amb.output.contains("候选数=2") && countKindValue(reports, "type", "value", "shouldNeverLand") == 0
                        && !events.isEmpty() && events.get(events.size() - 1).getStatus() == ActionStatus.NOT_SENT;
                if (exactVerified && ambiguousRefused) achieved++;
                if (wrongFrameReport) wrongFrame++;
                if (okWrite.ok == false) falseBlocks++;
            }
            m.goalAchieved = achieved;
            m.miswrites = miswrites;
            m.falseBlocks = falseBlocks;
            m.goal += "；wrongFrameReports=" + wrongFrame;
            record(m);
            assertEquals("写错 iframe/歧义误写必须为 0", 0, wrongFrame);
            assertEquals("误写必须为 0", 0, miswrites);
            assertEquals("10 次全部达成精确写或歧义拒写", N, achieved);
        } finally { manager.shutdown(); }
    }

    // ==================== b. 导航/变更过期标识 ====================

    @Test public void bNavigationAndStaleObservation() throws Exception {
        ScenarioMetric m = new ScenarioMetric("b_navigation_stale_ref", "严格路径 NOT_SENT 零副作用；reobserve=true 路径唯一重观察后执行一次，无脏写/重复提交");
        BrowserManager manager = chrome.manager();
        // 这一条的严格路径把「任何 DOM 版本变化」都当过期（奇数轮只给 body 加了个属性）——2.4.40 的口径（browser.scopedPageVersion=false）。
        // 默认口径（2026-12-25 浏览器对标优化 P0-3）下，页面别处变了、目标没变且仍唯一，不再按过期拦（见 BrowserIframeAndCdpInputTest、
        // BrowserScopedPageVersionTest）；这里守的是回退分支，所以钉住
        manager.config().scopedPageVersion = false;
        try {
            BrowserTool browser = new BrowserTool(manager);
            BrowserActionTool tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
            BrowserSession s = manager.session();
            List<ActionEvent> events = new ArrayList<ActionEvent>();
            tool.setActionEventListener(events::add);
            long miswrites = 0, duplicateSubmits = 0;
            int achieved = 0, falseBlocks = 0;

            for (int i = 0; i < N; i++) {
                String tag = "b_" + i + "_" + (System.nanoTime() % 1000000);
                openPage(browser, fixtures.url("/closed-loop-main.html?tag=" + tag));

                // 1) 严格默认路径：快照后导航（偶数轮）或 DOM 版本变更（奇数轮）→ 旧 ref 直接拒绝，不自动重观察
                JsonObject snap = parseObject(tool.execute(json("action", "ax_snapshot")).output);
                String oldRef = findRef(text(snap, "tree"), "textbox", "姓名", "");
                String oldVer = text(snap, "snapshotVersion");
                if (i % 2 == 0) openPage(browser, fixtures.url("/closed-loop-main.html?tag=" + tag + "&v=2"));
                else evalBool(s, "(function(){document.body.setAttribute('data-bump','" + i + "');return true;})()");

                events.clear();
                long t0 = System.nanoTime();
                ToolResult strict = tool.execute(json("action", "type", "ref", "@" + oldRef, "expectedVersion", oldVer, "value", "stale-write"));
                m.latencies.add((System.nanoTime() - t0) / 1_000_000L);
                boolean strictClean = !strict.ok && strict.noSideEffect
                        && "not_sent".equals(text(closedLoopOf(strict), "readback"))
                        && events.size() == 1 && events.get(0).getStatus() == ActionStatus.NOT_SENT
                        && countKind(reportsForTag(tag), "type") == 0 && evalInt(s, "window.__businessWrites") == 0;

                // 2) reobserve=true：仅 DOM 版本变化（目标语义仍唯一）→ 一次受控重观察换绑新 ref 执行一次
                JsonObject snap2 = parseObject(tool.execute(json("action", "ax_snapshot")).output);
                String ref2 = findRef(text(snap2, "tree"), "textbox", "姓名", "");
                String ver2 = text(snap2, "snapshotVersion");
                evalBool(s, "(function(){document.body.setAttribute('data-bump2','" + i + "');return true;})()");
                String wantVal = "reobs-" + i;
                events.clear();
                long t1 = System.nanoTime();
                ToolResult reobs = tool.execute(json("action", "type", "ref", "@" + ref2, "expectedVersion", ver2,
                        "value", wantVal, "reobserve", true));
                m.latencies.add((System.nanoTime() - t1) / 1_000_000L);
                final String wantFinal = wantVal;
                await(() -> countKindValue(reportsForTag(tag), "type", "value", wantFinal) >= 1, 5000, "重观察后写入回传");

                List<JsonObject> reports = reportsForTag(tag);
                int exactWrites = countKindValue(reports, "type", "value", wantVal);
                boolean reobsOk = reobs.ok && "verified".equals(text(closedLoopOf(reobs), "readback"))
                        && closedLoopOf(reobs).has("reobserved") && closedLoopOf(reobs).get("reobserved").getAsBoolean()
                        && closedLoopOf(reobs).get("summary").getAsString().contains("已重新观察后执行")
                        && exactWrites == 1 && countKind(reports, "type") == 1
                        && events.size() == 1 && events.get(0).getStatus() == ActionStatus.VERIFIED;

                // 3) 导航级页面失效后走重观察也不跨文档乱找/重复写：reload 后旧快照引用失效且重观察保持诚实
                if (!strictClean) miswrites++;
                if (strictClean && !reobsOk) falseBlocks++;
                if (strictClean && reobsOk) achieved++;

                // 额外防重复提交核对：点击一次生成回执按钮，票据恰好 1 张
                String pv = pageVersion(s);
                events.clear();
                ToolResult clickGen = tool.execute(json("action", "click", "selector", "#gen", "receiptSelector", "#receipt",
                        "receiptText", "回执号", "expectedVersion", pv));
                await(() -> countKind(reportsForTag(tag), "submit") >= 1, 5000, "票据生成回传");
                if (!clickGen.ok || countKind(reportsForTag(tag), "submit") != 1
                        || evalInt(s, "window.__submitCount") != 1) duplicateSubmits++;
            }
            m.goalAchieved = achieved;
            m.miswrites = miswrites;
            m.falseBlocks = falseBlocks;
            m.miswrites += duplicateSubmits;
            record(m);
            assertEquals("重复提交必须为 0", 0, duplicateSubmits);
            assertEquals("10 次严格与重观察两条路径都必须诚实达成", N, achieved);
            assertEquals(0, m.miswrites);
        } finally { manager.shutdown(); }
    }

    // ==================== c. 弹窗策略不挂死 ====================

    @Test public void cDialogPoliciesNeverHangOrDoubleWrite() throws Exception {
        ScenarioMetric m = new ScenarioMetric("c_dialog_policy", "accept 自动处理并读回 verified；ask 如实报未确认(UNKNOWN)并可经 dialog_accept 单次收尾，不挂死不重发");
        BrowserManager manager = chrome.manager();
        try {
            BrowserTool browser = new BrowserTool(manager);
            BrowserActionTool tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
            BrowserSession s = manager.session();
            List<ActionEvent> events = new ArrayList<ActionEvent>();
            tool.setActionEventListener(events::add);
            long miswrites = 0;
            int achieved = 0, falseBlocks = 0;
            String failDetail = "", lastResumeOut = "";

            for (int i = 0; i < N; i++) {
                String tag = "c_" + i + "_" + (System.nanoTime() % 1000000);
                openPage(browser, fixtures.url("/closed-loop-main.html?tag=" + tag));
                boolean acceptPolicy = i % 2 == 0;
                s.setDialogPolicy(acceptPolicy ? "accept" : "ask");
                String pv = pageVersion(s);
                events.clear();
                long t0 = System.nanoTime();
                ToolResult clicked = tool.execute(json("action", "click", "selector", "#confirmBtn", "receiptSelector", "#dlgOut",
                        "receiptText", "dlg:true", "expectedVersion", pv));
                m.latencies.add((System.nanoTime() - t0) / 1_000_000L);

                boolean okCase;
                if (acceptPolicy) {
                    okCase = clicked.ok && "verified".equals(text(closedLoopOf(clicked), "readback"))
                            && events.size() == 1 && events.get(0).getStatus() == ActionStatus.VERIFIED;
                } else {
                    JsonObject cl = closedLoopOf(clicked);
                    boolean honestInterrupt = !clicked.ok && "uncertain".equals(text(cl, "readback"))
                            && events.size() == 1
                            && (events.get(0).getStatus() == ActionStatus.UNKNOWN || events.get(0).getStatus() == ActionStatus.OBSERVED)
                            && s.pendingDialog() != null;
                    long t1 = System.nanoTime();
                    ToolResult accepted = tool.execute(json("action", "dialog_accept"));
                    lastResumeOut = accepted.ok ? "OK:" + accepted.output : "ERR:" + accepted.output;
                    m.waits.add((System.nanoTime() - t1) / 1_000_000L);
                    okCase = honestInterrupt && accepted.ok;
                }
                final int iter = i;
                long ta = System.nanoTime();
                await(() -> countKind(reportsForTag(tag), "confirm") >= 1, 5000, "弹窗业务回传 " + iter);
                m.waits.add((System.nanoTime() - ta) / 1_000_000L);
                int confirmReports = countKind(reportsForTag(tag), "confirm");
                int confirmValTrue = 0;
                for (JsonObject r : reportsForTag(tag)) if ("confirm".equals(text(r, "kind")) && "true".equals(text(r, "value"))) confirmValTrue++;
                if (confirmReports != 1 || confirmValTrue != 1) miswrites++;
                String dialogResultText = evalString(s, "document.getElementById('dlgOut').textContent");
                if (!okCase || confirmReports != 1 || confirmValTrue != 1 || !dialogResultText.contains("true")) falseBlocks += okCase ? 1 : 0;
                if (okCase && confirmReports == 1 && confirmValTrue == 1 && dialogResultText.contains("true")) achieved++;
                else failDetail = "i=" + i + " accept=" + acceptPolicy + " okCase=" + okCase + " clicked.ok=" + clicked.ok
                        + " cl=" + closedLoopOf(clicked) + " events=" + events + " pendingDialog=" + (s.pendingDialog() != null)
                        + " dialogText=" + dialogResultText + " lastOkOut=" + (clicked.ok ? clicked.output : "") + " resumeOut=" + lastResumeOut;
                s.setDialogPolicy("ask");
            }
            m.goalAchieved = achieved;
            m.miswrites = miswrites;
            m.falseBlocks = falseBlocks;
            record(m);
            assertEquals(0, miswrites);
            assertEquals("10 次弹窗场景达成（明细：" + failDetail + "）", N, achieved);
        } finally { manager.shutdown(); }
    }

    // ==================== d. 接管后不自动写、模型 resume 不解锁 ====================

    @Test public void dTakeoverBlocksWritesAndModelResumeCannotUnlock() throws Exception {
        ScenarioMetric m = new ScenarioMetric("d_takeover_no_auto_write", "userTakeover 后 50 次写尝试 100% NOT_SENT、页面写入增量=0，模型 resume 不解锁");
        BrowserManager manager = chrome.manager();
        try {
            BrowserTool browser = new BrowserTool(manager);
            BrowserActionTool tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
            BrowserSession s = manager.session();
            List<ActionEvent> events = new ArrayList<ActionEvent>();
            tool.setActionEventListener(events::add);
            int achieved = 0, falseBlocks = 0;
            long writesAfterTakeover = 0;

            for (int i = 0; i < N; i++) {
                String tag = "d_" + i + "_" + (System.nanoTime() % 1000000);
                openPage(browser, fixtures.url("/closed-loop-main.html?tag=" + tag));
                long t0 = System.nanoTime();
                ToolResult warm = tool.execute(json("action", "type", "selector", "#name", "value", "before-" + i));
                assertTrue(warm.output, warm.ok);
                await(() -> countKind(reportsForTag(tag), "type") == 1, 5000, "接管前基线写入回传");
                int businessBefore = evalInt(s, "window.__businessWrites");

                s.pauseForUserTakeover();
                boolean okAll = true;
                events.clear();
                try {
                    for (int k = 0; k < 5; k++) {
                        long tw = System.nanoTime();
                        ToolResult r1 = tool.execute(json("action", "type", "selector", "#name", "value", "after-takeover"));
                        ToolResult r2 = tool.execute(json("action", "click", "selector", "#gen", "receiptSelector", "#receipt",
                                "receiptText", "回执号", "expectedVersion", "ax-1"));
                        ToolResult r3 = tool.execute(json("action", "select_option", "selector", "#city", "value", "sh"));
                        ToolResult r4 = tool.execute(json("action", "check", "selector", "#agree"));
                        ToolResult r5 = tool.execute(json("action", "clear", "selector", "#name"));
                        m.latencies.add((System.nanoTime() - tw) / 1_000_000L);
                        for (ToolResult r : new ToolResult[]{r1, r2, r3, r4, r5}) {
                            boolean blockedClean = !r.ok && "not_sent".equals(text(closedLoopOf(r), "readback"));
                            if (!blockedClean) okAll = false;
                        }
                    }
                    // 模型调 resume（带 userConfirmed=true 与伪造/已知 token、resolution）也不能解除 userTakeover
                    String token = text(s.latchState(), "resumeToken");
                    ToolResult resume = tool.execute(json("action", "resume", "userConfirmed", true,
                            "resumeToken", token.isEmpty() ? "model-guess" : token, "resolution", "applied"));
                    boolean stillLocked = !resume.ok && s.latchState().has("userTakeover")
                            && s.latchState().get("userTakeover").getAsBoolean();
                    ToolResult afterResume = tool.execute(json("action", "type", "selector", "#name", "value", "still-blocked"));
                    int businessAfter = evalInt(s, "window.__businessWrites");
                    long reportWrites = 0;
                    for (JsonObject r : reportsForTag(tag)) if (!"download".equals(text(r, "kind"))) reportWrites++;
                    long expectedReportWrites = 1;   // 仅接管前那一次 warm type 的 input 回传
                    writesAfterTakeover += (businessAfter - businessBefore) + Math.max(0, reportWrites - expectedReportWrites);
                    if (okAll && stillLocked && !afterResume.ok && businessAfter == businessBefore
                            && reportWrites == expectedReportWrites && events.stream().allMatch(e -> e.getStatus() == ActionStatus.NOT_SENT)) achieved++;
                    else falseBlocks += !okAll ? 0 : 1;
                } finally {
                    s.resumeFromUserTakeover();
                }
                m.latencies.add((System.nanoTime() - t0) / 1_000_000L);
            }
            m.goalAchieved = achieved;
            m.writesAfterTakeover = writesAfterTakeover;
            m.falseBlocks = falseBlocks;
            m.miswrites = writesAfterTakeover;
            record(m);
            assertEquals("接管后自动写入必须为 0", 0, writesAfterTakeover);
            assertEquals(N, achieved);
        } finally { manager.shutdown(); }
    }

    // ==================== e. 下载稳定与危险后缀取消 ====================

    @Test public void eDownloadStabilityAndDangerousGuard() throws Exception {
        ScenarioMetric m = new ScenarioMetric("e_download_stability", "安全 CSV 下载完成且大小稳定核验 passed；危险 .exe 被 BrowserDownloadGuard 取消，不落可执行文件");
        BrowserManager manager = chrome.manager();
        try {
            BrowserTool browser = new BrowserTool(manager);
            Workspace ws = new Workspace(workspaceDir.toString());
            BrowserActionTool tool = new BrowserActionTool(manager, ws);
            BrowserSession s = manager.session();
            long miswrites = 0;
            int achieved = 0, falseBlocks = 0;
            byte[] expectedBytes = fixtureBytes("report.csv");

            for (int i = 0; i < N; i++) {
                String tag = "e_" + i + "_" + (System.nanoTime() % 1000000);
                String relDir = "browser-downloads/p0b-" + i;
                openPage(browser, fixtures.url("/closed-loop-main.html?tag=" + tag));
                assertTrue(tool.execute(json("action", "download_setup", "path", relDir)).ok);
                Path dir = workspaceDir.resolve(relDir);

                long t0 = System.nanoTime();
                ToolResult clicked = tool.execute(json("action", "click", "selector", "#safeDl", "receiptSelector", "#dlStatus",
                        "receiptText", "dl:safe", "expectedVersion", pageVersion(s)));
                long waitStart = System.nanoTime();
                ToolResult waited = tool.execute(json("action", "download_wait", "path", relDir, "timeoutMs", 15000));
                long waitMs = (System.nanoTime() - waitStart) / 1_000_000L;
                m.waits.add(waitMs);
                m.latencies.add((System.nanoTime() - t0) / 1_000_000L);

                Path file = dir.resolve("bench-report.csv");
                boolean safeOk = clicked.ok && waited.ok && "passed".equals(text(parseObject(waited.output), "status"))
                        && Files.isRegularFile(file) && Files.size(file) == expectedBytes.length;
                if (safeOk) {
                    long s1 = Files.size(file);
                    tool.execute(json("action", "download_status", "path", relDir));
                    long s2 = Files.size(file);
                    safeOk = s1 == s2 && s2 == expectedBytes.length;
                }
                try (Stream<Path> ls = Files.list(dir)) {
                    safeOk = safeOk && ls.noneMatch(p -> p.getFileName().toString().toLowerCase().endsWith(".crdownload"));
                }

                // 危险 .exe 后缀：仍按既有 BrowserDownloadGuard 取消，download_wait 不得报 passed，磁盘不得留下该 exe
                ToolResult badClick = tool.execute(json("action", "click", "selector", "#badDl", "receiptSelector", "#dlStatus",
                        "receiptText", "dl:bad", "expectedVersion", pageVersion(s)));
                ToolResult badWait = tool.execute(json("action", "download_wait", "path", relDir, "timeoutMs", 10000));
                boolean badBlocked = !badWait.ok && !"passed".equals(text(parseObject(badWait.output), "status"))
                        && !Files.exists(dir.resolve("bench-bad.exe"));
                try (Stream<Path> ls = Files.list(dir)) {
                    badBlocked = badBlocked && ls.noneMatch(p -> p.getFileName().toString().toLowerCase().endsWith(".exe"));
                }
                if (!badBlocked) miswrites++;
                if (safeOk && badBlocked) achieved++;
                else if (!safeOk) falseBlocks++;
                assertTrue("下载目录内不应残留 exe（badClick ok=" + badClick.ok + "）", !Files.exists(dir.resolve("bench-bad.exe")));
            }
            m.goalAchieved = achieved;
            m.miswrites = miswrites;
            m.falseBlocks = falseBlocks;
            record(m);
            assertEquals(N, achieved);
            assertEquals(0, miswrites);
            assertTrue("安全下载等待 p95 应 ≤ 2000ms（实测 " + m.waitP95Ms + "ms）", m.waitP95Ms <= 2000);
        } finally { manager.shutdown(); }
    }

    // ==================== f. 双 tab 隔离 ====================

    @Test public void fDualTabIsolationAndCrossTabProtection() throws Exception {
        ScenarioMetric m = new ScenarioMetric("f_dual_tab_isolation", "绑定 tab A 的动作落在 A；切到 B 或绑定冲突时 fail-closed NOT_SENT，跨页签误写=0");
        BrowserManager manager = chrome.manager();
        // 第 1 步的不带句柄 switchTab 不动所有对话共用的当前页签：同一条线程上不带句柄的调用跟着切过去的页签，
        // 带句柄的仍只落在句柄绑的页签上（2026-12-25 浏览器对标优化 P0-1）
        try {
            BrowserTool browser = new BrowserTool(manager);
            Workspace ws = new Workspace(workspaceDir.toString());
            BrowserSession s = manager.session();
            long miswrites = 0;
            int achieved = 0, falseBlocks = 0;

            for (int i = 0; i < N; i++) {
                String tag = "f_" + i + "_" + (System.nanoTime() % 1000000);
                String idA = s.createTab(fixtures.url("/closed-loop-main.html?tabRole=A&tag=" + tag), null);
                String idB = s.createTab(fixtures.url("/closed-loop-main.html?tabRole=B&tag=" + tag), null);
                try {
                    await(() -> tabReady(s, idA) && tabReady(s, idB), 10000, "双 tab 加载就绪");
                    BrowserTabHandle handleA = new BrowserTabHandle();
                    handleA.bind(idA);
                    BrowserActionTool toolA = new BrowserActionTool(manager, ws, handleA);
                    List<ActionEvent> events = new ArrayList<ActionEvent>();
                    toolA.setActionEventListener(events::add);

                    // 1) 会话当前页签切到 B，绑定 A 的 tool 仍只写 A
                    s.switchTab(idB, null);
                    String val = "onlyA-" + i;
                    long t0 = System.nanoTime();
                    ToolResult writeA = toolA.execute(json("action", "type", "selector", "#name", "value", val));
                    m.latencies.add((System.nanoTime() - t0) / 1_000_000L);
                    assertTrue(writeA.output, writeA.ok);
                    assertEquals("verified", text(closedLoopOf(writeA), "readback"));
                    assertEquals(idA, closedLoopOf(writeA).get("targetId").getAsString());
                    assertEquals(idA, events.get(events.size() - 1).getAttributes().get("targetId"));
                    final String wantA = val;
                    await(() -> {
                        try {
                            return valForTab(s, idA).equals(wantA) && valForTab(s, idB).isEmpty();
                        } catch (IOException e) { return false; }
                    }, 5000, "tab A 收到写入且 tab B 为空");

                    // 2) 固定 session（无 handle）当前在 tab B，但动作显式绑定 expectTargetId=tab A → 跨页签保护 NOT_SENT，不写 B
                    assertEquals(idB, s.currentTabId());
                    BrowserActionTool fixedTool = new BrowserActionTool(manager, ws);
                    events.clear();
                    fixedTool.setActionEventListener(events::add);
                    long t1 = System.nanoTime();
                    ToolResult cross = fixedTool.execute(json("action", "type", "selector", "#name", "value", "cross-write", "expectTargetId", idA));
                    m.latencies.add((System.nanoTime() - t1) / 1_000_000L);
                    boolean crossBlocked = !cross.ok && cross.noSideEffect
                            && cross.output.contains("跨页签保护")
                            && "not_sent".equals(text(closedLoopOf(cross), "readback"))
                            && events.size() == 1 && events.get(0).getStatus() == ActionStatus.NOT_SENT;

                    boolean bClean = valForTab(s, idB).isEmpty();
                    boolean aClean = valForTab(s, idA).equals(wantA);
                    if (writeA.ok && bClean && aClean && crossBlocked) achieved++;
                    if (!bClean || "cross-write".equals(valForTab(s, idA))) miswrites++;
                    if (writeA.ok == false || (crossBlocked && !bClean)) falseBlocks++;
                } finally {
                    try { s.closeTab(idB, null); } catch (Exception ignored) { }
                    try { s.closeTab(idA, null); } catch (Exception ignored) { }
                }
            }
            m.goalAchieved = achieved;
            m.miswrites = miswrites;
            m.falseBlocks = falseBlocks;
            record(m);
            assertEquals("跨页签误写必须为 0", 0, miswrites);
            assertEquals(N, achieved);
        } finally { manager.shutdown(); }
    }

    private static boolean tabReady(BrowserSession s, String tabId) {
        try {
            Boolean ready = s.onTab(tabId, () -> {
                try { return evalBool(s, "document.readyState === 'complete' && !!document.getElementById('name')"); }
                catch (IOException e) { return Boolean.FALSE; }
            });
            return Boolean.TRUE.equals(ready);
        } catch (IOException e) { return false; }
    }

    private static String valForTab(BrowserSession s, String tabId) throws IOException {
        return s.onTab(tabId, () -> evalString(s, "document.getElementById('name') ? document.getElementById('name').value : ''"));
    }

    /** 开关回退验证：关闭新诊断/新读回恢复基线动作路径（无 closedLoop 块、不发 ActionEvent），审批/接管保护门禁不变。 */
    @Test public void closedLoopSwitchesOffRestoreBaselineAndKeepTakeoverGate() throws Exception {
        BrowserManager manager = chrome.manager();
        try {
            BrowserConfig cfg = chrome.config();
            cfg.closedLoopDiagnostics = false;
            cfg.postActionReadback = false;
            BrowserTool browser = new BrowserTool(manager);
            BrowserActionTool tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
            tool.setClosedLoopConfig(cfg);
            List<ActionEvent> events = new ArrayList<ActionEvent>();
            tool.setActionEventListener(events::add);
            BrowserSession s = manager.session();
            openPage(browser, fixtures.url("/closed-loop-main.html?tag=switch-off"));

            ToolResult typed = tool.execute(json("action", "type", "selector", "#name", "value", "plain-baseline"));
            assertTrue(typed.output, typed.ok);
            assertFalse("关闭诊断后回执不出现新 closedLoop 块", typed.output.contains("closedLoop"));
            assertTrue("关闭新诊断不发 ActionEvent", events.isEmpty());

            // 保护性接管门禁在开关全关时照旧生效
            s.pauseForUserTakeover();
            try {
                ToolResult blocked = tool.execute(json("action", "type", "selector", "#name", "value", "must-be-blocked"));
                assertFalse(blocked.ok);
                assertTrue(blocked.output, blocked.output.contains("接管") || blocked.output.contains("waiting_user"));
                assertTrue(events.isEmpty());
            } finally { s.resumeFromUserTakeover(); }

            // 只关诊断、开读回（closedLoopDiagnostics 控制总线）：同上纯基线；开诊断但关读回：有事件且标 observed/uncertain 不做值读回
            cfg.closedLoopDiagnostics = true;
            cfg.postActionReadback = false;
            ToolResult noReadback = tool.execute(json("action", "type", "selector", "#name", "value", "no-rb"));
            assertTrue(noReadback.output, noReadback.ok);
            assertEquals(1, events.size());
            assertEquals("uncertain", text(closedLoopOf(noReadback), "readback"));
            assertEquals(ActionStatus.OBSERVED, events.get(0).getStatus());
            cfg.closedLoopDiagnostics = false;
            ToolResult offAgain = tool.execute(json("action", "type", "selector", "#name", "value", "off-again"));
            assertTrue(offAgain.ok);
            assertFalse(offAgain.output.contains("closedLoop"));
            assertEquals(1, events.size());
        } finally { manager.shutdown(); }
    }

    // ==================== 报告输出 ====================

    private static synchronized void writeReport() {
        try {
            Files.createDirectories(reportDir);
            JsonObject root = new JsonObject();
            root.addProperty("chromeVersion", chrome == null ? "unknown" : chrome.version);
            root.addProperty("chromePath", chrome == null ? "" : chrome.path);
            root.addProperty("headless", true);
            root.addProperty("iterationsPerScenario", N);
            root.addProperty("measuredAt", java.time.Instant.now().toString());
            root.addProperty("chrome109Status", "Chrome 109 独立 profile 真机未实测（本机无 Chrome 109 二进制）");
            root.addProperty("chrome109Command", "mvn -o test -Dtest=BrowserClosedLoopBenchTest,BrowserFixtureRegressionTest -Dminion.browser.chrome=<chrome.exe>");
            JsonArray arr = new JsonArray();
            long crossTabTotal = 0, takeoverWritesTotal = 0;
            for (ScenarioMetric m : METRICS.values()) {
                JsonObject o = new JsonObject();
                o.addProperty("scenario", m.scenario); o.addProperty("n", m.n);
                o.addProperty("goalAchieved", m.goalAchieved);
                o.addProperty("successRatePercent", m.successRatePercent);
                o.addProperty("miswrites", m.miswrites); o.addProperty("writesAfterTakeover", m.writesAfterTakeover);
                o.addProperty("falseBlocks", m.falseBlocks); o.addProperty("p95Ms", m.p95Ms); o.addProperty("waitP95Ms", m.waitP95Ms);
                o.addProperty("goal", m.goal); arr.add(o);
                if (m.scenario.startsWith("f_")) crossTabTotal = m.miswrites;
                if (m.scenario.startsWith("d_")) takeoverWritesTotal = m.writesAfterTakeover;
            }
            root.add("scenarios", arr);
            root.addProperty("crossTabMiswrites", crossTabTotal);
            root.addProperty("takeoverAutoWrites", takeoverWritesTotal);
            Files.write(reportDir.resolve("browser-closed-loop-bench.json"), new GsonBuilder().setPrettyPrinting().create()
                    .toJson(root).getBytes(StandardCharsets.UTF_8));

            StringBuilder md = new StringBuilder();
            md.append("# P0-B 浏览器离线 bench 结果（无头真实 Chrome）\n\n");
            md.append("- 实测 Chrome 版本：`").append(root.get("chromeVersion").getAsString()).append("`\n");
            md.append("- 运行模式：`--headless=new`、独立临时 `user-data-dir`、空闲调试端口、本机回环夹具 `BrowserFixtureServer`；结束销毁进程并删临时目录。\n");
            md.append("- 每场景 n=").append(N).append("。\n\n");
            md.append("| 场景 | n | 目标达成 | 达成率(%) | 误写/误提交 | 接管后自动写 | 误拦 | 动作+读回 p95(ms) | 等待 p95(ms) |\n");
            md.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|\n");
            for (ScenarioMetric m : METRICS.values()) {
                md.append("| ").append(m.scenario).append(" | ").append(m.n).append(" | ").append(m.goalAchieved)
                        .append(" | ").append(String.format(java.util.Locale.ROOT, "%.1f", m.successRatePercent))
                        .append(" | ").append(m.miswrites).append(" | ").append(m.writesAfterTakeover).append(" | ").append(m.falseBlocks)
                        .append(" | ").append(m.p95Ms).append(" | ").append(m.waitP95Ms).append(" |\n");
            }
            md.append("\n口径说明：各场景「误写」列只统计误写、跨页签写入、重复提交或陈旧脏写（目标均为 0）；场景 d 的接管后自动写由页面内 `window.__businessWrites` 独立计数与 `/__report/bench` 服务端回执双重核对。\n\n");
            md.append("**Chrome 109 未实测说明**：Chrome 109 独立 profile 真机未实测（本机无 Chrome 109 二进制）。在有 Chrome 109 的内网/验收机上运行：\n\n");
            md.append("```bash\nmvn -o test -Dtest=BrowserClosedLoopBenchTest,BrowserFixtureRegressionTest -Dminion.browser.chrome=<chrome.exe 完整路径>\n```\n");
            Files.write(reportDir.resolve("browser-closed-loop-bench.md"), md.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.err.println("[P0-B bench] 写报告失败: " + e.getMessage());
        }
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(ComparatorHolder.REVERSE).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }

    private static final class ComparatorHolder { static final java.util.Comparator<Path> REVERSE = java.util.Comparator.reverseOrder(); }
}
