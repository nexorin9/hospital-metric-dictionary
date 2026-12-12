package com.hospital.metricdict.unmapped;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 挂不上列的处置去向审计仓储：只追加，不修改，不删除。
 *
 * <p>为什么必须落审计：三种去向都改变了「这一列接下来怎么办」——
 * 补别名让别名表多一条、新建口径让字典多一个版本、标记不适用让这一列从此不再进对账。
 * 少了这行记录，过三个月没人说得清某一列当时为什么被放过。
 *
 * <p>与 {@link com.hospital.metricdict.caliber.CaliberAuditRepository} 同一条纪律：
 * 审计写不进去，去向就**不算生效**（{@link DictionaryErrorCode#UNMAPPED_DISPOSITION_NOT_AUDITED}），
 * 不允许「先处置、审计回头补」。本仓储只记去向，不推进任何口径业务状态。
 */
public class UnmappedDispositionAuditRepository {

    private final DataSource dataSource;

    public UnmappedDispositionAuditRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：挂不上列的处置去向必须留得住");
        }
        this.dataSource = dataSource;
    }

    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS unmapped_disposition_audit (
                  audit_id       BIGINT       NOT NULL AUTO_INCREMENT,
                  column_triple  VARCHAR(256) NOT NULL,
                  view_name      VARCHAR(128) NOT NULL,
                  col_name       VARCHAR(128) NOT NULL,
                  col_ordinal    INT          NOT NULL,
                  disposition    VARCHAR(32)  NOT NULL,
                  caliber_code   VARCHAR(64),
                  operator       VARCHAR(128) NOT NULL,
                  reason         VARCHAR(512),
                  decided_at     TIMESTAMP    NOT NULL,
                  CONSTRAINT pk_unmapped_disposition PRIMARY KEY (audit_id)
                )
                """;
        String idx = "CREATE INDEX IF NOT EXISTS idx_unmapped_disp_col "
                + "ON unmapped_disposition_audit (column_triple, audit_id)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute(idx);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "挂不上列处置审计表建表失败：%s", e.getMessage(), e);
        }
    }

    /**
     * 追加一条处置去向审计。三种去向走同一条写入路径，不给任何一种开口子。
     *
     * @return 带自增号的已落库记录
     * @throws DictionaryException UNMAPPED_DISPOSITION_NOT_AUDITED 写入失败时本次处置不予生效
     */
    public UnmappedDisposition append(UnmappedDisposition disposition) {
        if (disposition == null) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID,
                    "处置去向不得为空，拒绝落库");
        }
        String sql = """
                INSERT INTO unmapped_disposition_audit
                  (column_triple, view_name, col_name, col_ordinal, disposition, caliber_code,
                   operator, reason, decided_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, disposition.columnTriple());
            ps.setString(2, disposition.viewName());
            ps.setString(3, disposition.colName());
            ps.setInt(4, disposition.colOrdinal());
            ps.setString(5, disposition.kind().name());
            if (disposition.caliberCode().isEmpty()) {
                ps.setNull(6, java.sql.Types.VARCHAR);
            } else {
                ps.setString(6, disposition.caliberCode());
            }
            ps.setString(7, disposition.operator());
            ps.setString(8, disposition.reason());
            ps.setObject(9, disposition.decidedAt());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0L;
                return new UnmappedDisposition(disposition.columnTriple(), disposition.viewName(),
                        disposition.colName(), disposition.colOrdinal(), disposition.kind(),
                        disposition.caliberCode(), disposition.operator(), disposition.reason(),
                        disposition.decidedAt());
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_NOT_AUDITED,
                    "列 '%s' 的处置去向写入审计失败，本次处置不予生效：%s",
                    disposition.columnTriple(), e.getMessage(), e);
        }
    }

    /** 按列三元组回放该列的全部处置去向，按写入顺序升序。 */
    public List<UnmappedDisposition> replay(String columnTriple) {
        String sql = "SELECT * FROM unmapped_disposition_audit WHERE column_triple = ? ORDER BY audit_id ASC";
        List<UnmappedDisposition> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, columnTriple);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String caliberCode = rs.getString("caliber_code");
                    out.add(new UnmappedDisposition(
                            rs.getString("column_triple"),
                            rs.getString("view_name"),
                            rs.getString("col_name"),
                            rs.getInt("col_ordinal"),
                            DispositionKind.valueOf(rs.getString("disposition")),
                            caliberCode == null ? "" : caliberCode,
                            rs.getString("operator"),
                            rs.getString("reason"),
                            rs.getObject("decided_at", Instant.class)));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "回放列 '%s' 的处置去向失败：%s", columnTriple, e.getMessage(), e);
        }
        return out;
    }

    /** 该列已登记的处置条数，供界面与测试核对「每种去向各自入审计」。 */
    public long countByColumn(String columnTriple) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM unmapped_disposition_audit WHERE column_triple = ?")) {
            ps.setString(1, columnTriple);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "统计列 '%s' 的处置去向条数失败：%s", columnTriple, e.getMessage(), e);
        }
    }
}