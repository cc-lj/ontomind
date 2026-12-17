package com.ontomind.common.util;

import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Properties;

/**
 * JDBC 连接工具：绕过 {@code DriverManager.getConnection} 的「把所有已注册驱动挨个问一遍」行为，
 * 按 URL 前缀直接定位对应驱动并调用其 {@code connect()}。
 *
 * <p>背景：{@code DriverManager.getConnection} 会遍历类路径上所有注册过的驱动（含通过
 * {@code META-INF/services/java.sql.Driver} 自动注册的华为 GaussDB 驱动），对每个驱动都调一次
 * {@code connect()}。GaussDB 驱动对非 {@code jdbc:gaussdb:} URL 会先打一行 WARN
 * "The URL ... is illegal to connect" 再 return null——对 {@code jdbc:mysql://}（Doris）等非 GaussDB
 * 源而言这是无害噪音，却会盖住真正连接失败的报错、误导排查。这里改为直接定位驱动并 connect，
 * 从源头不询问无关驱动；同时在连接失败时打印真实原因与中文定位提示，便于快速定位。
 */
@Slf4j
public final class JdbcConnectionUtil {

    private JdbcConnectionUtil() {
    }

    /** 按 URL 前缀解析驱动类名，与 DataSourceServiceImpl 的驱动映射保持一致。 */
    public static String resolveDriverClass(String url) {
        if (url == null || url.isEmpty()) {
            throw new IllegalArgumentException("JDBC URL 为空，无法推断驱动类型");
        }
        if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:starrocks:")) {
            // StarRocks 使用 MySQL 协议，官方推荐 MySQL Connector/J；jdbc:starrocks:// 统一归一化为 jdbc:mysql://
            return "com.mysql.cj.jdbc.Driver";
        }
        if (url.startsWith("jdbc:oceanbase:")) {
            // OceanBase Connector/J（com.oceanbase:oceanbase-client），同时支持 MySQL / Oracle 兼容模式
            return "com.oceanbase.jdbc.Driver";
        }
        if (url.startsWith("jdbc:postgresql:")) {
            return "org.postgresql.Driver";
        }
        if (url.startsWith("jdbc:hive2:")) {
            return "org.apache.hive.jdbc.HiveDriver";
        }
        if (url.startsWith("jdbc:clickhouse:") || url.startsWith("jdbc:ch:")) {
            return "com.clickhouse.jdbc.ClickHouseDriver";
        }
        if (url.startsWith("jdbc:dm:")) {
            return "dm.jdbc.driver.DmDriver";
        }
        if (url.startsWith("jdbc:gaussdb:")) {
            return "com.huawei.gaussdb.jdbc.Driver";
        }
        if (url.startsWith("jdbc:opengauss:")) {
            return "org.postgresql.Driver";
        }
        if (url.startsWith("jdbc:oracle:thin:")) {
            return "oracle.jdbc.OracleDriver";
        }
        throw new IllegalArgumentException("无法从 URL 推断 JDBC 驱动类型: " + maskPassword(url));
    }

    /**
     * 用 URL 对应的驱动直连数据库。连接失败时以 ERROR 打印真实原因与定位提示，再原样抛出异常，
     * 保证上游 catch 逻辑不变。
     */
    public static Connection connect(String url, String username, String password) throws SQLException {
        final String driverClass;
        try {
            driverClass = resolveDriverClass(url);
        } catch (IllegalArgumentException e) {
            throw new SQLException(e.getMessage(), e);
        }

        Properties props = new Properties();
        if (username != null) {
            props.setProperty("user", username);
        }
        if (password != null) {
            props.setProperty("password", password);
        }

        // StarRocks：MySQL 驱动不识别 jdbc:starrocks: 前缀，统一归一化为 jdbc:mysql://
        String connectUrl = normalizeUrl(url);

        try {
            Class<?> cls = Class.forName(driverClass);
            Driver driver = (Driver) cls.getDeclaredConstructor().newInstance();
            Connection conn = driver.connect(connectUrl, props);
            if (conn == null) {
                throw new SQLException("驱动 " + driverClass + " 不识别该 URL（connect 返回 null）: " + maskPassword(url));
            }
            return conn;
        } catch (SQLException e) {
            String hint = hintFor(e);
            log.error("JDBC 连接失败: url={}, driver={}, SQLState={}, 原因={}{}",
                    maskPassword(url), driverClass, e.getSQLState(), describeCause(e),
                    hint.isEmpty() ? "" : "。定位提示: " + hint);
            throw e;
        } catch (ReflectiveOperationException e) {
            throw new SQLException("JDBC 驱动实例化失败: " + driverClass + " - " + e.getMessage(), e);
        }
    }

    /** StarRocks 的 jdbc:starrocks:// 前缀归一化为 MySQL 驱动可识别的 jdbc:mysql://。 */
    public static String normalizeUrl(String url) {
        if (url != null && url.startsWith("jdbc:starrocks:")) {
            return "jdbc:mysql:" + url.substring("jdbc:starrocks:".length());
        }
        return url;
    }

    /** 常见连接错误 → 中文定位提示（沿 cause 链匹配，覆盖 MySQL "Communications link failure" 包裹的真实根因）。 */
    private static String hintFor(SQLException e) {
        StringBuilder sb = new StringBuilder();
        for (Throwable t = e; t != null && t != t.getCause() && sb.length() < 4096; t = t.getCause()) {
            if (t.getMessage() != null) {
                sb.append(' ').append(t.getMessage());
            }
        }
        String msg = sb.toString().toLowerCase();
        if (msg.contains("too many connections") || msg.contains("max_user_connections")) {
            return "数据库连接数达到上限：调大目标库的 max_connections/max_user_connections（或 Doris/StarRocks FE 连接上限），或降低并发任务、缩短连接占用时间";
        }
        if (msg.contains("read timed out") || msg.contains("connection reset")
                || (msg.contains("socket") && msg.contains("timeout"))) {
            return "读取超时或连接被重置：大表流式读取可能命中 socketTimeout 过短，或查询本身过慢，可调大 socketTimeout";
        }
        if (msg.contains("connection refused") || msg.contains("connect timed out")
                || msg.contains("connection timed out") || msg.contains("no route to host")
                || msg.contains("unknownhost")) {
            return "网络不通或数据库不可达：检查 IP/端口（如 Doris/StarRocks FE 9030、OceanBase 2881/OBProxy 2883）、服务是否存活、防火墙/安全组";
        }
        if (msg.contains("communications link failure")) {
            return "数据库连接中断（通信链路失败）：多为网络抖动、连接被中间设备/对端回收，或查询被超时掐断";
        }
        if (msg.contains("host is not allowed") || msg.contains("not allowed to connect")) {
            return "主机白名单未授权：需在目标库（Doris/StarRocks/MySQL/OceanBase）侧给当前服务器 IP 授权（GRANT/白名单）";
        }
        if (msg.contains("access denied") || msg.contains("unknown user")) {
            return "认证失败：检查用户名/密码（确认凭据是否已正确解密）";
        }
        if (msg.contains("unknown database") || msg.contains("unknown schema")) {
            return "库名不存在或拼写错误：检查 database 配置";
        }
        if (msg.contains("public key retrieval is not allowed")) {
            return "MySQL 8 公钥检索未允许：URL 需带 allowPublicKeyRetrieval=true";
        }
        return "";
    }

    /** 顶层消息 + 沿 cause 链的根因，用于日志避免 MySQL 包装异常掩盖真实原因。 */
    private static String describeCause(SQLException e) {
        String top = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        Throwable root = e;
        for (int depth = 0; root.getCause() != null && root.getCause() != root && depth < 10; depth++) {
            root = root.getCause();
        }
        if (root == e || root.getMessage() == null || root.getMessage().equals(top)) {
            return top;
        }
        return top + "（根因: " + root.getMessage() + "）";
    }

    /** 遮蔽可能内嵌在 URL 里的 user:pass@ 密码，避免日志泄漏凭据。 */
    private static String maskPassword(String url) {
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            return url;
        }
        int at = url.indexOf('@', schemeEnd + 3);
        if (at < 0) {
            return url;
        }
        int colon = url.lastIndexOf(':', at);
        if (colon > schemeEnd + 2) {
            return url.substring(0, colon + 1) + "***" + url.substring(at);
        }
        return url;
    }
}
