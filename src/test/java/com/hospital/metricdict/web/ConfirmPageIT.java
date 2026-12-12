package com.hospital.metricdict.web;

import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditEntry;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.integration.MasterDataWriteBackClient;
import com.hospital.metricdict.integration.WriteBackReplayQueue;
import com.hospital.metricdict.mapping.ColumnMatchResult;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.policy.PathThresholdPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 待确认映射页（确认 / 退回）的界面用例。
 *
 * <p><b>替身边界（勿当成最终集成面）</b>：本测试只把<b>一次 HTTP 往返</b>交给注入的
 * {@link MasterDataWriteBackClient.Transport} 夹具替身，其余全是产品代码在跑——
 * 确认落库、幂等键、状态机推进、三段写回次序、失败进重放队列、退回入审计、
 * Thymeleaf 渲染都由真实实现判定。正式对接位仍是环境变量
 * {@code DICT_WRITE_BASE_URL} / {@code DICT_WRITE_TOKEN} 指向的真实院内主数据端点，
 * <b>本轮未实连任何院内生产服务</b>；本测试的替身不得被当作最终集成面。
 *
 * <p><b>为什么每个方法前都重建上下文</b>：确认会把口径真的推到「已发布」，
 * 同一个内存库里这个状态会留给后面的方法，测试之间就互相污染了。
 * 每个方法一个全新上下文＝一个全新内存库，断言「状态没变」才立得住。
 */
@SpringBootTest
@TestPropertySource(properties = {"dict.sample-mode=true", "fhir.terminology.base=", "fhir.terminology.token="})
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
class ConfirmPageIT {

    private static final String VIEW = MainScreenController.DEFAULT_VIEW;
    private static final String BATCH_NO = "样例批次-01";

    /** 样例集里唯一一条「待确认」口径（MT-OUT-DIAG-001 第 2 版），确认动作的作用对象。 */
    private static final String PENDING_CODE = "MT-OUT-DIAG-001";
    private static final int PENDING_VERSION = 2;

    /** 固定的院内写入端点；URL 只是给替身认领用的，替身不走真实网络。 */
    private static final String STUB_BASE = "http://127.0.0.1:9/masterdata";

