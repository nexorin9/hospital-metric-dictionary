package com.hospital.metricdict.integration;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.integration.FhirTerminologyOperations.Response;
import com.hospital.metricdict.integration.FhirTerminologyOperations.Transport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 集成面 B 前置能力闸门用例：{@code GET {base}/metadata} → 版本闸门 → 操作闸门 → 快照与失效。
 *
 * <p><b>替身边界（勿当成最终集成面）</b>：本类的 HTTP 往返由注入的 {@link Transport} 夹具接管，
 * 端点用 RFC 2606 保留域名 {@code *.example.invalid}，返回体是手写的 FHIR R4 CapabilityStatement
 * 结构片段。<b>本轮未实连任何院内生产术语服务</b>；正式对接位是环境变量
 * {@code TERMINOLOGY_BASE_URL} / {@code TERMINOLOGY_TOKEN}，凭据也从环境变量读。
 *
 * <p>对照源产品的连接前置语义：连接时先取版本信息，主版本不受支持<b>立即抛错并给可读消息</b>、
 * <b>不降级猜测</b>。本类逐条盯住这两点，并额外盯住「不长期缓存旧结论」。
 */
@DisplayName("FHIR 能力闸门：CapabilityStatement 校验与不支持操作的显式拒绝")
class CapabilityGateTest {

    private static final String BASE = "http://terminology.example.invalid/fhir/r4";

    // ------------------------------------------------------------ 夹具

    /** 记录每次 GET 的 URL 与头，用于断言请求本身打对了地方、带了什么凭据。 */
    private static final class RecordingGetTransport implements Transport {
        private final List<String> urls = new ArrayList<>();
        private final List<Map<String, String>> headers = new ArrayList<>();
        private final List<String> bodies = new ArrayList<>();
        private final AtomicInteger getCalls = new AtomicInteger();

        @Override
        public Response post(String url, String body, Map<String, String> h) {
            throw new UnsupportedOperationException("闸门用例里不应发生 POST：只读 {base}/metadata");
        }

        @Override
        public Response get(String url, Map<String, String> h) {
            urls.add(url);
            headers.add(new LinkedHashMap<>(h));
            getCalls.incrementAndGet();
            String body = bodies.isEmpty() ? fullyCapable() : bodies.remove(0);
            return new Response(200, body);
        }

        void enqueue(String... queue) {
            bodies.clear();
            bodies.addAll(List.of(queue));
        }

        int getCalls() {
            return getCalls.get();
        }
    }

    private static FhirCapabilityGate gate(Transport transport, Duration ttl, AtomicLong clock) {
        return FhirCapabilityGate.of(BASE, "", transport, ttl, clock::get);
    }

    private static FhirCapabilityGate noCacheGate(Transport transport) {
        return gate(transport, Duration.ZERO, new AtomicLong(1_000L));
    }

    // ------------------------------------------------------------ 版本闸门

    @Nested
    @DisplayName("版本闸门")
    class VersionGate {

        @Test
        @DisplayName("声明不支持的 FHIR 版本 → 抛 TERMINOLOGY_VERSION_UNSUPPORTED，消息含实际版本与支持范围")
        void unsupportedVersionIsRejectedWithReadableMessage() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("3.0.2", "ConceptMap/translate", "ValueSet/expand"));

            DictionaryException ex = assertThrows(DictionaryException.class, () -> noCacheGate(t).verify());

