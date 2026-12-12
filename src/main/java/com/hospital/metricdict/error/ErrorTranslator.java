package com.hospital.metricdict.error;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLException;

/**
 * 把各集成客户端抛出的底层异常统一翻译成带错误码的 {@link DictionaryException}。
 *
 * <p><b>为什么不直接在客户端里 new DictionaryException(...)</b>：写回客户端已经这么干了，
 * 术语服务与导出头源也各干了一份，于是「超时」「连不上」「对方 500」「对方 4xx」这四种情况
 * 在三个地方分别映射到三套码。信息科看到 {@code DICT_SERVER_ERROR} 时没法判断是院内主数据挂了
 * 还是本院网络断了，运维也无从按码建告警。这里把映射收到一处，客户端只负责调 {@link #translate}。
 *
 * <p><b>为什么返回值而不是直接 throw</b>：写回失败在流程上是<b>可继续</b>的——口径留在
 * 「待确认」等重放，不能因为一次写回失败把整批映射判废。调用方需要拿到这个异常对象去构造
 * 失败结果，而不是让它顺着栈冒出去。
 *
 * <p>翻译遵循三条不变式：
 * <ol>
 *   <li>已是 {@link DictionaryException} 的原样返回码，不二次翻译（否则 SSE 推出去的错误码会变）；</li>
 *   <li>原始异常永远是 cause，不丢；</li>
 *   <li>对外消息只保留「哪个端点的哪一类失败」，不带 URL 明文与口令。</li>
 * </ol>
 */
public final class ErrorTranslator {

    private ErrorTranslator() {
    }

    /** 集成面枚举：把「从哪条接缝来」显式传进来，而不是靠猜异常类型。 */
    public enum Surface {
        /** 集成面 A：院内只读视图导出（JDBI/JDBC）。 */
        DB_EXPORT("院内只读视图"),
        /** 集成面 B：FHIR R4 术语服务（只读）。 */
        FHIR_TERMINOLOGY("FHIR 术语服务"),
        /** 集成面 C：院内主数据服务（写回）。 */
        DICT_WRITEBACK("院内主数据服务"),
        /** 模型网关（单一 OpenAI-compatible 协议）。 */
        MODEL("模型服务"),
        /** 口径表达式与规则引擎。 */
        RULE("口径规则引擎"),
        /** 请求体与参数解析。 */
        REQUEST("请求解析");

        private final String label;

