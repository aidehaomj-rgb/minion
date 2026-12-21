package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** 网页调试：网络、响应正文、控制台、页面与审计。 */
public class BrowserDebugTool implements Tool {
    private final BrowserManager browser;
    private final BrowserTabHandle handle;
    private final ConfirmGate confirmGate;
    public BrowserDebugTool(BrowserManager browser){this(browser,null);}
    public BrowserDebugTool(BrowserManager browser,BrowserTabHandle handle){this(browser,handle,null);}
    public BrowserDebugTool(BrowserManager browser,BrowserTabHandle handle,ConfirmGate confirmGate){this.browser=browser;this.handle=handle;this.confirmGate=confirmGate;}
    @Override public String name(){return "BrowserDebug";}
    @Override public String description(){return "只读调试：network(urlContains/statusMin/failedOnly)、response_body(requestId,maxChars)、console、page、audit；正文脱敏截断，base64不回显。";}
    @Override public JsonObject schema(){
        JsonObject out=SchemaGenerator.objectSchema("浏览器只读调试",new String[]{"action","limit","requestId","maxChars","urlContains","statusMin","failedOnly"},new String[]{"action"});
        JsonObject p=out.getAsJsonObject("properties");
        p.getAsJsonObject("limit").addProperty("type","integer");p.getAsJsonObject("maxChars").addProperty("type","integer");
        p.getAsJsonObject("statusMin").addProperty("type","integer");p.getAsJsonObject("failedOnly").addProperty("type","boolean");return out;
    }
    @Override public boolean isReadOnly(JsonObject args){return readOnlyAction(args);}
    public static boolean readOnlyAction(JsonObject args){
        if(args==null)return false;
        for(String key:new String[]{"requestId","urlContains","limit","maxChars","statusMin","failedOnly"})
            if(args.has(key)&&!args.get(key).isJsonNull()&&!args.get(key).isJsonPrimitive())return false;
        String action=scalar(args,"action");
        return action!=null&&Arrays.asList("network","console","page","audit","response_body").contains(action.toLowerCase(java.util.Locale.ROOT));
    }
    private static String scalar(JsonObject args,String key){
        if(args==null||!args.has(key)||args.get(key).isJsonNull())return null;
        JsonElement value=args.get(key);if(!value.isJsonPrimitive())return null;
        try{return value.getAsString();}catch(RuntimeException bad){return null;}
    }
    private ToolResult validate(JsonObject args) {
        for(String key:new String[]{"action","requestId","urlContains","limit","maxChars","statusMin","failedOnly"})
            if(args.has(key)&&!args.get(key).isJsonNull()&&!args.get(key).isJsonPrimitive())
                return ToolResult.errorWithoutSideEffects(key+" 必须是标量，不能是数组或对象");
        String action=scalar(args,"action");if(action==null||action.trim().isEmpty())return ToolResult.errorWithoutSideEffects("缺少有效 action 参数");
        if("response_body".equalsIgnoreCase(action)&&(scalar(args,"requestId")==null||scalar(args,"requestId").trim().isEmpty()))
            return ToolResult.errorWithoutSideEffects("response_body 需要非空标量 requestId");
        return null;
    }
    @Override public ToolResult execute(JsonObject args){
        ToolResult invalid=validate(args);if(invalid!=null)return invalid;
        final String action=scalar(args,"action").toLowerCase(java.util.Locale.ROOT);
        final int limit=ToolArguments.integer(args,"limit",50);
        if("audit".equals(action))return audit(Math.max(1,Math.min(100,limit)));
        BrowserSession session=browser.session();if(session==null)return ToolResult.error(BrowserManager.NOT_READY);
        ToolResult out;
        try {
            out=BrowserTabHandle.around(handle,"debug_"+BrowserTabHandle.safeLabel(action),()->session.withHandle(handle,new BrowserSession.TabCall<ToolResult>(){
                @Override public ToolResult run() throws IOException {
                    if("network".equals(action))return ToolResult.success(session.debugNetwork(limit,scalar(args,"urlContains")==null?"":scalar(args,"urlContains"),
                            ToolArguments.integer(args,"statusMin",0),ToolArguments.bool(args,"failedOnly",false)));
                    if("response_body".equals(action))return ToolResult.success(session.responseBody(scalar(args,"requestId"),ToolArguments.integer(args,"maxChars",4000)));
                    if("console".equals(action))return ToolResult.success(session.debugConsole(limit));
                    if("page".equals(action))return ToolResult.success(session.pageInfo());
                    return ToolResult.errorWithoutSideEffects("未知 action: "+action+"（支持 network/response_body/console/page/audit）");
                }
            }));
        }catch(IOException e){out=ToolResult.error(e.getMessage());}catch(RuntimeException e){throw e;}catch(Exception e){out=ToolResult.error(e.toString());}
        BrowserAudit.note(browser,confirmGate,session.currentPageUrl(),name(),args,out.ok);return out;
    }
    private ToolResult audit(int limit){
        BrowserAudit audit=browser.boundAudit();if(audit==null)return ToolResult.error("没有审计可看：这个会话的浏览器工具不是由插件建出来的，这次运行没有挂审计");
        try {List<String> lines=audit.tail(limit);if(lines.isEmpty())return ToolResult.success("审计里还没有记录（"+audit.file()+"）");
            StringBuilder out=new StringBuilder("最近 "+lines.size()+" 条（"+audit.file()+"，每行一条 JSON）\n");for(String line:lines)out.append(line).append('\n');return ToolResult.success(out.toString());
        }catch(IOException e){return ToolResult.error("读审计失败: "+e.getMessage());}
    }
}
