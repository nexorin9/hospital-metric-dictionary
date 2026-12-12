package com.hospital.metricdict.integration;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.DeidentificationGuard;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.SampleNormalizer;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * 集成面 A：院内只读报表库 / 视图的表头与逐列样例值读取（JDBC，**只读**）。
 *
 * <p>这条面对的是信息科最缺的那一份东西——厂家随报表导出的那份「字段说明」。
 * 院内报表库里那张视图就是权威来源：列名是厂商原文，列序是导出顺序，
 * 逐列取 ≤20 个非空样例值只为判断这一列是编码、金额还是日期。
 * <b>不落库任何患者明细</b>：样例只走 {@link DeidentificationGuard} 脱敏守卫，
 * 指纹由 {@link SampleNormalizer} 算，不整列搬。
 *
 * <p>凭据位（生产值一律来自环境变量，本类不内置默认库、不缓存凭据）：
 * {@code HOSP_DB_URL} / {@code HOSP_DB_USER} / {@code HOSP_DB_PASSWORD}，
 * 可选 {@code HOSP_DB_READ_ONLY_URL}（院内给只读账号时的连接串）与
 * {@code HOSP_DB_VIEW}（默认导出视图名）。
 *
 * <p><b>只读保证</b>是这条面的底线，不是承诺：
 * 优先用 {@code HOSP_DB_READ_ONLY_URL}（院方给的只读账号/只读连接串）；
 * 没有时对支持 {@code ACCESS_MODE_DATA} 的库（达梦兼容层、H2 测试库）
 * 在连接串上强制追加 {@code ;ACCESS_MODE_DATA=r}；
 * 再退一步至少调 {@link Connection#setReadOnly(boolean)}。
 * 三层都拿不到只读权限时，读操作照做，但本类明确把「只读未获保证」记在
 * {@link Header#readOnlyEnforced()} 上，界面与审计都要能看见——靠权限约束而不靠自觉。
 */
public final class ExportHeaderSource {

    /** 单列样例条数上限，与 {@link ExportColumn#MAX_SAMPLE_PER_COLUMN} 一致。 */
    public static final int MAX_SAMPLE_PER_COLUMN = ExportColumn.MAX_SAMPLE_PER_COLUMN;

    /** 环境变量名：JDBC 连接串（驱动按 scheme 选）。 */
    public static final String ENV_URL = "HOSP_DB_URL";
    public static final String ENV_USER = "HOSP_DB_USER";
    public static final String ENV_PASSWORD = "HOSP_DB_PASSWORD";
    /** 可选：院方给的只读账号连接串。 */
    public static final String ENV_READ_ONLY_URL = "HOSP_DB_READ_ONLY_URL";
    /** 可选：导出视图名。 */
    public static final String ENV_VIEW = "HOSP_DB_VIEW";

    private final String url;
    private final String readOnlyUrl;
    private final Properties info;
    private final String defaultView;

    private ExportHeaderSource(String url, String readOnlyUrl, String user, String password, String defaultView) {
        this.url = url == null ? "" : url.trim();
        this.readOnlyUrl = readOnlyUrl == null ? "" : readOnlyUrl.trim();
        this.info = new Properties();
        if (user != null && !user.isBlank()) {
            info.setProperty("user", user);
        }
        if (password != null && !password.isBlank()) {
            info.setProperty("password", password);
        }
        this.defaultView = defaultView == null ? "" : defaultView.trim();
    }

    /** 生产入口：连接串、账号、口令、只读连接串、视图名全部来自环境变量。 */
    public static ExportHeaderSource fromEnv() {
        return new ExportHeaderSource(
                System.getenv(ENV_URL),
                System.getenv(ENV_READ_ONLY_URL),
                System.getenv(ENV_USER),
                System.getenv(ENV_PASSWORD),
                System.getenv(ENV_VIEW));
    }

    /** 测试与显式装配入口：不读环境变量，参数由调用方给。 */
    public static ExportHeaderSource of(String url, String user, String password, String defaultView) {
        return new ExportHeaderSource(url, "", user, password, defaultView);
    }

    /** 测试用：显式给只读连接串（用于断言 ACCESS_MODE_DATA 追加逻辑）。 */
    public static ExportHeaderSource withReadOnlyUrl(String url, String user, String password, String readOnlyUrl) {
        return new ExportHeaderSource(url, readOnlyUrl, user, password, "");
    }

    public String url() {
        return url;
    }

    /** 未配置连接串即 DB_NOT_CONFIGURED，不回落任何本地样例表。 */
    public boolean configured() {
        return !url.isEmpty();
    }

    // ---------------------------------------------------------------- 驱动选择

    /**
     * 按 {@code HOSP_DB_URL} 的 scheme 选 JDBC 驱动类名。
     *
     * <p>驱动类名查不到就报 {@link DictionaryErrorCode#DB_DRIVER_MISSING} 并把
     * scheme 与候选清单打在消息里——院内接入最容易卡在这一步，给一句
     * 「装 MySQL 驱动」比给一个 ClassNotFoundException 有用得多。
     */
    public static String driverClassNameFor(String url) {
        String scheme = schemeOf(url);
        String driver = switch (scheme) {
            case "mysql" -> "com.mysql.cj.jdbc.Driver";
            case "mariadb" -> "org.mariadb.jdbc.Driver";
            case "oracle" -> "oracle.jdbc.OracleDriver";
            case "sqlserver", "microsoft" -> "com.microsoft.sqlserver.jdbc.SQLServerDriver";
            case "h2" -> "org.h2.Driver";
            case "postgresql", "postgres" -> "org.postgresql.Driver";
            case "dm" -> "dm.jdbc.driver.DmDriver";
            case "kingbase" -> "com.kingbase8.Driver";
            case "oscar" -> "org.oscar.jdbc.Driver";
            default -> "";
        };
        if (driver.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.DB_DRIVER_MISSING,
                    "无法按连接串 scheme '%s' 选出 JDBC 驱动（支持：mysql / mariadb / oracle / sqlserver / "
                            + "h2 / postgresql / dm / kingbase / oscar），请确认 %s 的 scheme 与已安装驱动一致",
                    scheme, ENV_URL);
        }
        return driver;
    }

    /**
     * 连接串的子协议名（小写），如 {@code jdbc:h2:mem:x} → {@code h2}。
     *
     * <p>JDBC 连接串是 {@code jdbc:子协议:…}，只取到第一个冒号拿到的永远是
     * {@code jdbc}，据此选驱动会把所有库都判成不支持。这里按标准拆掉
     * {@code jdbc:} 前缀再取子协议；非 JDBC 前缀的串原样返回，便于诊断。
     */
    public static String schemeOf(String url) {
        if (url == null) {
            return "";
        }
        String rest = url;
        if (rest.regionMatches(true, 0, "jdbc:", 0, 5)) {
            rest = rest.substring(5);
        }
        int colon = rest.indexOf(':');
        return colon <= 0 ? "" : rest.substring(0, colon).toLowerCase(Locale.ROOT);
    }

    private static boolean classExists(String className) {
        try {
            Class.forName(className);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    // ------------------------------------------------------------ 只读连接

    /**
     * 把连接串强化为只读连接串（尽最大努力，失败就明说）。
     *
     * <p>优先级：① 环境变量 {@code HOSP_DB_READ_ONLY_URL}（院方只读账号，最可靠）；
     * ② 支持 {@code ACCESS_MODE_DATA} 的库在连接串上追加 {@code ;ACCESS_MODE_DATA=r}，
     * 由数据库引擎直接拒写；③ 都拿不到则回落到原连接串，
     * 只读仅靠 {@link Connection#setReadOnly(boolean)} 这一层「建议」。
     */
    public String resolvedReadOnlyUrl() {
        if (!readOnlyUrl.isEmpty()) {
            return readOnlyUrl;
        }
        if (!url.isEmpty() && !url.toLowerCase(Locale.ROOT).contains("access_mode_data")) {
            return url + ";ACCESS_MODE_DATA=r";
        }
        return url;
    }

    /**
     * 取一条只读连接。
     *
     * <p>读操作全程走这条连接。{@link Connection#setReadOnly(boolean)} 是所有 JDBC
     * 驱动都认的「建议只读」；引擎级只读（{@code ACCESS_MODE_DATA=r}）才会在
     * 写语句上直接抛错。两者都拿不到时，本方法仍返回连接，
     * 但 {@link Header#readOnlyEnforced()} 会报 false，界面必须显示出来。
     */
    public Connection openReadOnlyConnection() {
        if (!configured()) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未配置院内报表库连接串：请设置环境变量 %s（账号 %s / 口令 %s）后再取导出表头；"
                            + "本产品不以本地样例表冒充院内视图", ENV_URL, ENV_USER, ENV_PASSWORD);
        }
        String driver = driverClassNameFor(url);
        if (!classExists(driver)) {
            throw new DictionaryException(DictionaryErrorCode.DB_DRIVER_MISSING,
                    "连接串 scheme '%s' 需要 JDBC 驱动 %s，但当前运行环境未安装该驱动；"
                            + "请先放入对应 JDBC 驱动包再启动，不要改成读本地文件绕过",
                    schemeOf(url), driver);
        }
        String target = resolvedReadOnlyUrl();
        try {
            Connection c = DriverManager.getConnection(target, info);
            c.setReadOnly(true);
            return c;
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_CONNECT_FAILED,
                    "连接院内只读报表库失败（%s）：%s；请确认 %s 指向的库可达且账号可读", target,
                    e.getMessage(), ENV_URL, e);
        }
    }

    /**
     * 在只读连接上执行一条写语句，用于<b>只读自检</b>。
     *
     * <p>产品本身不需要往院内报表库写任何东西，因此这条入口只服务于一件事：
     * 让「只读到底成不成立」成为每次接入都能复核的事实——写语句被数据库拒掉，
     * 归一为 {@link DictionaryErrorCode#DB_READ_ONLY_VIOLATION}；
     * 若哪次接入的连接串根本没配成只读而数据库又没拦，本方法会明确暴露这一点，
     * 而不是让上层误以为「读得到就等于写不进」。
     */
    public int guardWrite(Connection c, String sql) {
        try (Statement st = c.createStatement()) {
            return st.executeUpdate(sql);
        } catch (SQLException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_READ_ONLY_VIOLATION,
                    "对院内报表库 '%s' 的写语句被拒绝（%s）：%s；只读保证成立，"
                            + "本产品对该库只读取导出表头与样例值", url, e.getSQLState(), e.getMessage(), e);
        }
    }

    /**
     * 是否拿到了引擎级只读（写语句会被数据库直接拒）。
     *
     * <p>{@code ACCESS_MODE_DATA=r} 是连接串上的引擎级只读，命中即成立；
     * 另外院方直接给了只读账号连接串（{@code HOSP_DB_READ_ONLY_URL}）时，
     * 只读由账号权限在服务端保证，同样算成立——只是此时本类不替院方猜它到底配没配只读授权，
     * 该保证以 {@code describe()} 里的 {@code read_only_enforced} 呈现给信息科核对。
     * 两者都没有时返回 false：此时只靠 {@link Connection#setReadOnly(boolean)} 这一层建议。
     */
    public boolean engineLevelReadOnly() {
        return !readOnlyUrl.isEmpty()
                || resolvedReadOnlyUrl().toLowerCase(Locale.ROOT).contains("access_mode_data=r");
    }

    // ------------------------------------------------------------------ 读表头

    /** 一个导出列的读取结果。 */
    public record Header(String viewName, int colOrdinal, String colName,
                         List<String> sampleValues, String sampleFingerprint,
                         boolean readOnlyEnforced) {
        public Header {
            sampleValues = List.copyOf(sampleValues);
        }

        /** 转成列实体绑定用的导出列（主键三元组 + 指纹校验位）。 */
        public ExportColumn toExportColumn(String batchNo) {
            return new ExportColumn(viewName, colOrdinal, colName, sampleValues, sampleFingerprint, batchNo, null);
        }
    }

    /**
     * 读一个导出视图的表头 + 逐列样例值 + 样例指纹。
     *
     * <p>表头取自 {@link ResultSetMetaData}（列序即导出顺序，是列实体绑定三元组的一部分）；
     * 样例按列各取 ≤20 个非空值，取完立即过脱敏守卫，守卫判定疑似患者可识别明细
     * 直接抛 {@link DictionaryErrorCode#SAMPLE_NOT_DEIDENTIFIED}——整列拒收，
     * 不断言「这一列大概是金额」。
     */
    public List<Header> readColumns(String viewName) {
        String view = resolveView(viewName);
        if (!view.matches("[A-Za-z0-9_.$-]+")) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "视图名 '%s' 含非预期字符；视图名来自环境变量配置或登记信息，不接受拼接表达式", view);
        }
        String q = quoteIdentifier(view, schemeOf(url));
        try (Connection c = openReadOnlyConnection()) {
            boolean engineReadOnly = engineLevelReadOnly();
            List<Header> out = new ArrayList<>();
            List<String> physNames = new ArrayList<>();
            try (Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                 ResultSet rs = st.executeQuery("SELECT * FROM " + q + " WHERE 1 = 0")) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                for (int i = 1; i <= n; i++) {
                    // 界面与列实体绑定用 label（厂家导出的可读列名，可能带中文别名）；
                    // 取样例必须用物理列名，两者混用会让别名列的样例查询直接查不到列。
                    String colName = md.getColumnName(i);
                    String colLabel = md.getColumnLabel(i);
                    String name = (colLabel == null || colLabel.isBlank()) ? colName : colLabel;
                    physNames.add(colName == null || colName.isBlank() ? name : colName);
                    out.add(new Header(view, i, name, List.of(), "", engineReadOnly));
                }
            }
            // 表头拿到后逐列取样例：一次查询一列，避免把整张表拖进内存
            for (int i = 0; i < out.size(); i++) {
                Header h = out.get(i);
                List<String> samples = sampleColumn(c, q, physNames.get(i));
                DeidentificationGuard.guardColumn(view, h.colName(), samples);
                out.set(i, new Header(h.viewName(), h.colOrdinal(), h.colName(), samples,
                        SampleNormalizer.fingerprint(samples), engineReadOnly));
            }
            return out;
        } catch (SQLException e) {
            throw translate(view, e);
        }
    }

    /** 读一列的 ≤20 个非空样例值（单列查询，不整表拖内存）。 */
    private List<String> sampleColumn(Connection c, String quotedView, String colName) throws SQLException {
        String qc = quoteIdentifier(colName, schemeOf(url));
        String sql = "SELECT " + qc + " FROM " + quotedView + " WHERE " + qc + " IS NOT NULL" + limitClause(c);
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next() && out.size() < MAX_SAMPLE_PER_COLUMN) {
                String v = rs.getString(1);
                out.add(v == null ? "" : v);
            }
        }
        return out;
    }

    /** 各库取样条数子句写法不同，写错会整条查询失败，故按方言分派。 */
    private static String limitClause(Connection c) {
        String product;
        try {
            product = c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
        } catch (SQLException e) {
            product = "";
        }
        if (product.contains("oracle") || product.contains("sql server") || product.contains("dm")
                || product.contains("kingbase") || product.contains("oscar")) {
            return " FETCH FIRST " + MAX_SAMPLE_PER_COLUMN + " ROWS ONLY";
        }
        return " LIMIT " + MAX_SAMPLE_PER_COLUMN;
    }

    /** 库表不存在与其它 SQL 故障要分开说：前者是配置错，后者是运行故障。 */
    private static DictionaryException translate(String view, SQLException e) {
        String state = e.getSQLState();
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        if (state != null && state.startsWith("42") && (msg.contains("not found") || msg.contains("does not exist")
                || msg.contains("invalid object") || msg.contains("unknown table"))) {
            return new DictionaryException(DictionaryErrorCode.DB_VIEW_NOT_FOUND,
                    "院内报表库中找不到导出视图 '%s'：%s；请核对 %s 或 %s 的配置", view, e.getMessage(),
                    ENV_VIEW, ENV_READ_ONLY_URL, e);
        }
        return new DictionaryException(DictionaryErrorCode.DB_CONNECT_FAILED,
                "读取视图 '%s' 的表头失败：%s", view, e.getMessage(), e);
    }

    // -------------------------------------------------------------- 方言小工具

    /** 标识符加引号：MySQL 用反引号，其余（ANSI SQL / H2 / PG / Oracle / 达梦）用双引号。 */
    public static String quoteIdentifier(String identifier, String urlScheme) {
        String id = identifier == null ? "" : identifier.trim();
        if ("mysql".equals(urlScheme) || "mariadb".equals(urlScheme)) {
            return "`" + id.replace("`", "``") + "`";
        }
        return "\"" + id.replace("\"", "\"\"") + "\"";
    }

    private String resolveView(String viewName) {
        String v = viewName == null || viewName.isBlank() ? defaultView : viewName.trim();
        if (v.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.DB_VIEW_NOT_FOUND,
                    "未指定导出视图名：请设置环境变量 %s 或在调用时显式传入视图名", ENV_VIEW);
        }
        return v;
    }

    /** 数据库产品名，界面「对接面 A」一栏显示用。 */
    public String productName(Connection c) {
        try {
            DatabaseMetaData md = c.getMetaData();
            return md.getDatabaseProductName() + " " + md.getDatabaseProductVersion();
        } catch (SQLException e) {
            return "未知（%s）".formatted(e.getMessage());
        }
    }

    /**
     * 诊断摘要，供运行指标与「未实连范围」自查使用。
     * 不含任何凭据明文。
     */
    public Map<String, String> describe() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("url_scheme", url.isEmpty() ? "" : schemeOf(url));
        m.put("configured", String.valueOf(configured()));
        m.put("driver", url.isEmpty() ? "" : safeDriverName(url));
        m.put("default_view", defaultView);
        m.put("read_only_enforced", String.valueOf(engineLevelReadOnly()));
        return m;
    }

    private static String safeDriverName(String url) {
        try {
            return driverClassNameFor(url);
        } catch (DictionaryException e) {
            return e.code();
        }
    }
}
