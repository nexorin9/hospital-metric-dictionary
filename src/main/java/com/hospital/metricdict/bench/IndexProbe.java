package com.hospital.metricdict.bench;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 用 H2 的 {@code EXPLAIN} 验证关键查询真的走上了预期索引。
 *
 * <p>只写「建了索引」不算数——索引存在但查询没走上，等于白建。这里把三条热路径
 * 的执行计划取出来，按索引名比对，命中与否原样写进基准报告。
 */
public final class IndexProbe {

    /**
     * 待验证的索引。
     *
     * @param indexName   字典里登记的索引名，报给人看的就是它
     * @param planTokens  执行计划里出现其中任意一个就算命中。主键用 SQL 里的约束名
     *                    未必被数据库采纳（H2 会报成 {@code PRIMARY_KEY_4}），所以允许
     *                    另给一个兜底标识，避免「明明走了主键、却判成没命中」。
     * @param statement   被验证的查询
     * @param expectation 这条索引服务的是哪条业务路径
     */
    public record Check(String indexName, List<String> planTokens, String statement, String expectation) {
        public Check {
            planTokens = List.copyOf(planTokens);
        }

        public Check(String indexName, String statement, String expectation) {
            this(indexName, List.of(indexName), statement, expectation);
        }
    }

    /**
     * 一条查询的实测结果。
     *
     * @param used         执行计划里是否出现了预期标识
     * @param matchedToken 实际命中的那个标识；未命中为 {@code null}
     */
    public record Hit(String indexName, String statement, boolean used, String matchedToken, String planLine) {
    }

    private IndexProbe() {
    }

    /**
     * 两条热路径对应的检查项：
     *
     * <ul>
     *   <li>{@code idx_caliber_status_updated} —— 按状态 + 更新时间查（待确认队列、废止清理）；</li>
     *   <li>{@code pk_caliber} —— 同时承担「按编码 + 版本查」（版本链、历史归档）与展开主路径
     *       候选集查询的 {@code ORDER BY caliber_code, version} 排序。</li>
     * </ul>
     *
     * <p>这里刻意不列 {@code idx_caliber_cv}：它与主键同列序，1 万条规模的实测执行计划里
     * 从来没出现过——留着既浪费存储又误导读报告的人以为那条路径有专属索引。
     */
    public static List<Check> checks() {
        return List.of(
                new Check("idx_caliber_status_updated",
                        "SELECT caliber_code, version, updated_at FROM caliber WHERE status = ? ORDER BY updated_at ASC LIMIT 20",
                        "待确认/废止队列按更新时间取用（status, updated_at）复合索引"),
                new Check("pk_caliber", List.of("PK_CALIBER", "PRIMARY_KEY"),
                        "SELECT caliber_code, version, status FROM caliber WHERE caliber_code = ? ORDER BY version ASC",
                        "版本链与归档查询走 (caliber_code, version) 主键"),
                new Check("pk_caliber", List.of("PK_CALIBER", "PRIMARY_KEY"),
                        "SELECT caliber_code, version, status, parent_code FROM caliber WHERE status <> ? ORDER BY caliber_code ASC, version ASC",
                        "展开主路径的全库候选集查询由主键 (caliber_code, version) 提供排序"));
    }

    /** 对每条检查项跑 EXPLAIN，返回是否命中预期索引。 */
    public static List<Hit> probe(DataSource dataSource) {
        List<Hit> hits = new ArrayList<>();
        for (Check check : checks()) {
            String plan = explain(dataSource, check.statement());
            String matched = matchToken(plan, check.planTokens());
            hits.add(new Hit(check.indexName(), check.statement(), matched != null, matched,
                    plan == null ? "（执行计划为空）" : firstPlanLine(plan)));
        }
        return hits;
    }

    /** 在执行计划里找第一个出现的预期标识；一个都没出现则返回 {@code null}。 */
    private static String matchToken(String plan, List<String> tokens) {
        if (plan == null) {
            return null;
        }
        String upper = plan.toUpperCase();
        for (String token : tokens) {
            if (upper.contains(token.toUpperCase())) {
                return token;
            }
        }
        return null;
    }

    /**
     * 取 {@code EXPLAIN} 的计划文本。
     *
     * <p>H2 把 {@code EXPLAIN} 当普通语句执行，计划文本从 {@code ResultSet} 第一行的
     * 第一列读；部分驱动把它落到第二列，所以两列都看一眼。
     */
    private static String explain(DataSource dataSource, String statement) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("EXPLAIN " + statement);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            for (int col = 1; col <= Math.min(rs.getMetaData().getColumnCount(), 2); col++) {
                String value = rs.getString(col);
                if (value != null && !value.isBlank() && !value.matches("\\d+")) {
                    return value;
                }
            }
            return rs.getString(1);
        } catch (SQLException e) {
            throw new IllegalStateException("取执行计划失败：" + e.getErrorCode(), e);
        }
    }

    /** 压成一行：索引验证报告里不宜贴整段计划树。 */
    private static String firstPlanLine(String plan) {
        return plan.replaceAll("\\s+", " ").trim();
    }
}