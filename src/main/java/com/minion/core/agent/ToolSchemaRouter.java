package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.context.TokenCounter;
import java.util.*;
import java.util.regex.Pattern;

/** 请求级按需schema，不是权限系统。始终从已通过插件gate的schema选择，未知扩展保持兼容。 */
public final class ToolSchemaRouter {
    private static final Set<String> OFFICE=new HashSet<String>(Arrays.asList("excel","document"));
    private static final Set<String> DATABASE=new HashSet<String>(Arrays.asList("database","sqlite","dbmysql","dbpostgres","dboracle"));
    private static final Set<String> BROWSER=new HashSet<String>(Arrays.asList("browser","browseraction","browsereval","browserdebug","browserscreenshot","browserbatch"));
    private static final Set<String> COMPUTER_USE=new HashSet<String>(Arrays.asList("screen","mouse","keyboard","clipboard","window","computercontrol","computerbatch","launchapp"));
    // 预编译触发规则（hint 已转小写；英文短词带词边界，避免 load / download / webhook 误命中 oa / web / url）
    private static final Pattern OFFICE_PATTERN=Pattern.compile("excel|xlsx|csv|pandas|表格|统计|数据分析|word|docx|pdf|ofd|\\.gd\\b|书生|ppt|幻灯|文档|材料|报告");
    private static final Pattern DATABASE_PATTERN=Pattern.compile("sql|数据库|sqlite|oracle|mysql|postgres");
    private static final Pattern BROWSER_PATTERN=Pattern.compile(
            "浏览器|网页|页面|网站|网址|页签|标签页|前端|门户|内网系统|审批系统|站点档案|表单|抓取|爬取|打开链接|点击链接"
            + "|https?://|(?<![a-z0-9_])(?:chrome|html|url|web|dom|xpath|cdp|cookie|oa|browser|browseraction|browserbatch|browsereval|browserdebug|browserscreenshot)(?![a-z0-9_])");
    private static final Pattern COMPUTER_USE_PATTERN=Pattern.compile(
            "桌面|屏幕|截屏|截图|窗口|鼠标|键盘|剪贴板|粘贴板|快捷键|控件|政务微信|关信|微信|钉钉|企微|记事本|电脑操作|操作电脑|操控桌面|启动软件|打开软件|打开应用|启动应用|桌面客户端"
            + "|(?<![a-z0-9_])(?:desktop|screenshot|mouse|keyboard|clipboard|hotkey|hwnd|uia|notepad|gui|computeruse|computer_use|computercontrol|computerbatch|launchapp)(?![a-z0-9_])");
    private static final Pattern ARTWORK_PATTERN=Pattern.compile("绘图|画图|图片|海报|图表|柱状图|折线图|饼图|统计图|可视化|封面|svg|png|生图");
    private static final Pattern CODE_PATTERN=Pattern.compile("代码|开发|编程|函数|引用|重构|源码|java|python|typescript|javascript|bug|测试|code|symbol|reference");

