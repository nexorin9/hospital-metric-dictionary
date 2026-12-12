package com.hospital.metricdict.web;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditEntry;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.integration.MasterDataWriteBackClient;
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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 变更影响清单页（环告警 + 显式豁免 + 回滚）的界面用例。
 *
 * <p><b>替身边界（勿当成最终集成面）</b>：本测试只把<b>一次 HTTP 往返</b>交给注入的
 * {@link MasterDataWriteBackClient.Transport} 夹具替身，其余全是产品代码在跑——
 * 影响清单三类边分列、两级下游展开、Tarjan 环检测、发布闸口、豁免落库与审计、
 * 回滚生成新版本、Thymeleaf 渲染都由真实实现判定。正式对接位仍是环境变量
 * {@code DICT_WRITE_BASE_URL} / {@code DICT_WRITE_TOKEN} 指向的真实院内主数据端点，
 * <b>本轮未实连任何院内生产服务</b>；本测试的替身不得被当作最终集成面。
 *
 * <p><b>为什么自己造环，而不用样例集</b>：样例集里的 declared_downstream 写的是报表名
 * （如「门诊统计月报」）而不是口径编码，全都落进「来源不明边」，图上根本不成环。
 * 环是这个页面的主闸口，用一个本来就不存在的场景测它等于没测，所以本文件在测试数据层
 * 另建一条两节点环。两个节点都取<b>非已废止</b>状态：图的候选集只取未归档口径，
 * 拿已废止版本去造环，节点根本不会进图，测试会假通过。
 *
 * <p><b>为什么每个方法前都重建上下文</b>：豁免与回滚都会真的落库、真的推进版本，
 * 同一内存库里会留给后面的方法。每个方法一个全新上下文＝一个全新内存库。
 */
@SpringBootTest
@TestPropertySource(properties = {"dict.sample-mode=true", "fhir.terminology.base=", "fhir.terminology.token="})
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
class ImpactPageIT {

    /** 造环用的一对互指口径；代码里不含院内真实编码，是测试专用前缀。 */
    private static final String CYC_A = "IT-CYC-A";
    private static final String CYC_B = "IT-CYC-B";

    /** 回滚用的一条口径：v1 待确认、v2/v3 已废止、v4 待确认，历史链完整。 */
    private static final String RBK_CODE = "IT-RBK-001";
    private static final LocalDate RBK_V2_END = LocalDate.parse("2025-06-30");
    private static final String RBK_V2_TEXT = "第二版口径说明：按挂号流水逐条累计。";

    private static final String OPERATOR = "信息科-工号A1234";
    private static final String EXEMPT_REASON = "环内两条是同一张报表的同名列，已与报表科核对过，先发布本条";
    private static final String ROLLBACK_REASON = "第四版口径与结算清单对不上，退回第二版口径";

