package com.minion.core.tools.security;

import com.google.gson.JsonObject;
import com.minion.core.security.SecretRef;
import com.minion.core.security.SecretStore;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 密钥值永不回显；数据库等工具按 connectionRef 在内部读取。 */
public final class SecretsTool implements Tool {
    private final SecretStore store;
    public SecretsTool(SecretStore store){this.store=store;}
    @Override public String name(){return "Secrets";}
    @Override public String description(){return "本机加密密钥库：status/list/set/delete/exists；值不会在工具结果或日志中回显";}
    @Override public JsonObject schema(){return SchemaGenerator.objectSchema("密钥管理",new String[]{"action","name","value"},new String[]{"action"});}
    @Override public boolean isHighRisk(JsonObject args){String a=text(args,"action").toLowerCase(Locale.ROOT);return "set".equals(a)||"delete".equals(a);}
    @Override public ToolResult execute(JsonObject args)throws Exception{
        String a=text(args,"action").toLowerCase(Locale.ROOT),name=text(args,"name");
        if("status".equals(a))return ToolResult.success("加密密钥库: "+store.file()+"\n绑定当前 Windows 用户和电脑；工具输出不会显示明文");
        if("list".equals(a)){
            // cred. 开头的条目是 tools.json / mcp.json 里的凭据，由配置存储自动维护：不列明细，也不许在这里改
            List<String> names=new ArrayList<String>();int managed=0;
            for(String n:store.list())if(SecretRef.isManaged(n))managed++;else names.add(n);
            String own=names.isEmpty()?"密钥库为空":String.join("\n",names);
            return ToolResult.success(managed==0?own:own+"\n（另有 "+managed+" 条由 tools.json / mcp.json 自动管理的凭据，改对应配置即可，不在此列出）");
        }
        if("exists".equals(a))return ToolResult.success(store.get(name)==null?"不存在":"已配置");
        if("set".equals(a)||"delete".equals(a)){
            ToolResult refused=refuseManaged(name);
            if(refused!=null)return refused;
            if("set".equals(a)){String value=text(args,"value");if(value.isEmpty())return ToolResult.error("set 缺少 value");store.set(name,value);return ToolResult.success("已加密保存: "+name);}
            return ToolResult.success(store.delete(name)?"已删除: "+name:"密钥不存在: "+name);
        }
        return ToolResult.error("未知 action（支持 status/list/set/delete/exists）");
    }
    /** 配置存储自动管理的条目（cred. 前缀）不许经本工具改或删：改了会被下一次保存覆盖，删了会让对应密码变空 */
    static ToolResult refuseManaged(String name){return SecretRef.isManaged(name)?ToolResult.error("「"+name+"」是 tools.json / mcp.json 里的凭据，由配置自动维护：请改对应配置，不要在这里覆盖或删除"):null;}
    private static String text(JsonObject o,String k){return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";}
}
