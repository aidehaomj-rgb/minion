package com.minion.core.p2.nativecua;

/**
 * 原生 helper 默认关闭网关：不启动任何外部进程，不修改桌面默认启动路径。
 * 只有显式设置 -Dminion.p2.nativeHelper.enabled=true 且注入测试 Peer 时才调用 Peer；
 * 生产未装配 Peer，即使误开系统属性也只返回 DISABLED，绝不回退拉起未知二进制。
 */
public final class NativeCuaHelperGateway {
    public static final String ENABLE_PROP = "minion.p2.nativeHelper.enabled";
    private final NativeCuaHelperContract.Peer peer;

    public NativeCuaHelperGateway(NativeCuaHelperContract.Peer peer) { this.peer = peer; }

    public boolean enabled() { return Boolean.getBoolean(ENABLE_PROP) && peer != null; }

    public NativeCuaHelperContract.Response invoke(NativeCuaHelperContract.Request request) {
        long t0 = System.nanoTime();
        if (!Boolean.getBoolean(ENABLE_PROP))
            return NativeCuaHelperContract.Response.of("DISABLED", "not_sent", "原生 C++ helper 原型开关默认关闭，未发送任何动作");
        if (peer == null)
            return NativeCuaHelperContract.Response.of("DISABLED", "not_sent", "未装配原生 helper Peer（默认不编译/不分发 C++ DLL）");
        String bad = request == null ? "请求为空" : request.validate();
        if (bad != null)
            return NativeCuaHelperContract.Response.of("INVALID_REQUEST", "not_sent", bad);
        NativeCuaHelperContract.Response r = peer.call(request);
        if (r == null) r = NativeCuaHelperContract.Response.of("TIMEOUT_UNKNOWN", "unknown", "Peer 无响应");
        r.elapsedMicros = (System.nanoTime() - t0) / 1000L;
        return r;
    }
}