    /** 替身是否回 500；由每个用例自己设定，同一上下文内共享一个静态开关。 */
    static volatile boolean STUB_FAILS = false;
    /** 替身收到的每次请求，供断言「确实触发了写回、且三段都发了」。 */
    static final List<String> SENT = new ArrayList<>();

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedTestClock() {
            return Clock.fixed(Instant.parse("2026-10-11T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
        }
    }

    @TestConfiguration
    static class StubProviders {
        @Bean
        @Primary
        MatchReportProvider sampleMatchReportProvider() {
            return viewName -> VIEW.equals(viewName) ? Optional.of(sampleReport()) : Optional.empty();
        }

        @Bean
        @Primary
        MasterDataWriteBackClient stubWriteBackClient() {
            MasterDataWriteBackClient.Transport transport = (method, url, body, headers) -> {
                SENT.add(method + " " + url);
                if (STUB_FAILS) {
                    return new MasterDataWriteBackClient.Response(500, "{\"message\":\"主数据服务内部错误\"}");
                }
                return new MasterDataWriteBackClient.Response(200, "{\"accepted\":true}");
            };
            return MasterDataWriteBackClient.of(STUB_BASE, "test-token", Duration.ofSeconds(2), transport);
        }
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private CaliberRepository calibers;
    @Autowired
    private CaliberAuditRepository audits;
    @Autowired
    private WriteBackReplayQueue replayQueue;

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    @BeforeEach
    void resetStub() {
        STUB_FAILS = false;
        SENT.clear();
    }

    // ------------------------------------------------------------------
    // 步骤 1：待确认列表逐条展示列、口径、置信度、依据摘要与当前状态
    // ------------------------------------------------------------------

    @Test
    @DisplayName("待确认列表逐条给出列、口径、置信度、依据摘要与当前状态")
    void pendingListShowsColumnCaliberConfidenceBasisAndState() throws Exception {
        String html = mvc().perform(get("/confirm").param("view", VIEW))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("id=\"pending-panel\""), "缺待确认片");
        // 标题里的条数由 th:text 就地渲染（页面上是「本批待人工复核 <span>3</span> 条」），
        // 因此断条数看渲染出的待确认行数，不去拼跨标签的字面串。
        assertTrue(html.contains("本批待人工复核"), "缺待确认片标题");
        assertEquals(3, countOf(html, "id=\"pending-row-"), "待确认条数不对");

        for (String colName : List.of("门诊诊断人次", "门诊处方数", "门诊退号人次")) {
            assertTrue(html.contains(">" + colName + "<"), "待确认片缺列：" + colName);
            assertTrue(html.contains(VIEW + "#"), "缺列标识（视图#序号#列名）");
        }
        // 目标口径：编码 + 版本 + 生效期间
        assertTrue(html.contains("MT-OUT-DIAG-001"), "缺目标口径编码");
        assertTrue(html.contains("v2"), "缺口径版本号");
        assertTrue(html.contains("生效期间："), "缺生效期间");
        // 置信度与命中路径
        assertTrue(html.contains("0.95"), "缺精确路径置信度");
        assertTrue(html.contains("0.82"), "缺别名路径置信度");
        assertTrue(html.contains("0.50"), "缺模式路径置信度");
        assertTrue(html.contains("精确"), "缺命中路径标记");
        assertTrue(html.contains("别名"), "缺命中路径标记");
        // 依据摘要：模型/规则依据逐条可读
        assertTrue(html.contains("列名与口径名逐字一致"), "缺规则依据摘要");
        assertTrue(html.contains("别名表命中"), "缺别名依据摘要");
        // 当前状态
        assertTrue(html.contains("待确认"), "缺当前状态文案");
        // 低于模式路径阈值的那一条要打 needs-review，且只有它打
        assertEquals(1, countOf(html, "class=\"review\""), "needs-review 标记数量不对");
        assertTrue(html.contains("低于「模式」路径阈值 0.55"), "未标出需复核的原因");

        // 语义类型下拉取值来自业务枚举，不接受自由输入
        assertTrue(html.contains("构成比"), "语义类型下拉缺业务取值");
    }

    // ------------------------------------------------------------------
    // 步骤 2 + 5：确认 → 触发写回 → 三段全成才置已发布
    // ------------------------------------------------------------------

    @Test
    @DisplayName("确认一条 → 三段写回全成才置已发布，并留下确认人与确认时间")
    void confirmPublishesOnlyAfterWriteBackSucceeds() throws Exception {
        String html = mvc().perform(post("/confirm/confirm")
                        .param("view", VIEW)
                        .param("colOrdinal", "1")
                        .param("colName", "门诊诊断人次")
                        .param("sampleFingerprint", "fp-sample-1")
                        .param("caliberCode", PENDING_CODE)
                        .param("caliberVersion", String.valueOf(PENDING_VERSION))
                        .param("confirmedBy", "统计科-工号A1234")
                        .param("fieldName", "门诊诊断人次")
                        .param("semanticType", "计数")
                        .param("description", "按门诊挂号人次统计，撤销号不计。"))
                .andReturn().getResponse().getContentAsString();

        // 触发写回：三段都发出去了，顺序固定（映射元素 → 字段语义 → 口径版本）
        assertEquals(3, SENT.size(), "确认未触发三段写回：" + SENT);
        assertTrue(SENT.get(0).startsWith("PUT "), "第一段应为 PUT 映射元素：" + SENT);
        assertTrue(SENT.get(1).startsWith("POST "), "第二段应为 POST 字段语义：" + SENT);
        assertTrue(SENT.get(2).contains("/versions"), "第三段应为口径版本写回：" + SENT);

        // 页面显示已生效，并带确认人。
        // 注意：成功提示里的文案是 stateText 的实际值（模板里的「已生效」只是占位样例，
        // 渲染时被替换），因此断「成功」看的是成功片 class 与真实状态文案，不是占位词。
        assertTrue(html.contains("class=\"notice ok\""), "确认成功后未显示成功提示：" + noticeOf(html));
        assertTrue(html.contains("已写回院内主数据并置为"), "成功提示未给出真实状态文案：" + noticeOf(html));
        assertTrue(html.contains("统计科-工号A1234"), "已发布片缺确认人");

        // 口径状态真的推进了（不是页面嘴上说说）
        Caliber caliber = calibers.findVersion(PENDING_CODE, PENDING_VERSION).orElseThrow();
        assertEquals(CaliberStatus.PUBLISHED, caliber.status(), "口径状态未推进到已发布");
        assertTrue(countActions(PENDING_CODE, CaliberAuditEntry.ACTION_PUBLISH) >= 1,
                "缺 PUBLISH 审计行");

        // 该行从待确认片消失，出现在已发布片里
        assertFalse(html.contains("id=\"pending-row-1\""), "已确认的列仍留在待确认片");
        assertTrue(html.contains("id=\"published-row-1\""), "已确认的列未进已发布片");
        assertTrue(html.contains("2026-10-11 10:00:00"), "已发布片缺确认时间：" + html);
    }

    @Test
    @DisplayName("确认人缺失 → 不发任何写回，口径保持待确认")
    void confirmWithoutOperatorSendsNothing() throws Exception {
        String html = mvc().perform(post("/confirm/confirm")
                        .param("view", VIEW)
                        .param("colOrdinal", "1")
                        .param("colName", "门诊诊断人次")
                        .param("caliberCode", PENDING_CODE)
                        .param("caliberVersion", String.valueOf(PENDING_VERSION))
                        .param("fieldName", "门诊诊断人次")
                        .param("semanticType", "计数")
                        .param("description", "按门诊挂号人次统计。"))
                .andReturn().getResponse().getContentAsString();

        assertTrue(SENT.isEmpty(), "缺确认人时不应触发写回：" + SENT);
        assertTrue(html.contains("MISSING_FIELD"), "缺确认人未给字段级错误码：" + noticeOf(html));
        assertEquals(CaliberStatus.PENDING_CONFIRM,
                calibers.findVersion(PENDING_CODE, PENDING_VERSION).orElseThrow().status(),
                "缺确认人却把口径状态动掉了");
    }

    // ------------------------------------------------------------------
    // 步骤 2 + 5（失败分支）：写回失败 → 状态不变 + 错误码 + 重试入口
    // ------------------------------------------------------------------

    @Test
    @DisplayName("写回替身失败 → 状态仍为待确认，页面出现错误码与重试入口")
    void failedWriteBackKeepsPendingAndShowsRetryEntry() throws Exception {
        STUB_FAILS = true;

        String html = mvc().perform(post("/confirm/confirm")
                        .param("view", VIEW)
                        .param("colOrdinal", "3")
                        .param("colName", "门诊退号人次")
                        .param("sampleFingerprint", "fp-sample-3")
                        .param("caliberCode", PENDING_CODE)
                        .param("caliberVersion", String.valueOf(PENDING_VERSION))
                        .param("confirmedBy", "统计科-工号B2345")
                        .param("fieldName", "门诊退号人次")
                        .param("semanticType", "计数")
                        .param("description", "退号人次按挂号流水逐条回冲。"))
                .andReturn().getResponse().getContentAsString();

        // 错误码与重试入口都在同一屏上
        assertTrue(html.contains("DICT_SERVER_ERROR"), "未显示写回错误码：" + noticeOf(html));
        assertTrue(html.contains("写回未完成"), "未显示写回未完成状态：" + noticeOf(html));
        assertTrue(html.contains("id=\"retry-entry\""), "未给出重试入口");
        assertTrue(html.contains("id=\"retry-entry-text\""), "重试入口缺可读内容");

        // 口径状态没动
        assertEquals(CaliberStatus.PENDING_CONFIRM,
                calibers.findVersion(PENDING_CODE, PENDING_VERSION).orElseThrow().status(),
                "写回失败却把口径推进成已发布");
        // 该列仍留在待确认片，且没进已发布片
        assertTrue(html.contains("id=\"pending-row-3\""), "写回失败的列应仍留在待确认片");
        assertFalse(html.contains("id=\"published-row-3\""), "写回失败的列不该进已发布片");

        // 进了重放队列：重启后仍能查到「哪几笔没写回主数据」
        WriteBackReplayQueue.PendingWriteBack pending =
                replayQueue.pending(PENDING_CODE, PENDING_VERSION).orElse(null);
        assertNotNull(pending, "写回失败未进重放队列");
        assertTrue(pending.retryable(), "重放条目应可重试");
    }

    // ------------------------------------------------------------------
    // 步骤 3：退回必须填原因，原因入审计
    // ------------------------------------------------------------------

    @Test
    @DisplayName("退回未填原因 → 被拒，原因不入审计")
    void rejectWithoutReasonIsRefused() throws Exception {
        String html = mvc().perform(post("/confirm/reject")
                        .param("view", VIEW)
                        .param("colOrdinal", "2")
                        .param("colName", "门诊处方数")
                        .param("caliberCode", PENDING_CODE)
                        .param("caliberVersion", String.valueOf(PENDING_VERSION))
                        .param("operator", "统计科-工号C3456")
                        .param("reason", "   "))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("MISSING_FIELD"), "空原因未被字段级校验拦下：" + noticeOf(html));
        assertEquals(0, countActions(PENDING_CODE, CaliberAuditEntry.ACTION_MAPPING_REJECTED),
                "空原因不该进审计");
    }

