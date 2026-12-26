package com.minion.core.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 基于 JDK HttpURLConnection 的默认探针。地址只来自配置（job.probe.urlTemplate），模型给不了；
 * 只发 GET、不跟随重定向、响应最多读 64KB。提供方报告的失败、未知值和一切查询异常都算 unverifiable：
 * 失败不代表没有副作用，交给人判断。
 */
public final class HttpExternalJobProbe implements ExternalJobProbe {
    static final String PLACEHOLDER="{externalInstanceId}";
    static final int MAX_BODY_BYTES=64*1024;
    private static final Pattern SAFE_FIELD=Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private final String urlTemplate;
    private final int timeoutMs;
    private final String statusField;
    private final Set<String> doneValues,runningValues,notStartedValues;

    private HttpExternalJobProbe(String urlTemplate,int timeoutMs,String statusField,
                                 Set<String> doneValues,Set<String> runningValues,Set<String> notStartedValues){
        this.urlTemplate=urlTemplate;this.timeoutMs=timeoutMs;this.statusField=statusField;
        this.doneValues=doneValues;this.runningValues=runningValues;this.notStartedValues=notStartedValues;
    }

    /** 配置不满足（开关关、模板空 / 缺占位符 / 不是 http(s)、状态字段名不安全）时返回 null：功能保持关闭。 */
    public static HttpExternalJobProbe fromConfig(Config config){
        if(config==null||!config.jobProbeEnabled())return null;
        String template=config.jobProbeUrlTemplate();
        // 先拿一个 https 测试值顶替占位符来解析：占位符落在协议位置上的模板，代入之前看不出它会变成什么协议
        if(template.isEmpty()||!template.contains(PLACEHOLDER)||webUrl(template.replace(PLACEHOLDER,"https"))==null)return null;
        String field=config.jobProbeStatusField();
        if(!SAFE_FIELD.matcher(field).matches())return null;
        return new HttpExternalJobProbe(template,config.jobProbeTimeoutMs(),field,
                values(config.jobProbeDoneValues()),values(config.jobProbeRunningValues()),values(config.jobProbeNotStartedValues()));
    }

    @Override public Result probe(String externalInstanceId,String jobKind){
        if(externalInstanceId==null||externalInstanceId.trim().isEmpty())
            return Result.unverifiable("missing_external_id",System.currentTimeMillis());
        HttpURLConnection connection=null;
        try {
            URL url=new URL(urlTemplate.replace(PLACEHOLDER,URLEncoder.encode(externalInstanceId,"UTF-8")));
            // 代入真实值之后再核一次协议：file: / jar: 在打开连接之前就拒掉，不读本地文件
            if(!isWeb(url))return Result.unverifiable("unsupported_protocol",System.currentTimeMillis());
            connection=(HttpURLConnection)url.openConnection(Proxy.NO_PROXY);
            connection.setRequestMethod("GET");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept","application/json");
            connection.setRequestProperty("Connection","close");
            int code=connection.getResponseCode();
            if(code<200||code>=300)return Result.unverifiable("http_"+code,System.currentTimeMillis());
            byte[] body=readBounded(connection.getInputStream(),MAX_BODY_BYTES);
            if(body.length>MAX_BODY_BYTES)return Result.unverifiable("response_too_large",System.currentTimeMillis());
            return classify(new String(body,StandardCharsets.UTF_8));
        }catch(SocketTimeoutException timedOut){
            return Result.unverifiable("timeout",System.currentTimeMillis());
        }catch(IOException|RuntimeException failed){
            return Result.unverifiable("probe_error",System.currentTimeMillis());
        }finally{
            if(connection!=null)connection.disconnect();
        }
    }

    private Result classify(String body){
        long now=System.currentTimeMillis();
        JsonElement root;
        try{root=JsonParser.parseString(body);}
        catch(RuntimeException notJson){return Result.unverifiable("invalid_json",now);}
        if(!root.isJsonObject())return Result.unverifiable("invalid_json",now);
        JsonElement status=root.getAsJsonObject().get(statusField);
        if(status==null||!status.isJsonPrimitive())return Result.unverifiable("provider_state_unmapped",now);
        String key=status.getAsString().trim().toLowerCase(Locale.ROOT);
        String state,reason;
        if(doneValues.contains(key)){state=CONFIRMED_DONE;reason="provider_done";}
        else if(runningValues.contains(key)){state=STILL_RUNNING;reason="provider_running";}
        else if(notStartedValues.contains(key)){state=CONFIRMED_NOT_STARTED;reason="provider_not_started";}
        else{state=UNVERIFIABLE;reason="provider_state_unmapped";}
        return Result.of(state,status.getAsString(),reason,now);
    }

    private static boolean isWeb(URL url){
        return "http".equals(url.getProtocol())||"https".equals(url.getProtocol());
    }

    private static URL webUrl(String spec){
        try{URL url=new URL(spec);return isWeb(url)?url:null;}
        catch(MalformedURLException invalid){return null;}
    }

    private static Set<String> values(String csv){
        Set<String> out=new LinkedHashSet<String>();
        if(csv!=null)for(String part:csv.split(",")){String value=part.trim().toLowerCase(Locale.ROOT);if(!value.isEmpty())out.add(value);}
        return Collections.unmodifiableSet(out);
    }

    /** 最多读到 limit+1 字节：多出的 1 个字节只为让调用方认出「超限」，不把整个响应读进内存。 */
    private static byte[] readBounded(InputStream in,int limit) throws IOException {
        try(InputStream body=in){
            ByteArrayOutputStream buffer=new ByteArrayOutputStream();
            byte[] chunk=new byte[4096];
            int n;
            while(buffer.size()<=limit&&(n=body.read(chunk))!=-1)buffer.write(chunk,0,Math.min(n,limit+1-buffer.size()));
            return buffer.toByteArray();
        }
    }
}
