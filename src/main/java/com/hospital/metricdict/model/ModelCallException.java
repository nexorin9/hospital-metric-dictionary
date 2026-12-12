package com.hospital.metricdict.model;

import com.hospital.metricdict.error.DictionaryException;

/**
 * 模型调用失败。继承统一异常以复用机器可读错误码，另带一个 {@link ModelFailureKind}
 * 让调用方能在界面与日志上把「超时 / 连不通 / 4xx / 5xx / 结构不合法」分开显示。
 *
 * <p>与 {@link DictionaryException} 的区别只在多一个 failure 字段——
 * 异常本身仍然是同一个体系，{@code errorCode()} 取值照旧稳定可断言。
 */
public class ModelCallException extends DictionaryException {

    private static final long serialVersionUID = 1L;

    private final ModelFailureKind failure;

    public ModelCallException(ModelFailureKind failure, String template, Object... args) {
        super(failure.errorCode(), template, args);
        this.failure = failure;
    }

    public ModelFailureKind failure() {
        return failure;
    }

    @Override
    public String toString() {
        return "ModelCallException[" + failure.name() + "/" + code() + "] " + getMessage();
    }
}