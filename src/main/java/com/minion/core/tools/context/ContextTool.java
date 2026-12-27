package com.minion.core.tools.context;

import com.minion.core.tools.ToolArguments;

import com.google.gson.JsonObject;
import com.minion.core.agent.Session;
import com.minion.core.context.TokenCounter;
import com.minion.core.config.Config;
import com.minion.core.llm.Message;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;

/** 给模型和用户提供可解释的上下文占用与组成。 */
public final class ContextTool implements Tool {
    private final Session session; private volatile int maxTokens; private final Config config;
    public ContextTool(Session session,int maxTokens){this(session,maxTokens,null);}
    public ContextTool(Session session,int maxTokens,Config config){this.session=session;this.maxTokens=maxTokens;this.config=config;}
    public void setMaxTokens(int maxTokens){this.maxTokens=maxTokens;}
    @Override public String name(){return "Context";}
    @Override public String description(){return "上下文分析：status/messages，显示估算 token、摘要/技能/工具/图片组成，便于决定何时压缩";}
    @Override public JsonObject schema(){return SchemaGenerator.objectSchema("上下文统计",new String[]{"action","limit","outputMode","readMode"},new String[]{"action"});}
    @Override public boolean isHighRisk(JsonObject args){return "policy".equalsIgnoreCase(text(args,"action"));}
    @Override public ToolResult execute(JsonObject args)throws java.io.IOException{String a=text(args,"action");if("status".equals(a)){int tokens=TokenCounter.estimateMessages(session.messages),summary=0,pinned=0,tools=0,images=0;for(Message m:session.messages){if(m.summary)summary++;if(m.pinned)pinned++;if(m.role==Message.Role.TOOL)tools++;if(m.images!=null)images+=m.images.size();}String baseStatus="会话: "+session.id+"\n消息: "+session.messages.size()+"（摘要 "+summary+"，技能 "+pinned+"，工具结果 "+tools+"，图片 "+images+"）\n估算 token: "+tokens+" / "+maxTokens+" ("+(maxTokens<=0?0:tokens*100/maxTokens)+"%)\n输出策略: "+(config==null?"balanced":config.contextOutputMode())+"；读取策略: "+(config==null?"chunked":config.contextReadMode())+"\n需要主动压缩可使用 /compact";if(config!=null&&config.deliverableManifestEnabled())return statusWithDeliverableManifest(baseStatus,args);if(config==null||!config.costLedgerEnabled())return ToolResult.success(baseStatus);JsonObject costWrap=new JsonObject();costWrap.addProperty("status","ok");costWrap.addProperty("summary",baseStatus);costWrap.addProperty("hint","主会话内存估算口径：仅统计主会话 AgentLoop 的模型 usage 与主会话工具结果，不含子代理独立 loop 消耗与部分异常流；usage 实测与 estimated 估算分开累计，压缩节省为本地 TokenCounter 估算正差，非服务端计费 token；overBudget 只提醒不阻断。");costWrap.add("costLedger",session.costLedger().toJson(config.costLedgerTokenWarn()));return ToolResult.success(costWrap.toString());}if("messages".equals(a)){int limit=Math.max(1,Math.min(integer(args,"limit",30),200)),from=Math.max(0,session.messages.size()-limit);StringBuilder out=new StringBuilder();for(int i=from;i<session.messages.size();i++){Message m=session.messages.get(i);out.append(i+1).append(". ").append(m.role).append(m.summary?" [摘要]":"").append(m.pinned?" [技能]":"").append("  ").append(TokenCounter.estimate(m.content)).append(" tokens\n");}return ToolResult.success(out.length()==0?"暂无消息":out.toString().trim());}if("policy".equals(a)){if(config==null)return ToolResult.error("配置不可用");String output=text(args,"outputMode"),read=text(args,"readMode");if(!output.isEmpty()&&!output.matches("compact|balanced|verbose"))return ToolResult.error("outputMode 支持 compact/balanced/verbose");if(!read.isEmpty()&&!read.matches("chunked|full"))return ToolResult.error("readMode 支持 chunked/full");if(!output.isEmpty())config.set("context.outputMode",output);if(!read.isEmpty())config.set("context.readMode",read);return ToolResult.success("上下文策略已更新");}return ToolResult.error("未知 action（支持 status/messages/policy）");}
    /** 账本开着时 status 里的那句说明；清单开着而账本关着时 hint 用同一句，两种输出的结构因此相同 */
    private static final String COST_LEDGER_HINT="主会话内存估算口径：仅统计主会话 AgentLoop 的模型 usage 与主会话工具结果，不含子代理独立 loop 消耗与部分异常流；usage 实测与 estimated 估算分开累计，压缩节省为本地 TokenCounter 估算正差，非服务端计费 token；overBudget 只提醒不阻断。";
    /** P2-2：清单开着时的 status。exportDeliverables 只从 args 读（不进 schema，类型不对当没传）；
     *  导出失败的 IOException 原样往外抛，由工具框架转成错误结果，不吞掉。 */
    private ToolResult statusWithDeliverableManifest(String baseStatus,JsonObject args)throws java.io.IOException{
        if(args!=null&&args.has("exportDeliverables")&&args.get("exportDeliverables").isJsonPrimitive()&&args.get("exportDeliverables").getAsJsonPrimitive().isBoolean()&&args.get("exportDeliverables").getAsBoolean())session.deliverables().exportTo();
        com.minion.core.context.SessionDeliverables recorded=session.existingDeliverables();
        JsonObject manifest=new JsonObject();
        manifest.addProperty("itemCount",recorded==null?0:recorded.itemCount());
        manifest.addProperty("droppedCount",recorded==null?0L:recorded.droppedCount());
        manifest.addProperty("latestFile",recorded==null?"":recorded.latestFile());
        manifest.addProperty("hint","交付物哈希摘要清单；带 exportDeliverables=true 立即导出，回合结束也会自动写到工作区 deliverables/ 目录");
        JsonObject wrap=new JsonObject();
        wrap.addProperty("status","ok");wrap.addProperty("summary",baseStatus);wrap.addProperty("hint",COST_LEDGER_HINT);
        if(config.costLedgerEnabled())wrap.add("costLedger",session.costLedger().toJson(config.costLedgerTokenWarn()));
        wrap.add("deliverableManifest",manifest);
        return ToolResult.success(wrap.toString());
    }
    private static String text(JsonObject o,String k){return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";}
    private static int integer(JsonObject o,String k,int d){return ToolArguments.integer(o,k,d);}
}
