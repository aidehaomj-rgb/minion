package com.minion.gui;

import com.minion.core.agent.RuntimeJobRegistry;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

/** W13 统一作业账本在右侧「运行」面板上的呈现（纯函数部分，不需要 JavaFX 工具包）。 */
public class WorkspaceRuntimePaneRowsTest {
    private static RuntimeJobRegistry.JobRecord job(String kind,String externalId,RuntimeJobRegistry.Status status,String description){
        RuntimeJobRegistry.JobRecord job=new RuntimeJobRegistry.JobRecord();
        job.jobId="01234567-abcd";job.kind=kind;job.externalInstanceId=externalId;job.status=status;job.description=description;
        job.detail="详情";job.resultPath="C:/out/a.txt";return job;
    }

    @Test public void ledgerRowsSayWhichKindOfUnifiedWorkTheyAre(){
        assertEquals("子任务",WorkspaceRuntimePane.Row.kindLabel(job("child","c1",RuntimeJobRegistry.Status.RUNNING,"子任务（第 1 次）：处理 a")));
        assertEquals("自动化",WorkspaceRuntimePane.Row.kindLabel(job("automation","job-1",RuntimeJobRegistry.Status.COMPLETED,"自动化：每日日报")));
        assertEquals("浏览器下载",WorkspaceRuntimePane.Row.kindLabel(job("browser:download","g",RuntimeJobRegistry.Status.WAITING_EXTERNAL,"浏览器下载：a.bin")));
        assertEquals("后台",WorkspaceRuntimePane.Row.kindLabel(job("process:bash","42",RuntimeJobRegistry.Status.RUNNING,"npm test")));
        assertEquals("没有种类的旧记录也叫后台", "后台", WorkspaceRuntimePane.Row.kindLabel(job(null,null,RuntimeJobRegistry.Status.RUNNING,"旧")));
    }

    @Test public void aLabelNamesTheKindTheStatusAndTheDescription(){
        WorkspaceRuntimePane.Row row=WorkspaceRuntimePane.Row.job(job("automation","job-1",RuntimeJobRegistry.Status.COMPLETED,"自动化：每日日报"));
        assertEquals("01234567  [自动化 completed]  自动化：每日日报",row.label);
        assertTrue(row.detail,row.detail.startsWith("类型: 自动化\nID: 01234567-abcd\n状态: completed\n种类: automation\n说明: 自动化：每日日报"));
        assertTrue(row.detail,row.detail.contains("\n结果: C:/out/a.txt")&&row.detail.endsWith("\n取消: 否"));
        assertEquals("01234567  [浏览器下载 waiting_external]  浏览器下载：a.bin",
                WorkspaceRuntimePane.Row.job(job("browser:download","g",RuntimeJobRegistry.Status.WAITING_EXTERNAL,"浏览器下载：a.bin")).label);
    }

    @Test public void aChildAlreadyListedFromTaskStateIsNotRepeatedFromTheLedger(){
        RuntimeJobRegistry.JobRecord child=job("child","c-1",RuntimeJobRegistry.Status.RUNNING,"子任务（第 1 次）：处理 a");
        assertTrue("同一个子 Agent：TaskState 那行信息更全，账本这行不再重复列",
                WorkspaceRuntimePane.Row.duplicatesChild(child,new HashSet<String>(Arrays.asList("c-0","c-1"))));
        assertFalse("账本里有、TaskState 里已经没有的（比如上一个任务留下的）：照旧列出来",
                WorkspaceRuntimePane.Row.duplicatesChild(child,new HashSet<String>(Arrays.asList("c-0"))));
        assertFalse(WorkspaceRuntimePane.Row.duplicatesChild(child,new HashSet<String>()));
        assertFalse("不是子任务的记录永远列",WorkspaceRuntimePane.Row.duplicatesChild(
                job("automation","c-1",RuntimeJobRegistry.Status.RUNNING,"自动化"),new HashSet<String>(Arrays.asList("c-1"))));
        assertFalse(WorkspaceRuntimePane.Row.duplicatesChild(job("child",null,RuntimeJobRegistry.Status.RUNNING,"x"),new HashSet<String>(Arrays.asList("c-1"))));
    }
}
