package com.minion.gui.chat;

/** 新对话界面里随模型块刷新的视图：模型块每次变动后调用一次（流式增量、工具返回、折叠状态变化）。 */
interface BlockView {
    void update();
}
