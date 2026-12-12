package com.hospital.metricdict.integration;

import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.caliber.CaliberWorkflowService;
import com.hospital.metricdict.caliber.TransitionInitiator;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.MappingConfirmationRepository;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 19：写回失败重放队列与重试。
 *
 * <p>要守住的四条不变量：
 * <ol>
 *   <li><b>重放不产生新的确认</b>：请求体里带的是<b>原确认人</b>与<b>原确认时间</b>，
 *       幂等键也不变；对端看到的是当初那一下确认的再投递，不是第二次确认。
 *       落地后 {@code mapping_confirmation} 不新增行。</li>
 *   <li><b>写回没成功就不许动本地状态</b>：失败期间口径一直停在「待确认」，
 *       重放成功之后才置「已发布」。</li>
 *   <li><b>重试有上限</b>：连着失败达上限就标 {@code needs_human} 并停止自动重试，
 *       此时的再次重试一个请求都不发。</li>
 *   <li><b>队列落库</b>：服务重启后未完成条目仍在，新进程不重新问一遍人就能重放。</li>
 * </ol>
 *
 * <p><b>替身边界（勿当成最终集成面）</b>：HTTP 往返由注入的
 * {@link MasterDataWriteBackClient.Transport} 夹具接管；入队、恢复、重试上限、
 * 幂等、状态推进走的都是真实产品代码。正式对接位仍是环境变量
 * {@code DICT_WRITE_BASE_URL} / {@code DICT_WRITE_TOKEN} 指的真实院内主数据端点，
 * <b>本轮未实连任何院内生产服务</b>；H2 只是本地字典库替身，不是院内生产库。
 */
@DisplayName("写回失败重放队列：入队、重试沿用原确认人、上限升级、重启恢复")
class ReplayQueueTest {

    private static final String CODE = "MT-IN-001";
    private static final String BASE = "https://md.example-hospital.local";
    private static final String TOKEN = "token-from-env-placeholder";
    private static final String CONFIRMER = "zhang@his";
    private static final Instant CONFIRMED_AT = Instant.parse("2026-03-02T01:20:00Z");
    private static final String IDEM_KEY = "idem-key-001";

    private DataSource ds;
    private CaliberRepository calibers;
    private CaliberWorkflowService workflow;
    private MappingConfirmationRepository confirmations;
    private WriteBackReplayQueueRepository replayRepo;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        // 每个用例一个独立的库，避免用例之间互相看见对方登记的条目；
        // DB_CLOSE_DELAY=-1 让库在本用例内跨连接存活，重启用例才能重新打开它。
        dataSource.setURL("jdbc:h2:mem:replay-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        ds = dataSource;

        calibers = new CaliberRepository(ds);
        calibers.initSchema();
        CaliberAuditRepository audits = new CaliberAuditRepository(ds);
        audits.initSchema();
        workflow = new CaliberWorkflowService(calibers, audits);
        workflow.initSchema();
        confirmations = new MappingConfirmationRepository(ds);
        confirmations.initSchema();
        replayRepo = new WriteBackReplayQueueRepository(ds);
        replayRepo.initSchema();

        calibers.save(Caliber.builder()
                .caliberCode(CODE)
                .version(1)
                .caliberName("住院人次")
                .caliberText("统计期内办理入院手续的人次")
                .effectiveFrom(LocalDate.of(2026, 1, 1))
                .status(CaliberStatus.PROPOSED)
                .build());
        workflow.setStatus(CODE, 1, CaliberStatus.PENDING_CONFIRM, TransitionInitiator.MODEL_OUTPUT,
                "model", BasisDigest.KIND_PROMPT_DIGEST, "prompt-v1");
    }

    // ---------------------------------------------------------------- 夹具

    /** 记录每次请求并按预置队列回响应；队列用完即重复最后一个。 */
    private static final class RecordingTransport implements MasterDataWriteBackClient.Transport {
        private final Deque<MasterDataWriteBackClient.Response> scripted = new ArrayDeque<>();
        private final List<String> bodies = new ArrayList<>();
        private final List<Map<String, String>> headers = new ArrayList<>();
        private int calls;
        private MasterDataWriteBackClient.Response fallback;

