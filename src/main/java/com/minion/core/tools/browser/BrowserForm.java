package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolArguments;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 富表单动作在页面里跑的那一段函数，加上不碰浏览器的匹配 / 校验（内网浏览器方案 BR5，2026-12-15）。
 * ref 路径（BrowserSession）和选择器路径（BrowserReliability）共用这一段：同一个函数、同一套选项匹配、同一套日期格式。
 *
 * <p>选项怎么找：先找页面上看得见、带 {@code role=option} 的元素（触发元素用 aria-owns / aria-controls 指了容器就只在容器里找；
 * 菜单、页签、树里面的不算）；一个都没有，才认「展开之后才出现的 li / dd」——展开之前看得见的都打过记号。
 * 级联、树选择、多选标签这类复合控件不在这里硬编码：模型按「click 展开 → ax_snapshot 取选项 → click 目标」一步步来。</p>
 */
final class BrowserForm {
    private BrowserForm() { }

    /** 页面里的函数：(e, what, a, b)。e 是目标元素；what 是做什么；a、b 都是字符串参数（b 是展开前打的记号） */
    static final String FN = "function(e,what,a,b){"
            + "var d=e.ownerDocument,w=d.defaultView;"
            + BrowserDom.DEEP_JS
            + "function vis(x){if(!x||!x.isConnected||!x.getClientRects().length)return false;"
            + "for(var n=x;n&&n.nodeType===1;n=deepParent(n)){var s=w.getComputedStyle(n);"
            + "if(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse')return false;}return true;}"
            + "function txt(x){return String(x.innerText||x.textContent||'').replace(/\\s+/g,' ').trim();}"
            + "function clip(s,n){s=String(s==null?'':s);return s.length>n?s.slice(0,n):s;}"
            + "function box(x){var r=x.getBoundingClientRect();return {x:r.left,y:r.top,width:r.width,height:r.height};}"
            + "function own(x){var r=x.getBoundingClientRect();var h=deepHit(d,r.left+r.width/2,r.top+r.height/2);"
            + "return !!h&&(h===x||deepContains(x,h));}"
            + "function facts(x,i){return {index:i,text:clip(txt(x),120),"
            + "value:String(x.getAttribute('data-value')||x.getAttribute('value')||x.getAttribute('data-id')||''),"
            + "disabled:x.getAttribute('aria-disabled')==='true'||x.disabled===true,hit:own(x),rect:box(x)};}"
            + "function inMenu(x){for(var n=x;n;n=deepParent(n)){var r=n.getAttribute?n.getAttribute('role'):'';"
            + "if(r&&/^(menubar|menu|tablist|tree)$/.test(r))return true;}return false;}"
            + "function roleOptions(root){var out=[];Array.prototype.forEach.call(deepQueryAll(root,'[role=\"option\"]'),function(o){"
            + "if(!vis(o)||inMenu(o)||o===e||deepContains(o,e))return;out.push({el:o,f:facts(o,0)});});return out;}"
            + "function cands(){var out=[],owned=null,ids=String(e.getAttribute('aria-owns')||e.getAttribute('aria-controls')||'').split(/\\s+/);"
            + "for(var i=0;i<ids.length;i++){var el=deepById(d,ids[i]);if(el){owned=el;break;}}"
            + "var ro=owned?roleOptions(owned):[];if(!ro.length)ro=roleOptions(d);"
            + "if(ro.length){for(var j=0;j<ro.length&&out.length<100;j++){ro[j].f.index=out.length+1;out.push(ro[j]);}return out;}"
            + "Array.prototype.forEach.call(deepQueryAll(d,'li,dd'),function(o){if(out.length>=100)return;"
            + "if(o.__minionOptSeen===b||!vis(o)||inMenu(o)||o===e||deepContains(o,e)||deepQuery(o,'li,dd'))return;"
            + "if(!txt(o))return;out.push({el:o,f:facts(o,out.length+1)});});return out;}"
            + "function byIndex(i){var c=cands();for(var k=0;k<c.length;k++)if(c[k].f.index===i)return c[k];return null;}"
            // 这个元素是什么：原生 select？带下拉语义的自定义控件？
            + "if(what==='kind'){var tag=String(e.tagName),role=String(e.getAttribute('role')||'').toLowerCase(),"
            + "has=e.getAttribute('aria-haspopup'),exp=e.getAttribute('aria-expanded');"
            + "var cls=String(e.className&&e.className.baseVal!==undefined?e.className.baseVal:(e.className||''));"
            + "var marked=(has!==null&&has!=='false')||exp!==null||role==='combobox'||role==='listbox'||/select|dropdown|picker|combo/i.test(cls);"
            + "return {executed:true,select:tag==='SELECT',marked:marked,expanded:exp===null?null:exp==='true',tag:tag,role:role,hit:own(e),rect:box(e)};}"
            // 展开之前：把现在看得见的 li / dd 都打上记号
            + "if(what==='tag'){var n=0;Array.prototype.forEach.call(deepQueryAll(d,'li,dd'),function(o){if(vis(o)){o.__minionOptSeen=b;n++;}});"
            + "return {executed:true,tagged:n};}"
            + "if(what==='options'){return {executed:true,options:cands().map(function(x){return x.f;})};}"
            + "if(what==='clickAt'){var x=byIndex(Number(a));if(!x)return {executed:false,reason:'option_gone'};"
            + "if(x.f.disabled)return {executed:false,reason:'option_disabled'};x.el.click();return {executed:true,option:x.f};}"
            + "if(what==='element'){var y=byIndex(Number(a));return y?y.el:null;}"
            + "if(what==='face'){var t=String(e.tagName);"
            + "var v=(t==='INPUT'||t==='TEXTAREA'||t==='SELECT')?String(e.value==null?'':e.value):txt(e);"
            + "return {executed:true,display:clip(v,200),expanded:e.getAttribute('aria-expanded')===null?null:e.getAttribute('aria-expanded')==='true'};}"
            + "if(what==='toggle'){var tag=String(e.tagName),role=String(e.getAttribute('role')||'').toLowerCase(),type=String(e.type||'').toLowerCase();"
            + "var native=tag==='INPUT'&&(type==='checkbox'||type==='radio');"
            + "var aria=/^(checkbox|radio|switch|menuitemcheckbox|menuitemradio)$/.test(role)||e.hasAttribute('aria-checked');"
            + "if(!native&&!aria)return {executed:false,reason:'not_a_toggle',tag:tag,role:role,type:type};"
            + "var ac=e.getAttribute('aria-checked');"
            + "return {executed:true,native:native,checked:native?!!e.checked:ac==='true',mixed:!native&&ac==='mixed',"
            + "radio:type==='radio'||role==='radio'||role==='menuitemradio'};}"
            + "if(what==='focus'){e.scrollIntoView({block:'center',inline:'nearest'});e.focus();return {executed:true,focused:deepActive(d)===e};}"
            // 现在聚焦着的元素（密码框的值不回读；按钮这类没有表单名字的，拿它的文字当名字）
            + "function label(x){if(!x)return '';var n=x.getAttribute('aria-label')||x.getAttribute('name')||x.getAttribute('placeholder')||'';"
            + "if(!n&&x.getAttribute){var lb=String(x.getAttribute('aria-labelledby')||'').split(/\\s+/);"
            + "var lr=null;try{lr=x.getRootNode?x.getRootNode():null;}catch(e0){}if(lr===d)lr=null;"
            + "var lc='';for(var i=0;i<lb.length;i++){var le=lb[i]?((lr?deepById(lr,lb[i]):null)||deepById(d,lb[i])):null;"
            + "if(le){var lt=String(le.innerText||le.textContent||'').replace(/\\s+/g,' ').trim();if(lt)lc+=(lc?' ':'')+lt;}}if(lc)n=lc;}"
            + "if(!n&&x.labels&&x.labels.length){var ld='';for(var j=0;j<x.labels.length;j++){var lf=x.labels[j];"
            + "if(lf){var lg=String(lf.innerText||lf.textContent||'').replace(/\\s+/g,' ').trim();if(lg)ld+=(ld?' ':'')+lg;}}if(ld)n=ld;}"
            + "if(n)return n;var t=String(x.tagName||'');return (t==='INPUT'||t==='TEXTAREA'||t==='SELECT')?'':String(x.innerText||x.textContent||'').replace(/\\s+/g,' ').trim();}"
            + "if(what==='active'){var x=deepActive(d),pw=String(x&&x.type||'').toLowerCase()==='password';"
            + "var atag=String(x&&x.tagName||''),arole=String(x&&x.getAttribute&&x.getAttribute('role')||'').toLowerCase();"
            + "var ace=!!(x&&x.isContentEditable);"
            + "var amulti=atag==='TEXTAREA'||(ace&&String((x&&x.getAttribute&&x.getAttribute('aria-multiline'))||'true')!=='false');"
            + "var adis=!!(x&&(x.disabled===true||(x.matches&&x.matches(':disabled'))||(x.getAttribute&&x.getAttribute('aria-disabled')==='true')));"
            + "var aro=!!(x&&(x.readOnly===true||(x.getAttribute&&x.getAttribute('readonly')!==null)||(x.getAttribute&&x.getAttribute('aria-readonly')==='true')));"
            + "var ain=!!(x&&((x.form&&x.form.tagName)||(x.closest&&x.closest('form,[role=\"form\"]'))));"
            + "return {executed:true,target:{tag:atag,id:clip(x&&x.id,80),type:String(x&&x.type||'').toLowerCase(),"
            + "name:clip(label(x),80),"
            + "value:pw?(x.value?'***':''):clip(x&&(x.value!==undefined&&x.value!==null?x.value:(x.isContentEditable?x.textContent:'')),300),"
            + "checked:x&&typeof x.checked==='boolean'?x.checked:null,"
            + "contentEditable:ace,role:arole,multiline:amulti,disabled:adis,readOnly:aro,inForm:ain}};}"
            + "if(what==='nativeOptions'){if(String(e.tagName)!=='SELECT')return {executed:false,reason:'not_select'};"
            + "return {executed:true,multiple:!!e.multiple,options:Array.prototype.map.call(e.options,function(o,i){"
            + "return {index:i+1,text:clip(txt(o),120),value:String(o.value),disabled:!!o.disabled};})};}"
            + "if(what==='nativeSet'){var i=Number(a),o=e.options[i];if(!o)return {executed:false,reason:'option_gone'};"
            + "if(e.multiple)o.selected=true;else e.value=o.value;"
            + "var on=e.options[i].selected;if(on){e.dispatchEvent(new w.Event('input',{bubbles:true}));e.dispatchEvent(new w.Event('change',{bubbles:true}));}"
            + "return {executed:on,option:{index:i+1,text:clip(txt(o),120),value:String(o.value)},display:clip(txt(o),200)};}"
            // 选择器路径的清空：原生 setter + input / change（contenteditable 直接清文字）
            + "if(what==='clear'){var ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null),tag=String(e.tagName);e.focus();"
            + "if(ce){e.textContent='';e.dispatchEvent(new w.Event('input',{bubbles:true}));}"
            + "else{var pd=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e),'value');"
            + "if(pd&&pd.set)pd.set.call(e,'');else e.value='';"
            + "e.dispatchEvent(new w.Event('input',{bubbles:true}));e.dispatchEvent(new w.Event('change',{bubbles:true}));}"
            + "var now=ce?String(e.textContent||''):String(e.value==null?'':e.value);"
            + "return {executed:now.trim()==='',value:clip(now,300),contentEditable:ce,tag:tag};}"
            // contenteditable 的文字由原生 insertText 写进去之后：补一个 change 事件，回读
            + "if(what==='typeFinish'){var ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null);"
            + "var now=ce?String(e.textContent||''):String(e.value==null?'':e.value);"
            + "e.dispatchEvent(new w.Event('change',{bubbles:true}));"
            + "return {executed:true,value:clip(now,300),matches:now.trim()===String(a).trim()};}"
            // 接在后面（mode=append）之后：补 change 事件，核对结尾——a 是「原内容最后一段 + 新文字」，要原样在末尾
            + "if(what==='appendFinish'){var ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null);"
            + "var now=ce?String(e.textContent||''):String(e.value==null?'':e.value);var tail=String(a||'');"
            + "e.dispatchEvent(new w.Event('change',{bubbles:true}));"
            + "return {executed:true,value:clip(now,300),matches:tail.length>0&&now.slice(-tail.length)===tail};}"
            + "return {executed:false,reason:'unknown_'+what};}";

