package com.hospital.metricdict.caliber;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 口径字典仓储验收：字段拒收、父链回环、版本链回溯与断链、索引查询、归档版本可见性。
 *
 * <p>测试走内存库（jdbc:h2:mem:），只存在于测试数据层，不写任何真实院内库。
 */
class CaliberRepositoryTest {

    private CaliberRepository repo;
    private JdbcDataSource ds;

    @BeforeEach
    void setUp() {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:caliber-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        repo = new CaliberRepository(ds);
        repo.initSchema();
    }

    /**
     * 绕过仓储校验直写一行：模拟历史导入 / 存量迁移带进来的字典行——
     * 这类行不保证 parent_code 合法，正因如此读取侧必须有回环检测。
     */
    private void rawInsert(String code, String parent) throws Exception {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO caliber (caliber_code, version, caliber_name, parent_code, caliber_text,"
                             + " effective_from, status, updated_at) VALUES (?,1,?,?,?,?,?,?)")) {
            ps.setString(1, code);
            ps.setString(2, code + " 名称");
            ps.setString(3, parent);
            ps.setString(4, "存量导入的口径原文");
            ps.setObject(5, LocalDate.of(2023, 1, 1));
            ps.setString(6, CaliberStatus.PUBLISHED.name());
            ps.setObject(7, Instant.parse("2023-01-01T00:00:00Z"));
            ps.executeUpdate();
        }
    }

    private static Caliber.Builder base(String code) {
        return Caliber.builder()
                .caliberCode(code)
                .caliberName(code + " 口径名称")
                .caliberText("口径原文：按就诊人次归集，不含退号记录。")
                .effectiveFrom(LocalDate.of(2024, 1, 1))
                .status(CaliberStatus.PUBLISHED);
    }

    @Test
    @DisplayName("缺 caliber_text 的口径制品拒绝入库，并给出 MISSING_FIELD 可读错误码")
    void missingFieldRejected() {
        Caliber bad = Caliber.builder()
                .caliberCode("OUT-001")
                .caliberName("出院者人数")
                .version(1)
                .effectiveFrom(LocalDate.of(2024, 1, 1))
                .status(CaliberStatus.PUBLISHED)
                .build();
        DictionaryException ex = assertThrows(DictionaryException.class, () -> repo.save(bad));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, ex.errorCode());
        assertEquals("MISSING_FIELD", ex.code());
        assertTrue(ex.getMessage().contains("caliber_text"), ex.getMessage());
        assertEquals(0L, repo.countAll());
    }

    @Test
    @DisplayName("同一 caliber_code + version 重复入库被拒，不覆盖既有版本")
    void duplicateVersionRejected() {
        repo.save(base("OUT-002").version(1).build());
        DictionaryException ex = assertThrows(DictionaryException.class,
                () -> repo.save(base("OUT-002").version(1).caliberName("重复提交").build()));
        assertEquals(DictionaryErrorCode.DUPLICATE_CALIBER_VERSION, ex.errorCode());
        assertEquals(1L, repo.countAll());
    }

    @Test
    @DisplayName("parent_code 指向不存在的口径时拒绝入库")
    void parentNotFoundRejected() {
        DictionaryException ex = assertThrows(DictionaryException.class,
                () -> repo.save(base("OUT-003").version(1).parentCode("NOPE-999").build()));
        assertEquals(DictionaryErrorCode.PARENT_NOT_FOUND, ex.errorCode());
    }

    @Test
    @DisplayName("父链回环显式报错 PARENT_CYCLE，不静默截断层级")
    void parentCycleReported() throws Exception {
        // 存量行绕过入库校验形成互指：读取侧必须自己发现回环
        rawInsert("OUT-A", "OUT-B");
        rawInsert("OUT-B", "OUT-A");

        DictionaryException ex = assertThrows(DictionaryException.class, () -> repo.ancestors("OUT-A"));
        assertEquals(DictionaryErrorCode.PARENT_CYCLE, ex.errorCode());
        assertTrue(ex.getMessage().contains("回环"), ex.getMessage());
    }

    @Test
    @DisplayName("正常父链可逐级上溯到根口径")
    void ancestorsWalkToRoot() {
        repo.save(base("OUT-R").version(1).build());
        repo.save(base("OUT-M").version(1).parentCode("OUT-R").build());
        repo.save(base("OUT-L").version(1).parentCode("OUT-M").build());

        List<Caliber> chain = repo.ancestors("OUT-L");
        assertEquals(List.of("OUT-M", "OUT-R"), chain.stream().map(Caliber::caliberCode).toList());
    }

    @Test
    @DisplayName("从任一版本可回溯到首版：第 3 版回溯出 3 版升序版本链")
    void versionChainBacktracksToFirst() {
        repo.save(base("IN-010").version(1).caliberName("在院人数 v1").build());
        repo.save(base("IN-010").version(2).caliberName("在院人数 v2").prevVersion(1).build());
        repo.save(base("IN-010").version(3).caliberName("在院人数 v3").prevVersion(2).build());

        List<Caliber> chain = repo.versionChain("IN-010", 3);
        assertEquals(3, chain.size());
        assertEquals(List.of(1, 2, 3), chain.stream().map(Caliber::version).toList());
        assertEquals("在院人数 v1", chain.get(0).caliberName());
    }

    @Test
    @DisplayName("prev_version 指向不存在的版本时检出断链，不静默截断")
    void brokenVersionChainDetected() {
        repo.save(base("IN-020").version(2).caliberName("床日均 v2").prevVersion(1).build());

        DictionaryException ex = assertThrows(DictionaryException.class, () -> repo.versionChain("IN-020", 2));
        assertEquals(DictionaryErrorCode.VERSION_CHAIN_BROKEN, ex.errorCode());
        assertTrue(ex.getMessage().contains("第 1 版"), ex.getMessage());
    }

    @Test
    @DisplayName("写入 1000 条样例口径后，(caliber_code, version) 与 (status, updated_at) 索引查询均命中")
    void thousandSamplesIndexed() {
        int written = repo.saveAll(CaliberSampleGenerator.generate(1000));
        assertEquals(1000, written);
        assertEquals(1000L, repo.countAll());

        // 主键 (caliber_code, version)：单编码 4 个版本一次取全
        List<Caliber> one = repo.findByCode("OUTPATIENT-00");
        assertEquals(4, one.size());
        assertEquals(List.of(1, 2, 3, 4), one.stream().map(Caliber::version).toList());

        // idx_caliber_status_updated：按状态取集合
        assertFalse(repo.findByStatus(CaliberStatus.PUBLISHED).isEmpty());

        // 父链沿主键 (caliber_code, version) 上溯到域内根口径
        List<Caliber> ancestors = repo.ancestors("OUTPATIENT-24");
        assertEquals(24, ancestors.size());
        assertEquals("OUTPATIENT-00", ancestors.get(23).caliberCode());

        // 版本链沿 prev_version 回溯到首版
        List<Caliber> chain = repo.versionChain("OUTPATIENT-00", 4);
        assertEquals(List.of(1, 2, 3, 4), chain.stream().map(Caliber::version).toList());
    }

    @Test
    @DisplayName("已废止版本不进入展开候选集，但可单独读出")
    void archivedVersionsHiddenFromExpansion() {
        repo.save(base("SUR-100").version(1).status(CaliberStatus.PUBLISHED).build());
        repo.save(base("SUR-100").version(2).status(CaliberStatus.RETIRED).prevVersion(1).build());
        repo.save(base("SUR-101").version(1).status(CaliberStatus.PENDING_CONFIRM).build());

        List<Caliber> candidates = repo.expansionCandidates();
        assertTrue(candidates.stream().noneMatch(c -> c.status().isArchived()), "展开候选集不得含已废止版本");
        assertTrue(candidates.stream().anyMatch(c -> c.caliberCode().equals("SUR-100") && c.version() == 1));

        // 归档版本仍可单独读出：归档不可见 ≠ 归档不可查
        List<Caliber> archived = repo.archivedVersions("SUR-100");
        assertEquals(1, archived.size());
        assertEquals(2, archived.get(0).version());
        assertTrue(archived.get(0).isArchived());
        assertEquals(CaliberStatus.RETIRED, repo.findVersion("SUR-100", 2).orElseThrow().status());
    }

    @Test
    @DisplayName("未注入 DataSource 时显式报 DB_NOT_CONFIGURED，不静默回落本地假存储")
    void dataSourceRequired() {
        DictionaryException ex = assertThrows(DictionaryException.class, () -> new CaliberRepository(null));
        assertEquals(DictionaryErrorCode.DB_NOT_CONFIGURED, ex.errorCode());
    }
}