        void always(int status, String body) {
            fallback = new MasterDataWriteBackClient.Response(status, body);
        }

        void next(int status, String body) {
            scripted.addLast(new MasterDataWriteBackClient.Response(status, body));
        }

        int callCount() {
            return calls;
        }

        @Override
        public MasterDataWriteBackClient.Response send(String method, String url, String body,
                                                       Map<String, String> h) {
            calls++;
            bodies.add(body);
            headers.add(h);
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
                CONFIRMER, CONFIRMED_AT, IDEM_KEY);
    }

    private WriteBackReplayQueue durableQueue() {
        WriteBackReplayQueue queue = new WriteBackReplayQueue(replayRepo);
        queue.initSchema();
        return queue;
    }

    private MasterDataPublishService service(RecordingTransport transport, WriteBackReplayQueue queue) {
        MasterDataWriteBackClient client =
                MasterDataWriteBackClient.of(BASE, TOKEN, Duration.ofSeconds(2), transport);
        return new MasterDataPublishService(client, workflow, queue);
    }

    /** 走一次真实发布，让队列被真正的失败路径填上（而不是手工塞条目）。 */
    private void publishAndFail(RecordingTransport transport, WriteBackReplayQueue queue, int status, String body) {
        transport.always(status, body);
        DictionaryException e = assertThrows(DictionaryException.class, () -> service(transport, queue).publish(
                command(), TransitionInitiator.HUMAN_CONFIRM, CONFIRMER,
                BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-03-02 确认"));
        assertEquals(status == 500 ? DictionaryErrorCode.DICT_SERVER_ERROR : DictionaryErrorCode.DICT_CLIENT_ERROR,
                e.errorCode());
    }

    private CaliberStatus currentStatus() {
        return workflow.findCaliber(CODE, 1).status();
    }

    // ------------------------------------------------- 1. 失败入队，状态不动

    @Test
    @DisplayName("500：条目带幂等键/错误码/响应摘要/首次失败时间/尝试次数入队，本地状态保持 待确认")
    void serverError_enqueuesEntryWithEvidenceAndKeepsPendingConfirm() {
        WriteBackReplayQueue queue = durableQueue();
        RecordingTransport transport = new RecordingTransport();
        publishAndFail(transport, queue, 500,
                "{\"message\":\"internal error: master-data index locked\"}");

        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus(), "写回失败绝不允许提前置已发布");
        assertEquals(1, queue.size(), "失败必须留下待重放条目");

        WriteBackReplayQueue.PendingWriteBack entry = queue.pending(CODE, 1).orElseThrow();
        assertEquals(IDEM_KEY, entry.idempotencyKey(), "一把幂等键 = 一笔投递，重放要用回同一把");
        assertEquals(DictionaryErrorCode.DICT_SERVER_ERROR.name(), entry.errorCode());
        assertTrue(entry.responseDigest().contains("master-data index locked"),
                "响应摘要须留给人判断原因，实际=" + entry.responseDigest());
        assertEquals(1, entry.attempts(), "首次投递本身算第 1 次尝试");
        assertEquals(WriteBackReplayQueue.DEFAULT_MAX_ATTEMPTS, entry.maxAttempts());
        assertFalse(entry.needsHuman());
        assertTrue(entry.retryable());
        assertEquals(1, entry.attemptLog().size(), "首次失败就要留下痕迹");
        assertTrue(entry.attemptLog().get(0).contains("第 1 次"));
        assertEquals(entry.enqueuedAt(), entry.lastAttemptAt(), "首条痕迹时刻 = 首次失败时刻");

        // 落库：换一条独立查询路径再读一次，证明不是只在内存对象里
        assertEquals(1, replayRepo.countPending());
        assertEquals(1, replayRepo.findByIdempotencyKey(IDEM_KEY).orElseThrow().attempts());
    }

    // ------------------------------- 2. 重试成功：沿用原确认人与原确认时间

    @Test
    @DisplayName("重放成功：本地置 已发布，请求体仍是原确认人/原确认时间/原幂等键，且不新增映射确认审计")
    void retrySuccess_reusesOriginalConfirmerAndTime() {
        WriteBackReplayQueue queue = durableQueue();
        RecordingTransport transport = new RecordingTransport();
        publishAndFail(transport, queue, 500, "{\"message\":\"internal error\"}");
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());

        int confirmationsBefore = confirmations.countConfirmedRecords();
        int publishAuditsBefore = workflow.replay(CODE).size();

        transport.always(200, "{\"accepted\":true}");
        MasterDataPublishService.PublishOutcome outcome = service(transport, queue).retry(CODE, 1);

        assertTrue(outcome.published(), "三端点全成才允许置已发布，实际文案=" + outcome.statusText());
        assertEquals(CaliberStatus.PUBLISHED, currentStatus());
        assertTrue(outcome.steps().size() == 3 && outcome.steps().stream().allMatch(WriteBackResult::isOk));

        // 关键：重放发出去的是当初那笔投递，不是新的一次确认
        assertEquals(4, transport.callCount(), "首次失败停在端点 1（1 次）+ 重放跑满 3 个端点");
        for (String body : transport.bodies.subList(1, transport.bodies.size())) {
            assertTrue(body.contains("\"confirmedBy\":\"" + CONFIRMER + "\""),
                    "重放必须沿用原确认人，实际=" + body);
            assertTrue(body.contains("\"confirmedAt\":\"" + CONFIRMED_AT + "\""),
                    "重放必须沿用原确认时间，实际=" + body);
        }
        assertEquals(IDEM_KEY, transport.headers.get(1).get("Idempotency-Key"), "幂等键不变");
        assertEquals(IDEM_KEY, transport.headers.get(3).get("Idempotency-Key"));

        assertEquals(confirmationsBefore, confirmations.countConfirmedRecords(),
                "重放不是一次新确认，不得新增映射确认审计行");
        assertEquals(publishAuditsBefore + 1, workflow.replay(CODE).size(), "只应新增一条发布审计");

        // 审计行的操作人写的是原确认人
        assertTrue(workflow.replay(CODE).stream()
                        .filter(a -> "PUBLISH".equals(a.action()))
                        .anyMatch(a -> CONFIRMER.equals(a.operator())),
                "发布审计的操作人必须是原确认人");

        assertEquals(0, queue.size(), "重放成功后队列里不再有未完成条目");
        assertEquals(1, queue.totalEnqueued(), "条目本身保留，便于核对这笔投递最终落没落地");
        WriteBackReplayQueue.PendingWriteBack settled = replayRepo.findByIdempotencyKey(IDEM_KEY).orElseThrow();
        assertTrue(settled.resolved());
        assertEquals(CONFIRMER, settled.confirmedBy());
        assertEquals(CONFIRMED_AT, settled.confirmedAt());
        assertEquals(2, settled.attempts(), "首次失败 + 重放成功 = 2 次尝试");
        assertEquals(2, settled.attemptLog().size(), "成功那一次也要留痕");
    }

