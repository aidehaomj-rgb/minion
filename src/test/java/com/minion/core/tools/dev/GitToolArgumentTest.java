package com.minion.core.tools.dev;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.FGitFixture;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.*;

/** 2026-12-01 审查：remote / branch / name 由模型给出、原样拼进 git 命令行。`--force` 能通过分支名校验，
 *  `--upload-pack=<命令>` 这类值会被 Git 当成选项执行。这些参数必须先校验再拼接。 */
public class GitToolArgumentTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static JsonObject args(String json){return JsonParser.parseString(json).getAsJsonObject();}

    private ToolResult run(String json)throws Exception{
        Path repo=FGitFixture.create();
        return new GitTool(new Workspace(repo.toString())).execute(args(json));
    }

    @Test public void optionLookingValuesAreRejectedBeforeReachingGit()throws Exception{
        assertTrue(run("{\"action\":\"checkout\",\"name\":\"--force\"}").output.contains("分支名非法"));
        assertTrue(run("{\"action\":\"branch\",\"name\":\"-D\"}").output.contains("分支名非法"));
        assertTrue(run("{\"action\":\"merge\",\"branch\":\"--no-ff\"}").output.contains("合法 branch"));
        assertTrue(run("{\"action\":\"push\",\"remote\":\"--upload-pack=calc.exe\"}").output.contains("remote 非法"));
        assertTrue(run("{\"action\":\"push\",\"branch\":\"--force\"}").output.contains("branch 非法"));
        assertTrue(run("{\"action\":\"pull\",\"remote\":\"--exec=calc.exe\"}").output.contains("remote 非法"));
        assertTrue(run("{\"action\":\"push\",\"remote\":\"origin --force\"}").output.contains("remote 非法"));
    }

    @Test public void ordinaryRemotesAndRefspecsStillReachGit()throws Exception{
        ToolResult push=run("{\"action\":\"push\",\"remote\":\"origin\",\"branch\":\"main\"}");
        assertFalse(push.output,push.output.contains("非法"));
        ToolResult refspec=run("{\"action\":\"push\",\"remote\":\"origin\",\"branch\":\"+refs/heads/f-fixture:refs/heads/x\"}");
        assertFalse(refspec.output,refspec.output.contains("非法"));
        ToolResult url=run("{\"action\":\"pull\",\"remote\":\"https://example.invalid/a.git\",\"branch\":\"main\"}");
        assertFalse(url.output,url.output.contains("非法"));
    }
}
