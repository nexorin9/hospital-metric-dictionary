package com.hospital.metricdict.caliber;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * 极简 JDBC DataSource：每次取连接都从 {@link DriverManager} 走驱动。
 *
 * <p>只承担一件事——让仓储层拿到连接。连接串、账号、口令全部由调用方注入，
 * 生产值来自环境变量（{@code DB_URL} / {@code DB_USER} / {@code DB_PASSWORD}），
 * 这里既不内置默认库，也不缓存任何凭据。
 */
public final class DriverManagerDataSource implements DataSource {

    private final String url;
    private final Properties info = new Properties();

    public DriverManagerDataSource(String url, String user, String password) {
        if (url == null || url.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未配置数据库连接串：请设置环境变量 DB_URL（或显式传入 url）后再启动院内口径字典");
        }
        this.url = url;
        if (user != null) {
            info.setProperty("user", user);
        }
        if (password != null) {
            info.setProperty("password", password);
        }
    }

    @Override
    public Connection getConnection() throws SQLException {
        return DriverManager.getConnection(url, info);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", username);
        p.setProperty("password", password);
        return DriverManager.getConnection(url, p);
    }

    @Override
    public PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
        // 不使用 JDBC 日志输出：运行日志统一走应用日志，避免凭据被写进日志文件
    }

    @Override
    public void setLoginTimeout(int seconds) {
        // 登录超时由驱动自身参数（HOSP_DB_LOGIN_TIMEOUT）控制
    }

    @Override
    public int getLoginTimeout() {
        return 0;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("不是 " + iface.getName() + " 的包装");
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
