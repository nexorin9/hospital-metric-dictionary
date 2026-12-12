package com.hospital.metricdict.rule;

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
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 规则执行审计仓储。与口径状态审计同库共表空间，但记的是另一件事：
 * <b>规则源码指纹</b>。派生边一旦进了依赖图，就必须能追到「是哪一版规则连出来的」，
 * 否则信息科在依赖图上看到一条 derived 边，无从判断该不该重算。
 *
 * <p>只追加不修改，且 {@code rule_fingerprint} 落完整 40 位 SHA-1——
 * 这里刻意不像口径审计那样再摘一次摘要：指纹本身就是内容摘要，
 * 再摘要一次就看不出规则库里的文件是不是同一条了。
 */
public class RuleAuditRepository {

    private final DataSource dataSource;

    public RuleAuditRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：规则执行审计与口径审计共用院内字典存储");
        }
        this.dataSource = dataSource;
    }

    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS rule_audit (
                  audit_id          BIGINT       NOT NULL AUTO_INCREMENT,
                  rule_name         VARCHAR(256) NOT NULL,
                  extension         VARCHAR(32)  NOT NULL,
                  rule_fingerprint  VARCHAR(64)  NOT NULL,
                  rule_version_note VARCHAR(512),
                  action            VARCHAR(16)  NOT NULL,
                  caliber_code      VARCHAR(64)  NOT NULL,
                  conclusion        VARCHAR(1024) NOT NULL,
                  operator          VARCHAR(128) NOT NULL,
                  operated_at       TIMESTAMP    NOT NULL,
                  CONSTRAINT pk_rule_audit PRIMARY KEY (audit_id)
                )
                """;
        String idx = "CREATE INDEX IF NOT EXISTS idx_rule_audit_name ON rule_audit (rule_name, audit_id)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute(idx);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "规则执行审计表建表失败：%s", e.getMessage(), e);
        }
    }

    /**
     * 追加一条规则执行审计。
     *
     * @return 带自增号与落库时间的完整记录
     */
    public RuleAuditEntry append(String ruleName,
                                 String extension,
                                 String ruleFingerprint,
                                 String ruleVersionNote,
                                 String action,
                                 String caliberCode,
                                 String conclusion,
                                 String operator,
                                 Instant operatedAt) {
        if (ruleName == null || ruleName.isBlank()) {
            throw new IllegalArgumentException("规则审计必须记下规则文件名");
        }
        if (ruleFingerprint == null || ruleFingerprint.isBlank()) {
            throw new IllegalArgumentException("规则审计必须记下规则源码指纹（规则 '" + ruleName + "'）");
        }
        Instant at = operatedAt == null ? Instant.now() : operatedAt;
        String who = (operator == null || operator.isBlank()) ? "unknown" : operator;
        String code = (caliberCode == null || caliberCode.isBlank()) ? RuleAuditEntry.RULE_LEVEL : caliberCode;
        String sql = """
                INSERT INTO rule_audit (rule_name, extension, rule_fingerprint, rule_version_note,
                                        action, caliber_code, conclusion, operator, operated_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, ruleName);
            ps.setString(2, extension);
            ps.setString(3, ruleFingerprint);
            ps.setString(4, ruleVersionNote);
            ps.setString(5, action);
            ps.setString(6, code);
            ps.setString(7, conclusion);
            ps.setString(8, who);
            ps.setObject(9, at);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0L;
                return new RuleAuditEntry(id, ruleName, extension, ruleFingerprint, ruleVersionNote,
                        action, code, conclusion, who, at);
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "规则 '%s' 的执行审计写入失败：%s", ruleName, e.getMessage(), e);
        }
    }

    /** 按规则文件名回放全部执行记录，按写入顺序升序。 */
    public List<RuleAuditEntry> replay(String ruleName) {
        String sql = "SELECT * FROM rule_audit WHERE rule_name = ? ORDER BY audit_id ASC";
        List<RuleAuditEntry> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ruleName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "回放规则 '%s' 的执行审计失败：%s", ruleName, e.getMessage(), e);
        }
        return out;
    }

    /**
     * 该规则名下按出现先后排列的不同源码指纹。
     * 长度大于 1 即说明规则源码被改过；末两位即新旧指纹对照。
     */
    public List<String> distinctFingerprints(String ruleName) {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (RuleAuditEntry e : replay(ruleName)) {
            seen.add(e.ruleFingerprint());
        }
        return List.copyOf(seen);
    }

    /** 指定口径在某条规则下的执行记录，界面上的「这条口径按哪版规则校验过」直接用它。 */
    public List<RuleAuditEntry> replayFor(String ruleName, String caliberCode) {
        List<RuleAuditEntry> out = new ArrayList<>();
        for (RuleAuditEntry e : replay(ruleName)) {
            if (e.caliberCode().equals(caliberCode)) {
                out.add(e);
            }
        }
        return out;
    }

    private static RuleAuditEntry read(ResultSet rs) throws SQLException {
        return new RuleAuditEntry(
                rs.getLong("audit_id"),
                rs.getString("rule_name"),
                rs.getString("extension"),
                rs.getString("rule_fingerprint"),
                rs.getString("rule_version_note"),
                rs.getString("action"),
                rs.getString("caliber_code"),
                rs.getString("conclusion"),
                rs.getString("operator"),
                rs.getObject("operated_at", Instant.class));
    }
}
