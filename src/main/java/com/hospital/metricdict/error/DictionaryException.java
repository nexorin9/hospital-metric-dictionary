package com.hospital.metricdict.error;

/**
 * 口径字典统一异常：模板化消息 + 末位 Throwable 提为 cause。
 *
 * <p>行为与参考实现的 FormattedRuntimeException 一致——如果变参中最后一个是
 * Throwable，则它被提取为 cause 而不是拼进消息里。
 *
 * <p><b>消息在构造时就脱敏</b>（见 {@link ErrorRedactor}）：这个异常会被 SSE 推给浏览器、
 * 会被 {@code @ExceptionHandler} 序列化成 JSON、会被 slf4j 打进日志，三条路都算「对外」。
 * 与其在三个出口各写一遍过滤，不如让 {@code getMessage()} 从生下来就是能直接发出去的。
 * cause 对象仍然完整保留，排障时靠 {@link #describeChain()} 看得到脱敏后的调用链。
 */
public class DictionaryException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final DictionaryErrorCode errorCode;

    public DictionaryException(DictionaryErrorCode errorCode, String template, Object... args) {
        super(format(template, args), extractCause(args));
        this.errorCode = errorCode;
    }

    public DictionaryException(DictionaryErrorCode errorCode) {
        this(errorCode, errorCode.defaultMessage());
    }

    private static String format(String template, Object[] args) {
        String raw;
        try {
            raw = (args == null || args.length == 0) ? template : String.format(template, args);
        } catch (RuntimeException e) {
            // 模板与变参不匹配时不能让它盖掉真正的业务错误；退回原模板仍然可读
            raw = template;
        }
        return ErrorRedactor.redact(raw);
    }

    private static Throwable extractCause(Object[] args) {
        if (args != null && args.length > 0) {
            Object last = args[args.length - 1];
            if (last instanceof Throwable) {
                return (Throwable) last;
            }
        }
        return null;
    }

    public DictionaryErrorCode errorCode() {
        return errorCode;
    }

    /** 机器可读错误码，供 SSE / JSON 响应与测试断言使用。 */
    public String code() {
        return errorCode.name();
    }

    /**
     * 脱敏后的异常链文本，可直接进日志。
     *
     * <p>不再用 {@code Arrays.toString(cause)}：那会把原始 cause 的 {@code toString()}
     * 原样带出来，JDBC 驱动的连接串口令、HTTP 客户端的 token 都在这里头。
     */
    public String describeChain() {
        return ErrorRedactor.describeChain(this, 6);
    }

    @Override
    public String toString() {
        return "DictionaryException[" + code() + "] " + getMessage()
                + (getCause() == null ? "" : " <- " + describeChain());
    }

    /** 供断言与自检：确认这条消息可以直接外发。 */
    public boolean messageLooksSensitive() {
        return ErrorRedactor.looksSensitive(getMessage());
    }
}
