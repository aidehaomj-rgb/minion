package com.minion.core.agent;

import com.minion.core.tools.system.SleepInhibitor;
import org.junit.Test;
import static org.junit.Assert.*;

public class AgentLoopSleepLeaseTest {
    @Test public void shortTurnsAreLazyAndThresholdsAcquireOnlyOnce() {
        AgentLoop loop=new AgentLoop(null,new com.minion.core.tools.ToolRegistry(),new SystemPromptBuilder(null),null,
                new RecordingUi(),null,new com.minion.core.tools.Workspace("."),Session.create(".","fake"));
        final int[] acquired={0},closed={0};
        SleepInhibitor.Lease lease=new SleepInhibitor.Lease(){public void close(){closed[0]++;}};
        loop.sleepLeaseSupplier(()->{acquired[0]++;return lease;});
        try {
            long now=System.currentTimeMillis();Object held=null;
            for(int rounds=0;rounds<3;rounds++) {
                held=loop.sleepLease((SleepInhibitor.Lease)held,false,rounds,now);
                assertEquals(0,acquired[0]);
            }
            held=loop.sleepLease((SleepInhibitor.Lease)held,false,3,now);
            assertEquals(1,acquired[0]);
            loop.sleepLease((SleepInhibitor.Lease)held,false,4,now);assertEquals(1,acquired[0]);
            loop.sleepLease(null,true,3,now);assertEquals(1,acquired[0]);
        } finally { loop.shutdown(); }
        lease.close();assertEquals(1,closed[0]);
    }
    @Test public void wallClockThresholdAlsoAcquires() {
        AgentLoop loop=new AgentLoop(null,new com.minion.core.tools.ToolRegistry(),new SystemPromptBuilder(null),null,
                new RecordingUi(),null,new com.minion.core.tools.Workspace("."),Session.create(".","fake"));
        final int[] acquired={0};loop.sleepLeaseSupplier(()->{acquired[0]++;return new SleepInhibitor.Lease(){public void close(){}};});
        try {assertNotNull(loop.sleepLease(null,false,0,System.currentTimeMillis()-AgentLoop.SLEEP_INHIBIT_AFTER_MS));assertEquals(1,acquired[0]);}
        finally {loop.shutdown();}
    }
}
