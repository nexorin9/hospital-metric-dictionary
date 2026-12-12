package com.hospital.metricdict.ledger;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.mapping.ColumnMatchResult;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.IdempotencyKey;
import com.hospital.metricdict.mapping.MappingConfirmation;
import com.hospital.metricdict.mapping.MappingConfirmationRepository;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.mapping.UnmappedColumn;
import com.hospital.metricdict.mapping.UnmappedReason;
import com.hospital.metricdict.policy.PathThresholdPolicy;
import com.hospital.metricdict.unmapped.DispositionKind;
import com.hospital.metricdict.unmapped.MatchFailureCode;
import com.hospital.metricdict.unmapped.UnmappedDisposition;
import com.hospital.metricdict.unmapped.UnmappedDispositionAuditRepository;
import com.hospital.metricdict.unmapped.UnmappedList;
import com.hospital.metricdict.unmapped.UnmappedListAggregator;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 口径对照表导出件的集成用例。
 *
 * <p>覆盖科室真正会追问的三件事：
 * <ol>
 *   <li><b>没丢列</b>：导出的数据行数 = 已挂载条目 + 未挂载条目；</li>
 *   <li><b>不混淆</b>：挂不上的列在文件里单独成片，每行都带处置状态，末列恒空；</li>
 *   <li><b>可对账</b>：同一批次两次导出内容逐字节一致、文件名相同。</li>
 * </ol>
 */
class ExportLedgerIT {

    private static final String VIEW = "v_stat_outpatient";
    private static final String BATCH_NO = "BATCH-A1";
    private static final double THRESHOLD = 0.55;

