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
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 基于 JDK HttpURLConnection 的默认探针。地址只来自配置（job.probe.urlTemplate），模型给不了；
 * 只发 GET、不跟随重定向、响应最多读 64KB。提供方报告的失败、未知值和一切查询异常都算 unverifiable：
 * 失败不代表没有副作用，交给人判断。
 * 宿主可以在配置里给一个固定鉴权请求头（job.probe.headerName / headerValue，P3-3）：每次请求带一次。它的值是敏感凭证，
 * 这个类里没有任何地方把它写进返回字段、异常文本或日志；查询失败一律是固定的短原因码。
 */
public final class HttpExternalJobProbe implements ExternalJobProbe {
    static final String PLACEHOLDER="{externalInstanceId}";
    static final int MAX_BODY_BYTES=64*1024;
    private static final Pattern SAFE_FIELD=Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern SAFE_HEADER_NAME=Pattern.compile("[A-Za-z0-9-]{1,64}");
    private static final int MAX_HEADER_VALUE_CHARS=512;
    /** 不许由配置覆盖的请求头（不分大小写）：由 JDK 自己管，或者会改变连接行为 */
    private static final Set<String> FORBIDDEN_HEADER_NAMES=Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            "host","content-length","connection","transfer-encoding","upgrade","proxy-connection","accept")));
    private final String urlTemplate;
    private final int timeoutMs;
    private final String statusField;
    private final Set<String> doneValues,runningValues,notStartedValues;
    /** 宿主配置的固定鉴权请求头；两头都空 = 不带 */
    private final String headerName,headerValue;

    private HttpExternalJobProbe(String urlTemplate,int timeoutMs,String statusField,
                                 Set<String> doneValues,Set<String> runningValues,Set<String> notStartedValues,
                                 String headerName,String headerValue){
        this.urlTemplate=urlTemplate;this.timeoutMs=timeoutMs;this.statusField=statusField;
        this.doneValues=doneValues;this.runningValues=runningValues;this.notStartedValues=notStartedValues;
        this.headerName=headerName;this.headerValue=headerValue;
    }

    /** 配置不满足（开关关、模板空 / 缺占位符 / 不是 http(s)、状态字段名不安全、鉴权请求头配得不合规）时返回 null：功能保持关闭。 */
    public static HttpExternalJobProbe fromConfig(Config config){
        if(config==null||!config.jobProbeEnabled())return null;
        String template=config.jobProbeUrlTemplate();
        // 先拿一个 https 测试值顶替占位符来解析：占位符落在协议位置上的模板，代入之前看不出它会变成什么协议
        if(template.isEmpty()||!template.contains(PLACEHOLDER)||webUrl(template.replace(PLACEHOLDER,"https"))==null)return null;
        String field=config.jobProbeStatusField();
        if(!SAFE_FIELD.matcher(field).matches())return null;
        String headerName=config.jobProbeHeaderName(),headerValue=config.jobProbeHeaderValue();
        // 只配了值、没配名字：不知道该放到哪个头上，不装配。两头都空 = 不带请求头，照旧装配
        if(headerName.isEmpty()){if(!headerValue.isEmpty())return null;}
        else if(!validHeader(headerName,headerValue))return null;
        return new HttpExternalJobProbe(template,config.jobProbeTimeoutMs(),field,
                values(config.jobProbeDoneValues()),values(config.jobProbeRunningValues()),values(config.jobProbeNotStartedValues()),
                headerName,headerValue);
    }

    /** 配置的固定请求头合不合法：名字是 [A-Za-z0-9-]{1,64} 且不在禁止名单里；值非空（不只空白）、不超过 512 个字符、不含 ISO 控制字符 */
    private static boolean validHeader(String name,String value){
        if(!SAFE_HEADER_NAME.matcher(name).matches()||FORBIDDEN_HEADER_NAMES.contains(name.toLowerCase(Locale.ROOT)))return false;
        if(value.trim().isEmpty()||value.length()>MAX_HEADER_VALUE_CHARS)return false;
        for(int at=0;at<value.length();){
            int cp=value.codePointAt(at);
            if(Character.isISOControl(cp))return false;
            at+=Character.charCount(cp);
        }
        return true;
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
            if(!headerName.isEmpty())connection.setRequestProperty(headerName,headerValue);   // 宿主配置的固定鉴权请求头，只设一次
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
