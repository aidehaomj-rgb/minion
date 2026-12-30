package com.minion.gui;

import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 2.4.46「运行」页的浏览器回执按当前会话家族隔离：别的对话页签上的回执不混进来，没有页签的杂项不混显；开关关着时是原来的规矩 */
public class WorkspaceRuntimeReceiptScopeTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class StubSession extends BrowserSession {
        StubSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public BrowserSite currentSite() { return null; }
    }

    /** 交出内存里的租约表；一调 session() 就断言失败 */
    private static final class LeaseManager extends BrowserManager {
        final StubSession stub;
        LeaseManager(StubSession stub) { super(new BrowserConfig()); this.stub = stub; }
        @Override public synchronized BrowserSession existingSession() { return stub; }
        @Override public synchronized BrowserSession session() { throw new AssertionError("运行页过滤回执不许启动 Chrome"); }
    }

    @Test public void withTheScopeOnOnlyReceiptsOnThisConversationsTabsAreShown() {
        Set<String> family = new HashSet<String>(Arrays.asList("T-main", "T-child"));
        assertTrue(WorkspaceRuntimePane.receiptShown("T-main", "", true, family));
        assertTrue(WorkspaceRuntimePane.receiptShown("T-child", "", true, family));
        assertFalse("别的对话页签上的回执不混进来", WorkspaceRuntimePane.receiptShown("T-other", "", true, family));
        assertFalse("没有页签的杂项不混显", WorkspaceRuntimePane.receiptShown("", "", true, family));
        assertFalse(WorkspaceRuntimePane.receiptShown(null, "", true, family));
        assertFalse(WorkspaceRuntimePane.receiptShown("T-main", "T-main", true, null));
    }

    @Test public void withTheScopeOffTheOldRuleIsUnchanged() {
        assertTrue("没绑页签时全都显示", WorkspaceRuntimePane.receiptShown("", "", false, null));
        assertTrue(WorkspaceRuntimePane.receiptShown("T-any", "", false, null));
        assertTrue("绑了页签：显示绑的那一页的", WorkspaceRuntimePane.receiptShown("T-main", "T-main", false, null));
        assertTrue("绑了页签：没有页签的也显示", WorkspaceRuntimePane.receiptShown("", "T-main", false, null));
        assertFalse("绑了页签：别的页签的不显示", WorkspaceRuntimePane.receiptShown("T-other", "T-main", false, null));
        assertFalse(WorkspaceRuntimePane.receiptShown("T-other", "T-main", false, new HashSet<String>(Arrays.asList("T-other"))));
    }

    @Test public void theFamilyTabSetDrivesTheFilterEndToEnd() {
        StubSession s = new StubSession();
        LeaseManager m = new LeaseManager(s);
        BrowserTabHandle main = new BrowserTabHandle();
        main.bind("T-main");
        BrowserTabHandle child = new BrowserTabHandle();
        child.bind("T-child");
        m.bindTabHandle("20261230-120000-000-0001", main);
        m.bindTabHandle("20261230-120000-000-0001-agent-c1", child);
        s.leases().bind("20261230-120000-000-0001-agent-c2", "T-c2-lease");
        s.leases().bind("20261230-120000-000-0002", "T-other-conversation");
        s.leases().bind("20261230-120000-000-0010-agent-x", "T-lookalike");
        Set<String> family = m.familyTargetIds("20261230-120000-000-0001");

        assertTrue(WorkspaceRuntimePane.receiptShown("T-main", "", true, family));
        assertTrue(WorkspaceRuntimePane.receiptShown("T-child", "", true, family));
        assertTrue("子 Agent 只租了、没绑句柄的页签也算", WorkspaceRuntimePane.receiptShown("T-c2-lease", "", true, family));
        assertFalse(WorkspaceRuntimePane.receiptShown("T-other-conversation", "", true, family));
        assertFalse(WorkspaceRuntimePane.receiptShown("T-lookalike", "", true, family));
        assertFalse(WorkspaceRuntimePane.receiptShown("", "", true, family));
    }

    @Test public void theSwitchDefaultsToOnAndCanBeTurnedOff() throws Exception {
        Config c = Config.load(tmp.newFolder().toPath());
        assertTrue("默认开", c.browserRuntimeReceiptSessionScopeEnabled());
        assertTrue(FeatureFlags.known("browser.runtimeReceiptSessionScopeEnabled"));
        c.setTransient("browser.runtimeReceiptSessionScopeEnabled", "false");
        assertFalse(c.browserRuntimeReceiptSessionScopeEnabled());
        c.setTransient("browser.runtimeReceiptSessionScopeEnabled", "true");
        assertTrue(c.browserRuntimeReceiptSessionScopeEnabled());
    }

    /** 运行页里真的读了开关、真的用了家族页签集合；原来那条不分对话的过滤不再直接用（按源码核对） */
    @Test public void theRuntimePaneReadsTheSwitchAndTheFamilySet() throws Exception {
        File source = new File("src/main/java/com/minion/gui/WorkspaceRuntimePane.java");
        org.junit.Assume.assumeTrue("不在仓库根目录运行时跳过", source.isFile());
        String text = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
        assertTrue(text.contains("boolean scopeOn=scopeCfg==null||scopeCfg.browserRuntimeReceiptSessionScopeEnabled();"));
        assertTrue(text.contains("java.util.Set<String> family=scopeOn?browserManager.familyTargetIds(current.id)"));
        assertTrue(text.contains("if(receiptShown(receipt.targetId,target,scopeOn,family))receiptList.add(receipt);"));
        assertFalse("不分对话、杂项全显示的旧写法不再直接挂在循环上",
                text.contains("if(target.isEmpty()||receipt.targetId.isEmpty()||target.equals(receipt.targetId))receiptList.add(receipt);"));
    }
}
