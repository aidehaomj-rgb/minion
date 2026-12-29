package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 虚拟滚动采集的循环逻辑（规格 35 A1）：不连浏览器，页面那一侧由 {@link FakeList} 扮演——一个只挂 10 个行节点、
 * 滚动时回收复用这些节点的列表。覆盖业务键去重、节点复用不串行、文字变化的记录、停滞、各项上限、完整与 partial 的判定、
 * 中途被打断、预检，以及页面脚本是不是纯 ES5。真实入口（{@code BrowserAction action=paginate}）见 {@link BrowserVirtualHarvestRealTest}。
 */
public class BrowserVirtualHarvestTest {
    private static final int POOL = 10;

    /** 假的虚拟列表：data 是全部数据，DOM 里永远只有 POOL 个节点 */
    static final class FakeList implements BrowserVirtualHarvest.PageSource {
        final List<String[]> data = new ArrayList<String[]>();
        int pos, scrolls, captures, pauses;
        /** 内容一直是开头那 10 行（页面卡住了），滚动位置却照常往下走 */
        boolean stuckContent, noChange;
        /** 第一次滚动之后容器被页面脚本挪到这一行附近（负数 = 不挪） */
        int jumpTo = -1;
        String marker = "";
        /** 列表只剩最后一屏时才给出结束标记（真实站点都是这样） */
        boolean markerAtEnd;
        int breakAt = -1;

        FakeList(int rows) { for (int i = 0; i < rows; i++) data.add(new String[]{"R" + (1000 + i), "名称" + i}); }

        @Override public JsonObject capture() throws IOException {
            if (breakAt >= 0 && captures == breakAt) throw new IOException("检测到可见登录/验证码控件，需要人工接管");
            captures++;
            JsonObject page = new JsonObject();
            page.addProperty("marker", markerAtEnd ? (pos + POOL >= data.size() ? marker : "") : marker);
            JsonArray rows = new JsonArray();
            int from = stuckContent ? 0 : pos;
            for (int i = from; i < Math.min(data.size(), from + POOL); i++) {
                JsonObject row = new JsonObject();
                row.addProperty("key", data.get(i)[0]);
                row.addProperty("text", data.get(i)[0] + " " + data.get(i)[1]);
                rows.add(row);
            }
            page.add("rows", rows);
            JsonObject scroll = new JsonObject();
            scroll.addProperty("top", pos * 20);
            scroll.addProperty("height", data.size() * 20);
            scroll.addProperty("client", POOL * 20);
            page.add("scroll", scroll);
            return page;
        }

        /** 一屏滚 8 行（留 2 行和上一批重叠，真实的虚拟列表都这样） */
        @Override public JsonObject scroll() {
            scrolls++;
            JsonObject out = new JsonObject();
            boolean moved = pos + POOL < data.size();
            int step = POOL * 20 - 40;
            out.addProperty("step", step); out.addProperty("before", pos * 20);
            if (moved && !noChange) pos = Math.min(data.size() - POOL, pos + POOL - 2);
            out.addProperty("moved", moved && !noChange);
            out.addProperty("after", pos * 20);
            if (scrolls == 1 && jumpTo >= 0) pos = jumpTo;   // 滚动之后、下一批之前，页面脚本把容器挪走了
            return out;
        }

        @Override public String probe() { return pos + "|" + data.size(); }
        @Override public void pause(int ms) { pauses += ms; }
    }

    private static BrowserVirtualHarvest.Params params(boolean keyed, int maxBatches, int maxRows, int maxChars, int maxChanged, int expected) {
        return new BrowserVirtualHarvest.Params("#scroller", "tr.row", keyed ? "td.k" : "", "", ".end", "",
                maxBatches, maxRows, maxChars, maxChanged, expected, 200, 60000);
    }

    private static BrowserVirtualHarvest.Params keyed(int expected) {
        return params(true, 20, 5000, 2000000, 200, expected);
    }

    private static String status(JsonObject report) { return report.get("status").getAsString(); }

