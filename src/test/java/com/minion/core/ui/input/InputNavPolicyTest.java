package com.minion.core.ui.input;

import com.minion.core.ui.input.InputNavPolicy.Action;
import com.minion.core.ui.input.InputNavPolicy.Decision;
import com.minion.core.ui.input.InputNavPolicy.Direction;
import com.minion.core.ui.input.InputNavPolicy.Key;
import org.junit.Test;

import static org.junit.Assert.*;

/** 2.4.44 M1 输入框导航策略：纯 Java，不起 JavaFX。
 *  覆盖方案 A.5 列的边界：空串、块、单行、多行、首行非 0 列、末行非末尾列、软折行的两阶段观察、LF / CRLF / CR、
 *  Shift 正反向选区、Ctrl 组合、组合中、弹层、粘贴块占位符、状态重置。 */
public class InputNavPolicyTest {
    private static final boolean ON = true, OFF = false;

    /** 调用方替身：把裁定套到光标和锚点上（extendSelection 为真保留锚点），用来断言选区。 */
    private static final class Editor {
        final InputNavPolicy policy = new InputNavPolicy();
        String text;
        int caret, anchor;
        boolean chips, popup, composing;

        Editor(String text, int caret) { this.text = text; this.caret = caret; this.anchor = caret; }

        Decision press(Key key, boolean ctrl, boolean shift, boolean alt, boolean meta,
                       boolean historyCanPrevious, boolean historyCanNext) {
            Decision d = policy.decide(key, ctrl, shift, alt, meta, text, caret, anchor, chips, popup, composing,
                    historyCanPrevious, historyCanNext);
            if (d.action == Action.MOVE_CARET) {
                if (!d.extendSelection) anchor = d.targetCaret;
                caret = d.targetCaret;
            }
            return d;
        }

        /** 没有修饰键；历史里有更早的、没有更晚的 */
        Decision plain(Key key) { return press(key, OFF, OFF, OFF, OFF, ON, OFF); }

        Decision mod(Key key, boolean ctrl, boolean shift, boolean alt, boolean meta) {
            return press(key, ctrl, shift, alt, meta, ON, OFF);
        }

        /** 原生处理完一次放行的按键，释放时把按下时和现在的光标交给策略 */
        void release(boolean up, int pressedAt, int now) { policy.onRelease(up, pressedAt, now); caret = now; }

        Direction armed() { return policy.armedDirection(); }

        String selection() { return text.substring(Math.min(caret, anchor), Math.max(caret, anchor)); }
    }

    private static void assertAction(Decision d, Action expected) {
        assertNotNull(d);
        assertEquals(expected, d.action);
    }

    private static void assertMove(Decision d, int target, boolean extend) {
        assertAction(d, Action.MOVE_CARET);
        assertEquals("targetCaret", target, d.targetCaret);
        assertEquals("extendSelection", extend, d.extendSelection);
    }

    private static void assertAction(String message, Decision d, Action expected) {
        assertNotNull(message, d);
        assertEquals(message, expected, d.action);
    }

    private static void assertMove(String message, Decision d, int target, boolean extend) {
        assertAction(message, d, Action.MOVE_CARET);
        assertEquals(message + " targetCaret", target, d.targetCaret);
        assertEquals(message + " extendSelection", extend, d.extendSelection);
    }

    // ===== 空串：只有文本和块都空时，上、下键才翻历史 =====

    @Test public void emptyTextPlainUpAsksForThePreviousPrompt() {
        Editor e = new Editor("", 0);
        Decision d = e.plain(Key.UP);
        assertAction(d, Action.HISTORY_PREVIOUS);
        assertFalse(d.extendSelection);
        assertEquals("翻历史不是移动光标，没有目标位置", -1, d.targetCaret);
    }

    @Test public void emptyTextPlainDownHasNothingNewerAndIsSwallowed() {
        Editor e = new Editor("", 0);
        assertAction(e.press(Key.DOWN, OFF, OFF, OFF, OFF, ON, OFF), Action.CONSUME_NOOP);
    }

    @Test public void emptyTextWithoutHistoryIsSwallowedInsteadOfFallingToNative() {
        Editor e = new Editor("", 0);
        assertAction(e.press(Key.UP, OFF, OFF, OFF, OFF, OFF, OFF), Action.CONSUME_NOOP);
        assertAction(e.press(Key.DOWN, OFF, OFF, OFF, OFF, OFF, OFF), Action.CONSUME_NOOP);
    }

    @Test public void shiftDoesNotTurnHistoryKeysIntoSelectionKeys() {
        Editor e = new Editor("", 0);
        Decision d = e.press(Key.UP, OFF, ON, OFF, OFF, ON, OFF);
        assertAction(d, Action.HISTORY_PREVIOUS);
        assertFalse(d.extendSelection);
    }

