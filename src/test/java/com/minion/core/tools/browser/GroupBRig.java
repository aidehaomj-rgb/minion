package com.minion.core.tools.browser;

import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Paths;

/**
 * B 组测试用的一套装配（2026-12-25 对标优化）：浏览器级调试端点是 {@link GroupBFakeBrowser}（MockWebServer，扁平连接那一路），
 * 工具带着管理器（配置就是管理器那一份，用例里直接改它的开关）。不连 Chrome。
 */
final class GroupBRig implements AutoCloseable {
    final MockWebServer browser;
    final GroupBFakeBrowser fake;
    final BrowserSession session;
    final BrowserManager manager;
    final BrowserConfig config;
    final TemporaryFolder tmp;
    private final Workspace workspace;

    /** @param pages targetId、地址成对给；第一个是会话默认的页签 */
    GroupBRig(TemporaryFolder tmp, String... pages) throws Exception {
        this.tmp = tmp;
        browser = new MockWebServer();
        fake = new GroupBFakeBrowser();
        for (int i = 0; i + 1 < pages.length; i += 2) fake.page(pages[i], pages[i + 1]);
        browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake"; }
            @Override public String pagesJson() throws IOException { throw new IOException("这个假浏览器不提供 /json"); }
            @Override public String pageEndpoint() { throw new IllegalStateException("有浏览器级端点时不该退回直连页面端点"); }
        }, new CdpClient(3000, 3000));
        manager = BrowserManager.ofSession(session);
        config = manager.config();
        workspace = new Workspace(tmp.newFolder("ws").toString());
    }

    BrowserActionTool tool(BrowserTabHandle handle) { return new BrowserActionTool(manager, workspace, handle, null); }

    static com.google.gson.JsonObject json(Object... pairs) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof com.google.gson.JsonElement) o.add(String.valueOf(pairs[i]), (com.google.gson.JsonElement) value);
            else if (value instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else if (value instanceof Number) o.addProperty(String.valueOf(pairs[i]), (Number) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    @Override public void close() throws Exception { session.close(); browser.shutdown(); }
}
