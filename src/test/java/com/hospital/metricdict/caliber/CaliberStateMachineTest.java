package com.hospital.metricdict.caliber;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 口径状态机验收：四条非法迁移各被拒、模型路径不得推进状态、
 * 回滚产生新版本且不改写历史、审计可按 caliber_code 回放全部变更。
 *
 * <p>测试走内存库（jdbc:h2:mem:），只存在于测试数据层。
 */
class CaliberStateMachineTest {

    private static final String CODE = "MT-IN-001";

    private CaliberRepository repo;
    private CaliberAuditRepository auditRepo;
    private CaliberWorkflowService flow;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:statemachine-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        repo = new CaliberRepository(ds);
        auditRepo = new CaliberAuditRepository(ds);
        flow = new CaliberWorkflowService(repo, auditRepo);
        flow.initSchema();
    }

    private Caliber seed(CaliberStatus status, int version) {
        Caliber c = Caliber.builder()
                .caliberCode(CODE)
                .version(version)
                .caliberName("住院人次")
                .caliberText("统计期内办理入院手续的人次")
                .effectiveFrom(LocalDate.of(2026, 1, 1))
                .status(status)
                .build();
        repo.save(c);
        return c;
    }

    /** 把某版推到指定状态（逐级合法推进），供构造非法迁移的起点。 */
    private void advanceTo(CaliberStatus target) {
        if (target == CaliberStatus.PROPOSED) {
            return;
        }
        flow.setStatus(CODE, 1, CaliberStatus.PENDING_CONFIRM, TransitionInitiator.MODEL_OUTPUT,
                "model", BasisDigest.KIND_PROMPT_DIGEST, "prompt-v1");
        if (target == CaliberStatus.PUBLISHED) {
            flow.setStatus(CODE, 1, CaliberStatus.PUBLISHED, TransitionInitiator.HUMAN_CONFIRM,
                    "zhang@his", BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-01-05 确认");
        } else if (target == CaliberStatus.RETIRED) {
            flow.setStatus(CODE, 1, CaliberStatus.PUBLISHED, TransitionInitiator.HUMAN_CONFIRM,
                    "zhang@his", BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-01-05 确认");
            flow.setStatus(CODE, 1, CaliberStatus.RETIRED, TransitionInitiator.HUMAN_CONFIRM,
                    "zhang@his", BasisDigest.KIND_MANUAL_NOTE, "口径调整 2026-06-01 起停用");
        }
    }

    @Test
    @DisplayName("四条非法迁移各被拒：待确认→已废止、已发布→提案、提案→已发布、已废止→已发布")
    void illegalTransitionsRejected() {
        assertIllegal("MT-IN-101", CaliberStatus.PENDING_CONFIRM, CaliberStatus.RETIRED);
        assertIllegal("MT-IN-102", CaliberStatus.PUBLISHED, CaliberStatus.PROPOSED);
        assertIllegal("MT-IN-103", CaliberStatus.PROPOSED, CaliberStatus.PUBLISHED);
        assertIllegal("MT-IN-104", CaliberStatus.RETIRED, CaliberStatus.PUBLISHED);
    }

    private void assertIllegal(String code, CaliberStatus from, CaliberStatus to) {
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> CaliberStateMachine.assertCanTransition(from, to, TransitionInitiator.HUMAN_CONFIRM, code),
                "非法迁移未被拒绝：" + from.zh() + " → " + to.zh());
        assertEquals(DictionaryErrorCode.ILLEGAL_TRANSITION, e.errorCode());
        assertTrue(e.getMessage().contains(from.zh()), "消息应含当前态：" + e.getMessage());
        assertTrue(e.getMessage().contains(to.zh()), "消息应含目标态：" + e.getMessage());
    }

    @Test
    @DisplayName("非法迁移的错误消息同时含当前态与目标态，错误码为 ILLEGAL_TRANSITION")
    void illegalTransitionMessageCarriesBothStates() {
        seed(CaliberStatus.PENDING_CONFIRM, 1);
        DictionaryException e = assertThrows(DictionaryException.class, () ->
                flow.setStatus(CODE, 1, CaliberStatus.RETIRED, TransitionInitiator.HUMAN_CONFIRM,
                        "zhang@his", BasisDigest.KIND_MANUAL_NOTE, "试图跳过确认直接废止"));
        assertEquals(DictionaryErrorCode.ILLEGAL_TRANSITION, e.errorCode());
        assertEquals("ILLEGAL_TRANSITION", e.code());
        assertTrue(e.getMessage().contains("待确认"), "消息应含当前态，实际：" + e.getMessage());
        assertTrue(e.getMessage().contains("已废止"), "消息应含目标态，实际：" + e.getMessage());
        // 状态未被改动
        assertEquals(CaliberStatus.PENDING_CONFIRM, repo.findVersion(CODE, 1).orElseThrow().status());
    }

    @Test
    @DisplayName("模型输出路径推进到 已发布/已废止 被拒，只能落 提案/待确认")
    void modelPathCannotAdvanceToTerminalState() {
        seed(CaliberStatus.PENDING_CONFIRM, 1);

        DictionaryException publish = assertThrows(DictionaryException.class, () ->
                flow.setStatus(CODE, 1, CaliberStatus.PUBLISHED, TransitionInitiator.MODEL_OUTPUT,
                        "model", BasisDigest.KIND_PROMPT_DIGEST, "模型判定口径已核对"));
        assertEquals(DictionaryErrorCode.NON_HUMAN_TRANSITION_REJECTED, publish.errorCode());
        assertTrue(publish.getMessage().contains("人工确认"), "应说明须人工确认：" + publish.getMessage());

        DictionaryException retire = assertThrows(DictionaryException.class, () ->
                flow.setStatus(CODE, 1, CaliberStatus.RETIRED, TransitionInitiator.MODEL_OUTPUT,
                        "model", BasisDigest.KIND_PROMPT_DIGEST, "模型判定口径重复"));
        assertEquals(DictionaryErrorCode.NON_HUMAN_TRANSITION_REJECTED, retire.errorCode());

        // 模型能做的只有落到 待确认 —— 但当前已是待确认，故此处验证状态未被偷偷推进
        assertEquals(CaliberStatus.PENDING_CONFIRM, repo.findVersion(CODE, 1).orElseThrow().status());
        assertEquals(0L, auditRepo.countByCode(CODE), "被拒的模型路径不得留下审计行");
    }

    @Test
    @DisplayName("回滚以归档版本为源生成新版本，prev_version 指向被回滚版本，历史不被改写")
    void rollbackCreatesNewVersionWithoutRewritingHistory() {
        seed(CaliberStatus.PROPOSED, 1);
        advanceTo(CaliberStatus.RETIRED);

        // 归档版本现为 1 条、状态 已废止
        List<Caliber> archived = repo.archivedVersions(CODE);
        assertEquals(1, archived.size());
        Integer archivedPrevVersion = archived.get(0).prevVersion();
        assertNull(archivedPrevVersion, "首版不应有 prev_version");
        int versionsBefore = repo.findByCode(CODE).size();

        Caliber rolled = flow.rollback(CODE, 1, "li@his",
                BasisDigest.KIND_RULE_FINGERPRINT, "规则库 v3 第 12 条");

        // 版本数 +1，且新版本内容取自被回滚版本
        assertEquals(versionsBefore + 1, repo.findByCode(CODE).size());
        assertEquals(2, rolled.version());
        assertEquals(1, rolled.prevVersion());
        assertEquals(CaliberStatus.PENDING_CONFIRM, rolled.status());
        assertEquals(archived.get(0).caliberText(), rolled.caliberText());

        // 旧版本原样保留：状态仍为 已废止，prev_version 未被改写
        Caliber old = repo.findVersion(CODE, 1).orElseThrow();
        assertEquals(CaliberStatus.RETIRED, old.status());
        assertEquals(archivedPrevVersion, old.prevVersion());
        assertEquals(1, repo.archivedVersions(CODE).size(), "回滚后仍只有 1 条归档版本");
    }

    @Test
    @DisplayName("回滚非归档版本被拒：ROLLBACK_TARGET_NOT_ARCHIVED")
    void rollbackRejectsNonArchivedVersion() {
        seed(CaliberStatus.PUBLISHED, 1);
        DictionaryException e = assertThrows(DictionaryException.class, () ->
                flow.rollback(CODE, 1, "li@his", BasisDigest.KIND_MANUAL_NOTE, "试图回滚现行版本"));
        assertEquals(DictionaryErrorCode.ROLLBACK_TARGET_NOT_ARCHIVED, e.errorCode());
        assertEquals(1, repo.findByCode(CODE).size(), "回滚被拒不得留下半截版本");
    }

    @Test
    @DisplayName("审计可按 caliber_code 回放全部变更：操作人、时间、从/到状态、编码版本与依据摘要齐全")
    void auditReplaysAllChangesByCaliberCode() {
        seed(CaliberStatus.PROPOSED, 1);
        flow.setStatus(CODE, 1, CaliberStatus.PENDING_CONFIRM, TransitionInitiator.MODEL_OUTPUT,
                "model", BasisDigest.KIND_PROMPT_DIGEST, "提示词 v1 摘要");
        flow.setStatus(CODE, 1, CaliberStatus.PUBLISHED, TransitionInitiator.HUMAN_CONFIRM,
                "zhang@his", BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-01-05 确认");
        flow.setStatus(CODE, 1, CaliberStatus.RETIRED, TransitionInitiator.HUMAN_CONFIRM,
                "zhang@his", BasisDigest.KIND_MANUAL_NOTE, "口径调整 2026-06-01 起停用");
        flow.rollback(CODE, 1, "li@his", BasisDigest.KIND_RULE_FINGERPRINT, "规则库 v3 第 12 条");

        List<CaliberAuditEntry> replayed = flow.replay(CODE);
        assertEquals(4, replayed.size());
        assertEquals(4L, auditRepo.countByCode(CODE));

        CaliberAuditEntry first = replayed.get(0);
        assertEquals(CaliberStatus.PROPOSED, first.fromStatus());
        assertEquals(CaliberStatus.PENDING_CONFIRM, first.toStatus());
        assertEquals("model", first.operator());
        assertEquals(BasisDigest.KIND_PROMPT_DIGEST, first.basisKind());
        assertEquals(BasisDigest.of("提示词 v1 摘要"), first.basisDigest());
        assertNotNull(first.operatedAt());
        assertEquals(1, first.version());

        CaliberAuditEntry second = replayed.get(1);
        assertEquals(CaliberStatus.PENDING_CONFIRM, second.fromStatus());
        assertEquals(CaliberStatus.PUBLISHED, second.toStatus());
        assertEquals("zhang@his", second.operator());
        assertEquals(CaliberAuditEntry.ACTION_PUBLISH, second.action());

        CaliberAuditEntry third = replayed.get(2);
        assertEquals(CaliberStatus.PUBLISHED, third.fromStatus());
        assertEquals(CaliberStatus.RETIRED, third.toStatus());
        assertEquals(CaliberAuditEntry.ACTION_RETIRE, third.action());

        CaliberAuditEntry rollback = replayed.get(3);
        assertEquals(CaliberAuditEntry.ACTION_ROLLBACK, rollback.action());
        assertEquals(2, rollback.version());
        assertTrue(rollback.fromArchived(), "回滚审计的来源态应为归档态");
        assertEquals(CaliberStatus.RETIRED, rollback.fromStatus());
        assertEquals(CaliberStatus.PENDING_CONFIRM, rollback.toStatus());
        assertEquals(BasisDigest.KIND_RULE_FINGERPRINT, rollback.basisKind());
        assertEquals(BasisDigest.of("规则库 v3 第 12 条"), rollback.basisDigest());

        // 审计序号单调递增，回放顺序即写入顺序
        for (int i = 1; i < replayed.size(); i++) {
            assertTrue(replayed.get(i).auditId() > replayed.get(i - 1).auditId(),
                    "audit_id 应单调递增");
        }
    }

    @Test
    @DisplayName("合法迁移表：四态各只认逐级推进，归档态无合法后继")
    void legalTransitionTableShape() {
        assertEquals(java.util.Set.of(CaliberStatus.PENDING_CONFIRM),
                CaliberStateMachine.legalTargets(CaliberStatus.PROPOSED));
        assertEquals(java.util.Set.of(CaliberStatus.PUBLISHED),
                CaliberStateMachine.legalTargets(CaliberStatus.PENDING_CONFIRM));
        assertEquals(java.util.Set.of(CaliberStatus.RETIRED),
                CaliberStateMachine.legalTargets(CaliberStatus.PUBLISHED));
        assertTrue(CaliberStateMachine.legalTargets(CaliberStatus.RETIRED).isEmpty());

        assertTrue(CaliberStateMachine.isLegal(CaliberStatus.PROPOSED, CaliberStatus.PENDING_CONFIRM));
        assertFalse(CaliberStateMachine.isLegal(CaliberStatus.PROPOSED, CaliberStatus.PUBLISHED));
        assertFalse(CaliberStateMachine.isLegal(CaliberStatus.RETIRED, CaliberStatus.PUBLISHED));
    }

    @Test
    @DisplayName("人工逐级确认可走通 提案→待确认→已发布→已废止 全链")
    void humanConfirmWalksWholeChain() {
        seed(CaliberStatus.PROPOSED, 1);
        advanceTo(CaliberStatus.RETIRED);
        assertEquals(CaliberStatus.RETIRED, repo.findVersion(CODE, 1).orElseThrow().status());
        assertTrue(repo.findVersion(CODE, 1).orElseThrow().isArchived());
    }
}
