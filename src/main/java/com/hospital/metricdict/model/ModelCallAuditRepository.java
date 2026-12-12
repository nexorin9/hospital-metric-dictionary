package com.hospital.metricdict.model;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.prompt.PromptIdentity;
import com.hospital.metricdict.prompt.PromptTemplateRef;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/**
 * 模型调用审计仓储。与口径变更审计同一个 DataSource，同样只追加不修改。
 *
 * <p>区别在于：本表<b>连降级都要写</b>。很多人以为「降级了没结果就不用留痕」，
 * 但降级恰恰是信息量最大的一种结果——它是「信息科现在到底该不该去查网络 / 查凭据 /
 * 查模型名」的直接证据。所以本表记录每一次外发尝试，无论成功、降级还是未配置。
 *
 * <p>本表只有摘要列：{@code input_digest} / {@code output_digest} 是 SHA-1，
 * 没有 prompt 全文列，也没有 api_key 列——不是这轮忘了加，是设计上就不加。
 *
 * <p>回放靠三组列：{@code mapping_id}（列三元组）、{@code caliber_code}（落到的口径）
 * 与 {@code prompt_tpl_id/ver/fp} + {@code prompt_digest}（提示身份）。
 * 全是 id 与指纹，没有任何一段提示正文——所以「审计表全文检索提示原文」必然零命中。
 */
public class ModelCallAuditRepository {

    private final DataSource dataSource;

