package com.minion.gui.chat;

import com.minion.gui.chat.MarkdownRenderer.Block;

import java.util.List;

/**
 * 回复定稿后是否切富视图（纯函数，可单测）。只有带块级结构（标题/代码/列表/表格/引用/分隔线）的回复才值得
 * 用富文本节点渲染：纯段落文本保持可选中的文本区——JavaFX 8 的富文本节点无法拖选，普通回答不应该
 * 为了样式失去选中能力。
 *
 * <p>另外两道护栏：整篇必须能放进一页（不分页才能保证 Markdown 块不在分页边界被切断）；
 * 行内片段与块的数量有上限，防止一小段文字生成上千个节点拖慢软件渲染。
 */
final class ReplyRichness {
    /** 一条回复最多渲染这么多块 */
    static final int MAX_BLOCKS = 400;
    /** 一条回复最多包含这么多行内片段/列表项/表格单元格 */
    static final int MAX_SPANS = 1500;

    private ReplyRichness() { }

    static boolean rich(String markdown) {
        if (markdown == null || markdown.trim().isEmpty()) return false;
        String text = ChatView.stripTaskMarker(markdown);
        if (text.length() > MessageTextPane.PAGE_CHARS) return false;
        List<Block> blocks = MarkdownRenderer.parse(text);
        if (blocks.size() > MAX_BLOCKS) return false;
        boolean structured = false;
        int spans = 0;
        for (Block block : blocks) {
            switch (block.type) {
                case HEADING: case CODE: case LIST: case TABLE: case QUOTE: case RULE:
                    structured = true;
                    break;
                default:
                    break;
            }
            spans += cost(block);
            if (spans > MAX_SPANS) return false;
        }
        return structured;
    }

    private static int cost(Block block) {
        int cost = block.spans.size() + 1;
        for (Block item : block.items) cost += item.spans.size() + 1;
        for (MarkdownRenderer.TableRowData row : block.rows) {
            cost++;
            for (List<MarkdownRenderer.Span> cell : row.cellSpans) cost += cell.size() + 1;
        }
        return cost;
    }
}
