package com.hospital.metricdict.rule;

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
import com.hospital.metricdict.integration.MasterDataPublishService;
import com.hospital.metricdict.integration.MasterDataWriteBackClient;
import com.hospital.metricdict.integration.PublishCommand;
import com.hospital.metricdict.integration.WriteBackReplayQueue;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规则引擎缺失、规则文件缺失、规则语法损坏三条失败路径：
 * <b>各自报各自的错误码、都阻断发布、修好后能重跑、失败与恢复各留一条审计</b>。
 *
 * <p><b>替身边界（勿当成最终集成面）</b>：写回端用注入的
 * {@link MasterDataWriteBackClient.Transport} 夹具代替院内真实主数据服务；
 * 规则引擎注册表、规则目录、审计表走的都是真实产品代码与真实文件/表，
 * 只有院内主数据那一次 HTTP 往返被替身接管（本轮未实连任何院内生产服务）。
 */
@DisplayName("规则闸门：引擎缺失 / 文件缺失 / 语法损坏三条失败路径与恢复路径")
class RuleFailurePathTest {

    private static final String CODE = "MT-IN-015";
    private static final String BASE = "https://md.example-hospital.local";
    private static final String TOKEN = "token-from-env-placeholder";

    /** 语法正确的规则源码：字段齐备即通过，用来证明「修好后确实能跑通」。 */
    private static final String VALID_RULE = """
            REQUIRE caliber_code NOT_BLANK
            REQUIRE caliber_text NOT_BLANK
            """;

    /** 语法损坏：引号未闭合，解析必然失败。 */
    private static final String BROKEN_RULE = """
            REQUIRE caliber_code NOT_BLANK
            REQUIRE caliber_text EQUALS "未闭合的引号
            """;

    /** 未注册引擎的扩展名，用来触发 MISSING_ENGINE。 */
    private static final String UNKNOWN_EXT = "exprcheck";

    @TempDir
    Path ruleRoot;

    private CaliberRepository repo;
    private CaliberWorkflowService workflow;
    private RuleAuditRepository ruleAudits;
    private RuleScriptEngineRegistry registry;
    private RulePipeline pipeline;
    private RecordingTransport transport;
    private RuleGuardedPublisher publisher;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:rulefail-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        repo = new CaliberRepository(ds);
        workflow = new CaliberWorkflowService(repo, new CaliberAuditRepository(ds));
        workflow.initSchema();
        ruleAudits = new RuleAuditRepository(ds);
        ruleAudits.initSchema();

        repo.save(Caliber.builder()
                .caliberCode(CODE)
                .version(1)
                .caliberName("住院人次")
                .caliberText("统计期内办理入院手续的人次")
                .effectiveFrom(LocalDate.of(2026, 1, 1))
                .status(CaliberStatus.PROPOSED)
                .build());
        // 模型路径只能把口径推到待确认，不能自己发布
        workflow.setStatus(CODE, 1, CaliberStatus.PENDING_CONFIRM, TransitionInitiator.MODEL_OUTPUT,
                "model", BasisDigest.KIND_PROMPT_DIGEST, "prompt-v1");

