package com.minion.core.context;

/**
 * 项目记忆精排的两个数：{@link #RERANK_POOL}（候选池里排在最前面的词法结果条数）和 {@link #RERANK_KEEP}
 * （精排最后留下的条数上限），{@link MemoryRecallReranker} 与测试在用。
 *
 * <p>精排本身（候选池、整次墙钟超时、降级、任务级缓存和失败退避）2026-12-14（能力补齐 WP6）起在
 * {@link MemoryRecallReranker}。旧的「记忆文件头清单经 SideQuery 让小模型选路径」（{@code select}）
 * 2026-12-17（能力补齐 WP10）删掉了：它从 WP6 起在主代码里没有调用方，也不拿它做 rerank 的降级
 * （开发说明 WP10 第 3 条）。
 */
public final class MemoryRecall {

    /** W16 精排：词法召回先取这么多条排在候选池最前面（默认路径仍是 3 条）；补齐与请求见 {@link MemoryRecallReranker} */
    public static final int RERANK_POOL = 8;
    /** 精排最后留下的条数上限 */
    public static final int RERANK_KEEP = 3;

    private MemoryRecall() { }
}