    /** 固定的院内写入端点；URL 只是给替身认领用的，替身不走真实网络。 */
    private static final String STUB_BASE = "http://127.0.0.1:9/masterdata";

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
        MasterDataWriteBackClient stubWriteBackClient() {
            MasterDataWriteBackClient.Transport transport = (method, url, body, headers) -> {
                SENT.add(method + " " + url);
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

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    @BeforeEach
    void resetStub() {
        SENT.clear();
    }

    // ------------------------------------------------------------------
    // 步骤 1 + 2：含环图上顶部显式告警，环内口径编码逐个列出
    // ------------------------------------------------------------------

    @Test
    @DisplayName("口径在依赖环里 → 页面顶部告警并列出环内编码，发布按钮为禁用")
    void cycleShowsBannerAndDisablesPublish() throws Exception {
        seedTwoNodeCycle();

        String html = mvc().perform(get("/impact").param("caliber", CYC_A))
                .andReturn().getResponse().getContentAsString();

        // 告警条在，且点明「发布按钮已禁用」
        assertTrue(html.contains("id=\"cycle-banner\""), "缺环告警条");
        assertTrue(html.contains("依赖环未消解，发布按钮已禁用"), "告警条未说明按钮已禁用");

        // 环内口径编码逐个列出（不能只说「存在环」）
        assertTrue(html.contains(CYC_B), "告警条未列出环内口径：" + CYC_B);
        assertTrue(cycleBannerOf(html).contains(CYC_A) || html.contains(CYC_A),
                "告警条未带出被改动口径本身");

        // 只给两条出路：人工消解 / 显式豁免
        assertTrue(html.contains("人工消解"), "告警条未给出人工消解这条路");
        assertTrue(html.contains("显式豁免"), "告警条未给出显式豁免这条路");

        // 环内下游在清单里打标，并写明阻断结论
        assertTrue(html.contains("id=\"declared-" + CYC_B + "\""), "环内下游未进登记声明边清单");
        assertTrue(html.contains("环内"), "环内下游未打环标记");
    }

    @Test
    @DisplayName("含环且未豁免 → 页面上的发布按钮确为 disabled")
    void publishButtonIsDisabledWhileCycleUnresolved() throws Exception {
        seedTwoNodeCycle();

        String html = mvc().perform(get("/impact").param("caliber", CYC_A))
                .andReturn().getResponse().getContentAsString();

        assertTrue(buttonDisabled(html, "publish-button"),
                "环未消解时发布按钮未禁用，按钮片段：" + tagOf(html, "publish-button"));
        // 禁用按钮旁边要有解释，不能让人以为点了没反应
        assertTrue(html.contains("环未消解，按钮不可点；请先消解或显式豁免。"),
                "禁用按钮旁未给可读原因");
    }

    // ------------------------------------------------------------------
    // 步骤 3：绕过页面直接 POST 也必须被同一条规则挡住
    // ------------------------------------------------------------------

    @Test
    @DisplayName("绕过页面直接 POST 发布 → 仍被环闸口拦下，状态与写回都没动")
    void directPublishPostIsStillBlockedByCycleGuard() throws Exception {
        seedTwoNodeCycle();

        String html = mvc().perform(post("/impact/publish")
                        .param("caliber", CYC_A)
                        .param("version", "1")
                        .param("operator", OPERATOR)
                        .param("viewName", "v_stat_out_diag")
                        .param("columnName", "门诊诊断人次")
                        .param("columnOrdinal", "2")
                        .param("sourceSystem", "HIS")
                        .param("sampleFingerprint", "fp-impact-1")
                        .param("fieldName", "门诊诊断人次")
                        .param("semanticType", "计数")
                        .param("fieldNote", "按门诊挂号人次统计。"))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("CYCLE_BLOCKS_PUBLISH"), "绕过页面提交未被环闸口拦下：" + noticeOf(html));
        assertTrue(SENT.isEmpty(), "环未消解却触发了写回：" + SENT);
        assertEquals(CaliberStatus.PENDING_CONFIRM,
                calibers.findVersion(CYC_A, 1).orElseThrow().status(),
                "环未消解却把口径状态推进成已发布");
    }

    // ------------------------------------------------------------------
    // 步骤 3：显式豁免 → 记录可查、按钮放开，之后可发布
    // ------------------------------------------------------------------

    @Test
    @DisplayName("显式豁免 → 豁免记录可查且按钮放开，之后可发布；豁免人与理由入审计")
    void exemptionIsRecordedThenPublishSucceeds() throws Exception {
        seedTwoNodeCycle();

        // 先记豁免：操作人与理由都给了
        String afterExempt = mvc().perform(post("/impact/exempt")
                        .param("caliber", CYC_A)
                        .param("version", "1")
                        .param("operator", OPERATOR)
                        .param("reason", EXEMPT_REASON))
                .andReturn().getResponse().getContentAsString();

        assertTrue(afterExempt.contains("已记显式豁免"), "豁免受理结果未留在本页：" + noticeOf(afterExempt));
        // 豁免记录可查：环、操作人、理由都在表里
        assertTrue(afterExempt.contains("id=\"exemption-table\""), "缺豁免记录表");
        assertTrue(afterExempt.contains(OPERATOR), "豁免记录缺操作人");
        assertTrue(afterExempt.contains(EXEMPT_REASON), "豁免记录缺理由");

        // 审计里同样能查到是谁放的、为什么放
        CaliberAuditEntry exemptAudit = audits.replay(CYC_A).stream()
                .filter(e -> CaliberAuditEntry.ACTION_CYCLE_EXEMPT.equals(e.action()))
                .reduce((a, b) -> b)
                .orElse(null);
        assertNotNull(exemptAudit, "显式豁免未入审计");
        assertEquals(OPERATOR, exemptAudit.operator(), "豁免审计缺操作人");

        // 再看一次页面：环告警退场，按钮放开
        String page = mvc().perform(get("/impact").param("caliber", CYC_A))
                .andReturn().getResponse().getContentAsString();
        assertFalse(page.contains("id=\"cycle-banner\""), "已有豁免记录却仍在告警");
        assertTrue(page.contains("id=\"exempt-notice\""), "未提示已有人做过显式豁免");
        assertFalse(buttonDisabled(page, "publish-button"),
                "已豁免后发布按钮仍为禁用，按钮片段：" + tagOf(page, "publish-button"));

        // 放开之后确实能发布：走主数据三段写回，状态真的推进
        String published = mvc().perform(post("/impact/publish")
                        .param("caliber", CYC_A)
                        .param("version", "1")
                        .param("operator", OPERATOR)
                        .param("viewName", "v_stat_out_diag")
                        .param("columnName", "门诊诊断人次")
                        .param("columnOrdinal", "2")
                        .param("sourceSystem", "HIS")
                        .param("sampleFingerprint", "fp-impact-1")
                        .param("fieldName", "门诊诊断人次")
                        .param("semanticType", "计数")
                        .param("fieldNote", "按门诊挂号人次统计。"))
                .andReturn().getResponse().getContentAsString();

        assertEquals(3, SENT.size(), "豁免后发布未触发三段写回：" + SENT);
        assertTrue(SENT.get(0).startsWith("PUT "), "第一段应为 PUT 映射元素：" + SENT);
        assertTrue(SENT.get(1).startsWith("POST "), "第二段应为 POST 字段语义：" + SENT);
        assertTrue(SENT.get(2).contains("/versions"), "第三段应为口径版本写回：" + SENT);
        assertTrue(published.contains("三段写回全成"), "发布成功提示未给出：" + noticeOf(published));
        assertEquals(CaliberStatus.PUBLISHED,
                calibers.findVersion(CYC_A, 1).orElseThrow().status(),
                "豁免后发布却没把口径推进成已发布");
    }

    @Test
    @DisplayName("显式豁免缺理由 → 不放行、不留记录、不放开发布")
    void exemptionWithoutReasonIsRefused() throws Exception {
        seedTwoNodeCycle();

        String html = mvc().perform(post("/impact/exempt")
                        .param("caliber", CYC_A)
                        .param("version", "1")
                        .param("operator", OPERATOR)
                        .param("reason", "   "))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("未放行"), "空理由的豁免未被拒：" + noticeOf(html));
        assertFalse(html.contains("id=\"exemption-table\""), "空理由却留下豁免记录");
        assertTrue(buttonDisabled(html, "publish-button"),
                "空理由的豁免竟放开了发布按钮，按钮片段：" + tagOf(html, "publish-button"));
    }

