package com.minion.core.agent;

import com.google.gson.Gson;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.nio.file.*;
import static org.junit.Assert.*;

public class ProgressReceiptLedgerTest {
    @Test public void oldJournalBudgetRoundTripsWithoutInjectingNewDefaults() {
        Gson gson=new Gson();String old="{\"evidenceVersion\":0,\"continuedVersion\":0,\"idleWindows\":0,\"seen\":[]}";
        ContinuationBudget budget=gson.fromJson(old,ContinuationBudget.class);
        assertEquals(com.google.gson.JsonParser.parseString(old),gson.toJsonTree(budget));
        assertEquals(0,budget.observedTokens());
    }
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    @Test public void moreThan512ReceiptsRemainExactAcrossReload() throws Exception {
        // 刚过 512 即可：原来写 650 条，每条都整文件重写一次，这一个用例要跑 37 秒
        int n=520;
        Path root=temp.newFolder().toPath();ContinuationBudget b=new ContinuationBudget();
        b.bindLedger(new ProgressReceiptLedger(root,"session","task"));
        for(int i=0;i<n;i++)b.observe("Read","path="+i,true,"content="+i,null);
        assertEquals(n,b.evidenceVersion);assertTrue(b.seen.size()<=512);
        b.observe("Read","path=0",true,"content=0",null);assertEquals(n,b.evidenceVersion);
        b=new Gson().fromJson(new Gson().toJson(b),ContinuationBudget.class);
        b.bindLedger(new ProgressReceiptLedger(root,"session","task"));
        b.observe("Read","path=1",true,"content=1",null);assertEquals(n,b.evidenceVersion);
        b.observe("Read","path="+(n+1),true,"content="+(n+1),null);assertEquals(n+1,b.evidenceVersion);
    }
    @Test public void hostBudgetExtendsProductiveWindowsButNotIdleOrTokenLimit() {
        ContinuationBudget b=new ContinuationBudget();b.configure(96,1000);
        for(int i=0;i<96;i++){b.observe("Write","path="+i,true,"ok",null);assertTrue("window="+i,b.permits(i));b.continued();}
        assertFalse("configured hard cap still applies",b.permits(96));
        b.usage(1000);assertFalse(b.permits(95));assertTrue(b.describe(95).contains("1000/1000"));
    }
    @Test public void idleWindowCounterControlsTheIdleBudget() {
        ContinuationBudget b=new ContinuationBudget();
        for(int i=0;i<ContinuationBudget.MAX_IDLE_WINDOWS;i++){
            assertTrue("idle="+b.idleWindows,b.permits(i));
            b.continued();
        }
        assertFalse("达到空闲窗口上限才停止",b.permits(ContinuationBudget.MAX_IDLE_WINDOWS));
    }
    @Test public void independentTasksDoNotShareDedup() throws Exception {
        Path root=temp.newFolder().toPath();String hash=StopGate.digest("same");
        assertTrue(new ProgressReceiptLedger(root,"s","one").add(hash));
        assertTrue(new ProgressReceiptLedger(root,"s","two").add(hash));
        assertFalse(new ProgressReceiptLedger(root,"s","one").add(hash));
    }
    @Test public void corruptShardNeverGrantsFreshProgress() throws Exception {
        Path root=temp.newFolder().toPath();String hash=StopGate.digest("corruption");
        ProgressReceiptLedger ledger=new ProgressReceiptLedger(root,"s","t");assertTrue(ledger.add(hash));
        Path shard=root.resolve(".minion/progress/s/t/"+hash.substring(0,2)+".txt");
        Files.write(shard,"broken".getBytes("US-ASCII"));
        try{ledger.add(hash);fail("must reject corrupt records");}catch(java.io.IOException expected){}
    }
    @Test public void unboundLegacyBudgetNoLongerFreezesAt512() {
        ContinuationBudget b=new ContinuationBudget();for(int i=0;i<600;i++)b.observe("Read","f="+i,true,"ok",null);
        assertEquals(600,b.evidenceVersion);
    }
    @Test public void processPollingNeverRefreshesUsefulProgress() {
        ContinuationBudget b=new ContinuationBudget();
        for(String action:new String[]{"status","wait","output","list"})b.observe("Process","{\"action\":\""+action+"\"}",true,"changed output "+action,null);
        assertEquals(0,b.evidenceVersion);
    }
    @Test public void jdbcPollingNeverRefreshesUsefulProgressButQueryStillCan() {
        ContinuationBudget b=new ContinuationBudget();
        for(String tool:new String[]{"DbMysql","DbPostgres","DbOracle"}) {
            for(String action:new String[]{"status","wait"})
                b.observe(tool,"{\"action\":\""+action+"\"}",true,"changing job status "+System.nanoTime(),null);
        }
        assertEquals(0,b.evidenceVersion);
        b.observe("DbMysql","{\"action\":\"query\",\"sql\":\"SELECT 1\"}",true,"actual query data",null);
        assertEquals(1,b.evidenceVersion);
    }
}
