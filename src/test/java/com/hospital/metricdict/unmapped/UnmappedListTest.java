package com.hospital.metricdict.unmapped;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.ColumnMatchResult;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.mapping.UnmappedColumn;
import com.hospital.metricdict.mapping.UnmappedReason;
import com.hospital.metricdict.policy.PathThresholdPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「挂不上的列」清单验收。
 *
 * <p>四段：① 全部匹配路径失败时列必须进清单且 {@code target_code} 恒空；
 * ② 构造低置信输入，断言即使最近邻有候选也<b>不得</b>返回口径（禁止兜底归类）；
 * ③ 导出件自成一片（自带清单类型标题行、含 target_code 列）、UTF-8 BOM、RFC4180 转义、
 * 数据行数与清单条目一致；④ 三种处置去向各写一行审计，字段不合法一律拒绝落库。
 *
 * <p>样例值只取金额与枚举形态，不含姓名、住院号、手机号、身份证号等可定位到人的标识；
 * 测试走内存库（jdbc:h2:mem:），只存在于测试数据层，不写任何真实院内库。
 */
class UnmappedListTest {

    private static final String VIEW = "v_ward_fee_sum";

    private PathThresholdPolicy policy;

    @BeforeEach
    void setUp() {
        policy = PathThresholdPolicy.defaults();
    }

    // ---------- ① 全部路径失败 → 进清单，target_code 空 ----------

    @Test
    @DisplayName("四条路径均无候选：列进入清单，五条路径全部未跑，target_code 为空")
    void allPathsFailEntersListWithEmptyTargetCode() {
        ExportColumn col = column(1, "病区自设说明列");
        UnmappedColumn noHit = UnmappedColumn.noHit(col);

        UnmappedList list = UnmappedListAggregator.aggregate(
                report(List.of(), List.of(noHit), 6), Map.of(), policy);

        assertEquals(1, list.size());
        assertEquals(VIEW, list.viewName());
        UnmappedEntry entry = list.entries().get(0);
        assertEquals(UnmappedReason.NO_HIT, entry.reason());
        assertEquals(MatchFailureCode.NO_CANDIDATE, entry.failureCode());
        assertEquals(col.triple(), entry.triple());
        assertTrue(entry.targetCode().isEmpty(), "挂不上的列不得带出目标口径");
        assertEquals(VIEW + "#1#病区自设说明列", entry.triple());
        assertEquals(MatchPath.values().length, entry.attemptedPaths().size());
        assertFalse(entry.anyAttempted(), "无候选时各路径均未跑出候选");
        list.assertNoTargetCode();
        NoFallbackGuard.assertListCarriesNoTargetCode(list);
    }

    // ---------- ② 低置信输入：有最近邻候选也必须返回空 ----------

    @Test
    @DisplayName("低置信输入：最近邻候选照样不返回口径，target_code 仍为空")
    void lowConfidenceInputNeverFallsBackToNearest() {
        ExportColumn col = column(2, "退费金额(元)");
        MatchCandidate weak = new MatchCandidate("CAL-FEE-0042", "退费金额", MatchPath.PATTERN,
                0.42, "列名含「退费」二字，形似但口径粒度未必一致");
        double threshold = policy.thresholdFor(MatchPath.PATTERN);
        UnmappedColumn below = UnmappedColumn.belowThreshold(col, weak, threshold);

        UnmappedList list = UnmappedListAggregator.aggregate(
                report(List.of(), List.of(below), 6),
                Map.of(col.triple(), List.of(weak)), policy);

        UnmappedEntry entry = list.entries().get(0);
        assertEquals(UnmappedReason.BELOW_THRESHOLD, entry.reason());
        // 最近邻信息给人看，不等于挂载结果
        assertEquals("CAL-FEE-0042", entry.nearestCaliberCode());
        assertEquals(0.42, entry.nearestConfidence(), 1e-9);
        assertTrue(entry.targetCode().isEmpty(), "低于阈值的最近邻不得成为挂载结果");
        NoFallbackGuard.assertListCarriesNoTargetCode(list);

        // 兜底闸门本身：单条低置信候选与多条低置信候选都返回空
        assertEquals("", NoFallbackGuard.targetCodeFor(List.of(weak), policy));
        assertEquals("", NoFallbackGuard.targetCodeFor(List.of(
                weak,
                new MatchCandidate("CAL-FEE-0099", "其他退费", MatchPath.ALIAS, 0.71, "别名表形似")
        ), policy));
        // 唯一一条过了本路径阈值时才给口径——闸门不是「一律不给」
        assertEquals("CAL-FEE-0099", NoFallbackGuard.targetCodeFor(List.of(
                new MatchCandidate("CAL-FEE-0099", "其他退费", MatchPath.ALIAS, 0.86, "别名表命中")
        ), policy));

        // 路径痕迹里应留「模式 0.42<0.55 命中但低于该路径置信度阈值」
        AttemptedPath pattern = entry.attemptedPaths().stream()
                .filter(p -> p.path() == MatchPath.PATTERN).findFirst().orElseThrow();
        assertTrue(pattern.attempted());
        assertEquals(MatchFailureCode.BELOW_PATH_THRESHOLD, pattern.failureCode());
        assertEquals(threshold, pattern.threshold(), 1e-9);
        assertTrue(entry.attemptedSummary().contains("低于该路径置信度阈值"), entry.attemptedSummary());
    }