    // ---------------------------------------- 3. 重试上限与 needs_human 升级

    @Test
    @DisplayName("连续失败达上限：条目标 needs-human 并停止自动重试，再次重试一个请求都不发")
    void repeatedFailure_escalatesToNeedsHumanAndRefusesFurtherRetry() {
        WriteBackReplayQueue queue = durableQueue();
        RecordingTransport transport = new RecordingTransport();
        publishAndFail(transport, queue, 500, "{\"message\":\"internal error: index locked\"}");

        transport.always(503, "{\"message\":\"service unavailable (attempt 2)\"}");
        MasterDataPublishService service = service(transport, queue);

        // 第 2 次尝试：未达上限，可继续
        MasterDataPublishService.PublishOutcome second = service.retry(CODE, 1);
        assertFalse(second.published());
        assertTrue(second.statusText().contains("剩余自动尝试 1 次"), "实际=" + second.statusText());
        WriteBackReplayQueue.PendingWriteBack afterSecond = queue.pending(CODE, 1).orElseThrow();
        assertEquals(2, afterSecond.attempts());
        assertFalse(afterSecond.needsHuman(), "第 2 次失败还没到上限");

        // 第 3 次尝试：达上限，升级为 needs_human
        transport.always(503, "{\"message\":\"service unavailable (attempt 3)\"}");
        MasterDataPublishService.PublishOutcome third = service.retry(CODE, 1);
        assertFalse(third.published());
        assertTrue(third.statusText().contains("须人工处理"), "实际=" + third.statusText());
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus(), "重放失败也不许动本地状态");