    @Test
    @DisplayName("退回填了原因 → 原因入审计，口径状态不变，该列仍待确认")
    void rejectWithReasonIsAuditedAndKeepsCaliberState() throws Exception {
        String reason = "门诊退号应走挂号流水口径，不挂诊断人次";
        String html = mvc().perform(post("/confirm/reject")
                        .param("view", VIEW)
                        .param("colOrdinal", "3")
                        .param("colName", "门诊退号人次")
                        .param("caliberCode", PENDING_CODE)
                        .param("caliberVersion", String.valueOf(PENDING_VERSION))
                        .param("operator", "统计科-工号C3456")
                        .param("reason", reason))
                .andReturn().getResponse().getContentAsString();

        List<CaliberAuditEntry> entries = audits.replay(PENDING_CODE);
        CaliberAuditEntry rejected = entries.stream()
                .filter(e -> CaliberAuditEntry.ACTION_MAPPING_REJECTED.equals(e.action()))
                .reduce((a, b) -> b)
                .orElse(null);
        assertNotNull(rejected, "退回原因未入审计");
        // 审计表只落依据指纹、不落原文：指纹必须与「列名 + 口径 + 原因」这段原文对得上
        assertEquals(BasisDigest.of("退回原因（门诊退号人次 → " + PENDING_CODE
                        + " v" + PENDING_VERSION + "）：" + reason),
                rejected.basisDigest(), "审计指纹与退回原因原文对不上");
        assertEquals(BasisDigest.KIND_MANUAL_NOTE, rejected.basisKind(), "退回依据类型不对");
        assertEquals("统计科-工号C3456", rejected.operator(), "审计行缺操作人");

        // 退回改的是「这一列挂这条口径」，不是口径本身的状态
        assertEquals(CaliberStatus.PENDING_CONFIRM,
                calibers.findVersion(PENDING_CODE, PENDING_VERSION).orElseThrow().status(),
                "退回不该改口径状态");
        // 页面标出「已退回」并给出依据指纹，不谎称把原文读回来了
        assertTrue(html.contains("已退回"), "页面未标出已退回：" + noticeOf(html));
        assertTrue(html.contains(rejected.basisDigest()), "页面未给出退回依据指纹");
        assertTrue(html.contains("id=\"pending-row-3\""), "退回后该列应仍待确认");
    }

