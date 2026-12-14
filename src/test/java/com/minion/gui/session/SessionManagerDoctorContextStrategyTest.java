package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

/**
 * 界面 /doctor 的「上下文策略」一项（能力补齐 WP7）：前缀稳定（出厂开）压着工具结果预算时，配置里
 * toolResults.budget.enabled=true 是假开启，doctor 要照实报出来。结论与命令行 doctor、/config 出自同一处（ContextStrategy），
 * doctor 只报不改——不会为了开预算去替用户关前缀稳定。
 */
public class SessionManagerDoctorContextStrategyTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    /** jar 目录下的 config.properties 只写这几行（其余取出厂默认），返回 /doctor 输出里「上下文策略」那一项 */
    private String strategyRow(String configLines) throws Exception {
        Path jar=tmp.newFolder("jar").toPath();
        Files.write(jar.resolve("config.properties"),(configLines+"\n").getBytes(StandardCharsets.UTF_8));
        SessionManager manager=new SessionManager(new ConfirmUi(){
            @Override public Decision ask(String message){return Decision.APPROVE;}
        },Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        try{
            String text=manager.doctorText();
            StringBuilder row=new StringBuilder();
            for(String line:text.split("\\r?\\n")) if(line.contains("上下文策略")) row.append(line).append('\n');
            assertTrue("/doctor 里没有「上下文策略」这一项; 实际输出: "+text,row.length()>0);
            return row.toString();
        }finally{manager.shutdown();}
    }

    @Test public void aMaskedBudgetIsReportedAsAFakeOnWithTheWayOut()throws Exception{
        // 离线预设里就是这一组：预算写着 true，前缀稳定也开着
        String row=strategyRow("toolResults.budget.enabled=true");
        assertTrue(row,row.contains("A 前缀稳定"));
        assertTrue("要明说是假开启",row.contains("[警告] 假开启"));
        assertTrue(row,row.contains("toolResults.budget.enabled=true"));
        assertTrue(row,row.contains("不生效"));
        assertTrue("要给出路",row.contains("context.preservePrefixCache=false"));
        assertTrue("不会替用户切换",row.contains("不会替你切换"));
        assertFalse("是配置上的提醒，不是探测失败: "+row,row.contains("[失败]"));
    }

    @Test public void aBoundedHistorySetupIsReportedAsBWithoutAnyWarning()throws Exception{
        String row=strategyRow("context.preservePrefixCache=false\ntoolResults.budget.enabled=true");
        assertTrue(row,row.contains("B 有界历史"));
        assertTrue(row,row.contains("会话原文不动"));
        assertFalse("两个键配合得当，不该报假开启: "+row,row.contains("假开启"));
        assertFalse(row,row.contains("[警告]"));
    }

    @Test public void microcompactGetsItsOwnHintBecauseItChangesThePersistedSession()throws Exception{
        String row=strategyRow("microcompact.enabled=true\nmicrocompact.idleMinutes=5");
        assertTrue(row,row.contains("microcompact.enabled=true"));
        assertTrue(row,row.contains("[提示]"));
        assertTrue(row,row.contains("5 分钟"));
        assertTrue("关开关不会恢复要说清楚",row.contains("不会恢复"));
        assertTrue(row,row.contains("备份"));
        assertFalse("microcompact 默认关，开着是使用者自己的选择，不是告警: "+row,row.contains("[警告]"));
    }

    @Test public void theFactorySetupIsReportedAsAPrefixStableWithoutAnyMarker()throws Exception{
        String row=strategyRow("# 出厂默认，没有显式设置");
        assertTrue(row,row.contains("A 前缀稳定"));
        assertTrue(row,row.contains("toolResults.budget.enabled=false"));
        assertFalse(row,row.contains("[警告]")||row.contains("[提示]")||row.contains("[失败]"));
    }
}