    @Test
    @DisplayName("并列最高分：判为歧义待人工择一，target_code 仍为空；对端未返回才叫「未判定」")
    void tiedTopCandidatesStayUnresolved() {
        ExportColumn col = column(3, "收入分类");
        MatchCandidate a = new MatchCandidate("CAL-CLS-01", "收入分类甲", MatchPath.ALIAS, 0.62, "别名表命中");
        MatchCandidate b = new MatchCandidate("CAL-CLS-02", "收入分类乙", MatchPath.ALIAS, 0.62, "别名表命中");
        UnmappedColumn ambiguous = UnmappedColumn.ambiguous(col, a, 0.62);
        ExportColumn pending = column(9, "待对端回填列");
        UnmappedColumn undecided = UnmappedColumn.undecided(pending, "TERMINOLOGY_UNREACHABLE",
                "术语服务本轮不可达");

        UnmappedList list = UnmappedListAggregator.aggregate(
                report(List.of(), List.of(ambiguous, undecided), 6),
                Map.of(col.triple(), List.of(a, b)), policy);

        UnmappedEntry entry = list.entries().get(0);
        assertEquals(UnmappedReason.AMBIGUOUS, entry.reason());
        assertEquals(MatchFailureCode.TOP_TIE, entry.failureCode());
        assertTrue(entry.targetCode().isEmpty());
        // 并列最高分是「已判为歧义」，机器不择一；真正未判定的是对端没回结果的那一列
        assertTrue(entry.decided());
        assertFalse(list.entries().get(1).decided(), "对端未返回结果的列未判定，不得当作无映射");
        assertEquals(MatchFailureCode.UPSTREAM_UNDECIDED, list.entries().get(1).failureCode());
        assertTrue(list.hasUndecided());
        NoFallbackGuard.assertListCarriesNoTargetCode(list);
    }

