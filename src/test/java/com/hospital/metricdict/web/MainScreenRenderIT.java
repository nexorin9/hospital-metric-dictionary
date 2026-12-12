package com.hospital.metricdict.web;

import com.hospital.metricdict.expand.ExpandService;
import com.hospital.metricdict.expand.RequestExpressionMapper;
import com.hospital.metricdict.mapping.ColumnMatchResult;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.mapping.UnmappedColumn;
import com.hospital.metricdict.mapping.UnmappedReason;
import com.hospital.metricdict.unmapped.AttemptedPath;
import com.hospital.metricdict.unmapped.MatchFailureCode;
import com.hospital.metricdict.unmapped.UnmappedEntry;
import com.hospital.metricdict.unmapped.UnmappedList;
import com.hospital.metricdict.policy.PathThresholdPolicy;
import com.hospital.metricdict.terms.TerminologyClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 候选口径集主屏的页面渲染用例（第一屏）。
 *
 * <p>注入一个<b>脱敏样例批次</b>：5 列，3 列挂上（精确 / 别名 / 模式）、2 列挂不上
 * （低于路径阈值 / 压根没候选）。用例盯的是任务约定的那几件事：
 * <ol>
 *   <li>候选口径原文全文与生效期间真的渲染出来了（复核的人得能逐字读到口径怎么算）；</li>
 *   <li>每列都带置信度与命中路径，低于该路径阈值的挂载带 {@code needs-review}；</li>
 *   <li><b>挂不上的列单独成片</b>——两条未挂载列标识在整个页面里各只出现一次，
 *       证明它们没混进挂载结果表；</li>
 *   <li>已废止版本单列一片，不与现行版本混排。</li>
 * </ol>
 *
 * <p>未挂载列名与批次号均用样例占位值（不含任何真实机构标识），样例值只留在
 * 登记形态摘要里，页面不渲染样例原文。
 */
@SpringBootTest
@TestPropertySource(properties = {"dict.sample-mode=true", "fhir.terminology.base=", "fhir.terminology.token="})
class MainScreenRenderIT {

