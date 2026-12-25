package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;
import java.io.IOException;

import static org.junit.Assert.*;

/**
 * 观察过期按「文档代次 + 目标元素指纹」判（浏览器对标优化 P0-3，2026-12-25）。
 * 页面别处的无关变化（时钟、角标、鼠标悬停）不再让选择器动作用旧观察报 stale；
 * 换了文档（导航 / 重载）、目标自己的文字变了、不再唯一命中，仍然在发出动作之前拦下，而且是「没执行」。
 * 探针脚本和发动作前的那段核对用 JDK 8 的 Nashorn 真跑（DOM 对象是模拟的，和 BrowserDomProbeGTest 同一个办法）；
 * 动作流程用内存里的假浏览器按脚本里带的核对常量模拟。不连网络、不弹窗口。
 */
public class BrowserScopedPageVersionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FakeBrowserCdp fake;
    private FakeBrowserCdp.Page page;
    private BrowserSession session;

    @Before public void setUp() {
        fake = new FakeBrowserCdp("P1");
        page = fake.pages.get("P1");
        page.put("#submit", new FakeBrowserCdp.Element("save"));
        FakeBrowserCdp.Element receipt = new FakeBrowserCdp.Element("");
        receipt.visible = false;
        page.put("#done", receipt);
        session = fake.session();
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    private static String text(JsonObject o, String key) { return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : ""; }

    /** 模型上一次观察拿到的版本（原样当 expectedVersion 传回来） */
    private String observed() throws Exception { return text(session.pageSnapshot("#submit", ""), "pageVersion"); }

    private JsonObject click(String expectedVersion) {
        JsonObject args = json("action", "click", "selector", "#submit", "receiptSelector", "#done", "receiptText", "saved", "timeoutMs", "800");
        if (expectedVersion != null) args.addProperty("expectedVersion", expectedVersion);
        return args;
    }

    /** 拦下了：是写前预检拒绝（没执行、没副作用）、说的是 stale、一下都没点出去、没挂闩锁 */
    private void assertStaleAndNothingSent(JsonObject args, String reason) throws Exception {
        try { session.verifiedClick(args); fail("过期观察不该还能用"); }
        catch (IOException stale) {
            assertTrue(stale.getMessage(), stale instanceof BrowserSession.NotDispatched);
            assertTrue(stale.getMessage(), stale.getMessage().contains(reason));
        }
        assertEquals("动作没有发出去", 0, page.clicks.get());
        assertEquals("没挂闩锁", "ready", session.latchState().get("status").getAsString());
    }

    // ==================== 动作流程（假浏览器） ====================

    @Test public void theProbeCarriesTheDocumentEpochAndTheTargetStamp() throws Exception {
        JsonObject probe = session.pageSnapshot("#submit", "");
        String stamp = text(probe, "targetStamp");
        assertEquals(page.docEpoch(), text(probe, "docEpoch"));
        assertFalse(stamp.isEmpty());
        assertTrue("带选择器的观察，版本末尾接着目标指纹：" + probe.get("pageVersion"), text(probe, "pageVersion").endsWith("#" + stamp));
        assertEquals(BrowserReliability.documentEpoch(page.pageVersion()), page.docEpoch());
        assertEquals("从版本里取回指纹", stamp, BrowserReliability.stampOf(text(probe, "pageVersion")));
        assertFalse("不带选择器的观察没有目标指纹", text(session.pageSnapshot("", ""), "pageVersion").contains("#"));
        assertEquals("认不出版本格式时原样返回", "v1", BrowserReliability.documentEpoch("v1"));
        assertEquals("", BrowserReliability.stampOf("v1"));
    }

    @Test public void unrelatedChangesElsewhereInThePageDoNotMakeTheObservationStale() throws Exception {
        String seen = observed();
        for (int i = 0; i < 7; i++) page.rev.incrementAndGet();   // 门户时钟、角标轮询、鼠标悬停……页面别处一直在变
        page.put("#clock", new FakeBrowserCdp.Element("12:0" + page.rev.get()));
        JsonObject out = session.verifiedClick(click(seen));
        assertEquals("passed", text(out, "status"));
        assertEquals("照常点了一下", 1, page.clicks.get());
    }

    @Test public void aNewDocumentMakesTheObservationStaleBeforeAnythingIsSent() throws Exception {
        String seen = observed();
        page.navigate("http://oa.corp/next");   // 导航：地址换了，文档也换了
        page.put("#submit", new FakeBrowserCdp.Element("save"));
        assertStaleAndNothingSent(click(seen), "stale_page");
    }

    @Test public void aChangedAddressAloneMakesTheObservationStale() throws Exception {
        String seen = observed();
        page.url = "http://oa.corp/next";
        assertStaleAndNothingSent(click(seen), "stale_page");
    }

    @Test public void aTargetWhoseTextChangedMakesTheObservationStale() throws Exception {
        String seen = observed();
        page.element("#submit").text = "删除全部";
        assertStaleAndNothingSent(click(seen), "stale_page");
    }

    @Test public void aTargetThatNoLongerMatchesUniquelyIsCaughtBeforeTheClick() throws Exception {
        String seen = observed();
        page.element("#submit").matchesAtClick = 2;   // 探测的时候还唯一，发动作的时候匹配到两个
        assertStaleAndNothingSent(click(seen), "stale_target");
    }

    @Test public void aTargetThatChangesBetweenTheLastProbeAndTheClickIsCaughtInThePageScript() throws Exception {
        String seen = observed();
        page.element("#submit").textAtClick = "删除全部";
        assertStaleAndNothingSent(click(seen), "stale_target");
    }

    @Test public void aVersionObservedOnAnotherTargetStillWorksForThisOne() throws Exception {
        page.put("#save2", new FakeBrowserCdp.Element("save2"));
        String seenOnSubmit = observed();   // 观察的是 #submit
        // 拿它去点另一个目标：不算过期（文档没换；和 2.4.40 里换一个选择器还能用同一个版本一样），页面上那道核对按 #save2 自己的指纹来
        JsonObject out = session.verifiedClick(json("action", "click", "selector", "#save2", "expectedVersion", seenOnSubmit,
                "receiptSelector", "#done", "receiptText", "saved", "timeoutMs", "800"));
        assertEquals("passed", text(out, "status"));
        assertEquals(1, page.clicks.get());
    }

    @Test public void thePlainPageVersionOfAWholePageObservationStillWorks() throws Exception {
        session.pageSnapshot("#submit", "");
        String plain = text(session.pageSnapshot("", ""), "pageVersion");   // 例如 ax_snapshot 里带的那个：不带目标指纹
        page.rev.incrementAndGet();
        assertEquals("还是同一个文档：能用", "passed", text(session.verifiedClick(click(plain)), "status"));
    }

    @Test public void withTheSwitchOffTheWholeVersionStringMustStillMatch() throws Exception {
        BrowserConfig legacy = new BrowserConfig();
        legacy.scopedPageVersion = false;
        session.adoptConfig(legacy);
        String seen = observed();
        assertFalse("旧口径：版本里不接目标指纹", seen.contains("#"));
        page.rev.incrementAndGet();   // 页面任何一处变了
        try { session.verifiedClick(click(seen)); fail("旧口径下页面变了就是过期"); }
        catch (IOException stale) { assertTrue(stale.getMessage(), stale.getMessage().contains("stale_page")); }
        assertEquals(0, page.clicks.get());
    }

    // ==================== 真跑探针脚本和发动作前的那段核对（Nashorn；DOM 是模拟的） ====================

    /** 模拟的 DOM：一个页面一个按钮（#button），{@code many=true} 时匹配到两个；属性存在 attrs 里 */
    private static final String DOM = "var many=false,attrs={id:'save-button'};"
          + "function node(t){return {ownerDocument:null,isConnected:true,nodeType:1,parentElement:null,tagName:'BUTTON',innerText:t,getClientRects:function(){return [1];},"
          + "getBoundingClientRect:function(){return {left:10,top:10,width:20,height:10,right:30,bottom:20}},scrollIntoView:function(){},matches:function(){return false},"
          + "closest:function(){return null},getAttribute:function(n){return attrs[n]===undefined?'':String(attrs[n]);}};}"
          + "function doc(){var d={location:{href:'http://127.0.0.1/'},title:'demo'};"
          + "d.defaultView={innerWidth:800,innerHeight:600,Event:function(){},MutationObserver:function(){this.observe=function(){}},getComputedStyle:function(e){return {display:'block',visibility:'visible',opacity:1}}};"
          + "var a=node('save'),b=node('save2');a.ownerDocument=d;b.ownerDocument=d;d.documentElement=a;"
          + "d.querySelectorAll=function(s){return s.indexOf('input[type=password]')>=0?[]:many?[a,b]:[a]};d.elementFromPoint=function(){return a};return d;}"
          + "var document=doc();";

    private ScriptEngine engine() throws Exception {
        ScriptEngine engine = new ScriptEngineManager().getEngineByName("nashorn");
        org.junit.Assume.assumeNotNull(engine);   // 不是 JDK 8（没有 Nashorn）：这两条跳过
        engine.eval(DOM);
        return engine;
    }

    private static JsonObject run(ScriptEngine engine, String script) throws Exception {
        return JsonParser.parseString(String.valueOf(engine.eval("JSON.stringify(" + script + ")"))).getAsJsonObject();
    }

    private static JsonObject probe(ScriptEngine engine) throws Exception {
        return run(engine, BrowserReliability.script("", "#button", false, "return info;"));
    }

    @Test public void theRealProbeScriptKeepsTheEpochAndTheStampAcrossUnrelatedChanges() throws Exception {
        ScriptEngine engine = engine();
        JsonObject first = probe(engine);
        String epoch = first.get("docEpoch").getAsString(), stamp = first.get("targetStamp").getAsString(), version = first.get("pageVersion").getAsString();
        String[] versionParts = version.split("::"), epochParts = epoch.split("::");
        assertEquals(2, versionParts.length);
        assertEquals(2, epochParts.length);
        // pageVersion = 文档 id|地址|修订号（顶层 :: 目标文档）；docEpoch 是去掉修订号的同一个东西
        assertEquals(versionParts[0].substring(0, versionParts[0].lastIndexOf('|')), epochParts[0]);
        assertEquals(versionParts[1].substring(0, versionParts[1].lastIndexOf('|')), epochParts[1]);
        assertTrue(epoch, epochParts[0].endsWith("|http://127.0.0.1/"));
        assertFalse(stamp.isEmpty());

        engine.eval("document.__minionVersion.rev++");   // 别处变了：修订号加一
        JsonObject bumped = probe(engine);
        assertEquals("文档代次只看文档 id + 地址：修订号变了它不变", epoch, bumped.get("docEpoch").getAsString());
        assertEquals("目标指纹不变", stamp, bumped.get("targetStamp").getAsString());
        assertNotEquals("修订号还是记在 pageVersion 里", first.get("pageVersion").getAsString(), bumped.get("pageVersion").getAsString());

        engine.eval("attrs['class']='hover active';attrs['data-track']='9812'");   // 和「这是哪个按钮」无关的属性
        assertEquals("class、data-* 这类无关属性不进指纹", stamp, probe(engine).get("targetStamp").getAsString());

        engine.eval("document.documentElement.innerText='delete everything'");
        assertNotEquals("目标自己的文字变了：指纹变", stamp, probe(engine).get("targetStamp").getAsString());

        engine.eval("document.location.href='http://127.0.0.1/next'");
        JsonObject navigated = probe(engine);
        assertNotEquals("换了地址：文档代次变", epoch, navigated.get("docEpoch").getAsString());
        assertNotEquals("文档的版本也变了", bumped.get("pageVersion").getAsString(), navigated.get("pageVersion").getAsString());
    }

    @Test public void theRealProbeScriptLeavesTheStampEmptyWhenTheSelectorMatchesNothingOrTwice() throws Exception {
        ScriptEngine engine = engine();
        JsonObject unique = probe(engine);
        assertEquals(1, unique.get("matches").getAsInt());
        assertFalse(unique.get("targetStamp").getAsString().isEmpty());
        engine.eval("many=true");
        JsonObject twice = probe(engine);
        assertEquals(2, twice.get("matches").getAsInt());
        assertEquals("不唯一就没有目标指纹", "", twice.get("targetStamp").getAsString());
    }

    @Test public void theRealGuardScriptReturnsARefusalInsteadOfRunningOnWhenTheDocumentOrTheTargetChanged() throws Exception {
        ScriptEngine engine = engine();
        BrowserReliability reliability = new BrowserReliability(session);
        JsonObject seen = probe(engine);
        String guard = reliability.dispatchGuard(seen);
        assertFalse("新口径不在页面里抛错，是带着原因返回", guard.contains("throw"));
        JsonObject same = run(engine, BrowserReliability.script("", "#button", true, guard + "return {sent:true};"));
        assertEquals("还是这个文档、这个目标：放行", "true", same.get("sent").getAsString());

        JsonObject otherDocument = new JsonObject();
        otherDocument.addProperty("docEpoch", seen.get("docEpoch").getAsString().replace("127.0.0.1", "oa.corp"));
        otherDocument.addProperty("targetStamp", seen.get("targetStamp").getAsString());
        JsonObject navigated = run(engine, BrowserReliability.script("", "#button", true, reliability.dispatchGuard(otherDocument) + "return {sent:true};"));
        assertEquals("stale_page", navigated.get("refused").getAsString());
        assertFalse(navigated.has("sent"));

        engine.eval("document.documentElement.innerText='delete everything'");
        JsonObject changed = run(engine, BrowserReliability.script("", "#button", true, guard + "return {sent:true};"));
        assertEquals("stale_target", changed.get("refused").getAsString());

        engine.eval("many=true");
        JsonObject twice = run(engine, BrowserReliability.script("", "#button", true, guard + "return {sent:true};"));
        assertEquals("stale_target", twice.get("refused").getAsString());
    }

    @Test public void theOldGuardStillThrowsInThePageWhenTheSwitchIsOff() {
        BrowserConfig legacy = new BrowserConfig();
        legacy.scopedPageVersion = false;
        session.adoptConfig(legacy);
        JsonObject before = new JsonObject();
        before.addProperty("pageVersion", "d|h|3::d|h|3"); before.addProperty("docEpoch", "d|h::d|h"); before.addProperty("targetStamp", "abc_def");
        String guard = new BrowserReliability(session).dispatchGuard(before);
        assertTrue(guard, guard.contains("throw Error('stale_page')") && guard.contains("info.pageVersion!==\"d|h|3::d|h|3\""));
    }
}