        registry = RuleScriptEngineRegistry.withDefaults();
        pipeline = new RulePipeline(registry).withAudit(ruleAudits);
        transport = new RecordingTransport();
        transport.always(200, "{\"accepted\":true}");
        publisher = new RuleGuardedPublisher(
                new RulePublishGate(pipeline, ruleAudits, ruleRoot),
                new MasterDataPublishService(
                        MasterDataWriteBackClient.of(BASE, TOKEN, Duration.ofSeconds(2), transport),
                        workflow,
                        new WriteBackReplayQueue()));
    }

    // ------------------------------------------------------------ 夹具

    /** 记录每次写回请求并固定回 200：闸门一旦放行就会看到调用次数增长。 */
    private static final class RecordingTransport implements MasterDataWriteBackClient.Transport {
        private final List<String> methods = new ArrayList<>();
        private final List<String> urls = new ArrayList<>();
        private MasterDataWriteBackClient.Response fallback;

        void always(int status, String body) {
            fallback = new MasterDataWriteBackClient.Response(status, body);
        }

        int callCount() {
            return methods.size();
        }

        @Override
        public MasterDataWriteBackClient.Response send(String method, String url, String body,
                                                       Map<String, String> h) {
            methods.add(method);
            urls.add(url);
            return fallback;
        }
    }

    /** 换一个扩展名注册引擎，编译与求值复用行式引擎：只为证明「注册后可恢复」。 */
    private static final class DelegatingEngine implements RuleScriptEngine {
        private final LineRuleEngine delegate = new LineRuleEngine();
        private final String ext;

        DelegatingEngine(String ext) {
            this.ext = ext;
        }

        @Override
        public String extension() {
            return ext;
        }

        @Override
        public CompiledRule compile(RuleSource source) {
            return delegate.compile(source);
        }

        @Override
        public RuleEvaluation evaluate(CompiledRule compiled, Map<String, Object> facts) {
            return delegate.evaluate(compiled, facts);
        }
    }

    private void writeRule(String fileName, String content) {
        try {
            Files.writeString(ruleRoot.resolve(fileName), content, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("测试夹具写规则文件失败：" + fileName, e);
        }
    }

    private Map<String, Object> facts() {
        return Map.of("caliber_code", CODE, "caliber_text", "统计期内办理入院手续的人次");
    }

    private PublishCommand command() {
        return new PublishCommand(
                CODE, 1,
                List.of(new PublishCommand.MappingElement("v_report_ipd", 7, "入院人数",
                        "urn:example:vendor-code", "sha1:0a1b2c3d")),
                List.of(new PublishCommand.FieldSemantics("adm_cnt", "人次", "按办理入院手续的去重人数计")),
                "zhang@his", Instant.parse("2026-03-02T01:20:00Z"), "idem-key-015");
    }

    private MasterDataPublishService.PublishOutcome attemptPublish(List<String> ruleFiles) {
        return publisher.publish(command(), TransitionInitiator.HUMAN_CONFIRM, "zhang@his",
                BasisDigest.KIND_MANUAL_NOTE, "科务会 2026-03-02 确认", ruleFiles, facts());
    }

    private CaliberStatus currentStatus() {
        return workflow.findCaliber(CODE, 1).status();
    }

    private boolean publishAuditExists() {
        return workflow.replay(CODE).stream()
                .anyMatch(a -> CaliberAuditEntry.ACTION_PUBLISH.equals(a.action()));
    }

    // ------------------------------------------------------ 故障一：引擎缺失

    @Test
    @DisplayName("引擎缺失：报 MISSING_ENGINE 并列出缺失扩展名，发布被拒、写回调用 0 次")
    void missingEngine_blocksPublishAndListsMissingExtensions() {
        writeRule("inpatient." + UNKNOWN_EXT, VALID_RULE);

        RulePublishGate.Report report = publisher.preCheck(
                List.of("inpatient." + UNKNOWN_EXT), facts(), "zhang@his");

        assertEquals(List.of(UNKNOWN_EXT), report.missingExtensions(), "须点名缺哪个扩展名的引擎");
        assertEquals(1, report.failures().size());
        assertEquals(DictionaryErrorCode.MISSING_ENGINE, report.failures().get(0).code());
        assertTrue(report.blocksPublish());
        assertTrue(report.covered(), "规则虽没跑起来，也必须被点名，不算静默跳过");
        assertEquals(0, report.evaluated(), "引擎缺失时一条都没真正跑完");
        assertEquals(List.of(LineRuleEngine.EXTENSION), publisher.gate().registeredExtensions(),
                "注册表里只有行式引擎，绝不退回默认引擎顶替");

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> attemptPublish(List.of("inpatient." + UNKNOWN_EXT)));
        assertEquals(DictionaryErrorCode.MISSING_ENGINE, e.errorCode());
        assertTrue(e.getMessage().contains(UNKNOWN_EXT), "错误消息须点名缺失扩展名");
        assertTrue(e.getMessage().contains("注册"), "错误消息须给出恢复路径，实际=" + e.getMessage());

        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus(), "发布被拒后本地状态不变");
        assertFalse(publishAuditExists(), "发布被拒不得留下发布审计行");
        assertEquals(0, transport.callCount(), "发布被拒时一个写回请求都不许发");
    }

    // ------------------------------------------------------ 故障二：文件缺失

    @Test
    @DisplayName("规则文件缺失：报 RULE_FILE_MISSING（与引擎缺失可区分），发布被拒、写回调用 0 次")
    void missingRuleFile_blocksPublishWithItsOwnCode() {
        // 文件从未创建
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> attemptPublish(List.of("never-deployed.linecheck")));

        assertEquals(DictionaryErrorCode.RULE_FILE_MISSING, e.errorCode());
        assertNotEquals(DictionaryErrorCode.MISSING_ENGINE, e.errorCode(),
                "文件缺失与引擎缺失不得合并成同一个错误码");
        assertTrue(e.getMessage().contains("never-deployed.linecheck"));
        assertTrue(e.getMessage().contains("未分发到任何引擎"), "须说明这条规则压根没进分发阶段");

        RulePublishGate.Report report = publisher.preCheck(
                List.of("never-deployed.linecheck"), facts(), "zhang@his");
        assertTrue(report.covered());
        assertEquals(0, report.dispatched(), "文件缺失时没有规则进到分发阶段");
        assertEquals(1, report.failures().size());
        assertTrue(report.missingExtensions().isEmpty(), "文件缺失不属引擎缺失，别混进缺失扩展名清单");

        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertFalse(publishAuditExists());
        assertEquals(0, transport.callCount());

        // 失败也要留痕：审计里查得到「当时这条规则没跑起来」
        // 闸门跑了两次（一次被拒的发布 + 一次预查），每跑一次各留一条，两条都得说清失败原因
        List<RuleAuditEntry> rows = ruleAudits.replay("never-deployed.linecheck");
        assertEquals(2, rows.size(), "每跑一次闸门各留一条审计，失败同样得留痕");
        for (RuleAuditEntry row : rows) {
            assertTrue(row.conclusion().contains(DictionaryErrorCode.RULE_FILE_MISSING.name()),
                    "每条失败审计都要写明错误码，实际=" + row.conclusion());
            assertTrue(row.ruleVersionNote().contains("未编译"), "没读到源码就不得声称已编译");
        }
    }

    // ------------------------------------------------------ 故障三：语法损坏

    @Test
    @DisplayName("规则语法损坏：报 RULE_SYNTAX_ERROR 且带规则名与行号，发布被拒、写回调用 0 次")
    void brokenRuleSyntax_blocksPublishWithItsOwnCode() {
        writeRule("broken.linecheck", BROKEN_RULE);

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> attemptPublish(List.of("broken.linecheck")));

        assertEquals(DictionaryErrorCode.RULE_SYNTAX_ERROR, e.errorCode());
        assertNotEquals(DictionaryErrorCode.RULE_FILE_MISSING, e.errorCode(),
                "语法损坏与文件缺失不得合并成同一个错误码");
        assertTrue(e.getMessage().contains("broken.linecheck"), "须点名规则文件");
        assertTrue(e.getMessage().contains("行"), "须带出错行号，实际=" + e.getMessage());

        RulePublishGate.Report report = publisher.preCheck(List.of("broken.linecheck"), facts(), "zhang@his");
        assertTrue(report.covered());
        assertEquals(0, report.evaluated(), "语法损坏的规则一条都没跑完");

        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertFalse(publishAuditExists());
        assertEquals(0, transport.callCount());
    }

    // ---------------------------------------- 三类故障同批出现：互不合并、无一跳过

    @Test
    @DisplayName("三类故障同批触发：错误码两两不同，无一条被静默跳过，发布被拒且不写回")
    void eachFaultIsSurfacedNotSkipped() {
        writeRule("inpatient." + UNKNOWN_EXT, VALID_RULE);   // 引擎缺失
        // absent.linecheck 故意不创建                      // 文件缺失
        writeRule("broken.linecheck", BROKEN_RULE);         // 语法损坏
        writeRule("fine.linecheck", VALID_RULE);            // 正常，用来对照

        List<String> ruleFiles = List.of(
                "inpatient." + UNKNOWN_EXT, "absent.linecheck", "broken.linecheck", "fine.linecheck");
        RulePublishGate.Report report = publisher.preCheck(ruleFiles, facts(), "zhang@his");

        assertEquals(4, report.totalRules());
        assertEquals(4, report.dispatched() + report.failures().stream()
                .filter(f -> !report.results().stream().anyMatch(r -> f.ruleName().equals(r.ruleName())))
                .count(), "四条规则全部有交代，没有一条被跳过");
        assertTrue(report.covered(), "漏掉的规则必须让 covered() 显式失败");
        assertEquals(0, report.uncovered());
        assertEquals(3, report.failures().size(), "三类故障各报一条");

        Set<DictionaryErrorCode> codes = report.failures().stream()
                .map(RulePublishGate.Failure::code).collect(Collectors.toSet());
        assertEquals(3, codes.size(), "三类故障的错误码必须两两不同，实际=" + codes);
        assertEquals(Set.of(DictionaryErrorCode.MISSING_ENGINE,
                DictionaryErrorCode.RULE_FILE_MISSING,
                DictionaryErrorCode.RULE_SYNTAX_ERROR), codes);
        assertEquals(List.of(UNKNOWN_EXT), report.missingExtensions());

        // 同批里唯一能跑的那条规则照常执行并留痕：跑得动的不会被坏规则连累掉
        assertEquals(1, report.evaluated());
        assertEquals("fine.linecheck", report.results().stream()
                .filter(r -> r.errorCode() == null).findFirst().orElseThrow().ruleName());
        assertEquals(1, ruleAudits.replay("fine.linecheck").size());

        DictionaryException e = assertThrows(DictionaryException.class, () -> attemptPublish(ruleFiles));
        assertEquals(DictionaryErrorCode.MISSING_ENGINE, e.errorCode(),
                "对外错误码取第一条故障，消息里须列全");
        for (DictionaryErrorCode c : codes) {
            assertTrue(e.getMessage().contains(c.name()),
                    "阻断消息须列出全部故障错误码，缺 " + c.name() + "，实际=" + e.getMessage());
        }
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertFalse(publishAuditExists());
        assertEquals(0, transport.callCount(), "一批规则里有坏的就整批不发");
    }

    // ---------------------------------------------------------- 恢复路径之一

    @Test
    @DisplayName("恢复一：注册引擎后重跑成功，审计里前后各留一条（失败 → 通过）")
    void recovery_afterRegisteringEngine_rerunSucceedsAndAuditHasBothRows() {
        String ruleFile = "inpatient." + UNKNOWN_EXT;
        writeRule(ruleFile, VALID_RULE);
        List<String> ruleFiles = List.of(ruleFile);

        // 先失败：审计留第一条
        assertThrows(DictionaryException.class, () -> attemptPublish(ruleFiles));
        List<RuleAuditEntry> afterFail = ruleAudits.replay(ruleFile);
        assertEquals(1, afterFail.size(), "失败须留一条审计");
        assertTrue(afterFail.get(0).conclusion().contains(DictionaryErrorCode.MISSING_ENGINE.name()),
                "第一条审计须写明失败原因，实际=" + afterFail.get(0).conclusion());

        // 恢复：注册该扩展名的引擎（不是换文件名绕过分发）
        registry.register(new DelegatingEngine(UNKNOWN_EXT));
        assertTrue(publisher.gate().registeredExtensions().contains(UNKNOWN_EXT));

        MasterDataPublishService.PublishOutcome outcome = attemptPublish(ruleFiles);
        assertTrue(outcome.published(), "规则跑通后应照常发布");
        assertEquals(CaliberStatus.PUBLISHED, currentStatus());
        assertEquals(3, transport.callCount(), "闸门放行后才允许发起写回");

        // 后一条审计：校验通过；失败与恢复两条一对照即完整经过
        List<RuleAuditEntry> afterRecovery = ruleAudits.replay(ruleFile);
        assertEquals(2, afterRecovery.size(), "失败与恢复各留一条审计");
        assertEquals(RuleAuditEntry.ACTION_VALIDATE, afterRecovery.get(1).action());
        assertTrue(afterRecovery.get(1).conclusion().contains("校验通过"),
                "恢复后的审计须是校验通过，实际=" + afterRecovery.get(1).conclusion());
        assertEquals(afterFail.get(0).ruleFingerprint(), afterRecovery.get(1).ruleFingerprint(),
                "规则没改，指纹应一致——这次变的是引擎而不是规则");
    }

    // ---------------------------------------------------------- 恢复路径之二

    @Test
    @DisplayName("恢复二：替换损坏的规则文件后重跑成功，两条审计指纹不同（换过一版规则）")
    void recovery_afterReplacingRuleFile_rerunSucceeds() {
        String ruleFile = "broken.linecheck";
        writeRule(ruleFile, BROKEN_RULE);
        List<String> ruleFiles = List.of(ruleFile);

        assertThrows(DictionaryException.class, () -> attemptPublish(ruleFiles));
        assertEquals(CaliberStatus.PENDING_CONFIRM, currentStatus());
        assertEquals(0, transport.callCount());

        // 恢复：把规则源码换成语法正确的版本
        writeRule(ruleFile, VALID_RULE);
        MasterDataPublishService.PublishOutcome outcome = attemptPublish(ruleFiles);
        assertTrue(outcome.published());
        assertEquals(CaliberStatus.PUBLISHED, currentStatus());
        assertEquals(3, transport.callCount());

        List<RuleAuditEntry> rows = ruleAudits.replay(ruleFile);
        assertEquals(2, rows.size(), "失败与恢复各留一条审计");
        assertNotEquals(rows.get(0).ruleFingerprint(), rows.get(1).ruleFingerprint(),
                "换过一版规则，两条审计的源码指纹必须不同");
        assertEquals(2, ruleAudits.distinctFingerprints(ruleFile).size());
        assertTrue(rows.get(1).conclusion().contains("校验通过"));
        assertTrue(pipeline.fingerprintChange(ruleFile).isPresent(), "界面要能查出这版规则换过源码");
        assertTrue(pipeline.fingerprintChange(ruleFile).orElseThrow().isFirstVersion() == false);
    }
}