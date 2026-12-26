package com.minion.core.security.permission;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.PermissionExplainer;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * P0-3 功能 B：会话短时审批窗口。全部经 ConfirmGate.check 的真实入口：测试工具自检恒为 PASSTHROUGH，
 * 经真实的 13 步管线落到第 13 步默认询问，再由确认卡替身回答。包内可见的 RuleStore 诊断口和注入时钟
 * 只用来观察和构造边界，不替代任何生产判断。
 */
public class SessionApprovalWindowTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static final String ON="permission.window.enabled",LIST="permission.window.tools",
            TTL="permission.window.ttlMs",USES="permission.window.maxUses",DEFAULT_ASK="PermissionEngine 第 13 步: 默认询问";

    /** 非 Bash 的高危测试工具：isHighRisk 恒为 true，经 PASSTHROUGH 落到第 13 步 */
    private static final class IntranetQuery implements Tool {
        private final String name;
        IntranetQuery(String name){this.name=name;}
        @Override public String name(){return name;}
        @Override public String description(){return "测试用工具";}
        @Override public JsonObject schema(){return new JsonObject();}
        @Override public ToolResult execute(JsonObject args){return ToolResult.success("ok");}
        @Override public boolean isHighRisk(JsonObject args){return true;}
        @Override public boolean isReadOnly(JsonObject args){return false;}
    }
    private static final IntranetQuery QUERY=new IntranetQuery("IntranetQuery");

    /** 记下每次询问的判定来源（第几步、为什么）；按队列回答，队列空了按 fallback */
    private static final class Recording implements ConfirmUi {
        final List<String> sources=new ArrayList<String>();
        private final Deque<Decision> scripted=new ArrayDeque<Decision>();
        Decision fallback=Decision.APPROVE;
        Recording(Decision... decisions){scripted.addAll(Arrays.asList(decisions));}
        @Override public Decision ask(String message){return askDetailed(null,message);}
        @Override public Decision askDetailed(PermissionExplainer.Explanation explanation,String message){
            sources.add(explanation==null?message:explanation.decisionSource);
            Decision d=scripted.poll();
            return d==null?fallback:d;
        }
    }

    private static JsonObject args(String json){return JsonParser.parseString(json).getAsJsonObject();}

    private Config config(String... settings) throws Exception {
        Config c=Config.load(tmp.newFolder().toPath());
        for(int i=0;i<settings.length;i+=2)c.set(settings[i],settings[i+1]);
        return c;
    }

    /** 单独构造的门（两层合一）：窗口记在它自己的项目规则库里 */
    private static RuleStore store(ConfirmGate gate) throws Exception {
        Field f=ConfirmGate.class.getDeclaredField("ruleStore");f.setAccessible(true);
        return (RuleStore)f.get(gate);
    }

    private static int uses(RuleStore view) {
        List<String> lines=view.sessionApprovalWindowsDebug();
        assertEquals(lines.toString(),1,lines.size());
        String tail=lines.get(0).substring(lines.get(0).lastIndexOf('|')+1);
        return Integer.parseInt(tail.substring(0,tail.indexOf('/')));
    }

    /** 指定键那条窗口的已用次数 */
    private static int usesOf(RuleStore view,String windowKey) {
        for(String line:view.sessionApprovalWindowsDebug()){
            String[] parts=line.split("\\|");
            if(parts[1].equals(windowKey))return Integer.parseInt(parts[3].substring(0,parts[3].indexOf('/')));
        }
        fail("没有这条窗口："+windowKey);
        return -1;
    }

    private static List<String> listing(Path dir) throws Exception {
        List<String> out=new ArrayList<String>();
        Files.walk(dir).forEach(p->out.add(dir.relativize(p)+(Files.isRegularFile(p)?":"+p.toFile().length():"")));
        Collections.sort(out);
        return out;
    }

    @Test public void selfProofTheMockToolReallyFallsThroughToTheDefaultAsk() throws Exception {
        Recording ui=new Recording();
        Config factory=config();
        assertFalse(factory.permissionWindowEnabled());assertEquals("",factory.permissionWindowTools());
        assertTrue(new ConfirmGate(factory,ui).check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals(1,ui.sources.size());
        assertEquals("测的是真实的第 13 步路径",Collections.singletonList(DEFAULT_ASK),ui.sources);
    }

    @Test public void eachApprovalSilencesExactlyMaxUsesIdenticalCallsAndEveryExecutionBooksOne() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery",USES,"2"),ui);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("第一次：弹窗并批准",1,ui.sources.size());
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("接下来两次同工具同参数免弹窗",1,ui.sources.size());
        assertEquals("两次实际执行各扣一次",2,uses(store(gate)));
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("名额用完：重新弹窗",2,ui.sources.size());
        assertEquals("重新弹的仍是默认询问",DEFAULT_ASK,ui.sources.get(1));
        assertEquals("用户再批准，开出的是新窗口",0,uses(store(gate)));
    }

    @Test public void anEmptyListOrAToolOutsideTheListNeverOpensAWindow() throws Exception {
        for(String[] settings:new String[][]{{ON,"true"},{ON,"true",LIST,"OtherTool"}}){
            Recording ui=new Recording();
            ConfirmGate gate=new ConfirmGate(config(settings),ui);
            for(int i=0;i<3;i++)assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
            assertEquals(Arrays.toString(settings),3,ui.sources.size());
            assertTrue(store(gate).sessionApprovalWindowsDebug().isEmpty());
        }
    }

    @Test public void theListIgnoresCaseAndSurroundingSpaces() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST," Other , intranetquery "),ui);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("名单写小写、工具名首字母大写，照常生效",1,ui.sources.size());
    }

    @Test public void bashIsExcludedEvenWhenTheAdministratorListsIt() throws Exception {
        Tool bash=new IntranetQuery("Bash");
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"Bash,bash,BASH"),ui);
        for(int i=0;i<3;i++)assertTrue(gate.check(bash,args("{\"command\":\"echo hi\"}")));
        assertEquals("Bash 每次都弹窗",3,ui.sources.size());
        assertTrue(store(gate).sessionApprovalWindowsDebug().isEmpty());
    }

    @Test public void factoryDefaultsAskEveryTime() throws Exception {
        for(String[] settings:new String[][]{{},{ON,"false",LIST,"IntranetQuery"}}){
            Recording ui=new Recording();
            ConfirmGate gate=new ConfirmGate(config(settings),ui);
            for(int i=0;i<4;i++)assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
            assertEquals(Arrays.toString(settings),4,ui.sources.size());
        }
        Recording ui=new Recording();
        ConfirmGate listedButOff=new ConfirmGate(config(LIST,"IntranetQuery"),ui);
        assertTrue(listedButOff.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("名单写了但开关是出厂的关：照常弹窗",1,ui.sources.size());
        assertTrue(store(listedButOff).sessionApprovalWindowsDebug().isEmpty());
    }

    @Test public void argumentsCannotSwitchTheWindowOnOrAddAToolToTheList() throws Exception {
        String[] injected={"{\"sql\":\"select 1\",\"permission.window.tools\":\"IntranetQuery\"}",
                "{\"sql\":\"select 1\",\"tools\":\"IntranetQuery\",\"windowEnabled\":true,\"enabled\":true,\"permission.window.enabled\":true}"};
        String[][] settings={{},{ON,"true"},{LIST,"IntranetQuery"},{ON,"false",LIST,"IntranetQuery"}};
        for(String[] cfg:settings)for(String json:injected){
            Recording ui=new Recording();
            ConfirmGate gate=new ConfirmGate(config(cfg),ui);
            for(int i=0;i<2;i++)assertTrue(gate.check(QUERY,args(json)));
            assertEquals("开关关着或名单为空时，参数里怎么写都照常弹窗 "+Arrays.toString(cfg)+" "+json,2,ui.sources.size());
            assertTrue(store(gate).sessionApprovalWindowsDebug().isEmpty());
        }
    }

    @Test public void anArgumentNamedWindowKeyCannotBorrowAnotherCallsWindow() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery"),ui);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals(1,ui.sources.size());
        JsonObject forged=new JsonObject();forged.addProperty("sql","select 2");
        forged.addProperty("windowKey",RuleStore.windowKey(args("{\"sql\":\"select 1\"}")));
        assertTrue(gate.check(QUERY,forged));
        assertEquals("模型自己塞的 windowKey 只是普通参数：参数不同，不命中",2,ui.sources.size());
        assertTrue(gate.check(QUERY,args("{\"windowKey\":\"anything\"}")));
        assertEquals(3,ui.sources.size());
        assertEquals("原窗口没有被这些调用动过",0,usesOf(store(gate),RuleStore.windowKey(args("{\"sql\":\"select 1\"}"))));
    }

    @Test public void afterTheTtlTheSameCallAsksAgain() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery",TTL,"100"),ui);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        long approvedAt=System.currentTimeMillis();
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals(1,ui.sources.size());
        long deadline=approvedAt+100+150;
        while(System.currentTimeMillis()<deadline)Thread.sleep(10);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("窗口到期（配置的 100 毫秒就是夹到的下限）：同参数重新弹窗",2,ui.sources.size());
    }

    @Test public void windowsBelongToOneSessionViewAndClearingRestoresAsking() throws Exception {
        Recording ui=new Recording();
        ConfirmGate project=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery"),ui);
        ConfirmGate a=project.forSession("A"),b=project.forSession("B");
        assertTrue(a.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertTrue(a.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals(1,ui.sources.size());
        assertTrue(b.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("会话 B 看不到会话 A 的窗口",2,ui.sources.size());
        assertTrue(b.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("B 自己批准后也有自己的窗口",2,ui.sources.size());
        b.clearSessionApprovalWindows();
        assertTrue(b.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("清掉 B 的窗口后 B 恢复弹窗",3,ui.sources.size());
        assertTrue(a.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("清 B 不影响 A",3,ui.sources.size());
        a.clearSessionApprovalWindows();
        assertTrue(a.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("清掉 A 的窗口后 A 恢复弹窗",4,ui.sources.size());
    }

    @Test public void openingAndUsingAWindowWritesNothingToDisk() throws Exception {
        Path workspace=tmp.newFolder().toPath();
        Path settings=workspace.resolve(".minion/settings.json"),local=workspace.resolve(".minion/settings.local.json");
        Files.createDirectories(settings.getParent());
        Files.write(settings,"{\"permissions\":{\"allow\":[]}}".getBytes(StandardCharsets.UTF_8));
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery"),ui);
        gate.setProjectSettings(settings,local);
        gate.setWorkspaceRoot(workspace);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        List<String> before=listing(workspace);
        int rules=gate.ruleSnapshot().size();
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals(1,ui.sources.size());
        assertEquals("开窗与窗口内自动放行之后，工作区里一个文件都没多、没变",before,listing(workspace));
        assertEquals(rules,gate.ruleSnapshot().size());
        assertEquals("{\"permissions\":{\"allow\":[]}}",new String(Files.readAllBytes(settings),StandardCharsets.UTF_8));
        assertFalse(Files.exists(local));
    }

    @Test public void onlyExactlyTheSameArgumentsMatchWhileAnyDifferenceAsksAgain() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery"),ui);
        assertTrue(gate.check(QUERY,args("{\"action\":\"click\",\"selector\":\"#save\"}")));
        assertTrue(gate.check(QUERY,args("{\"action\":\"click\",\"selector\":\"#save\"}")));
        assertEquals("参数一字不差：命中",1,ui.sources.size());
        int asked=1;   // 每批准一次不同的参数，就多问一次、多开一条它自己的窗口
        for(String different:new String[]{"{\"selector\":\"#save \",\"action\":\"click\"}","{\"action\":\"click\",\"selector\":\"#Save\"}",
                "{\"action\":\"click\",\"selector\":\"#delete\"}","{\"action\":\"click\",\"selector\":\"#save\",\"extra\":1}"}){
            assertTrue(gate.check(QUERY,args(different)));
            assertEquals("参数有一处不同就另算一次调用："+different,++asked,ui.sources.size());
        }
        assertTrue(gate.check(QUERY,args("{\"q\":\"a  b\"}")));
        assertTrue(gate.check(QUERY,args("{\"q\":\"a b\"}")));
        assertEquals("字符串里少一个空格也是另一次调用",asked+2,ui.sources.size());
    }

    @Test public void whenTheUseCannotBeBookedTheCallFallsBackToTheDefaultAsk() throws Exception {
        Recording refusing=new Recording(ConfirmUi.Decision.APPROVE,ConfirmUi.Decision.REJECT);
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery",USES,"5"),refusing);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        RuleStore store=store(gate);
        long expires=Long.parseLong(store.sessionApprovalWindowsDebug().get(0).split("\\|")[2]);
        AtomicLong reads=new AtomicLong();
        store.approvalWindowClock(()->reads.getAndIncrement()==0?expires-1:expires);   // 查询那一刻还有效，扣次数那一刻刚过期
        assertFalse("回落到默认询问后由用户决定：这次用户拒绝",gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals(2,refusing.sources.size());
        assertEquals("回落走的确实是默认询问",DEFAULT_ASK,refusing.sources.get(1));
        assertTrue("过期的那条在扣减入口被清掉",store.sessionApprovalWindowsDebug().isEmpty());

        Recording approving=new Recording();
        ConfirmGate second=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery",USES,"5"),approving);
        assertTrue(second.check(QUERY,args("{\"sql\":\"select 1\"}")));
        RuleStore store2=store(second);
        long expires2=Long.parseLong(store2.sessionApprovalWindowsDebug().get(0).split("\\|")[2]);
        AtomicLong reads2=new AtomicLong();
        store2.approvalWindowClock(()->reads2.getAndIncrement()==0?expires2-1:expires2);
        assertTrue("用户在回落的询问上点了允许：照常执行",second.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("既不是直接放行（问了人），也不是拒绝",2,approving.sources.size());
        assertEquals(DEFAULT_ASK,approving.sources.get(1));
        assertEquals("重新批准后是新窗口",0,uses(store2));
    }

    @Test public void maxUsesBelowOneIsClampedToOne() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery",USES,"0"),ui);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("次数夹到 1：下一次免弹窗",1,ui.sources.size());
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("名额用完：重新弹窗",2,ui.sources.size());
    }

    @Test public void keyOrderOfTheArgumentsDoesNotMatterWhileValuesDo() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery"),ui);
        assertTrue(gate.check(QUERY,args("{\"b\":1,\"a\":{\"y\":1,\"x\":2}}")));
        assertTrue(gate.check(QUERY,args("{\"a\":{\"x\":2,\"y\":1},\"b\":1}")));
        assertEquals("键序不同、语义相同（含嵌套对象）：命中",1,ui.sources.size());
        assertTrue(gate.check(QUERY,args("{\"a\":{\"x\":2,\"y\":1},\"b\":2}")));
        assertEquals("嵌套里的值不同：不命中",2,ui.sources.size());
    }

    @Test public void callsWithEmptyArgumentsNeverOpenAWindowNoMatterHowOftenTheyAreApproved() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery"),ui);
        for(int i=0;i<3;i++)assertTrue(gate.check(QUERY,new JsonObject()));
        assertEquals("空参数的调用每次都弹窗",3,ui.sources.size());
        assertTrue(store(gate).sessionApprovalWindowsDebug().isEmpty());
    }

    @Test public void turningTheSwitchOffStopsLiveWindowsAtOnce() throws Exception {
        Recording ui=new Recording();
        Config config=config(ON,"true",LIST,"IntranetQuery");
        ConfirmGate gate=new ConfirmGate(config,ui);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals(1,store(gate).sessionApprovalWindowsDebug().size());
        config.set(ON,"false");
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("开关一关，已经开出的窗口也不再放行",2,ui.sources.size());
        config.set(ON,"true");
        assertTrue("开关再打开，没过期、没用完的窗口恢复生效",gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals(2,ui.sources.size());
    }

    @Test public void evaluatePolicyNeverReturnsAWindowAllowAndNeverSpendsAUse() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery",USES,"2"),ui);
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        for(int i=0;i<3;i++){
            PermissionEngine.Verdict verdict=gate.evaluatePolicy(QUERY,args("{\"sql\":\"select 1\"}"));
            assertTrue(verdict.needsAsk());
            assertEquals(13,verdict.step);
            assertFalse(verdict.reason,verdict.reason.contains("会话短时窗口"));
        }
        assertEquals("只评估不扣次数",0,uses(store(gate)));
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("两次免弹窗的名额一次没少",1,ui.sources.size());
        assertEquals(2,uses(store(gate)));
        assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("之后照常弹窗",2,ui.sources.size());
    }

    @Test public void aManagedOnlyProjectNeverOpensAWindowEvenWhenListedAndApproved() throws Exception {
        Path policy=tmp.newFolder().toPath().resolve("settings.json");
        Files.write(policy,"{\"permissions\":{\"allow\":[\"Read\"],\"managedOnly\":true}}".getBytes(StandardCharsets.UTF_8));
        RuleStore managed=new RuleStore().addSource(policy,PermissionRule.Source.POLICY);
        assertTrue(managed.managedOnly());
        Recording ui=new Recording();
        ConfirmGate project=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery"),ui);
        // 门只在装配时从 ProgramData 读企业策略，测试没法让它读到：把准备好的仅托管规则库装进这扇门，之后的裁决都走真实入口
        Field rules=ConfirmGate.class.getDeclaredField("ruleStore");rules.setAccessible(true);rules.set(project,managed);
        ConfirmGate session=project.forSession("A");
        for(int i=0;i<3;i++){
            assertTrue(project.check(QUERY,args("{\"sql\":\"select 1\"}")));
            assertTrue(session.check(QUERY,args("{\"sql\":\"select 1\"}")));
        }
        assertEquals("仅托管的项目里，开关打开、名单点名、用户每次都批准，项目门和会话视图都照常问",6,ui.sources.size());
        for(String source:ui.sources)assertEquals(DEFAULT_ASK,source);
        assertTrue("项目门上没有开出窗口",managed.sessionApprovalWindowsDebug().isEmpty());
        Field view=ConfirmGate.class.getDeclaredField("sessionRules");view.setAccessible(true);
        RuleStore sessionRules=(RuleStore)view.get(session);
        assertTrue("会话视图沿用上级的 managedOnly 声明",sessionRules.managedOnly());
        assertTrue("会话视图上也没有开出窗口",sessionRules.sessionApprovalWindowsDebug().isEmpty());
    }

    @Test public void anAskForcedByARuleOpensNoWindow() throws Exception {
        Recording ui=new Recording();
        ConfirmGate gate=new ConfirmGate(config(ON,"true",LIST,"IntranetQuery"),ui);
        gate.applySessionPermissionUpdates(JsonParser.parseString("[{\"behavior\":\"ask\",\"tool\":\"IntranetQuery\"}]").getAsJsonArray());
        for(int i=0;i<3;i++)assertTrue(gate.check(QUERY,args("{\"sql\":\"select 1\"}")));
        assertEquals("规则要求询问的，批准几次都照常问",3,ui.sources.size());
        for(String source:ui.sources)assertTrue(source,source.startsWith("PermissionEngine 第 5 步"));
        assertTrue(store(gate).sessionApprovalWindowsDebug().isEmpty());
    }
}
