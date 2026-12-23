package com.minion.core.tools.mcp.trust;

/** 一次 MCP 信任裁决结果：readOnly 与 parallelSafe 两个能力位互相独立，且都不改变审批要求。 */
public final class McpTrustDecision {
    public final boolean readOnly;
    public final boolean parallelSafe;
    public final String reason;
    public final String schemaSha256;

    public McpTrustDecision(boolean readOnly, boolean parallelSafe, String reason, String schemaSha256) {
        this.readOnly = readOnly;
        this.parallelSafe = parallelSafe;
        this.reason = reason == null ? "" : reason;
        this.schemaSha256 = schemaSha256 == null ? "" : schemaSha256;
    }
}
