package com.hospital.metricdict.policy;

import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.MatchPath;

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
 * 置信度阈值变更审计仓储。形状与 {@link com.hospital.metricdict.caliber.CaliberAuditRepository} 一致：
 * 只追加、不修改、写入失败即抛错。
 *
 * <p>阈值比口径版本更容易被人临时调一下又调回去——正因如此，
 * 「这个阈值是什么时候、谁、按什么依据改的、生效到什么时候」必须落库，
 * 否则事后没人说得清某批结果当时按的是哪一档。
 */
public class ThresholdPolicyAuditRepository {

    private final DataSource dataSource;

    public ThresholdPolicyAuditRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：阈值变更审计与口径表共用院内字典存储");
        }
        this.dataSource = dataSource;
    }

    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS threshold_policy_audit (
                  audit_id       BIGINT       NOT NULL AUTO_INCREMENT,
                  policy_version INT          NOT NULL,
                  path           VARCHAR(24)  NOT NULL,
                  old_threshold  DOUBLE       NOT NULL,
                  new_threshold  DOUBLE       NOT NULL,
                  operator       VARCHAR(128) NOT NULL,
                  decided_at     TIMESTAMP    NOT NULL,
                  effective_at   TIMESTAMP    NOT NULL,
                  basis_kind     VARCHAR(32)  NOT NULL,
                  basis_digest   VARCHAR(64)  NOT NULL,
                  note           VARCHAR(512),
                  CONSTRAINT pk_threshold_policy_audit PRIMARY KEY (audit_id)
                )
                """;
        String idx = "CREATE INDEX IF NOT EXISTS idx_threshold_audit_path"
                + " ON threshold_policy_audit (path, audit_id)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute(idx);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "阈值变更审计表建表失败：%s", e.getMessage(), e);
        }
    }

    /** 追加一条阈值变更审计。写入失败抛 {@link DictionaryErrorCode#THRESHOLD_CHANGE_NOT_AUDITED}。 */
    public ThresholdPolicyEntry append(int policyVersion,
                                       MatchPath path,
                                       double oldThreshold,
                                       double newThreshold,
                                       String operator,
                                       Instant decidedAt,
                                       Instant effectiveAt,
                                       String basisKind,
                                       String basisDigest,
                                       String note) {
        Instant decided = decidedAt == null ? Instant.now() : decidedAt;
        Instant effective = effectiveAt == null ? decided : effectiveAt;
        String who = (operator == null || operator.isBlank()) ? "unknown" : operator;
        String sql = """
                INSERT INTO threshold_policy_audit (policy_version, path, old_threshold, new_threshold,
                                                   operator, decided_at, effective_at,
                                                   basis_kind, basis_digest, note)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setInt(1, policyVersion);
            ps.setString(2, path.name());
            ps.setDouble(3, oldThreshold);
            ps.setDouble(4, newThreshold);
            ps.setString(5, who);
            ps.setObject(6, decided);
            ps.setObject(7, effective);
            ps.setString(8, BasisDigest.kindOf(basisKind));
            ps.setString(9, BasisDigest.of(basisDigest));
            ps.setString(10, note == null ? "" : note);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0L;
                return new ThresholdPolicyEntry(id, policyVersion, path, oldThreshold, newThreshold,
                        who, decided, effective, BasisDigest.kindOf(basisKind),
                        BasisDigest.of(basisDigest), note);
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.THRESHOLD_CHANGE_NOT_AUDITED,
                    "路径 %s 阈值 %.2f → %.2f 的变更审计写入失败，新阈值不予生效：%s",
                    path.zh(), oldThreshold, newThreshold, e.getMessage(), e);
        }
    }

    /** 回放全部阈值变更，按版本升序。 */
    public List<ThresholdPolicyEntry> replay() {
        String sql = "SELECT * FROM threshold_policy_audit ORDER BY policy_version ASC, audit_id ASC";
        List<ThresholdPolicyEntry> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(read(rs));
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "回放阈值变更审计失败：%s", e.getMessage(), e);
        }
        return out;
    }

    /** 按路径回放该路径的历次阈值变更。 */
    public List<ThresholdPolicyEntry> replay(MatchPath path) {
        String sql = "SELECT * FROM threshold_policy_audit WHERE path = ?"
                + " ORDER BY policy_version ASC, audit_id ASC";
        List<ThresholdPolicyEntry> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, path.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "回放路径 %s 的阈值变更审计失败：%s", path.zh(), e.getMessage(), e);
        }
        return out;
    }

    /** 审计中已用掉的最高版本号；无记录时返回 0。 */
    public int maxVersion() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COALESCE(MAX(policy_version), 0) FROM threshold_policy_audit");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取阈值策略最高版本失败：%s", e.getMessage(), e);
        }
    }

    public long count() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM threshold_policy_audit");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "统计阈值变更审计条数失败：%s", e.getMessage(), e);
        }
    }

    private static ThresholdPolicyEntry read(ResultSet rs) throws SQLException {
        return new ThresholdPolicyEntry(
                rs.getLong("audit_id"),
                rs.getInt("policy_version"),
                MatchPath.valueOf(rs.getString("path")),
                rs.getDouble("old_threshold"),
                rs.getDouble("new_threshold"),
                rs.getString("operator"),
                rs.getObject("decided_at", Instant.class),
                rs.getObject("effective_at", Instant.class),
                rs.getString("basis_kind"),
                rs.getString("basis_digest"),
                rs.getString("note"));
    }
}
