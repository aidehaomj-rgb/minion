package com.minion.gui.chat;

import com.minion.gui.chat.TranscriptModel.TextStep;
import com.minion.gui.chat.TranscriptModel.TimelineBlock;
import com.minion.gui.chat.TranscriptModel.ToolStep;
import org.junit.Test;

import static org.junit.Assert.*;

/** 执行时间轴（路线图 T01）：工具调用的“人话”摘要与时间轴摘要行，纯函数 */
public class TimelineSummaryTest {
    private static final String READ = "{\"path\":\"D:\\\\项目\\\\src\\\\chunk_0.json\",\"offset\":1,\"limit\":15}";

    @Test public void commonToolsAreDescribedByWhatTheyDo() {
        assertEquals("读取 chunk_0.json (L1-15)", ToolLabels.summary("Read", READ, true, true));
        assertEquals("正在读取 chunk_0.json (L1-15)…", ToolLabels.summary("Read", READ, false, true));
        assertEquals("写入 main.py", ToolLabels.summary("Write", "{\"path\":\"src/main.py\"}", true, true));
        assertEquals("编辑 App.java 失败", ToolLabels.summary("Edit", "{\"path\":\"/a/b/App.java\"}", true, false));
        assertEquals("执行命令 mvn -o test", ToolLabels.summary("Bash", "{\"command\":\"mvn -o test\\nexit 0\"}", true, true));
        assertEquals("搜索 TODO", ToolLabels.summary("Grep", "{\"pattern\":\"TODO\"}", true, true));
        assertEquals("查找文件 **/*.xlsx", ToolLabels.summary("Glob", "{\"pattern\":\"**/*.xlsx\"}", true, true));
        assertEquals("抓取网页 example.oa.local", ToolLabels.summary("WebFetch", "{\"url\":\"http://example.oa.local/notice?id=7\"}", true, true));
        assertEquals("派发子任务 汇总华东区销售额", ToolLabels.summary("task", "{\"description\":\"汇总华东区销售额\",\"mode\":\"explore\"}", true, true));
        assertEquals("处理表格 inspect sales.xlsx", ToolLabels.summary("Excel", "{\"action\":\"inspect\",\"path\":\"data/sales.xlsx\"}", true, true));
        assertEquals("查询数据库", ToolLabels.summary("Database", "{}", true, true));
    }

    /** 认不出的工具原样显示名字；参数损坏或缺对象时只剩动作，绝不抛异常 */
    @Test public void unknownToolsAndBrokenArgumentsDegradeToTheVerbAlone() {
        assertEquals("认不出的工具原样显示名字", "SomeMcpTool", ToolLabels.summary("SomeMcpTool", "{\"x\":1}", true, true));
        assertEquals("读取", ToolLabels.summary("Read", "not json", true, true));
        assertEquals("读取", ToolLabels.summary("Read", null, true, true));
        assertEquals("读取", ToolLabels.summary("Read", "[1,2]", true, true));
        assertEquals("调用工具", ToolLabels.summary(null, null, true, true));
        assertEquals("执行命令", ToolLabels.summary("Bash", "{\"command\":\"\"}", true, true));
        assertEquals("处理表格 export", ToolLabels.summary("Excel", "{\"action\":\"export\"}", true, true));
    }

    @Test public void onlyTheFileNameIsShownAndOverlongNamesAreClippedInTheMiddle() {
        String deepPath = "D:/" + repeat("很长的目录名/", 12) + "结果.xlsx";
        assertEquals("只显示文件名，不带目录", "结果.xlsx", ToolLabels.detail("Read", "{\"path\":\"" + deepPath + "\"}"));

        String longName = repeat("季度销售数据汇总", 8) + "终.xlsx";   // 远超上限
        String detail = ToolLabels.detail("Read", "{\"path\":\"C:/data/" + longName + "\"}");
        assertEquals(ToolLabels.TARGET_MAX, detail.length());
        assertTrue("头尾都保留: " + detail, detail.startsWith("季度销售") && detail.endsWith("终.xlsx") && detail.contains("…"));

        String command = ToolLabels.detail("Bash", "{\"command\":\"" + repeat("echo hi; ", 30) + "final-step\"}");
        assertEquals(ToolLabels.COMMAND_MAX, command.length());
        assertTrue(command.startsWith("echo hi; echo") && command.endsWith("final-step"));
    }

    private static String repeat(String text, int times) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < times; i++) out.append(text);
        return out.toString();
    }

    private static TimelineBlock timeline(long start, long end, long toolStart, long toolEnd, ToolStep... tools) {
        TimelineBlock block = new TimelineBlock();
        block.startedAt = start;
        block.endedAt = end;
        for (ToolStep tool : tools) {
            tool.startedAt = toolStart;
            tool.endedAt = toolEnd;
            block.steps.add(tool);
        }
        return block;
    }

    private static ToolStep tool(Boolean ok) {
        ToolStep step = new ToolStep();
        step.name = "Read";
        step.ok = ok;
        return step;
    }

    @Test public void aCollapsedTimelineReadsAsOneSentenceWithToolsAndDuration() {
        TimelineBlock block = timeline(1000, 9400, 1200, 1218, tool(true));
        block.steps.add(new TextStep(true));
        assertEquals("已执行 1 步工具 · 耗时 8.4s（点击展开明细）", TimelineCard.summaryText(block, false));
        assertEquals("执行过程 · 1 步工具 · 1 段过程记录", TimelineCard.summaryText(block, true));
    }

    @Test public void durationsAreHiddenForReplayedHistoryAndFailuresAreCounted() {
        TimelineBlock replayed = timeline(1000, 1010, 1002, 1004, tool(true));
        assertEquals("重放拿不到真实耗时时只说步数", "已执行 1 步工具（点击展开明细）", TimelineCard.summaryText(replayed, false));

        TimelineBlock failed = timeline(0, 0, 0, 0, tool(true), tool(false), tool(false));
        assertEquals("已执行 3 步工具（点击展开明细） · 失败 2", TimelineCard.summaryText(failed, false));
        assertEquals(2, failed.failedCount());
    }

    @Test public void aTimelineWithoutToolsTalksAboutProcessRecords() {
        TimelineBlock block = new TimelineBlock();
        block.steps.add(new TextStep(true));
        block.expanded = true;
        assertEquals("执行中 · 1 段过程记录", TimelineCard.summaryText(block, true));
        assertEquals("已记录 1 段过程（点击展开明细）", TimelineCard.summaryText(block, false));
    }

    @Test public void durationsReadNaturally() {
        assertEquals("18ms", TimelineCard.Format.duration(18));
        assertEquals("8.4s", TimelineCard.Format.duration(8400));
        assertEquals("2m05s", TimelineCard.Format.duration(125_000));
        assertEquals("", TimelineCard.Format.duration(-1));
    }
}
