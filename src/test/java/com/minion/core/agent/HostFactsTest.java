package com.minion.core.agent;

import com.google.gson.JsonObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class HostFactsTest {
    @Test public void hostFactsAreStructurallySeparateFromModelClaims() {
        JsonObject facts = new JsonObject(); facts.addProperty("origin", "http://real/");
        String result = HostFacts.append("子Agent自报 origin=http://fake/", facts);
        assertTrue(result.contains("子Agent自报"));
        assertTrue(result.contains("【宿主事实（非子Agent自报，仍需结合任务验收）】"));
        assertTrue(result.endsWith(facts.toString()));
        assertEquals("unchanged", HostFacts.append("unchanged", new JsonObject()));
        assertEquals("unchanged", HostFacts.append("unchanged", null));
    }
}