        Surface(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * 统一入口：把任意 {@link Throwable} 翻译成带错误码的 {@link DictionaryException}。
     *
     * @param surface 异常来自哪条集成面；{@code null} 按 {@link Surface#REQUEST} 处理
     * @param raw     底层异常；{@code null} 视为无底层异常，仅返回错误码默认异常
     */
    public static DictionaryException translate(Surface surface, Throwable raw) {
        Surface s = surface == null ? Surface.REQUEST : surface;
        if (raw instanceof DictionaryException de) {
            return de;
        }
        DictionaryErrorCode code = classify(s, raw);
        return new DictionaryException(code, code.defaultMessage(), raw);
    }

    /** 便捷重载：只要底层异常。 */
    public static DictionaryException translate(Throwable raw) {
        return translate(Surface.REQUEST, raw);
    }

    /** 抛出式重载，用于本身就是致命路径的调用点。 */
    public static DictionaryException rethrow(Surface surface, Throwable raw) {
        throw translate(surface, raw);
    }

    /**
     * 错误码判定。抽成包可见的静态方法，便于测试直接对每一类底层异常断言期望错误码，
     * 不必绕 {@link #translate} 再拆回来。
     */
    static DictionaryErrorCode classify(Surface surface, Throwable raw) {
        if (raw == null) {
            return defaultCode(surface);
        }
        // 包装类一层层剥：HttpClient 习惯把 IOException 包进 CompletionException
        Throwable t = unwrap(raw);

        if (t instanceof SocketTimeoutException || t instanceof HttpTimeoutException) {
            return timeoutCode(surface);
        }
        if (t instanceof ConnectException || t instanceof UnknownHostException
                || t instanceof NoRouteToHostException) {
            return unreachableCode(surface);
        }
        if (t instanceof SQLException sql) {
            return sqlCode(surface, sql);
        }
        if (t instanceof JsonShapeFailure json) {
            return malformedCode(surface);
        }
        if (t instanceof IllegalStateException || t instanceof IllegalArgumentException
                || t instanceof NullPointerException || t instanceof UnsupportedOperationException
                || t instanceof ClassCastException || t instanceof ArithmeticException) {
            return ruleFailureCode(surface, t);
        }
        if (t instanceof IOException) {
            return unreachableCode(surface);
        }
        return defaultCode(surface);
    }

    /** 剥掉 CompletionException / ExecutionException 这类纯转发包装。 */
    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        int guard = 0;
        while (guard++ < 8 && cur != null) {
            Throwable cause = cur.getCause();
            boolean pureWrapper = cur instanceof java.util.concurrent.CompletionException
                    || cur instanceof java.util.concurrent.ExecutionException;
            if (!pureWrapper || cause == null || cause == cur) {
                return cur;
            }
            cur = cause;
        }
        return cur;
    }

    /** JSON 解析失败的窄接口：让翻译不直接依赖 Jackson 的异常类型。 */
    public interface JsonShapeFailure {
    }

    private static DictionaryErrorCode defaultCode(Surface surface) {
        return switch (surface) {
            case DB_EXPORT -> DictionaryErrorCode.DB_UNAVAILABLE;
            case FHIR_TERMINOLOGY -> DictionaryErrorCode.TERMS_RESPONSE_MALFORMED;
            case DICT_WRITEBACK -> DictionaryErrorCode.DICT_RESPONSE_MALFORMED;
            case MODEL -> DictionaryErrorCode.MODEL_SCHEMA_INVALID;
            case RULE -> DictionaryErrorCode.RULE_EVALUATION_FAILED;
            case REQUEST -> DictionaryErrorCode.INVALID_REQUEST;
        };
    }

    private static DictionaryErrorCode timeoutCode(Surface surface) {
        return switch (surface) {
            case DB_EXPORT -> DictionaryErrorCode.DB_UNAVAILABLE;
            case FHIR_TERMINOLOGY -> DictionaryErrorCode.TERMS_TIMEOUT;
            case DICT_WRITEBACK -> DictionaryErrorCode.DICT_UNREACHABLE;
            case MODEL -> DictionaryErrorCode.MODEL_TIMEOUT;
            case RULE, REQUEST -> DictionaryErrorCode.RULE_EVALUATION_FAILED;
        };
    }

    private static DictionaryErrorCode unreachableCode(Surface surface) {
        return switch (surface) {
            case DB_EXPORT -> DictionaryErrorCode.DB_CONNECT_FAILED;
            case FHIR_TERMINOLOGY -> DictionaryErrorCode.TERMS_UNREACHABLE;
            case DICT_WRITEBACK -> DictionaryErrorCode.DICT_UNREACHABLE;
            case MODEL -> DictionaryErrorCode.MODEL_CONNECTION_FAILED;
            case RULE, REQUEST -> DictionaryErrorCode.RULE_EVALUATION_FAILED;
        };
    }

    private static DictionaryErrorCode malformedCode(Surface surface) {
        return switch (surface) {
            case DB_EXPORT -> DictionaryErrorCode.DB_RESPONSE_INVALID;
            case FHIR_TERMINOLOGY -> DictionaryErrorCode.TERMS_RESPONSE_MALFORMED;
            case DICT_WRITEBACK -> DictionaryErrorCode.DICT_RESPONSE_MALFORMED;
            case MODEL -> DictionaryErrorCode.MODEL_SCHEMA_INVALID;
            case RULE, REQUEST -> DictionaryErrorCode.RULE_EVALUATION_FAILED;
        };
    }

    /**
     * SQL 错误码进一步按 SQLState 前两位细分：08 连接问题、42 语法/表不存在，
     * 其余归到不可用。信息科最常见的一类现场问题就是「视图今天突然查不到了」，
     * 那对应 42，而把它笼统报成连接失败会把排查带偏。
     */
    private static DictionaryErrorCode sqlCode(Surface surface, SQLException sql) {
        if (surface != Surface.DB_EXPORT) {
            return defaultCode(surface);
        }
        String state = sql.getSQLState();
        if (state != null && state.length() >= 2) {
            String family = state.substring(0, 2);
            if (family.equals("08")) {
                return DictionaryErrorCode.DB_CONNECT_FAILED;
            }
            if (family.equals("42")) {
                return DictionaryErrorCode.DB_VIEW_NOT_FOUND;
            }
            if (family.equals("28")) {
                return DictionaryErrorCode.DB_AUTH_FAILED;
            }
        }
        if (sql instanceof java.sql.SQLSyntaxErrorException) {
            return DictionaryErrorCode.DB_VIEW_NOT_FOUND;
        }
        return DictionaryErrorCode.DB_UNAVAILABLE;
    }

    private static DictionaryErrorCode ruleFailureCode(Surface surface, Throwable t) {
        return switch (surface) {
            case RULE -> t instanceof IllegalArgumentException
                    ? DictionaryErrorCode.RULE_SYNTAX_ERROR
                    : DictionaryErrorCode.RULE_EVALUATION_FAILED;
            case REQUEST -> DictionaryErrorCode.INVALID_REQUEST;
            case MODEL -> DictionaryErrorCode.MODEL_SCHEMA_INVALID;
            case FHIR_TERMINOLOGY -> DictionaryErrorCode.TERMS_RESPONSE_MALFORMED;
            case DICT_WRITEBACK -> DictionaryErrorCode.DICT_RESPONSE_MALFORMED;
            case DB_EXPORT -> DictionaryErrorCode.DB_RESPONSE_INVALID;
        };
    }
}
