package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 导出列实体绑定三元组与样例值指纹一致性校验验收。
 *
 * <p>覆盖三条硬规则：列序号不得冲突、样例形态变了不得自动沿用旧映射、
 * 样例值疑似患者可识别明细即拒绝入库。测试走内存库（jdbc:h2:mem:），
 * 只存在于测试数据层，不写任何真实院内库。
 */
class ColumnBindingTest {

    private static final String VIEW = "v_fee_detail_2024";
    private static final String BATCH_A = "<示例批次A>";
    private static final String BATCH_B = "<示例批次B>";

    private ColumnBindingRepository repo;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:colbind-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        repo = new ColumnBindingRepository(ds);
        repo.initSchema();
    }

    @Test
    @DisplayName("三元组主键：同一 view_name 内 col_ordinal 不允许冲突到另一个列名")
    void colOrdinalConflictRejected() {
        repo.register(VIEW, 1, "费用类别", List.of("西药费", "中成药费"), BATCH_A);

        DictionaryException ex = assertThrows(DictionaryException.class, () ->
                repo.register(VIEW, 1, "自费金额", List.of("12.30"), BATCH_A));
        assertEquals(DictionaryErrorCode.COLUMN_ORDINAL_CONFLICT, ex.errorCode());
        assertTrue(ex.getMessage().contains("费用类别"));
        assertTrue(ex.getMessage().contains("自费金额"));
        assertTrue(ex.getMessage().contains("列序号不允许冲突"));

        // 冲突未落库：视图下仍只有第 1 列，且列名没有被顶掉
        List<ExportColumn> cols = repo.listByView(VIEW);
        assertEquals(1, cols.size());
        assertEquals("费用类别", cols.get(0).colName());
        assertEquals(1L, repo.countColumns());
    }

    @Test
    @DisplayName("同一 view_name 的相同 col_ordinal 重复登记同一列名按幂等处理，不覆盖已登记指纹")
    void reRegisterSameTripleIsIdempotent() {
        ExportColumn first = repo.register(VIEW, 3, "科室名称", List.of("心内科", "骨科"), BATCH_A);
        ExportColumn again = repo.register(VIEW, 3, "科室名称", List.of("心内科", "骨科"), BATCH_B);

        assertEquals(first.sampleFingerprint(), again.sampleFingerprint());
        assertEquals(BATCH_A, again.batchNo(), "重复登记不应改写已登记的批次与指纹");
        assertEquals(1L, repo.countColumns());
    }

    @Test
    @DisplayName("指纹一致时挂载成功，并记录挂载时刻的指纹快照")
    void bindSucceedsWhenFingerprintMatches() {
        ExportColumn col = repo.register(VIEW, 2, "费用类别", List.of("西药费", "中成药费"), BATCH_A);

        ColumnBinding binding = repo.bind(VIEW, 2, "费用类别", "FEE.CATEGORY", col.sampleFingerprint(), BATCH_A);

        assertEquals("FEE.CATEGORY", binding.caliberCode());
        assertEquals(col.sampleFingerprint(), binding.boundFingerprint());
        assertTrue(repo.findBinding(VIEW, 2, "费用类别").isPresent());
        assertEquals(1, repo.listByCaliber("FEE.CATEGORY").size());
    }

    @Test
    @DisplayName("样例值指纹一致性校验：形态变更后旧映射不再自动沿用，挂载被拒并提示需重新确认")
    void fingerprintMismatchBlocksAutoReuse() {
        ExportColumn col = repo.register(VIEW, 4, "费用类别", List.of("西药费", "中成药费"), BATCH_A);
        repo.bind(VIEW, 4, "费用类别", "FEE.CATEGORY", col.sampleFingerprint(), BATCH_A);

        // 新批次导出：同一列名，样例形态从中文枚举变成编码
        List<String> nextBatchSamples = List.of("01", "02");
        String nextFingerprint = SampleNormalizer.fingerprint(nextBatchSamples);
        assertNotEquals(col.sampleFingerprint(), nextFingerprint, "形态变更必须算出不同的指纹");

        DictionaryException ex = assertThrows(DictionaryException.class, () ->
                repo.bind(VIEW, 4, "费用类别", "FEE.CATEGORY", nextFingerprint, BATCH_B));
        assertEquals(DictionaryErrorCode.FINGERPRINT_MISMATCH, ex.errorCode());
        assertTrue(ex.getMessage().contains("样例形态已变，需重新确认"),
                "拒绝提示必须包含「样例形态已变，需重新确认」，实际：" + ex.getMessage());

        // 旧映射未被静默改写：仍绑在原指纹上，没有被新批次的指纹顶掉
        ColumnBinding still = repo.findBinding(VIEW, 4, "费用类别").orElseThrow();
        assertEquals(col.sampleFingerprint(), still.boundFingerprint());
        assertEquals(BATCH_A, still.batchNo());
    }

    @Test
    @DisplayName("去标识化守卫：含疑似 11 位手机号形态样例的列被拒，报 SAMPLE_NOT_DEIDENTIFIED")
    void mobileShapedSampleRejected() {
        DictionaryException ex = assertThrows(DictionaryException.class, () ->
                repo.register(VIEW, 5, "联系手机", List.of("13800138000", "13912345678"), BATCH_A));
        assertEquals(DictionaryErrorCode.SAMPLE_NOT_DEIDENTIFIED, ex.errorCode());
        assertTrue(ex.getMessage().contains("疑似患者可识别明细"));
        assertTrue(ex.getMessage().contains("2/2"), "命中条数应写入提示：" + ex.getMessage());
        assertFalse(ex.getMessage().contains("13800138000"), "拒绝提示不得回显样例明文");
        assertEquals(0L, repo.countColumns(), "被拒列不得落库");
    }

    @Test
    @DisplayName("去标识化守卫：18 位身份证形态与带分隔符形态同样被拒")
    void idCardShapedSamplesRejected() {
        DictionaryException id18 = assertThrows(DictionaryException.class, () ->
                repo.register(VIEW, 6, "证件号", List.of("330106198506121234"), BATCH_A));
        assertEquals(DictionaryErrorCode.SAMPLE_NOT_DEIDENTIFIED, id18.errorCode());

        DictionaryException spaced = assertThrows(DictionaryException.class, () ->
                repo.register(VIEW, 7, "联系方式", List.of("138-0013-8000"), BATCH_A));
        assertEquals(DictionaryErrorCode.SAMPLE_NOT_DEIDENTIFIED, spaced.errorCode());
        assertEquals(0L, repo.countColumns());
    }

    @Test
    @DisplayName("去标识化守卫不误伤正常样例：金额、日期、科室名可以登记")
    void normalSamplesPassGuard() {
        ExportColumn col = repo.register(VIEW, 8, "金额",
                List.of("12.30", "￥88.00", " 1,234.56 "), BATCH_A);
        assertEquals(3, col.sampleValues().size());
        assertFalse(DeidentificationGuard.looksIdentifiable("2024-01-31"));
        assertFalse(DeidentificationGuard.looksIdentifiable("20240131"));
        assertFalse(DeidentificationGuard.looksIdentifiable("心内科"));
        assertEquals(1L, repo.countColumns());
    }

    @Test
    @DisplayName("归一化规则固定：去空白 / 折叠内空白 / 全角转半角 / 小写")
    void normalizationIsFixed() {
        assertEquals("a b", SampleNormalizer.normalizeOne("  A   B  "));
        assertEquals("abc", SampleNormalizer.normalizeOne("ＡＢＣ"));
        assertEquals("12.30", SampleNormalizer.normalizeOne("１２．３０"));
        assertEquals("2024-01-31", SampleNormalizer.normalizeOne("2024-01-31"));

        // 分隔符保证 "a b" + "c" 与 "a" + "b c" 不撞指纹
        assertNotEquals(SampleNormalizer.fingerprint(List.of("a b", "c")),
                SampleNormalizer.fingerprint(List.of("a", "b c")));
        // 归一化后再算：形态相同的不同写法指纹一致
        assertEquals(SampleNormalizer.fingerprint(List.of("西药费", "中成药费")),
                SampleNormalizer.fingerprint(List.of(" 西药费 ", "中成药费")));
    }

    @Test
    @DisplayName("样例条数上限：单列超过 20 条即拒绝入库")
    void sampleLimitEnforced() {
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < ExportColumn.MAX_SAMPLE_PER_COLUMN + 1; i++) {
            tooMany.add("样例" + i);
        }
        DictionaryException ex = assertThrows(DictionaryException.class, () ->
                repo.register(VIEW, 9, "备注", tooMany, BATCH_A));
        assertEquals(DictionaryErrorCode.SAMPLE_LIMIT_EXCEEDED, ex.errorCode());
        assertEquals(0L, repo.countColumns());
    }

    @Test
    @DisplayName("挂载未登记的列被拒，报 COLUMN_NOT_FOUND，不静默建档")
    void bindUnknownColumnRejected() {
        DictionaryException ex = assertThrows(DictionaryException.class, () ->
                repo.bind(VIEW, 42, "从未登记的列", "FEE.CATEGORY",
                        SampleNormalizer.fingerprint(List.of("x")), BATCH_A));
        assertEquals(DictionaryErrorCode.COLUMN_NOT_FOUND, ex.errorCode());
        assertTrue(repo.findBinding(VIEW, 42, "从未登记的列").isEmpty());
    }
}