    /** ref 路径用：this 是目标元素 */
    static String onNode() { return "function(what,a,b){return (" + FN + ")(this,what,a,b);}"; }

    /** ref 路径取选项的元素句柄（returnByValue=false） */
    static String elementAt() { return "function(at,nonce){return (" + FN + ")(this,'element',at,nonce);}"; }

    /** 选择器路径用：整段探针脚本，e 由选择器解析出来 */
    static String script(String frame, String selector, boolean interactive, String what, String a, String b) {
        return BrowserReliability.script(frame, selector, interactive,
                "return (" + FN + ")(e," + BrowserReliability.js(what) + "," + BrowserReliability.js(a) + "," + BrowserReliability.js(b) + ");");
    }

    /** 一个候选项 */
    static final class Option {
        int index;
        String text = "", value = "";
        boolean disabled, hit;
        double x, y, width, height;
    }

    /** options 这一步的返回 → 候选项清单 */
    static List<Option> options(JsonObject listing) throws IOException {
        List<Option> out = new ArrayList<Option>();
        if (listing == null || !listing.has("options") || !listing.get("options").isJsonArray()) return out;
        for (JsonElement raw : listing.getAsJsonArray("options")) {
            if (!raw.isJsonObject()) continue;
            JsonObject o = raw.getAsJsonObject();
            Option option = new Option();
            option.index = o.has("index") ? o.get("index").getAsInt() : out.size() + 1;
            option.text = text(o, "text");
            option.value = text(o, "value");
            option.disabled = bool(o, "disabled");
            option.hit = bool(o, "hit");
            if (o.has("rect") && o.get("rect").isJsonObject()) {
                JsonObject rect = o.getAsJsonObject("rect");
                option.x = number(rect, "x");
                option.y = number(rect, "y");
                option.width = number(rect, "width");
                option.height = number(rect, "height");
            }
            out.add(option);
        }
        return out;
    }

