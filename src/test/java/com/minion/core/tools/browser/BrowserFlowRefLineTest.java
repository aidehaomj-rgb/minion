package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

/** 流程里的 ${快照.ref.角色.名字} 要认得快照行的全部写法：新增的 focused / scrollable 标注、勾选状态、增量输出里的 + / ~ 前缀 */
public class BrowserFlowRefLineTest {
    private static String ref(String... lines) {
        try {
        JsonObject snapshot = new JsonObject();
        StringBuilder tree = new StringBuilder("[page ax-3] 台账\n");
        for (String line : lines) tree.append(line).append('\n');
        snapshot.addProperty("tree", tree.toString());
        return BrowserFlowTemplates.resolve("snap.ref.button.查询", rootsOf(snapshot), "第 3 步");
        } catch (IOException notFound) {
            // 找不到要算断言失败（A/B 开关关掉时靠它转红），不让它变成异常
            throw new AssertionError(notFound.getMessage());
        }
    }

    private static Map<String, JsonElement> rootsOf(JsonObject snapshot) {
        Map<String, JsonElement> roots = new HashMap<String, JsonElement>();
        roots.put("snap", snapshot);
        return roots;
    }

    @Test public void aFocusedOrScrollableNodeIsStillFound() {
        assertEquals("@e7", ref("    [e6] textbox \"关键字\" value=\"合同\" focused scrollable up=0 down=40", "[e7] button \"查询\" focused"));
        assertEquals("@e7", ref("[e7] button \"查询\" scrollable up=120 down=0 left=3 right=9"));
        assertEquals("@e7", ref("  [e7] button \"查询\" in-viewport focused"));
    }

    @Test public void addedAndChangedLinesOfADiffResolveAndRemovedOnesDoNot() {
        assertEquals("@f1:e12", ref("[frame f1 http://oa/frame]", "+ [f1:e12] button \"查询\"", "~ [f1:e13] link \"详情\" value=\"x\""));
        try {
            BrowserFlowTemplates.resolve("snap.ref.button.查询", rootsOf("- [e7] button \"查询\""), "第 3 步");
            fail("已经消失的节点不能再按引用找到");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("没有角色是「button」"));
        }
    }

    @Test public void aCheckedBoxIsFoundToo() throws Exception {
        assertEquals("@e7", ref("[e3] checkbox \"记住我\" checked", "[e7] button \"查询\" checked", "[e4] radio \"月\" unchecked"));
    }

    private static Map<String, JsonElement> rootsOf(String... lines) {
        StringBuilder tree = new StringBuilder("[page ax-3] 台账\n");
        for (String line : lines) tree.append(line).append('\n');
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("tree", tree.toString());
        Map<String, JsonElement> roots = new HashMap<String, JsonElement>();
        roots.put("snap", snapshot);
        return roots;
    }
}
