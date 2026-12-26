package com.minion.core.security.permission;

import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * P0-3 功能 B：引擎里那一行窗口放行。全部经 PermissionEngine.evaluate 的真实入口；窗口表用 RuleStore 的公开方法准备，
 * 包内的时钟和诊断口只用来观察。引擎只查不扣：这里的每一条断言之后已用次数都还是 0。
 */
public class SessionApprovalWindowEngineTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static final String KEY="{\"sql\":\"select 1\"}",WINDOW_REASON="会话短时窗口 allow: intranetquery";

    private static RuleStore storeWithWindow() {
        RuleStore view=new RuleStore().sessionView();
        view.addSessionApprovalWindow("IntranetQuery",KEY,60000L,5);
        return view;
    }

    private static PermissionContext ctx(PermissionContext.Mode mode,PermissionContext.ToolCheck check,
                                         boolean safety,boolean interaction,String windowKey) {
        return new PermissionContext(mode,check,interaction,safety,null,null,null,windowKey);
    }

    /** 带着窗口键的上下文：其余全保守，本来会落到第 13 步 */
    private static PermissionContext armed(){return ctx(PermissionContext.Mode.DEFAULT,PermissionContext.ToolCheck.PASSTHROUGH,false,false,KEY);}

    private static PermissionEngine.Verdict evaluate(String tool,RuleStore rules,PermissionContext ctx,String content) {
        return new PermissionEngine().evaluate(tool,content,rules,ctx);
    }

    private static int uses(RuleStore view) {
        List<String> lines=view.sessionApprovalWindowsDebug();
        assertEquals(lines.toString(),1,lines.size());
        String tail=lines.get(0).substring(lines.get(0).lastIndexOf('|')+1);
        return Integer.parseInt(tail.substring(0,tail.indexOf('/')));
    }

    private static PermissionRule rule(String spec,PermissionRule.Behavior behavior) {
        return PermissionRule.parse(spec,behavior,PermissionRule.Source.SESSION);
    }

    @Test public void anArmedContextOnAnOtherwiseDefaultAskIsAllowedByTheWindow() {
        RuleStore rules=storeWithWindow();
        PermissionEngine.Verdict verdict=evaluate("IntranetQuery",rules,armed(),null);
        assertTrue(verdict.allowed());
        assertEquals("排在普通规则之后，记在第 12 步",12,verdict.step);
        assertEquals(WINDOW_REASON,verdict.reason);
        assertEquals(0,uses(rules));
    }

    @Test public void aContextWithoutAWindowKeyStillGetsTheDefaultAsk() {
        RuleStore rules=storeWithWindow();
        PermissionContext[] contexts={
                new PermissionContext(PermissionContext.Mode.DEFAULT,PermissionContext.ToolCheck.PASSTHROUGH,false,false,null,null,null),
                PermissionContext.of(PermissionContext.Mode.DEFAULT),
                ctx(PermissionContext.Mode.DEFAULT,PermissionContext.ToolCheck.PASSTHROUGH,false,false,null),
                ctx(PermissionContext.Mode.DEFAULT,PermissionContext.ToolCheck.PASSTHROUGH,false,false,"")};
        for(PermissionContext context:contexts){
            PermissionEngine.Verdict verdict=evaluate("IntranetQuery",rules,context,null);
            assertTrue(context.describe(),verdict.needsAsk());
            assertEquals(13,verdict.step);
            assertEquals("默认询问",verdict.reason);
        }
        assertEquals("这些查询一次都没扣",0,uses(rules));
    }

    @Test public void queryingTheEngineNeverSpendsAUse() {
        RuleStore rules=storeWithWindow();
        for(int i=0;i<7;i++)assertEquals(WINDOW_REASON,evaluate("IntranetQuery",rules,armed(),null).reason);
        assertEquals("查七次，已用仍是 0",0,uses(rules));
        assertTrue(rules.windowAllows("intranetquery",KEY));
        assertEquals(0,uses(rules));
        assertTrue(rules.consumeWindow("intranetquery",KEY));
        assertEquals("只有确认门的扣减入口会让它变成 1",1,uses(rules));
    }

    @Test public void matchingIsByExactToolAndExactKey() {
        RuleStore rules=storeWithWindow();
        String[] otherKeys={"{\"sql\":\"select 2\"}","{\"sql\":\"select 1 \"}","{\"sql\":\"select 1\",\"x\":1}","{\"q\":\"select 1\"}"};
        for(String other:otherKeys){
            PermissionEngine.Verdict verdict=evaluate("IntranetQuery",rules,
                    ctx(PermissionContext.Mode.DEFAULT,PermissionContext.ToolCheck.PASSTHROUGH,false,false,other),null);
            assertEquals(other,13,verdict.step);
            assertTrue(verdict.needsAsk());
        }
        assertEquals("别的工具拿同样的键也不行",13,evaluate("OtherQuery",rules,armed(),null).step);
        assertEquals(0,uses(rules));
    }

    /** 在带着窗口键的上下文里，前面的步骤照常先裁决，窗口插不进去 */
    private static void comesFirst(String label,PermissionRule rule,PermissionContext context,
                                   PermissionEngine.Verdict.Outcome outcome,int step) {
        RuleStore rules=storeWithWindow();
        if(rule!=null)rules.addRule(rule);
        PermissionEngine.Verdict verdict=evaluate("IntranetQuery",rules,context,"select 1");
        assertEquals(label,step,verdict.step);
        assertEquals(label,outcome,verdict.outcome);
        assertFalse(label,verdict.reason.startsWith("会话短时窗口"));
        assertEquals("这些裁决都不动窗口",0,uses(rules));
    }

    @Test public void deniesForcedAsksSafetyHitsAndPlanModeAllComeBeforeTheWindow() {
        PermissionContext.Mode d=PermissionContext.Mode.DEFAULT;
        PermissionContext.ToolCheck pass=PermissionContext.ToolCheck.PASSTHROUGH,ask=PermissionContext.ToolCheck.ASK;
        comesFirst("整工具 deny",rule("IntranetQuery",PermissionRule.Behavior.DENY),armed(),PermissionEngine.Verdict.Outcome.DENY,1);
        comesFirst("内容级 deny",rule("IntranetQuery(select*)",PermissionRule.Behavior.DENY),armed(),PermissionEngine.Verdict.Outcome.DENY,2);
        comesFirst("工具自检 deny",null,ctx(d,PermissionContext.ToolCheck.DENY,false,false,KEY),PermissionEngine.Verdict.Outcome.DENY,3);
        comesFirst("plan 模式拒绝非只读工具",null,ctx(PermissionContext.Mode.PLAN,pass,false,false,KEY),PermissionEngine.Verdict.Outcome.DENY,3);
        comesFirst("工具声明必须用户交互",null,ctx(d,ask,false,true,KEY),PermissionEngine.Verdict.Outcome.ASK,4);
        comesFirst("整工具 ask",rule("IntranetQuery",PermissionRule.Behavior.ASK),armed(),PermissionEngine.Verdict.Outcome.ASK,5);
        comesFirst("内容级 ask",rule("IntranetQuery(select*)",PermissionRule.Behavior.ASK),armed(),PermissionEngine.Verdict.Outcome.ASK,6);
        comesFirst("敏感路径强制询问",null,ctx(d,pass,true,false,KEY),PermissionEngine.Verdict.Outcome.ASK,7);
        comesFirst("工具自检 ask",null,ctx(d,ask,false,false,KEY),PermissionEngine.Verdict.Outcome.ASK,8);
    }

    @Test public void ordinaryAllowsAreReportedAsRulesNotAsTheWindow() {
        RuleStore whole=storeWithWindow();
        whole.addRule(rule("IntranetQuery",PermissionRule.Behavior.ALLOW));
        PermissionEngine.Verdict byRule=evaluate("IntranetQuery",whole,armed(),null);
        assertTrue(byRule.allowed());
        assertEquals("整工具 allow 规则: intranetquery",byRule.reason);
        RuleStore content=storeWithWindow();
        content.addRule(rule("IntranetQuery(select*)",PermissionRule.Behavior.ALLOW));
        PermissionEngine.Verdict byContent=evaluate("IntranetQuery",content,armed(),"select 1");
        assertTrue(byContent.allowed());
        assertEquals("同在第 12 步，靠 reason 前缀和窗口放行区分开",12,byContent.step);
        assertTrue(byContent.reason,byContent.reason.startsWith("内容级 allow 规则"));
        assertEquals("bypass 模式",9,evaluate("IntranetQuery",storeWithWindow(),
                ctx(PermissionContext.Mode.BYPASS,PermissionContext.ToolCheck.PASSTHROUGH,false,false,KEY),null).step);
        assertEquals("低危工具自检放行",10,evaluate("IntranetQuery",storeWithWindow(),
                ctx(PermissionContext.Mode.DEFAULT,PermissionContext.ToolCheck.ALLOW,false,false,KEY),null).step);
    }

    @Test public void aRestrictedStoreIsNeverAllowedByAWindow() throws Exception {
        Path policy=tmp.newFolder().toPath().resolve("settings.json");
        Files.write(policy,"{\"permissions\":{\"deny\":[\"Bash\"],\"managedOnly\":{\"x\":1}}}".getBytes(StandardCharsets.UTF_8));
        RuleStore restricted=new RuleStore().addSource(policy,PermissionRule.Source.POLICY);
        RuleStore view=restricted.sessionView();
        view.addSessionApprovalWindow("IntranetQuery",KEY,60000L,5);
        assertFalse(view.windowAllows("intranetquery",KEY));
        PermissionEngine.Verdict verdict=evaluate("IntranetQuery",view,armed(),null);
        assertTrue("受限模式下默认询问照旧收紧为拒绝",verdict.denied());
        assertEquals(13,verdict.step);
        assertFalse(verdict.reason.startsWith("会话短时窗口"));
        assertEquals(0,uses(view));
    }

    @Test public void aManagedOnlyStoreIsNeverAllowedByAWindow() throws Exception {
        Path policy=tmp.newFolder().toPath().resolve("settings.json");
        Files.write(policy,"{\"permissions\":{\"allow\":[\"Read\"],\"managedOnly\":true}}".getBytes(StandardCharsets.UTF_8));
        RuleStore managed=new RuleStore().addSource(policy,PermissionRule.Source.POLICY);
        RuleStore view=managed.sessionView();
        assertTrue("会话视图沿用上级的 managedOnly 声明",view.managedOnly());
        view.addSessionApprovalWindow("IntranetQuery",KEY,60000L,5);
        assertFalse("仅托管：会话层的临时放行一律失效，窗口不认",view.windowAllows("intranetquery",KEY));
        PermissionEngine.Verdict verdict=evaluate("IntranetQuery",view,armed(),null);
        assertTrue(verdict.needsAsk());
        assertEquals("裁决不是窗口放行，是原来的默认询问",13,verdict.step);
        assertEquals("默认询问",verdict.reason);
        assertEquals(0,uses(view));

        Path ordinary=tmp.newFolder().toPath().resolve("settings.json");
        Files.write(ordinary,"{\"permissions\":{\"allow\":[\"Read\"]}}".getBytes(StandardCharsets.UTF_8));
        RuleStore control=new RuleStore().addSource(ordinary,PermissionRule.Source.POLICY).sessionView();
        assertFalse(control.managedOnly());
        control.addSessionApprovalWindow("IntranetQuery",KEY,60000L,5);
        assertTrue("对照：同一份策略不声明仅托管，窗口照常生效",control.windowAllows("intranetquery",KEY));
        assertEquals(WINDOW_REASON,evaluate("IntranetQuery",control,armed(),null).reason);
    }

    @Test public void spentOrExpiredWindowsLeaveTheDefaultAsk() {
        RuleStore spent=new RuleStore().sessionView();
        spent.addSessionApprovalWindow("IntranetQuery",KEY,60000L,1);
        assertTrue(spent.consumeWindow("intranetquery",KEY));
        assertEquals(13,evaluate("IntranetQuery",spent,armed(),null).step);

        AtomicLong now=new AtomicLong(5000L);
        RuleStore expiring=new RuleStore().sessionView();
        expiring.approvalWindowClock(now::get);
        expiring.addSessionApprovalWindow("IntranetQuery",KEY,1000L,5);
        now.set(6000L);
        PermissionEngine.Verdict verdict=evaluate("IntranetQuery",expiring,armed(),null);
        assertEquals(13,verdict.step);
        assertTrue(verdict.needsAsk());
        assertEquals("默认询问",verdict.reason);
    }
}
