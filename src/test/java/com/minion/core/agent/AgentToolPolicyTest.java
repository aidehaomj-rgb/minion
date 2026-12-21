package com.minion.core.agent;

import com.google.gson.JsonObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class AgentToolPolicyTest {
    @Test public void isolatedWorkersCanReadTheirOwnTodoList() {
        AgentToolPolicy policy=new AgentToolPolicy(false,"","C:/work/isolated");
        assertTrue(policy.visible("TodoRead"));assertTrue(policy.permits("TodoRead",new JsonObject()));
        assertTrue(policy.visible("TodoWrite"));
        assertFalse(policy.visible("AgentControl"));
    }
}
