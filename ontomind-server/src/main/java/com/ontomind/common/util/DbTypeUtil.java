package com.ontomind.common.util;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 数据库方言统一工具。
 *
 * <p>集中处理各服务重复的方言判断：dbType 归一化（含 OceanBase MySQL / Oracle 兼容模式）、
 * 标识符引用风格、默认端口、元数据走 information_schema 直查的方言集合、系统库过滤等。
 *
 * <p>OceanBase 兼容模式：配置 dbType=oceanbase 时，由 config.oceanbaseMode（兼容别名 compatMode）
 * 区分 mysql（默认）/ oracle；内部把 Oracle 模式归一化为 {@value #OCEANBASE_ORACLE}，
 * 使其复用 Oracle 方言的 ALL_* 数据字典、ROWNUM 分页与双引号标识符。
 */
public final class DbTypeUtil {

    public static final String OCEANBASE_MYSQL = "oceanbase";
    public static final String OCEANBASE_ORACLE = "oceanbase-oracle";
    public static final String STARROCKS = "starrocks";

    /** MySQL / OceanBase / StarRocks / Doris 系统库（未指定 database 时枚举全库需排除）。 */
    private static final Set<String> MYSQL_SYSTEM_SCHEMAS = Set.of(
            "information_schema", "performance_schema", "mysql", "sys",
            "oceanbase", "__recyclebin", "__internal_schema");

    private DbTypeUtil() {
    }

    /**
     * 归一化 dbType：小写去空白；OceanBase 按兼容模式归一化为 oceanbase / oceanbase-oracle。
     * 入参为空返回空串（调用方自行决定默认值，避免把 url-only 的旧数据源误判成 MySQL）。
     */
    public static String normalizeDbType(String rawDbType, String oceanbaseMode) {
        String raw = rawDbType == null ? "" : rawDbType.trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty()) {
            return "";
        }
        if (OCEANBASE_MYSQL.equals(raw) || "oceanbase-mysql".equals(raw) || OCEANBASE_ORACLE.equals(raw)) {
            String mode = oceanbaseMode == null ? "" : oceanbaseMode.trim().toLowerCase(Locale.ROOT);
            boolean oracleMode = OCEANBASE_ORACLE.equals(raw)
                    || "oracle".equals(mode) || "oracle_mode".equals(mode)
                    || "oracle-mode".equals(mode) || "oracle mode".equals(mode);
            return oracleMode ? OCEANBASE_ORACLE : OCEANBASE_MYSQL;
        }
        return raw;
    }

    /** 从 JSON 配置解析归一化后的 dbType；缺失时使用 defaultDbType。 */
    public static String resolveDbType(JsonNode config, String defaultDbType) {
        if (config == null) {
            return normalizeDbType(defaultDbType, null);
        }
        String raw = config.path("dbType").asText(defaultDbType == null ? "" : defaultDbType);
        String mode = config.path("oceanbaseMode").asText("");
        if (mode.isBlank()) {
            mode = config.path("compatMode").asText("");
        }
        if (mode.isBlank()) {
            mode = config.path("oceanbaseCompatibilityMode").asText("");
        }
        return normalizeDbType(raw, mode);
    }

    /** 从 JSON 配置解析归一化后的 dbType；缺失时按历史默认 mysql。 */
    public static String resolveDbType(JsonNode config) {
        return resolveDbType(config, "mysql");
    }

    /** 从 Map 形式配置（反序列化 configJson）解析归一化后的 dbType。 */
    public static String resolveDbType(Map<String, Object> config, String defaultDbType) {
        if (config == null) {
            return normalizeDbType(defaultDbType, null);
        }
        Object rawObj = config.get("dbType");
        String raw = rawObj == null ? defaultDbType : String.valueOf(rawObj);
        Object modeObj = config.get("oceanbaseMode");
        if (modeObj == null || String.valueOf(modeObj).isBlank()) {
            modeObj = config.get("compatMode");
        }
        if (modeObj == null || String.valueOf(modeObj).isBlank()) {
            modeObj = config.get("oceanbaseCompatibilityMode");
        }
        return normalizeDbType(raw, modeObj == null ? null : String.valueOf(modeObj));
    }

    public static String resolveDbType(Map<String, Object> config) {
        return resolveDbType(config, "mysql");
    }

    public static boolean isDoris(String dbType) {
        return "doris".equals(lower(dbType));
    }

    public static boolean isStarRocks(String dbType) {
        return STARROCKS.equals(lower(dbType));
    }

    public static boolean isOceanBaseMysql(String dbType) {
        return OCEANBASE_MYSQL.equals(lower(dbType));
    }

    public static boolean isOceanBaseOracle(String dbType) {
        return OCEANBASE_ORACLE.equals(lower(dbType));
    }

    public static boolean isOceanBase(String dbType) {
        String d = lower(dbType);
        return OCEANBASE_MYSQL.equals(d) || OCEANBASE_ORACLE.equals(d);
    }

    /**
     * Oracle 兼容方言（无 catalog、schema 即用户、ROWNUM 分页、双引号标识符）。
     * 包含 Oracle / 达梦 DM / OceanBase Oracle 模式。
     */
    public static boolean isOracleLike(String dbType) {
        String d = lower(dbType);
        return "oracle".equals(d) || "dameng".equals(d) || "dm".equals(d)
                || OCEANBASE_ORACLE.equals(d);
    }

    /** 标识符是否使用双引号（PG 系 / Oracle 兼容方言）；其余（MySQL 协议系）使用反引号。 */
    public static boolean usesDoubleQuote(String dbType) {
        String d = lower(dbType);
        return "postgresql".equals(d) || "postgres".equals(d)
                || "oracle".equals(d) || "gaussdb".equals(d) || "opengauss".equals(d)
                || "dameng".equals(d) || "dm".equals(d)
                || OCEANBASE_ORACLE.equals(d);
    }

    /**
     * 元数据走 information_schema 直查的 MySQL 协议方言：
     * Doris / StarRocks / OceanBase MySQL 模式（规避 DatabaseMetaData 通配符与主外键兼容问题）。
     */
    public static boolean isInformationSchemaDialect(String dbType) {
        String d = lower(dbType);
        return "doris".equals(d) || STARROCKS.equals(d) || OCEANBASE_MYSQL.equals(d);
    }

    /** 各数据库类型默认端口。 */
    public static int defaultPort(String dbType) {
        String d = lower(dbType);
        return switch (d) {
            case "postgresql", "postgres", "gaussdb", "opengauss" -> 5432;
            case "hive" -> 10000;
            case "doris", STARROCKS -> 9030;
            case "clickhouse" -> 8123;
            case "oracle" -> 1521;
            case "dameng", "dm" -> 5236;
            case OCEANBASE_MYSQL, OCEANBASE_ORACLE -> 2881;
            default -> 3306; // mysql
        };
    }

    /**
     * 是否 MySQL 协议系的系统库（information_schema / performance_schema / mysql / sys /
     * OceanBase 的 oceanbase 系统库 / StarRocks 的 _statistics_、audit 库等）。
     */
    public static boolean isSystemSchema(String dbType, String schema) {
        if (schema == null || schema.isBlank()) {
            return false;
        }
        String s = schema.trim().toLowerCase(Locale.ROOT);
        if (MYSQL_SYSTEM_SCHEMAS.contains(s)) {
            return true;
        }
        return s.startsWith("_statistics_") || s.startsWith("starrocks_audit_db");
    }

    private static String lower(String dbType) {
        return dbType == null ? "" : dbType.trim().toLowerCase(Locale.ROOT);
    }
}