            assertEquals(DictionaryErrorCode.TERMINOLOGY_VERSION_UNSUPPORTED, ex.errorCode());
            assertTrue(ex.getMessage().contains("3.0.2"),
                    "消息必须点名服务端实际版本，实际为：" + ex.getMessage());
            assertTrue(ex.getMessage().contains("FHIR R4"),
                    "消息必须写明本产品支持范围，实际为：" + ex.getMessage());
            assertTrue(ex.getMessage().contains("4.0.1"),
                    "消息必须写明支持范围里的具体版本，实际为：" + ex.getMessage());
            assertEquals(1, t.getCalls());
        }

        @Test
        @DisplayName("版本闸门在操作闸门之前：3.0.2 且缺操作也只报版本，不会先拿操作清单糊弄")
        void versionGateRunsBeforeOperationGate() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("5.0.0", "Patient/search"));

            DictionaryException ex = assertThrows(DictionaryException.class, () -> noCacheGate(t).verify());

            assertEquals(DictionaryErrorCode.TERMINOLOGY_VERSION_UNSUPPORTED, ex.errorCode());
            assertFalse(ex.getMessage().contains("TERMINOLOGY_OP"),
                    "版本不成立时不应被操作缺口盖住，实际为：" + ex.getMessage());
        }

        @Test
        @DisplayName("完全没声明 fhirVersion → 同样显式拒绝，不当作「大概是 R4」")
        void missingVersionIsRejected() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("", "ConceptMap/translate", "ValueSet/expand"));

            DictionaryException ex = assertThrows(DictionaryException.class, () -> noCacheGate(t).verify());

            assertEquals(DictionaryErrorCode.TERMINOLOGY_VERSION_UNSUPPORTED, ex.errorCode());
            assertTrue(ex.getMessage().contains("<未声明>"),
                    "未声明版本要明说，实际为：" + ex.getMessage());
        }

        @Test
        @DisplayName("声明 4.0.1 且操作齐备 → 闸门放行")
        void supportedVersionPassesThrough() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(fullyCapable());

            TerminologyCapability capability = noCacheGate(t).verify();

            assertEquals("4.0.1", capability.majorVersion());
            assertTrue(capability.declares(TerminologyCapability.OP_EXPAND));
            assertTrue(capability.declares(TerminologyCapability.OP_TRANSLATE));
        }

        @Test
        @DisplayName("4.0.0 也按 R4 放行（R4 小版本差异不构成阻断理由）")
        void fortyZeroAlsoAccepted() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("4.0.0", "ConceptMap/translate", "ValueSet/expand"));

            TerminologyCapability capability = noCacheGate(t).verify();

            assertEquals("4.0.0", capability.majorVersion());
        }
    }

    // ------------------------------------------------------------ 操作闸门

    @Nested
    @DisplayName("操作闸门")
    class OperationGate {

        @Test
        @DisplayName("缺 $translate → 抛 TERMINOLOGY_OP_UNSUPPORTED 并列出服务器实际声明的操作")
        void missingTranslateIsRejectedWithDeclaredOperationList() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("4.0.1", "CodeSystem/lookup", "Patient/search", "ValueSet/expand"));

            DictionaryException ex = assertThrows(DictionaryException.class, () -> noCacheGate(t).verify());

            assertEquals(DictionaryErrorCode.TERMINOLOGY_OP_UNSUPPORTED, ex.errorCode());
            assertTrue(ex.getMessage().contains("ConceptMap/translate"),
                    "消息必须点名缺哪个操作，实际为：" + ex.getMessage());
            assertTrue(ex.getMessage().contains("ValueSet/expand"),
                    "消息必须列出服务端已声明的操作，实际为：" + ex.getMessage());
            assertTrue(ex.getMessage().contains("CodeSystem/lookup"),
                    "消息必须列出服务端已声明的操作，实际为：" + ex.getMessage());
            assertTrue(ex.getMessage().contains("Patient/search"),
                    "消息必须列出服务端已声明的操作，实际为：" + ex.getMessage());
            assertFalse(ex.getMessage().contains("ConceptMap/translate。"),
                    "已声明清单里不该出现被判为缺失的操作，实际为：" + ex.getMessage());
        }

        @Test
        @DisplayName("两个必需操作一个都没声明 → 消息明说「一条都没声明」，不装作有清单")
        void noOperationDeclaredAtAll() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("4.0.1"));

            DictionaryException ex = assertThrows(DictionaryException.class, () -> noCacheGate(t).verify());

            assertEquals(DictionaryErrorCode.TERMINOLOGY_OP_UNSUPPORTED, ex.errorCode());
            assertTrue(ex.getMessage().contains("一条操作都没有声明"),
                    "空清单要显式说明，实际为：" + ex.getMessage());
            assertTrue(ex.getMessage().contains("ValueSet/expand")
                            && ex.getMessage().contains("ConceptMap/translate"),
                    "两个缺失操作都要点名，实际为：" + ex.getMessage());
        }

        @Test
        @DisplayName("只调 $expand 的场景：$translate 缺声明不算缺口（校验集合由调用方给）")
        void requiredSetIsCallerSupplied() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("4.0.1", "ValueSet/expand"));

            TerminologyCapability capability = noCacheGate(t)
                    .verify(List.of(TerminologyCapability.OP_EXPAND));

            assertTrue(capability.declares(TerminologyCapability.OP_EXPAND));
            assertFalse(capability.declares(TerminologyCapability.OP_TRANSLATE));
        }

        @Test
        @DisplayName("$ 写在操作名里（$expand）视为同一条声明")
        void dollarPrefixIsNormalized() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(rawStatement("4.0.1", """
                    {"type":"ValueSet","operation":[{"name":"$expand"}]}
                    """, """
                    {"type":"ConceptMap","operation":[{"name":"$translate"}]}
                    """));

            TerminologyCapability capability = noCacheGate(t).verify();

            assertTrue(capability.declares("ValueSet/expand"));
            assertTrue(capability.declares("ConceptMap/translate"));
        }

        @Test
        @DisplayName("写在 interaction.code 上的操作型交互同样算已声明（R4 取值域内）")
        void operationDeclaredAsInteractionCode() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(rawStatement("4.0.1", """
                    {"type":"ValueSet","interaction":[{"code":"read"},{"code":"expand"}]}
                    """, """
                    {"type":"ConceptMap","interaction":[{"code":"translate"}]}
                    """));

            TerminologyCapability capability = noCacheGate(t).verify();

            assertTrue(capability.declares("ValueSet/expand"));
            assertTrue(capability.declares("ConceptMap/translate"));
        }

        @Test
        @DisplayName("只有 read/write 等 CRUD 交互不算操作声明")
        void crudInteractionsAreNotOperations() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(rawStatement("4.0.1", """
                    {"type":"ValueSet","interaction":[{"code":"read"},{"code":"vread"}]}
                    """, """
                    {"type":"ConceptMap","interaction":[{"code":"read"}]}
                    """));

            DictionaryException ex = assertThrows(DictionaryException.class, () -> noCacheGate(t).verify());

            assertEquals(DictionaryErrorCode.TERMINOLOGY_OP_UNSUPPORTED, ex.errorCode());
        }
    }

    // ------------------------------------------------------------ 快照与失效

    @Nested
    @DisplayName("闸门结果的缓存与失效")
    class CachingAndInvalidation {

        @Test
        @DisplayName("TTL 内只拉一次 {base}/metadata，不给对端逐列制造往返")
        void cachesWithinTtl() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(fullyCapable());
            AtomicLong clock = new AtomicLong(1_000L);
            FhirCapabilityGate g = gate(t, Duration.ofMinutes(5), clock);

            g.verify();
            clock.addAndGet(Duration.ofMinutes(4).toMillis());
            g.verify();
            g.verify();

            assertEquals(1, t.getCalls(), "TTL 内应只实拉一次能力声明");
        }

        @Test
        @DisplayName("TTL 过期后重新拉，且按新声明重新下结论（原先缺的 $translate 后来开通了就放行）")
        void revalidatesAfterTtlAndHonoursNewDeclaration() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("4.0.1", "ValueSet/expand"));
            AtomicLong clock = new AtomicLong(1_000L);
            FhirCapabilityGate g = gate(t, Duration.ofMinutes(5), clock);

            DictionaryException first = assertThrows(DictionaryException.class, g::verify);
            assertEquals(DictionaryErrorCode.TERMINOLOGY_OP_UNSUPPORTED, first.errorCode());

            t.enqueue(fullyCapable());
            clock.addAndGet(Duration.ofMinutes(6).toMillis());
            TerminologyCapability after = g.verify();

            assertEquals(2, t.getCalls(), "TTL 到期必须重新读能力声明");
            assertTrue(after.declares(TerminologyCapability.OP_TRANSLATE));
        }

        @Test
        @DisplayName("invalidate() 立即作废旧结论：原先放行的服务后来降级要拦得住")
        void invalidateForcesRereadAndRejectsDowngrade() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(fullyCapable());
            FhirCapabilityGate g = gate(t, Duration.ofHours(1), new AtomicLong(1_000L));

            assertNotNull(g.verify());
            assertTrue(g.hasFreshSnapshot());

            t.enqueue(statement("4.0.1", "ValueSet/expand"));
            g.invalidate();
            assertFalse(g.hasFreshSnapshot(), "invalidate 后不应再持有快照");
            assertEquals(1, t.getCalls(), "invalidate 只作废结论，不该自己发请求");

            DictionaryException ex = assertThrows(DictionaryException.class, g::verify);
            assertEquals(DictionaryErrorCode.TERMINOLOGY_OP_UNSUPPORTED, ex.errorCode());
            assertEquals(2, t.getCalls());
        }

        @Test
        @DisplayName("refresh() 无视未过期的 TTL 强制重拉（运维确认能力变化时用）")
        void refreshIgnoresTtl() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(statement("4.0.1", "ConceptMap/translate", "ValueSet/expand"));
            FhirCapabilityGate g = gate(t, Duration.ofHours(1), new AtomicLong(1_000L));

            assertNotNull(g.verify());
            t.enqueue(fullyCapable());
            assertNotNull(g.refresh());

            assertEquals(2, t.getCalls(), "refresh 必须真的重拉");
        }

        @Test
        @DisplayName("能力声明变化 → 指纹变化，调用方可据此判定缓存已旧")
        void fingerprintChangesWithDeclaration() {
            TerminologyCapability a = TerminologyCapability.parse(statement("4.0.1", "ValueSet/expand"));
            TerminologyCapability b = TerminologyCapability.parse(fullyCapable());
            TerminologyCapability aAgain = TerminologyCapability.parse(statement("4.0.1", "ValueSet/expand"));
            TerminologyCapability reordered = TerminologyCapability.parse(
                    statement("4.0.1", "ValueSet/expand", "ConceptMap/translate"));

            assertFalse(a.fingerprint().equals(b.fingerprint()), "多声明一个操作必须换指纹");
            assertEquals(a.fingerprint(), aAgain.fingerprint(), "同一声明应稳定同指纹");
            assertEquals(b.fingerprint(), reordered.fingerprint(), "同一组操作换个声明顺序不应换指纹");
        }

        @Test
        @DisplayName("版本变化 → 指纹变化（换版本后旧的「支持」结论不能沿用）")
        void fingerprintCoversVersion() {
            TerminologyCapability r4 = TerminologyCapability.parse(statement("4.0.1", "ValueSet/expand"));
            TerminologyCapability r4b = TerminologyCapability.parse(statement("4.0.0", "ValueSet/expand"));

            assertFalse(r4.fingerprint().equals(r4b.fingerprint()));
        }

        @Test
        @DisplayName("缓存生效时 lastCapability() 给的是同一份声明，不额外发请求")
        void lastCapabilityReadsFromSnapshot() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(fullyCapable());
            FhirCapabilityGate g = gate(t, Duration.ofMinutes(5), new AtomicLong(1_000L));

            assertNull(g.lastCapability(), "还没拉过时不应凭空有声明");
            g.verify();
            TerminologyCapability last = g.lastCapability();

            assertNotNull(last);
            assertEquals("4.0.1", last.majorVersion());
            assertEquals(1, t.getCalls());
        }
    }

    // ------------------------------------------------ 请求打对了地方 / 拒得掉

    @Nested
    @DisplayName("请求与异常语义")
    class RequestAndFailureSemantics {

        @Test
        @DisplayName("闸门打的是 GET {base}/metadata，带 FHIR JSON Accept 头")
        void requestsMetadataWithFhirHeaders() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(fullyCapable());

            FhirCapabilityGate.of(BASE, "演示令牌占位", t, Duration.ZERO, () -> 1_000L).verify();

            assertEquals(BASE + "/metadata", t.urls.get(0));
            assertEquals("application/fhir+json", t.headers.get(0).get("Accept"));
            assertEquals("Bearer 演示令牌占位", t.headers.get(0).get("Authorization"));
        }

        @Test
        @DisplayName("base 末尾带斜杠不产生 //metadata")
        void trailingSlashIsNormalized() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(fullyCapable());

            FhirCapabilityGate g = FhirCapabilityGate.of(BASE + "/", "", t, Duration.ZERO, () -> 1_000L);
            assertEquals(BASE + "/metadata", g.metadataUrl());
            g.verify();
            assertEquals(BASE + "/metadata", t.urls.get(0));
        }

        @Test
        @DisplayName("未配置端点 → TERMS_NOT_CONFIGURED，且不发起任何往返")
        void unconfiguredEndpointIsRejectedWithoutHttp() {
            RecordingGetTransport t = new RecordingGetTransport();
            FhirCapabilityGate g = FhirCapabilityGate.of("", "", t, Duration.ofMinutes(5), () -> 1_000L);

            DictionaryException ex = assertThrows(DictionaryException.class, g::verify);

            assertEquals(DictionaryErrorCode.TERMS_NOT_CONFIGURED, ex.errorCode());
            assertTrue(ex.getMessage().contains(FhirTerminologyOperations.ENV_BASE_URL),
                    "未配置要点名环境变量位，实际为：" + ex.getMessage());
            assertEquals(0, t.getCalls(), "未配置就不该有网络往返");
        }

        @Test
        @DisplayName("/metadata 返回 OperationOutcome（未登录）→ TERMS_RESPONSE_MALFORMED，不按猜测放行")
        void operationOutcomeIsNotACapabilityStatement() {
            Transport opOutcome = new Transport() {
                @Override
                public Response post(String url, String body, Map<String, String> h) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Response get(String url, Map<String, String> h) {
                    return new Response(200, "{\"resourceType\":\"OperationOutcome\",\"issue\":[]}");
                }
            };
            DictionaryException ex = assertThrows(DictionaryException.class,
                    () -> FhirCapabilityGate.of(BASE, "", opOutcome, Duration.ZERO, () -> 1_000L).verify());

            assertEquals(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED, ex.errorCode());
            assertTrue(ex.getMessage().contains("OperationOutcome"),
                    "要说明对端实际回了什么，实际为：" + ex.getMessage());
        }

        @Test
        @DisplayName("取能力声明时 4xx → TERMS_CLIENT_ERROR；5xx → TERMS_SERVER_ERROR")
        void non2xxOnMetadataIsExplicit() {
            DictionaryException c4 = assertThrows(DictionaryException.class,
                    () -> gate(statusTransport(401), Duration.ZERO, new AtomicLong(1_000L)).verify());
            assertEquals(DictionaryErrorCode.TERMS_CLIENT_ERROR, c4.errorCode());
            assertTrue(c4.getMessage().contains("401"), "消息要带实际状态码：" + c4.getMessage());

            DictionaryException c5 = assertThrows(DictionaryException.class,
                    () -> gate(statusTransport(503), Duration.ZERO, new AtomicLong(1_000L)).verify());
            assertEquals(DictionaryErrorCode.TERMS_SERVER_ERROR, c5.errorCode());
            assertTrue(c5.getMessage().contains("不放行"), "取不到声明时要说清不放行：" + c5.getMessage());
        }

        @Test
        @DisplayName("传输层不支持 GET → 显式拒绝，不把「校验不了」当成「校验通过」")
        void transportWithoutGetIsRejected() {
            Transport postOnly = (url, body, h) -> new Response(200, "{}");

            DictionaryException ex = assertThrows(DictionaryException.class,
                    () -> gate(postOnly, Duration.ZERO, new AtomicLong(1_000L)).verify());

            assertEquals(DictionaryErrorCode.TERMS_UNREACHABLE, ex.errorCode());
            assertTrue(ex.getMessage().contains("不做跳过"), "要说明闸门不跳过：" + ex.getMessage());
        }

        @Test
        @DisplayName("传输层抛异常 → TERMS_UNREACHABLE，消息含 /metadata 且不含凭据")
        void transportFailureIsUnreachable() {
            Transport boom = new Transport() {
                @Override
                public Response post(String url, String body, Map<String, String> h) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Response get(String url, Map<String, String> h) throws Exception {
                    throw new java.io.IOException("connect timed out");
                }
            };
            FhirCapabilityGate g = FhirCapabilityGate.of(BASE, "演示令牌占位", boom,
                    Duration.ZERO, () -> 1_000L);

            DictionaryException ex = assertThrows(DictionaryException.class, g::verify);

            assertEquals(DictionaryErrorCode.TERMS_UNREACHABLE, ex.errorCode());
            assertTrue(ex.getMessage().contains("/metadata"));
            assertFalse(ex.getMessage().contains("演示令牌占位"), "凭据不得进错误消息：" + ex.getMessage());
        }

        @Test
        @DisplayName("声明齐备后，闸门放行的能力声明可直接驱动既有 $expand 调用")
        void gatePassThenExpandWorks() {
            RecordingGetTransport t = new RecordingGetTransport();
            t.enqueue(fullyCapable());
            FhirCapabilityGate g = gate(t, Duration.ofMinutes(5), new AtomicLong(1_000L));
            TerminologyCapability capability = g.verify();
            assertEquals("4.0.1", capability.majorVersion());

            FhirTerminologyOperations ops = FhirTerminologyOperations.of(BASE, "", Duration.ofSeconds(2),
                    (url, body, headers) -> new Response(200, expandBody()));
            FhirTerminologyOperations.ExpandResult result =
                    ops.expand("http://example.invalid/fhir/ValueSet/hospital-caliber");

            assertEquals(0, result.total());
            assertEquals(1, t.getCalls(), "放行后的 $expand 不应再触发能力重拉");
        }

        @Test
        @DisplayName("解析出的操作清单按字典序输出，声明顺序不同不影响比较")
        void declaredOperationsAreSorted() {
            TerminologyCapability c = TerminologyCapability.parse(
                    statement("4.0.1", "ValueSet/expand", "ConceptMap/translate", "Patient/search"));

            assertEquals(List.of("ConceptMap/translate", "Patient/search", "ValueSet/expand"),
                    c.declaredOperations());
        }
    }

    // ------------------------------------------------------------ 夹具数据

    private static Transport statusTransport(int status) {
        return new Transport() {
            @Override
            public Response post(String url, String body, Map<String, String> h) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Response get(String url, Map<String, String> h) {
                return new Response(status, "{\"resourceType\":\"OperationOutcome\"}");
            }
        };
    }

    /** 声明齐备的 CapabilityStatement（R4 结构，只保留校验所需字段）。 */
    private static String fullyCapable() {
        return rawStatement("4.0.1", """
                {"type":"ValueSet","operation":[{"name":"expand"}]}
                """, """
                {"type":"ConceptMap","operation":[{"name":"translate"}]}
                """);
    }

    private static String statement(String version, String... operations) {
        StringBuilder sb = new StringBuilder();
        for (String op : operations) {
            int slash = op.indexOf('/');
            String type = op.substring(0, slash);
            String name = op.substring(slash + 1);
            if (sb.indexOf("\"type\":\"" + type + "\"") >= 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append("{\"type\":\"").append(type).append("\",\"operation\":[{\"name\":\"")
                    .append(name).append("\"}]}");
        }
        return rawStatement(version, sb.toString());
    }

    private static String rawStatement(String version, String... resources) {
        StringBuilder sb = new StringBuilder("{\"resourceType\":\"CapabilityStatement\"");
        sb.append(",\"fhirVersion\":\"").append(version).append('"');
        sb.append(",\"format\":[\"json\"]");
        sb.append(",\"software\":{\"name\":\"演示术语服务\",\"version\":\"0.0.0-样例\"}");
        sb.append(",\"rest\":[{\"mode\":\"server\",\"resource\":[");
        for (int i = 0; i < resources.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(resources[i]);
        }
        sb.append("]}]}");
        return sb.toString();
    }

    private static String expandBody() {
        return "{\"resourceType\":\"Parameters\",\"parameter\":[{\"name\":\"return\","
                + "\"valueSet\":{\"expansion\":{\"contains\":[]}}},{\"name\":\"total\",\"valueInteger\":0}]}";
    }
}