    @Test
    @DisplayName("兜底闸门：已挂上但低于该路径阈值的一律阻断整轮结果")
    void belowThresholdBindingIsBlocked() {
        ExportColumn col = column(4, "科室编码");
        MatchCandidate weak = new MatchCandidate("CAL-DEPT-01", "科室", MatchPath.EXACT, 0.61, "形似");
        MatchReport bad = report(List.of(new ColumnMatchResult(col, List.of(weak), weak)),
                List.of(), 6);

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> NoFallbackGuard.assertNoBelowThresholdFallback(bad, policy));
        assertEquals(DictionaryErrorCode.FALLBACK_BELOW_THRESHOLD, e.errorCode());
        assertTrue(e.getMessage().contains("低于该路径阈值"), e.getMessage());
    }

    // ---------- ③ 导出件自成一片 ----------

    @Test
    @DisplayName("导出件：自带清单类型标题行、target_code 列恒空、UTF-8 BOM、RFC4180 转义、行数一致")
    void exportIsItsOwnSliceAndSelfIdentifying() {
        ExportColumn col = new ExportColumn(VIEW, 5, "退费,金额\"备注\"", List.of("1,024.00", "980.50"),
                "fp-1", null, Instant.parse("2026-03-02T01:00:00Z"));
        MatchCandidate weak = new MatchCandidate("CAL-FEE-0042", "退费金额", MatchPath.PATTERN,
                0.42, "形似");
        UnmappedList list = UnmappedListAggregator.aggregate(
                report(List.of(), List.of(UnmappedColumn.belowThreshold(col, weak, 0.55)), 6),
                Map.of(col.triple(), List.of(weak)), policy);

        String csv = UnmappedListExporter.export(list);
        String download = UnmappedListExporter.exportForDownload(list);

        // ① 自成一片：标题行写明「挂不上的列」，表头含 target_code
        assertTrue(csv.startsWith(UnmappedListExporter.SECTION_TITLE), csv);
        assertTrue(csv.contains("清单类型：挂不上的列"));
        assertEquals("target_code", UnmappedListExporter.HEADERS[
                UnmappedListExporter.HEADERS.length - 1]);
        assertTrue(csv.contains(String.join(",", UnmappedListExporter.HEADERS)));
        assertNotEquals(UnmappedListExporter.HEADERS.length, 0);

        // ② BOM 与换行：下载件带 UTF-8 BOM，正文不带，避免 Excel 中文乱码
        assertEquals("﻿", download.substring(0, 1));
        assertTrue(download.endsWith(csv));

        // ③ RFC4180 转义：含逗号与引号的列名整体加引号、内部引号成对
        assertTrue(csv.contains("\"退费,金额\"\"备注\"\"\""), csv);
        assertTrue(csv.contains("\"模式 0.42<0.55 命中但低于该路径置信度阈值\"")
                || csv.contains("命中但低于该路径置信度阈值"), csv);

        // ④ 行数与文件名：数据行数等于清单条目数，文件名自带清单口径
        assertEquals(list.size(), UnmappedListExporter.dataRowCount(list));
        assertEquals(1, UnmappedListExporter.dataRowCount(list));
        assertEquals(VIEW + "-unmapped-columns.csv", UnmappedListExporter.suggestFileName(list));
        assertEquals(0, UnmappedListExporter.dataRowCount(UnmappedList.empty(VIEW)));

        // ⑤ 末列 target_code 恒空：数据行以逗号结尾（无内容）
        String dataLine = csv.lines().filter(l -> l.startsWith(VIEW + ",")).findFirst().orElseThrow();
        assertTrue(dataLine.endsWith(","), dataLine);
        assertTrue(dataLine.startsWith(VIEW + ",5,"), dataLine);
    }

    @Test
    @DisplayName("界面区块：标题、阈值与逐行「仅供参考」措辞同源，target_code 一律呈现为空")
    void viewBlockKeepsNearestAsReferenceOnly() {
        ExportColumn col = column(6, "退费金额(元)");
        MatchCandidate weak = new MatchCandidate("CAL-FEE-0042", "退费金额", MatchPath.PATTERN,
                0.42, "形似");
        UnmappedList list = UnmappedListAggregator.aggregate(
                report(List.of(), List.of(UnmappedColumn.belowThreshold(col, weak, 0.55)), 6),
                Map.of(col.triple(), List.of(weak)), policy);

        UnmappedListViewBlock block = UnmappedListViewBlock.of(list);

        assertEquals(list.sectionTitle(), block.sectionTitle());
        assertEquals(VIEW, block.viewName());
        assertEquals(6, block.totalColumns());
        assertEquals(1, block.unmappedCount());
        assertEquals(0.55, block.threshold(), 1e-9);
        assertEquals("本视图共 6 列，其中 1 列挂不上", block.headline());
        assertFalse(block.undecided());
        assertEquals(1, block.reasonBreakdown().size());
        assertEquals(UnmappedReason.BELOW_THRESHOLD.name(), block.reasonBreakdown().get(0).reason());
        assertEquals(1, block.reasonBreakdown().get(0).count());

        UnmappedListViewBlock.UnmappedRowView row = block.rows().get(0);
        assertTrue(row.nearestText().contains("CAL-FEE-0042"));
        assertTrue(row.nearestText().contains("非挂载结果"), row.nearestText());
        assertTrue(row.targetCode().isEmpty());
    }

    // ---------- ④ 三种处置去向各留一行审计 ----------

    @Test
    @DisplayName("三种处置去向各写一行审计，回放按写入顺序；缺字段一律拒绝落库")
    void threeDispositionsEachWriteOneAuditRow() {
        JdbcDataSource ds = h2();
        UnmappedDispositionAuditRepository repo = new UnmappedDispositionAuditRepository(ds);
        repo.initSchema();

        ExportColumn col = column(7, "退费金额(元)");
        MatchCandidate weak = new MatchCandidate("CAL-FEE-0042", "退费金额", MatchPath.PATTERN,
                0.42, "形似");
        UnmappedList list = UnmappedListAggregator.aggregate(
                report(List.of(), List.of(UnmappedColumn.belowThreshold(col, weak, 0.55)), 6),
                Map.of(col.triple(), List.of(weak)), policy);
        UnmappedEntry entry = list.entries().get(0);
        String operator = "医保办经办人A";

        repo.append(UnmappedDisposition.of(entry, DispositionKind.ADD_ALIAS, "CAL-FEE-0042",
                operator, "别名表补一条「退费金额(元)」"));
        repo.append(UnmappedDisposition.of(entry, DispositionKind.CREATE_CALIBER, "CAL-NEW-0071",
                operator, "口径字典缺退费粒度，走正常口径确认流程"));
        repo.append(UnmappedDisposition.of(entry, DispositionKind.MARK_NOT_APPLICABLE, "",
                operator, "该列为本院报表自设，不进入区域对账"));

        assertEquals(3L, repo.countByColumn(col.triple()));
        List<UnmappedDisposition> replay = repo.replay(col.triple());
        assertEquals(3, replay.size());
        assertEquals(DispositionKind.ADD_ALIAS, replay.get(0).kind());
        assertEquals(DispositionKind.CREATE_CALIBER, replay.get(1).kind());
        assertEquals(DispositionKind.MARK_NOT_APPLICABLE, replay.get(2).kind());
        assertEquals("CAL-FEE-0042", replay.get(0).caliberCode());
        assertEquals("", replay.get(2).caliberCode(), "标记不适用的口径编码须留空");
        assertEquals(entry.triple(), replay.get(0).columnTriple());
        assertEquals(VIEW, replay.get(0).viewName());
        assertEquals(7, replay.get(0).colOrdinal());

        // 字段不合法：构造时就该被挡住，根本到不了落库那一步
        // 补别名/新建口径缺口径编码、标记不适用带编码、标记不适用缺理由、缺经办人、缺列三元组
        List<Runnable> invalids = List.of(
                () -> repo.append(new UnmappedDisposition(col.triple(), VIEW, col.colName(), 7,
                        DispositionKind.ADD_ALIAS, "  ", operator, "", Instant.now())),
                () -> repo.append(new UnmappedDisposition(col.triple(), VIEW, col.colName(), 7,
                        DispositionKind.CREATE_CALIBER, "", operator, "", Instant.now())),
                () -> repo.append(new UnmappedDisposition(col.triple(), VIEW, col.colName(), 7,
                        DispositionKind.MARK_NOT_APPLICABLE, "CAL-FEE-0042", operator, "理由", Instant.now())),
                () -> repo.append(new UnmappedDisposition(col.triple(), VIEW, col.colName(), 7,
                        DispositionKind.MARK_NOT_APPLICABLE, "", operator, "   ", Instant.now())),
                () -> repo.append(new UnmappedDisposition(col.triple(), VIEW, col.colName(), 7,
                        DispositionKind.ADD_ALIAS, "CAL-FEE-0042", "  ", "", Instant.now())),
                () -> repo.append(new UnmappedDisposition(" ", VIEW, col.colName(), 7,
                        DispositionKind.ADD_ALIAS, "CAL-FEE-0042", operator, "", Instant.now())));
        for (Runnable bad : invalids) {
            DictionaryException e = assertThrows(DictionaryException.class, bad::run);
            assertEquals(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID, e.errorCode());
        }
        assertEquals(3L, repo.countByColumn(col.triple()), "被拒的处置不得留下审计行");
    }

    @Test
    @DisplayName("未注入 DataSource 时拒绝构造：去向审计写不进去，处置不得生效")
    void auditRepoRequiresDataSource() {
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> new UnmappedDispositionAuditRepository(null));
        assertEquals(DictionaryErrorCode.DB_NOT_CONFIGURED, e.errorCode());
    }

    // ---------- 夹具 ----------

    private static ExportColumn column(int ordinal, String colName) {
        return new ExportColumn(VIEW, ordinal, colName,
                List.of("1,024.00", "980.50", ""), "fp-" + ordinal, null,
                Instant.parse("2026-03-02T01:00:00Z"));
    }

    private static MatchReport report(List<ColumnMatchResult> matched, List<UnmappedColumn> unmapped,
                                      int totalColumns) {
        return new MatchReport(VIEW, matched, unmapped, totalColumns, 0.55);
    }

    private static JdbcDataSource h2() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:unmapped_disp_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    /** 保持 Set 导入被真实使用：额外阻断码的顺序（环内否决优先于多口径冲突）。 */
    @Test
    @DisplayName("额外阻断码：环内否决优先于多口径冲突，且并入清单说明")
    void extraBlockingCodeIsMergedIntoDetail() {
        ExportColumn col = column(8, "派生口径列");
        Map<String, Set<MatchFailureCode>> extras = Map.of(col.triple(),
                Set.of(MatchFailureCode.MULTI_CALIBER_CONFLICT, MatchFailureCode.CYCLE_VETO));

        UnmappedList list = UnmappedListAggregator.aggregate(
                report(List.of(), List.of(UnmappedColumn.noHit(col)), 6), Map.of(), policy, extras);

        UnmappedEntry entry = list.entries().get(0);
        assertEquals(MatchFailureCode.CYCLE_VETO, entry.failureCode());
        assertTrue(entry.detail().contains(MatchFailureCode.CYCLE_VETO.zh()), entry.detail());
        assertTrue(entry.detail().contains(MatchFailureCode.MULTI_CALIBER_CONFLICT.zh()), entry.detail());
        assertTrue(entry.targetCode().isEmpty());
    }
}