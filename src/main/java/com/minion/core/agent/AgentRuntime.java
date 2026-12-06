package com.minion.core.agent;

import com.minion.core.llm.LlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;

/** Fresh child connection and independent cwd; factory is provided by the session manager. */
public final class AgentRuntime implements AutoCloseable {
    public final LlmClient client;
    public final String model;
    public final int maxContext;
    public final double threshold;
    public final int outputReserveTokens;
    public final int stableContextTokens;
    public final ToolRegistry tools;
    public final Workspace workspace;
    public final boolean owned;
    private Runnable closeAction;
    public AgentRuntime(LlmClient client,String model,int max,double threshold,ToolRegistry tools,Workspace workspace,boolean owned) {
        this(client,model,max,threshold,8192,tools,workspace,owned);
    }
    public AgentRuntime(LlmClient client,String model,int max,double threshold,int outputReserveTokens,ToolRegistry tools,Workspace workspace,boolean owned) {
        this(client,model,max,threshold,outputReserveTokens,0,tools,workspace,owned);
    }
    public AgentRuntime(LlmClient client,String model,int max,double threshold,int outputReserveTokens,int stableContextTokens,ToolRegistry tools,Workspace workspace,boolean owned) {
        this.client=client; this.model=model; maxContext=max; this.threshold=threshold; this.tools=tools; this.workspace=workspace; this.owned=owned;
        this.outputReserveTokens=outputReserveTokens;
        this.stableContextTokens=stableContextTokens;
    }
    public AgentRuntime onClose(Runnable action) {
        this.closeAction = action;
        return this;
    }
    public void close() {
        try {
            if (owned) client.close();
        } finally {
            Runnable action = closeAction;
            closeAction = null;
            if (action != null) action.run();
        }
    }
}
