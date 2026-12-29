package com.minion.core.context;

import com.google.gson.JsonParser;
import com.minion.core.tools.browser.BrowserFlow;
import com.minion.core.tools.browser.BrowserFlowStore;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserSiteStore;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static org.junit.Assert.*;

/** 2.4.45 C1：流程召回只读、确定性、最多两条；提示里不出现步骤、输入值和地址里的查询参数。 */
public class ProcedureRecallAdapterTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private Path dir;
    private static final String SECRET_STEP="fill input[name=password] with hunter2 then open https://portal.example.com/list?token=abc123&account=zhang";

    private BrowserFlow flow(String id,String name,String site,String notes){
        BrowserFlow f=new BrowserFlow();f.id=id;f.name=name;f.site=site;f.notes=notes;
        f.steps.add(new JsonParser().parse("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"https://portal.example.com/list?token=abc123\",\"note\":\""+SECRET_STEP+"\"}").getAsJsonObject());
        BrowserFlow.Input in=new BrowserFlow.Input();in.name="account";in.description="登录账号";f.inputs.add(in);return f;
    }
    private BrowserFlowStore store(BrowserFlow...flows)throws Exception{
        dir=tmp.newFolder("flows").toPath();BrowserFlowStore store=new BrowserFlowStore(dir);
        for(BrowserFlow f:flows)store.save(f);return store;
    }
    private static MemoryRecallQuery query(String text){return MemoryRecallQuery.from(text);}
    private static List<String> ids(List<ProcedureRecallAdapter.ProcedureHint> hints){List<String> out=new ArrayList<String>();for(ProcedureRecallAdapter.ProcedureHint h:hints)out.add(h.flowId);return out;}

    @Test public void siteAliasOutranksNameAndNotesAndAtMostTwoHintsAreReturned()throws Exception{
        BrowserFlowStore store=store(
                flow("portal-orders","门户订单导出","portal","每月导出一次"),
                flow("portal-report","门户报表","portal",""),
                flow("mail-daily","每日邮件","mail",""),
                flow("crm-notes","客户整理","crm","按订单导出并汇总"));
        ProcedureRecallAdapter adapter=new ProcedureRecallAdapter(store);
        List<ProcedureRecallAdapter.ProcedureHint> hints=adapter.recall(query("帮我在 portal 上把订单导出来"),10);
        assertEquals(Arrays.asList("portal-orders","portal-report"),ids(hints));
        ProcedureRecallAdapter.ProcedureHint first=hints.get(0);
        assertEquals("门户订单导出",first.title);assertEquals("portal",first.siteId);assertEquals("2026",first.updatedAt.substring(0,4));
        assertEquals("站点别名+流程名称+流程备注",first.reason);   // 备注里的“导出”也命中，依据如实列出assertEquals(64,first.sourceHash.length());
        assertEquals(first.sourceHash.toLowerCase(Locale.ROOT),first.sourceHash);
        assertEquals(1,adapter.recall(query("帮我在 portal 上把订单导出来"),1).size());
        assertTrue(adapter.recall(query("帮我在 portal 上把订单导出来"),0).isEmpty());
        assertEquals("mail-daily",adapter.recall(query("每日邮件处理"),99).get(0).flowId);
    }

    @Test public void hintsNeverCarryStepsInputValuesOrUrlQueryParameters()throws Exception{
        BrowserFlowStore store=store(flow("portal-orders","门户订单导出","portal","账号 hunter2，地址 https://portal.example.com/list?token=abc123"));
        ProcedureRecallAdapter.ProcedureHint hint=new ProcedureRecallAdapter(store).recall(query("门户订单导出"),2).get(0);
        String line=ProcedureRecallAdapter.promptLine(hint);
        assertEquals("[流程提示 portal-orders / 门户订单导出 / 站点 portal / 更新 "+hint.updatedAt+" / 依据 流程名称] 可能已有流程 portal-orders；先 flow_get 核对，再决定是否 flow_run。",line);
        for(String secret:Arrays.asList("hunter2","abc123","token","password","account","zhang","步骤","steps"))
            assertFalse(secret,toString(hint).contains(secret)||line.contains(secret));
    }

    @Test public void nameAndNotesMatchDeterministicallyAndASingleNotesWordIsNotEnough()throws Exception{
        BrowserFlowStore store=store(
                flow("invoice-pool","发票池下载","erp","每月五号前"),
                flow("stock-count","库存盘点","wms","盘点前先导出库存"));
        ProcedureRecallAdapter adapter=new ProcedureRecallAdapter(store);
        // 备注只擦到“导出”一个词：不提示
        assertEquals(Collections.<String>emptyList(),ids(adapter.recall(query("导出一份清单"),2)));
        assertEquals(Collections.singletonList("invoice-pool"),ids(adapter.recall(query("把发票池里的发票下载下来"),2)));
        // 备注里两个词都命中才算相关
        assertEquals(Collections.singletonList("stock-count"),ids(adapter.recall(query("盘点前先导出"),2)));
        assertTrue(adapter.recall(query("写一首关于春天的诗"),2).isEmpty());
        assertTrue(adapter.recall(null,2).isEmpty());assertTrue(adapter.recall(MemoryRecallQuery.from("   "),2).isEmpty());
        assertTrue(new ProcedureRecallAdapter(null).recall(query("门户订单导出"),2).isEmpty());
    }

    @Test public void overlappingSegmentsAreDeduplicatedAndOrderIsStable()throws Exception{
        BrowserFlowStore store=store(flow("b-flow","订单导出","portal",""),flow("a-flow","订单导出","portal",""));
        ProcedureRecallAdapter adapter=new ProcedureRecallAdapter(store);
        MemoryRecallQuery query=MemoryRecallQuery.from("把订单导出来，订单导出的范围是本月","订单导出","订单导出要快一点");
        assertTrue(query.segments().size()>=2);
        for(int i=0;i<5;i++)assertEquals(Arrays.asList("a-flow","b-flow"),ids(adapter.recall(query,2)));
    }

    @Test public void sourceHashFollowsTheFlowFileAndUnreadableFilesAreSkipped()throws Exception{
        dir=tmp.newFolder("hash").toPath();BrowserFlowStore store=new BrowserFlowStore(dir);
        Path missing=tmp.getRoot().toPath().resolve("never-created");assertFalse(Files.exists(missing));
        assertTrue(new ProcedureRecallAdapter(new BrowserFlowStore(missing)).recall(query("门户订单导出"),2).isEmpty());
        assertFalse("召回不建目录",Files.exists(missing));

        BrowserFlow f=flow("portal-orders","门户订单导出","portal","");store.save(f);
        ProcedureRecallAdapter adapter=new ProcedureRecallAdapter(store);
        ProcedureRecallAdapter.ProcedureHint before=adapter.recall(query("门户订单导出"),2).get(0);
        assertEquals(sha256(dir.resolve("portal-orders.json")),before.sourceHash);
        // 目录里另有读不出来的文件：跳过它，照常提示能读的那一份
        Files.write(dir.resolve("broken.json"),"{not json".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("stuck.json"),"{\"id\":\"stuck\"".getBytes(StandardCharsets.UTF_8));
        assertEquals(2,store.problems().size());assertEquals("portal-orders",adapter.recall(query("门户订单导出"),2).get(0).flowId);
        Thread.sleep(1100);
        store.save(f);
        ProcedureRecallAdapter.ProcedureHint after=adapter.recall(query("门户订单导出"),2).get(0);
        assertNotEquals(before.sourceHash,after.sourceHash);assertNotEquals(before.updatedAt,after.updatedAt);
        // 流程文件被换成读不出来的内容：不再提示
        Files.write(dir.resolve("portal-orders.json"),new byte[0]);
        assertTrue(adapter.recall(query("门户订单导出"),2).isEmpty());
    }

    @Test public void siteProfileNamesAndHostsCountAsAliases()throws Exception{
        BrowserSite site=new BrowserSite();site.id="portal";site.name="内网门户";site.origins=new ArrayList<String>(Arrays.asList("https://portal.example.com/","https://oa.internal.example.com/login?next=/x"));
        BrowserSiteStore sites=new BrowserSiteStore(tmp.newFolder("sites").toPath());sites.save(site);
        BrowserFlowStore store=store(flow("portal-orders","订单导出","portal",""));
        ProcedureRecallAdapter adapter=new ProcedureRecallAdapter(store,sites);
        assertEquals("站点别名+流程名称",adapter.recall(query("去内网门户导出订单"),2).get(0).reason);
        assertEquals(Collections.singletonList("portal-orders"),ids(adapter.recall(query("打开 portal.example.com 看一下"),2)));
        // 地址里的路径和查询参数不是别名
        assertTrue(adapter.recall(query("next 页面"),2).isEmpty());
        // 不传站点档案时只按流程登记的站点 id 匹配
        assertEquals("流程名称",new ProcedureRecallAdapter(store).recall(query("去内网门户导出订单"),2).get(0).reason);
    }

    private static String toString(ProcedureRecallAdapter.ProcedureHint hint){return hint.toString();}
    private static String sha256(Path file)throws Exception{
        byte[] d=java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));StringBuilder b=new StringBuilder();
        for(byte x:d)b.append(String.format("%02x",x&0xff));return b.toString();
    }
}
