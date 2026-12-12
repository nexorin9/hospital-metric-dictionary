package com.hospital.metricdict.caliber;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 院内口径字典仓储。
 *
 * <p>存储只认字典自身的制品；(caliber_code, version) 为唯一键，
 * status + updated_at 为查询索引。连接串由调用方注入的 DataSource 决定，
 * 生产环境从环境变量读取（见 Task 7 的 DB_* 凭据位），本仓储不内置任何默认连接。
 */
public class CaliberRepository {

    private final DataSource dataSource;
    private final CaliberValidator validator = new CaliberValidator();

    public CaliberRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：请配置环境变量 DB_URL / DB_USER / DB_PASSWORD 后再启动院内口径字典");
        }
        this.dataSource = dataSource;
    }

    /** 建表与建索引；H2 兼容 DDL，可重复执行（IF NOT EXISTS）。 */
    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS caliber (
                  caliber_code        VARCHAR(64)  NOT NULL,
                  version             INT          NOT NULL,
                  caliber_name        VARCHAR(512) NOT NULL,
                  parent_code         VARCHAR(64),
                  caliber_text        CLOB         NOT NULL,
                  effective_from      DATE         NOT NULL,
                  effective_to        DATE,
                  prev_version        INT,
                  status              VARCHAR(16)  NOT NULL,
                  declared_downstream CLOB,
                  updated_at          TIMESTAMP    NOT NULL,
                  CONSTRAINT pk_caliber PRIMARY KEY (caliber_code, version)
                )
                """;
        // 单编码读取与版本链上溯由主键 (caliber_code, version) 承载，不再另建同列序索引。
        String statusIdx = "CREATE INDEX IF NOT EXISTS idx_caliber_status_updated ON caliber (status, updated_at)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute(statusIdx);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "院内口径字典建表失败：%s", e.getMessage(), e);
        }
    }

    /**
     * 入库单条口径。校验失败 / 父级不存在 / 主键重复，均以可读错误码显式拒绝，
     * 绝不覆盖既有版本。
     */
    public void save(Caliber c) {
        validator.validate(c);
        Instant now = c.updatedAt() == null ? Instant.now() : c.updatedAt();
        try (Connection conn = dataSource.getConnection()) {
            if (c.parentCode() != null && !exists(conn, c.parentCode(), 0)) {
                throw new DictionaryException(DictionaryErrorCode.PARENT_NOT_FOUND,
                        "口径 '%s' 声明的 parent_code '%s' 在院内字典中不存在", c.caliberCode(), c.parentCode());
            }
            String sql = """
                    INSERT INTO caliber (caliber_code, version, caliber_name, parent_code, caliber_text,
                                         effective_from, effective_to, prev_version, status,
                                         declared_downstream, updated_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, c.caliberCode());
                ps.setInt(2, c.version());
                ps.setString(3, c.caliberName());
                ps.setString(4, c.parentCode());
                ps.setString(5, c.caliberText());
                ps.setObject(6, c.effectiveFrom());
                ps.setObject(7, c.effectiveTo());
                if (c.prevVersion() == null) {
                    ps.setNull(8, java.sql.Types.INTEGER);
                } else {
                    ps.setInt(8, c.prevVersion());
                }
                ps.setString(9, c.status().name());
                ps.setString(10, String.join(",", c.declaredDownstream()));
                ps.setObject(11, now);
                ps.executeUpdate();
            } catch (SQLIntegrityConstraintViolationException dup) {
                throw new DictionaryException(DictionaryErrorCode.DUPLICATE_CALIBER_VERSION,
                        "口径 '%s' 第 %d 版已存在，拒绝重复入库", c.caliberCode(), c.version(), dup);
            }
        } catch (DictionaryException e) {
            throw e;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "口径 '%s' 写入院内字典失败：%s", c.caliberCode(), e.getMessage(), e);
        }
    }

    /** 批量入库，缺字典制品的整批不落——避免半批口径混进索引。 */
    public int saveAll(List<Caliber> calibers) {
        int n = 0;
        for (Caliber c : calibers) {
            save(c);
            n++;
        }
        return n;
    }

    /** 按编码读全部版本，版本升序。 */
    public List<Caliber> findByCode(String caliberCode) {
        String sql = "SELECT * FROM caliber WHERE caliber_code = ? ORDER BY version ASC";
        List<Caliber> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取口径 '%s' 失败：%s", caliberCode, e.getMessage(), e);
        }
        if (out.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                    "口径编码 '%s' 在院内字典中不存在", caliberCode);
        }
        return out;
    }

    public Optional<Caliber> findVersion(String caliberCode, int version) {
        String sql = "SELECT * FROM caliber WHERE caliber_code = ? AND version = ?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, caliberCode);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取口径 '%s' 第 %d 版失败：%s", caliberCode, version, e.getMessage(), e);
        }
    }

    /**
     * 从给定编码沿 parent_code 逐级上溯，返回自下而上的祖先链（含自身？不含）。
     * 出现回环立即抛 PARENT_CYCLE——静默截断会让口径挂到错误的层级上。
     */
    public List<Caliber> ancestors(String caliberCode) {
        List<Caliber> chain = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String cur = caliberCode;
        while (cur != null) {
            if (!seen.add(cur)) {
                throw new DictionaryException(DictionaryErrorCode.PARENT_CYCLE,
                        "口径 '%s' 的父链出现回环（重复经过 '%s'），无法确定层级归属", caliberCode, cur);
            }
            Optional<Caliber> self = cur.equals(caliberCode)
                    ? findVersion(caliberCode, 1).or(() -> latestOf(caliberCode))
                    : latestOf(cur);
            if (self.isEmpty()) {
                throw new DictionaryException(DictionaryErrorCode.PARENT_NOT_FOUND,
                        "口径 '%s' 的父级 '%s' 在院内字典中不存在", caliberCode, cur);
            }
            Caliber c = self.get();
            if (!cur.equals(caliberCode)) {
                chain.add(c);
            }
            cur = c.parentCode();
        }
        return chain;
    }

    /**
     * 版本链回溯：从任一版本沿 prev_version 回到首版，返回首版 → 当前版的升序列表。
     * 断链（指向的版本在字典中不存在）抛 VERSION_CHAIN_BROKEN，不做静默截断。
     */
    public List<Caliber> versionChain(String caliberCode, int version) {
        List<Caliber> reversed = new ArrayList<>();
        Set<Integer> seen = new LinkedHashSet<>();
        int cur = version;
        while (cur >= 1) {
            if (!seen.add(cur)) {
                throw new DictionaryException(DictionaryErrorCode.VERSION_CHAIN_BROKEN,
                        "口径 '%s' 的版本链出现回环（重复经过第 %d 版）", caliberCode, cur);
            }
            Optional<Caliber> found = findVersion(caliberCode, cur);
            if (found.isEmpty()) {
                throw new DictionaryException(DictionaryErrorCode.VERSION_CHAIN_BROKEN,
                        "口径 '%s' 的版本链断裂：第 %d 版在字典中不存在", caliberCode, cur);
            }
            Caliber c = found.get();
            reversed.add(c);
            Integer prev = c.prevVersion();
            if (prev == null) {
                break;
            }
            cur = prev;
        }
        List<Caliber> chain = new ArrayList<>(reversed);
        java.util.Collections.reverse(chain);
        return chain;
    }

    /** 按业务状态取口径集合，走 (status, updated_at) 索引。 */
    public List<Caliber> findByStatus(CaliberStatus status) {
        String sql = "SELECT * FROM caliber WHERE status = ? ORDER BY updated_at ASC";
        List<Caliber> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "按状态 %s 读取口径失败：%s", status.name(), e.getMessage(), e);
        }
        return out;
    }

    /**
     * 展开候选集：只含提案/待确认/已发布，已废止版本一律不出现。
     * 归档版本仍可经 findByCode / findVersion / archivedVersions 单独读出。
     */
    public List<Caliber> expansionCandidates() {
        String sql = "SELECT * FROM caliber WHERE status <> ? ORDER BY caliber_code ASC, version ASC";
        List<Caliber> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, CaliberStatus.RETIRED.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取展开候选集失败：%s", e.getMessage(), e);
        }
        return out;
    }

    /** 归档（已废止）版本查询：归档不可见但可查，用于历史追溯与回退核对。 */
    public List<Caliber> archivedVersions(String caliberCode) {
        String sql = "SELECT * FROM caliber WHERE caliber_code = ? AND status = ? ORDER BY version ASC";
        List<Caliber> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, caliberCode);
            ps.setString(2, CaliberStatus.RETIRED.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取归档口径 '%s' 失败：%s", caliberCode, e.getMessage(), e);
        }
        return out;
    }

    public long countAll() {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM caliber")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "统计口径条目失败：%s", e.getMessage(), e);
        }
    }

    /** 取某个编码的现行（版本号最大）那一条；层级锚点本身也走这里取名。 */
    public Optional<Caliber> latestOf(String caliberCode) {
        String sql = "SELECT * FROM caliber WHERE caliber_code = ? ORDER BY version DESC";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取口径 '%s' 最新版本失败：%s", caliberCode, e.getMessage(), e);
        }
    }

    /**
     * 推进某口径某版的状态。只改 status 与 updated_at 两列——
     * 口径原文、编码、版本链一律不可原地改写，变更走新版本。
     * 调用方（CaliberWorkflowService）必须先经状态机校验并写好审计行。
     */
    public void updateStatus(String caliberCode, int version, CaliberStatus status, Instant updatedAt) {
        if (status == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "口径 '%s' 第 %d 版的目标状态缺失，拒绝推进", caliberCode, version);
        }
        Instant at = updatedAt == null ? Instant.now() : updatedAt;
        String sql = "UPDATE caliber SET status = ?, updated_at = ? WHERE caliber_code = ? AND version = ?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.name());
            ps.setObject(2, at);
            ps.setString(3, caliberCode);
            ps.setInt(4, version);
            if (ps.executeUpdate() == 0) {
                throw new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                        "口径 '%s' 第 %d 版在院内字典中不存在，拒绝推进状态", caliberCode, version);
            }
        } catch (DictionaryException e) {
            throw e;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "推进口径 '%s' 第 %d 版状态失败：%s", caliberCode, version, e.getMessage(), e);
        }
    }

    /** 下一个可用版本号 = 现有最大版本 + 1；字典中不存在该编码时返回 1。 */
    public int nextVersion(String caliberCode) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT MAX(version) FROM caliber WHERE caliber_code = ?")) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                int max = rs.next() ? rs.getInt(1) : 0;
                return rs.wasNull() ? 1 : max + 1;
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "计算口径 '%s' 的下一个版本号失败：%s", caliberCode, e.getMessage(), e);
        }
    }

    private boolean exists(Connection conn, String caliberCode, int version) throws SQLException {
        if (version > 0) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM caliber WHERE caliber_code = ? AND version = ?")) {
                ps.setString(1, caliberCode);
                ps.setInt(2, version);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM caliber WHERE caliber_code = ?")) {
            ps.setString(1, caliberCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private Caliber map(ResultSet rs) throws SQLException {
        LocalDate from = rs.getObject("effective_from", LocalDate.class);
        LocalDate to = rs.getObject("effective_to", LocalDate.class);
        int prev = rs.getInt("prev_version");
        Integer prevVersion = rs.wasNull() ? null : prev;
        String down = rs.getString("declared_downstream");
        return Caliber.builder()
                .caliberCode(rs.getString("caliber_code"))
                .version(rs.getInt("version"))
                .caliberName(rs.getString("caliber_name"))
                .parentCode(rs.getString("parent_code"))
                .caliberText(rs.getString("caliber_text"))
                .effectiveFrom(from)
                .effectiveTo(to)
                .prevVersion(prevVersion)
                .status(CaliberStatus.valueOf(rs.getString("status")))
                .declaredDownstream(down == null || down.isBlank()
                        ? List.of()
                        : Arrays.asList(down.split(",")))
                .updatedAt(rs.getObject("updated_at", Instant.class))
                .build();
    }
}