    // ------------------------------------------------------------------
    // 步骤 4：可达性约束——无任何绕过确认的直接发布入口
    // ------------------------------------------------------------------

    @Test
    @DisplayName("未确认过的映射不进已发布视图，页面也没有直接发布的入口")
    void thereIsNoWayToPublishWithoutConfirming() throws Exception {
        String html = mvc().perform(get("/confirm").param("view", VIEW))
                .andReturn().getResponse().getContentAsString();

        // 未确认过 → 已发布片为空，并写明空的原因
        assertTrue(html.contains("本视图还没有确认过的映射"), "已发布片未说明空的原因");
        assertFalse(html.contains("id=\"published-row-"), "未确认过的映射出现在已发布视图");

        // 表单提交地址只有确认与退回两个（逐行都有这两条，不多不少）
        assertTrue(html.contains("action=\"/confirm/confirm\""), "缺确认提交入口");
        assertTrue(html.contains("action=\"/confirm/reject\""), "缺退回提交入口");
        List<String> actions = allActions(html);
        assertEquals(6, actions.size(), "每行应各有确认与退回两个表单，实际：" + actions.size());
        assertEquals(List.of("/confirm/confirm", "/confirm/reject"), distinct(actions),
                "页面出现了预期之外的提交地址：" + distinct(actions));
    }