    private CaliberRepository calibers;
    private MappingConfirmationRepository confirmations;
    private UnmappedDispositionAuditRepository dispositions;
    private LedgerAssembler assembler;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ledger_it_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        calibers = new CaliberRepository(ds);
        calibers.initSchema();
        confirmations = new MappingConfirmationRepository(ds);
        confirmations.initSchema();
        dispositions = new UnmappedDispositionAuditRepository(ds);
        dispositions.initSchema();
        assembler = new LedgerAssembler(calibers, confirmations, dispositions);
    }

    // ---------- ① 导出行数 = 已挂载 + 未挂载 ----------

    @Test
    @DisplayName("导出行数等于已挂载条目加未挂载条目，两片数据行在文件里数得出来")
    void dataRowsEqualMappedPlusUnmapped() {
        seedCalibers();
        MatchReport report = sampleReport();
        UnmappedList list = UnmappedListAggregator.aggregate(report, Map.of(), PathThresholdPolicy.defaults());
        LedgerBatch batch = assembler.assemble(VIEW, report, list);

        assertEquals(2, batch.mappedCount(), "已挂载片应有 2 行");
        assertEquals(2, batch.unmappedCount(), "附片应有 2 行");
        assertEquals(4, batch.totalColumns(), "本批一共登记了 4 列");
        assertEquals(batch.mappedCount() + batch.unmappedCount(), batch.dataRowCount());
        assertEquals(batch.dataRowCount(), LedgerExporter.dataRowCount(batch));

        List<String> lines = lines(LedgerExporter.export(batch));
        int mappedHeader = indexOfStartingWith(lines, String.join(",", LedgerColumnSpec.mappedHeaders()));
        int unmappedSection = indexOfStartingWith(lines, "# " + batch.unmappedSectionTitle());
        int unmappedHeader = indexOfStartingWith(lines, String.join(",", LedgerColumnSpec.unmappedHeaders()));

        assertTrue(mappedHeader >= 0, "导出件里找不到已挂载片表头");
        assertTrue(unmappedSection > mappedHeader, "挂不上的列必须排在已挂载片之后，另起一片");
        assertTrue(unmappedHeader > unmappedSection, "附片表头必须落在附片标题之后");

        // 版式：标题 / 元信息 / 空行 / 表头 / 数据行……；两片之间以空行断开。
        int mappedDataLines = unmappedSection - mappedHeader - 2;
        assertEquals(batch.mappedCount(), mappedDataLines, "已挂载片在文件里的数据行数对不上");

        List<String> unmappedDataLines = lines.subList(unmappedHeader + 1, lines.size());
        assertEquals(batch.unmappedCount(), unmappedDataLines.size(), "附片在文件里的数据行数对不上");
        assertEquals(batch.dataRowCount(), mappedDataLines + unmappedDataLines.size());
    }

    @Test
    @DisplayName("同一列不会在两片里各出现一次，一列口径编码也只写一遍")
    void noDuplicateRowsAcrossSheets() {
        seedCalibers();
        MatchReport report = sampleReport();
        LedgerBatch batch = assembler.assemble(VIEW, report,
                UnmappedListAggregator.aggregate(report, Map.of(), PathThresholdPolicy.defaults()));

        String csv = LedgerExporter.export(batch);
        assertEquals(1, countOccurrences(csv, "CAL-FEE-0042,"),
                "CAL-FEE-0042 只该作为已挂载行写一次");
        assertEquals(1, countOccurrences(csv, VIEW + ",9,科室临时备注"),
                "挂不上的列只该在附片出现一次");
        assertEquals(1, countOccurrences(csv, VIEW + ",11,设备编号"),
                "挂不上的列只该在附片出现一次");
    }

    // ---------- ② 挂不上的列单独成片并带处置状态 ----------

    @Test
    @DisplayName("挂不上的列单独成片，每行带处置状态，末列 target_code 恒为空")
    void unmappedSheetCarriesDispositionAndEmptyTarget() {
        seedCalibers();
        MatchReport report = sampleReport();
        UnmappedList list = UnmappedListAggregator.aggregate(report, Map.of(), PathThresholdPolicy.defaults());
        LedgerBatch batch = assembler.assemble(VIEW, report, list);

        assertTrue(batch.sectionTitle().contains("对照表"), "第一片标题须说明这是对照表本体");
        assertTrue(batch.unmappedSectionTitle().contains("挂不上"),
                "第二片标题须让人一眼看出这些行还没有口径：" + batch.unmappedSectionTitle());
        assertFalse(batch.sectionTitle().equals(batch.unmappedSectionTitle()), "两片标题不得相同");

        for (UnmappedLedgerRow row : batch.unmappedRows()) {
            assertFalse(row.dispositionStatus().isBlank(),
                    "挂不上的列必须带处置状态，不许留空也不许写「无问题」：" + row.triple());
            assertEquals(UnmappedLedgerRow.DISPOSITION_PENDING, row.dispositionStatus(),
                    "没人登记处置时只能写「尚未处置」：" + row.triple());
            assertEquals("", row.targetCode(), "附片行恒不带目标口径：" + row.triple());
        }

        String csv = LedgerExporter.export(batch);
        List<String> lines = lines(csv);
        int unmappedHeader = indexOfStartingWith(lines, String.join(",", LedgerColumnSpec.unmappedHeaders()));
        for (String line : lines.subList(unmappedHeader + 1, lines.size())) {
            assertTrue(line.endsWith(","), "附片每行最后一列 target_code 恒为空，行应以逗号收尾：" + line);
        }
        assertTrue(csv.contains(UnmappedLedgerRow.DISPOSITION_PENDING),
                "没登记处置的列须在文件里明写「尚未处置」");
        assertTrue(csv.contains("附片 2 行；其中尚未处置 2 行；本片不含任何口径判定结果"),
                "附片元信息须交代行数与未处置数，不能让人猜哪几行还没结论");
        assertTrue(batch.hasPendingDisposition(), "还有列没处置，本批不能算跑完");
    }

    @Test
    @DisplayName("处置台账按登记先后生效，末条才算数，不导出两份互相矛盾的结论")
    void latestDispositionWins() {
        seedCalibers();
        MatchReport report = sampleReport();
        UnmappedList list = UnmappedListAggregator.aggregate(report, Map.of(), PathThresholdPolicy.defaults());

        String triple = VIEW + "#9#科室临时备注";
        dispositions.append(new UnmappedDisposition(triple, VIEW, "科室临时备注", 9,
                DispositionKind.ADD_ALIAS, "CAL-ALIAS-0001", "统计科·李干事",
                "先按别名试一次", Instant.parse("2026-03-11T01:00:00Z")));
        dispositions.append(new UnmappedDisposition(triple, VIEW, "科室临时备注", 9,
                DispositionKind.MARK_NOT_APPLICABLE, "", "统计科·李干事",
                "复核后认定本视图内无口径意义", Instant.parse("2026-03-11T02:00:00Z")));

        LedgerBatch batch = assembler.assemble(VIEW, report, list);
        UnmappedLedgerRow row = batch.unmappedRows().stream()
                .filter(r -> r.triple().equals(triple))
                .findFirst().orElseThrow();

        assertTrue(row.disposed(), "已登记处置就不该再显示「尚未处置」");
        assertTrue(row.dispositionStatus().contains(UnmappedLedgerRow.DISPOSITION_NOT_APPLICABLE),
                "末条处置应生效：" + row.dispositionStatus());
        assertFalse(row.dispositionStatus().contains("已补别名"), "过期结论不该继续出现在文件里");
        assertEquals(Instant.parse("2026-03-11T02:00:00Z"), row.dispositionAt(), "处置时间取末条登记时间");

        String csv = LedgerExporter.export(batch);
        assertTrue(csv.contains(UnmappedLedgerRow.DISPOSITION_NOT_APPLICABLE), "导出件须体现最新处置");

        // 只数附片的数据行：附片元信息里本来就有一句「其中尚未处置 N 行」，
        // 把整份文件一起数会把那句说明也数进来。
        List<String> lines = lines(csv);
        int unmappedHeader = indexOfStartingWith(lines, String.join(",", LedgerColumnSpec.unmappedHeaders()));
        List<String> unmappedData = lines.subList(unmappedHeader + 1, lines.size());
        long pendingRows = unmappedData.stream()
                .filter(l -> l.contains(UnmappedLedgerRow.DISPOSITION_PENDING)).count();
        assertEquals(1, pendingRows,
                "只有另一条未处置的列才写「尚未处置」，不得两处打架：" + unmappedData);
        assertEquals(batch.unmappedCount(), unmappedData.size());
    }

    @Test
    @DisplayName("没人确认过的行，确认人保持空白——导出件不替人签字")
    void unconfirmedRowKeepsBlankConfirmColumns() {
        seedCalibers();
        MatchReport report = sampleReport();
        confirmations.insertIfAbsent(new MappingConfirmation(
                IdempotencyKey.of(VIEW, "退费金额", "fp-2", "CAL-FEE-0042", 1),
                VIEW, 2, "退费金额", "fp-2", "CAL-FEE-0042", 1,
                "统计科·张科长", Instant.parse("2026-03-11T03:00:00Z"),
                MappingConfirmation.INITIAL_ROW_VERSION));

        LedgerBatch batch = assembler.assemble(VIEW, report,
                UnmappedListAggregator.aggregate(report, Map.of(), PathThresholdPolicy.defaults()));
        String csv = LedgerExporter.export(batch);

        LedgerRow confirmed = batch.mappedRows().stream()
                .filter(r -> r.colOrdinal() == 2).findFirst().orElseThrow();
        assertTrue(confirmed.humanConfirmed());
        assertEquals("统计科·张科长", confirmed.confirmedBy());
        assertTrue(csv.contains("统计科·张科长"), "确认过的人要出现在导出件里");

        LedgerRow untouched = batch.mappedRows().stream()
                .filter(r -> r.colOrdinal() == 5).findFirst().orElseThrow();
        assertFalse(untouched.humanConfirmed());
        assertEquals("", untouched.confirmedBy(), "没人确认时确认人留空");
        assertEquals(0, countOccurrences(csv, ",系统,"), "确认人列不得被「系统」「自动」这类值填满");
        assertEquals(0, countOccurrences(csv, ",自动,"), "确认人列不得被「系统」「自动」这类值填满");
        assertEquals(1, countOccurrences(csv, "待确认"),
                "口径业务状态与人工确认是两回事：未发布口径仍可已被确认，导出件须分两列写清");
    }

    // ---------- ③ 同批次两次导出内容一致 ----------

    @Test
    @DisplayName("同一批次两次导出内容逐字节一致，文件名也相同（文件名不带导出时刻）")
    void repeatedExportIsByteIdentical() {
        seedCalibers();
        MatchReport report = sampleReport();
        UnmappedList list = UnmappedListAggregator.aggregate(report, Map.of(), PathThresholdPolicy.defaults());
        LedgerBatch batch = assembler.assemble(VIEW, report, list);

        byte[] first = LedgerExporter.exportForDownload(batch);
        byte[] second = LedgerExporter.exportForDownload(batch);
        assertArrayEquals(first, second, "同一批次两次导出必须逐字节一致");
        assertEquals(first.length, second.length);

        // 从头再缝一遍批次（重新组装），结果仍须一致——
        // 这才说明「一致」不是同一个内存对象自我复制出来的假象。
        LedgerBatch rebuilt = assembler.assemble(VIEW, sampleReport(),
                UnmappedListAggregator.aggregate(sampleReport(), Map.of(), PathThresholdPolicy.defaults()));
        assertArrayEquals(first, LedgerExporter.exportForDownload(rebuilt),
                "重新组装后的批次导出内容仍须与首次一致");
        assertEquals(LedgerExporter.suggestFileName(batch), LedgerExporter.suggestFileName(rebuilt));

        String fileName = LedgerExporter.suggestFileName(batch);
        assertEquals(VIEW + "-" + BATCH_NO + "-caliber-ledger.csv", fileName);
        assertFalse(fileName.contains(":"), "文件名不得带导出时刻，否则磁盘上会堆出内容相同的副本：" + fileName);

        assertArrayEquals(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                Arrays.copyOf(first, 3), "导出件须带 UTF-8 BOM，Excel 双击才不乱码");
        assertTrue(new String(first, 3, first.length - 3, StandardCharsets.UTF_8).endsWith("\n"),
                "导出件以换行收尾");
    }

    @Test
    @DisplayName("口径原文只取开头，导出件不会被一整段定义铺开")
    void caliberTextIsSummarized() {
        seedCalibers();
        String longText = "口径原文：按门诊挂号人次归集，".repeat(8);
        calibers.save(Caliber.builder()
                .caliberCode("CAL-LONG-0001")
                .version(1)
                .caliberName("门诊挂号人次")
                .caliberText(longText)
                .effectiveFrom(LocalDate.of(2024, 1, 1))
                .status(CaliberStatus.PUBLISHED)
                .build());

        MatchCandidate only = new MatchCandidate("CAL-LONG-0001", "门诊挂号人次",
                MatchPath.EXACT, 0.96, "列名精确命中");
        MatchReport report = new MatchReport(VIEW,
                List.of(new ColumnMatchResult(column(3, "挂号人次"), List.of(only), only)),
                List.of(), 1, THRESHOLD);

        LedgerBatch batch = assembler.assemble(VIEW, report, null);
        String csv = LedgerExporter.export(batch);
        assertTrue(csv.contains("…"), "超长口径原文应被截断并加省略号");
        assertFalse(csv.contains(longText), "不应把整段口径原文铺进导出件");
    }

    // ---------- ④ 行数守恒 ----------

    @Test
    @DisplayName("两片行数之和超过本批总列数时直接拒绝构造，不做一张对不上账的表")
    void rowCountConservationIsEnforced() {
        LedgerRow mapped = new LedgerRow("CAL-FEE-0042", "退费金额", "口径原文",
                LocalDate.of(2024, 1, 1), null, VIEW, 2, "退费金额", "fp-2",
                0.96, "", null, "已发布");
        UnmappedLedgerRow pending9 = UnmappedLedgerRow.pendingDisposition(
                VIEW, 9, "科室临时备注", MatchFailureCode.NO_CANDIDATE, UnmappedReason.NO_HIT, "", 0.0);
        UnmappedLedgerRow pending11 = UnmappedLedgerRow.pendingDisposition(
                VIEW, 11, "设备编号", MatchFailureCode.BELOW_PATH_THRESHOLD, UnmappedReason.BELOW_THRESHOLD,
                "CAL-FEE-0042", 0.31);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new LedgerBatch(
                VIEW + "@" + BATCH_NO, VIEW, BATCH_NO,
                List.of(mapped), List.of(pending9, pending11), 2, THRESHOLD));
        assertTrue(ex.getMessage().contains("总列数"), "行数对不上账时要说明原因：" + ex.getMessage());
    }

    // ---------- 夹具 ----------

    private void seedCalibers() {
        calibers.save(Caliber.builder()
                .caliberCode("CAL-FEE-0042")
                .version(1)
                .caliberName("退费金额")
                .caliberText("口径原文：按挂号流水冲正登记的退费金额合计，不含药品退库。")
                .effectiveFrom(LocalDate.of(2024, 1, 1))
                .status(CaliberStatus.PUBLISHED)
                .build());
        calibers.save(Caliber.builder()
                .caliberCode("CAL-INC-0007")
                .version(1)
                .caliberName("门诊收入合计")
                .caliberText("口径原文：门诊记账收入合计，含医保与自费。")
                .effectiveFrom(LocalDate.of(2023, 7, 1))
                .status(CaliberStatus.PENDING_CONFIRM)
                .build());
    }

    private MatchReport sampleReport() {
        MatchCandidate feeHit = new MatchCandidate("CAL-FEE-0042", "退费金额",
                MatchPath.ALIAS, 0.96, "别名命中");
        MatchCandidate incomeHit = new MatchCandidate("CAL-INC-0007", "门诊收入合计",
                MatchPath.PATTERN, 0.71, "模式命中");
        MatchCandidate weak = new MatchCandidate("CAL-FEE-0042", "退费金额",
                MatchPath.PATTERN, 0.31, "仅字面相近");

        List<ColumnMatchResult> matched = List.of(
                new ColumnMatchResult(column(2, "退费金额"), List.of(feeHit), feeHit),
                new ColumnMatchResult(column(5, "门诊收入合计"), List.of(incomeHit), incomeHit));

        List<UnmappedColumn> unmapped = List.of(
                UnmappedColumn.noHit(column(9, "科室临时备注")),
                UnmappedColumn.belowThreshold(column(11, "设备编号"), weak, THRESHOLD));

        return new MatchReport(VIEW, matched, unmapped, 4, THRESHOLD);
    }

    private ExportColumn column(int ordinal, String colName) {
        return new ExportColumn(VIEW, ordinal, colName, List.of("1,024.00", "980.50", ""),
                "fp-" + ordinal, BATCH_NO, Instant.parse("2026-03-10T01:00:00Z"));
    }

    private static List<String> lines(String csv) {
        List<String> raw = new ArrayList<>(Arrays.asList(csv.split("\n", -1)));
        while (!raw.isEmpty() && raw.get(raw.size() - 1).isEmpty()) {
            raw.remove(raw.size() - 1);
        }
        return raw;
    }

    private static int indexOfStartingWith(List<String> lines, String prefix) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private static int countOccurrences(String haystack, String needle) {
        int n = 0;
        int at = haystack.indexOf(needle);
        while (at >= 0) {
            n++;
            at = haystack.indexOf(needle, at + needle.length());
        }
        return n;
    }
}