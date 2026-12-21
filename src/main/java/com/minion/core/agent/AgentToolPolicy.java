package com.minion.core.agent;

import com.google.gson.JsonObject;
import java.util.*;

/** Fail closed for exploration. Shell/Python/MCP are never guessed to be read-only. */
public final class AgentToolPolicy {
    private final boolean readOnly;
    private final Set<String> allowed;
    private final String isolatedOutput;
    /** 代码子任务在自己的 git worktree 里执行（requiresMerge）：可以在 worktree 内跑编译 / 测试自测，口径见 {@link WorktreeCommandPolicy} */
    private final boolean worktreeCommands;
    /** 隔离输出目录下可见的内置文件工具（skill 是 W13 的只读版本：正文作为工具结果返回，不写任何东西） */
    private static final List<String> ISOLATED_FILE_TOOLS=Arrays.asList("read","viewimage","glob","grep","codeindex","files","structuredoutput","write","edit","multiedit","applypatch","document","excel","artwork","chart","knowledge","todowrite","todoread","artifactverification","skill");
    private static final Set<String> BLOCKED = new HashSet<String>(Arrays.asList(
            // skill 不在这里：W13 起子 Agent 可以只读加载技能（SubAgentLoop.skillLoader；没有加载器的入口仍按禁用处理）
            "task","context","memory","agentcontrol","askuserquestion","permission","secrets","update","discovertools","runtimejobs",
            // 切入 / 退出 worktree 改的是同项目会话共用的“当前目录”，只能由主 Agent 决定
            "enterworktree","exitworktree"));
    public AgentToolPolicy(boolean readOnly, String tools) {
        this(readOnly,tools,null);
    }
    public AgentToolPolicy(boolean readOnly,String tools,String isolatedOutput) {
        this(readOnly,tools,isolatedOutput,false);
    }
    /** worktreeCommands 只对有隔离目录的代码子任务有意义：没有隔离目录时它不放开任何工具 */
    public AgentToolPolicy(boolean readOnly,String tools,String isolatedOutput,boolean worktreeCommands) {
        this.readOnly=readOnly;
        this.isolatedOutput=isolatedOutput;
        this.worktreeCommands=worktreeCommands&&isolatedOutput!=null;
        allowed=new HashSet<String>();
        if(tools!=null) for(String t:tools.split("[,，\\s]+")) if(!t.isEmpty()) allowed.add(t.toLowerCase(Locale.ROOT));
    }
    public boolean readOnly() { return readOnly; }
    public String isolatedOutput(){return isolatedOutput;}
    public boolean worktreeCommands(){return worktreeCommands;}
    /** 主目录（worktree 子任务的 Bash 不许带着回到主目录的路径执行）；由 AgentLoop 在创建子 Agent 时设置 */
    private String mainRoot;
    public void setMainRoot(String root){mainRoot=root;}
    public boolean visible(String name) {
        String n=name.toLowerCase(Locale.ROOT);
        if(BLOCKED.contains(n)) return false;
        if(isolatedOutput!=null&&!ISOLATED_FILE_TOOLS.contains(n)
                &&!(worktreeCommands&&WorktreeCommandPolicy.isSelfCheckTool(n)))return false;
        if(!allowed.isEmpty()&&!allowed.contains(n)) return false;
        return !readOnly || Arrays.asList("read","viewimage","glob","grep","codeindex","files","structuredoutput","knowledge","todowrite","todoread","document","excel","artwork","git","artifactverification","skill").contains(n);
    }
    public boolean permits(String name, JsonObject args) {
        if(!visible(name)) return false;
        // worktree 自测工具的参数逐项核对（联网 / 装包 / 改系统 / git 写操作 / 后台进程在这里就拒绝，说明比权限门禁更具体）
        if(worktreeCommands&&WorktreeCommandPolicy.isSelfCheckTool(name))return WorktreeCommandPolicy.permits(name,args,isolatedOutput,mainRoot);
        // 只读 / 隔离的子任务：带导出路径的“只读”动作（如 Document gd_view + exportPath）也会写文件，导出只能落在自己的隔离目录里
        if((readOnly||isolatedOutput!=null)&&args!=null&&args.has("exportPath")&&!args.get("exportPath").isJsonNull()){
            if(readOnly||isolatedOutput==null)return false;
            try{java.nio.file.Path dest=java.nio.file.Paths.get(args.get("exportPath").getAsString());
                if(!dest.isAbsolute()||!com.minion.core.tools.PathsGuard.inside(isolatedOutput,dest))return false;
            }catch(Exception invalid){return false;}
        }
        if("Files".equalsIgnoreCase(name)&&(readOnly||isolatedOutput!=null))return ToolExecutionGuard.readOnly("Files",args);
        if("ArtifactVerification".equalsIgnoreCase(name)&&(readOnly||isolatedOutput!=null))return ToolExecutionGuard.readOnly("ArtifactVerification",args);
        if("Git".equalsIgnoreCase(name)&&readOnly)return ToolExecutionGuard.readOnly("Git",args);
        // A child can cite/read the shared knowledge base, but cannot promote its working notes to shared facts.
        if("knowledge".equalsIgnoreCase(name)) {
            String action=args.has("action")&&!args.get("action").isJsonNull()?args.get("action").getAsString().toLowerCase(Locale.ROOT):"";
            if(!Arrays.asList("search","list","read").contains(action)) return false;
        }
        if(isolatedOutput!=null){
            String action=args.has("action")&&!args.get("action").isJsonNull()?args.get("action").getAsString().toLowerCase(Locale.ROOT):"";
            if("Knowledge".equalsIgnoreCase(name)&&!Arrays.asList("search","list","read").contains(action))return false;
            String key=null;
            if(Arrays.asList("Write","Edit","MultiEdit").contains(name))key="path";
            if("ApplyPatch".equals(name)){
                java.util.List<String> targets=com.minion.core.tools.ApplyPatchTool.targetPaths(
                        args.has("patch")&&!args.get("patch").isJsonNull()?args.get("patch").getAsString():"");
                if(targets.isEmpty())return false;
                try{
                    for(String target:targets){
                        java.nio.file.Path dest=java.nio.file.Paths.get(target);
                        if(!dest.isAbsolute()||!com.minion.core.tools.PathsGuard.inside(isolatedOutput,dest))return false;
                    }
                }catch(Exception invalid){return false;}
            }
            if("Excel".equals(name)&&!com.minion.core.tools.data.ExcelTool.readOnlyAction(action))key="outputPath";
            if("Document".equals(name)&&!com.minion.core.tools.data.DocumentTool.readOnlyAction(action))key="outputPath";
            if("Artwork".equals(name)&&!com.minion.core.tools.artwork.ArtworkTool.readOnlyAction(action))key="template".equals(action)?"path":"outputPath";
            if("Chart".equals(name)&&!com.minion.core.tools.chart.ChartTool.readOnlyAction(action))key="outputPath";   // T21：worker 子 Agent 可往自己的输出目录画图
            if(key!=null){if(!args.has(key)||args.get(key).isJsonNull())return false;
                try{java.nio.file.Path dest=java.nio.file.Paths.get(args.get(key).getAsString());
                    if(!dest.isAbsolute()||!com.minion.core.tools.PathsGuard.inside(isolatedOutput,dest))return false;
                }catch(Exception invalid){return false;}}
        }
        if(readOnly&&"Artwork".equals(name))return ToolExecutionGuard.readOnly(name,args);
        if(readOnly&&Arrays.asList("document","excel").contains(name.toLowerCase(Locale.ROOT))) {
            String action=args.has("action")&&!args.get("action").isJsonNull()?args.get("action").getAsString().toLowerCase(Locale.ROOT):"";
            // read带filter同样会进入pandas.query，不能视为只读探查。
            if("excel".equalsIgnoreCase(name)&&args.has("filter")&&!args.get("filter").isJsonNull()&&!args.get("filter").getAsString().trim().isEmpty())return false;
            return "document".equalsIgnoreCase(name)?com.minion.core.tools.data.DocumentTool.readOnlyAction(action)
                    :com.minion.core.tools.data.ExcelTool.readOnlyAction(action);
        }
        if(readOnly&&"knowledge".equalsIgnoreCase(name)) {
            String action=args.has("action")&&!args.get("action").isJsonNull()?args.get("action").getAsString():"";
            return Arrays.asList("search","list","read").contains(action.toLowerCase(Locale.ROOT));
        }
        return true;
    }
}
