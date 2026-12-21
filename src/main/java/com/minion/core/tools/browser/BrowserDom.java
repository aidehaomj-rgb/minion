package com.minion.core.tools.browser;

/**
 * 穿透开放 Shadow DOM 的页面脚本辅助（2026-12-20 M2 余项）。
 *
 * <p>所有脚本都用纯 ES5 写：Chrome 109 和 JDK 8 的 Nashorn 都能跑（不用箭头函数、可选链、模板字符串）。
 * 它们定义在同一个 JS 作用域里，按普通函数声明提升；调用方把 {@link #DEEP_JS} 拼在脚本或函数的开头，
 * 再调用 deepQueryAll / deepQuery / deepById / deepActive / deepHit / deepText 等。</p>
 *
 * <p>封闭的 shadowRoot 在页面里读出来就是 null，这里自然查不到、也不报错；null 节点、缺少 children 的
 * 模拟 DOM（旧测试替身）都有兜底。查找有深度上限（256）并用 Set / 唯一 expando 键 O(1) 去重，
 * deepQuery 命中首个立即短路；deepText / deepShadowText 跳过 display:none / visibility:hidden。</p>
 */
final class BrowserDom {
    private BrowserDom() { }

    static final String DEEP_JS =
            "var deepMaxDepth=256,deepSeenSeq=0;"
            + "function deepSeen(){try{if(typeof Set==='function'){var s=new Set();if(s&&s.add&&s.has)return {has:function(x){return s.has(x);},add:function(x){s.add(x);},clear:function(){if(s.clear)s.clear();}};}}catch(e){}"
            + "var k='__minionDeepSeen_'+(++deepSeenSeq),marked=[];return {has:function(x){try{return !!(x&&x[k]);}catch(e){return false;}},"
            + "add:function(x){try{if(!x[k]){x[k]=true;marked.push(x);}}catch(e){}},clear:function(){for(var i=0;i<marked.length;i++){try{delete marked[i][k];}catch(e){}}}};}"
            + "function deepParent(n){if(!n)return null;var p=n.parentElement||null;if(p)return p;"
            + "try{var r=n.getRootNode&&n.getRootNode();if(r&&r.host)return r.host;}catch(e){}return null;}"
            + "function deepContains(a,n){var cur=n,guard=0;while(cur&&guard++<2000){if(cur===a)return true;"
            + "if(cur.parentNode)cur=cur.parentNode;else if(cur.host)cur=cur.host;else break;}return false;}"
            + "function deepHidden(n){if(!n)return false;var cur=n;if(cur.nodeType===11&&cur.host)cur=cur.host;else if(cur.nodeType===3)cur=cur.parentElement||deepParent(cur);"
            + "var guard=0;while(cur&&cur.nodeType===1&&guard++<deepMaxDepth){try{var w=(cur.ownerDocument&&cur.ownerDocument.defaultView)||(typeof document!=='undefined'&&document.defaultView)||null;"
            + "if(w&&w.getComputedStyle){var s=w.getComputedStyle(cur);if(s&&(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse'))return true;}}catch(e){}cur=deepParent(cur);}return false;}"
            // 文档顺序遍历光 DOM 与每个元素开放的 shadowRoot；Set/expando O(1) 去重 + 深度上限 + 不越过隐藏子树
            + "function deepQueryAll(root,sel){var out=[];if(!root)return out;var seen=deepSeen();"
            + "try{function add(el){if(!el||seen.has(el))return;seen.add(el);out.push(el);}"
            + "var kidsProp=false;try{kidsProp=!!(root&&root.children);}catch(e0){kidsProp=false;}"
            + "if(kidsProp){var walk=function(node,depth){if(!node||depth>deepMaxDepth)return;var kids=null;try{kids=node.children;}catch(e1){kids=null;}"
            + "if(!kids)return;for(var i=0;i<kids.length;i++){var el=kids[i];if(!el)continue;"
            + "if(el.matches&&el.matches(sel))add(el);var sr=null;try{sr=el.shadowRoot||null;}catch(e2){sr=null;}"
            + "if(sr)walk(sr,depth+1);walk(el,depth+1);}};walk(root,0);return out;}"
            // 没有 children 的旧测试替身：各层 querySelectorAll 的结果合并，再补开放 shadowRoot，去重
            + "var seenRoots=deepSeen();try{var scan=function(container,depth){if(!container||depth>deepMaxDepth||seenRoots.has(container))return;"
            + "seenRoots.add(container);var found=null;try{found=container.querySelectorAll?container.querySelectorAll(sel):null;}catch(e){throw e;}"
            + "if(found)for(var i=0;i<found.length;i++)add(found[i]);"
            + "var all=null;try{all=container.querySelectorAll?container.querySelectorAll('*'):null;}catch(e2){all=null;}"
            + "if(all)for(var j=0;j<all.length;j++){var node=all[j];if(!node)continue;"
            + "var sr=null;try{sr=node.shadowRoot||null;}catch(e3){sr=null;}if(sr)scan(sr,depth+1);}};"
            + "scan(root,0);return out;}finally{seenRoots.clear();}}finally{seen.clear();}}"
            + "function deepQuery(root,sel){if(!root)return null;var seen=deepSeen();"
            + "try{var kidsProp=false;try{kidsProp=!!(root&&root.children);}catch(e0){kidsProp=false;}"
            + "if(kidsProp){var found=null;var walk=function(node,depth){if(!node||depth>deepMaxDepth||found)return;"
            + "var kids=null;try{kids=node.children;}catch(e1){kids=null;}if(!kids)return;"
            + "for(var i=0;i<kids.length;i++){var el=kids[i];if(!el||seen.has(el))continue;seen.add(el);"
            + "if(el.matches&&el.matches(sel)){found=el;return;}var sr=null;try{sr=el.shadowRoot||null;}catch(e2){sr=null;}"
            + "if(sr){walk(sr,depth+1);if(found)return;}walk(el,depth+1);if(found)return;}};walk(root,0);return found;}"
            + "var seenRoots=deepSeen();try{var scan=function(container,depth){if(!container||depth>deepMaxDepth||seenRoots.has(container))return null;"
            + "seenRoots.add(container);var found=null;try{found=container.querySelectorAll?container.querySelectorAll(sel):null;}catch(e){throw e;}"
            + "if(found&&found.length)return found[0];var all=null;try{all=container.querySelectorAll?container.querySelectorAll('*'):null;}catch(e2){all=null;}"
            + "if(all)for(var j=0;j<all.length;j++){var node=all[j];if(!node)continue;"
            + "var sr=null;try{sr=node.shadowRoot||null;}catch(e3){sr=null;}if(sr){var hit=scan(sr,depth+1);if(hit)return hit;}}return null;};"
            + "return scan(root,0);}finally{seenRoots.clear();}}finally{seen.clear();}}"
            + "function deepById(root,id){if(!root||!id)return null;"
            + "var hasKids=false;try{hasKids=!!(root.children&&root.children.length);}catch(e0){hasKids=false;}"
            + "if(!hasKids&&root.getElementById){try{var hit=root.getElementById(id);if(hit)return hit;}catch(e){}}"
            + "var seen=deepSeen();try{var found=null;var walk=function(node,depth){if(!node||depth>deepMaxDepth||found)return;"
            + "var kids=null;try{kids=node.children||null;}catch(e2){kids=null;}if(!kids)return;"
            + "for(var i=0;i<kids.length;i++){var el=kids[i];if(!el||seen.has(el))continue;seen.add(el);"
            + "if(el.id===id){found=el;return;}var sr=null;try{sr=el.shadowRoot||null;}catch(e3){sr=null;}"
            + "if(sr){walk(sr,depth+1);if(found)return;}walk(el,depth+1);if(found)return;}};"
            + "walk(root,0);return found;}finally{seen.clear();}}"
            + "function deepActive(doc){var d=doc||document,a=d?d.activeElement:null,guard=0;"
            + "while(a&&a.shadowRoot&&guard++<50){var next=a.shadowRoot.activeElement;if(!next||next===a)break;a=next;}return a;}"
            + "function deepHit(doc,x,y){var d=doc||document;if(!d||!d.elementFromPoint)return null;"
            + "var h=d.elementFromPoint(x,y),guard=0;while(h&&h.shadowRoot&&guard++<50){"
            + "var next=null;try{next=h.shadowRoot.elementFromPoint?h.shadowRoot.elementFromPoint(x,y):null;}catch(e){next=null;}"
            + "if(!next||next===h)break;h=next;}return h;}"
            // 收集节点文字（包括开放 shadowRoot 里的内容；不把 <slot> 的 assignedNodes 再收一遍，避免和宿主 innerText 重复；
            // 过滤 display:none / visibility:hidden，避免 wait_text 把隐藏文字当成渲染可见）
            + "function deepText(node){if(!node)return '';var out=[];"
            + "function walk(n,depth){if(!n||depth>deepMaxDepth)return;if(deepHidden(n))return;"
            + "if(n.nodeType===3){out.push(String(n.nodeValue||''));return;}"
            + "if(n.nodeType===1){var t=String(n.tagName||'').toUpperCase();"
            + "if(t==='SCRIPT'||t==='STYLE'||t==='NOSCRIPT'||t==='TEMPLATE')return;}"
            + "var kids=null;try{if(n.shadowRoot&&n.shadowRoot.childNodes)kids=n.shadowRoot.childNodes;else kids=n.childNodes;}catch(e){kids=null;}"
            + "if(kids&&kids.length){for(var i=0;i<kids.length;i++)walk(kids[i],depth+1);}"
            + "else if(n.nodeType!==3){var fallback=n.innerText!==undefined?n.innerText:n.textContent;if(fallback)out.push(String(fallback));}}"
            + "walk(node,0);return out.join('');}"
            + "function deepShadowText(node){if(!node)return '';var parts=[];"
            + "function walk(n,depth){if(!n||depth>deepMaxDepth)return;var kids=null;try{kids=n&&n.children;}catch(e){kids=null;}if(!kids)return;"
            + "for(var i=0;i<kids.length;i++){var el=kids[i];if(!el||deepHidden(el))continue;"
            + "var sr=null;try{sr=el.shadowRoot||null;}catch(e2){sr=null;}"
            + "if(sr){var st=deepText(sr);if(st)parts.push(st);}walk(el,depth+1);}}walk(node,0);return parts.join('\\n');}";
}
