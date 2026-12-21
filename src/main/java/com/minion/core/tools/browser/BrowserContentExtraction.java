package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * {@code BrowserAction action=extract_content}（2026-12-20 M2 余项）：轻量内置规则把当前页面（或 within 范围内）
 * 压成紧凑 Markdown。只读，不点、不写、不改页面；页面里的提取脚本是纯 ES5，走 {@link BrowserDom#DEEP_JS} 的
 * 开放 Shadow DOM 穿透。
 *
 * <p>参数：{@code within}（快照 ref 如 {@code @e12}，或唯一 CSS 选择器；也接受 {@code ref} / {@code selector} 作为替代）、
 * {@code maxChars}（1–50000，默认 12000）、{@code frameSelector}（within 是选择器时限定同源 frame）。
 * 截断在 Java 这边按字符数做，并避免切开 UTF-16 代理对；返回 JSON 带 title / url / markdown / truncated / chars /
 * maxChars / empty。</p>
 */
final class BrowserContentExtraction {
    private BrowserContentExtraction() { }

    static final int DEFAULT_MAX_CHARS = 12000;
    static final int MAX_CHARS = 50000;
    static final int MIN_MAX_CHARS = 1;
    private static final Pattern REF_SHAPE = Pattern.compile("@?(f[1-9][0-9]{0,2}:)?e[1-9][0-9]{0,3}");

    /** extract_content 的页面规则：去噪音、标题/段落/列表/表格转紧凑 Markdown；纯 ES5 */
    static final String EXTRACT_FN =
            "function(root,maxChars){"
            + "var limit=Math.max(1,Number(maxChars)||12000)+1;"
            + "var doc=root&&root.ownerDocument?root.ownerDocument:(root&&root.documentElement?root:(typeof document!=='undefined'?document:null));"
            + "var chunks=[],size=0,overflow=false;"
            + "var BLOCKS=' DIV SECTION ARTICLE MAIN HEADER HGROUP DL DT DD FIGURE FIGCAPTION FORM FIELDSET DETAILS SUMMARY ADDRESS BODY HTML ';"
            + "function tagOf(x){return String(x&&x.tagName||'').toUpperCase();}"
            + "function attr(el,n){try{return el&&el.getAttribute?el.getAttribute(n):null;}catch(e){return null;}}"
            + "function styleHidden(el){try{var w=doc&&doc.defaultView;if(w&&w.getComputedStyle){var cs=w.getComputedStyle(el);"
            + "if(cs&&(cs.display==='none'||cs.visibility==='hidden'||cs.visibility==='collapse'))return true;}}catch(e){}return false;}"
            + "function isNoise(el){var t=tagOf(el);"
            + "if(t==='SCRIPT'||t==='STYLE'||t==='NOSCRIPT'||t==='TEMPLATE'||t==='NAV'||t==='ASIDE'||t==='FOOTER'||t==='SVG'||t==='CANVAS'||t==='IFRAME')return true;"
            + "var role=String(attr(el,'role')||'').toLowerCase();if(role==='navigation'||role==='complementary'||role==='contentinfo')return true;"
            + "if(attr(el,'hidden')!==null)return true;if(String(attr(el,'aria-hidden')||'').toLowerCase()==='true')return true;"
            + "if(el&&el.style&&(el.style.display==='none'||el.style.visibility==='hidden'))return true;"
            + "if(styleHidden(el))return true;return false;}"
            + "function kidsOf(el){if(!el)return [];"
            + "if(tagOf(el)==='SLOT'&&el.assignedNodes){var assigned=null;try{assigned=el.assignedNodes({flatten:true});}catch(e){try{assigned=el.assignedNodes();}catch(e2){assigned=null;}}if(assigned&&assigned.length)return assigned;}"
            + "if(el.shadowRoot)return el.shadowRoot.childNodes||[];return el.childNodes||[];}"
            + "function norm(s){return String(s==null?'':s).replace(/[\\s\\u00a0]+/g,' ').trim();}"
            + "function esc(s){s=norm(s);if(!s)return '';"
            + "s=s.replace(/\\\\/g,'\\\\\\\\');"
            + "s=s.replace(/([`*_\\[\\]<>])/g,'\\\\$1');"
            + "s=s.replace(/^([#>\\-+])/,'\\\\$1');"
            + "s=s.replace(/^(\\d+)\\./,'$1\\\\.');"
            + "return s;}"
            + "function escCell(s){return esc(s).replace(/\\|/g,'\\\\|');}"
            + "function add(block){if(!block||overflow)return;var sep=chunks.length?'\\n\\n':'';var piece=sep+block;"
            + "if(size+piece.length<=limit){chunks.push(piece);size+=piece.length;return;}"
            + "var room=limit-size;if(room>0){chunks.push(piece.slice(0,room));size+=room;}overflow=true;}"
            + "function isBlockTag(t){return BLOCKS.indexOf(' '+t+' ')>=0;}"
            + "function collectText(node,skipLists){var parts=[];"
            + "function go(n,d){if(!n||d>200)return;if(n.nodeType===3){parts.push(String(n.nodeValue||''));return;}"
            + "if(n.nodeType!==1)return;var t=tagOf(n);if(isNoise(n))return;if(t==='BR'){parts.push(' ');return;}"
            + "if(skipLists&&(t==='UL'||t==='OL'||t==='TABLE'))return;"
            + "var cs=kidsOf(n);for(var i=0;i<cs.length;i++)go(cs[i],d+1);if(isBlockTag(t))parts.push(' ');}"
            + "go(node,0);return parts.join('');}"
            + "function nestedLists(li){var out=[];function walk(n,d){if(!n||d>200)return;var cs=kidsOf(n);"
            + "for(var i=0;i<cs.length;i++){var c=cs[i];if(!c||c.nodeType!==1||isNoise(c))continue;var t=tagOf(c);"
            + "if(t==='UL'||t==='OL'||t==='TABLE'){out.push(c);continue;}walk(c,d+1);}}walk(li,0);return out;}"
            + "function list(el,ordered,depth,lines){if(depth>200)return;var cs=kidsOf(el),idx=0;"
            + "for(var i=0;i<cs.length;i++){var c=cs[i];if(!c)continue;"
            + "if(c.nodeType!==1){if(c.nodeType===3){var raw=esc(c.nodeValue||'');if(raw)lines.push(raw);}continue;}"
            + "var t=tagOf(c);if(isNoise(c))continue;"
            + "if(t==='LI'){idx++;var txt=esc(collectText(c,true));var indent='';for(var k=0;k<depth;k++)indent+='  ';"
            + "if(txt)lines.push(indent+(ordered?(idx+'. '):'- ')+txt);"
            + "var nested=nestedLists(c);for(var j=0;j<nested.length;j++){var n=nested[j];"
            + "if(tagOf(n)==='UL'||tagOf(n)==='OL')list(n,tagOf(n)==='OL',depth+1,lines);"
            + "else if(tagOf(n)==='TABLE'){var tm=tableMarkdown(n);if(tm){var tl=tm.split('\\n');for(var q=0;q<tl.length;q++)lines.push(indent+'  '+tl[q]);}}}}"
            + "else if(t==='UL'||t==='OL')list(c,t==='OL',depth,lines);"
            + "else if(t==='TABLE'){var tm2=tableMarkdown(c);if(tm2)lines.push(tm2);}"
            + "else{var esc2=esc(collectText(c,true));if(esc2)lines.push(esc2);}}}"
            + "function rowsOf(tableEl){var rows=[];function scan(n,d){if(!n||d>200)return;var cs=kidsOf(n);"
            + "for(var i=0;i<cs.length;i++){var c=cs[i];if(!c||c.nodeType!==1||isNoise(c))continue;var t=tagOf(c);"
            + "if(t==='TR'){rows.push(c);continue;}if(t==='TABLE'||t==='UL'||t==='OL')continue;scan(c,d+1);}}scan(tableEl,0);return rows;}"
            + "function cellsOf(tr){var cells=[];function scan(n,d){if(!n||d>200)return;var cs=kidsOf(n);"
            + "for(var i=0;i<cs.length;i++){var c=cs[i];if(!c||c.nodeType!==1||isNoise(c))continue;var t=tagOf(c);"
            + "if(t==='TD'||t==='TH'){cells.push(c);continue;}if(t==='TABLE'||t==='TR')continue;scan(c,d+1);}}scan(tr,0);return cells;}"
            + "function tableMarkdown(tableEl){var trs=rowsOf(tableEl),data=[],cols=0;"
            + "for(var i=0;i<trs.length;i++){var cs=cellsOf(trs[i]);if(!cs.length)continue;var row=[];"
            + "for(var j=0;j<cs.length;j++)row.push(escCell(collectText(cs[j],false)));"
            + "if(row.length>cols)cols=row.length;data.push(row);}"
            + "if(!data.length||!cols)return '';var lines=[];"
            + "for(var r=0;r<data.length;r++){var row=data[r];while(row.length<cols)row.push('');"
            + "lines.push('| '+row.join(' | ')+' |');"
            + "if(r===0){var sep=[];for(var k=0;k<cols;k++)sep.push('---');lines.push('| '+sep.join(' | ')+' |');}}"
            + "return lines.join('\\n');}"
            + "var state={inline:''};"
            + "function flush(st){var t=esc(st.inline);st.inline='';if(t)add(t);}"
            + "function walk(n,st,depth){if(!n||overflow||depth>200)return;"
            + "if(n.nodeType===3){st.inline+=String(n.nodeValue||'');return;}"
            + "if(n.nodeType!==1){var cs0=kidsOf(n);for(var z=0;z<cs0.length;z++)walk(cs0[z],st,depth+1);return;}"
            + "var t=tagOf(n);if(isNoise(n))return;if(t==='BR'){st.inline+=' ';return;}"
            + "if(/^H[1-6]$/.test(t)){flush(st);var ht=collectText(n,false);if(ht){var hh='';for(var h=0;h<Number(t.charAt(1));h++)hh+='#';add(hh+' '+esc(ht));}return;}"
            + "if(t==='P'){flush(st);var pt=collectText(n,false);if(pt)add(esc(pt));return;}"
            + "if(t==='UL'||t==='OL'){flush(st);var ls=[];list(n,t==='OL',0,ls);if(ls.length)add(ls.join('\\n'));return;}"
            + "if(t==='LI'){flush(st);var lit=esc(collectText(n,true));if(lit)add('- '+lit);return;}"
            + "if(t==='TABLE'){flush(st);var tm=tableMarkdown(n);if(tm)add(tm);return;}"
            + "if(t==='PRE'){flush(st);var pret=collectText(n,false);if(pret){pret=String(pret).replace(/\\s+$/,'');if(pret)add('```\\n'+pret+'\\n```');}return;}"
            + "if(t==='BLOCKQUOTE'){flush(st);var qt=collectText(n,false);if(qt)add('> '+esc(qt));return;}"
            + "if(isBlockTag(t)){flush(st);var cs1=kidsOf(n);for(var i1=0;i1<cs1.length;i1++)walk(cs1[i1],st,depth+1);flush(st);return;}"
            + "var cs2=kidsOf(n);for(var i2=0;i2<cs2.length;i2++)walk(cs2[i2],st,depth+1);}"
            + "if(root){if(root.nodeType===1){if(!isNoise(root))walk(root,state,0);}else{var rcs=kidsOf(root);for(var r=0;r<rcs.length;r++)walk(rcs[r],state,0);}flush(state);}"
            + "var markdown=chunks.join('');"
            + "var title=doc&&doc.title?String(doc.title):'';"
            + "var url=doc&&doc.location?String(doc.location.href||''):'';"
            + "return {markdown:markdown,truncated:overflow,title:title,url:url};}";

    /** 参数校验：类型不对、越界在连浏览器之前就拒绝 */
    static void validate(JsonObject args) throws IOException {
        if (args == null) return;
        String within = optionalString(args, "within");
        optionalString(args, "ref");
        optionalString(args, "selector");
        optionalString(args, "frameSelector");
        maxChars(args);
        if (within != null && !within.trim().isEmpty() && !REF_SHAPE.matcher(within.trim()).matches()) {
            // CSS 选择器的语法由页面 deepQueryAll / matches 报错；这里只挡空白以外的明显类型错误
            if (within.trim().length() > 2000) throw new IOException("within 选择器太长（最多 2000 个字符）");
        }
    }

    static int maxChars(JsonObject args) throws IOException {
        return integerInRange(args, "maxChars", DEFAULT_MAX_CHARS, MIN_MAX_CHARS, MAX_CHARS);
    }

    static String optionalString(JsonObject args, String key) throws IOException {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return null;
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IOException(key + " 必须是字符串（不能是数组、对象、数字或布尔）");
        return value.getAsString();
    }

    static int integerInRange(JsonObject args, String key, int fallback, int min, int max) throws IOException {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return fallback;
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive())
            throw new IOException(key + " 必须是 " + min + "–" + max + " 的整数（不能是数组或对象）");
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        double number;
        if (primitive.isNumber()) number = primitive.getAsDouble();
        else if (primitive.isString()) {
            try { number = Double.parseDouble(primitive.getAsString().trim()); }
            catch (RuntimeException bad) { throw new IOException(key + " 必须是 " + min + "–" + max + " 的整数（默认 " + fallback + "）"); }
        } else throw new IOException(key + " 必须是 " + min + "–" + max + " 的整数（默认 " + fallback + "）");
        if (Double.isNaN(number) || Double.isInfinite(number) || number != Math.rint(number) || number < min || number > max)
            throw new IOException(key + " 必须是 " + min + "–" + max + " 的整数（默认 " + fallback + "）");
        return (int) number;
    }

    static boolean looksLikeRef(String raw) {
        return raw != null && REF_SHAPE.matcher(raw.trim()).matches();
    }

    static JsonObject extract(BrowserSession session, JsonObject args) throws IOException {
        validate(args);
        int maxChars = maxChars(args);
        String withinRaw = optionalString(args, "within");
        String refRaw = optionalString(args, "ref");
        String selectorRaw = optionalString(args, "selector");
        String frame = optionalString(args, "frameSelector");
        if (frame == null) frame = "";
        String within = withinRaw == null ? "" : withinRaw.trim();
        String ref = "", selector = "", withinKind = "", withinEcho = "";
        boolean useRef = false;
        if (!within.isEmpty()) {
            if (looksLikeRef(within)) { useRef = true; ref = within; withinKind = "ref"; withinEcho = within; }
            else { selector = within; withinKind = "selector"; withinEcho = within; }
        } else if (refRaw != null && !refRaw.trim().isEmpty()) {
            useRef = true; ref = refRaw.trim(); withinKind = "ref"; withinEcho = ref;
        } else if (selectorRaw != null && !selectorRaw.trim().isEmpty()) {
            selector = selectorRaw.trim(); withinKind = "selector"; withinEcho = selector;
        }
        JsonObject raw;
        if (useRef) {
            raw = extractRef(session, ref, maxChars);
        } else {
            raw = extractSelector(session, selector, frame, maxChars);
        }
        return postProcess(raw, maxChars, withinKind, withinEcho);
    }

    private static JsonObject extractSelector(BrowserSession session, String selector, String frame, int maxChars) throws IOException {
        String expression;
        if (selector == null || selector.isEmpty()) {
            expression = "(function(){" + BrowserReliability.documentScript(frame)
                    + "var root=d.body||d.documentElement;return (" + EXTRACT_FN + ")(root," + maxChars + ");})()";
        } else {
            expression = "(function(){" + BrowserReliability.documentScript(frame)
                    + "var roots=deepQueryAll(d," + BrowserReliability.js(selector) + ");"
                    + "if(roots.length!==1)throw Error('within 选择器必须唯一匹配（匹配 '+roots.length+' 个）');"
                    + "return (" + EXTRACT_FN + ")(roots[0]," + maxChars + ");})()";
        }
        return BrowserReliability.object(session.inspect(expression));
    }

    private static JsonObject extractRef(BrowserSession session, String rawRef, int maxChars) throws IOException {
        AccessibilitySnapshot snapshot = session.enterContext("").snapshot;
        AccessibilitySnapshot.Ref target = snapshot == null ? null : snapshot.resolve(rawRef);
        if (target == null) throw new IOException("ref 不存在或快照已失效；请先执行 action=ax_snapshot，再提取该引用范围");
        JsonObject page = session.reliability().probe("", "", false);
        if (!snapshot.pageVersion().isEmpty() && !snapshot.pageVersion().equals(BrowserReliability.text(page, "pageVersion")))
            throw new IOException("stale_page: AX 快照生成后页面已变化，请重新执行 ax_snapshot；未执行");
        String group = "minion-extract-" + UUID.randomUUID();
        String frameSession = target.sessionFor(session.currentTabSessionId());
        try {
            session.preparePageScript();
            String objectId = session.resolveAxObject(target, group, frameSession);
            String function = "function(){" + BrowserDom.DEEP_JS
                    + "var root=this;return (" + EXTRACT_FN + ")(root," + maxChars + ");}";
            return session.callOn(group, frameSession, objectId, function);
        } finally {
            session.releaseScriptGroups(group, frameSession);
        }
    }

    private static JsonObject postProcess(JsonObject raw, int maxChars, String withinKind, String withinEcho) {
        String title = BrowserReliability.text(raw, "title");
        String url = BrowserReliability.text(raw, "url");
        String markdown = BrowserReliability.text(raw, "markdown");
        boolean truncated = BrowserReliability.bool(raw, "truncated");
        markdown = markdown.replace("\r\n", "\n").trim();
        if (markdown.length() > maxChars) {
            markdown = clipSafe(markdown, maxChars);
            truncated = true;
        }
        JsonObject out = new JsonObject();
        out.addProperty("status", "ok");
        out.addProperty("kind", "extract_content");
        out.addProperty("title", title);
        out.addProperty("url", url);
        out.addProperty("markdown", markdown);
        out.addProperty("chars", markdown.length());
        out.addProperty("maxChars", maxChars);
        out.addProperty("truncated", truncated);
        out.addProperty("empty", markdown.isEmpty());
        if (!withinKind.isEmpty()) {
            out.addProperty("within", withinEcho);
            out.addProperty("withinKind", withinKind);
        }
        if (truncated)
            out.addProperty("hint", "内容超过 maxChars，已按字符截断（不拆代理对）；可调大 maxChars 重新提取");
        else if (markdown.isEmpty())
            out.addProperty("hint", "没有提取到正文内容（可能页面没有主体文本，或 within 范围内只有噪音 / 脚本 / 样式）");
        return out;
    }

    /** 按字符数截断，末尾不能留下单独的高代理项（不拆代理对） */
    static String clipSafe(String text, int maxChars) {
        if (text == null) return "";
        if (text.length() <= maxChars) return text;
        int end = Math.max(0, maxChars);
        if (end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

}
