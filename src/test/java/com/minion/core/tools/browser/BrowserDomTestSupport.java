package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;

import static org.junit.Assert.assertNotNull;

/**
 * 浏览器脚本测试用的 Nashorn 模拟 DOM（不是真实浏览器渲染证据）：支持开放 / 封闭 shadowRoot、简单 CSS 选择器、
 * 可见性、命中测试与基础事件属性。只给单测构造页面用。
 */
final class BrowserDomTestSupport {
    private BrowserDomTestSupport() { }

    static ScriptEngine engine() {
        ScriptEngine engine = new ScriptEngineManager().getEngineByName("nashorn");
        assertNotNull("这个 JDK 需要 Nashorn（JDK 8）", engine);
        return engine;
    }

    static String prelude() {
        return ""
                + "var clicked=null,__hit=null;\n"
                + "function T(t){return {nodeType:3,nodeValue:String(t),textContent:String(t),childNodes:[],children:[]};}\n"
                + "function matchesSel(el,sel){\n"
                + "  if(!el||el.nodeType!==1)return false;\n"
                + "  var parts=String(sel||'').split(',');\n"
                + "  for(var p=0;p<parts.length;p++){if(matchOne(el,parts[p]))return true;}\n"
                + "  return false;\n"
                + "}\n"
                + "function matchOne(el,part){\n"
                + "  part=String(part||'').trim();\n"
                + "  if(!part)return false;\n"
                + "  if(part==='*')return true;\n"
                + "  var i=0,m=/^[a-zA-Z][a-zA-Z0-9-]*/.exec(part);\n"
                + "  if(m){if(String(el.tagName).toLowerCase()!==m[0].toLowerCase())return false;i=m[0].length;}\n"
                + "  while(i<part.length){\n"
                + "    var ch=part.charAt(i);\n"
                + "    if(ch==='#'){m=/^#([A-Za-z0-9_-]+)/.exec(part.slice(i));if(!m)return false;if(String(el.id)!==m[1])return false;i+=m[0].length;}\n"
                + "    else if(ch==='.'){m=/^\\.([A-Za-z0-9_-]+)/.exec(part.slice(i));if(!m)return false;var cls=' '+String(el.className||'')+' ';if(cls.indexOf(' '+m[1]+' ')<0)return false;i+=m[0].length;}\n"
                + "    else if(ch==='['){m=/^\\[([^\\]=~^$*|]+)(?:(\\*?=)(?:\"([^\"]*)\"|'([^']*)'|([^\\]]*)))?\\]/.exec(part.slice(i));if(!m)return false;"
                + "      var name=m[1],op=m[2],val=m[3]!==undefined?m[3]:(m[4]!==undefined?m[4]:m[5]);var actual=el.getAttribute(name);"
                + "      if(op){if(actual===null)return false;if(op==='='&&String(actual)!==String(val))return false;if(op==='*='&&String(actual).indexOf(String(val))<0)return false;}else if(actual===null)return false;"
                + "      i+=m[0].length;}\n"
                + "    else return false;\n"
                + "  }\n"
                + "  return true;\n"
                + "}\n"
                + "function linkKids(parent,kids){\n"
                + "  if(!kids)return;\n"
                + "  for(var i=0;i<kids.length;i++){\n"
                + "    var k=kids[i];if(k===null||k===undefined)continue;\n"
                + "    if(typeof k==='string'||typeof k==='number')k=T(k);\n"
                + "    k.parentNode=parent;k.parentElement=(parent&&parent.nodeType===1)?parent:null;\n"
                + "    parent.childNodes.push(k);if(k.nodeType===1)parent.children.push(k);\n"
                + "  }\n"
                + "}\n"
                + "function S(host,kids){\n"
                + "  var sr={nodeType:11,host:host,children:[],childNodes:[],activeElement:null,_root:null};\n"
                + "  sr.getElementById=function(id){return lightById(this,id);};\n"
                + "  sr.elementFromPoint=function(x,y){return null;};\n"
                + "  linkKids(sr,kids);host.shadowRoot=sr;return sr;\n"
                + "}\n"
                + "function E(tag,attrs,kids,shadowKids){\n"
                + "  var el={nodeType:1,tagName:String(tag||'DIV').toUpperCase(),_attrs:attrs||{},children:[],childNodes:[],parentNode:null,parentElement:null,isConnected:true,style:{},id:'',className:'',value:undefined,disabled:false,readOnly:false,isContentEditable:false};\n"
                + "  for(var k in el._attrs){if(!el._attrs.hasOwnProperty(k))continue;var v=el._attrs[k];\n"
                + "    if(k==='id')el.id=String(v);else if(k==='class')el.className=String(v);else if(k==='value')el.value=String(v);\n"
                + "    else if(k==='style')el.style=v;else if(k==='disabled')el.disabled=!!v;else if(k==='readonly')el.readOnly=!!v;}\n"
                + "  el.getAttribute=function(n){return this._attrs[n]!==undefined?String(this._attrs[n]):null;};\n"
                + "  el.hasAttribute=function(n){return this._attrs[n]!==undefined;};\n"
                + "  el.matches=function(sel){return matchesSel(this,sel);};\n"
                + "  el.querySelectorAll=function(sel){return lightQueryAll(this,sel);};\n"
                + "  el.closest=function(sel){var n=this;while(n&&n.nodeType===1){if(n.matches(sel))return n;n=n.parentNode||n.host||null;}return null;};\n"
                + "  el.getBoundingClientRect=function(){return el._rect||{left:10,top:10,width:120,height:24,right:130,bottom:34};};\n"
                + "  el.getClientRects=function(){var r=this.getBoundingClientRect();return (r.width>0&&r.height>0)?[r]:[];};\n"
                + "  el.scrollIntoView=function(){};\n"
                + "  el.focus=function(){var root=this._root||this.ownerDocument;if(root&&root.nodeType===11)root.activeElement=this;if(root&&root.host&&this.ownerDocument)this.ownerDocument.activeElement=root.host;else if(this.ownerDocument)this.ownerDocument.activeElement=this;};\n"
                + "  el.click=function(){clicked=this;};\n"
                + "  el.contains=function(n){var c=n,guard=0;while(c&&guard++<2000){if(c===this)return true;c=c.parentNode||c.host||null;}return false;};\n"
                + "  el.getRootNode=function(){var c=this,guard=0;while(c._root&&c._root!==c&&guard++<100)c=c._root;return c;};\n"
                + "  if(attrs&&attrs.href!==undefined)el.href=String(attrs.href);\n"
                + "  if(shadowKids)S(el,shadowKids);\n"
                + "  linkKids(el,kids);\n"
                + "  return el;\n"
                + "}\n"
                + "function lightById(root,id){\n"
                + "  var kids=root&&root.children;if(!kids)return null;\n"
                + "  for(var i=0;i<kids.length;i++){var el=kids[i];if(!el)continue;if(String(el.id)===String(id))return el;var hit=lightById(el,id);if(hit)return hit;}\n"
                + "  return null;\n"
                + "}\n"
                + "function lightQueryAll(root,sel){\n"
                + "  var out=[];function walk(n){var kids=n&&n.children;if(!kids)return;for(var i=0;i<kids.length;i++){var el=kids[i];if(!el)continue;if(matchesSel(el,sel))out.push(el);walk(el);}}walk(root);return out;\n"
                + "}\n"
                + "function fillText(node){\n"
                + "  if(node.nodeType===3){node.textContent=node.nodeValue;return node.textContent;}\n"
                + "  var out='';if(node.childNodes)for(var i=0;i<node.childNodes.length;i++)out+=fillText(node.childNodes[i]);\n"
                + "  node.textContent=out;if(node.nodeType===1)node.innerText=out;return out;\n"
                + "}\n"
                + "function adopt(node,doc,root){\n"
                + "  node.ownerDocument=doc;node._root=root;\n"
                + "  if(node.shadowRoot){node.shadowRoot.ownerDocument=doc;node.shadowRoot._root=node.shadowRoot;\n"
                + "    for(var s=0;s<node.shadowRoot.childNodes.length;s++)adopt(node.shadowRoot.childNodes[s],doc,node.shadowRoot);fillText(node.shadowRoot);}\n"
                + "  if(node.childNodes)for(var i=0;i<node.childNodes.length;i++){var k=node.childNodes[i];k.parentNode=node;k.parentElement=node.nodeType===1?node:null;adopt(k,doc,root);}\n"
                + "  if(node.nodeType===1)fillText(node);\n"
                + "}\n"
                + "function D(kids){\n"
                + "  var doc={nodeType:9,_root:null,children:[],childNodes:[],title:'测试页',location:{href:'http://oa.corp/list'},activeElement:null,defaultView:null};\n"
                + "  doc._root=doc;\n"
                + "  doc.getElementById=function(id){return lightById(this,id);};\n"
                + "  doc.querySelectorAll=function(sel){return lightQueryAll(this,sel);};\n"
                + "  doc.elementFromPoint=function(x,y){return __hit;};\n"
                + "  linkKids(doc,kids);adopt(doc,doc,doc);fillText(doc);\n"
                + "  if(doc.children.length)doc.documentElement=doc.children[0];\n"
                + "  if(doc.documentElement&&doc.documentElement.children.length)doc.body=doc.documentElement.children[0];\n"
                + "  doc.defaultView={innerWidth:1280,innerHeight:720,scrollX:0,scrollY:0,\n"
                + "    getComputedStyle:function(el){var st=(el&&el._style)||{};return {display:st.display||'block',visibility:st.visibility||'visible',opacity:st.opacity===undefined?1:st.opacity};},\n"
                + "    Event:function(){},MouseEvent:function(){},MutationObserver:function(){this.observe=function(){};}};\n"
                + "  return doc;\n"
                + "}\n";
    }

    static JsonObject json(ScriptEngine engine, String js) throws Exception {
        return JsonParser.parseString(String.valueOf(engine.eval("JSON.stringify(" + js + ")"))).getAsJsonObject();
    }

    static String jsonString(ScriptEngine engine, String js) throws Exception {
        return String.valueOf(engine.eval("JSON.stringify(" + js + ")"));
    }
}
