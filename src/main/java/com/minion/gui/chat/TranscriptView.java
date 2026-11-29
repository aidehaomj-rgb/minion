package com.minion.gui.chat;

import com.minion.core.config.Config;
import com.minion.gui.session.SessionHandle;
import javafx.scene.control.ContextMenu;

import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;

/**
 * 对话区的公共接口：{@link ChatView}（classic，控制台式消息区）与 {@link FlowChatView}（flow，新对话界面）
 * 各实现一份，主窗口只依赖这个接口。按配置 {@code ui.chat.mode} 选择，默认 flow。
 */
public interface TranscriptView {
    /** 本视图的场景图节点（放进聊天滚动区） */
    javafx.scene.Node node();

    /** 本视图绑定的会话句柄 */
    SessionHandle handle();

    /** 绑定/解绑事件流：active=true 增量重放 + 直通；false 只入缓冲 */
    void bind(boolean active);

    /** 切走前记滚动位置 / 切回恢复 */
    void rememberVvalue(double v);

    double savedVvalue();

    void setFileLinkHandler(Consumer<String> handler, Function<String, ContextMenu> menu);

    void setOpenArtifactArchive(Runnable open);

    /** 用户消息到达时请求滚动到底（主窗口注入） */
    void setScrollBottomRequest(Runnable r);

    /** 头部块被截断时的回调（参数 = 被删高度合计，像素，供视口补偿） */
    void setTrimListener(DoubleConsumer listener);

    /** 系统行（错误横幅等） */
    void appendSystemLine(String text);

    /** Load the page containing matching visible text and move the viewport there when possible. */
    default boolean focusText(String text) { return false; }

    /** 清空并回收视图（仅删除会话的回收路径调用） */
    void clear();

    /** 交付物卡上的三个操作（参数是文件的绝对路径）：右侧预览 / 外部打开 / 定位文件夹。classic 没有卡片，忽略 */
    default void setDeliverableActions(Consumer<String> preview, Consumer<String> open, Consumer<String> reveal) { }

    /** 本轮文件变更的取数（路线图 T08）：在后台线程取，完成后在 FX 线程回调；取不到就不回调 */
    interface TurnChangesLoader {
        void load(SessionHandle h, long sinceMillis, long untilMillis,
                  Consumer<java.util.List<com.minion.core.checkpoint.TurnChanges.FileChange>> done);
    }

    /** 回复下方的“本轮变更”折叠条：取数方式与点开一行时的回调。classic 没有折叠条，忽略 */
    default void setTurnChanges(TurnChangesLoader loader, Consumer<com.minion.core.checkpoint.TurnChanges.FileChange> opener) { }

    /** 折叠一条工具输出（路线图 T17，参数是工具调用 id）：时间轴里右键已返回的工具行。classic 忽略 */
    default void setPruneAction(Consumer<String> action) { }

    /** 对话界面样式：flow=新对话界面；classic=原控制台式消息区 */
    String FLOW = "flow";
    String CLASSIC = "classic";

    static boolean isFlow(Config config) {
        String mode = config == null ? FLOW : config.get("ui.chat.mode", FLOW);
        return !CLASSIC.equalsIgnoreCase(mode == null ? "" : mode.trim());
    }

    static TranscriptView forSession(SessionHandle h, Config config) {
        return isFlow(config) ? FlowChatView.forSession(h) : ChatView.forSession(h);
    }
}
