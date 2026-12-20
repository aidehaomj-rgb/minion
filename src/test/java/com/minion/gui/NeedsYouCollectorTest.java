package com.minion.gui;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** M4-B：Needs You 采集层（纯逻辑）：确认 / 提问 / 浏览器 / 桌面四类信号、已删除与空白会话清理。 */
public class NeedsYouCollectorTest {
    private static final class Source implements NeedsYouCollector.SessionSource {
        String id, title, browser, desktop;
        boolean deleted, ask;
        int confirms;
        @Override public String id() { return id; }
        @Override public String title() { return title; }
        @Override public boolean deleted() { return deleted; }
        @Override public boolean askPending() { return ask; }
        @Override public int pendingConfirms() { return confirms; }
        @Override public String browserNeedsYou() { return browser; }
        @Override public String desktopNeedsYou() { return desktop; }
    }

    @Test public void emitsAllFourKindsAndSkipsDeletedOrInvalidSessions() {
        Source active = new Source();
        active.id = "s1"; active.title = "会话一"; active.confirms = 2; active.ask = true;
        active.browser = "浏览器等待人工处理"; active.desktop = "桌面等待接管";
        Source deleted = new Source();
        deleted.id = "s2"; deleted.title = "已删除"; deleted.confirms = 9; deleted.deleted = true;
        Source blank = new Source();
        blank.id = "  "; blank.title = "无会话号"; blank.confirms = 3;
        Source quiet = new Source();
        quiet.id = "s3"; quiet.title = "空闲";
        List<NeedsYouModel.Signal> signals = NeedsYouCollector.collect(Arrays.<NeedsYouCollector.SessionSource>asList(active, deleted, blank, quiet));
        assertEquals(4, signals.size());
        int confirms = 0, asks = 0, browsers = 0, desktops = 0;
        for (NeedsYouModel.Signal s : signals) {
            assertEquals("s1", s.sessionId);
            switch (s.kind) {
                case CONFIRM: confirms += s.count; break;
                case QUESTION: asks += s.count; break;
                case BROWSER: browsers += s.count; break;
                case DESKTOP: desktops += s.count; break;
            }
        }
        assertEquals(2, confirms);
        assertEquals(1, asks);
        assertEquals(1, browsers);
        assertEquals(1, desktops);
    }

    @Test public void nullCollectionsAndBlankLabelsProduceNoSignals() {
        assertTrue(NeedsYouCollector.collect((java.util.Collection<NeedsYouCollector.SessionSource>) null).isEmpty());
        Source source = new Source();
        source.id = "s1"; source.title = "会话";
        source.browser = "   ";
        source.desktop = null;
        List<NeedsYouModel.Signal> signals = NeedsYouCollector.collect(new ArrayList<NeedsYouCollector.SessionSource>(Arrays.asList(source)));
        assertTrue(signals.isEmpty());
    }
}
