package com.minion.core.llm;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** {@link LlmClient#quickComplete} 的默认实现：在独立线程里限时等待 completeChat，到点即放弃。
 *  它只保证“不超时”，不保证 max_tokens 与思考开关——这两项只有真实网络实现能按次控制。 */
final class QuickComplete {
    private QuickComplete() { }

    private static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "minion-quick-complete");
        t.setDaemon(true);
        return t;
    });

    static String bounded(LlmClient client, List<Message> messages, String systemPrompt,
                          int maxTokens, long timeoutMillis) throws LlmException {
        Future<String> future = POOL.submit(() -> client.completeChat(messages, systemPrompt));
        try {
            return future.get(Math.max(1, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new LlmException(LlmException.Type.TIMEOUT, "预算化短问答超时（" + timeoutMillis + " 毫秒，已放弃）", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new LlmException(LlmException.Type.TIMEOUT, "预算化短问答被中断", false);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof LlmException) throw (LlmException) cause;
            throw new LlmException(LlmException.Type.OTHER, "预算化短问答失败: " + cause.getMessage(), false);
        }
    }
}