    /** 选中的那一项：在清单里的位置（从 0 起）和是按什么匹配上的 */
    static final class Pick {
        final int at;
        final String by;

        Pick(int at, String by) { this.at = at; this.by = by; }
    }

    /**
     * 在候选项里找要的那一项。index ≥ 1 按序号；否则先比值、再比文字（不分大小写）。
     * 找不到就抛 IOException，把有的选项列出来。
     */
    static Pick pick(List<Option> options, String value, int index) throws IOException {
        if (index >= 1) {
            if (index > options.size())
                throw new IOException("没有第 " + index + " 个选项（一共 " + options.size() + " 个）：" + describe(options));
            return new Pick(index - 1, "index");
        }
        String wanted = value == null ? "" : value.trim();
        if (wanted.isEmpty())
            throw new IOException("select_option 需要 value（选项的文字或值）或 index（第几个，从 1 起）；未执行");
        String flat = wanted.replaceAll("\\s+", " ");
        String lower = flat.toLowerCase(Locale.ROOT);
        for (int i = 0; i < options.size(); i++) if (options.get(i).value.equals(flat)) return new Pick(i, "value");
        for (int i = 0; i < options.size(); i++) if (options.get(i).text.equals(flat)) return new Pick(i, "text");
        for (int i = 0; i < options.size(); i++)
            if (options.get(i).value.toLowerCase(Locale.ROOT).equals(lower)) return new Pick(i, "value");
        for (int i = 0; i < options.size(); i++)
            if (options.get(i).text.toLowerCase(Locale.ROOT).equals(lower)) return new Pick(i, "text");
        throw new IOException("选项里没有「" + wanted + "」。可选的是：" + describe(options) + "；也可以传 index=序号；未执行");
    }