        WriteBackReplayQueue.PendingWriteBack escalated = queue.pending(CODE, 1).orElseThrow();
        assertTrue(escalated.needsHuman(), "连续失败达上限必须升级");
        assertFalse(escalated.retryable(), "升级后不再自动重试");
        assertEquals(3, escalated.attempts());
        assertEquals(3, escalated.attemptLog().size(), "全部尝试痕迹都要保留");
        assertTrue(escalated.attemptLog().get(2).contains("第 3 次"));
        assertTrue(String.join("\n", escalated.attemptLog()).contains("attempt 3"), "痕迹里能看到对端最后一次说了什么");

        // 升级后再次点重试：拒绝，且一个请求都不发
        int before = transport.callCount();
        DictionaryException e = assertThrows(DictionaryException.class, () -> service.retry(CODE, 1));
        assertEquals(DictionaryErrorCode.DICT_REPLAY_NEEDS_HUMAN, e.errorCode());
        assertTrue(e.getMessage().contains("自动重试已停止"), "实际=" + e.getMessage());
        assertEquals(before, transport.callCount(), "已达上限的条目不得再自动发请求");
        assertEquals(1, queue.needsHumanCount());
    }

    // ------------------------------------------------- 4. 重启后条目仍在

    @Test
    @DisplayName("服务重启：换一个全新的队列对象与仓储，未完成条目仍在队列中可见且可重放")
    void unfinishedEntrySurvivesRestartAndCanStillBeRetried() {
        WriteBackReplayQueue beforeRestart = durableQueue();
        RecordingTransport transport = new RecordingTransport();
        publishAndFail(transport, beforeRestart, 500, "{\"message\":\"internal error\"}");

        // 模拟重启：新的仓储对象 + 新的队列对象，重新打开同一个库
        WriteBackReplayQueueRepository reopened = new WriteBackReplayQueueRepository(ds);
        WriteBackReplayQueue afterRestart = new WriteBackReplayQueue(reopened);
        afterRestart.initSchema();

        assertEquals(1, afterRestart.size(), "重启后未完成条目必须还在，否则这笔账被悄悄抹掉了");
        assertTrue(afterRestart.durable());
        WriteBackReplayQueue.PendingWriteBack entry = afterRestart.pending(CODE, 1).orElseThrow();
        assertEquals(IDEM_KEY, entry.idempotencyKey());
        assertEquals(CONFIRMER, entry.confirmedBy(), "重启后仍能拿回原确认人");
        assertEquals(CONFIRMED_AT, entry.confirmedAt(), "重启后仍能拿回原确认时间");

        // 重启后不重新问人，直接重放
        transport.always(200, "{\"accepted\":true}");
        MasterDataPublishService.PublishOutcome outcome = service(transport, afterRestart).retry(CODE, 1);
        assertTrue(outcome.published(), "重启后的重放应当成功，实际=" + outcome.statusText());
        assertEquals(CaliberStatus.PUBLISHED, currentStatus());
        assertEquals(1, afterRestart.totalEnqueued(), "重启不应把同一笔投递登记成两笔");
    }

    // ------------------------------------------ 5. 无条目 / 重复登记的边界

    @Test
    @DisplayName("没有待重放条目时点重试：报 DICT_REPLAY_NOT_FOUND 且一个请求都不发")
    void retryWithoutEntry_failsFastAndSendsNothing() {
        WriteBackReplayQueue queue = durableQueue();
        RecordingTransport transport = new RecordingTransport();
        transport.always(200, "{\"accepted\":true}");

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> service(transport, queue).retry(CODE, 1));
        assertEquals(DictionaryErrorCode.DICT_REPLAY_NOT_FOUND, e.errorCode());
        assertEquals(0, transport.callCount(), "无条目不得凭空发请求");
    }

    @Test
    @DisplayName("同一把幂等键重复入队：返回库里那条，不新增也不刷高 attempts")
    void reEnqueueSameIdempotencyKey_isIdempotent() {
        WriteBackReplayQueue queue = durableQueue();
        PublishCommand cmd = command();
        WriteBackResult failed = WriteBackResult.failure("api/dict/metric-mapping/" + CODE + "-v1-c7",
                "PUT", 500, DictionaryErrorCode.DICT_SERVER_ERROR, "internal error: index locked");

        WriteBackReplayQueue.PendingWriteBack first = queue.enqueue(cmd, failed);
        WriteBackReplayQueue.PendingWriteBack second = queue.enqueue(cmd, failed);

        assertEquals(first.replayId(), second.replayId(), "一把键只对应一条条目");
        assertEquals(1, second.attempts(), "重复登记不得把失败次数刷高");
        assertEquals(1, queue.totalEnqueued());
        assertEquals(1, queue.size());
    }

    // ----------------------------------------------- 6. 内存装配仍然可用

    @Test
    @DisplayName("内存装配（未接院内字典库）：队列接口仍可独立工作，重放同样保留原确认人")
    void inMemoryQueueStillWorksWithoutHospitalDictionaryDb() {
        WriteBackReplayQueue memoryQueue = new WriteBackReplayQueue();
        assertFalse(memoryQueue.durable(), "内存装配不该自称落库");

        RecordingTransport transport = new RecordingTransport();
        publishAndFail(transport, memoryQueue, 500, "{\"message\":\"internal error\"}");
        assertEquals(1, memoryQueue.size());
        assertEquals(1, memoryQueue.byCaliber(CODE).size());

        transport.always(200, "{\"accepted\":true}");
        MasterDataPublishService.PublishOutcome outcome = service(transport, memoryQueue).retry(CODE, 1);
        assertTrue(outcome.published(), "实际=" + outcome.statusText());
        assertEquals(CaliberStatus.PUBLISHED, currentStatus());
        assertTrue(transport.bodies.get(1).contains("\"confirmedBy\":\"" + CONFIRMER + "\""));

        assertEquals(0, memoryQueue.size(), "重放成功后不再有未完成条目");
        assertEquals(1, memoryQueue.totalEnqueued(), "条目本身保留，便于核对这笔投递最终落没落地");
        assertEquals(1, memoryQueue.byCaliber(CODE).size(), "byCaliber 含已重放成功的条目，与落库装配口径一致");

        memoryQueue.clear();
        assertEquals(0, memoryQueue.totalEnqueued());
    }

    // --------------------------------------------- 7. 请求体不可还原时拒绝

    @Test
    @DisplayName("登记时的请求体被破坏：拒绝凭猜测重建写回内容，一个请求都不发")
    void corruptedCommandPayload_isRefusedRatherThanGuessed() {
        WriteBackReplayQueue queue = durableQueue();
        RecordingTransport transport = new RecordingTransport();
        publishAndFail(transport, queue, 500, "{\"message\":\"internal error\"}");
        int before = transport.callCount();

        // 直接把队列里那一行的请求体改成半截 JSON，模拟落库后内容被破坏
        // （走裸 JDBC 是故意的：command_json 在正常路径上任何时候都不该被改，
        //   这里要造的就是「库里那行已经坏了」这种异常现场）
        WriteBackReplayQueue.PendingWriteBack entry = queue.pending(CODE, 1).orElseThrow();
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE write_back_replay SET command_json = ? WHERE replay_id = ?")) {
            ps.setString(1, "{\"caliberCode\":\"" + CODE + "\"}");  // 缺确认人/确认时间/映射元素/字段语义
            ps.setLong(2, entry.replayId());
            assertEquals(1, ps.executeUpdate(), "夹具应当确实改到了那一行");
        } catch (SQLException e) {
            throw new AssertionError("构造坏数据失败", e);
        }

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> service(transport, queue).retry(CODE, 1));
        assertEquals(DictionaryErrorCode.DICT_REPLAY_PAYLOAD_LOST, e.errorCode());
        assertTrue(e.getMessage().contains("无法还原写回内容"), "实际=" + e.getMessage());
        assertEquals(before, transport.callCount(), "内容不可还原时宁可一次都不发，也不能发半截请求");
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertEquals(1, queue.pending(CODE, 1).orElseThrow().attempts(),
                "还原失败不消耗重试次数：它不是一次投递失败");
    }
}