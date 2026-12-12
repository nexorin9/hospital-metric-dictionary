package com.hospital.metricdict.graph;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.sql.DataSource;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

/**
 * 依赖环放行豁免仓储。
 *
 * <p>理由原文与放行人<b>整条落库</b>，不只留指纹——豁免是要拿给飞检看的东西，
 * 「某某人于某日以某理由放行了哪条环」必须能原样调出来，
 * 指纹只能证明没被改，证明不了当时是怎么想的。
 */
public class CycleExemptionRepository {

    private static final String CODE_SEPARATOR = ",";

    private final DataSource dataSource;

    public CycleExemptionRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：依赖环豁免与院内字典存储同处");
        }
        this.dataSource = dataSource;
    }

    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS caliber_cycle_exemption (
                  exemption_id  BIGINT        NOT NULL AUTO_INCREMENT,
                  caliber_code  VARCHAR(64)   NOT NULL,
                  cycle_codes   VARCHAR(1024) NOT NULL,
                  operator      VARCHAR(128)  NOT NULL,
                  reason        VARCHAR(512)  NOT NULL,
                  granted_at    TIMESTAMP     NOT NULL,
                  revoked       BOOLEAN       NOT NULL DEFAULT FALSE,
                  CONSTRAINT pk_cycle_exemption PRIMARY KEY (exemption_id)
                )
                """;
        String idx = "CREATE INDEX IF NOT EXISTS idx_cycle_exemption_code ON caliber_cycle_exemption (caliber_code, exemption_id)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute(idx);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "依赖环豁免表建表失败：%s", e.getMessage(), e);
        }
    }

    public CycleExemption grant(String caliberCode, List<String> cycleCodes, String operator,
                                String reason, Instant grantedAt) {
        Instant at = grantedAt == null ? Instant.now() : grantedAt;
        String sql = """
                INSERT INTO caliber_cycle_exemption (caliber_code, cycle_codes, operator, reason, granted_at, revoked)
                VALUES (?,?,?,?,?,FALSE)
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, caliberCode);
            ps.setString(2, join(cycleCodes));
            ps.setString(3, operator);
            ps.setString(4, reason);
            ps.setTimestamp(5, Timestamp.from(at));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0L;
                return new CycleExemption(id, caliberCode, cycleCodes, operator, reason, at, false);
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "写入口径 '%s' 的依赖环豁免失败：%s", caliberCode, e.getMessage(), e);
        }
    }

    /** 该口径当前是否持有生效中的豁免。 */
    public boolean isExempt(String caliberCode) {
        String sql = """
                SELECT COUNT(*) FROM caliber_cycle_exemption
                WHERE caliber_code = ? AND revoked = FALSE
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "查询口径 '%s' 的依赖环豁免失败：%s", caliberCode, e.getMessage(), e);
        }
    }

    /** 按口径编码回放全部豁免记录（含已撤销），按写入顺序升序。 */
    public List<CycleExemption> replay(String caliberCode) {
        String sql = "SELECT * FROM caliber_cycle_exemption WHERE caliber_code = ? ORDER BY exemption_id ASC";
        List<CycleExemption> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new CycleExemption(
                            rs.getLong("exemption_id"),
                            rs.getString("caliber_code"),
                            split(rs.getString("cycle_codes")),
                            rs.getString("operator"),
                            rs.getString("reason"),
                            rs.getObject("granted_at", Instant.class),
                            rs.getBoolean("revoked")));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "回放口径 '%s' 的依赖环豁免失败：%s", caliberCode, e.getMessage(), e);
        }
        return out;
    }

    private static String join(List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            return "";
        }
        return String.join(CODE_SEPARATOR, codes);
    }

    private static List<String> split(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.asList(raw.split(CODE_SEPARATOR));
    }
}