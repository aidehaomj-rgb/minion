package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Before;
import org.junit.Test;

import javax.script.ScriptEngine;

import static org.junit.Assert.*;

/**
 * Shadow DOM 穿透（2026-12-20 M2 余项）：用 JDK8 Nashorn 真跑页面脚本，DOM 是 {@link BrowserDomTestSupport} 的模拟树，
 * 不是真实 Chrome 渲染证据。
 */
public class BrowserShadowDomTest {
    private ScriptEngine engine;

    @Before public void setUp() {
        engine = BrowserDomTestSupport.engine();
    }

    private void page() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "var before=E('div',{id:'before',class:'card'},['前']);\n"
                + "var host=E('div',{id:'host'},null,[\n"
                + "  E('span',{id:'inner',class:'card'},['影子里']),\n"
                + "  E('input',{id:'shadowInput',type:'text',value:'shadow值'}),\n"
                + "  E('button',{id:'shadowBtn'},['影子按钮'])\n"
                + "]);\n"
                + "var after=E('div',{id:'after',class:'card'},['后']);\n"
                + "var closedHost=E('div',{id:'closedHost'},['封闭宿主']);\n"
                + "var html=E('html',{},[E('body',{},[before,host,after,closedHost])]);\n"
                + "var document=D([html]);\n"
                + "var shadowInput=document.getElementById?null:null;\n"
                + "var si=host.shadowRoot.children[1];\n"
                + "var sb=host.shadowRoot.children[2];\n");
    }

    @Test public void openShadowRootMatchesAreInDocumentOrderDedupedAndNullSafe() throws Exception {
        page();
        engine.eval(BrowserDom.DEEP_JS);
        assertEquals("前|影子里|后", String.valueOf(engine.eval(
                "deepQueryAll(document,'.card').map(function(e){return e.innerText;}).join('|')")));
        assertEquals("影子按钮", String.valueOf(engine.eval("deepQuery(document,'#shadowBtn').innerText")));
        assertEquals("null", String.valueOf(engine.eval("String(deepQuery(null,'button'))")));
        assertEquals("0", String.valueOf(engine.eval("String(deepQueryAll(document,'#closedBtn').length)")));
        String listed = String.valueOf(engine.eval(
                "(function(){var a=deepQueryAll(document,'*');var out=[];for(var i=0;i<a.length;i++){out.push(a[i].tagName+(a[i].id?'#'+a[i].id:''));for(var j=i+1;j<a.length;j++){if(a[i]===a[j])out.push('DUP@'+i+'/'+j);}}return out.join(',');})()"));
        assertFalse("同名节点不能重复列入: " + listed, listed.contains("DUP@"));
        // 封闭 shadowRoot（读出来是 null）自然查不到，不抛异常
        engine.eval("closedHost.shadowRoot=null;closedHost._attrs.shadowRoot='x';");
        assertEquals("0", String.valueOf(engine.eval("String(deepQueryAll(document,'#secret').length)")));
    }

    @Test public void selectorProbeClickAndVisibilityPenetrateOpenShadowRoot() throws Exception {
        page();
        engine.eval("var host=document.getElementById('host');var si=host.shadowRoot.children[1];var sb=host.shadowRoot.children[2];"
                + "__hit=host;host.shadowRoot.elementFromPoint=function(){return si;};");
        String info = BrowserDomTestSupport.jsonString(engine,
                "JSON.parse(JSON.stringify(" + BrowserReliability.script("", "#shadowInput", false, "return info;") + "))");
        JsonObject probe = com.google.gson.JsonParser.parseString(info).getAsJsonObject();
        assertEquals(1, probe.get("matches").getAsInt());
        assertTrue(probe.get("visible").getAsBoolean());
        assertTrue(probe.get("interactive").getAsBoolean());
        assertEquals("shadow值", probe.get("value").getAsString());
        assertFalse(probe.get("authRequired").getAsBoolean());

        engine.eval("host = document.getElementById('host');host.shadowRoot.elementFromPoint=function(){return sb;};");
        engine.eval("clicked=null;" + BrowserReliability.script("", "#shadowBtn", true, "e.click();return {executed:true};"));
        assertTrue("选择器 click 应点在 shadowRoot 里的按钮上", (Boolean) engine.eval("clicked===document.getElementById('host').shadowRoot.children[2]"));

        // 宿主隐藏时，影子里的节点也不算可见
        engine.eval("document.getElementById('host')._style={display:'none'};");
        JsonObject hidden = BrowserDomTestSupport.json(engine,
                "JSON.parse(JSON.stringify(" + BrowserReliability.script("", "#shadowInput", false, "return info;") + "))");
        assertFalse(hidden.get("visible").getAsBoolean());
        assertFalse(hidden.get("interactive").getAsBoolean());
    }

    @Test public void authProbeFindsPasswordFieldInsideOpenShadowRoot() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "var host=E('div',{id:'loginHost'},null,[E('input',{id:'pw',type:'password',value:'secret'})]);\n"
                + "var document=D([E('html',{},[E('body',{},[host])])]);\n"
                + "__hit=host;host.shadowRoot.elementFromPoint=function(){return host.shadowRoot.children[0];};");
        JsonObject probe = BrowserDomTestSupport.json(engine,
                "JSON.parse(JSON.stringify(" + BrowserReliability.script("", "", false, "return info;") + "))");
        assertTrue("影子里可见的密码框要触发登录/验证码暂停", probe.get("authRequired").getAsBoolean());
    }

    @Test public void formFunctionUsesDeepActiveAndFindsOptionsInsideShadowRoot() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "var combo=E('div',{id:'combo',role:'combobox','aria-expanded':'true'},null,["
                + "  E('div',{role:'option','data-value':'a'},['选项A'])]);\n"
                + "var host=E('div',{id:'host'},null,[combo,E('input',{id:'innerInput',type:'text',value:'影子输入'})]);\n"
                + "var document=D([E('html',{},[E('body',{},[host])])]);\n"
                + "var combo=document.getElementById('host').shadowRoot.children[0];\n"
                + "var inner=document.getElementById('host').shadowRoot.children[1];\n"
                + "inner.focus();\n");
        assertTrue("activeElement 应落到 shadowRoot 里真实焦点元素",
                (Boolean) engine.eval("document.activeElement===document.getElementById('host').shadowRoot.host&&document.getElementById('host').shadowRoot.activeElement===inner"));
        JsonObject active = BrowserDomTestSupport.json(engine,
                "(" + BrowserForm.FN + ")(inner,'active','','')");
        assertTrue(active.get("executed").getAsBoolean());
        assertEquals("INPUT", active.getAsJsonObject("target").get("tag").getAsString());
        assertEquals("影子输入", active.getAsJsonObject("target").get("value").getAsString());
        JsonObject options = BrowserDomTestSupport.json(engine,
                "(" + BrowserForm.FN + ")(combo,'options','','n1')");
        assertEquals(1, options.getAsJsonArray("options").size());
        assertEquals("选项A", options.getAsJsonArray("options").get(0).getAsJsonObject().get("text").getAsString());
        JsonObject focus = BrowserDomTestSupport.json(engine,
                "(" + BrowserForm.FN + ")(inner,'focus','','')");
        assertTrue("focus 回读也要认 shadowRoot 里的 activeElement", focus.get("focused").getAsBoolean());
    }

    @Test public void waitTextAndWaitGoneSeeOpenShadowRootContent() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "var host=E('div',{id:'host'},null,[E('span',{},['影子里的公告']),E('button',{id:'shadowBtn'},['确定'])]);\n"
                + "var document=D([E('html',{},[E('body',{},[host])])]);\n"
                + "document.readyState='complete';\n"
                + "var info={url:'http://oa',title:'t',pageVersion:'pv',authRequired:false};\n"
                + "var d=document;\n");
        JsonObject found = BrowserDomTestSupport.json(engine,
                "(function(){" + BrowserDom.DEEP_JS + BrowserWait.textBody("影子里的公告") + "})()");
        assertTrue("wait_text 要能等到 shadowRoot 里的文字", found.get("found").getAsBoolean());
        assertFalse("不在影子里的文字仍然找不到",
                BrowserDomTestSupport.json(engine, "(function(){" + BrowserDom.DEEP_JS + BrowserWait.textBody("并没有这句") + "})()").get("found").getAsBoolean());
        JsonObject gone = BrowserDomTestSupport.json(engine,
                "(function(){" + BrowserReliability.documentScript("")
                        + "var nodes=deepQueryAll(d,'#shadowBtn');" + BrowserWait.GONE_BODY + "})()");
        assertEquals(1, gone.get("matches").getAsInt());
        assertEquals(1, gone.get("shown").getAsInt());
    }

    @Test public void pageTextIncludesOpenShadowRootContentAndScriptsUseDeepLookup() throws Exception {
        BrowserContentExtractionTest.NashornSession session = new BrowserContentExtractionTest.NashornSession(
                "var host=E('div',{id:'host'},null,[E('article',{},[E('h2',{},['影子公告']),E('p',{},['影子正文'])])]);"
                        + "var document=D([E('html',{},[E('body',{},[E('main',{},[E('p',{},['光明正文']),host])])])]);"
                        + "var location=document.location;");
        JsonObject page = session.visiblePageText(50000);
        assertTrue(page.get("text").getAsString().contains("光明正文"));
        assertTrue("page_text 也要读到开放 shadowRoot 里的正文", page.get("text").getAsString().contains("影子公告"));
        assertTrue(BrowserReliability.script("", "#x", false, "return info;").contains("deepQueryAll(d,"));
        assertTrue(BrowserForm.FN.contains("deepQueryAll(") && BrowserForm.FN.contains("deepActive("));
        assertTrue(BrowserWait.textBody("x").contains("deepShadowText"));
    }

    @Test public void scrollableProbeFindsContainersInsideOpenShadowRoot() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "var sc=E('div',{id:'shadowScroll'},['内容']);\n"
                + "sc.scrollHeight=500;sc.clientHeight=100;sc.scrollTop=10;sc._rect={left:10,top:10,width:200,height:200};\n"
                + "var host=E('div',{id:'host'},null,[sc]);\n"
                + "var html=E('html',{},[E('body',{},[host])]);\n"
                + "html.scrollHeight=500;html.clientHeight=100;html.scrollTop=0;html.scrollLeft=0;html.scrollWidth=200;html.clientWidth=100;\n"
                + "var document=D([html]);\n"
                + "var getComputedStyle=function(e){return {overflowY:'auto',overflowX:'hidden'};};\n");
        java.lang.reflect.Field field = BrowserSession.class.getDeclaredField("SCROLLABLES");
        field.setAccessible(true);
        String scrollables = (String) field.get(null);
        String ids = String.valueOf(engine.eval(scrollables + ".map(function(e){return e.id||'doc';}).join(',')"));
        assertTrue(ids, ids.contains("shadowScroll"));
    }

    @Test public void shadowHelpersStayPureEs5ForChrome109AndNashorn() {
        for (String script : new String[]{BrowserDom.DEEP_JS, BrowserContentExtraction.EXTRACT_FN, BrowserReliability.documentScript("")}) {
            assertFalse("不能有箭头函数", script.contains("=>"));
            assertFalse("不能有可选链", script.contains("?."));
            assertFalse("不能有 const", script.contains("const "));
            assertFalse("不能有 let", script.contains("let "));
        }
    }

    @Test public void hiddenShadowTextAndWaitTextIgnoreDisplayNoneAndVisibilityHidden() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "var hidden=E('span',{id:'hid'},['隐藏公告']);hidden._style={display:'none'};\n"
                + "var vhidden=E('span',{id:'vhid'},['不可见公告']);vhidden._style={visibility:'hidden'};\n"
                + "var shown=E('span',{id:'shown'},['可见公告']);\n"
                + "var host=E('div',{id:'host'},null,[hidden,vhidden,shown]);\n"
                + "var document=D([E('html',{},[E('body',{},[host])])]);\n"
                + "document.readyState='complete';var info={url:'http://oa',title:'t',pageVersion:'pv',authRequired:false};var d=document;\n");
        engine.eval(BrowserDom.DEEP_JS);
        String text = String.valueOf(engine.eval("deepText(document.getElementById('host').shadowRoot)"));
        assertTrue(text.contains("可见公告"));
        assertFalse("display:none 的文字不能混进 deepText: " + text, text.contains("隐藏公告"));
        assertFalse("visibility:hidden 的文字不能混进 deepText: " + text, text.contains("不可见公告"));
        String shadow = String.valueOf(engine.eval("deepShadowText(document.body)"));
        assertTrue(shadow.contains("可见公告"));
        assertFalse(shadow, shadow.contains("隐藏公告") || shadow.contains("不可见公告"));
        JsonObject hiddenWait = BrowserDomTestSupport.json(engine,
                "(function(){" + BrowserDom.DEEP_JS + BrowserWait.textBody("隐藏公告") + "})()");
        assertFalse("wait_text 不能命中隐藏影子文字", hiddenWait.get("found").getAsBoolean());
        JsonObject visibleWait = BrowserDomTestSupport.json(engine,
                "(function(){" + BrowserDom.DEEP_JS + BrowserWait.textBody("可见公告") + "})()");
        assertTrue("可见影子文字仍能命中", visibleWait.get("found").getAsBoolean());

        engine.eval("document.getElementById('host')._style={display:'none'};");
        assertEquals("隐藏宿主内的 shadow 文字整体不可见", "", String.valueOf(engine.eval("deepShadowText(document.body)")));
        engine.eval("document.getElementById('host')._style={visibility:'collapse'};");
        assertEquals("visibility:collapse 的宿主同样过滤", "", String.valueOf(engine.eval("deepShadowText(document.body)")));
    }

    @Test public void deepLookupsHaveDepthCapAndNoDuplicateResults() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "function chain(n){return n<=0?E('div',{id:'bottom',class:'deep'}):E('div',{},[chain(n-1)]);}\n"
                + "var root=E('div',{id:'root'},[E('div',{class:'deep'},['浅层']),chain(300)]);\n"
                + "var document=D([E('html',{},[E('body',{},[root])])]);\n");
        engine.eval(BrowserDom.DEEP_JS);
        assertEquals("深度上限内正常命中且去重", 1,
                ((Number) engine.eval("deepQueryAll(document,'div.deep').length")).intValue());
        assertNotNull(engine.eval("deepQuery(document,'div.deep')"));
        assertEquals("超过深度上限不再下探，避免极深树栈溢出", "null",
                String.valueOf(engine.eval("String(deepQuery(document,'#bottom'))")));
        assertEquals("deepById 同样受深度上限约束", "null",
                String.valueOf(engine.eval("String(deepById(document,'bottom'))")));
        assertEquals("0", String.valueOf(engine.eval("String(deepQueryAll(document,'#bottom').length)")));
    }

    @Test public void formInMenuAndAriaLabelledbyTraverseDeepAncestorsAndPreferShadowRoot() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "var menu=E('div',{id:'menu',role:'menu'},[]);\n"
                + "var host=E('div',{id:'host'},null,[E('div',{role:'option','data-value':'x'},['影子选项'])]);\n"
                + "menu.children.push(host);menu.childNodes.push(host);host.parentNode=menu;host.parentElement=menu;\n"
                + "var lblInShadow=E('span',{id:'dup'},['影子标签']);\n"
                + "var btnHost=E('div',{id:'btnHost'},null,[lblInShadow,E('button',{id:'go','aria-labelledby':'dup'},['按钮'])]);\n"
                + "var lblInLight=E('span',{id:'dup'},['光标签']);\n"
                + "var document=D([E('html',{},[E('body',{},[menu,lblInLight,btnHost])])]);\n");
        JsonObject options = BrowserDomTestSupport.json(engine,
                "(" + BrowserForm.FN + ")(document.getElementById('menu'),'options','','n1')");
        assertEquals("处于 Shadow 外 role=menu 祖先里的 option 也要排除", 0,
                options.getAsJsonArray("options").size());
        engine.eval("document.getElementById('btnHost').shadowRoot.children[1].focus();");
        JsonObject labelProbe = BrowserDomTestSupport.json(engine,
                "(" + BrowserForm.FN + ")(document.getElementById('btnHost').shadowRoot.children[1],'active','','')");
        assertTrue("aria-labelledby 要按元素所在 ShadowRoot 优先解析: " + labelProbe,
                labelProbe.toString().contains("影子标签"));
        assertFalse(labelProbe.toString().contains("光标签"));
    }

    @Test public void deepQueryAllDeduplicatesSameNodeReachableViaLightAndShadow() throws Exception {
        engine.eval(BrowserDomTestSupport.prelude()
                + "var shared=E('div',{id:'shared',class:'dup'},['一次']);\n"
                + "var host=E('div',{id:'host'},[shared],[]);\n"
                + "host.shadowRoot.children.push(shared);host.shadowRoot.childNodes.push(shared);\n"
                + "var document=D([E('html',{},[E('body',{},[host])])]);\n");
        engine.eval(BrowserDom.DEEP_JS);
        assertEquals("同一节点经光 DOM 与 shadowRoot 都能到达时只返回一次", 1,
                ((Number) engine.eval("deepQueryAll(document,'#shared').length")).intValue());
        assertEquals("shared", String.valueOf(engine.eval("deepQuery(document,'#shared').id")));
    }
}