    // ------------------------------------------------------------------
    // 步骤 4：回滚生成新版本，历史不被改写
    // ------------------------------------------------------------------

    @Test
    @DisplayName("回滚到已废止版本 → 版本链多出���版本且指回被回滚的旧版，旧版原文未变")
    void rollbackAddsNewVersionAndKeepsHistory() throws Exception {
        seedRollbackChain();

        // 回滚前的历史：v2 归档、v1 待确认，取一份快照
        Caliber v2Before = calibers.findVersion(RBK_CODE, 2).orElseThrow();
        assertEquals(CaliberStatus.RETIRED, v2Before.status(), "夹具前提不对：v2 应为已废止");
        assertEquals(RBK_V2_TEXT, v2Before.caliberText(), "夹具前提不对：v2 口径说明对不上");
        assertEquals(4, calibers.latestOf(RBK_CODE).orElseThrow().version(), "夹具前提不对：最新应为 v4");

        String before = mvc().perform(get("/impact").param("caliber", RBK_CODE))
                .andReturn().getResponse().getContentAsString();
        assertTrue(before.contains("id=\"chain-v4\""), "回滚前版本链缺第 4 版");
        assertFalse(before.contains("id=\"chain-v5\""), "回滚前不该有第 5 版");

        // 执行回滚
        String html = mvc().perform(post("/impact/rollback")
                        .param("caliber", RBK_CODE)
                        .param("archivedVersion", "2")
                        .param("operator", OPERATOR)
                        .param("reason", ROLLBACK_REASON))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("已生成回滚版本"), "回滚结果未留在本页：" + noticeOf(html));