    // ------------------------------------------------------------------
    // 未产出时不得谎称「没有待确认的」
    // ------------------------------------------------------------------

    @Test
    @DisplayName("本批未产出匹配结果 → 页面说未产出，不谎称全部确认完")
    void missingReportIsNotReportedAsAllConfirmed() throws Exception {
        String html = mvc().perform(get("/confirm").param("view", "v_stat_not_produced"))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("未产出"), "未产出时未给明示：" + html);
        assertFalse(html.contains("本批没有待确认的映射"), "未产出不得读成「没有待确认」");
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private int countActions(String caliberCode, String action) {
        return (int) audits.replay(caliberCode).stream()
                .filter(e -> action.equals(e.action()))
                .count();
    }

    private static String noticeOf(String html) {
        int i = html.indexOf("class=\"notice");
        if (i < 0) {
            return html;
        }
        int j = html.indexOf("</div>", i);
        return j < 0 ? html : html.substring(i, j);
    }

    private static ExportColumn column(int ordinal, String name, String... samples) {
        return new ExportColumn(VIEW, ordinal, name, List.of(samples),
                "fp-sample-" + ordinal, BATCH_NO, Instant.parse("2026-10-11T01:00:00Z"));
    }

    /**
     * 三列挂上候选：第 1 列走精确、第 2 列走别名、第 3 列走模式（置信度低于模式阈值，
     * 打 needs-review）。第 1、3 列都指向 MT-OUT-DIAG-001 第 2 版——样例集里唯一那条待确认口径。
     */
    private static MatchReport sampleReport() {
        ExportColumn c1 = column(1, "门诊诊断人次", "1203", "1188", "1261");
        ExportColumn c2 = column(2, "门诊处方数", "4021", "3987");
        ExportColumn c3 = column(3, "门诊退号人次", "41", "37", "52");

        MatchCandidate k1 = new MatchCandidate(PENDING_CODE, "门诊诊断人次统计口径",
                MatchPath.EXACT, 0.95, "列名与口径名逐字一致");
        MatchCandidate k2 = new MatchCandidate(PENDING_CODE, "门诊诊断人次统计口径",
                MatchPath.ALIAS, 0.82, "别名表命中：门诊处方数→门诊诊断人次统计口径");
        MatchCandidate k3 = new MatchCandidate(PENDING_CODE, "门诊诊断人次统计口径",
                MatchPath.PATTERN, 0.50, "仅「门诊…人次」模式相近");

        List<ColumnMatchResult> matched = List.of(
                new ColumnMatchResult(c1, List.of(k1), k1),
                new ColumnMatchResult(c2, List.of(k2), k2),
                new ColumnMatchResult(c3, List.of(k3), k3));

        PathThresholdPolicy p = PathThresholdPolicy.defaults();
        double threshold = p.thresholdFor(MatchPath.PATTERN) - 0.05;
        return new MatchReport(VIEW, matched, List.of(), 3, threshold);
    }

    /** 页面渲染出来的每一个表单提交地址，按出现顺序。 */
    private static List<String> allActions(String html) {
        List<String> out = new ArrayList<>();
        String marker = "action=\"";
        int from = 0;
        while (true) {
            int i = html.indexOf(marker, from);
            if (i < 0) {
                return out;
            }
            int start = i + marker.length();
            int end = html.indexOf('"', start);
            out.add(html.substring(start, end));
            from = end;
        }
    }

    private static List<String> distinct(List<String> in) {
        return in.stream().distinct().sorted().toList();
    }

    private static int countOf(String haystack, String needle) {
        int n = 0;
        int from = 0;
        while (true) {
            int i = haystack.indexOf(needle, from);
            if (i < 0) {
                return n;
            }
            n++;
            from = i + needle.length();
        }
    }
}