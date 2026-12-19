package com.minion.core.tools.computeruse;

import com.minion.core.diagnostics.DiagnosticLog;

/** 剪贴板粘贴编排：先安全保存原文本并排除非文本内容 → 写入新文本 → 粘贴 → 延迟缓冲 → 恢复。
 *  保存失败或剪贴板含非文本内容时，在写入和粘贴前失败关闭。
 *  Robot Ctrl+V 是异步投递，立即写回会让目标读到旧剪贴板，故恢复前必须缓冲（默认 120ms）。
 *  恢复失败只记 DiagnosticLog；新文本写入前的安全保存失败会取消粘贴。 */
final class ClipboardPaste {
    private ClipboardPaste() {}

    interface Delay { void ms(int millis); }

    static void pastePreserving(ClipboardAccess clipboard, String text, Runnable paste, Delay delay, int restoreDelayMs) {
        String saved;
        try {
            saved = clipboard.readText();
            if (saved == null && clipboard.hasNonTextContent())
                throw new IllegalStateException("剪贴板含图片、文件或其他非文本内容；为避免不可恢复地覆盖，已取消粘贴");
        } catch (Exception e) {
            throw new IllegalStateException("无法安全保存当前剪贴板，未执行粘贴: " + e.getMessage(), e);
        }
        clipboard.writeText(text);
        paste.run();
        if (saved != null) {
            delay.ms(restoreDelayMs);
            try {
                clipboard.writeText(saved);
            } catch (Exception e) {
                DiagnosticLog.warn("computeruse", "粘贴后恢复剪贴板失败: " + e.getMessage());
            }
        }
    }
}