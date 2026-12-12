package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.events.MetricEvent;
import com.hospital.metricdict.events.MetricEventChannel;
import com.hospital.metricdict.events.MetricEventType;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 幂等键与并发确认乐观锁验收。
 *
 * <p>钉住四条硬规则：
 * <ol>
 *   <li>同一把幂等键连续投递 3 次，库里仍只有 1 条在册确认，后两次返回幂等命中；</li>
 *   <li>口径改版是新的一次投递，须由界面带 {@code expectedRowVersion} 显式顶替，不能默默改口径；</li>
 *   <li>两个并发确认同一条映射，其一成功其一返回 {@code CONFLICT}，先到者的结论不被覆盖；</li>
 *   <li>冲突必须以事件形式让冲突方当场看见当前态（谁、哪版口径、第几版行版本）。</li>
 * </ol>
 *
 * <p>测试走内存库（{@code jdbc:h2:mem:}），只存在于测试数据层，不写任何真实院内库。
 */
class IdempotencyConcurrencyTest {

    private static final String VIEW = "v_fee_detail";
    private static final String COL = "费用类别";
    private static final String FP = SampleNormalizer.fingerprint(List.of("西药费", "中成药费"));
    private static final String USER_A = "统计员甲";
    private static final String USER_B = "统计员乙";