    /** 「1. 请选择  2. 北京(bj)」这样的清单（最多 30 个） */
    static String describe(List<Option> options) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < options.size() && i < 30; i++) {
            Option option = options.get(i);
            if (i > 0) out.append("  ");
            out.append(option.index).append(". ").append(option.text.isEmpty() ? "(空)" : option.text);
            if (!option.value.isEmpty() && !option.value.equals(option.text)) out.append('(').append(option.value).append(')');
            if (option.disabled) out.append("(禁用)");
        }
        if (options.size() > 30) out.append("  …共 ").append(options.size()).append(" 个");
        return out.toString();
    }

    static final String YMD = "yyyy-mm-dd", YMD_HM = "yyyy-mm-ddThh:mm";

    /** 是不是浏览器自己校验格式的日期 / 时间框 */
    static boolean isDateType(String type) {
        return "date".equals(type) || "month".equals(type) || "week".equals(type) || "time".equals(type) || "datetime-local".equals(type);
    }

    /** 这类框能接受的写法；格式不对就抛 IOException（浏览器会静默清空，不能发出去） */
    static void checkDate(String type, String value) throws IOException {
        String v = value == null ? "" : value.trim();
        String want;
        boolean ok;
        if ("date".equals(type)) { want = YMD; ok = v.matches("\\d{4}-\\d{2}-\\d{2}"); }
        else if ("month".equals(type)) { want = "yyyy-mm"; ok = v.matches("\\d{4}-\\d{2}"); }
        else if ("week".equals(type)) { want = "yyyy-Www"; ok = v.matches("\\d{4}-W\\d{2}"); }
        else if ("time".equals(type)) { want = "hh:mm"; ok = v.matches("\\d{2}:\\d{2}(:\\d{2})?"); }
        else { want = YMD_HM; ok = v.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2})?"); }
        if (!ok)
            throw new IOException("日期框（type=" + type + "）要写 " + want + "，传的是「" + v + "」；浏览器只认这个写法，别的会被静默清空；未执行");
    }

    private static String text(JsonObject o, String k) {
        if (o == null || !o.has(k)) return "";
        JsonElement v = o.get(k);
        if (v == null || v.isJsonNull() || !v.isJsonPrimitive()) return "";
        try { return v.getAsString(); } catch (RuntimeException invalid) { return ""; }
    }

    private static boolean bool(JsonObject o, String k) {
        return ToolArguments.bool(o, k, false);
    }

    private static double number(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsDouble() : 0;
    }
}
