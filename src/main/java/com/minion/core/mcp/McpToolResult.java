package com.minion.core.mcp;

import com.google.gson.JsonObject;
import com.minion.core.llm.ImagePart;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一次 tools/call 的结构化结果（2026-12-07 W10）：content 里的文本拼成一段；图片内容块单独拿出来
 * （base64，透传给视觉模型，不再把一大串 base64 当正文塞给模型）；structuredContent（2025-06-18）原样保留。
 */
public final class McpToolResult {

    /** 文本内容拼接（text 块原样、其它非图片块转 JSON 文本）；只有图片时是空串 */
    public final String text;
    /** 图片内容块，最多 {@link ImagePart#MAX_IMAGES} 张、单张不超过 {@link ImagePart#MAX_FILE_BYTES}；没有 = 空表 */
    public final List<ImagePart> images;
    /** 没能透传的图片数（超出张数或大小上限），会写进文本提示模型 */
    public final int imagesDropped;
    /** 工具返回里的 structuredContent（对象）；没有 = null */
    public final JsonObject structuredContent;

    private McpToolResult(String text, List<ImagePart> images, int imagesDropped, JsonObject structuredContent) {
        this.text = text == null ? "" : text;
        this.images = Collections.unmodifiableList(new ArrayList<ImagePart>(images));
        this.imagesDropped = imagesDropped;
        this.structuredContent = structuredContent;
    }

    public static McpToolResult text(String text) {
        return new McpToolResult(text, Collections.<ImagePart>emptyList(), 0, null);
    }

    static McpToolResult of(String text, List<ImagePart> images, int imagesDropped, JsonObject structuredContent) {
        return new McpToolResult(text, images, imagesDropped, structuredContent);
    }

    public boolean hasImages() { return !images.isEmpty(); }
}
