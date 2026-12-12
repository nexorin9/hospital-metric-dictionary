package com.hospital.metricdict.prompt;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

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
 * 提示模板版本仓储。与口径表、模型调用审计表共用院内字典存储，同样只追加不修改。
 *
 * <p>这张表<b>存正文</b>，和 {@code model_call_audit} 不存明文并不矛盾：
 * 表里是院内自维护的固定系统提示（约束条款那一段），是产品资产；
 * 审计表里是每次调用拼进去的列名与样例形态，是院内报表的形态样本。
 * 前者要能 diff 出「改了什么」，后者只能留指纹。两者混在一张表里才是设计事故。
 *
 * <p>唯一约束落在 {@code (template_id, version)} 上：同一版本号重复入库直接拒收，
 * 宁可报错也不要让两个正文共用一个版本号——那会让 diff 视图开始撒谎。
 */
public class PromptTemplateRepository {

    private final DataSource dataSource;

    public PromptTemplateRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：提示模板版本表与口径表共用院内字典存储");
        }
        this.dataSource = dataSource;
    }

    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS prompt_template_version (
                  template_id  VARCHAR(64)   NOT NULL,
                  version      INT           NOT NULL,
                  fingerprint  VARCHAR(40)   NOT NULL,
                  body         CLOB          NOT NULL,
                  registered_at TIMESTAMP    NOT NULL,
                  CONSTRAINT pk_prompt_template PRIMARY KEY (template_id, version)
                )
                """;
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "提示模板版本表建表失败：%s", e.getMessage(), e);
        }
    }

    /** 追加一版。版本号重复即拒写。 */
    public PromptTemplate append(PromptTemplate template, Timestamp registeredAt) {
        if (template == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "提示模板版本追加收到空记录");
        }
        String sql = """
                INSERT INTO prompt_template_version (template_id, version, fingerprint, body, registered_at)
                VALUES (?,?,?,?,?)
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, template.templateId());
            ps.setInt(2, template.version());
            ps.setString(3, template.fingerprint());
            ps.setString(4, template.body());
            ps.setTimestamp(5, registeredAt == null ? new Timestamp(System.currentTimeMillis()) : registeredAt);
            ps.executeUpdate();
            return template;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示模板 '%s' 第 %d 版写入失败（版本号重复或正文过长）：%s",
                    template.templateId(), template.version(), e.getMessage(), e);
        }
    }

    /** 取指定版本；不存在返回 null（回放时「这版没留档」是常态，不当异常）。 */
    public PromptTemplate get(String templateId, int version) {
        List<PromptTemplate> rows = query(
                "SELECT template_id, version, fingerprint, body FROM prompt_template_version "
                        + "WHERE template_id = ? AND version = ?",
                ps -> {
                    ps.setString(1, templateId);
                    ps.setInt(2, version);
                });
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 取最新一版；没有登记过该模板返回 null。 */
    public PromptTemplate latest(String templateId) {
        List<PromptTemplate> rows = query(
                "SELECT template_id, version, fingerprint, body FROM prompt_template_version "
                        + "WHERE template_id = ? ORDER BY version DESC",
                ps -> ps.setString(1, templateId));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 某模板的全部版本，按版本号升序。 */
    public List<PromptTemplate> listVersions(String templateId) {
        return query("SELECT template_id, version, fingerprint, body FROM prompt_template_version "
                + "WHERE template_id = ? ORDER BY version ASC", ps -> ps.setString(1, templateId));
    }

    /**
     * 读库后按入库指纹复核一次：模板表被库外直接 UPDATE 过的话，入库的
     * {@code fingerprint} 就会和正文重新算出的对不上。这种情况下宁可报错，
     * 也不能拿一版被改过的正文去出差异视图——复核人会把它当成证据。
     */
    public PromptTemplate getVerified(String templateId, int version) {
        String sql = "SELECT template_id, version, fingerprint, body FROM prompt_template_version "
                + "WHERE template_id = ? AND version = ?";
        String storedFingerprint;
        PromptTemplate t;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, templateId);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                storedFingerprint = rs.getString("fingerprint");
                t = new PromptTemplate(rs.getString("template_id"), rs.getInt("version"),
                        rs.getString("body"));
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取提示模板版本失败：%s", e.getMessage(), e);
        }
        if (storedFingerprint == null || !storedFingerprint.equalsIgnoreCase(t.fingerprint())) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示模板 '%s' 第 %d 版的正文与其入库指纹不一致，模板库被库外改动，拒绝据此回放",
                    templateId, version);
        }
        return t;
    }

    private List<PromptTemplate> query(String sql, Binder binder) {
        List<PromptTemplate> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new PromptTemplate(rs.getString("template_id"), rs.getInt("version"),
                            rs.getString("body")));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取提示模板版本失败：%s", e.getMessage(), e);
        }
        return out;
    }

    private interface Binder {
        void bind(PreparedStatement ps) throws SQLException;
    }
}