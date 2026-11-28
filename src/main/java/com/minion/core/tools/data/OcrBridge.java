package com.minion.core.tools.data;

import com.minion.core.tools.ToolResult;

import java.nio.file.Path;

/** 路线图 T20 / 三批 C1：把包私有的本地 OCR 能力开放给桌面工具（Screen 的 ocr 动作）。机械可见性，DocumentTool 的调用点不动。 */
public final class OcrBridge {
    private OcrBridge() { }

    /** 对一张 PNG 跑 tesseract，返回原始 TSV（level=5 的行是词框：left/top/width/height/text）。失败文案与文档 OCR 一致。 */
    public static ToolResult tsv(String exe, String language, Path png, int psm) {
        return LocalOcr.tsv(exe, language, png, psm);
    }
}
