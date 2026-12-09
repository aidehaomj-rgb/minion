package com.minion.core.team;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentToolPolicy;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ValidationResult;
import com.minion.core.tools.Workspace;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** W13 团队成员工具的角色口径包装：口径外的调用在门禁之前就拒绝并说明原因，口径内的原样交给原工具。 */
public class TeamRoleToolsTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    /** 记下执行次数的替身工具：永远“成功” */
    private static final class Counting implements Tool {
        final AtomicInteger runs=new AtomicInteger();final String name;
        Counting(String name){this.name=name;}
        @Override public String name(){return name;}
        @Override public String description(){return "计数";}
        @Override public JsonObject schema(){return new JsonObject();}
        @Override public ToolResult execute(JsonObject args){runs.incrementAndGet();return ToolResult.success("ran "+name);}
    }

    private static JsonObject args(String json){return JsonParser.parseString(json).getAsJsonObject();}

    @Test public void callsOutsideTheRoleAreRefusedBeforeTheGateWithAnExplanation()throws Exception{
        Path workDir=tmp.newFolder("project").toPath(),out=tmp.newFolder("out").toPath();
        Workspace ws=new Workspace(workDir.toString());
        AgentToolPolicy office=new AgentToolPolicy(false,"Read,Glob,Grep,Write,Edit,Document,Excel",out.toString());
        Counting write=new Counting("Write");TeamRoleTools.Gated gated=new TeamRoleTools.Gated(write,office,TeamRole.OFFICE);

        JsonObject outside=args("{\"path\":\""+workDir.resolve("nope.md").toString().replace('\\','/')+"\",\"content\":\"x\"}");
        ValidationResult verdict=gated.validateInput(outside);
        assertFalse(verdict.ok);assertEquals("role_policy",verdict.errorCode);
        assertTrue(verdict.message,verdict.message.startsWith("团队成员角色「office」不允许这次操作，未执行：Write "));
        assertTrue("告诉它这个角色能做什么",verdict.message.contains("产物只能写进自己的输出目录"));
        assertFalse("执行层兜底也拒绝",gated.execute(outside).ok);
        assertEquals("原工具没有被碰到",0,write.runs.get());

        JsonObject inside=args("{\"path\":\""+out.resolve("report.md").toString().replace('\\','/')+"\",\"content\":\"x\"}");
        assertTrue(gated.validateInput(inside).ok);
        assertTrue(gated.execute(inside).ok);
        assertEquals("口径内的交给原工具",1,write.runs.get());
    }

    @Test public void theToolsOwnValidationRunsFirst(){
        Tool strict=new Tool(){
            @Override public String name(){return "Write";}
            @Override public String description(){return "x";}
            @Override public JsonObject schema(){return new JsonObject();}
            @Override public ToolResult execute(JsonObject args){return ToolResult.success("ran");}
            @Override public ValidationResult validateInput(JsonObject args){return ValidationResult.invalid("缺少 path","missing");}
        };
        TeamRoleTools.Gated gated=new TeamRoleTools.Gated(strict,new AgentToolPolicy(false,"Write",tmp.getRoot().toString()),TeamRole.OFFICE);
        ValidationResult verdict=gated.validateInput(args("{\"content\":\"x\"}"));
        assertFalse(verdict.ok);assertEquals("原工具自己的校验在前","missing",verdict.errorCode);
    }

    @Test public void coderShellThatPassesTheWorktreePolicyIsNotTreatedAsHighRisk(){
        AgentToolPolicy policy=new AgentToolPolicy(false,"Bash,Build",tmp.getRoot().toString(),true);
        TeamRoleTools.Gated bash=new TeamRoleTools.Gated(new com.minion.core.tools.BashTool(new Workspace(tmp.getRoot().toString())),policy,TeamRole.CODER);
        assertFalse("过了 worktree 口径的命令不再逐条确认",bash.isHighRisk(args("{\"command\":\"mvn -v\"}")));
        assertFalse(bash.isHighRisk(args("{\"command\":\"git status\"}")));
        assertTrue("口径外的命令仍按原工具的高危判定",bash.isHighRisk(args("{\"command\":\"git commit -m x\"}")));
        assertTrue(bash.isHighRisk(args("{\"command\":\"curl http://x/y\"}")));
        TeamRoleTools.Gated build=new TeamRoleTools.Gated(new com.minion.core.tools.dev.BuildTool(new Workspace(tmp.getRoot().toString()),null),policy,TeamRole.CODER);
        assertTrue("构建 / 测试仍是高危：要向主界面冒泡",build.isHighRisk(args("{\"action\":\"test\",\"path\":\".\"}")));
        assertFalse(build.isHighRisk(args("{\"action\":\"detect\",\"path\":\".\"}")));
        assertEquals("名称原样透出给模型","Bash",bash.name());assertEquals("Build",build.name());
    }

    /**
     * 2026-12-10 审计 P1 #25：过了 worktree 口径的命令不再逐条确认，但现场喂给解释器的代码要除外——
     * 命令分析器只看命令行，看不到 python -c "…" 里面做了什么（联网、装包、提交都在口径之外）。
     */
    @Test public void inlineCodePassingTheWorktreePolicyStillNeedsConfirmation(){
        AgentToolPolicy policy=new AgentToolPolicy(false,"Bash,Build",tmp.getRoot().toString(),true);
        TeamRoleTools.Gated bash=new TeamRoleTools.Gated(new com.minion.core.tools.BashTool(new Workspace(tmp.getRoot().toString())),policy,TeamRole.CODER);
        for(String inline:new String[]{"python -c \"print(1)\"","cat build.py | python","node -e \"console.log(1)\"","perl -ne 'print' pom.xml","mvn test && python -c \"x\""})
            assertTrue(inline,bash.isHighRisk(args("{\"command\":\""+inline.replace("\\","\\\\").replace("\"","\\\"")+"\"}")));
        for(String ordinary:new String[]{"mvn -v","git status","python scripts/build.py","python -m pytest tests -q"})
            assertFalse(ordinary,bash.isHighRisk(args("{\"command\":\""+ordinary+"\"}")));
        // 不是 worktree 口径的角色不涉及
        assertFalse("没有 command 参数时不抛异常",bash.isHighRisk(args("{}")));
    }

    @Test public void officeToolsStayHighRiskWheneverTheUnderlyingToolSaysSo(){
        AgentToolPolicy office=new AgentToolPolicy(false,"Write",tmp.getRoot().toString());
        Tool risky=new Tool(){
            @Override public String name(){return "Write";}
            @Override public String description(){return "x";}
            @Override public JsonObject schema(){return new JsonObject();}
            @Override public ToolResult execute(JsonObject args){return ToolResult.success("ran");}
            @Override public boolean isHighRisk(JsonObject args){return true;}
        };
        assertTrue("不是 worktree 口径就不替它放宽",new TeamRoleTools.Gated(risky,office,TeamRole.OFFICE).isHighRisk(args("{\"path\":\"a.md\"}")));
    }
}