    @Test public void browsingDownAsksForTheNextEntryAndUpStopsAtTheOldest() {
        Editor e = new Editor("上一条", 3);
        e.policy.enterHistory("上一条");
        assertAction(e.press(Key.DOWN, OFF, OFF, OFF, OFF, ON, ON), Action.HISTORY_NEXT);
        assertAction(e.press(Key.UP, OFF, OFF, OFF, OFF, ON, ON), Action.HISTORY_PREVIOUS);
        assertAction(e.press(Key.UP, OFF, OFF, OFF, OFF, OFF, ON), Action.CONSUME_NOOP);   // 到第一条再往上不循环
        assertAction(e.press(Key.DOWN, OFF, OFF, OFF, OFF, OFF, OFF), Action.CONSUME_NOOP);
    }

    @Test public void controlKeysNeverPageHistory() {
        Editor e = new Editor("", 0);
        assertMove(e.mod(Key.UP, ON, OFF, OFF, OFF), 0, OFF);
        assertMove(e.mod(Key.DOWN, ON, OFF, OFF, OFF), 0, OFF);
        assertMove(e.mod(Key.HOME, ON, OFF, OFF, OFF), 0, OFF);
        assertMove(e.mod(Key.END, ON, OFF, OFF, OFF), 0, OFF);
        assertFalse(e.policy.isHistoryBrowsing());
    }

    // ===== 有块：空文本加块也不进历史，按文本规则走 =====

