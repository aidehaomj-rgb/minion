package com.minion.core.p2;

/** 声明式批次扩展的确定性失败（带机器可分类 code，便于 onError / 宿主核对，绝不用于自动重放非幂等步骤）。 */
public final class BatchStepException extends RuntimeException {
    public final String code;

    public BatchStepException(String code, String message) {
        super(message);
        this.code = code == null ? "BATCH_EXTENSION_ERROR" : code;
    }
}