    @Test public void nodesAreRecycledButRecordsAreCountedOnceByBusinessKey() throws Exception {
        FakeList list = new FakeList(100);
        JsonObject report = BrowserVirtualHarvest.drive(list, keyed(100)).report(false, "");
        assertEquals("passed", status(report));
        assertTrue(report.get("exhausted").getAsBoolean());
        assertEquals(100, report.get("uniqueRecords").getAsInt());
        assertEquals("business_key", report.get("identity").getAsString());
        assertEquals("R1000", report.get("firstKey").getAsString());
        assertEquals("R1099", report.get("lastKey").getAsString());
        assertTrue("每一批都只有 10 个节点，100 条记录至少要采十几批", report.get("observedBatches").getAsInt() >= 12);
        assertEquals(0, report.get("changedRecords").getAsInt());
        JsonArray records = report.getAsJsonArray("records");
        java.util.Set<String> keys = new java.util.HashSet<String>();
        for (com.google.gson.JsonElement r : records) keys.add(r.getAsJsonObject().get("key").getAsString());
        assertEquals(100, keys.size());
        JsonObject checkpoint = report.getAsJsonObject("checkpoint");
        assertEquals("passed", checkpoint.get("status").getAsString());
        assertEquals("R1000", checkpoint.get("anchorKey").getAsString());
        assertEquals(100, checkpoint.get("uniqueRecords").getAsInt());
        assertEquals(100, checkpoint.get("rowFingerprintCount").getAsInt());
    }

    @Test public void withoutABusinessKeyRecordsAreKnownByTextHashAndNeverPass() throws Exception {
        FakeList list = new FakeList(100);
        for (int i = 50; i < 60; i++) { list.data.get(i)[0] = ""; list.data.get(i)[1] = "重名"; }   // 文字相同的几行会被并成一条
        JsonObject report = BrowserVirtualHarvest.drive(list, params(false, 20, 5000, 2000000, 200, -1)).report(false, "");
        assertEquals("partial", status(report));
        assertEquals("text_hash_identity", report.get("reason").getAsString());
        assertEquals("text_hash", report.get("identity").getAsString());
        assertTrue(report.get("exhausted").getAsBoolean());
        assertEquals(91, report.get("uniqueRecords").getAsInt());
    }

    @Test public void sameKeyWithChangedTextIsAChangedRecordNotANewOne() throws Exception {
        FakeList list = new FakeList(100);
        BrowserVirtualHarvest.Harvest h = new BrowserVirtualHarvest.Harvest(keyed(-1));
        JsonObject first = list.capture();
        assertFalse(h.accept(first));
        list.data.get(3)[1] = "改过的名字";
        JsonObject again = list.capture();
        assertFalse(h.accept(again));
        assertEquals(1, h.changed);
        assertEquals(POOL, h.unique());
        assertEquals("记录保留第一次采到的文字", "R1003 名称3", h.records.get("R1003").get("text").getAsString());
    }

    @Test public void tooManyChangedRecordsStopTheHarvestAsPartial() throws Exception {
        FakeList list = new FakeList(100);
        BrowserVirtualHarvest.Harvest h = new BrowserVirtualHarvest.Harvest(params(true, 20, 5000, 2000000, 3, -1));
        assertFalse(h.accept(list.capture()));
        for (String[] row : list.data) row[1] = "变了";
        assertTrue("超过 maxChangedRecords 就停", h.accept(list.capture()));
        JsonObject report = h.report(false, "");
        assertEquals("partial", status(report));
        assertEquals("changed_record_limit", report.get("reason").getAsString());
    }

    @Test public void twoBatchesWithoutNewKeysAwayFromTheBottomIsNoProgressNotComplete() throws Exception {
        FakeList list = new FakeList(100);
        list.stuckContent = true;   // 滚得动，但内容一直是同一批（页面卡住了）
        JsonObject stuck = BrowserVirtualHarvest.drive(list, keyed(-1)).report(false, "");
        assertEquals("partial", status(stuck));
        assertEquals("no_progress", stuck.get("reason").getAsString());
        assertFalse(stuck.get("exhausted").getAsBoolean());
        assertEquals("not_proven_complete", stuck.get("coverage").getAsString());
        assertEquals(BrowserVirtualHarvest.MAX_NO_PROGRESS, stuck.getAsJsonObject("checkpoint").get("noProgressPasses").getAsInt());

        // 度量说下面还有、却滚不动（异步列表还没加载出来）：同样不算到了下界
        FakeList frozen = new FakeList(100);
        frozen.noChange = true;
        JsonObject report = BrowserVirtualHarvest.drive(frozen, keyed(-1)).report(false, "");
        assertEquals("partial", status(report));
        assertEquals("no_progress", report.get("reason").getAsString());
        assertFalse(report.get("exhausted").getAsBoolean());
        assertEquals("not_proven_complete", report.get("coverage").getAsString());
    }

