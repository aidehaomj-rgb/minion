package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** /model 与通用提供方（2.4.44 M4）：openai-compatible 的模型在 /model 里列得出、切得动，
 *  提供方原值一路传到客户端工厂；/model 的文本里不出现 API Key（真接线，无界面）。 */
public class SessionManagerModelProviderCompatTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String GENERIC = "openai-compatible";
    private static final String KEY = "sk-ark-0123456789abcdefghijklmnopqrstuvwxyz";

    private static final ConfirmUi REJECT = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    /** 记下交给客户端工厂的配置：提供方必须是用户保存的原值 */
    private static final class Manager extends SessionManager {
        final List<ModelConfig> factorySeen = new ArrayList<ModelConfig>();
        Manager(Config config, Path jar, ModelManager models) {
            super(REJECT, config, jar, TempWorkspaces.load(jar), models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { factorySeen.add(mc.copy()); return new FakeLlmClient(); }
    }

    @Test public void theModelCommandListsAndSwitchesAGenericProviderModelWithoutPrintingTheKey() throws Exception {
        Path jar = tmp.newFolder("generic-provider").toPath();
        ModelManager models = ModelManager.load(jar);
        ModelConfig ark = models.defaultModel().copy();
        ark.displayName = "方舟"; ark.provider = GENERIC; ark.modelName = "ep-20260101000000-abcde";
        ark.url = "https://ark.cn-beijing.volces.com/api/v3"; ark.apiKey = KEY;
        assertTrue(models.add(ark));

        Manager m = new Manager(Config.load(jar), jar, models);
        try {
            SessionHandle h = m.createSession("通用提供方");
            m.activateSession(h);
            String listing = m.dispatcher().dispatch(h, "/model");
            assertTrue(listing, listing.contains("当前模型：") && listing.contains("方舟") && listing.contains("/model <模型名>"));
            assertFalse("/model 列表里不能带出 API Key: " + listing, listing.contains(KEY));

            String byDisplayName = m.dispatcher().dispatch(h, "/model 方舟");
            assertTrue(byDisplayName, byDisplayName.contains("已切换为：方舟"));
            assertFalse(byDisplayName, byDisplayName.contains(KEY));
            assertEquals("方舟", h.session.modelDisplayName);
            assertEquals(GENERIC, m.modelForSession(h).provider);
            assertEquals("ep-20260101000000-abcde", m.modelForSession(h).modelName);

            String again = m.dispatcher().dispatch(h, "/模型 方舟");
            assertTrue(again, again.contains("方舟"));
            assertFalse(again, again.contains(KEY));

            String missing = m.dispatcher().dispatch(h, "/model 不存在的模型");
            assertTrue(missing, missing.startsWith("没有叫「不存在的模型」的模型。可用：") && missing.contains("方舟"));
            assertFalse(missing, missing.contains(KEY));
        } finally { m.shutdown(); }

        boolean reachedFactory = false;
        for (ModelConfig seen : m.factorySeen)
            if ("方舟".equals(seen.displayName)) {
                reachedFactory = true;
                assertEquals("客户端工厂拿到的提供方原值", GENERIC, seen.provider);
                assertEquals("ep-20260101000000-abcde", seen.modelName);
            }
        assertTrue("切换后的会话没有经客户端工厂重建模型", reachedFactory);
    }
}