    @Test public void chipsWithoutTextNeverEnterHistory() {
        Editor e = new Editor("", 0);
        e.chips = true;
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);
        e.release(true, 0, 0);
        assertMove(e.plain(Key.UP), 0, OFF);   // 两阶段照样成立，只是目标 0 本来就是当前位置
    }

    @Test public void pastePlaceholderIsOrdinaryText() {
        String text = "请核对 [粘贴块1] 的内容";
        Editor e = new Editor(text, 4);
        e.chips = true;
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);        // 文本非空：永远不翻历史
        e.release(true, 4, 4);
        assertMove(e.plain(Key.UP), 0, OFF);                         // 占位符就是普通文字，两阶段照样成立
        assertEquals(0, e.caret);
        e.caret = e.anchor = 4;
        assertMove(e.mod(Key.HOME, OFF, OFF, OFF, OFF), 0, OFF);
        e.caret = e.anchor = 4;
        assertMove(e.mod(Key.END, OFF, OFF, OFF, OFF), text.length(), OFF);
    }

    // ===== 单行：第一次放行、释放没动才待机、第二次才跳 =====

    @Test public void singleLineCaretAtStartFullUpSequence() {
        Editor e = new Editor("abc", 0);
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);          // 第一次放行给原生
        assertNull("放行时不置待机", e.armed());
        e.release(true, 0, 0);                                        // 释放时光标没动 = 已在视觉边界
        assertEquals(Direction.UP, e.armed());
        assertMove(e.plain(Key.UP), 0, OFF);                         // 第二次消费，跳到全文开头
        assertNull("跳过之后待机清掉", e.armed());
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);           // 再按重新走两阶段
    }

    @Test public void singleLineCaretAtMiddleFullUpSequence() {
        Editor e = new Editor("abc", 1);
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        assertNull(e.armed());
        e.release(true, 1, 1);
        assertEquals(Direction.UP, e.armed());
        assertMove(e.plain(Key.UP), 0, OFF);
        assertEquals(0, e.caret);
        assertEquals(0, e.anchor);
    }

    @Test public void singleLineCaretAtEndFullDownSequence() {
        Editor e = new Editor("abc", 3);
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);
        assertNull(e.armed());
        e.release(false, 3, 3);
        assertEquals(Direction.DOWN, e.armed());
        assertMove(e.plain(Key.DOWN), 3, OFF);
        assertEquals(3, e.caret);
    }

    @Test public void everyCaretPositionWalksTheSameStateMachineForBothDirections() {
        int[] positions = {0, 1, 3};                                 // 开头、中间、末尾
        for (int position : positions) {
            for (boolean up : new boolean[]{true, false}) {
                Editor e = new Editor("abc", position);
                Key key = up ? Key.UP : Key.DOWN;
                String at = (up ? "上" : "下") + "@" + position;
                assertAction(at, e.plain(key), Action.PASS_NATIVE);
                assertNull(at + " 第一次不待机", e.armed());
                e.release(up, position, position);
                assertEquals(at, up ? Direction.UP : Direction.DOWN, e.armed());
                assertMove(at + " 第二次跳", e.plain(key), up ? 0 : 3, OFF);
                assertNull(at + " 跳完清待机", e.armed());
                assertAction(at + " 再按重新开始", e.plain(key), Action.PASS_NATIVE);
            }
        }
    }

    @Test public void secondPressBeforeAnyReleaseNeverJumps() {
        // 按住不放（自动重复只有按下没有释放）：每次都是放行，不会跳
        Editor e = new Editor("abc", 1);
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        assertNull(e.armed());
        assertEquals(1, e.caret);
    }

    // ===== 多逻辑行 =====

    @Test public void multiLineMovingCaretClearsTheProtocol() {
        Editor e = new Editor("a\nb\nc", 4);                         // 第二行行首
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        e.release(true, 4, 2);                                        // 原生把光标挪到了第一行：不在边界
        assertNull(e.armed());
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);            // 第二次也不跳
        e.release(true, 2, 0);
        assertNull(e.armed());
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);            // 已在第一行：这次没动
        e.release(true, 0, 0);
        assertEquals(Direction.UP, e.armed());
        assertMove(e.plain(Key.UP), 0, OFF);
    }

    @Test public void firstLineNonZeroColumnArmsOnlyAfterAnUnmovedRelease() {
        Editor e = new Editor("abc\ndef", 2);
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        assertNull(e.armed());
        e.release(true, 2, 2);
        assertMove(e.plain(Key.UP), 0, OFF);
    }

    @Test public void lastLineBeforeItsEndArmsOnlyAfterAnUnmovedRelease() {
        Editor e = new Editor("abc\ndef", 5);
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);
        assertNull(e.armed());
        e.release(false, 5, 5);
        assertMove(e.plain(Key.DOWN), 7, OFF);
    }

    // ===== 模拟软折行：一条逻辑行在界面上折成几行，策略只看光标动没动 =====

    private static final String SOFT_WRAPPED = "0123456789 0123456789 0123456789 0123456789";

    @Test public void softWrappedLineUnchangedCaretMeansTheVisualBoundary() {
        Editor e = new Editor(SOFT_WRAPPED, 15);                     // 光标在第一视觉行上
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        assertNull(e.armed());
        e.release(true, 15, 15);
        assertMove(e.plain(Key.UP), 0, OFF);
    }

    @Test public void softWrappedLineMovedCaretIsNotTheBoundary() {
        Editor e = new Editor(SOFT_WRAPPED, 25);
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        e.release(true, 25, 15);                                      // 原生上移了一视觉行
        assertNull(e.armed());
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        e.release(true, 15, 15);
        assertEquals(Direction.UP, e.armed());
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);          // 换方向：先清待机
        assertNull(e.armed());
        e.release(false, 15, 25);                                      // 这一次光标动了：还不算边界
        assertNull(e.armed());
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);
        e.release(false, 25, 25);                                      // 再按一次没动：待机
        assertMove(e.plain(Key.DOWN), SOFT_WRAPPED.length(), OFF);
    }

    @Test public void softWrappedDownFromTheLastVisualLineJumpsToTheEnd() {
        Editor e = new Editor(SOFT_WRAPPED, SOFT_WRAPPED.length() - 3);
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);
        e.release(false, e.caret, e.caret);
        assertEquals(Direction.DOWN, e.armed());
        assertMove(e.plain(Key.DOWN), SOFT_WRAPPED.length(), OFF);
    }

    @Test public void releaseWithMovedCaretClearsArming() {
        Editor e = new Editor("abc", 2);
        e.plain(Key.UP);
        e.release(true, 2, 2);
        assertEquals(Direction.UP, e.armed());
        e.plain(Key.DOWN);
        e.release(false, 2, 3);                                       // 这一次光标动了
        assertNull(e.armed());
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);
    }

    @Test public void armedCaretMustStillBeTheCurrentCaret() {
        Editor e = new Editor("abc", 1);
        e.plain(Key.UP);
        e.release(true, 1, 1);
        e.caret = 2;                                                  // 光标被策略没看到的途径挪走
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
        e.release(true, 2, 2);
        assertMove(e.plain(Key.UP), 0, OFF);
    }

    // ===== Home / End：逻辑行首尾 =====

    @Test public void homeAndEndOnASingleLineAreTheTextEdges() {
        Editor e = new Editor("abc", 1);
        assertMove(e.mod(Key.HOME, OFF, OFF, OFF, OFF), 0, OFF);
        e.caret = e.anchor = 2;
        assertMove(e.mod(Key.END, OFF, OFF, OFF, OFF), 3, OFF);
    }

    @Test public void homeAndEndFollowLogicalLinesNotVisualLines() {
        String text = "第一行很长很长很长\n第二行\n第三行";           // 第一行在界面上会软折行
        Editor e = new Editor(text, 8);
        assertMove(e.mod(Key.HOME, OFF, OFF, OFF, OFF), 0, OFF);
        e.caret = e.anchor = 8;
        assertMove(e.mod(Key.END, OFF, OFF, OFF, OFF), 9, OFF);
        e.caret = e.anchor = 11;                                      // 第二行第 1 列
        assertMove(e.mod(Key.HOME, OFF, OFF, OFF, OFF), 10, OFF);
        assertMove(e.mod(Key.END, OFF, OFF, OFF, OFF), 13, OFF);
    }

    @Test public void lfLines() {
        String text = "ab\ncd\nef";
        int[] home = {0, 0, 0, 3, 3, 3, 6, 6, 6};
        int[] end = {2, 2, 2, 5, 5, 5, 8, 8, 8};
        assertLineBounds(text, home, end);
    }

    @Test public void crlfCountsAsOneLineBreak() {
        String text = "ab\r\ncd";
        int[] home = {0, 0, 0, 0, 4, 4, 4};
        int[] end = {2, 2, 2, 2, 6, 6, 6};
        assertLineBounds(text, home, end);
    }

    @Test public void loneCrIsALineBreak() {
        String text = "ab\rcd";
        int[] home = {0, 0, 0, 3, 3, 3};
        int[] end = {2, 2, 2, 5, 5, 5};
        assertLineBounds(text, home, end);
    }

    @Test public void mixedLineBreaks() {
        String text = "a\rb\nc\r\nd";
        int[] home = {0, 0, 2, 2, 4, 4, 4, 7, 7};
        int[] end = {1, 1, 3, 3, 5, 5, 5, 8, 8};
        assertLineBounds(text, home, end);
    }

    @Test public void emptyLinesAndTrailingLineBreak() {
        assertLineBounds("\n\n", new int[]{0, 1, 2}, new int[]{0, 1, 2});
        assertLineBounds("a\n", new int[]{0, 0, 2}, new int[]{1, 1, 2});
        assertLineBounds("\n", new int[]{0, 1}, new int[]{0, 1});
        assertLineBounds("", new int[]{0}, new int[]{0});
        assertLineBounds("a\r\n\r\nb", new int[]{0, 0, 0, 3, 3, 5, 5}, new int[]{1, 1, 1, 3, 3, 6, 6});
    }

    @Test public void caretBetweenCrAndLfBelongsToTheLineBeforeIt() {
        Editor e = new Editor("ab\r\ncd", 3);                        // 光标落在 \r 与 \n 之间
        assertMove(e.mod(Key.HOME, OFF, OFF, OFF, OFF), 0, OFF);      // 归到上一行：行首
        e.caret = e.anchor = 3;
        assertMove(e.mod(Key.END, OFF, OFF, OFF, OFF), 2, OFF);       // 行尾停在 \r 之前，不会留在换行中间
    }

    @Test public void lineBoundsNeverLandInsideACrlf() {
        String[] texts = {"a\r\nb", "a\r\n\r\nb", "\r\n", "a\r\nb\r\n", "a\r\n\r\n", "\r\n\r\nb"};
        for (String text : texts)
            for (int caret = 0; caret <= text.length(); caret++)
                for (int bound : new int[]{InputNavPolicy.lineStart(text, caret), InputNavPolicy.lineEnd(text, caret)}) {
                    assertFalse("行边界落在 CRLF 中间: " + describe(text) + " caret=" + caret + " -> " + bound,
                            insideCrlf(text, bound));
                    assertTrue(bound >= 0 && bound <= text.length());
                }
    }

    @Test public void homeAndEndMoveTheCaretWhileBrowsingInsteadOfPaging() {
        String text = "第一行\n第二行";
        Editor e = new Editor(text, 6);
        e.policy.enterHistory(text);
        assertMove(e.mod(Key.HOME, OFF, OFF, OFF, OFF), 4, OFF);
        assertTrue(e.policy.isHistoryBrowsing());
        assertMove(e.mod(Key.END, OFF, OFF, OFF, OFF), 7, OFF);
        assertTrue(e.policy.isHistoryBrowsing());
    }

    @Test public void homeAndEndClearArming() {
        Editor e = new Editor("abc", 3);
        e.plain(Key.UP);
        e.release(true, 3, 3);
        assertEquals(Direction.UP, e.armed());
        assertMove(e.mod(Key.END, OFF, OFF, OFF, OFF), 3, OFF);
        assertNull("按了别的键：待机清掉", e.armed());
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);
    }

    @Test public void outOfRangeCaretAndAnchorAreClamped() {
        Editor e = new Editor("abc", 99);
        e.anchor = -7;
        Decision home = e.mod(Key.HOME, OFF, ON, OFF, OFF);
        assertEquals(0, home.targetCaret);
        assertEquals("锚点夹到 0", 0, home.anchor);
        Editor e2 = new Editor("abc", 99);
        Decision end = e2.mod(Key.END, OFF, ON, OFF, OFF);
        assertEquals(3, end.targetCaret);
        assertEquals("锚点夹到全文长度", 3, end.anchor);
        assertEquals(0, InputNavPolicy.lineStart("abc", -5));
        assertEquals(3, InputNavPolicy.lineEnd("abc", -5));
        assertEquals(3, InputNavPolicy.lineEnd("abc", 500));
        assertEquals(0, InputNavPolicy.clamp(-1, 3));
        assertEquals(3, InputNavPolicy.clamp(9, 3));
        assertEquals(2, InputNavPolicy.clamp(2, 3));
        assertEquals(0, InputNavPolicy.lineStart(null, 4));
        assertEquals(0, InputNavPolicy.lineEnd(null, 4));
    }

    // ===== Shift：保留锚点，正向反向都成立 =====

    @Test public void shiftKeepsTheAnchorForForwardAndBackwardSelections() {
        Editor e = new Editor("ab\ncd", 3);
        Decision forward = e.mod(Key.END, OFF, ON, OFF, OFF);
        assertTrue(forward.extendSelection);
        assertEquals(3, forward.anchor);
        assertEquals(5, forward.targetCaret);
        assertEquals("cd", e.selection());                            // 正向：锚点在前
        Editor b = new Editor("ab\ncd", 4);
        b.anchor = 5;                                                // 选区「d」：锚点在后
        Decision backward = b.mod(Key.HOME, OFF, ON, OFF, OFF);
        assertEquals(5, backward.anchor);
        assertEquals(3, backward.targetCaret);
        assertEquals("cd", b.selection());                            // 反向：锚点留在原处
        assertTrue(b.caret < b.anchor);
        Decision toStart = b.mod(Key.HOME, ON, ON, OFF, OFF);
        assertEquals(5, toStart.anchor);
        assertEquals(0, toStart.targetCaret);
        assertEquals("ab\ncd", b.selection());
        Decision toEnd = b.mod(Key.END, ON, ON, OFF, OFF);
        assertEquals(5, toEnd.anchor);
        assertEquals(5, toEnd.targetCaret);
        assertEquals("", b.selection());
    }

    @Test public void withoutShiftTheSelectionCollapsesOntoTheCaret() {
        Editor e = new Editor("ab\ncd", 4);
        Decision d = e.mod(Key.HOME, OFF, OFF, OFF, OFF);
        assertMove(d, 3, OFF);
        assertEquals("裁定里带的是原来的锚点；不带 Shift 时由调用方收起", 4, d.anchor);
        assertEquals(3, e.anchor);
        assertEquals("", e.selection());
    }

    @Test public void shiftPlusControlKeepsTheAnchor() {
        Editor e = new Editor("ab\ncd", 4);
        assertMove(e.mod(Key.HOME, ON, ON, OFF, OFF), 0, ON);
        assertEquals(4, e.anchor);
        assertEquals("ab\nc", e.selection());
        e.caret = e.anchor = 1;
        assertMove(e.mod(Key.UP, ON, ON, OFF, OFF), 0, ON);
        assertEquals(1, e.anchor);
        assertEquals("a", e.selection());
        e.caret = e.anchor = 1;
        assertMove(e.mod(Key.DOWN, ON, ON, OFF, OFF), 5, ON);
        assertEquals(1, e.anchor);
        assertEquals("b\ncd", e.selection());
        e.caret = e.anchor = 1;
        assertMove(e.mod(Key.END, ON, ON, OFF, OFF), 5, ON);
        assertEquals(1, e.anchor);
    }

    @Test public void shiftExtendsTheSecondPressJumpFromTheAnchor() {
        Editor down = new Editor("abc", 3);
        down.anchor = 1;
        assertAction(down.press(Key.DOWN, OFF, ON, OFF, OFF, ON, OFF), Action.PASS_NATIVE);
        down.release(false, 3, 3);
        assertMove(down.press(Key.DOWN, OFF, ON, OFF, OFF, ON, OFF), 3, ON);
        assertEquals(1, down.anchor);
        assertEquals("bc", down.selection());
        Editor up = new Editor("abc", 0);
        up.anchor = 3;
        assertAction(up.press(Key.UP, OFF, ON, OFF, OFF, ON, OFF), Action.PASS_NATIVE);
        up.release(true, 0, 0);
        Decision d = up.press(Key.UP, OFF, ON, OFF, OFF, ON, OFF);
        assertMove(d, 0, ON);
        assertEquals(3, d.anchor);
        assertEquals("abc", up.selection());
    }

    // ===== Ctrl 组合：全文首尾，对称 =====

    @Test public void ctrlHomeAndCtrlUpGoToTheStartAndCtrlEndAndCtrlDownToTheEnd() {
        String text = "ab\ncd\nef";
        Editor e = new Editor(text, 5);
        assertMove(e.mod(Key.HOME, ON, OFF, OFF, OFF), 0, OFF);
        e.caret = e.anchor = 5;
        assertMove(e.mod(Key.UP, ON, OFF, OFF, OFF), 0, OFF);
        e.caret = e.anchor = 5;
        assertMove(e.mod(Key.END, ON, OFF, OFF, OFF), text.length(), OFF);
        e.caret = e.anchor = 5;
        assertMove(e.mod(Key.DOWN, ON, OFF, OFF, OFF), text.length(), OFF);
    }

    @Test public void ctrlCombinationsAreSymmetricOnEveryCaretAndOnEmptyText() {
        String text = "ab\r\ncd\nef";
        for (int caret = 0; caret <= text.length(); caret++)
            for (boolean shift : new boolean[]{OFF, ON}) {
                Editor e = new Editor(text, caret);
                Decision home = e.mod(Key.HOME, ON, shift, OFF, OFF);
                Decision up = e.mod(Key.UP, ON, shift, OFF, OFF);
                assertEquals("Ctrl+Home 与 Ctrl+上 同 target @" + caret, home.targetCaret, up.targetCaret);
                assertEquals(0, home.targetCaret);
                assertEquals(shift, home.extendSelection);
                Decision end = e.mod(Key.END, ON, shift, OFF, OFF);
                Decision down = e.mod(Key.DOWN, ON, shift, OFF, OFF);
                assertEquals(text.length(), end.targetCaret);
                assertEquals(end.targetCaret, down.targetCaret);
                assertEquals(shift, down.extendSelection);
            }
        Editor empty = new Editor("", 0);
        assertMove(empty.mod(Key.HOME, ON, OFF, OFF, OFF), 0, OFF);
        assertMove(empty.mod(Key.END, ON, OFF, OFF, OFF), 0, OFF);
        assertMove(empty.mod(Key.UP, ON, OFF, OFF, OFF), 0, OFF);
        assertMove(empty.mod(Key.DOWN, ON, OFF, OFF, OFF), 0, OFF);
    }

    @Test public void ctrlCombinationsClearArmingAndNeverPageHistory() {
        Editor e = new Editor("abc", 3);
        e.plain(Key.DOWN);
        e.release(false, 3, 3);
        assertEquals(Direction.DOWN, e.armed());
        assertMove(e.mod(Key.HOME, ON, OFF, OFF, OFF), 0, OFF);
        assertNull(e.armed());
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);
        Editor empty = new Editor("", 0);
        assertMove(empty.mod(Key.UP, ON, OFF, OFF, OFF), 0, OFF);
        assertFalse(empty.policy.isHistoryBrowsing());
    }

    // ===== Alt / Meta：交回快捷键系统 =====

    @Test public void altOrMetaCombinationsAreHandedBackToTheShortcutSystem() {
        Editor e = new Editor("ab\ncd", 3);
        boolean[][] modifiers = {{OFF, OFF, ON, OFF}, {OFF, OFF, OFF, ON}, {ON, OFF, ON, OFF}, {ON, ON, ON, OFF}, {ON, ON, OFF, ON}};
        for (Key key : new Key[]{Key.UP, Key.DOWN, Key.HOME, Key.END})
            for (boolean[] m : modifiers)
                assertAction(key + " " + java.util.Arrays.toString(m), e.press(key, m[0], m[1], m[2], m[3], ON, ON),
                        Action.PASS_NATIVE);
        assertEquals(3, e.caret);
        Editor empty = new Editor("", 0);
        assertAction("Alt+上 在空输入上也不翻历史", empty.press(Key.UP, OFF, OFF, ON, OFF, ON, OFF), Action.PASS_NATIVE);
        assertAction(empty.press(Key.DOWN, OFF, OFF, OFF, ON, ON, ON), Action.PASS_NATIVE);
    }

    // ===== 组合中、弹层打开：不进策略 =====

    @Test public void composingHandsEveryNavigationKeyBackToTheInputMethod() {
        Editor e = new Editor("ab\ncd", 3);
        e.composing = true;
        for (Key key : new Key[]{Key.UP, Key.DOWN, Key.HOME, Key.END}) {
            assertAction(key + " 普通按", e.press(key, OFF, OFF, OFF, OFF, ON, ON), Action.PASS_NATIVE);
            assertAction(key + " Shift", e.press(key, OFF, ON, OFF, OFF, ON, ON), Action.PASS_NATIVE);
            assertAction(key + " Ctrl", e.press(key, ON, OFF, OFF, OFF, ON, ON), Action.PASS_NATIVE);
        }
        assertEquals(3, e.caret);
        assertEquals(3, e.anchor);
        Editor empty = new Editor("", 0);
        empty.composing = true;
        assertAction("空输入也不翻历史", empty.press(Key.UP, OFF, OFF, OFF, OFF, ON, OFF), Action.PASS_NATIVE);
        assertAction(empty.press(Key.DOWN, OFF, OFF, OFF, OFF, ON, ON), Action.PASS_NATIVE);
        assertFalse(empty.policy.isHistoryBrowsing());
    }

    @Test public void popupShowingNeverEntersTheStrategy() {
        Editor e = new Editor("ab\ncd", 3);
        e.popup = true;
        for (Key key : new Key[]{Key.UP, Key.DOWN, Key.HOME, Key.END}) {
            assertAction(key + " 普通按", e.press(key, OFF, OFF, OFF, OFF, ON, ON), Action.PASS_NATIVE);
            assertAction(key + " Ctrl", e.press(key, ON, OFF, OFF, OFF, ON, ON), Action.PASS_NATIVE);
        }
        Editor empty = new Editor("", 0);
        empty.popup = true;
        assertAction(empty.press(Key.UP, OFF, OFF, OFF, OFF, ON, OFF), Action.PASS_NATIVE);
        assertAction(empty.press(Key.DOWN, OFF, OFF, OFF, OFF, ON, ON), Action.PASS_NATIVE);
    }

    @Test public void passThroughCasesLeaveTheArmedStateAlone() {
        Editor e = new Editor("abc", 3);
        e.plain(Key.DOWN);
        e.release(false, 3, 3);
        assertEquals(Direction.DOWN, e.armed());
        e.composing = true;
        e.press(Key.UP, OFF, OFF, OFF, OFF, ON, OFF);
        e.press(Key.HOME, ON, OFF, OFF, OFF, ON, OFF);
        assertEquals(Direction.DOWN, e.armed());
        e.composing = false;
        e.popup = true;
        e.press(Key.UP, OFF, OFF, OFF, OFF, ON, OFF);
        assertEquals(Direction.DOWN, e.armed());
        e.popup = false;
        e.press(Key.UP, OFF, OFF, ON, OFF, ON, OFF);                  // Alt+上
        assertEquals(Direction.DOWN, e.armed());
        assertMove(e.plain(Key.DOWN), 3, OFF);
    }

    // ===== 其它键与各种重置 =====

    @Test public void otherKeysClearArmingButKeepHistoryBrowsing() {
        Editor e = new Editor("abc", 3);
        e.plain(Key.DOWN);
        e.release(false, 3, 3);
        e.policy.enterHistory("abc");
        assertAction(e.press(Key.OTHER, OFF, OFF, OFF, OFF, ON, ON), Action.PASS_NATIVE);
        assertNull(e.armed());
        assertTrue(e.policy.isHistoryBrowsing());
        e.policy.onOtherKey();
        assertTrue(e.policy.isHistoryBrowsing());
    }

    @Test public void resetClearsArmingAndHistoryBrowsing() {
        Editor e = new Editor("abc", 3);
        e.plain(Key.DOWN);
        e.release(false, 3, 3);
        e.policy.enterHistory("abc");
        e.policy.reset();
        assertNull(e.armed());
        assertFalse(e.policy.isHistoryBrowsing());
        e.policy.reset();                                             // 重复调用无害
        assertFalse(e.policy.isHistoryBrowsing());
    }

    @Test public void textChangeClearsArming() {
        Editor e = new Editor("abc", 3);
        e.plain(Key.DOWN);
        e.release(false, 3, 3);
        e.policy.onTextChanged("abcd");
        assertNull(e.armed());
        assertAction(e.press(Key.DOWN, OFF, OFF, OFF, OFF, ON, OFF), Action.PASS_NATIVE);
    }

    @Test public void manualEditExitsHistoryBrowsingAndArrowsEditAgain() {
        Editor e = new Editor("", 0);
        assertAction(e.plain(Key.UP), Action.HISTORY_PREVIOUS);
        e.policy.enterHistory("上一条");
        e.text = "上一条";
        e.caret = e.anchor = 3;
        e.policy.onTextChanged(e.text);                               // 换成历史条目的那次替换不算手动改动
        assertTrue(e.policy.isHistoryBrowsing());
        assertAction(e.press(Key.UP, OFF, OFF, OFF, OFF, ON, ON), Action.HISTORY_PREVIOUS);
        e.policy.enterHistory("更早一条");
        e.text = "更早一条";
        e.caret = e.anchor = 4;
        e.policy.onTextChanged(e.text);
        assertTrue(e.policy.isHistoryBrowsing());
        e.text = "更早一条加字";
        e.caret = e.anchor = 6;
        e.policy.onTextChanged(e.text);                               // 手动改了：非空又不等于正在显示的那条
        assertFalse(e.policy.isHistoryBrowsing());
        assertAction(e.plain(Key.UP), Action.PASS_NATIVE);            // 之后按第 2 条：只编辑
        assertAction(e.plain(Key.DOWN), Action.PASS_NATIVE);
    }

    @Test public void clearingTheTextWhileBrowsingKeepsBrowsing() {
        Editor e = new Editor("", 0);
        e.plain(Key.UP);
        e.policy.enterHistory("上一条");
        e.policy.onTextChanged("");
        assertTrue(e.policy.isHistoryBrowsing());
        assertAction(e.press(Key.UP, OFF, OFF, OFF, OFF, ON, ON), Action.HISTORY_PREVIOUS);
        assertAction(e.press(Key.DOWN, OFF, OFF, OFF, OFF, OFF, ON), Action.HISTORY_NEXT);
    }

    @Test public void exitingHistoryMakesDownASilentNoOpAgain() {
        Editor e = new Editor("", 0);
        e.plain(Key.UP);
        e.policy.enterHistory("上一条");
        e.policy.exitHistory();
        assertFalse(e.policy.isHistoryBrowsing());
        assertAction(e.press(Key.DOWN, OFF, OFF, OFF, OFF, ON, OFF), Action.CONSUME_NOOP);
        assertAction(e.press(Key.UP, OFF, OFF, OFF, OFF, ON, OFF), Action.HISTORY_PREVIOUS);
    }

    @Test public void editingBackToTheShownEntryDoesNotResumeBrowsing() {
        Editor e = new Editor("", 0);
        e.plain(Key.UP);
        e.policy.enterHistory("上一条");
        e.policy.onTextChanged("上一条加字");
        assertFalse(e.policy.isHistoryBrowsing());
        e.policy.onTextChanged("上一条");                             // 又改回上一条的样子：已经退出，不再当浏览
        assertFalse(e.policy.isHistoryBrowsing());
    }

    // ===== 纯函数与实例一致 =====

    @Test public void pureEvaluationMatchesTheStatefulInstance() {
        Editor e = new Editor("abc", 3);
        Decision viaInstance = e.plain(Key.DOWN);
        Decision pure = InputNavPolicy.evaluate(Key.DOWN, OFF, OFF, OFF, OFF, "abc", 3, 3, false, false, false,
                false, ON, OFF, null, -1);
        assertEquals(viaInstance, pure);
        e.release(false, 3, 3);
        Decision armed = e.plain(Key.DOWN);
        assertEquals(new Decision(Action.MOVE_CARET, 3, false, 3), armed);
        assertEquals(armed, InputNavPolicy.evaluate(Key.DOWN, OFF, OFF, OFF, OFF, "abc", 3, 3, false, false, false,
                false, ON, OFF, Direction.DOWN, 3));
        assertEquals("方向不对的待机不算数", pure, InputNavPolicy.evaluate(Key.DOWN, OFF, OFF, OFF, OFF, "abc", 3, 3,
                false, false, false, false, ON, OFF, Direction.UP, 3));
        assertEquals("待机位置对不上不算数", pure, InputNavPolicy.evaluate(Key.DOWN, OFF, OFF, OFF, OFF, "abc", 3, 3,
                false, false, false, false, ON, OFF, Direction.DOWN, 2));
    }

    @Test public void decisionsAreImmutableEqualValues() {
        Decision a = new Decision(Action.MOVE_CARET, 4, true, 1);
        assertEquals(a, new Decision(Action.MOVE_CARET, 4, true, 1));
        assertEquals(a.hashCode(), new Decision(Action.MOVE_CARET, 4, true, 1).hashCode());
        assertNotEquals(a, new Decision(Action.MOVE_CARET, 4, true, 2));
        assertNotEquals(a, new Decision(Action.MOVE_CARET, 4, false, 1));
        assertTrue(a.toString().contains("MOVE_CARET"));
        for (Action action : Action.values())
            assertEquals(action, new Decision(action, 0, false, 0).action);
    }

    // ===== 辅助 =====

    private static boolean insideCrlf(String text, int position) {
        return position > 0 && position < text.length()
                && text.charAt(position - 1) == '\r' && text.charAt(position) == '\n';
    }

    private static String describe(String text) {
        return text.replace("\r", "CR").replace("\n", "LF");
    }

    /** 每个光标位置下的逻辑行首 / 行尾（纯函数与按键裁定两条路都核一遍） */
    private static void assertLineBounds(String text, int[] home, int[] end) {
        assertEquals(describe(text), text.length() + 1, home.length);
        assertEquals(describe(text), text.length() + 1, end.length);
        for (int caret = 0; caret <= text.length(); caret++) {
            String at = describe(text) + " caret=" + caret;
            assertEquals(at, home[caret], InputNavPolicy.lineStart(text, caret));
            assertEquals(at, end[caret], InputNavPolicy.lineEnd(text, caret));
            Editor e = new Editor(text, caret);
            assertMove(at + " Home", e.mod(Key.HOME, OFF, OFF, OFF, OFF), home[caret], OFF);
            e.caret = e.anchor = caret;
            assertMove(at + " End", e.mod(Key.END, OFF, OFF, OFF, OFF), end[caret], OFF);
        }
    }
}
