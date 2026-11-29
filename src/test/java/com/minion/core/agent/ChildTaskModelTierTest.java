package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ChildTaskModelTierTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void acceptsKnownTierAndRejectsUnknownBeforeRegistration() throws Exception {
        ChildTaskCoordinator coordinator = new ChildTaskCoordinator(
                tmp.getRoot().toPath(), "task-model-tier", 1, 1,
                (assignment, cancellation) -> ChildTaskCoordinator.Outcome.failed("not executed"));
        try {
            JsonObject args = assignment("s1", "fast");
            ToolResult submitted = coordinator.submit(args);
            assertTrue(submitted.output, submitted.ok);
            assertEquals("fast", coordinator.record("s1").assignment.modelTier);

            JsonObject bad = assignment("s2", "turbo");
            assertTrue(!coordinator.submit(bad).ok);
            assertEquals(null, coordinator.record("s2"));
        } finally {
            coordinator.close();
        }
    }

    @Test public void childProjectionCarriesResolvedTier() {
        TaskState state = new TaskState();
        state.begin("主任务", false);
        TaskState.Child child = state.startChild("分工");
        state.configureChild(child.id, "explore", "Read", "fast-model", "trace.json");
        state.setChildModelTier(child.id, "fast");
        TaskState.Child row = state.childRows(1).get(0);
        assertEquals("fast", row.modelTier);
        assertEquals("fast-model", row.model);
    }

    private static JsonObject assignment(String id, String tier) {
        JsonObject args = new JsonObject();
        args.addProperty("stepId", id);
        args.addProperty("description", "只读调查");
        args.addProperty("acceptance", "返回证据");
        args.addProperty("mode", "explore");
        JsonArray scope = new JsonArray();
        scope.add(".");
        args.add("scope", scope);
        args.add("dependsOn", new JsonArray());
        args.addProperty("modelTier", tier);
        return args;
    }
}
