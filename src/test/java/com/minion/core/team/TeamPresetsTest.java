package com.minion.core.team;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TeamPresetsTest {

    @Test public void presetsExposeLeadAndWorkerRoles() {
        assertEquals("lead", TeamPresets.roles("dev-review").get(0));
        assertTrue(TeamPresets.workerRoles("dev-review").contains("reviewer"));
        assertTrue(TeamPresets.roles("doc-audit").contains("fact-checker"));
        assertTrue(TeamPresets.workerRoles("doc-audit").contains("formatter"));
    }
}
