package com.minion.core.agent;
import com.google.gson.*;
import com.minion.core.tools.*;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class ToolSchemaRouterTest {
    private JsonObject schema(String name,String description){JsonObject fn=new JsonObject();fn.addProperty("name",name);fn.addProperty("description",description);fn.add("parameters",new JsonObject());JsonObject schema=new JsonObject();schema.addProperty("type","function");schema.add("function",fn);return schema;}
    private List<JsonObject> all(){return Arrays.asList(schema("Read","读取文件"),schema("DiscoverTools","工具发现"),schema("Excel","表格分析"),schema("BrowserAction","浏览器网页操作"),schema("DbOracle","数据库查询"),schema("CustomTool","未知扩展保持兼容"));}
    private boolean has(List<JsonObject> schemas,String name){return schemas.stream().anyMatch(s->name.equals(s.getAsJsonObject("function").get("name").getAsString()));}
    @Test public void unusedHeavyGroupsAreDeferredButExtensionsRemainCompatible(){ToolSchemaRouter r=new ToolSchemaRouter();List<JsonObject> tools=r.select(all(),"修改Java代码");assertTrue(has(tools,"Read"));assertTrue(has(tools,"DiscoverTools"));assertTrue(has(tools,"CustomTool"));assertFalse(has(tools,"Excel"));assertFalse(has(tools,"BrowserAction"));assertTrue(r.stats().get("estimatedSchemaTokensAfter").getAsInt()<r.stats().get("estimatedSchemaTokensBefore").getAsInt());}
    @Test public void taskKeywordsAndExplicitDiscoveryLoadFullSchemasOnNextRequest(){ToolSchemaRouter r=new ToolSchemaRouter();assertTrue(has(r.select(all(),"分析Excel表格"),"Excel"));JsonObject found=r.discover(all(),"网页","",0,10);assertEquals(1,found.getAsJsonArray("matches").size());assertTrue(has(r.select(all(),"继续"),"BrowserAction"));r.discover(all(),"","DbOracle",0,10);assertTrue(has(r.select(all(),"继续"),"DbOracle"));}
    @Test public void pluginDisablingAndSchemaChangingInvalidateCache(){ToolSchemaRouter r=new ToolSchemaRouter();r.discover(all(),"","DbOracle",0,10);List<JsonObject> disabled=Arrays.asList(schema("Read","read"),schema("DiscoverTools","find"));assertFalse(has(r.select(disabled,"数据库"),"DbOracle"));try{r.discover(disabled,"","DbOracle",0,10);fail();}catch(IllegalArgumentException expected){}List<JsonObject> changed=Arrays.asList(schema("Read","new description"));assertTrue(r.select(changed,"").get(0).toString().contains("new description"));}
    @Test public void selectedCopiesCannotMutateCachedSchemasAndNewTaskResetsChoices(){ToolSchemaRouter r=new ToolSchemaRouter();r.remember("Excel");List<JsonObject> first=r.select(all(),"");assertTrue(has(first,"Excel"));first.get(0).getAsJsonObject("function").addProperty("name","tampered");assertTrue(has(r.select(all(),""),"Read"));assertTrue(r.stats().get("cacheHits").getAsInt()>0);r.reset();assertFalse(has(r.select(all(),""),"Excel"));}
    @Test public void discoveryIsNeitherBusinessProgressNorMutationEvidence(){ContinuationBudget budget=new ContinuationBudget();budget.observe("DiscoverTools","query",true,"different every call",null);assertEquals(0,budget.evidenceVersion);assertFalse(StopGate.mutationEvidence("DiscoverTools",new JsonObject()));assertFalse(new AgentToolPolicy(false,"").visible("DiscoverTools"));}

    private static List<String> BROWSER_TOOLS=Arrays.asList("Browser","BrowserAction","BrowserEval","BrowserDebug","BrowserScreenshot","BrowserBatch");
    private static List<String> COMPUTER_USE_TOOLS=Arrays.asList("Screen","Mouse","Keyboard","Clipboard","Window","ComputerControl","ComputerBatch","LaunchApp");

    private List<JsonObject> with(List<String> names){
        List<JsonObject> out=new ArrayList<JsonObject>();
        out.add(schema("Read","读取文件"));out.add(schema("DiscoverTools","工具发现"));
        for(String n:names)out.add(schema(n,n+" 工具"));
        return out;
    }
    private List<String> names(List<JsonObject> schemas){
        List<String> out=new ArrayList<String>();
        for(JsonObject s:schemas)out.add(s.getAsJsonObject("function").get("name").getAsString());
        return out;
    }

    @Test public void browserBatchIsDeferredAsHeavyAndLoadedByBrowserKeywords(){
        List<JsonObject> tools=with(BROWSER_TOOLS);
        ToolSchemaRouter r=new ToolSchemaRouter();
        List<String> none=names(r.select(tools,"修改Java代码"));
        for(String n:BROWSER_TOOLS)assertFalse("非浏览器任务不应泄漏 "+n+" schema",none.contains(n));
        for(String hint:Arrays.asList("打开浏览器看看","访问这个URL","OA 系统审批","帮我看看网页","切到第二个页签")){
            ToolSchemaRouter router=new ToolSchemaRouter();
            List<String> selected=names(router.select(tools,hint));
            for(String n:BROWSER_TOOLS)assertTrue("任务「"+hint+"」应加载 "+n,selected.contains(n));
        }
    }

    @Test public void computerUseGroupIsDeferredAndLoadedByDesktopKeywords(){
        List<JsonObject> tools=with(COMPUTER_USE_TOOLS);
        ToolSchemaRouter r=new ToolSchemaRouter();
        for(String hint:Arrays.asList("修改Java代码","分析Excel表格")){
            List<String> none=names(r.select(tools,hint));
            for(String n:COMPUTER_USE_TOOLS)assertFalse("任务「"+hint+"」不应泄漏 "+n+" schema",none.contains(n));
        }
        for(String hint:Arrays.asList("看一下桌面","帮我截图","切换窗口","移动鼠标","按键盘","政务微信里回复","用 UIA 看看控件")){
            ToolSchemaRouter router=new ToolSchemaRouter();
            List<String> selected=names(router.select(tools,hint));
            for(String n:COMPUTER_USE_TOOLS)assertTrue("任务「"+hint+"」应加载 "+n,selected.contains(n));
        }
    }

    @Test public void wordBoundaryPreventsFalsePositiveMatches(){
        List<JsonObject> tools=with(Arrays.asList("BrowserAction","BrowserBatch"));
        for(String hint:Arrays.asList("download file","float load","webhook callback","web_hook 脚本","my_oa_flag 配置","请整理这份报告")){
            ToolSchemaRouter r=new ToolSchemaRouter();
            List<String> selected=names(r.select(tools,hint));
            assertFalse("任务「"+hint+"」不应误触发浏览器路由",selected.contains("BrowserAction")||selected.contains("BrowserBatch"));
        }
    }

    @Test public void defensiveInputHandlingAndBlankRememberIgnored() throws Exception {
        ToolSchemaRouter r=new ToolSchemaRouter();
        assertTrue("enabled=null 不应崩溃",r.select(null,"").isEmpty());
        JsonObject good=schema("Read","读取文件");
        JsonObject missingFunction=new JsonObject();missingFunction.addProperty("type","function");
        JsonObject missingName=new JsonObject();JsonObject fn=new JsonObject();fn.addProperty("description","没有名字");missingName.add("function",fn);
        List<JsonObject> malformed=Arrays.asList(good,missingFunction,missingName,null);
        List<String> selected=names(r.select(malformed,""));
        assertEquals("畸形 schema 跳过不崩",Collections.singletonList("Read"),selected);
        r.remember("");
        r.remember("   ");
        java.lang.reflect.Field requestedField=ToolSchemaRouter.class.getDeclaredField("requested");
        requestedField.setAccessible(true);
        java.util.Set<?> requested=(java.util.Set<?>)requestedField.get(r);
        assertFalse("空串 / 空白不能进 requested 集合",requested.contains(""));
        for(int i=0;i<600;i++)r.remember(" ");
        for(int i=0;i<600;i++)r.remember("");
        r.remember("  ");
        r.remember("Excel");
        List<JsonObject> tools=with(Arrays.asList("Excel"));
        assertTrue("空串不能占满 requested 上限",has(r.select(tools,""),"Excel"));
        String emoji="\uD83D\uDE00";
        StringBuilder longText=new StringBuilder();
        for(int i=0;i<219;i++)longText.append('a');
        longText.append(emoji).append("tail");
        List<JsonObject> described=Arrays.asList(schema("Read",longText.toString()));
        ToolSchemaRouter finder=new ToolSchemaRouter();
        JsonObject found=finder.discover(described,"","Read",0,10);
        String cut=found.getAsJsonArray("matches").get(0).getAsJsonObject().get("description").getAsString();
        assertEquals(219,cut.length());
        assertFalse("截断不能留下孤立高代理",!cut.isEmpty()&&Character.isHighSurrogate(cut.charAt(cut.length()-1)));
    }

    @Test public void cacheHitReusesBeforeTokensWithoutDrift(){
        ToolSchemaRouter r=new ToolSchemaRouter();
        List<JsonObject> tools=with(Arrays.asList("BrowserAction"));
        List<JsonObject> first=r.select(tools,"打开浏览器");
        int firstBefore=r.stats().get("estimatedSchemaTokensBefore").getAsInt();
        int firstAfter=r.stats().get("estimatedSchemaTokensAfter").getAsInt();
        List<JsonObject> second=r.select(tools,"打开浏览器");
        assertTrue(r.stats().get("cacheHits").getAsInt()>=1);
        assertEquals("缓存命中前后 schema token 估算不漂移",firstBefore,r.stats().get("estimatedSchemaTokensBefore").getAsInt());
        assertEquals("after 估算按本次结果重算",firstAfter,r.stats().get("estimatedSchemaTokensAfter").getAsInt());
        assertEquals(first.size(),second.size());
        assertEquals(com.minion.core.context.TokenCounter.estimate(tools.toString()),firstBefore);
    }
}
