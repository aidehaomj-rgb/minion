package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** 主/子 Agent 共用的有界工具循环检测；合法轮询只在成功时豁免。 */
public final class ToolLoopDetector {
    public enum Level { NONE, WARN, BREAK }
    public static final class Decision {
        public final Level level;
        public final String message;
        private Decision(Level level,String message){this.level=level;this.message=message;}
        static final Decision NONE=new Decision(Level.NONE,"");
    }
    private static final class Entry {
        final String callKey,resultKey;
        int count;
        boolean warned;
        Entry(String callKey,String resultKey){this.callKey=callKey;this.resultKey=resultKey;}
    }
    private static final int WINDOW=16;
    private final Deque<Entry> window=new ArrayDeque<Entry>();
    private String lastFailureCall;
    private int consecutiveCallFailures;
    private boolean consecutiveFailureWarned;

    public Decision observe(ToolCall call,ToolResult result) {
        if(call==null||result==null)return Decision.NONE;
        String name=call.name==null?"":call.name.trim();
        String args=normalized(call.arguments);
        String callKey=name.toLowerCase(Locale.ROOT)+"\n"+digest(args);
        String resultKey=callKey+"\n"+result.ok+"\n"+digest(result.output==null?"":result.output);
        if(!result.ok) {
            if(callKey.equals(lastFailureCall))consecutiveCallFailures++;
            else {lastFailureCall=callKey;consecutiveCallFailures=1;consecutiveFailureWarned=false;}
        } else {
            lastFailureCall=null;consecutiveCallFailures=0;consecutiveFailureWarned=false;
            if(!ToolExecutionGuard.readOnly(name,parse(args)))window.clear();
        }
        Entry entry=null;
        for(Entry item:window)if(item.resultKey.equals(resultKey)){entry=item;break;}
        if(entry==null){entry=new Entry(callKey,resultKey);window.addLast(entry);}
        else {window.remove(entry);window.addLast(entry);}
        entry.count++;
        while(window.size()>WINDOW)window.removeFirst();
        int threshold=result.ok?4:3;
        if(result.ok&&polling(name,parse(args)))return Decision.NONE;
        boolean trigger=entry.count>=threshold||(!result.ok&&consecutiveCallFailures>=3);
        if(!trigger)return Decision.NONE;
        boolean warned=entry.warned||consecutiveFailureWarned;
        entry.warned=true;
        if(!result.ok)consecutiveFailureWarned=true;
        String reason=result.ok?"非轮询工具连续返回相同成功结果":"相同工具调用连续失败或重复返回相同错误";
        return new Decision(warned?Level.BREAK:Level.WARN,
                (warned?"[工具循环止损] ":"[工具循环纠偏] ")+name+"："+reason+"（第 "+Math.max(entry.count,consecutiveCallFailures)
                        +" 次）。"+(warned?"停止自动续跑，保留现场。":"不要原样重试；先核对结果、改变参数或改用其他方法。"));
    }

    private static JsonObject parse(String normalized) {
        try{return JsonParser.parseString(normalized).getAsJsonObject();}catch(RuntimeException bad){return new JsonObject();}
    }
    private static String normalized(String raw) {
        try{return canonical(JsonParser.parseString(raw==null||raw.trim().isEmpty()?"{}":raw)).toString();}
        catch(RuntimeException bad){return raw==null?"":raw.trim();}
    }
    private static JsonElement canonical(JsonElement value) {
        if(value==null||value.isJsonNull()||value.isJsonPrimitive())return value;
        if(value.isJsonArray()) {
            JsonArray out=new JsonArray();for(JsonElement item:value.getAsJsonArray())out.add(canonical(item));return out;
        }
        JsonObject out=new JsonObject();
        TreeMap<String,JsonElement> sorted=new TreeMap<String,JsonElement>();
        for(Map.Entry<String,JsonElement> entry:value.getAsJsonObject().entrySet())sorted.put(entry.getKey(),canonical(entry.getValue()));
        for(Map.Entry<String,JsonElement> entry:sorted.entrySet())out.add(entry.getKey(),entry.getValue());
        return out;
    }
    private static String digest(String value) {
        try {
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            StringBuilder out=new StringBuilder();
            for(byte b:sha.digest(value.getBytes(StandardCharsets.UTF_8)))out.append(String.format(Locale.ROOT,"%02x",b&255));
            return out.toString();
        } catch(java.security.GeneralSecurityException impossible){throw new IllegalStateException(impossible);}
    }
    private static boolean polling(String name,JsonObject args) {
        String lower=name.toLowerCase(Locale.ROOT);
        if("sleep".equals(lower)||"taskoutput".equals(lower))return true;
        String action=primitive(args,"action").toLowerCase(Locale.ROOT);
        if("process".equals(lower))return ArraysHolder.PROCESS.contains(action);
        if("agentcontrol".equals(lower))return "child_wait".equals(action)||"child_status".equals(action);
        if("browseraction".equals(lower))return action.startsWith("wait")||ArraysHolder.BROWSER.contains(action);
        return "window".equals(lower)&&action.startsWith("wait_");
    }
    private static String primitive(JsonObject args,String key) {
        if(args==null||!args.has(key)||!args.get(key).isJsonPrimitive())return "";
        try{return args.get(key).getAsString();}catch(RuntimeException bad){return "";}
    }
    private static final class ArraysHolder {
        static final List<String> PROCESS=Collections.unmodifiableList(new ArrayList<String>(java.util.Arrays.asList("wait","status","output")));
        static final List<String> BROWSER=Collections.unmodifiableList(new ArrayList<String>(java.util.Arrays.asList("network_idle","status","download_wait","paginate")));
    }
}