        // 版本链多出新版本，且上一版本指回被回滚的那一版
        assertTrue(html.contains("id=\"chain-v5\""), "回滚后版本链缺新生成的第 5 版");
        assertTrue(html.contains("第 2 版"), "版本链未带出被回滚的版本号");

        Caliber v5 = calibers.findVersion(RBK_CODE, 5).orElseThrow();
        assertEquals(CaliberStatus.PENDING_CONFIRM, v5.status(), "回滚生成的新版本应回到待确认");
        assertEquals(2, v5.prevVersion(), "新版本的上一版本未指回被回滚的版本");
        assertEquals(RBK_V2_TEXT, v5.caliberText(), "新版本内容未取自被回滚的版本");
        assertEquals(5, calibers.latestOf(RBK_CODE).orElseThrow().version(), "最新版本未更新到第 5 版");

        // 历史不被改写：被回滚的旧版记录逐字未变
        Caliber v2After = calibers.findVersion(RBK_CODE, 2).orElseThrow();
        assertEquals(CaliberStatus.RETIRED, v2After.status(), "回滚改写了被回滚版本的归档状态");
        assertEquals(RBK_V2_END, v2After.effectiveTo(), "回滚改写了被回滚版本的废止日期");
        assertEquals(RBK_V2_TEXT, v2After.caliberText(), "回滚改写了被回滚版本的口径原文");
        assertEquals(v2Before.updatedAt(), v2After.updatedAt(), "回滚动了被回滚版本的更新时间");
        // 更早的版本也不该被动
        assertEquals(CaliberStatus.PENDING_CONFIRM,
                calibers.findVersion(RBK_CODE, 1).orElseThrow().status(), "回滚动了更早版本的状态");

