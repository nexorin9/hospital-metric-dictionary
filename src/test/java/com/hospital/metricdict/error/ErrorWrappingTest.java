package com.hospital.metricdict.error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hospital.metricdict.events.MetricEventChannel;
import com.hospital.metricdict.events.MetricEventType;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * 统一异常包装 + 脱敏 + 双通道上屏的用例。
 *
 * <p><b>覆盖的是六类现场真实会遇到的底层异常</b>：配置缺失、端点不可达、写回失败、
 * 模型不可达、规则失败、状态非法。前五类对应本产品三条集成面加模型网关加规则引擎，
 * 第六类是院内自己点的非法状态迁移——它们在接入真实系统之前都会以裸异常形态出现，
 * 若到上线那天才第一次见，界面上就是白屏加一串栈。
 *
 * <p><b>边界说明</b>：本类不连任何真实端点。凭据位（{@code HOSP_DB_PASSWORD}、
 * {@code DICT_WRITE_TOKEN} 等）在测试进程里没有真值，脱敏的第一层因此由
 * 「构造形状完全一致的假凭据串」来验证——被测的是形状识别与替换逻辑，
 * 而不是某个具体口令。第二层（通用形状）与断言 {@link ErrorRedactor#looksSensitive(String)}
 * 都不依赖环境变量，因此在本机、在 CI 上结果一致。
 */
@DisplayName("统一异常包装：六类底层异常归码、脱敏与双通道上屏")
class ErrorWrappingTest {

    /** 与真实配置同形状、但绝不可能是真口令的字面量。 */
    private static final String FAKE_DB_URL =
            "jdbc:oracle:thin:@//10.20.30.40:1521/HISDB?user=his_reader&password=Hos%40pIt2026";
    private static final String FAKE_BEARER = "Bearer eyJhbGciOiJIUzI1NiJ9.dict-write-token-abcdef123456";
    private static final String FAKE_API_KEY = "sk-hospital-9f3c2a7e41b6d890";
    private static final String FAKE_WIN_PATH =
            "D:\\RUNS\\Agent-CFRS3\\projects\\round_002_20261010_230013\\hospital-metric-dictionary\\rules";
    private static final String FAKE_UNIX_PATH = "/opt/tomcat/webapps/dict/WEB-INF/classes/rules";

    /**
     * 事件通道吃的是 {@link Clock} 而不是 {@code Supplier<Instant>}：生产路径由 Spring 注入
     * 系统时钟，本类不需要真实时间，只需要 {@code occurredAt} 可复现、不参与任何断言。
     */
    private static MetricEventChannel newChannel() {
        return new MetricEventChannel(Clock.fixed(Instant.parse("2026-10-11T02:00:00Z"), ZoneOffset.UTC));
    }

    // ---------------------------------------------------------------- 六类归码

    @Nested
    @DisplayName("六类底层异常各自落到预期错误码，原始 cause 不丢")
    class Classification {

        @Test
        @DisplayName("配置缺失：端点未配置时报 *_NOT_CONFIGURED，不与「连不通」混为一谈")
        void configurationMissing() {
            // 配置缺失不是「翻译出来的」，是集成客户端在发起调用前就直接抛的——
            // 凭据位没配时压根没有网络连接可失败。因此断言的是它进 translate() 之后
            // 原样透传、不被降级改写成 TERMS_UNREACHABLE / TERMS_RESPONSE_MALFORMED。
            DictionaryException e = ErrorTranslator.translate(
                    ErrorTranslator.Surface.FHIR_TERMINOLOGY,
                    new DictionaryException(DictionaryErrorCode.TERMS_NOT_CONFIGURED));

            assertEquals(DictionaryErrorCode.TERMS_NOT_CONFIGURED, e.errorCode());
            assertEquals("TERMS_NOT_CONFIGURED", e.code());
            // 配置没填和端点挂了是两回事：前者要补环境变量，后者要查网络。
            // 混成一个码会让运维先去 ping 一个根本没配的地址。
            assertNotEquals(DictionaryErrorCode.TERMS_UNREACHABLE, e.errorCode());
            assertNotEquals(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED, e.errorCode());
            assertEquals("院内术语服务对接端点未配置", e.getMessage());
        }

        @Test
        @DisplayName("端点不可达：ConnectException / UnknownHost / 超时各归各的码")
        void endpointUnreachable() {
            assertEquals(DictionaryErrorCode.TERMS_UNREACHABLE,
                    ErrorTranslator.translate(ErrorTranslator.Surface.FHIR_TERMINOLOGY,
                            new ConnectException("Connection refused")).errorCode());
            assertEquals(DictionaryErrorCode.DICT_UNREACHABLE,
                    ErrorTranslator.translate(ErrorTranslator.Surface.DICT_WRITEBACK,
                            new java.net.UnknownHostException("host")).errorCode());
            assertEquals(DictionaryErrorCode.MODEL_CONNECTION_FAILED,
                    ErrorTranslator.translate(ErrorTranslator.Surface.MODEL,
                            new ConnectException("connection refused")).errorCode());
            // 超时与拒绝连接分开：超时多半是对方在算或网络抖动，值得重试；
            // 拒绝连接是对方没起，重试没有意义。
            assertEquals(DictionaryErrorCode.TERMS_TIMEOUT,
                    ErrorTranslator.translate(ErrorTranslator.Surface.FHIR_TERMINOLOGY,
                            new HttpTimeoutException("request timed out")).errorCode());
            assertEquals(DictionaryErrorCode.MODEL_TIMEOUT,
                    ErrorTranslator.translate(ErrorTranslator.Surface.MODEL,
                            new SocketTimeoutException("read timed out")).errorCode());
        }

        @Test
        @DisplayName("写回失败：SQLException 按 SQLState 细分，连不上与视图不存在不混报")
        void writeBackFailure() {
            SQLException connect = new SQLException("ORA-17002", "08006",
                    new IllegalStateException("io error"));
            assertEquals(DictionaryErrorCode.DB_CONNECT_FAILED,
                    ErrorTranslator.translate(ErrorTranslator.Surface.DB_EXPORT, connect).errorCode());

            SQLException missingView = new SQLException("ORA-00942", "42000",
                    new IllegalStateException("table or view does not exist"));
            assertEquals(DictionaryErrorCode.DB_VIEW_NOT_FOUND,
                    ErrorTranslator.translate(ErrorTranslator.Surface.DB_EXPORT, missingView).errorCode());

            assertEquals(DictionaryErrorCode.DB_VIEW_NOT_FOUND,
                    ErrorTranslator.translate(ErrorTranslator.Surface.DB_EXPORT,
                            new SQLSyntaxErrorException("ORA-00904", "42000")).errorCode());

            assertEquals(DictionaryErrorCode.DB_AUTH_FAILED,
                    ErrorTranslator.translate(ErrorTranslator.Surface.DB_EXPORT,
                            new SQLException("ORA-01017", "28000")).errorCode());
        }

        @Test
        @DisplayName("模型不可达：模型层的 IOException 也归模型码，不落到通用失败")
        void modelUnreachable() {
            assertEquals(DictionaryErrorCode.MODEL_CONNECTION_FAILED,
                    ErrorTranslator.translate(ErrorTranslator.Surface.MODEL,
                            new java.io.IOException("Broken pipe")).errorCode());
            assertEquals(DictionaryErrorCode.MODEL_SCHEMA_INVALID,
                    ErrorTranslator.translate(ErrorTranslator.Surface.MODEL,
                            new IllegalStateException("no JSON property candidates")).errorCode());
        }

        @Test
        @DisplayName("规则失败：语法错与求值错分开，前者阻断发布、后者只标未判定")
        void ruleFailure() {
            assertEquals(DictionaryErrorCode.RULE_SYNTAX_ERROR,
                    ErrorTranslator.translate(ErrorTranslator.Surface.RULE,
                            new IllegalArgumentException("unexpected token")).errorCode());
            assertEquals(DictionaryErrorCode.RULE_EVALUATION_FAILED,
                    ErrorTranslator.translate(ErrorTranslator.Surface.RULE,
                            new ArithmeticException("divide by zero")).errorCode());
        }

        @Test
        @DisplayName("状态非法：请求解析层的非业务异常归 INVALID_REQUEST，不冒充业务状态错误")
        void illegalState() {
            assertEquals(DictionaryErrorCode.INVALID_REQUEST,
                    ErrorTranslator.translate(ErrorTranslator.Surface.REQUEST,
                            new NumberFormatException("For input string: \"\"")).errorCode());
            // 已归码的异常不二次翻译：否则 SSE 推出去的错误码会从 TERMS_SERVER_ERROR
            // 变成 TERMS_RESPONSE_MALFORMED，运维按码建的告警就失效了。
            DictionaryException original = new DictionaryException(DictionaryErrorCode.ILLEGAL_TRANSITION);
            assertSame(original, ErrorTranslator.translate(ErrorTranslator.Surface.REQUEST, original));
            assertSame(original, ErrorTranslator.translate(original));
        }

        @Test
        @DisplayName("转发型包装（CompletionException）被剥开后仍能正确归码")
        void unwrapForwardingWrapper() {
            DictionaryException e = ErrorTranslator.translate(
                    ErrorTranslator.Surface.DICT_WRITEBACK,
                    new CompletionException(new ConnectException("Connection reset")));
            assertEquals(DictionaryErrorCode.DICT_UNREACHABLE, e.errorCode());
            assertNotNull(e.getCause());
            assertEquals("CompletionException", e.getCause().getClass().getSimpleName());
        }

        @Test
        @DisplayName("cause 链完整保留：包装后的异常仍能一路走回最底层的原始异常")
        void causeChainPreserved() {
            SQLException root = new SQLException("ORA-03113", "72000");
            DictionaryException e = ErrorTranslator.translate(ErrorTranslator.Surface.DB_EXPORT, root);

            assertSame(root, e.getCause());
            String chain = e.describeChain();
            assertTrue(chain.contains("DictionaryException"), chain);
            assertTrue(chain.contains("SQLException"), chain);
            assertTrue(chain.contains("ORA-03113"), chain);
        }

        @Test
        @DisplayName("cause 自引用不会让链遍历死循环")
        void selfReferencingCauseTerminates() {
            RuntimeException loop = new RuntimeException("loop") {
                private static final long serialVersionUID = 1L;

                @Override
                public synchronized Throwable getCause() {
                    return this;
                }
            };
            assertNotNull(ErrorRedactor.describeChain(loop, 6));
        }
    }

    // ---------------------------------------------------------------- 脱敏

    @Nested
    @DisplayName("对外消息不含令牌、连接串口令与内部绝对路径")
    class Redaction {

        @Test
        @DisplayName("连接串里的 user:password@ 与 password= 都被挡住，主机名保留")
        void connectionStringPassword() {
            String out = ErrorRedactor.redact(FAKE_DB_URL);
            assertFalse(out.contains("Hos%40pIt2026"), out);
            assertFalse(out.contains("password=Hos"), out);
            // 主机名要留着：报错时信息科第一件事就是确认自己连的是不是那台库
            assertTrue(out.contains("10.20.30.40"), out);
            // 口令整体消失后，键名与等号仍在，运维知道是被挡了哪一项而不是原文没打印
            assertTrue(out.contains("password"), out);
        }

        @Test
        @DisplayName("Bearer 令牌与 api_key= 被挡住，保留可辨认的前缀")
        void bearerAndApiKey() {
            String bearer = ErrorRedactor.redact("POST /api/dict/writeback -> " + FAKE_BEARER);
            assertFalse(bearer.contains("eyJhbGciOiJIUzI1NiJ9"), bearer);
            assertTrue(bearer.contains("Bearer"), bearer);

            String apiKey = ErrorRedactor.redact("调用模型失败 api_key=" + FAKE_API_KEY + " 上下文长度超限");
            assertFalse(apiKey.contains(FAKE_API_KEY), apiKey);
            assertTrue(apiKey.contains("上下文长度超限"), apiKey);
        }

        @Test
        @DisplayName("Windows 与 Unix 内部绝对路径被替换为占位")
        void internalAbsolutePaths() {
            assertFalse(ErrorRedactor.redact("规则文件 " + FAKE_WIN_PATH + " 下不存在").contains("RUNS"));
            assertTrue(ErrorRedactor.redact("规则文件 " + FAKE_WIN_PATH + " 下不存在")
                    .contains("<内部路径>"));
            assertFalse(ErrorRedactor.redact("读取 " + FAKE_UNIX_PATH + "/derive.js 失败")
                    .contains("/opt/tomcat"));
        }

        @Test
        @DisplayName("接口路径不被误伤：/api/expand 这类路径不是内部绝对路径")
        void apiPathNotMangled() {
            String out = ErrorRedactor.redact("POST /api/expand/run 失败");
            assertTrue(out.contains("/api/expand/run"), out);
            assertFalse(ErrorRedactor.looksSensitive(out));
        }

        @Test
        @DisplayName("对接端点 URL 整条保留：连的是哪台机器哪个端口是报障第一句要问的")
        void endpointUrlSurvives() {
            // 这条是被一次真实回归逼出来的：盘符形状 [A-Z]:[\\/] 会从 http:// 的 p:// 起匹配，
            // 把整条 URL 吃成 <内部路径>，院内就看不出连的是哪台术语服务。
            String url = "http://127.0.0.1:8080/fhir/metadata";
            String out = ErrorRedactor.redact("院内术语服务不可达（" + url + "）：connect timed out");

            assertTrue(out.contains(url), out);
            assertTrue(out.contains("127.0.0.1:8080"), out);
            assertFalse(out.contains("<内部路径>"), out);
            assertFalse(ErrorRedactor.looksSensitive(out));
            // https 同样要留住
            assertTrue(ErrorRedactor.redact("GET https://术语服务.院内/fhir/metadata 失败")
                    .contains("/fhir/metadata"));
        }

        @Test
        @DisplayName("包装后的异常消息与 toString 都不含凭据片段")
        void exceptionMessageAndToStringAreSafe() {
            DictionaryException e = ErrorTranslator.translate(
                    ErrorTranslator.Surface.DICT_WRITEBACK,
                    new IllegalStateException("写回失败 url=" + FAKE_DB_URL + " header=" + FAKE_BEARER
                            + " file=" + FAKE_WIN_PATH));

            assertFalse(e.getMessage().contains("Hos%40pIt2026"), e.getMessage());
            assertFalse(e.getMessage().contains("eyJhbGciOiJIUzI1NiJ9"), e.getMessage());
            assertFalse(e.getMessage().contains("RUNS"), e.getMessage());
            assertFalse(e.messageLooksSensitive(), e.getMessage());

            String printed = e.toString();
            assertFalse(printed.contains("Hos%40pIt2026"), printed);
            assertFalse(printed.contains("eyJhbGciOiJIUzI1NiJ9"), printed);
            assertFalse(printed.contains("RUNS"), printed);
            // 归码信息仍在，脱敏不能把排障线索一并抹掉
            assertTrue(printed.contains("DICT_"), printed);
        }

        @Test
        @DisplayName("错误码与可读中文消息在脱敏之后仍原样保留")
        void codeAndReadableMessageSurvive() {
            DictionaryException e = new DictionaryException(DictionaryErrorCode.ILLEGAL_TRANSITION);
            assertEquals("ILLEGAL_TRANSITION", e.code());
            assertEquals("口径业务状态迁移不在合法迁移表内，拒绝推进", e.getMessage());
        }

        @Test
        @DisplayName("模板与变参不匹配时退回原模板，不让格式化异常盖掉业务错误")
        void badTemplateFallsBack() {
            // 必须真的传变参：变参为空时构造器走的是「模板原样返回」的短路分支，
            // String.format 压根不会被调用，那样这条断言什么都没验到。
            // 这里只给一个 %s/%d 模板喂一个参数，String.format 抛 MissingFormatArgumentException，
            // 构造器应当吞掉它并退回模板本身，而不是让格式化异常盖掉 CONFLICT 本身。
            DictionaryException e = new DictionaryException(
                    DictionaryErrorCode.CONFLICT, "缺少占位符的模板 %s 与 %d", "一个多余的变参");
            assertEquals(DictionaryErrorCode.CONFLICT, e.errorCode());
            assertTrue(e.getMessage().contains("缺少占位符的模板"), e.getMessage());
            assertTrue(e.getMessage().contains("%s"), e.getMessage());
        }

        @Test
        @DisplayName("变参与模板匹配时正常替换，格式串里的业务文案不被原样留下")
        void wellFormedTemplateIsSubstituted() {
            DictionaryException e = new DictionaryException(
                    DictionaryErrorCode.CONFLICT, "口径 %s 的第 %d 版映射已被他人先行确认",
                    "COST_AVG_INPAT", 3);
            assertEquals("口径 COST_AVG_INPAT 的第 3 版映射已被他人先行确认", e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 双通道上屏

    @Nested
    @DisplayName("错误码经 SSE 上屏，并同时留下结构化日志")
    class DualChannel {

        @Test
        @DisplayName("上报后事件通道收到 error-surfaced 事件，detail 带错误码且不含凭据")
        void errorSurfacedOverSse() {
            MetricEventChannel channel = newChannel();
            ErrorReporter reporter = new ErrorReporter(channel);

            long seq = reporter.report("院内主数据服务", "client-1",
                    ErrorTranslator.translate(ErrorTranslator.Surface.DICT_WRITEBACK,
                            new IllegalStateException("写回 401 url=" + FAKE_DB_URL + " token=" + FAKE_BEARER)),
                    Map.of("caliberCode", "JC-1001"));

            assertTrue(seq > 0, "上报应产生事件 seq，实际 " + seq);

            List<com.hospital.metricdict.events.MetricEvent> events = channel.recentEvents();
            assertEquals(1, events.size());
            com.hospital.metricdict.events.MetricEvent event = events.get(0);
            assertEquals(MetricEventType.ERROR_SURFACED, event.type());
            assertEquals("error-surfaced", event.type().wireName());
            assertEquals("bad", event.type().severity());
            assertEquals("client-1", event.clientId());
            assertEquals(seq, event.seq());

            Map<String, Object> detail = event.detail();
            assertEquals("DICT_RESPONSE_MALFORMED", detail.get("errorCode"));
            assertEquals("院内主数据服务", detail.get("surface"));

            // 整个事件体（上屏 + 留痕共用同一份 detail）都不该带出凭据
            String wholeEvent = String.valueOf(detail);
            assertFalse(wholeEvent.contains("Hos%40pIt2026"), wholeEvent);
            assertFalse(wholeEvent.contains("eyJhbGciOiJIUzI1NiJ9"), wholeEvent);
            assertFalse(wholeEvent.contains("RUNS"), wholeEvent);
        }

        @Test
        @DisplayName("无 cause 时事件照样可读：只给错误码与中文消息")
        void eventWithoutCause() {
            MetricEventChannel channel = newChannel();
            ErrorReporter reporter = new ErrorReporter(channel);

            long seq = reporter.reportRaw(ErrorTranslator.Surface.MODEL, "client-2",
                    new ConnectException("Connection refused"));

            com.hospital.metricdict.events.MetricEvent event = channel.recentEvents().get(0);
            assertTrue(seq > 0);
            assertEquals("MODEL_CONNECTION_FAILED", event.detail().get("errorCode"));
            assertTrue(String.valueOf(event.summary()).contains("模型服务"), String.valueOf(event.summary()));
        }

        @Test
        @DisplayName("上报 null 异常返回 -1，不往通道里塞空事件")
        void nullErrorIsIgnored() {
            MetricEventChannel channel = newChannel();
            ErrorReporter reporter = new ErrorReporter(channel);
            assertEquals(-1L, reporter.report("x", "client-3", null));
            assertEquals(0, channel.recentEvents().size());
        }

        @Test
        @DisplayName("error-surfaced 与写回失败是两类事件，术语服务超时不会伪装成写回失败")
        void errorEventIsDistinctFromWriteBackFailure() {
            assertEquals("error-surfaced", MetricEventType.ERROR_SURFACED.wireName());
            assertEquals("writeback-failed", MetricEventType.WRITEBACK_FAILED.wireName());
            assertEquals(5, MetricEventType.values().length);
            assertEquals(MetricEventType.ERROR_SURFACED,
                    MetricEventType.fromWireName("error-surfaced"));
        }
    }
}
