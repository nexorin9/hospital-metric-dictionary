package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 导出列实体登记与字段映射挂载。
 *
 * <p>本仓储只认列实体绑定三元组 (view_name, col_ordinal, col_name) 与样例值指纹。
 * 两条硬规则：
 *
 * <ol>
 *   <li><b>同一 view_name 内 col_ordinal 不允许冲突</b>——一个列序号只能落到一个列名上。
 *       否则「第 7 列」在不同批次导出里指向不同字段，映射挂上去必然串位。</li>
 *   <li><b>指纹不一致时拒绝挂载</b>——同一列名在不同批次导出里样例形态已经变了
 *       （枚举改编码、数值带单位、日期格式变更），沿用旧映射等于把口径对照指向错误的列，
 *       所以这里报 {@code FINGERPRINT_MISMATCH} 并提示「样例形态已变，需重新确认」，
 *       而不是静默更新或自动放行。</li>
 * </ol>
 *
 * <p>去标识化守卫（{@link DeidentificationGuard}）在入库前跑，命中即拒；
 * 样例值每列不超过 {@link ExportColumn#MAX_SAMPLE_PER_COLUMN} 条。
 * 连接串由调用方注入，生产值从环境变量 {@code HOSP_DB_*} 读取，本类不内置任何默认库。
 */
public class ColumnBindingRepository {

    private final DataSource dataSource;

    public ColumnBindingRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：请配置环境变量 HOSP_DB_URL / HOSP_DB_USER / HOSP_DB_PASSWORD 后再登记导出列");
        }
        this.dataSource = dataSource;
    }

    // ---------------------------------------------------------------- 建表

    public void initSchema() {
        String ddlColumn = """
                CREATE TABLE IF NOT EXISTS export_column (
                  view_name          VARCHAR(128) NOT NULL,
                  col_ordinal        INT          NOT NULL,
                  col_name           VARCHAR(256) NOT NULL,
                  sample_values      CLOB,
                  sample_fingerprint VARCHAR(64)  NOT NULL,
                  batch_no           VARCHAR(64),
                  registered_at      TIMESTAMP    NOT NULL,
                  CONSTRAINT pk_export_column PRIMARY KEY (view_name, col_ordinal, col_name)
                )
                """;
        String ddlBinding = """
                CREATE TABLE IF NOT EXISTS export_column_binding (
                  view_name         VARCHAR(128) NOT NULL,
                  col_ordinal       INT          NOT NULL,
                  col_name          VARCHAR(256) NOT NULL,
                  caliber_code      VARCHAR(64)  NOT NULL,
                  bound_fingerprint VARCHAR(64)  NOT NULL,
                  bound_batch_no    VARCHAR(64),
                  bound_at          TIMESTAMP    NOT NULL,
                  CONSTRAINT pk_export_column_binding PRIMARY KEY (view_name, col_ordinal, col_name)
                )
                """;
        String idx1 = "CREATE INDEX IF NOT EXISTS idx_export_column_view ON export_column (view_name, col_ordinal)";
        String idx2 = "CREATE UNIQUE INDEX IF NOT EXISTS ux_export_column_ordinal ON export_column (view_name, col_ordinal)";
        String idx3 = "CREATE INDEX IF NOT EXISTS idx_binding_caliber ON export_column_binding (caliber_code)";
        try (Connection c = dataSource.getConnection();
             java.sql.Statement st = c.createStatement()) {
            st.execute(ddlColumn);
            st.execute(ddlBinding);
            st.execute(idx1);
            st.execute(idx2);
            st.execute(idx3);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "导出列登记表建表失败：%s", e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ 登记列实体

    /**
     * 登记一条导出列。顺序是固定的：先跑去标识化守卫，再算指纹，最后落库——
     * 指纹算在守卫之后，是为了不给未脱敏的样例留下可复算的落点。
     */
    public ExportColumn register(String viewName, int colOrdinal, String colName,
                                 List<String> sampleValues, String batchNo) {
        DeidentificationGuard.guardColumn(viewName, colName, sampleValues);
        String fingerprint = SampleNormalizer.fingerprint(sampleValues);
        ExportColumn col = new ExportColumn(viewName, colOrdinal, colName,
                sampleValues, fingerprint, batchNo, Instant.now());

        Optional<ExportColumn> sameOrdinal = findByViewAndOrdinal(viewName, colOrdinal);
        if (sameOrdinal.isPresent()) {
            ExportColumn existing = sameOrdinal.get();
            if (!existing.colName().equals(colName)) {
                throw new DictionaryException(DictionaryErrorCode.COLUMN_ORDINAL_CONFLICT,
                        "报表视图 '%s' 的第 %d 列已登记为 '%s'，不能再登记为 '%s'；"
                                + "同一视图内列序号不允许冲突，否则「第 %d 列」在不同批次导出里指向不同字段",
                        viewName, colOrdinal, existing.colName(), colName, colOrdinal);
            }
            return existing;
        }

        String sql = """
                INSERT INTO export_column (view_name, col_ordinal, col_name, sample_values,
                                           sample_fingerprint, batch_no, registered_at)
                VALUES (?,?,?,?,?,?,?)
                """;
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, col.viewName());
            ps.setInt(2, col.colOrdinal());
            ps.setString(3, col.colName());
            ps.setString(4, String.join("\n", col.sampleValues()));
            ps.setString(5, col.sampleFingerprint());
            ps.setString(6, col.batchNo());
            ps.setObject(7, col.registeredAt());
            ps.executeUpdate();
        } catch (SQLIntegrityConstraintViolationException dup) {
            // 并发两个批次同时登记同一列：唯一索引兜底，报的是同一类冲突而不是数据库异常
            throw new DictionaryException(DictionaryErrorCode.COLUMN_ORDINAL_CONFLICT,
                    "报表视图 '%s' 的第 %d 列（'%s'）已被另一批次登记，列实体绑定三元组冲突",
                    viewName, colOrdinal, colName, dup);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "登记导出列 '%s' 失败：%s", col.triple(), e.getMessage(), e);
        }
        return col;
    }

    // -------------------------------------------------------------- 挂载映射

    /**
     * 把列挂到口径上。挂载前必须通过样例值指纹一致性校验：
     * 已登记列的 {@code sample_fingerprint} 与本次传入的 {@code currentFingerprint}
     * 不一致 → 拒绝挂载，报 FINGERPRINT_MISMATCH，提示「样例形态已变，需重新确认」。
     *
     * @param currentFingerprint 本批次导出算出的该列样例值指纹
     * @return 挂载成功后的绑定记录
     */
    public ColumnBinding bind(String viewName, int colOrdinal, String colName,
                               String caliberCode, String currentFingerprint, String batchNo) {
        ExportColumn col = find(viewName, colOrdinal, colName)
                .orElseThrow(() -> new DictionaryException(DictionaryErrorCode.COLUMN_NOT_FOUND,
                        "报表列 '%s#%d#%s' 在导出列登记表中不存在，请先登记该列的样例值形态",
                        viewName, colOrdinal, colName));
        if (caliberCode == null || caliberCode.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "列 '%s' 挂载映射时缺少 caliber_code，拒绝挂载", col.triple());
        }
        if (!col.fingerprintMatches(currentFingerprint)) {
            throw new DictionaryException(DictionaryErrorCode.FINGERPRINT_MISMATCH,
                    "列 '%s' 的样例值指纹已由 %s 变为 %s（登记批次 %s，本次批次 %s）：样例形态已变，需重新确认；"
                            + "旧映射不自动沿用，请人工复核后重新挂载",
                    col.triple(), col.sampleFingerprint(), currentFingerprint,
                    col.batchNo(), batchNo);
        }
        ColumnBinding binding = new ColumnBinding(viewName, colOrdinal, colName, caliberCode,
                col.sampleFingerprint(), batchNo, Instant.now());
        upsert(binding);
        return binding;
    }

    private void upsert(ColumnBinding b) {
        String sql = """
                MERGE INTO export_column_binding (view_name, col_ordinal, col_name, caliber_code,
                                                  bound_fingerprint, bound_batch_no, bound_at)
                KEY (view_name, col_ordinal, col_name)
                VALUES (?,?,?,?,?,?,?)
                """;
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, b.viewName());
            ps.setInt(2, b.colOrdinal());
            ps.setString(3, b.colName());
            ps.setString(4, b.caliberCode());
            ps.setString(5, b.boundFingerprint());
            ps.setString(6, b.batchNo());
            ps.setObject(7, b.boundAt());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "挂载列 '%s' 到口径 '%s' 失败：%s", b.triple(), b.caliberCode(), e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ 读取

    public Optional<ExportColumn> find(String viewName, int colOrdinal, String colName) {
        String sql = "SELECT * FROM export_column WHERE view_name = ? AND col_ordinal = ? AND col_name = ?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, viewName);
            ps.setInt(2, colOrdinal);
            ps.setString(3, colName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapColumn(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取导出列 '%s#%d#%s' 失败：%s", viewName, colOrdinal, colName, e.getMessage(), e);
        }
    }

    /** 按 (view_name, col_ordinal) 取列；用于列序号冲突检测。 */
    public Optional<ExportColumn> findByViewAndOrdinal(String viewName, int colOrdinal) {
        String sql = "SELECT * FROM export_column WHERE view_name = ? AND col_ordinal = ?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, viewName);
            ps.setInt(2, colOrdinal);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapColumn(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取视图 '%s' 第 %d 列失败：%s", viewName, colOrdinal, e.getMessage(), e);
        }
    }

    /** 视图下全部列，列序号升序。 */
    public List<ExportColumn> listByView(String viewName) {
        String sql = "SELECT * FROM export_column WHERE view_name = ? ORDER BY col_ordinal ASC";
        List<ExportColumn> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, viewName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapColumn(rs));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取视图 '%s' 的列清单失败：%s", viewName, e.getMessage(), e);
        }
        return out;
    }

    /** 某口径当前挂载在哪些列上，供影响面分析与下游清单用。 */
    public List<ColumnBinding> listByCaliber(String caliberCode) {
        String sql = "SELECT * FROM export_column_binding WHERE caliber_code = ? ORDER BY view_name ASC, col_ordinal ASC";
        List<ColumnBinding> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapBinding(rs));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取口径 '%s' 的列挂载清单失败：%s", caliberCode, e.getMessage(), e);
        }
        return out;
    }

    public Optional<ColumnBinding> findBinding(String viewName, int colOrdinal, String colName) {
        String sql = "SELECT * FROM export_column_binding WHERE view_name = ? AND col_ordinal = ? AND col_name = ?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, viewName);
            ps.setInt(2, colOrdinal);
            ps.setString(3, colName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapBinding(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取列绑定 '%s#%d#%s' 失败：%s", viewName, colOrdinal, colName, e.getMessage(), e);
        }
    }

    public long countColumns() {
        try (Connection conn = dataSource.getConnection();
             java.sql.Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM export_column")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "统计导出列数失败：%s", e.getMessage(), e);
        }
    }

    private ExportColumn mapColumn(ResultSet rs) throws SQLException {
        String raw = rs.getString("sample_values");
        List<String> samples = raw == null || raw.isEmpty()
                ? List.of()
                : List.of(raw.split("\n", -1));
        return new ExportColumn(
                rs.getString("view_name"),
                rs.getInt("col_ordinal"),
                rs.getString("col_name"),
                samples,
                rs.getString("sample_fingerprint"),
                rs.getString("batch_no"),
                rs.getObject("registered_at", Instant.class));
    }

    private ColumnBinding mapBinding(ResultSet rs) throws SQLException {
        return new ColumnBinding(
                rs.getString("view_name"),
                rs.getInt("col_ordinal"),
                rs.getString("col_name"),
                rs.getString("caliber_code"),
                rs.getString("bound_fingerprint"),
                rs.getString("bound_batch_no"),
                rs.getObject("bound_at", Instant.class));
    }
}