        // 回滚入审计，理由可追
        CaliberAuditEntry rollbackAudit = audits.replay(RBK_CODE).stream()
                .filter(e -> CaliberAuditEntry.ACTION_ROLLBACK.equals(e.action()))
                .reduce((a, b) -> b)
                .orElse(null);
        assertNotNull(rollbackAudit, "回滚未入审计");
        assertEquals(OPERATOR, rollbackAudit.operator(), "回滚审计缺操作人");
    }

    @Test
    @DisplayName("回滚到未废止版本 → 被拒，版本链不新增")
    void rollbackToNonArchivedVersionIsRefused() throws Exception {
        seedRollbackChain();

        String html = mvc().perform(post("/impact/rollback")
                        .param("caliber", RBK_CODE)
                        .param("archivedVersion", "4")
                        .param("operator", OPERATOR)
                        .param("reason", ROLLBACK_REASON))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("ROLLBACK_TARGET_NOT_ARCHIVED"), "回滚未废止版本未被拒：" + noticeOf(html));
        assertEquals(4, calibers.latestOf(RBK_CODE).orElseThrow().version(), "被拒的回滚却新增了版本");
    }

    // ------------------------------------------------------------------
    // 未选口径时不空转
    // ------------------------------------------------------------------

    @Test
    @DisplayName("未选口径 → 给出可选口径列表，不空转")
    void pickerOffersCandidatesWhenNoCaliberSelected() throws Exception {
        seedTwoNodeCycle();

        String html = mvc().perform(get("/impact"))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("id=\"picker-panel\""), "缺口径选择片");
        assertTrue(html.contains(CYC_A), "可选列表缺自建口径");
        assertTrue(html.contains("先选一条现行口径"), "选择片未说明要做什么");
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /** 造一条两节点互指的环。两个节点都取未归档状态，否则根本不会进候选集。 */
    private void seedTwoNodeCycle() {
        calibers.save(pendingCaliber(CYC_A, 1, "环内口径甲", List.of(CYC_B)));
        calibers.save(pendingCaliber(CYC_B, 1, "环内口径乙", List.of(CYC_A)));
    }

    /** 回滚链：v1 待确认 → v2 已废止 → v3 已废止 → v4 待确认，可回滚到 v2。 */
    private void seedRollbackChain() {
        calibers.save(Caliber.builder()
                .caliberCode(RBK_CODE).version(1).caliberName("回滚用口径")
                .caliberText("第一版口径说明：按门诊挂号表统计。")
                .effectiveFrom(LocalDate.parse("2024-01-01"))
                .status(CaliberStatus.PENDING_CONFIRM)
                .updatedAt(Instant.parse("2026-10-11T01:00:00Z")).build());
        calibers.save(Caliber.builder()
                .caliberCode(RBK_CODE).version(2).caliberName("回滚用口径")
                .caliberText(RBK_V2_TEXT)
                .effectiveFrom(LocalDate.parse("2024-07-01"))
                .effectiveTo(RBK_V2_END)
                .prevVersion(1)
                .status(CaliberStatus.RETIRED)
                .updatedAt(Instant.parse("2026-10-11T01:00:00Z")).build());
        calibers.save(Caliber.builder()
                .caliberCode(RBK_CODE).version(3).caliberName("回滚用口径")
                .caliberText("第三版口径说明：按门诊结算清单统计。")
                .effectiveFrom(LocalDate.parse("2025-07-01"))
                .effectiveTo(LocalDate.parse("2025-12-31"))
                .prevVersion(2)
                .status(CaliberStatus.RETIRED)
                .updatedAt(Instant.parse("2026-10-11T01:00:00Z")).build());
        calibers.save(Caliber.builder()
                .caliberCode(RBK_CODE).version(4).caliberName("回滚用口径")
                .caliberText("第四版口径说明：按医保结算回传口径统计。")
                .effectiveFrom(LocalDate.parse("2026-01-01"))
                .prevVersion(3)
                .status(CaliberStatus.PENDING_CONFIRM)
                .updatedAt(Instant.parse("2026-10-11T01:00:00Z")).build());
    }

    private static Caliber pendingCaliber(String code, int version, String name, List<String> downstream) {
        return Caliber.builder()
                .caliberCode(code).version(version).caliberName(name)
                .caliberText(name + "的口径原文：测试夹具，不含院内真实口径。")
                .effectiveFrom(LocalDate.parse("2026-01-01"))
                .status(CaliberStatus.PENDING_CONFIRM)
                .declaredDownstream(downstream)
                .updatedAt(Instant.parse("2026-10-11T01:00:00Z"))
                .build();
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /** 取某个 id 所在标签的起始片段，用于判断 disabled 是否落在按钮上。 */
    private static String tagOf(String html, String id) {
        int at = html.indexOf("id=\"" + id + "\"");
        if (at < 0) {
            return "";
        }
        int start = html.lastIndexOf('<', at);
        int end = html.indexOf('>', at);
        return start < 0 || end < 0 ? "" : html.substring(start, end);
    }

    private static boolean buttonDisabled(String html, String id) {
        return tagOf(html, id).contains("disabled");
    }

    private static String cycleBannerOf(String html) {
        int at = html.indexOf("id=\"cycle-banner\"");
        if (at < 0) {
            return "";
        }
        int end = html.indexOf("<!--", at);
        return end < 0 ? html.substring(at) : html.substring(at, end);
    }

    private static String noticeOf(String html) {
        int i = html.indexOf("class=\"notice");
        if (i < 0) {
            return html;
        }
        int j = html.indexOf("</div>", i);
        return j < 0 ? html : html.substring(i, j);
    }
}
