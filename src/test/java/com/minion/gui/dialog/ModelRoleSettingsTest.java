package com.minion.gui.dialog;

import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class ModelRoleSettingsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void inheritUsesEmptyConfigurationAndNamedRolesRoundTrip() throws Exception {
        assertEquals("", ModelRoleSettings.storedValue(ModelRoleSettings.INHERIT));
        assertEquals("", ModelRoleSettings.storedValue(null));
        assertEquals("model-a", ModelRoleSettings.storedValue(" model-a "));
        assertEquals(ModelRoleSettings.INHERIT, ModelRoleSettings.selectionFor(null));
        assertEquals(ModelRoleSettings.INHERIT, ModelRoleSettings.selectionFor(" "));
        assertEquals("model-a", ModelRoleSettings.selectionFor(" model-a "));
        Config config = Config.load(tmp.newFolder("roles").toPath());
        for (String key : new String[]{"model.tier.fast", "model.tier.strong", "model.tier.vision",
                "model.role.title", "model.role.compaction", "model.role.review"}) {
            assertEquals("legacy configurations must inherit", "", config.get(key, ""));
            config.set(key, "model-a");
            assertEquals("model-a", Config.load(tmp.getRoot().toPath().resolve("roles")).get(key, ""));
            config.set(key, "");
        }
    }
}
