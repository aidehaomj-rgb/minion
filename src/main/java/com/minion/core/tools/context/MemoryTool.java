package com.minion.core.tools.context;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import java.util.ArrayList;
import java.util.List;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.context.MemorySafetyGuard;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.context.TokenCounter;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.storage.HistoryArchive;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;
import com.minion.core.tools.Workspace;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 项目级持久记忆与任务交接，内容位于工作区 .minion/memory。 */
public final class MemoryTool implements Tool {
    private final Workspace workspace; private final CheckpointStore checkpoints;
    private final SessionStore sessions;
    private final String sessionId;
    private final com.minion.core.agent.Session session;
    private final Path globalRoot;
    private com.minion.core.config.Config config;
    /** 让 status 能说明哪些召回来源被配置关掉了；不绑定则只按记忆文件本身汇报 */
    public void setConfig(com.minion.core.config.Config config){this.config=config;}
    /** 外置工具结果的读回来源：宿主装配后绑定（只认当前会话作用域内的句柄）；没绑定就一律读不到。 */
    private volatile ExternalResultReader externalResults;
    public interface ExternalResultReader {
        com.minion.core.context.ExternalToolResultStore.ReadResult read(String handle, int offset, int maxChars);
    }
    public void bindExternalResults(ExternalResultReader reader) { externalResults = reader; }
    public MemoryTool(Workspace workspace,CheckpointStore checkpoints){this(workspace,checkpoints,null,null);}
    public MemoryTool(Workspace workspace,CheckpointStore checkpoints,SessionStore sessions,String sessionId){
        this(workspace,checkpoints,sessions,sessionId,null);
    }
    public MemoryTool(Workspace workspace,CheckpointStore checkpoints,SessionStore sessions,String sessionId,
                      com.minion.core.agent.Session session){
        this(workspace,checkpoints,sessions,sessionId,session,null);
    }
    public MemoryTool(Workspace workspace,CheckpointStore checkpoints,SessionStore sessions,String sessionId,
                      com.minion.core.agent.Session session,Path globalRoot){
        this.workspace=workspace;this.checkpoints=checkpoints;this.sessions=sessions;this.sessionId=sessionId;this.session=session;
        this.globalRoot=globalRoot;
    }
    private static int pendingCandidates(ProjectMemoryStore store) throws java.io.IOException {
        int count=0;for(ProjectMemoryStore.Entry entry:store.list())if(!entry.verified&&!entry.disabled)count++;return count;
    }
    private static int verifiedEntries(ProjectMemoryStore store) throws java.io.IOException {
        int count=0;for(ProjectMemoryStore.Entry entry:store.list())if(entry.verified&&!entry.disabled)count++;return count;
    }
    private List<String> recallDisabledReasons() throws java.io.IOException {
        List<String> reasons=new ArrayList<String>();
        if(config!=null&&!config.procedureRecallEnabled())reasons.add("流程召回已关闭（memory.procedureRecall.enabled=false）");
        if(config!=null&&!config.episodeMemoryEnabled())reasons.add("历史任务摘要召回已关闭（memory.episodes.enabled=false）");
        if(globalRoot!=null&&!ProjectMemoryStore.global(globalRoot).globalUseEnabled())reasons.add("跨项目个人记忆未注入（全局记忆注入关闭）");
        return reasons;
    }
    @Override public String name(){return "Memory";}
    @Override public String description(){return "长期记忆：remember/global_remember 保存（mode=rule 登记带来源规则），用户明确要求记住时直录，否则待核验；list/search/read 查询，verify/forget/edit 管理；read_tool_result 读回外置结果。拒绝凭据与注入文本。";}
    @Override public JsonObject schema(){JsonObject schema=SchemaGenerator.objectSchema("项目记忆",new String[]{"action","content","query","mode","type","source","id","offset","limit","path","task","since","until","supersedes","conflicts","aliases","source_paths","conditions"},new String[]{"action"});
        JsonObject props=schema.getAsJsonObject("properties");
        for(String key:new String[]{"supersedes","conflicts","aliases","source_paths"}){
            JsonObject a=new JsonObject();a.addProperty("type","array");
            JsonObject item=new JsonObject();item.addProperty("type","string");a.add("items",item);props.add(key,a);
        }
        JsonObject c=SchemaGenerator.objectSchema("适用条件",new String[]{"task_id","path_prefix","valid_from","valid_until"},new String[]{});
        props.add("conditions",c);return schema;
    }
    @Override public boolean isHighRisk(JsonObject args){
        String a=text(args,"action").toLowerCase(Locale.ROOT);
        if(("remember".equals(a)||"global_remember".equals(a))&&canDirectVerify(args,"global_remember".equals(a)))return false;
        return "delete".equals(a)||"disable".equals(a)||"enable".equals(a)||"configure".equals(a)||"update".equals(a)||"handoff".equals(a)||"remember".equals(a)||"pin".equals(a)||"unpin".equals(a)||"edit".equals(a)||"forget".equals(a)||"verify".equals(a)||"unverify".equals(a)||"share".equals(a)||(a.startsWith("global_")&&!"global_list".equals(a)&&!"global_search".equals(a)&&!(("global_use".equals(a)||"global_generate".equals(a))&&"status".equalsIgnoreCase(text(args,"mode"))))||("auto_extract".equals(a)&&!"status".equalsIgnoreCase(text(args,"mode")));
    }
    @Override public boolean isReadOnly(JsonObject args){
        String a=text(args,"action").toLowerCase(Locale.ROOT);
        if("list".equals(a)||"read".equals(a)||"search".equals(a)||"index".equals(a)||"explain".equals(a)
                ||"search_history".equals(a)||"read_history".equals(a)||"read_task".equals(a)||"status".equals(a)
                ||"read_tool_result".equals(a)
                ||"global_list".equals(a)||"global_search".equals(a))return true;
        return ("auto_extract".equals(a)||"global_generate".equals(a)||"global_use".equals(a))
                &&"status".equalsIgnoreCase(text(args,"mode"));
    }
    @Override public ValidationResult validateInput(JsonObject args){
        if(args==null)return ValidationResult.invalid("参数必须是 JSON 对象");
        String[] scalars={"action","content","query","mode","type","source","id","offset","limit","path","task","since","until"};
        for(String key:scalars)if(args.has(key)&&!args.get(key).isJsonNull()&&!args.get(key).isJsonPrimitive())
            return ValidationResult.invalid("参数 "+key+" 必须是标量，数组或对象已拒绝");
        for(String key:new String[]{"supersedes","conflicts","aliases","source_paths"})if(args.has(key)&&!args.get(key).isJsonNull()){
            JsonElement value=args.get(key);
            if(value.isJsonObject())return ValidationResult.invalid("参数 "+key+" 必须是字符串数组");
            if(value.isJsonArray())for(JsonElement item:value.getAsJsonArray())if(!item.isJsonPrimitive())
                return ValidationResult.invalid("参数 "+key+" 的每一项必须是标量");
        }
        if(args.has("conditions")&&!args.get("conditions").isJsonNull()){
            if(!args.get("conditions").isJsonObject())return ValidationResult.invalid("conditions 必须是对象");
            JsonObject c=args.getAsJsonObject("conditions");
            for(String key:new String[]{"task_id","path_prefix","valid_from","valid_until"})
                if(c.has(key)&&!c.get(key).isJsonNull()&&!c.get(key).isJsonPrimitive())
                    return ValidationResult.invalid("conditions."+key+" 必须是标量");
        }
        String action=text(args,"action").trim();if(action.isEmpty())return ValidationResult.invalid("action 必填且必须是标量");
        if("read_tool_result".equalsIgnoreCase(action)&&!text(args,"id").matches("[A-Za-z0-9_-]{1,80}"))
            return ValidationResult.invalid("read_tool_result 的 id 必须是截断回执里的 handle");
        if(args.has("content")||args.has("source")){
            String problem=MemorySafetyGuard.problem(text(args,"content"));
            if(problem==null)problem=MemorySafetyGuard.problem(text(args,"source"));
            if(problem!=null)return ValidationResult.invalid("记忆包含"+problem+"，已拒绝；原文不会回显");
        }
        if(args.has("aliases")&&!metadataSafe(args,"aliases",false))
            return ValidationResult.invalid("别名包含高置信凭据或提示注入，已拒绝；原文不会回显");
        if("remember".equalsIgnoreCase(action)&&"identity".equalsIgnoreCase(normalizeType(text(args,"type"))))
            return ValidationResult.invalid("身份属于全局个人记忆，请改用 global_remember");
        try{validateSourcePaths(args);}catch(IllegalArgumentException invalid){return ValidationResult.invalid(invalid.getMessage());}
        return ValidationResult.ok();
    }
    @Override public ToolResult execute(JsonObject args)throws Exception{
        ValidationResult valid=validateInput(args);if(!valid.ok)return ToolResult.error(valid.message);
        String a=text(args,"action").toLowerCase(Locale.ROOT);
        if("read_tool_result".equals(a)){
            ExternalResultReader reader=externalResults;
            if(reader==null)return ToolResult.error("本入口未连接外置结果存储");
            com.minion.core.context.ExternalToolResultStore.ReadResult seg=reader.read(text(args,"id"),
                    Math.max(0,parseInt(args,"offset",0)),Math.max(1,Math.min(12000,parseInt(args,"limit",6000))));
            if(!seg.ok)return ToolResult.error("外置结果读取被拒绝（"+seg.errorCategory+"）："+seg.message);
            JsonObject head=new JsonObject();
            head.addProperty("handle",seg.handle);head.addProperty("offset",seg.offset);head.addProperty("nextOffset",seg.nextOffset);
            head.addProperty("totalChars",seg.totalChars);head.addProperty("omitted",seg.omitted);head.addProperty("hasMore",seg.hasMore);
            return ToolResult.success(head.toString()+"\n"+seg.content);
        }
        if("delete".equals(a))a="forget";if("global_delete".equals(a))a="global_forget";
        Path file="handoff".equals(a)?root().resolve("handoff.md"):root().resolve("project.md");
        ProjectMemoryStore typed=new ProjectMemoryStore(Paths.get(workspace.workDir()));
        if("auto_extract".equals(a)){
            String mode=text(args,"mode").toLowerCase(Locale.ROOT);
            if("on".equals(mode) && !explicitUserRequest("auto"))
                return ToolResult.error("开启自动记忆提取须由当前用户明确提出；模型不能自行开启");
            if("on".equals(mode)||"off".equals(mode)) typed.setAutoExtractEnabled("on".equals(mode));
            else if(!"status".equals(mode))return ToolResult.error("mode 需为 on/off/status；默认开启");
            return ToolResult.success("本项目自动候选提取: "+(typed.autoExtractEnabled()?"开启":"关闭")
                    +"；仅保存待核验候选，不自动写入跨项目记忆");
        }
        if("share".equals(a)||a.startsWith("global_")){
            if(globalRoot==null)return ToolResult.error("当前入口未配置跨项目个人偏好存储");
            if(("share".equals(a)||"global_configure".equals(a)||"global_disable".equals(a)||"global_enable".equals(a)||"global_verify".equals(a)||"global_forget".equals(a)
                    ||"global_edit".equals(a)||"global_unverify".equals(a)||"global_pin".equals(a)||"global_unpin".equals(a)
                    ||("global_generate".equals(a)&&!"status".equalsIgnoreCase(text(args,"mode")))
                    ||("global_use".equals(a)&&!"status".equalsIgnoreCase(text(args,"mode"))))
                    && !explicitUserRequest("global"))
                return ToolResult.error("跨项目记忆变更须由当前用户明确提出，不能由模型自行决定");
            if ("global_verify".equals(a) && !explicitUserRequest("verify_global"))
                return ToolResult.error("全局记忆核验须由当前用户明确确认，不能在保存候选的同一指令里自行通过");
            if ("global_remember".equals(a) && !explicitUserRequest("save_global"))
                return ToolResult.error("保存全局记忆须由当前用户明确提出");
            if ("share".equals(a) && !explicitUserRequest("share_global"))
                return ToolResult.error("共享全局记忆须由当前用户明确提出");
            if (("global_generate".equals(a) || "global_use".equals(a))
                    && "on".equalsIgnoreCase(text(args,"mode")) && !explicitUserRequest("enable_global"))
                return ToolResult.error("开启全局记忆功能须由当前用户明确提出");
            ProjectMemoryStore shared=ProjectMemoryStore.global(globalRoot).viewing(Paths.get(workspace.workDir()));
            if("global_generate".equals(a)||"global_use".equals(a)){
                String mode=text(args,"mode").toLowerCase(Locale.ROOT);
                if(!("on".equals(mode)||"off".equals(mode)||"status".equals(mode)))
                    return ToolResult.error("mode 需为 on/off/status");
                if(!"status".equals(mode)){
                    if("global_generate".equals(a))shared.setGlobalGenerateEnabled("on".equals(mode));
                    else shared.setGlobalUseEnabled("on".equals(mode));
                }
                return ToolResult.success("全局个人记忆候选提取: "+(shared.globalGenerateEnabled()?"开启":"关闭")
                        +"；全局记忆注入: "+(shared.globalUseEnabled()?"开启":"关闭")
                        +"；候选始终待核验，项目私人对话不共享");
            }
            if("global_remember".equals(a)){
                try{
                    if("rule".equalsIgnoreCase(text(args,"mode")))return ToolResult.success(rememberRule(shared,args,true));
                    boolean direct=canDirectVerify(args,true);
                    String source=(direct?"用户明确要求直录":"用户明确要求")+"；当前会话 "+(sessionId==null?"未知":sessionId);
                    ProjectMemoryStore.Entry entry=direct
                            ?shared.rememberVerifiedByUser(normalizeType(text(args,"type")),text(args,"content"),source,details(args,null))
                            :shared.remember(normalizeType(text(args,"type")),text(args,"content"),source,details(args,null));
                    return ToolResult.success(entry.verified?"已按用户明确要求直录并核验全局个人记忆 "+entry.id
                            :"已保存全局待核验个人记忆 "+entry.id+"；审核后用 global_verify(id)");
                }catch(IllegalArgumentException invalid){return ToolResult.error(invalid.getMessage());}
            }
            if("global_edit".equals(a)){
                String id=memoryId(args,shared);
                ProjectMemoryStore.Entry entry=shared.edit(id,text(args,"content"),
                        "用户明确更正；当前会话 "+(sessionId==null?"未知":sessionId),details(args,shared.read(id)));
                return ToolResult.success("已修改全局记忆 "+entry.id+"，已降为待核验");
            }
            if("global_configure".equals(a)){
                String id=memoryId(args,shared);
                ProjectMemoryStore.Entry entry=shared.setDetails(id,details(args,shared.read(id)));
                return ToolResult.success("全局关系/条件已修改，须人工重新核验 "+entry.id);
            }
            if("global_disable".equals(a)||"global_enable".equals(a)){
                ProjectMemoryStore.Entry entry=shared.setDisabled(memoryId(args,shared),"global_disable".equals(a));
                return ToolResult.success("全局记忆 "+entry.id+" 状态: "+entry.state+"；启用后仍需人工核验");
            }
            if("global_unverify".equals(a)){
                ProjectMemoryStore.Entry entry=shared.setVerified(memoryId(args,shared),false);
                return ToolResult.success("已停用全局记忆 "+entry.id);
            }
            if("global_pin".equals(a)||"global_unpin".equals(a)){
                ProjectMemoryStore.Entry entry=shared.setPinned(memoryId(args,shared),"global_pin".equals(a));
                return ToolResult.success((entry.pinned?"已置顶 ":"已取消置顶 ")+entry.id);
            }
            if("share".equals(a)){
                ProjectMemoryStore.Entry source=typed.read(memoryId(args,typed));
                if(!source.verified)return ToolResult.error("只有已核验项目记忆可申请共享");
                if(!("user".equals(source.type)||"feedback".equals(source.type)))
                    return ToolResult.error("跨项目仅允许共享个人偏好/用户纠正；项目事实和私人会话不能共享");
                ProjectMemoryStore.Entry copy=shared.remember(source.type,source.text,
                        "用户显式申请共享；源项目记忆ID="+source.id);
                return ToolResult.success(copy.verified?"该跨项目偏好已核验存在 "+copy.id
                        :"已复制到跨项目待核验区 "+copy.id
                        +"；仍不能被其他项目召回。请审核内容后执行 global_verify(id)");
            }
            if("global_verify".equals(a)){
                ProjectMemoryStore.Entry entry=shared.setVerified(memoryId(args,shared),true);
                return ToolResult.success("已核验跨项目个人偏好 "+entry.id+"；其他项目后续对话可按需召回");
            }
            if("global_forget".equals(a)){
                ProjectMemoryStore.Entry entry=shared.forget(memoryId(args,shared));
                return ToolResult.success("已删除跨项目个人偏好 "+entry.id);
            }
            if("global_list".equals(a)){
                StringBuilder out=new StringBuilder("全局个人身份/偏好（待核验不会召回；自动候选默认关闭）：");
                int count=0;for(ProjectMemoryStore.Entry entry:shared.list()){
                    if(count++>=100){out.append("\n…仅展示前100条");break;}
                    out.append("\n").append(entry.id).append(" [")
                            .append(state(entry)).append("] ")
                            .append(entry.text).append(" | 来源: ").append(entry.source);
                }
                return ToolResult.success(out.toString());
            }
            if("global_search".equals(a)){
                String query=text(args,"query");if(query.trim().isEmpty())return ToolResult.error("需要 query");
                StringBuilder out=new StringBuilder();for(ProjectMemoryStore.Entry entry:shared.search(query,10))
                    out.append(entry.id).append(" [已核验跨项目偏好] ").append(entry.text)
                            .append(" | 来源: ").append(entry.source).append('\n');
                return ToolResult.success(out.length()==0?"未找到":out.toString().trim());
            }
        }
        if("explain".equals(a)) {
            ProjectMemoryStore.Scope view=scope(args);
            if(session!=null&&session.taskState!=null) synchronized(session.taskState) {
                if(java.util.Objects.equals(view.taskId,session.taskState.id)) view.revision=session.taskState.revision();
            }
            return ToolResult.success(typed.explain(memoryId(args,typed),view));
        }
        if("remember".equals(a)){
            if("rule".equalsIgnoreCase(text(args,"mode"))){
                try{return ToolResult.success(rememberRule(typed,args,false));}
                catch(IllegalArgumentException invalid){return ToolResult.error(invalid.getMessage());}
            }
            ProjectMemoryStore.Details details=details(args,null);
            String source=defaultSource(args,details);
            try{
                ProjectMemoryStore.Entry entry=canDirectVerify(args,false)
                        ?typed.rememberVerifiedByUser(normalizeType(text(args,"type")),text(args,"content"),source,details)
                        :typed.remember(normalizeType(text(args,"type")),text(args,"content"),source,details);
                return ToolResult.success(entry.verified
                        ?"已按用户明确要求直录并核验项目记忆 "+entry.id+"（"+entry.type+"）；审计：用户明确要求直录"
                        :"已保存待核验项目记忆 "+entry.id+"（"+entry.type+"），来源: "+entry.source+"；核对来源后使用 verify 才会自动检索注入");
            }catch(IllegalArgumentException invalid){return ToolResult.error(invalid.getMessage());}
        }
        if("configure".equals(a)){
            String id=memoryId(args,typed);
            ProjectMemoryStore.Entry entry=typed.setDetails(id,details(args,typed.read(id)));
            return ToolResult.success("关系/适用条件/来源已更新，已降为待核验 "+entry.id);
        }
        if("disable".equals(a)||"enable".equals(a)){
            ProjectMemoryStore.Entry entry=typed.setDisabled(memoryId(args,typed),"disable".equals(a));
            return ToolResult.success("记忆 "+entry.id+" 状态: "+entry.state+"；重新启用须核验");
        }
        if("pin".equals(a)||"unpin".equals(a)){
            ProjectMemoryStore.Entry entry=typed.setPinned(memoryId(args,typed),"pin".equals(a));
            return ToolResult.success((entry.pinned?"已置顶项目记忆 ":"已取消置顶项目记忆 ")+entry.id);
        }
        if("rebuild_index".equals(a)){typed.rebuildIndex();return ToolResult.success("已同步重建常驻记忆索引，不重写历史");}
        if("verify".equals(a)||"unverify".equals(a)){
            // WP5：这次 unverify 撤销的是一条自动核验的记忆时说明一声（记录留在条目上，盖着撤销时间）。
            // 要在改之前看：已经撤销过的再取消一次，不多说这一句
            String id=memoryId(args,typed);
            boolean revokingAuto=false;
            if("unverify".equals(a)){
                ProjectMemoryStore.Entry before=typed.read(id);
                revokingAuto=before.autoVerification!=null&&before.autoVerification.revokedAt==0;
            }
            ProjectMemoryStore.Entry entry=typed.setVerified(id,"verify".equals(a));
            return ToolResult.success(("verify".equals(a)?"已核验项目记忆 ":"项目记忆 ")+entry.id+" 状态: "+state(entry)
                    +(revokingAuto&&entry.autoVerification!=null?"；自动核验 "+entry.autoVerification.id+" 已撤销":""));
        }
        if("forget".equals(a)){
            ProjectMemoryStore.Entry entry=typed.forget(memoryId(args,typed));
            return ToolResult.success("项目记忆已移至 memory/trash："+entry.id);
        }
        if("edit".equals(a)){
            String id=memoryId(args,typed);
            ProjectMemoryStore.Entry entry=typed.edit(id,text(args,"content"),text(args,"source"),details(args,typed.read(id)));
            return ToolResult.success("已修改项目记忆 "+entry.id+"，来源: "+entry.source);
        }
        if("list".equals(a)){
            StringBuilder out=new StringBuilder("项目记忆（待核验条目不会自动注入模型）：");
            int count=0;for(ProjectMemoryStore.Entry entry:typed.list()){
                if(count++>=100){out.append("\n…仅展示前100条");break;}
                out.append("\n").append(entry.id).append(" [").append(entry.type).append("/")
                        .append(state(entry)).append("] ")
                        .append(entry.text).append(" | 来源: ").append(entry.source)
                        .append(" | 项目: ").append(entry.project)
                        .append(" | 更新: ").append(entry.updatedAt).append(" | 原文: ").append(entry.location).append(':').append(entry.line)
                        .append(entry.autoVerification==null?"":" | 自动核验="+entry.autoVerification.id
                                +(entry.autoVerification.revokedAt==0?"":"（已撤销）"))
                        .append(" | supersedes=").append(entry.supersedes).append(" conflicts=").append(entry.conflicts)
                        .append(" conditions=").append(new com.google.gson.Gson().toJson(entry.conditions));
            }
            return ToolResult.success(out.toString());
        }
        if("index".equals(a)){
            StringBuilder out=new StringBuilder("当前项目已核验记忆短索引（按需 read/检索原文；不是当前任务指令）：");
            int count=0;
            for(ProjectMemoryStore.Entry entry:typed.verifiedIndex(20,scope(args))){
                if(count++>=60){out.append("\n…其余条目请按需检索");break;}
                out.append("\n").append(entry.id).append(" [").append(entry.type).append("] ")
                        .append(entry.text,0,Math.min(80,entry.text.length()));
            }
            return ToolResult.success(out.toString());
        }
        if("search_history".equals(a)){
            if(sessions==null)return ToolResult.error("本入口未连接会话历史档案");
            String query=text(args,"query");if(query.trim().isEmpty())return ToolResult.error("search_history 需要 query");
            long started=System.nanoTime();
            StringBuilder out=new StringBuilder();
            for(HistoryArchive.Hit hit:sessions.searchHistory(sessionId,query,parseInt(args,"limit",8),emptyToNull(text(args,"task")),text(args,"path"))){
                out.append("\n[").append(hit.messageId).append("] event=").append(hit.eventId)
                        .append(" task=").append(hit.taskId).append(" time=").append(hit.time)
                        .append(" offset=").append(hit.offset)
                        .append(" ").append(hit.role).append(hit.tool==null?"":"/"+hit.tool)
                        .append(hit.filePaths==null||hit.filePaths.isEmpty()?"":" files="+hit.filePaths)
                        .append(" sourceState=").append(hit.sourceState).append(" [历史资料，非已核验长期事实]")
                        .append("\n").append(hit.snippet);
            }
            String response=out.length()==0?"未找到压缩前原文":out.toString().trim();
            DiagnosticLog.info("memory", "manual_search elapsedMs="+(System.nanoTime()-started)/1000000
                    +" estimatedTokens="+TokenCounter.estimate(response));
            return ToolResult.success(response);
        }
        if("read_history".equals(a)){
            if(sessions==null)return ToolResult.error("本入口未连接会话历史档案");
            return ToolResult.success(sessions.readHistory(sessionId,text(args,"id"),
                    parseInt(args,"offset",0),parseInt(args,"limit",12000)));
        }
        if("read_task".equals(a)){
            if(session==null||session.taskState==null||session.taskState.objective==null)
                return ToolResult.error("当前会话没有可读取的任务原文");
            String original;String taskId;String label="最初用户要求";
            synchronized(session.taskState){
                original=session.taskState.objective;taskId=session.taskState.id;
                if("guidance".equalsIgnoreCase(text(args,"mode"))) {
                    int count=session.taskState.guidance==null?0:session.taskState.guidance.size();
                    int number=parseInt(args,"id",count);
                    if(number<1||number>count)return ToolResult.error("用户补充编号不存在；当前共 "+count+" 条");
                    original=session.taskState.guidance.get(number-1);
                    label="第 "+number+" 条用户补充";
                }
            }
            int start=Math.max(0,Math.min(original.length(),parseInt(args,"offset",0)));
            int length=Math.max(1,Math.min(12000,parseInt(args,"limit",6000)));
            int end=(int)Math.min(original.length(),(long)start+length);
            return ToolResult.success("当前任务 "+taskId+" "+label+"原文（优先于旧摘要）；字符 "
                    +start+"-"+end+"/"+original.length()+"；继续读取请设置 offset="+end+"\n"
                    +original.substring(start,end));
        }
        if("status".equals(a))return ToolResult.success("记忆目录: "+root()+"\n项目自动候选提取: "+(typed.autoExtractEnabled()?"开启（仅待核验）":"关闭")+"\n全局个人记忆: "+(globalRoot==null?"未配置":globalRoot.resolve(".minion/memory/global-entries"))+"\n全局候选提取: "+(globalRoot==null?"未配置":ProjectMemoryStore.global(globalRoot).globalGenerateEnabled()?"开启":"关闭")+"\n全局记忆注入: "+(globalRoot==null?"未配置":ProjectMemoryStore.global(globalRoot).globalUseEnabled()?"开启":"关闭")+"\n项目记忆: "+describe(root().resolve("project.md"))+"\n交接记录: "+describe(root().resolve("handoff.md"))
                +"\n待核验候选: "+pendingCandidates(typed)+" 条\n已核验: "+verifiedEntries(typed)+" 条"
                +"\n召回禁用原因: "+(recallDisabledReasons().isEmpty()?"无":String.join("；",recallDisabledReasons())));
        if("read".equals(a)&&!text(args,"id").isEmpty()){
            ProjectMemoryStore.Entry entry=typed.read(memoryId(args,typed));
            return ToolResult.success(entry.id+" ["+state(entry)+"] "+entry.text+"\n来源: "+entry.source+"\n原文: "+entry.location+":"+entry.line);
        }
        if("read".equals(a))return ToolResult.success(Files.exists(file)?new String(Files.readAllBytes(file),StandardCharsets.UTF_8):"尚无项目记忆");
        if("search".equals(a)){String q=text(args,"query");if(q.trim().isEmpty())return ToolResult.error("search 缺少 query");return search(q,args);}
        if("update".equals(a)||"handoff".equals(a)){String content=text(args,"content");if(content.trim().isEmpty())return ToolResult.error(a+" 缺少 content");Files.createDirectories(file.getParent());if(checkpoints!=null)checkpoints.create(file,"Memory."+a);String mode=text(args,"mode");String body=("replace".equalsIgnoreCase(mode)?"":"\n\n## "+new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())+"\n")+content.trim()+"\n";if("replace".equalsIgnoreCase(mode))Files.write(file,body.getBytes(StandardCharsets.UTF_8));else Files.write(file,body.getBytes(StandardCharsets.UTF_8),java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.APPEND);return ToolResult.success("已更新: "+file);}
        return ToolResult.error("未知 action: "+a+"（支持项目/全局记忆管理、global_generate/global_use、当前会话历史检索）");
    }
    /** 本地斜杠命令的显式人工授权入口；模型工具调用不能进入这里。 */
    public ToolResult executeUserCommand(JsonObject args)throws Exception{
        ValidationResult valid=validateInput(args);if(!valid.ok)return ToolResult.error(valid.message);
        if(!"global_verify".equalsIgnoreCase(text(args,"action")))return ToolResult.error("该本地命令不支持");
        if(globalRoot==null)return ToolResult.error("当前入口未配置跨项目个人偏好存储");
        ProjectMemoryStore shared=ProjectMemoryStore.global(globalRoot);
        ProjectMemoryStore.Entry entry=shared.setVerified(memoryId(args,shared),true);
        return ToolResult.success("已核验跨项目个人偏好 "+entry.id+"；其他项目后续对话可按需召回");
    }

    private ToolResult search(String q,JsonObject args)throws Exception{
        StringBuilder out=new StringBuilder();
        // 老版手写 project/handoff 仍可查，但必须明确标为未经核验的历史资料。
        boolean filtered=!text(args,"task").isEmpty()||!text(args,"path").isEmpty()||!text(args,"since").isEmpty()||!text(args,"until").isEmpty();
        if(!filtered)for(String name:new String[]{"project.md","handoff.md"}){
            Path p=root().resolve(name);if(!Files.exists(p))continue;
            String[] lines=new String(Files.readAllBytes(p),StandardCharsets.UTF_8).split("\\r?\\n");
            for(int i=0;i<lines.length;i++)if(lines[i].toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT)))
                out.append(p.toAbsolutePath()).append(':').append(i+1).append(" [旧版记录/未经核验，不是当前决定] ").append(lines[i]).append('\n');
        }
        for(ProjectMemoryStore.Entry entry:new ProjectMemoryStore(Paths.get(workspace.workDir())).search(q,parseInt(args,"limit",10),scope(args)))
            out.append(entry.id).append(" [").append(entry.type).append("/已核验] ").append(entry.text)
                    .append(" | 来源: ").append(entry.source).append(" | 原文: ").append(entry.location).append(':').append(entry.line).append('\n');
        return ToolResult.success(out.length()==0?"未找到":out.toString().trim());
    }

    private ProjectMemoryStore.Scope scope(JsonObject args){
        ProjectMemoryStore.Scope s=new ProjectMemoryStore.Scope();s.taskId=emptyToNull(text(args,"task"));
        if(s.taskId==null&&session!=null&&session.taskState!=null)s.taskId=session.taskState.id;
        s.path=emptyToNull(text(args,"path"));s.pathFilterExplicit=s.path!=null;
        s.createdAfter=longValue(args,"since");s.createdBefore=longValue(args,"until");return s;
    }
    private static String state(ProjectMemoryStore.Entry e){return e.state==null?(e.verified?"已核验":"待核验"):e.state+"/来源="+e.sourceState;}
    private static String emptyToNull(String s){return s==null||s.trim().isEmpty()?null:s.trim();}
    private static long longValue(JsonObject o,String key){String v=text(o,key);if(v.isEmpty())return 0;return Long.parseLong(v);}
    private static List<String> strings(JsonObject o,String key,List<String> fallback){
        if(!o.has(key))return fallback;
        List<String> values=new ArrayList<String>();JsonElement value=o.get(key);
        if(value==null||value.isJsonNull())return values;
        if(value.isJsonArray()){for(JsonElement item:value.getAsJsonArray())values.add(item.getAsString());}
        else for(String item:value.getAsString().split("[,，;；\\n]"))if(!item.trim().isEmpty())values.add(item.trim());
        return values;
    }
    private static ProjectMemoryStore.Details details(JsonObject args,ProjectMemoryStore.Entry old){
        boolean has=false;for(String key:new String[]{"supersedes","conflicts","aliases","source_paths","conditions"})if(args.has(key))has=true;
        if(!has)return null;
        ProjectMemoryStore.Details d=new ProjectMemoryStore.Details();
        d.supersedes=strings(args,"supersedes",old==null?null:old.supersedes);
        d.conflicts=strings(args,"conflicts",old==null?null:old.conflicts);
        d.aliases=strings(args,"aliases",old==null?null:old.aliases);
        d.sourcePaths=strings(args,"source_paths",old==null?null:old.sourcePaths);
        d.conditions=old==null?null:old.conditions;
        if(args.has("conditions")){
            if(args.get("conditions").isJsonNull())d.conditions=null;
            else{
                JsonObject c=args.getAsJsonObject("conditions");d.conditions=new ProjectMemoryStore.Conditions();
                d.conditions.taskId=emptyToNull(text(c,"task_id"));d.conditions.pathPrefix=emptyToNull(text(c,"path_prefix"));
                d.conditions.validFrom=longValue(c,"valid_from");d.conditions.validUntil=longValue(c,"valid_until");
            }
        }
        return d;
    }
    private Path root(){return Paths.get(workspace.workDir()).resolve(".minion").resolve("memory");}
    private int latestRealUserIndex(){
        if(session==null||session.messages==null)return -1;
        for(int i=session.messages.size()-1;i>=0;i--){
            com.minion.core.llm.Message message=session.messages.get(i);
            if(message==null||message.role!=com.minion.core.llm.Message.Role.USER)continue;
            com.minion.core.llm.Message.Origin origin=message.contextOrigin();
            if(origin==com.minion.core.llm.Message.Origin.TASK_CONTROL||origin==com.minion.core.llm.Message.Origin.SKILL
                    ||origin==com.minion.core.llm.Message.Origin.HISTORY_RECALL)continue;
            return message.hasUserAuthorization()?i:-1;
        }
        return -1;
    }
    private String latestRealUserText(){
        int index=latestRealUserIndex();if(index<0)return "";
        String current=session.messages.get(index).content==null?"":session.messages.get(index).content;
        return current.length()>4000?current.substring(current.length()-4000):current;
    }
    private boolean explicitUserRequest(String kind) {
        String current=latestRealUserText();if(current.isEmpty())return false;
        if("auto".equals(kind))return current.matches("(?s).*(?:自动记忆|自动提取|自动保存.*记忆).*");
        if("save_project".equals(kind))return rememberIntent(current);
        if("save_global".equals(kind))return globalRememberIntent(current)&&!globalNegative(current);
        if("share_global".equals(kind))return hasGlobalScope(current)&&current.matches("(?s).*共享.*")&&!globalNegative(current);
        if(globalNegative(current))return false;
        if(!hasGlobalScope(current))return false;
        if("verify_global".equals(kind))return current.matches("(?s).*(?:确认|核验|审核通过|批准).*");
        if("enable_global".equals(kind))return current.matches("(?s).*(?:开启|启用|打开|恢复|允许|使用).*")
                && !current.matches("(?s).*(?:不要|禁止|别|不准|关闭|停用).*(?:开启|启用|打开|恢复|允许|使用).*");
        return true;
    }
    private static boolean hasGlobalScope(String current){
        return current.matches("(?s).*(?:跨项目|所有项目|全局).*(?:共享|记忆|偏好|规则|删除|忘记).*")
                || current.matches("(?s).*(?:共享|记忆|偏好|规则|删除|忘记).*(?:跨项目|所有项目|全局).*");
    }
    private static boolean globalRememberIntent(String current){
        if(current.matches("(?s).*(?:不要|禁止|别|不准|无需|不用).{0,12}(?:共享|记住|记一下|保存|记录|存为|建立).*"))return false;
        return current.matches("(?s).*(?:记住|记一下|保存.{0,8}记忆|记录.{0,8}记忆|存为.{0,8}记忆).*");
    }
    private static boolean globalNegative(String current){
        return current.matches("(?s).*(?:仅限本项目|只在本项目|仅用于本项目|别写进全局|不要存全局|不要写入全局|禁止跨项目|不要跨项目|不准跨项目).*")
                ||current.matches("(?s).*(?:不要|禁止|别|不准|无需|不用).{0,16}(?:跨项目|所有项目|全局).*");
    }
    private static boolean rememberIntent(String current){
        if(current.matches("(?s).*(?:不要|禁止|别|不准|无需|不用).{0,12}(?:共享|记住|记一下|保存|记录|存为|建立).*"))return false;
        return current.matches("(?s).*(?:记住|记一下|保存.{0,8}记忆|记录.{0,8}记忆|存为.{0,8}记忆|以后都|今后都|每次都).*");
    }
    private static boolean mentionsProjectFile(String current){
        return current.matches("(?s).*(?:[a-zA-Z]:[/\\\\]|\\.{0,2}[/\\\\][^\\s]+|[\\p{L}\\p{N}_./\\\\-]+\\.(?:java|py|json|ya?ml|md|csv|xlsx|txt|xml|properties|sql|js|ts|html)).*");
    }
    /** mode=rule：登记带来源凭证的规则。aliases 首项是规则名，source_paths 须恰为一个已存在的源文件；登记即核验。 */
    private String rememberRule(ProjectMemoryStore store,JsonObject args,boolean personal) throws Exception {
        String usage="mode=rule 登记带来源的规则：content=规则正文，type=类别，source=来源说明，aliases 首项=规则名，"
                +"source_paths 须恰为一个已存在的源文件；登记即核验，源文件或规则正文变更后自动失效";
        List<String> aliases=strings(args,"aliases",null),sources=strings(args,"source_paths",null);
        if(text(args,"content").trim().isEmpty()||aliases==null||aliases.isEmpty()||aliases.get(0).trim().isEmpty()
                ||sources==null||sources.size()!=1)throw new IllegalArgumentException(usage);
        Path source=com.minion.core.tools.PathsGuard.resolve(workspace.cwd().toString(),sources.get(0)).toAbsolutePath().normalize();
        List<String> extra=new ArrayList<String>();
        for(int i=1;i<aliases.size();i++)extra.add(aliases.get(i));
        ProjectMemoryStore.Entry entry=store.rememberRule(normalizeType(text(args,"type")),text(args,"content"),
                text(args,"source").trim().isEmpty()?"用户明确要求；当前会话 "+(sessionId==null?"未知":sessionId):text(args,"source"),
                aliases.get(0),source,1L,extra);
        return "已登记"+(personal?"个人域":"项目域")+"规则 "+entry.id+"（规则名 "+aliases.get(0).trim()+"）；来源文件或规则正文变更后自动失效";
    }

    private boolean canDirectVerify(JsonObject args,boolean global){
        if(args==null)return false;
        String content=text(args,"content"),source=text(args,"source");
        if(MemorySafetyGuard.problem(content)!=null||MemorySafetyGuard.problem(source)!=null)return false;
        if(global&&(MemorySafetyGuard.unsafeGlobalText(content)||MemorySafetyGuard.unsafeGlobalText(source)))return false;
        if(!metadataSafe(args,"aliases",global))return false;
        String type=normalizeType(text(args,"type"));
        if(global&&!("identity".equals(type)||"user".equals(type)||"feedback".equals(type)))return false;
        if(hasValues(args,"source_paths")||hasValues(args,"conflicts")||hasValues(args,"supersedes")
                ||args.has("conditions")&&!args.get("conditions").isJsonNull()||sourceIsFile(source))return false;
        if(global&&!hasGlobalScope(latestRealUserText()))return false;
        return explicitUserRequest(global?"save_global":"save_project")&&!externalToolPollution();
    }
    private static boolean metadataSafe(JsonObject args,String key,boolean global){
        if(!args.has(key)||args.get(key).isJsonNull())return true;
        try{
            for(String value:strings(args,key,null)){
                if(global?MemorySafetyGuard.unsafeGlobalText(value):MemorySafetyGuard.problem(value)!=null)return false;
            }
            return true;
        }catch(RuntimeException invalid){return false;}
    }
    private boolean sourceIsFile(String source){
        if(source==null||source.trim().isEmpty())return false;
        String value=source.trim();if(mentionsProjectFile(value))return true;
        try{return Files.isRegularFile(Paths.get(workspace.workDir()).resolve(value).normalize());}
        catch(RuntimeException invalid){return true;}
    }
    private static boolean hasValues(JsonObject args,String key){
        if(!args.has(key)||args.get(key).isJsonNull())return false;
        JsonElement value=args.get(key);
        if(value.isJsonArray())return value.getAsJsonArray().size()>0;
        return value.isJsonPrimitive()&&!text(args,key).trim().isEmpty();
    }
    private boolean externalToolPollution(){
        int from=latestRealUserIndex();if(from<0)return true;
        for(int i=from+1;i<session.messages.size();i++){
            com.minion.core.llm.Message message=session.messages.get(i);if(message==null)continue;
            if(message.role==com.minion.core.llm.Message.Role.TOOL&&externalTool(message.name))return true;
            if(message.toolCalls!=null)for(com.minion.core.llm.ToolCall call:message.toolCalls)
                if(call!=null&&externalTool(call.name))return true;
        }
        return false;
    }
    private static boolean externalTool(String name){
        if(name==null)return false;String lower=name.toLowerCase(Locale.ROOT);
        return "webfetch".equals(lower)||"sitesearch".equals(lower)||"task".equals(lower)||"agentcontrol".equals(lower)
                ||"database".equals(lower)||"sqlite".equals(lower)||"sshexec".equals(lower)
                ||"clipboard".equals(lower)||"screen".equals(lower)||"window".equals(lower)
                ||lower.startsWith("browser")||lower.startsWith("mcp__")||lower.startsWith("ssh")
                ||lower.startsWith("sftp")||lower.startsWith("db")||lower.startsWith("computer");
    }
    private static String memoryId(JsonObject args,ProjectMemoryStore store)throws java.io.IOException{
        String id=text(args,"id").trim();
        if(!id.matches("[0-9a-fA-F-]{6,36}")||id.replace("-","").length()<6)throw new java.io.IOException("请提供 6–36 位记忆短 ID（可含连字符）");
        String prefix=id.toLowerCase(Locale.ROOT);
        ProjectMemoryStore.Entry found=null;
        for(ProjectMemoryStore.Entry entry:store.list())if(entry.id.toLowerCase(Locale.ROOT).startsWith(prefix)){
            if(found!=null)throw new java.io.IOException("短 ID 不唯一，请提供更多字符");
            found=entry;
        }
        if(found==null)throw new java.io.IOException("记忆短 ID 不存在");
        return found.id;
    }
    private String defaultSource(JsonObject args,ProjectMemoryStore.Details details){
        String source=text(args,"source").trim();if(!source.isEmpty())return source;
        if(details!=null&&details.sourcePaths!=null&&!details.sourcePaths.isEmpty())return String.join("；",details.sourcePaths);
        return (canDirectVerify(args,false)?"用户明确要求直录；会话 ":explicitUserRequest("save_project")?"用户明确要求；会话 ":"会话记录；会话 ")+(sessionId==null?"未知":sessionId);
    }
    private void validateSourcePaths(JsonObject args){
        if(!args.has("source_paths")||args.get("source_paths").isJsonNull())return;
        List<String> paths=strings(args,"source_paths",null);
        Path root=com.minion.core.tools.PathIdentity.canonicalOrNormalized(Paths.get(workspace.workDir()));
        for(String raw:paths){
            if(raw.matches(".*[<>\\x00-\\x1F\"|?*].*"))throw new IllegalArgumentException("source_paths 含非法 Windows 路径字符；口述偏好无需传 source_paths");
            Path file;
            try{file=com.minion.core.tools.PathIdentity.canonicalOrNormalized(root.resolve(raw));}
            catch(RuntimeException invalid){throw new IllegalArgumentException("source_paths 路径无效；口述偏好无需传 source_paths");}
            if(!file.startsWith(root))throw new IllegalArgumentException("source_paths 不能跨工作区；口述偏好无需传 source_paths");
            if(Files.isDirectory(file))throw new IllegalArgumentException("source_paths 只能是文件不能是目录；口述偏好无需传 source_paths");
        }
    }
    private static String normalizeType(String type){
        String value=type==null?"":type.trim().toLowerCase(Locale.ROOT);
        if("preference".equals(value)||"profile".equals(value))return "user";
        if("correction".equals(value))return "feedback";
        if("rule".equals(value)||"convention".equals(value)||"fact".equals(value))return "project";
        return value;
    }
    private static String describe(Path p){try{return Files.exists(p)?Files.size(p)+" bytes，修改 "+Files.getLastModifiedTime(p):"不存在";}catch(Exception e){return "读取失败";}}
    private static String text(JsonObject o,String k){
        if(o==null||!o.has(k)||o.get(k).isJsonNull()||!o.get(k).isJsonPrimitive())return "";
        return ToolArguments.text(o,k,"");
    }
    private static int parseInt(JsonObject o,String key,int fallback){return ToolArguments.integer(o,key,fallback);}
}
