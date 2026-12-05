package com.minion.core.agent;

import com.google.gson.JsonObject;

/**
 * 一轮模型响应里的多个工具调用执行完的观测（Win7 内网适配开发文档 T3）。单调用的批次不发。
 * {@code widestWave > 1} 是“只读工具真的并行执行过”的证据；{@code maxParallelReads} 是这一批之后生效的调度上限，
 * 批量协议验证通过时会比本批的执行方式更宽（试用批次先串行执行、验证完整后再并行）。
 */
public final class ToolBatchObservation {
    public final int calls;
    /** 调度计划里最宽的一波：同一波里的只读调用并发执行 */
    public final int widestWave;
    public final boolean allOk;
    public final int maxParallelReads;

    public ToolBatchObservation(int calls, int widestWave, boolean allOk, int maxParallelReads) {
        this.calls = calls;
        this.widestWave = widestWave;
        this.allOk = allOk;
        this.maxParallelReads = maxParallelReads;
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("calls", calls);
        o.addProperty("widest_wave", widestWave);
        o.addProperty("all_ok", allOk);
        o.addProperty("max_parallel_reads", maxParallelReads);
        return o;
    }
}
