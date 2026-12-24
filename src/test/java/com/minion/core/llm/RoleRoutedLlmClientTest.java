package com.minion.core.llm;

import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class RoleRoutedLlmClientTest {
    private static final class TrackingClient extends FakeLlmClient {
        int cancelCount;
        int cancelStreamCount;
        Thread lastStreamOwner;
        int suppress = -1;
        @Override public void cancel() { cancelCount++; }
        @Override public void cancelStreamOf(Thread owner) { cancelStreamCount++; lastStreamOwner = owner; }
        @Override public void setSuppressImages(boolean value) { suppress = value ? 1 : 0; }
    }

    private static Map<String, RoleRoutedLlmClient.RoleFactory> routes(
            final String role, final TrackingClient client, final int[] creations) {
        Map<String, RoleRoutedLlmClient.RoleFactory> routes =
                new LinkedHashMap<String, RoleRoutedLlmClient.RoleFactory>();
        routes.put(role, new RoleRoutedLlmClient.RoleFactory() {
            @Override public LlmClient create() { creations[0]++; return client; }
        });
        return routes;
    }

    @Test public void unconfiguredRolesAndMainConversationKeepThePrimaryClient() throws Exception {
        TrackingClient primary = new TrackingClient();
        RoleRoutedLlmClient router = new RoleRoutedLlmClient(primary,
                Collections.<String, RoleRoutedLlmClient.RoleFactory>emptyMap());
        assertSame(router, router.forRole(RoleRoutedLlmClient.TITLE));
        primary.compressResult = "primary";
        assertEquals("primary", router.forRole("missing").completeChat(
                Collections.singletonList(Message.user("request")), "system"));
        assertEquals(1, primary.completeChatRequests.size());
        router.close();
        assertEquals(1, primary.closeCount);
    }

    @Test public void eachConfiguredRoleIsLazyReusedAndIndependent() throws Exception {
        TrackingClient primary = new TrackingClient(), title = new TrackingClient(), review = new TrackingClient();
        int[] titleCreations = {0}, reviewCreations = {0};
        Map<String, RoleRoutedLlmClient.RoleFactory> routes = routes("title", title, titleCreations);
        routes.putAll(routes("review", review, reviewCreations));
        RoleRoutedLlmClient router = new RoleRoutedLlmClient(primary, routes);
        assertEquals(0, router.instantiatedRoleCount());
        LlmClient titleView = router.forRole("title");
        assertEquals(0, router.instantiatedRoleCount());
        title.compressResult = "title-result";
        assertEquals("title-result", titleView.completeChat(
                Collections.singletonList(Message.user("first")), "title"));
        titleView.quickComplete(Collections.singletonList(Message.user("second")), "title", 20, 1000);
        assertEquals(2, title.completeChatRequests.size());
        assertEquals(1, titleCreations[0]);
        assertEquals(0, primary.completeChatRequests.size());
        assertEquals(1, router.instantiatedRoleCount());
        router.forRole("review").reviewStop("{\"candidate\":\"done\",\"facts\":{},\"receipts\":[]}", "review");
        assertEquals(1, review.stopReviewRequests.size());
        assertEquals(0, primary.stopReviewRequests.size());
        assertEquals(1, reviewCreations[0]);
    }

    @Test public void cancellationDoesNotCreateUnusedRolesAndCloseReleasesEverythingOnce() throws Exception {
        TrackingClient primary = new TrackingClient(), title = new TrackingClient();
        int[] creations = {0};
        RoleRoutedLlmClient router = new RoleRoutedLlmClient(primary, routes("title", title, creations));
        LlmClient view = router.forRole("title");
        view.cancel();
        assertEquals(0, creations[0]);
        assertEquals(0, title.cancelCount);
        title.compressResult = "ok";
        assertEquals("ok", view.completeChat(Collections.singletonList(Message.user("x")), "y"));
        router.setSuppressImages(true);
        router.setMaxTokensOverride(8192);
        assertEquals(1, title.suppress);
        assertEquals(8192, title.lastMaxTokensOverride);
        view.close();
        assertEquals(0, title.closeCount);
        router.close();
        router.close();
        assertEquals(1, primary.closeCount);
        assertEquals(1, title.closeCount);
    }

    @Test public void defaultCancelStreamOfIsNoOpAndRoleViewDelegatesTargetedStreamCancel() throws Exception {
        Thread ownerThread = new Thread("owner-thread");
        class PlainClient extends FakeLlmClient {
            int globalCancels;
            @Override public void cancel() { globalCancels++; }
        }
        PlainClient plain = new PlainClient();
        plain.cancelStreamOf(ownerThread);
        assertEquals("未覆写定向取消时默认 no-op，绝不放大成全局 cancel", 0, plain.globalCancels);

        TrackingClient primary = new TrackingClient(), title = new TrackingClient();
        int[] creations = {0};
        RoleRoutedLlmClient router = new RoleRoutedLlmClient(primary, routes("title", title, creations));
        LlmClient view = router.forRole("title");
        Thread viewOwner = new Thread("view-owner");
        view.cancelStreamOf(viewOwner);
        assertEquals("角色客户端尚未创建时不为取消而实例化它，也绝不回落全局 cancel", 0, creations[0]);
        assertEquals(0, title.cancelCount);
        assertEquals(0, title.cancelStreamCount);
        assertEquals("未实例化角色时只定向查主客户端上的 owner 流，不全局 cancel", 1, primary.cancelStreamCount);
        assertEquals(0, primary.cancelCount);
        title.compressResult = "ok";
        assertEquals("ok", view.completeChat(Collections.singletonList(Message.user("x")), "y"));
        view.cancelStreamOf(viewOwner);
        assertEquals(1, creations[0]);
        assertEquals(1, title.cancelStreamCount);
        assertSame(viewOwner, title.lastStreamOwner);
        assertEquals(0, title.cancelCount);
        assertEquals(1, primary.cancelStreamCount);
        assertEquals(0, primary.cancelCount);

        router.cancelStreamOf(ownerThread);
        assertEquals(2, primary.cancelStreamCount);
        assertSame(ownerThread, primary.lastStreamOwner);
        assertEquals(1, title.cancelStreamCount);
        router.close();
    }

    @Test public void failedRoleConstructionFallsBackWithoutBreakingTheMainTask() throws Exception {
        TrackingClient primary = new TrackingClient();
        primary.compressResult = "safe-fallback";
        Map<String, RoleRoutedLlmClient.RoleFactory> routes =
                new LinkedHashMap<String, RoleRoutedLlmClient.RoleFactory>();
        routes.put("compaction", new RoleRoutedLlmClient.RoleFactory() {
            @Override public LlmClient create() { throw new IllegalStateException("bad offline configuration"); }
        });
        RoleRoutedLlmClient router = new RoleRoutedLlmClient(primary, routes);
        assertEquals("safe-fallback", router.forRole("compaction").completeChat(
                Collections.singletonList(Message.user("history")), "compress"));
        assertEquals(1, primary.completeChatRequests.size());
        assertEquals(0, router.instantiatedRoleCount());
    }
}
