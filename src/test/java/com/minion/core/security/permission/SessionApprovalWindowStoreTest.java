package com.minion.core.security.permission;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * P0-3 功能 B：RuleStore 的会话短时审批窗口表。只经公开的窗口方法、windowKey 和包内的时钟 / 诊断口走，
 * 不测私有实现。窗口只在内存里：这里也从头到尾不碰任何 settings.json。
 */
public class SessionApprovalWindowStoreTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static JsonObject json(String text){return JsonParser.parseString(text).getAsJsonObject();}

    @Test public void windowKeyIsTheCanonicalJsonOfTheWholeArguments() {
        assertEquals("{\"a\":2,\"b\":1}",RuleStore.windowKey(json("{\"b\":1,\"a\":2}")));
        assertEquals("{\"a\":2,\"b\":1}",RuleStore.windowKey(json("{\"a\":2,\"b\":1}")));
        assertEquals("嵌套对象的键也排","{\"a\":{\"x\":2,\"y\":1},\"b\":1}",RuleStore.windowKey(json("{\"b\":1,\"a\":{\"y\":1,\"x\":2}}")));
        assertEquals("更深一层照样排","{\"a\":2,\"b\":{\"a\":1,\"z\":{\"c\":2,\"d\":1}}}",
                RuleStore.windowKey(json("{\"b\":{\"z\":{\"d\":1,\"c\":2},\"a\":1},\"a\":2}")));
        assertEquals("数组顺序保留、数组里的对象也排、字符串里的空白原样、null 原样",
                "{\"b\":true,\"list\":[{\"a\":2,\"b\":1},{\"c\":3}],\"n\":null,\"s\":\"x y\"}",
                RuleStore.windowKey(json("{\"s\":\"x y\",\"list\":[{\"b\":1,\"a\":2},{\"c\":3}],\"n\":null,\"b\":true}")));
        JsonObject args=json("{\"b\":1,\"a\":{\"y\":1,\"x\":2}}");
        RuleStore.windowKey(args);
        assertEquals("规范化不动调用方那份参数（它后面还要原样交给工具）","{\"b\":1,\"a\":{\"y\":1,\"x\":2}}",args.toString());
    }

    @Test public void windowKeyIsNullForNullAndEmptyArguments() {
        assertNull(RuleStore.windowKey(null));
        assertNull(RuleStore.windowKey(new JsonObject()));
        assertNull(RuleStore.windowKey(json("{}")));
    }

    @Test public void windowKeysDifferWheneverAnyValueDiffers() {
        assertNotEquals("字符串里少一个空格就是另一次调用",RuleStore.windowKey(json("{\"q\":\"a  b\"}")),RuleStore.windowKey(json("{\"q\":\"a b\"}")));
        assertNotEquals(RuleStore.windowKey(json("{\"action\":\"click\",\"selector\":\"#save\"}")),
                RuleStore.windowKey(json("{\"action\":\"click\",\"selector\":\"#delete\"}")));
        assertNotEquals("大小写不同",RuleStore.windowKey(json("{\"q\":\"A\"}")),RuleStore.windowKey(json("{\"q\":\"a\"}")));
        assertNotEquals("嵌套里的值不同",RuleStore.windowKey(json("{\"a\":{\"x\":1}}")),RuleStore.windowKey(json("{\"a\":{\"x\":2}}")));
        assertNotEquals("类型不同",RuleStore.windowKey(json("{\"n\":\"1\"}")),RuleStore.windowKey(json("{\"n\":1}")));
        assertNotEquals("多一个键",RuleStore.windowKey(json("{\"a\":1}")),RuleStore.windowKey(json("{\"a\":1,\"windowKey\":\"x\"}")));
    }

    @Test public void aWindowMatchesOnlyItsToolAndItsExactKey() {
        RuleStore view=new RuleStore().sessionView();
        String key=RuleStore.windowKey(json("{\"action\":\"click\",\"selector\":\"#save\"}"));
        view.addSessionApprovalWindow("BrowserAction",key,60000L,5);
        assertTrue("登记时工具名转小写，查询按小写名",view.windowAllows("browseraction",key));
        assertFalse("工具不同",view.windowAllows("browserbatch",key));
        assertFalse("参数不同",view.windowAllows("browseraction",RuleStore.windowKey(json("{\"selector\":\"#delete\",\"action\":\"click\"}"))));
        assertFalse("多一个参数",view.windowAllows("browseraction",
                RuleStore.windowKey(json("{\"action\":\"click\",\"selector\":\"#save\",\"userConfirmed\":true}"))));
        assertFalse("空键不命中",view.windowAllows("browseraction",null));
        assertFalse(view.windowAllows("browseraction",""));
        assertFalse("没有工具名",view.windowAllows(null,key));
    }

    @Test public void queryingNeverConsumesWhileConsumingStopsAtTheLimit() {
        RuleStore view=new RuleStore().sessionView();
        String key=RuleStore.windowKey(json("{\"q\":\"select 1\"}"));
        view.addSessionApprovalWindow("IntranetQuery",key,60000L,2);
        for(int i=0;i<5;i++)assertTrue(view.windowAllows("intranetquery",key));
        assertEquals(uses(view),0);
        assertTrue(view.consumeWindow("intranetquery",key));assertEquals(uses(view),1);
        assertTrue("查询仍然只看不扣",view.windowAllows("intranetquery",key));assertEquals(uses(view),1);
        assertTrue(view.consumeWindow("intranetquery",key));assertEquals(uses(view),2);
        assertFalse("名额用完",view.consumeWindow("intranetquery",key));
        assertFalse(view.windowAllows("intranetquery",key));
    }

    @Test public void emptyKeysAreNeitherStoredNorMatched() {
        RuleStore view=new RuleStore().sessionView();
        view.addSessionApprovalWindow("IntranetQuery",null,60000L,5);
        view.addSessionApprovalWindow("IntranetQuery","",60000L,5);
        assertTrue(view.sessionApprovalWindowsDebug().isEmpty());
        assertFalse(view.windowAllows("intranetquery",null));
        assertFalse(view.consumeWindow("intranetquery",null));
    }

    @Test public void windowsExpireByTheInjectedClock() {
        AtomicLong now=new AtomicLong(1000000L);
        RuleStore view=new RuleStore().sessionView();
        view.approvalWindowClock(now::get);
        String key=RuleStore.windowKey(json("{\"q\":1}"));
        view.addSessionApprovalWindow("IntranetQuery",key,1000L,5);
        now.set(1000999L);
        assertTrue("到期前一毫秒仍然命中",view.windowAllows("intranetquery",key));
        now.set(1001000L);
        assertFalse("到期那一刻起不再命中",view.windowAllows("intranetquery",key));
        assertEquals("纯查询不清理条目",1,view.sessionApprovalWindowsDebug().size());
        assertFalse(view.consumeWindow("intranetquery",key));
        assertEquals("扣减入口先清理过期条目",0,view.sessionApprovalWindowsDebug().size());
        now.set(1002000L);
        view.addSessionApprovalWindow("IntranetQuery",key,1000L,5);
        now.set(1002999L);
        assertTrue(view.windowAllows("intranetquery",key));
    }

    @Test public void atMostThirtyTwoLiveWindowsAndTheOldestIsEvictedFirst() {
        RuleStore view=new RuleStore().sessionView();
        for(int i=0;i<33;i++)view.addSessionApprovalWindow("IntranetQuery","key-"+i,60000L,5);
        assertEquals(32,view.sessionApprovalWindowsDebug().size());
        assertFalse("最早插入的被淘汰",view.windowAllows("intranetquery","key-0"));
        assertFalse(view.consumeWindow("intranetquery","key-0"));
        assertTrue(view.windowAllows("intranetquery","key-1"));
        assertTrue(view.windowAllows("intranetquery","key-32"));
        view.addSessionApprovalWindow("BrowserAction","{\"action\":\"click\"}",60000L,5);
        assertEquals(32,view.sessionApprovalWindowsDebug().size());
        assertFalse(view.windowAllows("intranetquery","key-1"));
        assertTrue(view.windowAllows("browseraction","{\"action\":\"click\"}"));
    }

    @Test public void viewsKeepSeparateWindowsAndClearingOnlyEmptiesItsOwn() {
        RuleStore project=new RuleStore(),a=project.sessionView(),b=project.sessionView();
        String key=RuleStore.windowKey(json("{\"q\":1}"));
        a.addSessionApprovalWindow("IntranetQuery",key,60000L,5);
        assertTrue(a.windowAllows("intranetquery",key));
        assertFalse("项目规则库自己看不到会话视图的窗口",project.windowAllows("intranetquery",key));
        assertFalse("另一个会话视图看不到",b.windowAllows("intranetquery",key));
        assertFalse("别的视图也扣不到",b.consumeWindow("intranetquery",key));
        b.clearSessionApprovalWindows();
        assertTrue("清 B 不影响 A",a.windowAllows("intranetquery",key));
        a.clearSessionApprovalWindows();
        assertFalse(a.windowAllows("intranetquery",key));
        assertTrue(a.sessionApprovalWindowsDebug().isEmpty());
    }

    @Test public void aRestrictedStoreIsNeverAllowedByAWindow() throws Exception {
        Path policy=tmp.newFolder().toPath().resolve("settings.json");
        Files.write(policy,"{\"permissions\":{\"deny\":[\"Bash\"],\"managedOnly\":{\"x\":1}}}".getBytes(StandardCharsets.UTF_8));
        RuleStore restricted=new RuleStore().addSource(policy,PermissionRule.Source.POLICY);
        assertTrue(restricted.restricted());
        RuleStore view=restricted.sessionView();
        String key=RuleStore.windowKey(json("{\"q\":1}"));
        view.addSessionApprovalWindow("IntranetQuery",key,60000L,5);
        assertTrue(view.restricted());
        assertFalse("受限模式下有窗口也不放行",view.windowAllows("intranetquery",key));
    }

    @Test public void windowCallsNeverTouchSettingsFiles() throws Exception {
        Path dir=tmp.newFolder().toPath();
        RuleStore view=new RuleStore().sessionView();
        String key=RuleStore.windowKey(json("{\"q\":\"select 1\"}"));
        view.addSessionApprovalWindow("IntranetQuery",key,60000L,5);
        assertTrue(view.windowAllows("intranetquery",key));
        assertTrue(view.consumeWindow("intranetquery",key));
        view.clearSessionApprovalWindows();
        assertFalse("不写 settings.json",Files.exists(dir.resolve(".minion/settings.json")));
        assertFalse("不写 settings.local.json",Files.exists(dir.resolve(".minion/settings.local.json")));
        assertEquals("窗口不是规则，不进规则快照",0,view.snapshot().size());
    }

    private static int uses(RuleStore view) {
        java.util.List<String> lines=view.sessionApprovalWindowsDebug();
        assertEquals(lines.toString(),1,lines.size());
        String tail=lines.get(0).substring(lines.get(0).lastIndexOf('|')+1);
        return Integer.parseInt(tail.substring(0,tail.indexOf('/')));
    }
}
