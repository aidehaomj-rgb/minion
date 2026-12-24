package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 模型打开了页面要告诉管理器「这个句柄打开过页面」（2026-12-18，用户要求：minion 一打开浏览器，工作区右侧就直接显示页面；
 * 界面据此把工作区切到「浏览器」页）。不连 Chrome：会话是只会记下「打开 / 新建了什么」的替身。
 */
public class BrowserOpenNotifyTest {
    /** 什么都没连的假会话：只记下打开 / 新建页签，不碰 Chrome */
    private static final class FakeSession extends BrowserSession {
        volatile String opened;
        volatile boolean fail;
        FakeSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public synchronized String open(String url) throws IOException {
            if (fail) throw new IOException("导航失败: net::ERR_NAME_NOT_RESOLVED");
            opened = url;
            return "已打开: " + url;
        }
        volatile String switched;
        @Override public synchronized String createTab(String url, String latchTab) { return "T-9"; }
        @Override public synchronized String switchTab(String targetId, String latchTab) { switched = targetId; return "已切换: " + targetId; }
        @Override public synchronized <T> T withHandle(BrowserTabHandle handle, TabCall<T> call) throws IOException { return call.run(); }
    }

    /** 记下「哪个句柄打开了页面」的管理器 */
    private static final class Recording extends BrowserManager {
        final List<BrowserTabHandle> told = Collections.synchronizedList(new ArrayList<BrowserTabHandle>());
        final FakeSession fake = new FakeSession();
        Recording() { super(new BrowserConfig()); }
        @Override public BrowserSession session() { return fake; }
        @Override public void pageOpened(BrowserTabHandle handle) { told.add(handle); }
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    /** 模型用 Browser open 打开了一个页面：成功之后告诉管理器（给的是本会话的句柄） */
    @Test public void aSuccessfulOpenTellsTheManager() {
        Recording manager = new Recording();
        BrowserTabHandle handle = new BrowserTabHandle();
        ToolResult out = new BrowserTool(manager, handle).execute(json("action", "open", "url", "http://oa/top"));
        assertTrue(out.output, out.ok);
        assertEquals("http://oa/top", manager.fake.opened);
        assertEquals(Collections.singletonList(handle), manager.told);
    }

    /** 没打开成（导航失败、缺参数）：不告诉 */
    @Test public void aFailedOpenDoesNotTell() {
        Recording manager = new Recording();
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.fake.fail = true;
        assertFalse(new BrowserTool(manager, handle).execute(json("action", "open", "url", "http://oa/top")).ok);
        assertFalse("缺 url", new BrowserTool(manager, handle).execute(json("action", "open")).ok);
        assertTrue(manager.told.isEmpty());
    }

    /** 模型用 BrowserAction new_tab 开了新页签：同样告诉 */
    @Test public void aNewTabTellsTheManagerToo() {
        Recording manager = new Recording();
        BrowserTabHandle handle = new BrowserTabHandle();
        ToolResult out = new BrowserActionTool(manager, new Workspace("."), handle).execute(json("action", "new_tab", "value", "http://oa/next"));
        assertTrue(out.output, out.ok);
        assertEquals(Collections.singletonList(handle), manager.told);
    }

    /** switch_tab 也通知界面：子 Agent 复用已开页签（如云擎）时同样触发工作区自动展开 */
    @Test public void aSwitchTabTellsTheManagerToo() {
        Recording manager = new Recording();
        BrowserTabHandle handle = new BrowserTabHandle();
        ToolResult out = new BrowserActionTool(manager, new Workspace("."), handle)
                .execute(json("action", "switch_tab", "targetId", "T-YQ"));
        assertTrue(out.output, out.ok);
        assertEquals("T-YQ", manager.fake.switched);
        assertEquals("T-YQ", handle.targetId());
        assertEquals(Collections.singletonList(handle), manager.told);
    }
}
