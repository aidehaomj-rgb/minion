import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.diagnostics.LocalMetrics;
import com.minion.core.llm.RoleRoutedLlmClient;
import com.minion.core.llm.StopReviewResponse;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;

/** Independent-JVM smoke driver; the caller supplies a loopback OpenAI-compatible server. */
public final class P2JvmSmoke {
    public static void main(String[] args) throws Exception {
        Path home = Paths.get(args[0]), work = Paths.get(args[1]);
        String endpoint = "http://127.0.0.1:" + args[2] + "/chat/completions";
        Files.createDirectories(home);
        Files.createDirectories(work);
        ModelManager models = ModelManager.load(home);
        addModel(models, endpoint, "Primary", "primary-wire");
        addModel(models, endpoint, "Title", "title-wire");
        addModel(models, endpoint, "Compaction", "compaction-wire");
        addModel(models, endpoint, "Review", "review-wire");
        if (!models.setDefault("Primary")) throw new AssertionError("default model not saved");
        Config config = Config.load(home);
        config.set("model.role.title", "Title");
        config.set("model.role.compaction", "Compaction");
        config.set("model.role.review", "Review");
        config.set("model.thinking", "false");
        WorkspaceManager workspaces = WorkspaceManager.load(home);
        if (!workspaces.update("default", work.toString(), null, null))
            throw new AssertionError("workspace not configured");
        SessionManager manager = new SessionManager(request -> ConfirmUi.Decision.APPROVE,
                config, home, workspaces, ModelManager.load(home), Collections.<Skill>emptyList(), null, null);
        try {
            SessionHandle handle = manager.createSession(null);
            manager.send(handle, "NORMAL-QA：请直接回答，不调用工具");
            long deadline = System.currentTimeMillis() + 30000;
            while ((handle.running || !"离线标题".equals(handle.title)) && System.currentTimeMillis() < deadline)
                Thread.sleep(25);
            if (handle.running) throw new AssertionError("primary turn did not finish");
            if (!handle.loop.lastTurnSucceeded()) throw new AssertionError("primary turn failed");
            if (!"离线标题".equals(handle.title)) throw new AssertionError("title role did not upgrade title: " + handle.title);

            String compacted = handle.llm.forRole(RoleRoutedLlmClient.COMPACTION).completeChat(
                    Collections.singletonList(com.minion.core.llm.Message.user("history")), "compact");
            if (compacted == null || !compacted.contains("【摘要】")) throw new AssertionError("compaction failed");
            StopReviewResponse review = handle.llm.forRole(RoleRoutedLlmClient.REVIEW)
                    .reviewStop("{\"candidate\":\"done\",\"facts\":{},\"receipts\":[]}", "review");
            if (review == null || !review.text.contains("completed")) throw new AssertionError("review failed");
            LocalMetrics.exportTo(work.resolve("metrics.json"));
            if (!Files.exists(work.resolve("metrics.json"))) throw new AssertionError("metrics export missing");
            System.out.println("P2_JVM_SMOKE_OK title=" + handle.title);
        } finally {
            manager.shutdown();
        }
    }

    private static void addModel(ModelManager models, String endpoint, String display, String wire) {
        ModelConfig model = ModelManager.createDeepseek();
        model.displayName = display;
        model.url = endpoint;
        model.apiKey = "offline-smoke";
        model.modelName = wire;
        model.provider = "deepseek";
        model.thinking = false;
        model.maxOutputTokens = 4096;
        model.maxContextTokens = 65536;
        model.compressThreshold = 0.8;
        model.keepRecentMessages = 50;
        if (!models.add(model)) throw new AssertionError("model not added: " + display);
    }
}