    /** 样例批次视图名，与主屏默认视图一致。 */
    private static final String VIEW = MainScreenController.DEFAULT_VIEW;
    private static final String BATCH_NO = "样例批次-01";
    private static final String REQUEST = "上个月住院次均费用统方";

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedTestClock() {
            return Clock.fixed(Instant.parse("2026-10-11T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
        }
    }

    /** 样例取数实现：本轮匹配产出路径尚未接进 Web 进程，这里给一份脱敏样例批次。 */
    @TestConfiguration
    static class SampleProviders {

        @Bean
        @Primary
        MatchReportProvider sampleMatchReportProvider() {
            return viewName -> VIEW.equals(viewName) ? Optional.of(sampleReport()) : Optional.empty();
        }

        @Bean
        @Primary
        UnmappedListProvider sampleUnmappedListProvider() {
            return viewName -> VIEW.equals(viewName) ? Optional.of(sampleList()) : Optional.empty();
        }
    }

    @Autowired
    private WebApplicationContext context;

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    // ---------------------------------------------------------------- 样例批次

    private static ExportColumn column(int ordinal, String name, String... samples) {
        return new ExportColumn(VIEW, ordinal, name, List.of(samples),
                "fp-sample-" + ordinal, BATCH_NO, Instant.parse("2026-10-11T01:00:00Z"));
    }

    /** 3 列挂上：精确 0.95、别名 0.82、模式 0.50（模式路径阈值 0.55，故第 3 列需复核）。 */
    private static MatchReport sampleReport() {
        PathThresholdPolicy p = PathThresholdPolicy.defaults();
        ExportColumn c1 = column(1, "门诊诊断人次", "1203", "1188", "1261");
        ExportColumn c2 = column(2, "门诊处方数", "4021", "3987");
        ExportColumn c3 = column(3, "门诊退号人次", "41", "37", "52");

        MatchCandidate k1 = new MatchCandidate("MT-OUT-DIAG-001", "门诊诊断人次统计口径",
                MatchPath.EXACT, 0.95, "列名与口径名逐字一致");
        MatchCandidate k2 = new MatchCandidate("MT-OUT-RX-001", "门诊处方数统计口径",
                MatchPath.ALIAS, 0.82, "别名表命中：门诊处方数→门诊处方数统计口径");
        MatchCandidate k3 = new MatchCandidate("MT-OUT-DIAG-001", "门诊诊断人次统计口径",
                MatchPath.PATTERN, 0.50, "仅「门诊…人次」模式相近");

        List<ColumnMatchResult> matched = List.of(
                new ColumnMatchResult(c1, List.of(k1), k1),
                new ColumnMatchResult(c2, List.of(k2), k2),
                new ColumnMatchResult(c3, List.of(k3), k3));

        ExportColumn c4 = column(4, "门诊绿色通道补录人次", "23", "19");
        ExportColumn c5 = column(5, "门诊随访完成率", "0.82", "0.79");
        MatchCandidate near4 = new MatchCandidate("MT-IN-COST-001", "住院次均费用统计口径",
                MatchPath.PATTERN, 0.42, "仅「…率/次均」模式相近");
        List<UnmappedColumn> unmapped = List.of(
                UnmappedColumn.belowThreshold(c4, near4, 0.55),
                UnmappedColumn.noHit(c5));

        // 阈值取本批采用的挂载档：0.50。已挂上的三列置信度都 ≥ 0.50，
        // 逐列是否达标仍按各自路径的阈值判（模式列 0.50 < 0.55 → needs-review）。
        double threshold = p.thresholdFor(MatchPath.PATTERN) - 0.05;
        return new MatchReport(VIEW, matched, unmapped, 5, threshold);
    }

    /** 2 条未挂载列：一条低于路径阈值（有路径痕迹），一条压根没有候选。 */
    private static UnmappedList sampleList() {
        ExportColumn c4 = column(4, "门诊绿色通道补录人次", "23", "19");
        ExportColumn c5 = column(5, "门诊随访完成率", "0.82", "0.79");

        UnmappedEntry e4 = new UnmappedEntry(VIEW, 4, "门诊绿色通道补录人次",
                UnmappedReason.BELOW_THRESHOLD, MatchFailureCode.BELOW_PATH_THRESHOLD,
                List.of(AttemptedPath.failed(MatchPath.EXACT, 0.90, 0.00,
                                MatchFailureCode.NO_CANDIDATE),
                        AttemptedPath.failed(MatchPath.ALIAS, 0.80, 0.00,
                                MatchFailureCode.NO_CANDIDATE),
                        AttemptedPath.failed(MatchPath.PATTERN, 0.55, 0.42,
                                MatchFailureCode.BELOW_PATH_THRESHOLD),
                        AttemptedPath.notTried(MatchPath.MODEL, 0.75)),
                "MT-IN-COST-001", 0.42,
                UnmappedEntry.shapeOf(c4),
                "模式命中但置信度低于该路径阈值；如认定该挂这条，请走确认流程补记审计");

        UnmappedEntry e5 = new UnmappedEntry(VIEW, 5, "门诊随访完成率",
                UnmappedReason.NO_HIT, MatchFailureCode.NO_CANDIDATE,
                List.of(AttemptedPath.failed(MatchPath.EXACT, 0.90, 0.00,
                                MatchFailureCode.NO_CANDIDATE),
                        AttemptedPath.failed(MatchPath.ALIAS, 0.80, 0.00,
                                MatchFailureCode.NO_CANDIDATE),
                        AttemptedPath.failed(MatchPath.PATTERN, 0.55, 0.00,
                                MatchFailureCode.NO_CANDIDATE),
                        AttemptedPath.notTried(MatchPath.MODEL, 0.75)),
                "", 0.0,
                UnmappedEntry.shapeOf(c5),
                "四条路径均未命中任何候选；如该列确需口径，请走处置流转新建口径或标记不适用");

        return new UnmappedList(VIEW, List.of(e4, e5), 5, 0.50);
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("主屏一屏三片：候选口径带原文与生效期间，3 列挂上带置信度，2 列未挂载单独成片")
    void mainScreenRendersAllThreeShards() throws Exception {
        String html = mvc().perform(get("/main/expand").param("view", VIEW).param("request", REQUEST))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"))
                .andReturn().getResponse().getContentAsString();

        // 上方批次信息条：视图名、批次号、列数三段都对得上
        assertTrue(html.contains("id=\"batch-header\""), "缺批次信息条");
        assertTrue(html.contains(VIEW), "批次信息条未带视图名");
        assertTrue(html.contains(BATCH_NO), "批次信息条未带批次号");
        assertTrue(html.contains("5 列：挂上 3 列，挂不上 2 列"), "批次信息条列数口径不对：" + html);

        // 左片：候选口径集，每条带口径原文全文与生效期间
        assertTrue(html.contains("id=\"candidate-panel\""), "缺候选口径片");
        assertTrue(html.contains("生效期间："), "候选口径未渲染生效期间");
        assertTrue(html.contains("点开看口径原文"), "候选口径未给口径原文入口");
        assertTrue(html.contains("id=\"txt-MT-IN-COST-001-1\""), "口径原文容器缺失：" + html);
        // 诉求句确实进了候选集（不是空片）
        assertTrue(html.contains("MT-IN-COST-001"), "候选口径集为空：" + html);

        // 右片：3 条挂载结果，各带置信度与命中路径
        assertTrue(html.contains("id=\"matched-panel\""), "缺挂载结果片");
        assertTrue(html.contains("3 列已挂上"), "挂载结果片未显示已挂列数");
        for (String colName : List.of("门诊诊断人次", "门诊处方数", "门诊退号人次")) {
            assertTrue(html.contains(">" + colName + "<"), "挂载结果缺列：" + colName);
        }
        assertTrue(html.contains("0.95"), "缺精确路径置信度");
        assertTrue(html.contains("0.82"), "缺别名路径置信度");
        assertTrue(html.contains("0.50"), "缺模式路径置信度");
        assertTrue(html.contains("精确"), "缺命中路径标记");
        assertTrue(html.contains("别名"), "缺命中路径标记");
        assertTrue(html.contains("模式"), "缺命中路径标记");
        // 低于模式路径阈值 0.55 的那一列要打 needs-review，且其余两列不打。
        // 标记渲染为 <span class="review" title="needs-review">，按 class 计一次
        // （同一行里 title 属性与文本各出现一次，按 needs-review 文本计会翻倍）。
        assertEquals(1, countOf(html, "class=\"review\""), "needs-review 标记数量不对");
        assertTrue(html.contains("title=\"needs-review\""), "needs-review 缺 title 说明");
        assertTrue(html.contains("低于「模式」路径阈值 0.55"), "未标出模式列的复核原因");

        // 下方片：未挂载列单独成片，带失败原因码
        assertTrue(html.contains("id=\"unmapped-panel\""), "缺未挂载列片");
        assertTrue(html.contains("挂不上的列（未挂载列 · 不含口径判定结果）"),
                "未挂载片标题口径不对：" + html);
        assertTrue(html.contains("本视图共 5 列，其中 2 列挂不上"), "未挂载片未给本批概览");
        assertTrue(html.contains("BELOW_PATH_THRESHOLD"), "未挂载片缺失败原因码");
        assertTrue(html.contains("NO_CANDIDATE"), "未挂载片缺失败原因码");
        assertTrue(html.contains("模式 0.42&lt;0.55"), "未挂载片未渲染路径痕迹：" + html);
        assertTrue(html.contains("（无）"), "未挂载行未把目标口径标成（无）");

        // 关键不变量：两条未挂载列标识在整个页面里各只出现一次，
        // 即它们没有被混排进挂载结果表。表格里列标识格紧跟在列名格之后。
        for (String colName : List.of("门诊绿色通道补录人次", "门诊随访完成率")) {
            int idx = html.indexOf(">" + colName + "<");
            assertTrue(idx > 0, "未挂载列未出现在页面：" + colName);
            // 列标识单元格形如 v_stat_outpatient#4#门诊绿色通道补录人次
            String after = html.substring(idx, Math.min(html.length(), idx + 160));
            assertTrue(after.contains(VIEW + "#" + ordinalOf(colName) + "#" + colName),
                    "未挂载行缺列标识：" + colName + " / " + after);
            assertEquals(1, countOf(html, VIEW + "#" + ordinalOf(colName) + "#" + colName),
                    "未挂载列被混排进挂载结果表：" + colName);
        }

        // 已废止版本片：当前样例集内无 RETIRED 版本，页面不应渲染出该片
        assertFalse(html.contains("id=\"retired-panel\""), "无已废止版本时不应渲染该片");
    }

    @Test
    @DisplayName("已废止版本与现行版本分两片，不混排")
    void retiredVersionsAreSeparatedFromActiveOnes() {
        ExpandService.CaliberView active = new ExpandService.CaliberView(
                "MT-OUT-DIAG-001", 2, "门诊诊断人次统计口径", "",
                "口径原文：按门诊挂号人次统计，撤销号不计。",
                "2025-07-01", "长期有效", "2025-07-01 起长期有效", "PUBLISHED", List.of());
        ExpandService.CaliberView retired = new ExpandService.CaliberView(
                "MT-OUT-DIAG-001", 1, "门诊诊断人次统计口径", "",
                "口径原文（旧版）：按门诊挂号人次统计，含撤销号。",
                "2024-01-01", "2025-06-30", "2024-01-01 至 2025-06-30", "RETIRED", List.of());

        // 构造器共 18 个分量，裸 null / Map.of() / List.of() 无法推断类型，这里逐个给出显式类型
        RequestExpressionMapper.Mapping mapping = null;
        java.util.Map<String, Object> facets = java.util.Map.of();
        java.util.List<ExpandService.RejectedView> rejected = java.util.List.of();
        java.util.List<String> warnings = java.util.List.of();
        TerminologyClient.Check check = new TerminologyClient.Check("未配置对接端点", "", false,
                "TERMS_NOT_CONFIGURED", "术语服务未配置对接端点", List.of());

        ExpandService.ExpandResult result = new ExpandService.ExpandResult(
                REQUEST, "", "", "", mapping, facets, "", List.of(active, retired),
                rejected, warnings, "linecheck", "fp-rules", false, false, "", "", check,
                java.time.LocalDate.of(2026, 10, 11));

        MainScreenView.Screen screen = MainScreenView.of(result, VIEW,
                Optional.of(sampleReport()), Optional.of(sampleList()),
                new TerminologyClient.Check("未配置对接端点", "", false, "TERMS_NOT_CONFIGURED",
                        "术语服务未配置对接端点", List.of()));

        assertEquals(1, screen.getActiveCandidateCount(), "现行版本片条数不对");
        assertEquals(1, screen.getRetiredCandidateCount(), "已废止版本片条数不对");
        assertEquals("MT-OUT-DIAG-001", screen.activeCandidates().get(0).caliberCode());
        assertEquals("MT-OUT-DIAG-001", screen.retiredCandidates().get(0).caliberCode());
        assertTrue(screen.retiredCandidates().get(0).retired(), "已废止版本未标 retired");
        assertEquals("2024-01-01 至 2025-06-30",
                screen.retiredCandidates().get(0).effectivePeriod(), "已废止版本生效期间不对");
        assertFalse(screen.activeCandidates().get(0).caliberText()
                        .equals(screen.retiredCandidates().get(0).caliberText()),
                "两版口径原文应各不相同，便于分辨现在按哪条算");
    }

    @Test
    @DisplayName("术语服务不可达 → 未挂载片给显式错误码与未判定标记，不留空白")
    void unreachableTerminologyShowsExplicitError() {
        MainScreenView.Screen screen = MainScreenView.of(null, VIEW,
                Optional.of(sampleReport()), Optional.of(sampleList()),
                new TerminologyClient.Check("对端不可达", "http://127.0.0.1:1/fhir", false,
                        "TERMS_UNREACHABLE", "连接被拒绝", List.of()));

        MainScreenView.UnmappedShard shard = screen.unmapped();
        assertTrue(shard.hasError(), "不可达时未挂载片应带错误码");
        assertEquals("TERMS_UNREACHABLE", shard.errorCode(), "错误码不对");
        assertFalse(shard.produced(), "不可达时不得声称已产出清单");
        assertTrue(shard.undecided(), "不可达时该片须标未判定");
        assertTrue(shard.rows().isEmpty(), "不可达时不得再渲染成结论行");
        assertTrue(shard.errorMessage().contains("不是「判定为没有口径」"), "错误说明未与「无口径」区分");
        // 未配置 ≠ 不可达：没配端点时不报不可达，免得运维照着错误提示去查网络
        MainScreenView.Screen notConfigured = MainScreenView.of(null, VIEW,
                Optional.empty(), Optional.of(sampleList()),
                new TerminologyClient.Check("未配置对接端点", "", false,
                        "TERMS_NOT_CONFIGURED", "术语服务未配置对接端点", List.of()));
        assertFalse(notConfigured.unmapped().hasError(), "未配置端点不该报不可达");
        assertTrue(notConfigured.unmapped().produced(), "未配置端点时清单仍应渲染");
    }

    @Test
    @DisplayName("未产出挂不上清单 → 页面说「未产出」，不谎称全部挂上")
    void missingUnmappedListIsNotReportedAsEmpty() {
        MainScreenView.Screen screen = MainScreenView.of(null, VIEW,
                Optional.empty(), Optional.empty(),
                new TerminologyClient.Check("未配置对接端点", "", false, "TERMS_NOT_CONFIGURED",
                        "术语服务未配置对接端点", List.of()));

        assertFalse(screen.unmapped().produced(), "空清单不应标为已产出");
        assertEquals("本批未产出挂不上列清单（尚未跑匹配，不代表全部挂上）。",
                screen.unmapped().emptyNote(), "未产出占位措辞不对");
        assertEquals(0, screen.matchedRows().size(), "未产出时不应给出挂载行");
    }

    private static int ordinalOf(String colName) {
        return "门诊绿色通道补录人次".equals(colName) ? 4 : 5;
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
