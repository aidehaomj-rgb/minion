package com.minion.core.tools.browser;

/**
 * 穿透开放 Shadow DOM 的页面脚本辅助（2026-12-20 M2 余项）。
 *
 * <p>所有脚本都用纯 ES5 写：Chrome 109 和 JDK 8 的 Nashorn 都能跑（不用箭头函数、可选链、模板字符串）。
 * 它们定义在同一个 JS 作用域里，按普通函数声明提升；调用方把 {@link #DEEP_JS} 拼在脚本或函数的开头，
 * 再调用 deepQueryAll / deepQuery / deepById / deepActive / deepHit / deepText 等。</p>
 *
 * <p>封闭的 shadowRoot 在页面里读出来就是 null，这里自然查不到、也不报错；null 节点、缺少 children 的
 * 模拟 DOM（旧测试替身）都有兜底。</p>
 */
final class BrowserDom {
    private BrowserDom() { }

    static final String DEEP_JS =
            "function deepParent(n){if(!n)return null;var p=n.parentElement||null;if(p)return p;"
            + "try{var r=n.getRootNode&&n.getRootNode();if(r&&r.host)return r.host;}catch(e){}return null;}"
            + "function deepContains(a,n){var cur=n,guard=0;while(cur&&guard++<2000){if(cur===a)return true;"
            + "if(cur.parentNode)cur=cur.parentNode;else if(cur.host)cur=cur.host;else break;}return false;}"
            // 文档顺序遍历光 DOM 与每个元素开放的 shadowRoot；用到 children + matches，避免 querySelectorAll 不穿透与重复
            + "function deepQueryAll(root,sel){var out=[],seen=[];function add(el){if(!el)return;"
            + "for(var i=0;i<seen.length;i++)if(seen[i]===el)return;seen.push(el);out.push(el);}"
            + "var kidsProp=false;try{kidsProp=!!(root&&root.children);}catch(e0){kidsProp=false;}"
            + "if(kidsProp){var walk=function(node){var kids=null;try{kids=node.children;}catch(e1){kids=null;}"
            + "if(!kids)return;for(var i=0;i<kids.length;i++){var el=kids[i];if(!el)continue;"
            + "if(el.matches&&el.matches(sel))add(el);var sr=null;try{sr=el.shadowRoot||null;}catch(e2){sr=null;}"
            + "if(sr)walk(sr);walk(el);}};walk(root);return out;}"
            // 没有 children 的旧测试替身：各层 querySelectorAll 的结果合并，再补开放 shadowRoot，去重
            + "var seenRoots=[];function scan(container){if(!container)return;"
            + "for(var s=0;s<seenRoots.length;s++)if(seenRoots[s]===container)return;seenRoots.push(container);"
            + "var found=null;try{found=container.querySelectorAll?container.querySelectorAll(sel):null;}catch(e){throw e;}"
            + "if(found)for(var i=0;i<found.length;i++)add(found[i]);"
            + "var all=null;try{all=container.querySelectorAll?container.querySelectorAll('*'):null;}catch(e2){all=null;}"
            + "if(all)for(var j=0;j<all.length;j++){var node=all[j];if(!node)continue;"
            + "var sr=null;try{sr=node.shadowRoot||null;}catch(e3){sr=null;}if(sr)scan(sr);}}"
            + "scan(root);return out;}"
            + "function deepQuery(root,sel){var all=deepQueryAll(root,sel);return all.length?all[0]:null;}"
            + "function deepById(root,id){if(!root||!id)return null;"
            + "if(root.getElementById){try{var hit=root.getElementById(id);if(hit)return hit;}catch(e){}}"
            + "var kids=null;try{kids=root.children||null;}catch(e2){kids=null;}"
            + "if(kids){for(var i=0;i<kids.length;i++){var el=kids[i];if(!el)continue;if(el.id===id)return el;"
            + "var sr=null;try{sr=el.shadowRoot||null;}catch(e3){sr=null;}"
            + "if(sr){var nested=deepById(sr,id);if(nested)return nested;}"
            + "var deeper=deepById(el,id);if(deeper)return deeper;}}return null;}"
            + "function deepActive(doc){var d=doc||document,a=d?d.activeElement:null,guard=0;"
            + "while(a&&a.shadowRoot&&guard++<50){var next=a.shadowRoot.activeElement;if(!next||next===a)break;a=next;}return a;}"
            + "function deepHit(doc,x,y){var d=doc||document;if(!d||!d.elementFromPoint)return null;"
            + "var h=d.elementFromPoint(x,y),guard=0;while(h&&h.shadowRoot&&guard++<50){"
            + "var next=null;try{next=h.shadowRoot.elementFromPoint?h.shadowRoot.elementFromPoint(x,y):null;}catch(e){next=null;}"
            + "if(!next||next===h)break;h=next;}return h;}"
            // 收集节点文字（包括开放 shadowRoot 里的内容；不把 <slot> 的 assignedNodes 再收一遍，避免和宿主 innerText 重复）
            + "function deepText(node){if(!node)return '';var out=[];"
            + "function walk(n){if(!n)return;if(n.nodeType===3){out.push(String(n.nodeValue||''));return;}"
            + "if(n.nodeType===1){var t=String(n.tagName||'').toUpperCase();"
            + "if(t==='SCRIPT'||t==='STYLE'||t==='NOSCRIPT'||t==='TEMPLATE')return;}"
            + "var kids=null;try{if(n.shadowRoot&&n.shadowRoot.childNodes)kids=n.shadowRoot.childNodes;else kids=n.childNodes;}catch(e){kids=null;}"
            + "if(kids&&kids.length){for(var i=0;i<kids.length;i++)walk(kids[i]);}"
            + "else if(n.nodeType!==3){var fallback=n.innerText!==undefined?n.innerText:n.textContent;if(fallback)out.push(String(fallback));}}"
            + "walk(node);return out.join('');}"
            + "function deepShadowText(node){if(!node)return '';var parts=[];"
            + "function walk(n){var kids=null;try{kids=n&&n.children;}catch(e){kids=null;}if(!kids)return;"
            + "for(var i=0;i<kids.length;i++){var el=kids[i];if(!el)continue;"
            + "var sr=null;try{sr=el.shadowRoot||null;}catch(e2){sr=null;}"
            + "if(sr)parts.push(deepText(sr));walk(el);}}walk(node);return parts.join('\\n');}";
}
