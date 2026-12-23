package com.minion.core.mcp;

import com.google.gson.JsonObject;

/** MCP 服务器工具清单条目（tools/list 结果，映射为内部 Tool 的元数据） */
public class McpToolInfo {
    public String name;
    public String description;
    /** inputSchema（JSON Schema，MCP 标准），原样透传给内部 Tool.schema() */
    public JsonObject schema;
    public boolean readOnlyHint;
    /** MCP default is true when omitted: unknown external tools are destructive until proven otherwise. */
    public boolean destructiveHint = true;
    public boolean idempotentHint;
    /** 服务端在 tools/list 工具条目里显式给出的版本（多数服务器不给，为 null）；非协议强制字段 */
    public String version;

    public McpToolInfo() { }

    public McpToolInfo(String name, String description, JsonObject schema) {
        this(name,description,schema,false,true,false);
    }
    public McpToolInfo(String name,String description,JsonObject schema,
                       boolean readOnlyHint,boolean destructiveHint,boolean idempotentHint){
        this.name = name;
        this.description = description;
        this.schema = schema;
        this.readOnlyHint=readOnlyHint;
        this.destructiveHint=destructiveHint;
        this.idempotentHint=idempotentHint;
    }
}
