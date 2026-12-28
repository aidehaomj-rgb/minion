package com.minion.core.ui.input;

/**
 * 输入框方向键、Home / End 的导航策略（2.4.44 M1）：纯 Java，不依赖 JavaFX。
 * 不猜软折行的宽度，只比较一次按键按下和释放时的光标位置；Home / End 的行边界是纯函数。
 */
public final class InputNavPolicy {

    public enum Key { UP, DOWN, HOME, END, OTHER }

    /** 待机的那个视觉边界 */
    public enum Direction { UP, DOWN }

    public enum Action { PASS_NATIVE, MOVE_CARET, HISTORY_PREVIOUS, HISTORY_NEXT, CONSUME_NOOP }

    /** 一次按键的裁定：targetCaret 只在 MOVE_CARET 时有意义（其余为 -1），anchor 是夹到全文范围内的锚点 */
    public static final class Decision {
        public final Action action;
        public final int targetCaret;
        public final boolean extendSelection;
        public final int anchor;

        public Decision(Action action, int targetCaret, boolean extendSelection, int anchor) {
            this.action = action;
            this.targetCaret = targetCaret;
            this.extendSelection = extendSelection;
            this.anchor = anchor;
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Decision)) return false;
            Decision that = (Decision) other;
            return action == that.action && targetCaret == that.targetCaret
                    && extendSelection == that.extendSelection && anchor == that.anchor;
        }

        @Override public int hashCode() {
            int result = action.hashCode();
            result = 31 * result + targetCaret;
            result = 31 * result + (extendSelection ? 1231 : 1237);
            return 31 * result + anchor;
        }

        @Override public String toString() {
            return action + (action == Action.MOVE_CARET ? "(target=" + targetCaret + ", anchor=" + anchor
                    + (extendSelection ? ", extend)" : ")") : "");
        }
    }

    private static final Decision PASS = new Decision(Action.PASS_NATIVE, -1, false, -1);
    private static final Decision NOOP = new Decision(Action.CONSUME_NOOP, -1, false, -1);
    private static final Decision PREVIOUS = new Decision(Action.HISTORY_PREVIOUS, -1, false, -1);
    private static final Decision NEXT = new Decision(Action.HISTORY_NEXT, -1, false, -1);

    private Direction armedDirection;
    private int armedCaret = -1;
    private boolean historyBrowsing;
    private String historyShown;

    /** 按当前状态裁定一次按键，并推进状态（待机的置位与清除、方向切换） */
    public Decision decide(Key key, boolean ctrl, boolean shift, boolean alt, boolean meta,
            String text, int caret, int anchor, boolean hasChips, boolean popupShowing, boolean composing,
            boolean historyCanPrevious, boolean historyCanNext) {
        Decision decision = evaluate(key, ctrl, shift, alt, meta, text, caret, anchor, hasChips, popupShowing,
                composing, historyBrowsing, historyCanPrevious, historyCanNext, armedDirection, armedCaret);
        if (decision.action == Action.PASS_NATIVE) {
            if (composing || popupShowing || alt || meta) return decision;                     // 没进策略，状态不动
            if (key != Key.UP && key != Key.DOWN) armedDirection = null;                       // 按了别的键
            else if (armedDirection != null && armedDirection != directionOf(key)) armedDirection = null;   // 换了方向
        } else {
            armedDirection = null;
        }
        return decision;
    }

    /** 纯函数：只看给出的输入和待机状态，不改任何东西 */
    public static Decision evaluate(Key key, boolean ctrl, boolean shift, boolean alt, boolean meta,
            String text, int caret, int anchor, boolean hasChips, boolean popupShowing, boolean composing,
            boolean historyBrowsing, boolean historyCanPrevious, boolean historyCanNext,
            Direction armedDirection, int armedCaret) {
        boolean navigationKey = key == Key.UP || key == Key.DOWN || key == Key.HOME || key == Key.END;
        if (!navigationKey || composing || popupShowing || alt || meta) return PASS;
        int length = text == null ? 0 : text.length();
        int safeCaret = clamp(caret, length);
        int safeAnchor = clamp(anchor, length);
        if (key == Key.HOME && !ctrl) return new Decision(Action.MOVE_CARET, lineStart(text, safeCaret), shift, safeAnchor);
        if (key == Key.END && !ctrl) return new Decision(Action.MOVE_CARET, lineEnd(text, safeCaret), shift, safeAnchor);
        if (ctrl) return new Decision(Action.MOVE_CARET, key == Key.UP || key == Key.HOME ? 0 : length, shift, safeAnchor);
        if (historyBrowsing || (length == 0 && !hasChips)) {
            if (key == Key.UP) return historyCanPrevious ? PREVIOUS : NOOP;
            return historyCanNext ? NEXT : NOOP;
        }
        if (armedDirection == directionOf(key) && armedCaret == safeCaret)
            return new Decision(Action.MOVE_CARET, key == Key.UP ? 0 : length, shift, safeAnchor);
        return PASS;
    }

    /** 放行给原生的那次按键释放了：光标和按下时一样 = 已经在视觉边界，对这个方向待机；动了就清除 */
    public void onRelease(boolean isUp, int keyDownCaret, int currentCaret) {
        if (keyDownCaret == currentCaret) {
            armedDirection = isUp ? Direction.UP : Direction.DOWN;
            armedCaret = currentCaret;
        } else {
            armedDirection = null;
        }
    }

    /** 文本变了：待机作废；浏览历史时手动改了正文（非空又不等于正在显示的那条）就退出浏览 */
    public void onTextChanged(String text) {
        armedDirection = null;
        if (historyBrowsing && text != null && !text.isEmpty() && !text.equals(historyShown)) exitHistory();
    }

    /** 按了别的键：待机作废，历史浏览不受影响 */
    public void onOtherKey() {
        armedDirection = null;
    }

    /** 全部归零：待机、历史浏览 */
    public void reset() {
        armedDirection = null;
        exitHistory();
    }

    /** 进入历史浏览，或翻到另一条；shown 是即将显示的那条正文，这次替换不算手动改动 */
    public void enterHistory(String shown) {
        historyBrowsing = true;
        historyShown = shown;
        armedDirection = null;
    }

    public void exitHistory() {
        historyBrowsing = false;
        historyShown = null;
    }

    public boolean isHistoryBrowsing() { return historyBrowsing; }

    /** 正在待机的方向；没有待机为 null */
    public Direction armedDirection() { return armedDirection; }

    public static int clamp(int position, int length) {
        if (position < 0) return 0;
        return position > length ? length : position;
    }

    /** 逻辑行首：换行按 \n、\r\n、\r 算；光标落在 \r 与 \n 之间时归它前面那一行 */
    public static int lineStart(String text, int caret) {
        if (text == null || text.isEmpty()) return 0;
        int position = beforeLineBreak(text, clamp(caret, text.length()));
        int i = position - 1;
        while (i >= 0 && !isLineBreak(text.charAt(i))) i--;
        return i + 1;
    }

    /** 逻辑行尾：停在换行符之前，\r\n 不会被拆开 */
    public static int lineEnd(String text, int caret) {
        if (text == null || text.isEmpty()) return 0;
        int position = beforeLineBreak(text, clamp(caret, text.length()));
        int i = position;
        while (i < text.length() && !isLineBreak(text.charAt(i))) i++;
        return i;
    }

    private static int beforeLineBreak(String text, int position) {
        boolean insideCrlf = position > 0 && position < text.length()
                && text.charAt(position - 1) == '\r' && text.charAt(position) == '\n';
        return insideCrlf ? position - 1 : position;
    }

    private static boolean isLineBreak(char c) { return c == '\n' || c == '\r'; }

    private static Direction directionOf(Key key) { return key == Key.UP ? Direction.UP : Direction.DOWN; }
}