    private static final Clock FIXED =
            Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);

    private MappingConfirmationRepository repo;
    private MetricEventChannel channel;
    private MappingConfirmService service;

    @BeforeEach
    void setUp() throws SQLException {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:idem-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        repo = new MappingConfirmationRepository(ds);
        repo.initSchema();
        // 两个线程真的同时写同一行时，H2 默认的锁等待只有秒级；放宽它，
        // 让「等锁等超时」不会先于「CAS 没命中」发生，否则测的就不是本产品那道 CAS 了。
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("SET DEFAULT_LOCK_TIMEOUT 10000");
        }
        channel = new MetricEventChannel(FIXED);
        service = new MappingConfirmService(repo, channel, FIXED);
    }

    // -------------------------------------------------------------- 幂等键

    @Test
    @DisplayName("幂等键：分量不同即为不同投递，四个分量各自都能把键分开")
    void idempotencyKeySeparatesByEachComponent() {
        String base = SampleNormalizer.sha1("base");
        IdempotencyKey k = IdempotencyKey.of(VIEW, COL, base, "C001", 1);

        assertNotEquals(k, IdempotencyKey.of(VIEW + "_2", COL, base, "C001", 1));
        assertNotEquals(k, IdempotencyKey.of(VIEW, COL + "_2", base, "C001", 1));
        assertNotEquals(k, IdempotencyKey.of(VIEW, COL, SampleNormalizer.sha1("别的形态"), "C001", 1));
        assertNotEquals(k, IdempotencyKey.of(VIEW, COL, base, "C002", 1));
        assertNotEquals(k, IdempotencyKey.of(VIEW, COL, base, "C001", 2));
        // 同参数必得同一把键：重投在不同进程、不同 JVM 上算出来也要一样
        assertEquals(k, IdempotencyKey.of(VIEW, COL, base, "C001", 1));
        assertTrue(k.sameAs(IdempotencyKey.of(VIEW, COL, base, "C001", 1)));
        assertFalse(k.sameAs(null));
    }

    @Test
    @DisplayName("幂等键：分量拼接不串味（ab|c 与 a|bc 不得撞成同一把键）")
    void idempotencyKeySeparatorPreventsComponentSmearing() {
        String fp = SampleNormalizer.sha1("f");
        assertNotEquals(IdempotencyKey.of("ab", "c", fp, "C001", 1),
                IdempotencyKey.of("a", "bc", fp, "C001", 1));
    }

    @Test
    @DisplayName("幂等键：缺分量不得静默算出一把能用的键")
    void idempotencyKeyRejectsMissingComponent() {
        DictionaryException ex = assertThrows(DictionaryException.class,
                () -> IdempotencyKey.of(VIEW, "  ", FP, "C001", 1));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, ex.errorCode());
        assertTrue(ex.getMessage().contains("报表列名"));

        assertEquals(DictionaryErrorCode.INVALID_FIELD, assertThrows(DictionaryException.class,
                () -> IdempotencyKey.of(VIEW, COL, FP, "C001", 0)).errorCode());
    }

    // -------------------------------------------------------------- 重复投递

    @Test
    @DisplayName("重复投递：同一幂等键连续投 3 次，已确认记录仍为 1 条，后两次返回幂等命中")
    void sameKeyDeliveredThreeTimesKeepsOneRecord() {
        MappingConfirmService.ConfirmOutcome first = service.confirm(request(USER_A, 1, null));
        MappingConfirmService.ConfirmOutcome second = service.confirm(request(USER_A, 1, null));
        MappingConfirmService.ConfirmOutcome third = service.confirm(request(USER_A, 1, null));

        assertEquals(MappingConfirmService.Kind.PUBLISHED, first.kind());
        assertTrue(second.hit());
        assertTrue(third.hit());

        // 硬验收：库里有且只有 1 条在册确认，不是 3 条
        assertEquals(1, repo.countConfirmedRecords());
        MappingConfirmation inForce = repo.findByTriple(VIEW, 1, COL).orElseThrow();
        assertEquals(first.current().idempotencyKey(), inForce.idempotencyKey());
        assertEquals(USER_A, inForce.confirmedBy());
        assertEquals(MappingConfirmation.INITIAL_ROW_VERSION, inForce.rowVersion());

        // 幂等命中不带任何状态变化，因此不该往事件通道里灌事件把真实变化淹掉
        assertEquals(1, channel.recentEvents().size());
        assertEquals(MetricEventType.MAPPING_CONFIRMED, channel.recentEvents().get(0).type());
    }

    @Test
    @DisplayName("重复投递：口径改版是新的一次投递，须由界面带行版本显式顶替")
    void newCaliberVersionSupersedesOnlyWhenRowVersionProvided() {
        service.confirm(request(USER_A, 1, null));

        // 界面没刷新（expectedRowVersion 仍为空）就改口径：判冲突，不覆盖
        MappingConfirmService.ConfirmOutcome blind = service.confirm(request(USER_B, 2, null));
        assertTrue(blind.conflicted());
        assertEquals(DictionaryErrorCode.CONFLICT.name(), blind.errorCode());
        assertEquals(1, repo.countConfirmedRecords());
        assertEquals(USER_A, repo.findByTriple(VIEW, 1, COL).orElseThrow().confirmedBy());

        // 界面已看见当前态（第 1 版）再改口径：顶替成功，行版本 +1
        MappingConfirmService.ConfirmOutcome aware = service.confirm(request(USER_B, 2, 1L));
        assertEquals(MappingConfirmService.Kind.PUBLISHED, aware.kind());
        MappingConfirmation inForce = repo.findByTriple(VIEW, 1, COL).orElseThrow();
        assertEquals(2, inForce.caliberVersion());
        assertEquals(USER_B, inForce.confirmedBy());
        assertEquals(2L, inForce.rowVersion());
        assertEquals(1, repo.countConfirmedRecords());
    }

    // -------------------------------------------------------------- 并发确认

    @Test
    @DisplayName("并发确认：两个线程同时确认同一条映射，其一成功其一返回 CONFLICT，库中仅一条")
    void twoConcurrentConfirmationsOneWinsOneConflicts() throws Exception {
        CyclicBarrier gate = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        MappingConfirmService.ConfirmOutcome[] results = new MappingConfirmService.ConfirmOutcome[2];
        // 两人抢的是同一条报表列，但提的是两个不同口径——因此是两笔不同的投递，
        // 不是同一笔的重投，撞出来的才是真冲突
        String[] users = {USER_A, USER_B};
        String[] calibers = {"C001", "C002"};

        try {
            for (int i = 0; i < 2; i++) {
                final int slot = i;
                pool.submit(() -> {
                    gate.await(10, TimeUnit.SECONDS);
                    // 两人各点各的口径，且界面都不知道对方是否已确认
                    results[slot] = service.confirm(request(users[slot], calibers[slot], 1, null));
                    return null;
                });
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "两个确认线程未在 30 秒内结束");
        } finally {
            pool.shutdownNow();
        }

        int published = 0;
        int conflicted = 0;
        MappingConfirmation winner = null;
        for (MappingConfirmService.ConfirmOutcome outcome : results) {
            assertNotNull(outcome, "两个并发确认都应给出结局");
            if (outcome.kind() == MappingConfirmService.Kind.PUBLISHED) {
                published++;
                winner = outcome.current();
            } else if (outcome.conflicted()) {
                conflicted++;
            }
        }
        assertEquals(1, published, "同一列的并发确认只应有一个成功");
        assertEquals(1, conflicted, "另一个必须拿到 CONFLICT");

        // 硬验收：库中仅一条已确认记录，且就是先到者的那条，冲突方没顶掉它
        assertEquals(1, repo.countConfirmedRecords());
        MappingConfirmation inForce = repo.findByTriple(VIEW, 1, COL).orElseThrow();
        assertEquals(winner.confirmedBy(), inForce.confirmedBy());
        assertEquals(winner.caliberCode(), inForce.caliberCode());
        assertEquals(MappingConfirmation.INITIAL_ROW_VERSION, inForce.rowVersion());
    }

    @Test
    @DisplayName("并发确认：行版本过期（界面看着旧态）不得覆盖在册结论")
    void staleRowVersionDoesNotOverwrite() {
        service.confirm(request(USER_A, 1, null));
        service.confirm(request(USER_B, 2, 1L));

        MappingConfirmService.ConfirmOutcome stale = service.confirm(request(USER_A, 3, 1L));
        assertTrue(stale.conflicted());
        assertEquals(DictionaryErrorCode.CONFLICT.name(), stale.errorCode());
        assertEquals(2, stale.current().caliberVersion());
        assertEquals(2L, stale.current().rowVersion());

        assertEquals(1, repo.countConfirmedRecords());
        assertEquals(USER_B, repo.findByTriple(VIEW, 1, COL).orElseThrow().confirmedBy());
    }

    @Test
    @DisplayName("冲突语义：冲突方拿到的当前态就是库里的在册结论")
    void conflictCarriesCurrentInForceState() {
        service.confirm(request(USER_A, 1, null));
        MappingConfirmService.ConfirmOutcome conflict = service.confirm(request(USER_B, 7, null));

        assertTrue(conflict.conflicted());
        assertNotNull(conflict.current());
        assertEquals(USER_A, conflict.current().confirmedBy());
        assertEquals(1, conflict.current().caliberVersion());
        assertEquals(FIXED.instant(), conflict.current().confirmedAt());
        assertEquals(1L, conflict.current().rowVersion());
    }

    // -------------------------------------------------------------- 界面语义

    @Test
    @DisplayName("界面语义：冲突推 MAPPING_CONFLICT，明细带上当前态与错误码")
    void conflictEventCarriesCurrentState() {
        service.confirm(request(USER_A, 1, null));
        long seqAfterFirst = channel.currentSeq();

        service.confirm(request(USER_B, 9, null));

        List<MetricEvent> pushed = channel.recentEvents().stream()
                .filter(e -> e.seq() > seqAfterFirst)
                .toList();
        assertEquals(1, pushed.size());
        MetricEvent event = pushed.get(0);
        assertEquals(MetricEventType.MAPPING_CONFLICT, event.type());
        assertEquals("bad", event.type().severity());
        assertTrue(event.summary().contains("冲突"));

        Map<String, Object> detail = event.detail();
        assertEquals(DictionaryErrorCode.CONFLICT.name(), detail.get("errorCode"));
        assertEquals("C001", detail.get("currentCaliberCode"));
        assertEquals(USER_A, detail.get("currentConfirmedBy"));
        assertEquals(1L, detail.get("currentRowVersion"));
        assertEquals(VIEW, detail.get("viewName"));
        assertEquals(COL, detail.get("colName"));
        assertNotNull(detail.get("currentConfirmedAt"));
    }

    @Test
    @DisplayName("界面语义：确认成功推 MAPPING_CONFIRMED，幂等命中与冲突各自不串台")
    void confirmedEventDetailMatchesInForceRecord() {
        service.confirm(request(USER_A, 1, null));
        MetricEvent first = channel.recentEvents().get(0);
        assertEquals(MetricEventType.MAPPING_CONFIRMED, first.type());
        assertEquals("ok", first.type().severity());
        assertEquals("C001", first.detail().get("caliberCode"));
        assertEquals(USER_A, first.detail().get("confirmedBy"));
        assertEquals(1L, first.detail().get("rowVersion"));

        // 重投不推、冲突推 conflict，两种都不许再冒出一次「确认成功」
        service.confirm(request(USER_A, 1, null));
        service.confirm(request(USER_B, 2, null));
        List<MetricEvent> all = channel.recentEvents();
        assertEquals(2, all.size());
        assertEquals(MetricEventType.MAPPING_CONFIRMED, all.get(0).type());
        assertEquals(MetricEventType.MAPPING_CONFLICT, all.get(1).type());
    }

    @Test
    @DisplayName("界面语义：SSE 补发的最后一条就是刚发生的冲突，序号连续不重不漏")
    void conflictReachesLateSubscriber() {
        service.confirm(request(USER_A, 1, null));
        long afterFirst = channel.currentSeq();
        service.confirm(request(USER_B, 2, null));

        List<MetricEvent> got = new ArrayList<>();
        MetricEventChannel.EventSink sink = channel.subscribe(afterFirst);
        sink.bind(got::add);
        assertEquals(1, sink.drain());
        assertEquals(1, got.size());
        assertEquals(MetricEventType.MAPPING_CONFLICT, got.get(0).type());
        assertEquals(channel.currentSeq(), sink.lastDeliveredSeq());
    }

    @Test
    @DisplayName("未配置确认库时服务不受理确认，不静默吞下这次点击")
    void serviceRefusesWithoutRepository() {
        DictionaryException ex = assertThrows(DictionaryException.class,
                () -> new MappingConfirmService(null, channel, FIXED));
        assertEquals(DictionaryErrorCode.DB_NOT_CONFIGURED, ex.errorCode());
    }

    @Test
    @DisplayName("在册记录清单：按确认时间升序，供界面列当前态")
    void findAllListsInForceRecords() {
        service.confirm(request(USER_A, 1, null));
        service.confirm(request(USER_B, 2, 1L));

        List<MappingConfirmation> all = repo.findAll();
        assertEquals(1, all.size());
        assertEquals(USER_B, all.get(0).confirmedBy());
        assertEquals(2, all.get(0).caliberVersion());
        assertEquals(2L, all.get(0).rowVersion());
        assertEquals(MappingConfirmation.STATUS, "CONFIRMED");
    }

    // -------------------------------------------------------------- 工具

    private static MappingConfirmService.ConfirmRequest request(String user, int caliberVersion, Long expectedRowVersion) {
        return request(user, "C001", caliberVersion, expectedRowVersion);
    }

    private static MappingConfirmService.ConfirmRequest request(String user, String caliberCode,
                                                                int caliberVersion, Long expectedRowVersion) {
        return new MappingConfirmService.ConfirmRequest(VIEW, 1, COL, FP,
                caliberCode, caliberVersion, user, expectedRowVersion == null ? null : expectedRowVersion.intValue());
    }
}