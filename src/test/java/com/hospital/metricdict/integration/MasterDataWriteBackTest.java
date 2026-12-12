package com.hospital.metricdict.integration;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditEntry;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.caliber.CaliberWorkflowService;
import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.caliber.TransitionInitiator;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 集成面 C：主数据写回三端点客户端 + 「写回成功才置已发布」+ 协议三态对照。
 *
 * <p><b>替身边界（勿当成最终集成面）</b>：本测试用注入的
 * {@link MasterDataWriteBackClient.Transport} 夹具代替院内真实主数据服务，
 * 请求构造、三态判读、状态推进走的都是真实产品代码，只有一次 HTTP 往返被替身接管；
 * 正式对接位仍是环境变量 {@code DICT_WRITE_BASE_URL} / {@code DICT_WRITE_TOKEN}
 * 指的真实 HTTP 端点，<b>本轮未实连任何院内生产服务</b>。
 */
@DisplayName("主数据写回对接层 C：三端点、写回成功才置已发布、协议三态")
class MasterDataWriteBackTest {

    private static final String CODE = "MT-IN-001";
    private static final String BASE = "https://md.example-hospital.local";
    private static final String TOKEN = "token-from-env-placeholder";

    private CaliberRepository repo;
    private CaliberWorkflowService workflow;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:writeback-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        repo = new CaliberRepository(ds);
        CaliberAuditRepository audits = new CaliberAuditRepository(ds);
        workflow = new CaliberWorkflowService(repo, audits);
        workflow.initSchema();