    @Test public void batchesRowsAndCharsAreAllBounded() throws Exception {
        FakeList longList = new FakeList(1000);
        JsonObject byBatches = BrowserVirtualHarvest.drive(longList, params(true, 3, 5000, 2000000, 200, -1)).report(false, "");
        assertEquals("max_batches", byBatches.get("reason").getAsString());
        assertEquals(3, byBatches.get("observedBatches").getAsInt());
        assertEquals("partial", status(byBatches));

        JsonObject byRows = BrowserVirtualHarvest.drive(new FakeList(1000), params(true, 100, 25, 2000000, 200, -1)).report(false, "");
        assertEquals("max_rows", byRows.get("reason").getAsString());
        assertEquals(25, byRows.get("uniqueRecords").getAsInt());

        JsonObject byChars = BrowserVirtualHarvest.drive(new FakeList(1000), params(true, 100, 5000, 60, 200, -1)).report(false, "");
        assertEquals("max_chars", byChars.get("reason").getAsString());
        assertTrue(byChars.get("uniqueRecords").getAsInt() < POOL);
    }

    @Test public void anEndMarkerClosesTheHarvest() throws Exception {
        FakeList list = new FakeList(10);
        list.marker = "没有更多了";
        list.markerAtEnd = true;
        JsonObject report = BrowserVirtualHarvest.drive(list, keyed(10)).report(false, "");
        assertEquals("passed", status(report));
        assertTrue(report.get("exhausted").getAsBoolean());
        assertEquals(10, report.get("uniqueRecords").getAsInt());
        assertEquals(1, report.get("observedBatches").getAsInt());

        // 标记先出来了、列表却还在往上长：标记本身不是采完的证据，照样滚到下界、把每一条都采到
        FakeList growing = new FakeList(100);
        growing.marker = "没有更多了";
        JsonObject full = BrowserVirtualHarvest.drive(growing, keyed(100)).report(false, "");
        assertEquals("passed", status(full));
        assertEquals(100, full.get("uniqueRecords").getAsInt());
        assertTrue(full.get("observedBatches").getAsInt() >= 12);
    }

    @Test public void aContainerThatThePageMovesElsewhereIsNotComplete() throws Exception {
        // 没滚满一步 = 到下界被截住；比请求的远、或者往回退 = 页面自己挪的
        assertFalse(BrowserVirtualHarvest.movedElsewhere(scroll(144, 3744, 3860)));
        assertTrue(BrowserVirtualHarvest.movedElsewhere(scroll(144, 144, 1124)));
        assertTrue(BrowserVirtualHarvest.movedElsewhere(scroll(144, 900, 0)));
        assertFalse(BrowserVirtualHarvest.movedElsewhere(new JsonObject()));

        FakeList list = new FakeList(100);
        list.jumpTo = 60;   // 第一次滚动之后容器被页面脚本挪到第 60 行附近
        JsonObject report = BrowserVirtualHarvest.drive(list, keyed(-1)).report(false, "");
        assertEquals("partial", status(report));
        assertEquals("container_moved", report.get("reason").getAsString());
        assertFalse(report.get("exhausted").getAsBoolean());
        assertTrue("被跳过的行不在结论里", report.get("uniqueRecords").getAsInt() < 100);
    }

    private static JsonObject scroll(int step, int before, int after) {
        JsonObject out = new JsonObject();
        out.addProperty("step", step); out.addProperty("before", before); out.addProperty("after", after);
        out.addProperty("moved", after > before + 1);
        return out;
    }

