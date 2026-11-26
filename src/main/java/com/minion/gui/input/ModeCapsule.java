package com.minion.gui.input;

import javafx.event.ActionEvent;
import javafx.event.EventHandler;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.HBox;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 指挥舱的三态模式胶囊（路线图 T11）：对话 | 规划 | 自动执行。
 * 只是既有状态的统一入口——哪一段亮着由 {@link DockModes#of} 决定，点了哪一段由宿主执行；
 * 胶囊自己不保存任何模式。
 */
public final class ModeCapsule extends HBox {

    private final Map<DockModes.Mode, ToggleButton> segments = new EnumMap<DockModes.Mode, ToggleButton>(DockModes.Mode.class);
    private Consumer<DockModes.Mode> action;
    /** 程序刷新高亮期间为 true：此时触发的事件不是用户点的 */
    private boolean refreshing;

    public ModeCapsule() {
        getStyleClass().add("dock-mode");
        ToggleGroup group = new ToggleGroup();
        DockModes.Mode[] modes = DockModes.Mode.values();
        for (int i = 0; i < modes.length; i++) {
            final DockModes.Mode mode = modes[i];
            ToggleButton button = new ToggleButton(mode.label);
            button.getStyleClass().add("dock-mode-segment");
            if (i == 0) button.getStyleClass().add("dock-mode-first");
            if (i == modes.length - 1) button.getStyleClass().add("dock-mode-last");
            button.setToggleGroup(group);
            button.setUserData(mode);
            button.setOnAction(new EventHandler<ActionEvent>() {
                @Override public void handle(ActionEvent event) {
                    if (refreshing || action == null) return;
                    action.accept(mode);
                }
            });
            segments.put(mode, button);
            getChildren().add(button);
        }
    }

    public void setAction(Consumer<DockModes.Mode> action) { this.action = action; }

    /** 让某一段高亮（宿主在状态变化后调用；用户点选后也经宿主回到这里） */
    public void show(DockModes.Mode mode) {
        refreshing = true;
        try {
            for (Map.Entry<DockModes.Mode, ToggleButton> entry : segments.entrySet())
                entry.getValue().setSelected(entry.getKey() == mode);
        } finally {
            refreshing = false;
        }
    }

    /** 当前高亮的段；一段都没亮时返回 null */
    DockModes.Mode selected() {
        for (Map.Entry<DockModes.Mode, ToggleButton> entry : segments.entrySet())
            if (entry.getValue().isSelected()) return entry.getKey();
        return null;
    }

    ToggleButton segment(DockModes.Mode mode) { return segments.get(mode); }
}