        repo.save(Caliber.builder()
                .caliberCode(CODE)
                .version(1)
                .caliberName("住院人次")
                .caliberText("统计期内办理入院手续的人次")
                .effectiveFrom(LocalDate.of(2026, 1, 1))
                .status(CaliberStatus.PROPOSED)
                .build());
        // 先由模型路径落到待确认——模型可以提出，但不能自己发布
        workflow.setStatus(CODE, 1, CaliberStatus.PENDING_CONFIRM, TransitionInitiator.MODEL_OUTPUT,
                "model", BasisDigest.KIND_PROMPT_DIGEST, "prompt-v1");
    }

    // ------------------------------------------------------------ 夹具

    /** 记录每次请求并按预置队列回响应；队列用完即重复最后一个。 */
    private static final class RecordingTransport implements MasterDataWriteBackClient.Transport {
        private final Deque<MasterDataWriteBackClient.Response> scripted = new ArrayDeque<>();
        private final List<String> methods = new ArrayList<>();
        private final List<String> urls = new ArrayList<>();
        private final List<String> bodies = new ArrayList<>();
        private final List<Map<String, String>> headers = new ArrayList<>();
        private MasterDataWriteBackClient.Response fallback;
        private RuntimeException boom;

        void always(int status, String body) {
            fallback = new MasterDataWriteBackClient.Response(status, body);
        }

        void next(int status, String body) {
            scripted.addLast(new MasterDataWriteBackClient.Response(status, body));
        }

        void unreachable() {
            boom = new RuntimeException("Connection refused (测试夹具：模拟院内主数据服务不可达)");
        }

        int callCount() {
            return methods.size();
        }

        @Override
        public MasterDataWriteBackClient.Response send(String method, String url, String body,
                                                       Map<String, String> h) throws Exception {
            methods.add(method);
            urls.add(url);
            bodies.add(body);
            headers.add(h);
            if (boom != null) {
                throw boom;
            }
            if (!scripted.isEmpty()) {
                return scripted.pollFirst();
            }
            return fallback;
        }
    }

    private PublishCommand command() {
        return new PublishCommand(
                CODE, 1,
                List.of(new PublishCommand.MappingElement("v_report_ipd", 7, "入院人数",
                        "urn:example:vendor-code", "sha1:0a1b2c3d")),
                List.of(new PublishCommand.FieldSemantics("adm_cnt", "人次", "按办理入院手续的去重人数计")),
                "zhang@his", Instant.parse("2026-03-02T01:20:00Z"), "idem-key-001");
    }

    private MasterDataPublishService serviceFor(RecordingTransport transport, String baseUrl) {
        WriteBackReplayQueue queue = new WriteBackReplayQueue();
        MasterDataWriteBackClient client =
                MasterDataWriteBackClient.of(baseUrl, TOKEN, java.time.Duration.ofSeconds(2), transport);
        return new MasterDataPublishService(client, workflow, queue);
    }

    private CaliberStatus currentStatus() {
        return workflow.findCaliber(CODE, 1).status();
    }

    private boolean publishAuditExists() {
        return workflow.replay(CODE).stream()
                .anyMatch(a -> CaliberAuditEntry.ACTION_PUBLISH.equals(a.action()));
    }

    // ------------------------------------------------- 三态之一：200 已发布

    @Test
    @DisplayName("200：三端点全部成功后才置已发布，本地状态落在 已发布，且不进重放队列")
    void success_advancesLocalStatusToPublishedOnlyAfterWriteBack() {
        RecordingTransport transport = new RecordingTransport();
        transport.always(200, "{\"accepted\":true}");

        MasterDataPublishService service = serviceFor(transport, BASE);
        MasterDataPublishService.PublishOutcome outcome = service.publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-03-02 确认");

        assertTrue(outcome.published(), "写回全成功才允许置已发布");
        assertFalse(outcome.replayed());
        assertEquals("", outcome.errorCode());
        assertEquals(3, outcome.steps().size(), "1 条映射元素 + 字段语义 + 口径版本 = 3 步");
        assertTrue(outcome.steps().stream().allMatch(WriteBackResult::isOk));
        assertEquals(CaliberStatus.PUBLISHED, currentStatus(), "本地状态必须是 已发布");
        assertTrue(publishAuditExists(), "已发布必须留下审计行");
        assertEquals(0, service.replayQueue().size(), "写回成功不产生待重放条目");

        assertEquals(3, transport.callCount());
        assertEquals("PUT", transport.methods.get(0));
        assertTrue(transport.urls.get(0).startsWith(BASE + "/api/dict/metric-mapping/"),
                "端点 1 必须是 metric-mapping，实际=" + transport.urls.get(0));
        assertTrue(transport.urls.get(0).contains(CODE + "-v1-c7"), "映射 id 应可由口径+版本+列序反查");
        assertEquals("POST", transport.methods.get(1));
        assertEquals(BASE + "/api/dict/field-semantics", transport.urls.get(1));
        assertEquals("POST", transport.methods.get(2));
        assertEquals(BASE + "/api/dict/metric/" + CODE + "/versions", transport.urls.get(2));

        // 字段规范逐项落到请求体
        assertTrue(transport.bodies.get(0).contains("\"confirmedBy\":\"zhang@his\""));
        assertTrue(transport.bodies.get(0).contains("\"sampleFingerprint\":\"sha1:0a1b2c3d\""));
        assertTrue(transport.bodies.get(1).contains("\"semanticType\":\"人次\""));
        assertTrue(transport.bodies.get(2).contains("\"version\":1"));
    }

    // ------------------------------------------------- 三态之二：4xx 保持待确认

    @Test
    @DisplayName("400：主数据服务拒绝写回，本地状态仍为 待确认，进重放队列入口，且不写发布审计行")
    void clientError_keepsPendingConfirmAndEntersReplayQueue() {
        RecordingTransport transport = new RecordingTransport();
        transport.always(400, "{\"message\":\"column 7 already mapped by caliber MT-IN-003\"}");

        MasterDataPublishService service = serviceFor(transport, BASE);
        DictionaryException e = assertThrows(DictionaryException.class, () -> service.publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-03-02 确认"));

        assertEquals(DictionaryErrorCode.DICT_CLIENT_ERROR, e.errorCode());
        assertTrue(e.getMessage().contains("保持「待确认」"), "错误消息须说明口径仍停在待确认，实际=" + e.getMessage());
        assertTrue(e.getMessage().contains("待重放"), "错误消息须说明已登记待重放");
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus(), "4xx 绝不允许提前置已发布");
        assertFalse(publishAuditExists(), "写回失败不得留下发布审计行");
        assertEquals(1, service.replayQueue().size(), "失败须进重放队列入口");
        assertEquals(DictionaryErrorCode.DICT_CLIENT_ERROR.name(),
                service.replayQueue().byCaliber(CODE).get(0).errorCode());
        assertEquals(1, transport.callCount(), "第一个端点失败即中止，不该继续往后发");
    }

    // ------------------------------------------------- 三态之三：5xx 保持待确认

    @Test
    @DisplayName("500：主数据服务内部错误，本地状态仍为 待确认，进重放队列入口")
    void serverError_keepsPendingConfirmAndEntersReplayQueue() {
        RecordingTransport transport = new RecordingTransport();
        transport.always(500, "{\"message\":\"internal error: master-data index locked\"}");

        MasterDataPublishService service = serviceFor(transport, BASE);
        DictionaryException e = assertThrows(DictionaryException.class, () -> service.publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-03-02 确认"));

        assertEquals(DictionaryErrorCode.DICT_SERVER_ERROR, e.errorCode());
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus(), "5xx 绝不允许提前置已发布");
        assertEquals(1, service.replayQueue().size());
        assertFalse(publishAuditExists());
        assertEquals(1, transport.callCount());
    }

    @Test
    @DisplayName("连不通：状态保持 待确认，进重放队列入口")
    void unreachable_keepsPendingConfirmAndEntersReplayQueue() {
        RecordingTransport transport = new RecordingTransport();
        transport.unreachable();

        MasterDataPublishService service = serviceFor(transport, BASE);
        DictionaryException e = assertThrows(DictionaryException.class, () -> service.publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-03-02 确认"));

        assertEquals(DictionaryErrorCode.DICT_UNREACHABLE, e.errorCode());
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertEquals(1, service.replayQueue().size());
    }

    @Test
    @DisplayName("200 但 accepted=false：对端并未落库，不予认定写回成功")
    void acceptedFalse_isNotTreatedAsSuccess() {
        RecordingTransport transport = new RecordingTransport();
        transport.always(200, "{\"accepted\":false,\"message\":\"网关已受理，主数据落库失败\"}");

        MasterDataPublishService service = serviceFor(transport, BASE);
        DictionaryException e = assertThrows(DictionaryException.class, () -> service.publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-03-02 确认"));

        assertEquals(DictionaryErrorCode.DICT_RESPONSE_MALFORMED, e.errorCode());
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertEquals(1, service.replayQueue().size());
    }

    // -------------------------------------------------------- 未接入主数据服务

    @Test
    @DisplayName("未配置 DICT_WRITE_BASE_URL：返回 DICT_NOT_CONFIGURED，口径保持待确认，且一个请求都不发")
    void notConfigured_returnsDictNotConfiguredAndSendsNothing() {
        RecordingTransport transport = new RecordingTransport();
        transport.always(200, "{\"accepted\":true}");

        MasterDataPublishService service = serviceFor(transport, "");   // 环境变量未设置
        assertFalse(MasterDataWriteBackClient.of("", TOKEN, null, transport).configured());

        DictionaryException e = assertThrows(DictionaryException.class, () -> service.publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-03-02 确认"));

        assertEquals(DictionaryErrorCode.DICT_NOT_CONFIGURED, e.errorCode());
        assertTrue(e.getMessage().contains("院内主数据服务"), "界面提示须说明需接入院内主数据服务，实际=" + e.getMessage());
        assertTrue(e.getMessage().contains(MasterDataWriteBackClient.ENV_BASE_URL),
                "提示须指明凭据位来自环境变量 " + MasterDataWriteBackClient.ENV_BASE_URL
                        + "，实际=" + e.getMessage());
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus(), "未接入不得置已发布");
        assertEquals(0, transport.callCount(), "未接入不得发起任何请求");
        assertEquals(0, service.replayQueue().size(), "未接入属配置缺陷，不是待重放条目");
        assertFalse(publishAuditExists());
    }

    // ------------------------------------------------------ 字段规范：不发请求

    @Test
    @DisplayName("字段规范缺一：拒绝发送请求，本地状态保持 待确认")
    void missingFieldSpec_neverSendsRequest() {
        RecordingTransport transport = new RecordingTransport();
        transport.always(200, "{\"accepted\":true}");
        MasterDataPublishService service = serviceFor(transport, BASE);

        PublishCommand ok = command();

        // 口径编码
        DictionaryException noCode = assertThrows(DictionaryException.class, () -> service.publish(
                new PublishCommand(null, 1, ok.mappings(), ok.fieldSemantics(),
                        ok.confirmer(), ok.confirmedAt(), ok.idempotencyKey()),
                TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note"));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, noCode.errorCode());

        // 版本号
        DictionaryException noVersion = assertThrows(DictionaryException.class, () -> service.publish(
                new PublishCommand(CODE, 0, ok.mappings(), ok.fieldSemantics(),
                        ok.confirmer(), ok.confirmedAt(), ok.idempotencyKey()),
                TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note"));
        assertEquals(DictionaryErrorCode.INVALID_FIELD, noVersion.errorCode());

        // 映射元素
        DictionaryException noMapping = assertThrows(DictionaryException.class, () -> service.publish(
                new PublishCommand(CODE, 1, List.of(), ok.fieldSemantics(),
                        ok.confirmer(), ok.confirmedAt(), ok.idempotencyKey()),
                TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note"));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, noMapping.errorCode());

        // 字段语义
        DictionaryException noSemantics = assertThrows(DictionaryException.class, () -> service.publish(
                new PublishCommand(CODE, 1, ok.mappings(), List.of(),
                        ok.confirmer(), ok.confirmedAt(), ok.idempotencyKey()),
                TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note"));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, noSemantics.errorCode());

        // 确认人
        DictionaryException noConfirmer = assertThrows(DictionaryException.class, () -> service.publish(
                new PublishCommand(CODE, 1, ok.mappings(), ok.fieldSemantics(),
                        " ", ok.confirmedAt(), ok.idempotencyKey()),
                TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note"));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, noConfirmer.errorCode());

        // 确认时间
        DictionaryException noTime = assertThrows(DictionaryException.class, () -> service.publish(
                new PublishCommand(CODE, 1, ok.mappings(), ok.fieldSemantics(),
                        ok.confirmer(), null, ok.idempotencyKey()),
                TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note"));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, noTime.errorCode());

        assertEquals(0, transport.callCount(), "任一必填项缺失都不得发出请求");
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertEquals(0, service.replayQueue().size(), "字段不全属本地缺陷，不入重放队列");
    }

    // --------------------------------------------------------------- 凭据纪律

    @Test
    @DisplayName("令牌只走 Authorization 头、不入消息；未配置令牌时不发该头")
    void tokenOnlyTravelsInAuthorizationHeaderAndNeverLeaks() {
        RecordingTransport withToken = new RecordingTransport();
        withToken.always(400, "{\"message\":\"rejected\"}");
        MasterDataPublishService service = serviceFor(withToken, BASE);
        DictionaryException e = assertThrows(DictionaryException.class, () -> service.publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note"));
        assertEquals("Bearer " + TOKEN, withToken.headers.get(0).get("Authorization"));
        assertEquals("idem-key-001", withToken.headers.get(0).get("Idempotency-Key"));
        assertFalse(e.getMessage().contains(TOKEN), "错误消息不得出现令牌明文");
        assertFalse(withToken.bodies.get(0).contains(TOKEN), "请求体不得出现令牌明文");

        RecordingTransport noToken = new RecordingTransport();
        noToken.always(200, "{\"accepted\":true}");
        MasterDataWriteBackClient client =
                MasterDataWriteBackClient.of(BASE, "", java.time.Duration.ofSeconds(2), noToken);
        assertTrue(client.configured());
        assertNotNull(client.putMapping(command(), command().mappings().get(0)));
        assertFalse(noToken.headers.get(0).containsKey("Authorization"),
                "未配置令牌时不得凭空发 Authorization 头");
    }

    // ------------------------------------------------------ 非人工路径与错状态

    @Test
    @DisplayName("非人工确认路径与错误状态：写回之前就拦下，一个请求都不发")
    void nonHumanInitiatorAndWrongStatus_areRejectedBeforeAnyRequest() {
        RecordingTransport transport = new RecordingTransport();
        transport.always(200, "{\"accepted\":true}");
        MasterDataPublishService service = serviceFor(transport, BASE);

        DictionaryException model = assertThrows(DictionaryException.class, () -> service.publish(
                command(), TransitionInitiator.MODEL_OUTPUT, "model",
                BasisDigest.KIND_PROMPT_DIGEST, "prompt-v1"));
        assertEquals(DictionaryErrorCode.NON_HUMAN_TRANSITION_REJECTED, model.errorCode());
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertEquals(0, transport.callCount());

        // 先把口径推到已发布，再来一次发布：状态不对，发请求前就拦
        service.publish(command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note");
        assertEquals(3, transport.callCount());
        DictionaryException illegal = assertThrows(DictionaryException.class, () -> service.publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "note"));
        assertEquals(DictionaryErrorCode.ILLEGAL_TRANSITION, illegal.errorCode());
        assertEquals(3, transport.callCount(), "状态不对时不得再发一次写回");
    }
}