    @Test public void recordCountIsCheckedWhenExpectedRecordsIsGiven() throws Exception {
        JsonObject report = BrowserVirtualHarvest.drive(new FakeList(100), keyed(120)).report(false, "");
        assertEquals("failed", status(report));
        assertEquals("record_count_mismatch", report.get("reason").getAsString());
        assertEquals(100, report.get("uniqueRecords").getAsInt());
    }

    @Test public void aRowWithoutKeyFailsTheHarvest() throws Exception {
        FakeList list = new FakeList(40);
        list.data.get(7)[0] = "";
        JsonObject report = BrowserVirtualHarvest.drive(list, keyed(-1)).report(false, "");
        assertEquals("failed", status(report));
        assertEquals("missing_unique_key", report.get("reason").getAsString());
    }

    @Test public void aContainerThatCannotScrollIsNeverCalledComplete() throws Exception {
        BrowserVirtualHarvest.Harvest h = new BrowserVirtualHarvest.Harvest(keyed(-1));
        JsonObject page = new JsonObject();
        page.add("rows", new JsonArray());
        JsonObject scroll = new JsonObject();
        scroll.addProperty("top", 0); scroll.addProperty("height", 200); scroll.addProperty("client", 200);
        page.add("scroll", scroll);
        assertFalse(h.accept(page));
        assertFalse(BrowserVirtualHarvest.Harvest.scrollable(page));
        JsonObject report = h.report(false, "");
        assertEquals("failed", status(report));
    }

    @Test public void beingInterruptedKeepsWhatWasCollectedAsPartial() throws Exception {
        FakeList list = new FakeList(100);
        list.breakAt = 2;
        JsonObject report = BrowserVirtualHarvest.driveWithInterruption(list, keyed(-1));
        assertEquals("partial", status(report));
        assertEquals("interrupted", report.get("reason").getAsString());
        assertEquals(POOL * 2 - 2, report.get("uniqueRecords").getAsInt());
        assertEquals("停下之后不再滚动", 2, list.scrolls);
    }

    @Test public void failingBeforeTheFirstBatchSurfacesTheOriginalError() throws Exception {
        FakeList list = new FakeList(100);
        list.breakAt = 0;
        try { BrowserVirtualHarvest.driveWithInterruption(list, keyed(-1)); fail("第一批都没采到，应该抛出原始错误"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("人工接管")); }
    }

    @Test public void pageScriptsStayEs5() {
        for (String script : new String[]{
                BrowserVirtualHarvest.captureScript(keyed(-1)), BrowserVirtualHarvest.captureScript(params(false, 1, 1, 1, 1, -1)),
                BrowserVirtualHarvest.scrollScript(keyed(-1)), BrowserVirtualHarvest.probeScript(keyed(-1))})
            assertFalse(script, java.util.regex.Pattern.compile("(?<![A-Za-z0-9_$.])(let|const|class)\\s|=>|`").matcher(script).find());
    }

    @Test public void batchPrecheckRecognisesTheVirtualPath() {
        JsonObject bad = new JsonObject(); bad.addProperty("action", "paginate"); bad.addProperty("selector", "#scroller"); bad.addProperty("virtualScroll", true);
        JsonObject good = new JsonObject(); good.addProperty("action", "paginate"); good.addProperty("selector", "#scroller"); good.addProperty("virtualScroll", true); good.addProperty("rowSelector", "tr.row");
        BrowserFlow flow = new BrowserFlow(); flow.id = "batch"; flow.name = "虚拟滚动";
        flow.steps.add(bad); flow.steps.add(good);
        List<String[]> problems = BrowserFlowRunner.precheckProblems(flow);
        assertEquals(1, problems.size());
        assertEquals("1", problems.get(0)[0]);
        assertTrue(problems.get(0)[1], problems.get(0)[1].contains("rowSelector"));
    }

    @Test public void theSwitchIsOffByDefaultAndTravelsWithTheConfig() {
        assertFalse(new BrowserConfig().virtualScrollHarvest);
        BrowserConfig on = new BrowserConfig(); on.virtualScrollHarvest = true;
        assertTrue(on.copy().virtualScrollHarvest);
        BrowserConfig target = new BrowserConfig(); target.copyFrom(on);
        assertTrue(target.virtualScrollHarvest);
        target.copyFrom(new BrowserConfig());
        assertFalse(target.virtualScrollHarvest);
    }
}