    public ModelCallAuditRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：模型调用审计表与口径表共用院内字典存储");
        }
        this.dataSource = dataSource;
    }

    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS model_call_audit (
                  audit_id        BIGINT        NOT NULL AUTO_INCREMENT,
                  gateway         VARCHAR(256)  NOT NULL,
                  model_name      VARCHAR(128),
                  view_name       VARCHAR(128)  NOT NULL,
                  col_ordinal     INT           NOT NULL,
                  col_name        VARCHAR(256),
                  requested_at    TIMESTAMP     NOT NULL,
                  latency_ms      BIGINT        NOT NULL,
                  candidate_count INT           NOT NULL,
                  prompt_chars    INT           NOT NULL,
                  input_digest    VARCHAR(40)   NOT NULL,
                  output_digest   VARCHAR(40)   NOT NULL,
                  degraded        BOOLEAN       NOT NULL,
                  failure_kind    VARCHAR(32),
                  failure_detail  VARCHAR(512),
                  mapping_id      VARCHAR(512)  NOT NULL,
                  caliber_code    VARCHAR(64),
                  prompt_tpl_id   VARCHAR(64),
                  prompt_tpl_ver  INT,
                  prompt_tpl_fp   VARCHAR(40),
                  prompt_digest   VARCHAR(40),
                  CONSTRAINT pk_model_call_audit PRIMARY KEY (audit_id)
                )
                """;
        String idxView = "CREATE INDEX IF NOT EXISTS idx_mca_view ON model_call_audit (view_name, audit_id)";
        String idxDegraded = "CREATE INDEX IF NOT EXISTS idx_mca_degraded ON model_call_audit (degraded, audit_id)";
        // 回放链路的两个入口：按口径码查「这个口径被哪些列抢过」，按映射 id 查「这一列前后变了没有」。
        String idxCaliber = "CREATE INDEX IF NOT EXISTS idx_mca_caliber ON model_call_audit (caliber_code, audit_id)";
        String idxMapping = "CREATE INDEX IF NOT EXISTS idx_mca_mapping ON model_call_audit (mapping_id, audit_id)";
        String idxTemplate = "CREATE INDEX IF NOT EXISTS idx_mca_template ON model_call_audit (prompt_tpl_id, prompt_tpl_ver)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute(idxView);
            st.execute(idxDegraded);
            st.execute(idxCaliber);
            st.execute(idxMapping);
            st.execute(idxTemplate);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "模型调用审计表建表失败：%s", e.getMessage(), e);
        }
    }

    /**
     * 追加一条审计。落库前先过 {@link ModelCallAudit#assertNoPlaintext} 反向校验。
     *
     * @param secrets 本次调用的敏感片段（列样例值、凭据），用于确认审计行里没有明文
     * @return 带自增号的完整审计行
     */
    public ModelCallAudit append(ModelCallAudit audit, List<String> secrets) {
        if (audit == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "模型调用审计追加收到空记录");
        }
        audit.assertNoPlaintext(secrets);
        String sql = """
                INSERT INTO model_call_audit (gateway, model_name, view_name, col_ordinal, col_name,
                                             requested_at, latency_ms, candidate_count, prompt_chars,
                                             input_digest, output_digest, degraded, failure_kind, failure_detail,
                                             mapping_id, caliber_code, prompt_tpl_id, prompt_tpl_ver,
                                             prompt_tpl_fp, prompt_digest)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, audit.gateway());
            ps.setString(2, audit.model());
            ps.setString(3, audit.viewName());
            ps.setInt(4, audit.colOrdinal());
            ps.setString(5, audit.colName());
            ps.setTimestamp(6, Timestamp.from(audit.requestedAt()));
            ps.setLong(7, audit.latencyMs());
            ps.setInt(8, audit.candidateCount());
            ps.setInt(9, audit.promptChars());
            ps.setString(10, audit.inputDigest());
            ps.setString(11, audit.outputDigest());
            ps.setBoolean(12, audit.degraded());
            if (audit.failure() == null) {
                ps.setNull(13, java.sql.Types.VARCHAR);
            } else {
                ps.setString(13, audit.failure().name());
            }
            ps.setString(14, audit.failureDetail());
            ModelCallTrace t = audit.trace();
            ps.setString(15, t.mappingId());
            ps.setString(16, t.caliberCode());
            ps.setString(17, t.prompt().template().templateId());
            ps.setInt(18, t.prompt().template().version());
            ps.setString(19, t.prompt().template().fingerprint());
            ps.setString(20, t.prompt().promptDigest());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0L;
                return new ModelCallAudit(id, audit.gateway(), audit.model(), audit.viewName(),
                        audit.colOrdinal(), audit.colName(), audit.requestedAt(), audit.latencyMs(),
                        audit.candidateCount(), audit.promptChars(), audit.inputDigest(),
                        audit.outputDigest(), audit.degraded(), audit.failure(), audit.failureDetail(), t);
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.AUDIT_NOT_PERSISTED,
                    "模型调用审计写入失败（视图 '%s' 第 %d 列）：%s；审计写不进去这次调用视为未留痕",
                    audit.viewName(), audit.colOrdinal(), e.getMessage(), e);
        }
    }

    /** 按视图回放全部模型调用记录，按写入顺序升序。 */
    public List<ModelCallAudit> listByView(String viewName) {
        return query("SELECT * FROM model_call_audit WHERE view_name = ? ORDER BY audit_id ASC",
                ps -> ps.setString(1, viewName),
                "回放视图 '%s' 的模型调用审计失败：%s", viewName);
    }

    /** 只回放降级记录：信息科排障时先看这一组。 */
    public List<ModelCallAudit> listDegraded() {
        return query("SELECT * FROM model_call_audit WHERE degraded = TRUE ORDER BY audit_id ASC",
                ps -> {
                },
                "回放降级模型调用审计失败：%s", "");
    }

    /**
     * 按口径编码回放调用链。医保办问「{@code JZ-014} 这个口径到底是被哪几列判过去的」时走这条。
     * 一行都取不到不是错误——返回空列表，由上层决定是报「无可回放」还是静默跳过。
     */
    public List<ModelCallAudit> listByCaliberCode(String caliberCode) {
        return query("SELECT * FROM model_call_audit WHERE caliber_code = ? ORDER BY audit_id ASC",
                ps -> ps.setString(1, caliberCode),
                "按口径编码 '%s' 回放模型调用审计失败：%s", caliberCode);
    }

    /** 按映射 id（列三元组）回放调用链：同一列前后几次映射的提示版本与结果都在这里。 */
    public List<ModelCallAudit> listByMappingId(String mappingId) {
        return query("SELECT * FROM model_call_audit WHERE mapping_id = ? ORDER BY audit_id ASC",
                ps -> ps.setString(1, mappingId),
                "按映射 id '%s' 回放模型调用审计失败：%s", mappingId);
    }

    /** 按提示模板版本回放：某一版提示一共跑了多少次、降级了多少次。 */
    public List<ModelCallAudit> listByTemplate(String templateId, int version) {
        return query("SELECT * FROM model_call_audit WHERE prompt_tpl_id = ? AND prompt_tpl_ver = ? "
                        + "ORDER BY audit_id ASC",
                ps -> {
                    ps.setString(1, templateId);
                    ps.setInt(2, version);
                },
                "按提示模板 '%s' v%d 回放模型调用审计失败：%s", templateId, version);
    }

    /** 降级次数。信息科看板上「模型不稳定」的告警阈值就挂在这个数上。 */
    public long countDegraded() {
        return count("SELECT COUNT(*) FROM model_call_audit WHERE degraded = TRUE");
    }

    public long countAll() {
        return count("SELECT COUNT(*) FROM model_call_audit");
    }

    private long count(String sql) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "统计模型调用审计条数失败：%s", e.getMessage(), e);
        }
    }

    private interface Binder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private List<ModelCallAudit> query(String sql, Binder binder, String fmt, Object... args) {
        List<ModelCallAudit> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        } catch (SQLException e) {
            Object[] all = new Object[args.length + 2];
            System.arraycopy(args, 0, all, 0, args.length);
            all[args.length] = e.getMessage();
            all[args.length + 1] = e;
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE, fmt, all);
        }
        return out;
    }

    private static ModelCallAudit read(ResultSet rs) throws SQLException {
        String failure = rs.getString("failure_kind");
        Timestamp at = rs.getTimestamp("requested_at");
        ModelCallTrace trace = new ModelCallTrace(
                rs.getString("mapping_id"),
                rs.getString("caliber_code") == null ? "" : rs.getString("caliber_code"),
                new PromptIdentity(
                        PromptTemplateRef.of(rs.getString("prompt_tpl_id"), rs.getInt("prompt_tpl_ver"),
                                rs.getString("prompt_tpl_fp")),
                        rs.getString("prompt_digest")));
        return new ModelCallAudit(
                rs.getLong("audit_id"),
                rs.getString("gateway"),
                rs.getString("model_name"),
                rs.getString("view_name"),
                rs.getInt("col_ordinal"),
                rs.getString("col_name"),
                at == null ? java.time.Instant.EPOCH : at.toInstant(),
                rs.getLong("latency_ms"),
                rs.getInt("candidate_count"),
                rs.getInt("prompt_chars"),
                rs.getString("input_digest"),
                rs.getString("output_digest"),
                rs.getBoolean("degraded"),
                failure == null ? null : ModelFailureKind.valueOf(failure),
                rs.getString("failure_detail"),
                trace);
    }
}