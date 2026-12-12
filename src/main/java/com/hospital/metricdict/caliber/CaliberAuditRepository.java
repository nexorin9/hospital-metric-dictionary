package com.hospital.metricdict.caliber;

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
 * 口径变更审计仓储。与 {@link CaliberRepository} 共用注入的 DataSource，
 * 审计表只追加不修改：一旦状态被推进而没有对应审计行，写入本身即失败
 * （{@link DictionaryErrorCode#AUDIT_NOT_PERSISTED}），不允许「先改状态、审计回头补」。
 */
public class CaliberAuditRepository {

    private final DataSource dataSource;

    public CaliberAuditRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：审计表与口径表共用院内字典存储");
        }
        this.dataSource = dataSource;
    }

    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS caliber_audit (
                  audit_id      BIGINT       NOT NULL AUTO_INCREMENT,
                  caliber_code  VARCHAR(64)  NOT NULL,
                  version       INT          NOT NULL,
                  action        VARCHAR(32)  NOT NULL,
                  from_status   VARCHAR(16),
                  to_status     VARCHAR(16)  NOT NULL,
                  operator      VARCHAR(128) NOT NULL,
                  operated_at   TIMESTAMP    NOT NULL,
                  basis_kind    VARCHAR(32)  NOT NULL,
                  basis_digest  VARCHAR(64)  NOT NULL,
                  CONSTRAINT pk_caliber_audit PRIMARY KEY (audit_id)
                )
                """;
        String idx = "CREATE INDEX IF NOT EXISTS idx_audit_code ON caliber_audit (caliber_code, audit_id)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute(idx);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "变更审计表建表失败：%s", e.getMessage(), e);
        }
    }

    /** 追加一条审计，返回带自增号与实际落库时间的完整记录。 */
    public CaliberAuditEntry append(String caliberCode,
                                     int version,
                                     String action,
                                     CaliberStatus fromStatus,
                                     CaliberStatus toStatus,
                                     String operator,
                                     Instant operatedAt,
                                     String basisKind,
                                     String basisDigest) {
        Instant at = operatedAt == null ? Instant.now() : operatedAt;
        String who = (operator == null || operator.isBlank()) ? "unknown" : operator;
        String sql = """
                INSERT INTO caliber_audit (caliber_code, version, action, from_status, to_status,
                                           operator, operated_at, basis_kind, basis_digest)
                VALUES (?,?,?,?,?,?,?,?,?)
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, caliberCode);
            ps.setInt(2, version);
            ps.setString(3, action);
            if (fromStatus == null) {
                ps.setNull(4, java.sql.Types.VARCHAR);
            } else {
                ps.setString(4, fromStatus.name());
            }
            ps.setString(5, toStatus.name());
            ps.setString(6, who);
            ps.setObject(7, at);
            ps.setString(8, BasisDigest.kindOf(basisKind));
            ps.setString(9, BasisDigest.of(basisDigest));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0L;
                return new CaliberAuditEntry(id, caliberCode, version, action, fromStatus, toStatus,
                        who, at, BasisDigest.kindOf(basisKind), BasisDigest.of(basisDigest));
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.AUDIT_NOT_PERSISTED,
                    "口径 '%s' 第 %d 版的变更审计写入失败：%s", caliberCode, version, e.getMessage(), e);
        }
    }

    /** 按口径编码回放全部变更，按写入顺序升序。 */
    public List<CaliberAuditEntry> replay(String caliberCode) {
        String sql = "SELECT * FROM caliber_audit WHERE caliber_code = ? ORDER BY audit_id ASC";
        List<CaliberAuditEntry> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String from = rs.getString("from_status");
                    out.add(new CaliberAuditEntry(
                            rs.getLong("audit_id"),
                            rs.getString("caliber_code"),
                            rs.getInt("version"),
                            rs.getString("action"),
                            from == null ? null : CaliberStatus.valueOf(from),
                            CaliberStatus.valueOf(rs.getString("to_status")),
                            rs.getString("operator"),
                            rs.getObject("operated_at", Instant.class),
                            rs.getString("basis_kind"),
                            rs.getString("basis_digest")));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "回放口径 '%s' 的变更审计失败：%s", caliberCode, e.getMessage(), e);
        }
        return out;
    }

    public long countByCode(String caliberCode) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM caliber_audit WHERE caliber_code = ?")) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "统计口径 '%s' 的变更审计条数失败：%s", caliberCode, e.getMessage(), e);
        }
    }
}
