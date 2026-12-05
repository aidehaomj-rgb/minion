package com.minion.gui.chat;

import com.minion.gui.chat.MarkdownRenderer.Block;
import javafx.geometry.Bounds;
import javafx.scene.Node;
import javafx.scene.control.ScrollPane;

import java.util.ArrayList;
import java.util.List;

/**
 * 回复大纲（Win7 内网适配开发文档 T11）：定稿回复里的 Markdown 标题（# / ## / ###）列成可点击的清单，
 * 点一条把对话滚到那个标题。只对已定稿、已切成排版视图的回复生成——流式过程中不重建，不会闪烁；
 * 标题少于 {@link #MIN_HEADINGS} 个时不出入口，免得小题大做。
 */
final class ReplyOutline {
    static final int MIN_HEADINGS = 3;
    /** 大纲里最多列这么多条：回复是不可信输出，不能让它变出无界的菜单 */
    static final int MAX_ENTRIES = 60;
    private static final int MAX_TEXT = 60;

    static final class Entry {
        public final int level;
        public final String text;
        Entry(int level, String text) { this.level = level; this.text = text; }
    }

    private ReplyOutline() { }

    static List<Entry> of(List<Block> blocks) {
        List<Entry> out = new ArrayList<Entry>();
        if (blocks == null) return out;
        for (Block block : blocks) {
            if (block.type != Block.Type.HEADING) continue;
            String text = block.text == null ? "" : block.text.trim();
            if (text.isEmpty()) continue;
            if (out.size() >= MAX_ENTRIES) break;
            out.add(new Entry(block.level, text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) + "…" : text));
        }
        return out;
    }

    /** 菜单里的一行文字：按层级缩进，全角空格不会被当成首尾空白去掉 */
    static String menuText(Entry entry) {
        int depth = Math.max(1, Math.min(3, entry.level)) - 1;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) sb.append('\u3000');
        return sb.append(entry.text).toString();
    }

    /**
     * 把 node 滚到所在 ScrollPane 视口的顶部附近（留一点上边距）。找不到 ScrollPane（节点还没进场景）时返回 false。
     * 按场景坐标换算：两者都带着当前滚动量，差值就是 node 在内容里的位置。
     */
    static boolean scrollTo(Node node) {
        ScrollPane pane = scrollPaneOf(node);
        if (pane == null || pane.getContent() == null || node.getScene() == null) return false;
        Node content = pane.getContent();
        Bounds viewport = pane.getViewportBounds();
        Bounds contentBounds = content.getBoundsInLocal();
        double scrollable = contentBounds.getHeight() - viewport.getHeight();
        if (scrollable <= 0) return true;              // 内容没超出视口：已经在看
        double contentTop = content.localToScene(contentBounds).getMinY();
        double nodeTop = node.localToScene(node.getBoundsInLocal()).getMinY();
        double offset = nodeTop - contentTop - 12;
        pane.setVvalue(Math.max(0, Math.min(1, offset / scrollable)));
        return true;
    }

    static ScrollPane scrollPaneOf(Node node) {
        for (Node p = node.getParent(); p != null; p = p.getParent())
            if (p instanceof ScrollPane) return (ScrollPane) p;
        return null;
    }
}
