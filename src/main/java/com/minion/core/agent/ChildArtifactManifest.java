package com.minion.core.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * 子任务结构化成果清单（子 Agent 写在输出目录里的 {@code *.manifest.json}）。
 * 只放出处和规模：查询条件只留摘要哈希，不保存 SQL 正文、账号、Cookie 或带密钥的 URL。
 */
public final class ChildArtifactManifest {
    public static final int SCHEMA_VERSION=1;
    public static final List<String> KINDS=unmodifiable("table","document","report");
    public static final List<String> SOURCE_TYPES=unmodifiable("site","file","sql","other");
    public static final List<String> STATUSES=unmodifiable("complete","partial");
    private static final Set<String> FIELDS=new LinkedHashSet<String>(java.util.Arrays.asList("schemaVersion","taskId","stepId","childId",
            "kind","attempt","siteId","sourceType","sourceLabel","queryDigest","artifactPath","sha256","status","rowCount","createdAt","truncated"));

    public int schemaVersion;
    public String taskId,stepId,childId,kind,siteId,sourceType,sourceLabel,queryDigest,artifactPath,sha256,status;
    /** 第几次尝试；由协调器按记录回填，清单自带时必须一致。 */
    public int attempt;
    public long rowCount,createdAt;
    public boolean truncated;

    /** 严格解析：出现约定之外的字段（例如查询正文）即拒绝，不猜它的含义。 */
    static ChildArtifactManifest parse(String json)throws IllegalArgumentException{
        JsonElement element;
        try{element=new JsonParser().parse(json);}
        catch(RuntimeException broken){throw new IllegalArgumentException("清单不是合法 JSON");}
        if(element==null||!element.isJsonObject())throw new IllegalArgumentException("清单必须是 JSON 对象");
        JsonObject o=element.getAsJsonObject();
        List<String> unknown=new ArrayList<String>();
        for(java.util.Map.Entry<String,JsonElement> e:o.entrySet())if(!FIELDS.contains(e.getKey()))unknown.add(e.getKey());
        if(!unknown.isEmpty())throw new IllegalArgumentException("清单含未约定字段: "+unknown+"（查询正文、账号等不得写入清单）");
        ChildArtifactManifest m=new ChildArtifactManifest();
        m.schemaVersion=(int)number(o,"schemaVersion",true);m.attempt=(int)number(o,"attempt",false);
        m.rowCount=number(o,"rowCount",false);m.createdAt=number(o,"createdAt",false);
        m.truncated=bool(o,"truncated");
        m.taskId=text(o,"taskId");m.stepId=text(o,"stepId");m.childId=text(o,"childId");m.kind=text(o,"kind");
        m.siteId=text(o,"siteId");m.sourceType=text(o,"sourceType");m.sourceLabel=text(o,"sourceLabel");
        m.queryDigest=text(o,"queryDigest");m.artifactPath=text(o,"artifactPath");m.sha256=text(o,"sha256");m.status=text(o,"status");
        return m;
    }
    private static final com.google.gson.Gson GSON=new com.google.gson.Gson();
    public ChildArtifactManifest copy(){return GSON.fromJson(GSON.toJson(this),ChildArtifactManifest.class);}

    private static long number(JsonObject o,String name,boolean required)throws IllegalArgumentException{
        if(!o.has(name)||o.get(name).isJsonNull()){if(required)throw new IllegalArgumentException("缺少 "+name);return 0;}
        JsonElement v=o.get(name);
        if(!v.isJsonPrimitive()||!v.getAsJsonPrimitive().isNumber())throw new IllegalArgumentException(name+" 必须是数字");
        double d=v.getAsDouble();
        if(d!=Math.rint(d)||d>Long.MAX_VALUE)throw new IllegalArgumentException(name+" 必须是整数");
        return (long)d;
    }
    private static boolean bool(JsonObject o,String name)throws IllegalArgumentException{
        if(!o.has(name)||o.get(name).isJsonNull())return false;
        JsonElement v=o.get(name);
        if(!v.isJsonPrimitive()||!v.getAsJsonPrimitive().isBoolean())throw new IllegalArgumentException(name+" 必须是布尔值");
        return v.getAsBoolean();
    }
    private static String text(JsonObject o,String name)throws IllegalArgumentException{
        if(!o.has(name)||o.get(name).isJsonNull())return null;
        JsonElement v=o.get(name);
        if(!v.isJsonPrimitive()||!v.getAsJsonPrimitive().isString())throw new IllegalArgumentException(name+" 必须是字符串");
        return v.getAsString();
    }
    private static List<String> unmodifiable(String... values){return java.util.Collections.unmodifiableList(java.util.Arrays.asList(values));}
}