    private final Set<String> requested=new LinkedHashSet<String>();
    private String signature="";
    private final Map<String,JsonObject> catalogue=new LinkedHashMap<String,JsonObject>();
    private int cacheHits,available=-1,selected=-1,beforeTokens=-1,afterTokens=-1;
    /** 上一次 refresh 时序列化出来的完整 schema 集合的 token 估算；缓存命中时直接复用。
     *  refresh() 仍会序列化一次算 SHA-256 摘要；这里消除的是 select() 中原先第二次重复序列化与 TokenCounter.estimate。 */
    private int cachedBeforeTokens=-1;
    public static boolean isHeavyToolName(String name) {
        if(name==null)return false;
        String key=name.trim().toLowerCase(Locale.ROOT);
        return OFFICE.contains(key)||DATABASE.contains(key)||BROWSER.contains(key)||COMPUTER_USE.contains(key)
                ||"artwork".equals(key)||"chart".equals(key)||"codeindex".equals(key);
    }
    public synchronized Set<String> requestedNames(){return new LinkedHashSet<String>(requested);}
    public synchronized void reset(){requested.clear();}
    public synchronized void remember(String name){
        if(name==null)return;
        String key=name.trim().toLowerCase(Locale.ROOT);
        if(!key.isEmpty()&&requested.size()<512)requested.add(key);
    }
    public synchronized List<JsonObject> select(List<JsonObject> enabled,String currentTask) {
        refresh(enabled);String hint=currentTask==null?"":currentTask.toLowerCase(Locale.ROOT);
        boolean office=OFFICE_PATTERN.matcher(hint).find(),
                database=DATABASE_PATTERN.matcher(hint).find(),
                browser=BROWSER_PATTERN.matcher(hint).find(),
                computerUse=COMPUTER_USE_PATTERN.matcher(hint).find(),
                artwork=ARTWORK_PATTERN.matcher(hint).find(),
                code=CODE_PATTERN.matcher(hint).find();
        List<JsonObject> result=new ArrayList<JsonObject>();
        for(Map.Entry<String,JsonObject> item:catalogue.entrySet()) {
            String name=item.getKey();
            boolean heavy=OFFICE.contains(name)||DATABASE.contains(name)||BROWSER.contains(name)||COMPUTER_USE.contains(name)
                    ||"artwork".equals(name)||"chart".equals(name)||"codeindex".equals(name);
            if(!heavy||requested.contains(name)||(office&&OFFICE.contains(name))||(database&&DATABASE.contains(name))
                    ||(browser&&BROWSER.contains(name))||(computerUse&&COMPUTER_USE.contains(name))
                    ||(artwork&&("artwork".equals(name)||"chart".equals(name)))||(code&&"codeindex".equals(name)))
                result.add(item.getValue().deepCopy());
        }
        available=catalogue.size();selected=result.size();
        if(cachedBeforeTokens<0)cachedBeforeTokens=estimate(enabled);
        beforeTokens=cachedBeforeTokens;afterTokens=TokenCounter.estimate(result.toString());return result;
    }
    private static int estimate(List<JsonObject> enabled){
        return TokenCounter.estimate(enabled==null?"[]":enabled.toString());
    }
    private void refresh(List<JsonObject> enabled) {
        List<JsonObject> safe=enabled==null?Collections.<JsonObject>emptyList():enabled;
        String serialized=safe.toString();
        String next=StopGate.digest(serialized);
        if(next.equals(signature)){cacheHits++;return;}
        signature=next;catalogue.clear();
        for(JsonObject schema:safe){
            if(schema==null||!schema.has("function")||!schema.get("function").isJsonObject())continue;
            JsonObject fn=schema.getAsJsonObject("function");
            if(!fn.has("name")||fn.get("name").isJsonNull()||!fn.get("name").isJsonPrimitive())continue;
            String name;
            try{name=fn.get("name").getAsString();}catch(RuntimeException invalid){continue;}
            if(name==null||name.trim().isEmpty())continue;
            catalogue.put(name.trim().toLowerCase(Locale.ROOT),schema.deepCopy());
        }
        cachedBeforeTokens=TokenCounter.estimate(serialized);
    }
    public synchronized JsonObject discover(List<JsonObject> enabled,String query,String names,int offset,int limit) {
        refresh(enabled);JsonObject out=new JsonObject();JsonArray chosen=new JsonArray(),matches=new JsonArray();
        for(String name:(names==null?"":names).split("[,，;；\\s]+"))if(!name.isEmpty()) {
            String key=name.trim().toLowerCase(Locale.ROOT);if(key.isEmpty())continue;
            if(!catalogue.containsKey(key))throw new IllegalArgumentException("工具不存在或已停用: "+name);
            remember(key);chosen.add(catalogue.get(key).getAsJsonObject("function").get("name").getAsString());
        }
        String needle=query==null?"":query.trim().toLowerCase(Locale.ROOT);int index=0,total=0;
        for(Map.Entry<String,JsonObject> item:catalogue.entrySet()) {
            JsonObject fn=item.getValue().getAsJsonObject("function");
            String description=fn.has("description")&&!fn.get("description").isJsonNull()&&fn.get("description").isJsonPrimitive()
                    ?fn.get("description").getAsString():"";
            if(!needle.isEmpty()&&!item.getKey().contains(needle)&&!description.toLowerCase(Locale.ROOT).contains(needle))continue;
            if(index++>=Math.max(0,offset)&&matches.size()<Math.max(1,Math.min(20,limit))) {
                JsonObject row=new JsonObject();row.add("name",fn.get("name").deepCopy());
                row.addProperty("description",truncateDescription(description,220));matches.add(row);
                if(!needle.isEmpty())remember(item.getKey());
            }total++;
        }
        out.add("selected",chosen);out.add("matches",matches);out.addProperty("total",total);out.addProperty("nextOffset",Math.min(total,Math.max(0,offset)+matches.size()));
        out.addProperty("meaning","匹配或显式选择的工具完整schema将在下次请求提供；不改变权限/插件开关，不执行工具");return out;
    }
    /** 按字符上限截断；若切点恰落在代理对中间（末位是高代理），回退一位，不产生孤立代理 */
    private static String truncateDescription(String description,int max) {
        if(description==null||description.length()<=max)return description;
        int end=Math.max(0,max);
        if(end>0&&Character.isHighSurrogate(description.charAt(end-1)))end--;
        return description.substring(0,end);
    }
    public synchronized JsonObject stats(){JsonObject out=new JsonObject();out.addProperty("available",available);out.addProperty("selected",selected);out.addProperty("cacheHits",cacheHits);out.addProperty("estimatedSchemaTokensBefore",beforeTokens);out.addProperty("estimatedSchemaTokensAfter",afterTokens);out.addProperty("tokenScope","local_estimate_not_server_usage");return out;}
}
