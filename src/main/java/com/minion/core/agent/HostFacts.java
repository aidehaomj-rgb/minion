package com.minion.core.agent;

import com.google.gson.JsonObject;

/** 宿主采集的事实与子 Agent 正文保持结构隔离。 */
public final class HostFacts {
    private HostFacts() { }
    public static String append(String result, JsonObject facts) {
        if (facts == null || facts.entrySet().isEmpty()) return result;
        return (result == null ? "" : result) + "\n【宿主事实（非子Agent自报，仍需结合任务验收）】\n" + facts.toString();
    }
}
