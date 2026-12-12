package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 映射确认记录表 {@code mapping_confirmation} 的读写。
 *
 * <p><b>这张表上挂着两道互相独立的约束，它们各管一件事</b>：
 * <ul>
 *   <li>主键 {@code (view_name, col_ordinal, col_name)}：一个报表列<b>同一时刻只允许有一条在册确认</b>。
 *       这道约束的用处是让「后到的人顶掉先到的人」这件事<b>必然走 CAS 分支</b>——
 *       不存在两个线程各插一条、库里并存两种口径的空档。</li>
 *   <li>唯一索引 {@code ux_mapping_confirmation_idem (idempotency_key)}：同一把幂等键<b>只落一次</b>。
 *       重投靠这道唯一索引挡，不靠「先查后插」——先查后插在两个线程之间是有缝的。</li>
 * </ul>
 *
 * <p><b>CAS 用 {@code row_version}，不用 {@code confirmed_at}</b>。时间戳在这张表上不是单调的
 * （两台机器时钟可差几十毫秒，跨时钟回拨也不稀奇），拿它当乐观锁会出现「后确认的人反而更新」
 * 这种没法解释的结论；单调自增的行版本号没有这个坑，而且冲突方能直接把它报给界面。
 *
 * <p>所有写操作都在<b>数据库</b>层面兜底，不依赖应用层检查：{@link #compareAndSet} 靠
 * {@code UPDATE ... WHERE row_version = ?} 的影响行数判定，{@link #insertIfAbsent} 靠捕获唯一约束违例
 * 判定。两者都不出现「检查通过、写入时已经不是那个状态了」的时间差。
 */
public class MappingConfirmationRepository {

    private final DataSource dataSource;

    public MappingConfirmationRepository(DataSource dataSource) {
        if (dataSource == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未注入 DataSource：请配置环境变量 HOSP_DB_URL / HOSP_DB_USER / HOSP_DB_PASSWORD 后再登记映射确认");
        }
        this.dataSource = dataSource;
    }

    // ---------------------------------------------------------------- 建表

    public void initSchema() {
        String ddl = """
                CREATE TABLE IF NOT EXISTS mapping_confirmation (
                  view_name          VARCHAR(128) NOT NULL,
                  col_ordinal        INT          NOT NULL,
                  col_name           VARCHAR(256) NOT NULL,
                  idempotency_key    VARCHAR(64)  NOT NULL,
                  sample_fingerprint VARCHAR(64)  NOT NULL,
                  caliber_code       VARCHAR(64)  NOT NULL,
                  caliber_version    INT          NOT NULL,
                  status             VARCHAR(16)  NOT NULL,
                  confirmed_by       VARCHAR(64)  NOT NULL,
                  confirmed_at       TIMESTAMP    NOT NULL,
                  row_version        BIGINT       NOT NULL,
                  CONSTRAINT pk_mapping_confirmation PRIMARY KEY (view_name, col_ordinal, col_name)
                )
                """;
        String idx = "CREATE UNIQUE INDEX IF NOT EXISTS ux_mapping_confirmation_idem "
                + "ON mapping_confirmation (idempotency_key)";
        String idx2 = "CREATE INDEX IF NOT EXISTS idx_mapping_confirmation_caliber "
                + "ON mapping_confirmation (caliber_code, caliber_version)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute(idx);
            st.execute(idx2);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "映射确认表建表失败：%s", e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- 读

    private static final String SELECT_COLUMNS =
            "SELECT view_name, col_ordinal, col_name, idempotency_key, sample_fingerprint, "
                    + "caliber_code, caliber_version, confirmed_by, confirmed_at, row_version "
                    + "FROM mapping_confirmation WHERE ";

    /** 按幂等键查重投。查不到即非重投。 */
    public Optional<MappingConfirmation> findByIdempotencyKey(IdempotencyKey key) {
        if (key == null) {
            return Optional.empty();
        }
        return queryOne(SELECT_COLUMNS + "idempotency_key = ?", key.value());
    }

    /** 按报表列三元组查当前在册确认。查不到即这一列还没有人确认过。 */
    public Optional<MappingConfirmation> findByTriple(String viewName, int colOrdinal, String colName) {
        return queryOne(SELECT_COLUMNS + "view_name = ? AND col_ordinal = ? AND col_name = ?",
                viewName, Integer.toString(colOrdinal), colName);
    }

    /** 在册确认总数。验收「重复投递 3 次库里仍只有 1 条」用的就是这个数。 */
    public int countConfirmedRecords() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM mapping_confirmation");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "统计在册确认记录数失败：%s", e.getMessage(), e);
        }
    }

    /** 全量在册确认，按确认时间升序；供界面列当前态与自检使用。 */
    public List<MappingConfirmation> findAll() {
        String sql = "SELECT view_name, col_ordinal, col_name, idempotency_key, sample_fingerprint, "
                + "caliber_code, caliber_version, confirmed_by, confirmed_at, row_version "
                + "FROM mapping_confirmation ORDER BY confirmed_at, view_name, col_ordinal";
        List<MappingConfirmation> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(mapRow(rs));
            }
            return out;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "读取在册确认记录失败：%s", e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- 写

    /**
     * 插入一条确认。<b>插入成功与否由唯一索引判定</b>：撞了任一唯一约束就返回
     * {@code inserted=false} 并把库里现存的那条一并带出来，不抛异常——
     * 并发下「输」是正常结局，不是系统故障，抛给上层会让冲突方看到一句无信息量的报错。
     */
    public InsertOutcome insertIfAbsent(MappingConfirmation candidate) {
        String sql = "INSERT INTO mapping_confirmation (view_name, col_ordinal, col_name, idempotency_key, "
                + "sample_fingerprint, caliber_code, caliber_version, status, confirmed_by, confirmed_at, row_version) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?)";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, candidate.viewName());
            ps.setInt(2, candidate.colOrdinal());
            ps.setString(3, candidate.colName());
            ps.setString(4, candidate.idempotencyKey().value());
            ps.setString(5, candidate.sampleFingerprint());
            ps.setString(6, candidate.caliberCode());
            ps.setInt(7, candidate.caliberVersion());
            ps.setString(8, MappingConfirmation.STATUS);
            ps.setString(9, candidate.confirmedBy());
            ps.setTimestamp(10, Timestamp.from(candidate.confirmedAt()));
            ps.setLong(11, candidate.rowVersion());
            ps.executeUpdate();
            return InsertOutcome.inserted(candidate);
        } catch (SQLIntegrityConstraintViolationException e) {
            return resolveConflict(candidate);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "写入映射确认记录失败：%s", e.getMessage(), e);
        }
    }

    /**
     * 插入撞唯一约束之后，反查<b>究竟是撞了哪一道</b>：撞幂等键说明是同一次投递的重投，
     * 撞列三元组说明这一列已经有别人的在册确认。两种结局的处置完全不同，不能笼统当成一个失败。
     */
    private InsertOutcome resolveConflict(MappingConfirmation candidate) {
        Optional<MappingConfirmation> sameKey = findByIdempotencyKey(candidate.idempotencyKey());
        if (sameKey.isPresent()) {
            return InsertOutcome.rejected(sameKey.get(), true);
        }
        Optional<MappingConfirmation> sameTriple = findByTriple(
                candidate.viewName(), candidate.colOrdinal(), candidate.colName());
        if (sameTriple.isPresent()) {
            return InsertOutcome.rejected(sameTriple.get(), false);
        }
        // 撞了约束但两把键都查不到在册行：只可能是本事务刚被回滚（并发删除），
        // 报成不可用，让上层重试一次，而不是当成冲突糊弄过去。
        throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                "映射确认记录插入违反唯一约束但反查不到在册行，本次写入未生效，请重试");
    }

    /**
     * 乐观锁 CAS：只有当库里 {@code row_version} 仍等于 {@code expectedRowVersion} 时才顶替。
     *
     * <p>顶替<b>连同幂等键一起换</b>——新结论是新的一次投递，就该有新键。旧键没有单独留表，
     * 因此顶替后重投<b>旧</b>那次投递会重新插入成功；这是刻意的取舍：旧结论已被明确顶掉，
     * 让它重演一遍没有业务含义，而留一张历史表又要求给它单独定留存期。
     *
     * @return {@code true} 表示顶替成功；{@code false} 表示库里已被别人推进，先到者的结果保持不变
     */
    public boolean compareAndSet(MappingConfirmation next, long expectedRowVersion) {
        String sql = "UPDATE mapping_confirmation SET idempotency_key = ?, sample_fingerprint = ?, "
                + "caliber_code = ?, caliber_version = ?, confirmed_by = ?, confirmed_at = ?, "
                + "row_version = row_version + 1 "
                + "WHERE view_name = ? AND col_ordinal = ? AND col_name = ? AND row_version = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, next.idempotencyKey().value());
            ps.setString(2, next.sampleFingerprint());
            ps.setString(3, next.caliberCode());
            ps.setInt(4, next.caliberVersion());
            ps.setString(5, next.confirmedBy());
            ps.setTimestamp(6, Timestamp.from(next.confirmedAt()));
            ps.setString(7, next.viewName());
            ps.setInt(8, next.colOrdinal());
            ps.setString(9, next.colName());
            ps.setLong(10, expectedRowVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            // 行锁等不到（两个统计员真在同一毫秒点确认），对调用方而言和「CAS 没命中」是一件事：
            // 这条记录此刻归别人管，我的顶替不成立。按 SQLState 认这类错，不引 H2 的异常类，
            // 免得换库时整条确认路径跟着换 import。
            if (isContention(e)) {
                return false;
            }
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "映射确认记录 CAS 更新失败：%s", e.getMessage(), e);
        }
    }

    /** 是否「等锁等超时 / 事务被并发打断」这类争用型失败，而非真的连不上库。 */
    private static boolean isContention(SQLException e) {
        String state = e.getSQLState();
        if (state == null) {
            return false;
        }
        // 40001 序列化失败（各类库通用）；HYT00/HYT01 是 H2 的锁超时与死锁。
        return "40001".equals(state) || state.startsWith("HYT");
    }

    // ---------------------------------------------------------------- 内部

    private Optional<MappingConfirmation> queryOne(String sql, String... params) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "查询映射确认记录失败：%s", e.getMessage(), e);
        }
    }

    private static MappingConfirmation mapRow(ResultSet rs) throws SQLException {
        return new MappingConfirmation(
                new IdempotencyKey(rs.getString("idempotency_key")),
                rs.getString("view_name"),
                rs.getInt("col_ordinal"),
                rs.getString("col_name"),
                rs.getString("sample_fingerprint"),
                rs.getString("caliber_code"),
                rs.getInt("caliber_version"),
                rs.getString("confirmed_by"),
                rs.getTimestamp("confirmed_at").toInstant(),
                rs.getLong("row_version"));
    }

    /**
     * 一次插入尝试的结果。
     *
     * @param inserted         这次投递是否成为在册结论
     * @param existing         库里的在册记录（{@code inserted=true} 时就是本次写入的那条）
     * @param sameIdempotencyKey {@code existing} 是因<b>同一把幂等键</b>撞的（= 重投），
     *                          还是因<b>列三元组已有人在册</b>撞的（= 冲突）。两者处置不同，故须区分
     */
    public record InsertOutcome(boolean inserted, MappingConfirmation existing, boolean sameIdempotencyKey) {

        static InsertOutcome inserted(MappingConfirmation c) {
            return new InsertOutcome(true, c, true);
        }

        static InsertOutcome rejected(MappingConfirmation existing, boolean sameKey) {
            return new InsertOutcome(false, existing, sameKey);
        }
    }
}