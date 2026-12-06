package com.minion.core.cli;

import com.minion.core.agent.Session;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.PathIdentity;

import java.io.IOException;
import java.nio.file.Path;

/** Workspace-local durable sessions for -p and SDK duplex processes. */
final class HeadlessSessions {
    private HeadlessSessions() { }

    static SessionStore store(Path workDir) {
        Path root = PathIdentity.canonicalOrNormalized(workDir);
        return new SessionStore(root.resolve(".minion").resolve("headless-sessions"));
    }

    /** Selection is exact and side-effect free: callers can fail before resolving/connecting a model. */
    static Session resume(SessionStore store, Path workDir, String requestedId) throws IOException {
        Session session;
        if (requestedId == null) {
            session = store.latest();
            if (session == null) throw new IOException("当前工作区没有可续跑的 headless 会话；-c 未发起模型请求");
        } else {
            if (requestedId.trim().isEmpty()) throw new IOException("--resume 的会话 ID 不能为空");
            session = store.load(requestedId.trim());
        }
        if (session.workDir == null || !PathIdentity.same(PathIdentity.canonicalOrNormalized(workDir),
                PathIdentity.canonicalOrNormalized(java.nio.file.Paths.get(session.workDir))))
            throw new IOException("会话 " + session.id + " 不属于当前工作区，已拒绝跨项目续跑");
        return session;
    }
}
