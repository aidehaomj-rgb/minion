package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.RoleRoutedLlmClient;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class SessionModelRoleRoutingTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class SpyManager extends SessionManager {
        final List<ModelConfig> configs = new ArrayList<ModelConfig>();
        SpyManager(Config config, Path jar, ModelManager models) {
            super(request -> ConfirmUi.Decision.APPROVE, config, jar,
                    WorkspaceManager.load(jar), models, Collections.<Skill>emptyList(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) {
            configs.add(mc.copy());
            return new FakeLlmClient();
        }
    }

    private static String alternateModel(ModelManager models, String current) {
        for (ModelConfig model : models.list())
            if (!model.displayName.equals(current)) return model.displayName;
        throw new AssertionError("test needs two built-in model configurations");
    }

    @Test public void defaultsCreateOnlyPrimaryAndConfiguredRolesAreLazyAcrossHotSwitch() throws Exception {
        Path jar = tmp.newFolder("role-session").toPath();
        Config config = Config.load(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager manager = new SpyManager(config, jar, models);
        try {
            SessionHandle plain = manager.createSession("plain");
            assertFalse(plain.llm instanceof RoleRoutedLlmClient);
            assertEquals(1, manager.configs.size());

            String primaryName = plain.session.modelDisplayName;
            String alternate = alternateModel(models, primaryName);
            ModelConfig compaction = models.get(alternate).copy();
            compaction.displayName = "Dedicated compaction";
            compaction.modelName = "dedicated-compaction";
            assertTrue(models.add(compaction));
            config.set("model.role.title", alternate);
            config.set("model.role.compaction", compaction.displayName);
            config.set("model.role.review", "deleted-model");
            SessionHandle routed = manager.createSession("routed");
            assertTrue(routed.llm instanceof RoleRoutedLlmClient);
            assertEquals("opening a configured session still creates only its primary", 2, manager.configs.size());

            routed.llm.forRole(RoleRoutedLlmClient.TITLE).completeChat(
                    Collections.singletonList(Message.user("source")), "title");
            assertEquals(3, manager.configs.size());
            assertEquals(alternate, manager.configs.get(2).displayName);
            routed.llm.forRole(RoleRoutedLlmClient.TITLE).completeChat(
                    Collections.singletonList(Message.user("source")), "title");
            assertEquals("role client must be reused", 3, manager.configs.size());

            assertTrue(manager.selectModelForSession(routed, alternate));
            assertEquals("hot switch replaces the primary only", 4, manager.configs.size());
            assertEquals(alternate, manager.configs.get(3).displayName);
            routed.llm.forRole(RoleRoutedLlmClient.COMPACTION).completeChat(
                    Collections.singletonList(Message.user("history")), "compact");
            assertEquals("new router lazily creates the configured role", 5, manager.configs.size());
            assertEquals(compaction.displayName, manager.configs.get(4).displayName);

            routed.llm.forRole(RoleRoutedLlmClient.REVIEW).completeChat(
                    Collections.singletonList(Message.user("snapshot")), "review");
            assertEquals("missing role configuration safely falls back without construction", 5, manager.configs.size());
        } finally { manager.shutdown(); }
    }
}
