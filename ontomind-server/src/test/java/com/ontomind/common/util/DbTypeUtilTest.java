package com.ontomind.common.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DbTypeUtil / JdbcConnectionUtil 方言归一化与驱动解析单元测试。
 */
class DbTypeUtilTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void normalizeOceanBaseModes() {
        assertEquals("oceanbase", DbTypeUtil.normalizeDbType("oceanbase", "mysql"));
        assertEquals("oceanbase", DbTypeUtil.normalizeDbType("oceanbase", null));
        assertEquals("oceanbase-oracle", DbTypeUtil.normalizeDbType("oceanbase", "oracle"));
        assertEquals("oceanbase-oracle", DbTypeUtil.normalizeDbType("oceanbase", "Oracle_Mode"));
        assertEquals("oceanbase-oracle", DbTypeUtil.normalizeDbType("oceanbase-oracle", ""));
        assertEquals("starrocks", DbTypeUtil.normalizeDbType("StarRocks", null));
        assertEquals("", DbTypeUtil.normalizeDbType("", "oracle"));
    }

    @Test
    void resolveDbTypeFromJsonConfig() throws Exception {
        assertEquals("oceanbase",
                DbTypeUtil.resolveDbType(objectMapper.readTree("{\"dbType\":\"oceanbase\"}"), ""));
        assertEquals("oceanbase-oracle",
                DbTypeUtil.resolveDbType(objectMapper.readTree(
                        "{\"dbType\":\"oceanbase\",\"oceanbaseMode\":\"oracle\"}"), ""));
        assertEquals("oceanbase-oracle",
                DbTypeUtil.resolveDbType(objectMapper.readTree(
                        "{\"dbType\":\"oceanbase\",\"compatMode\":\"oracle\"}"), ""));
        assertEquals("starrocks",
                DbTypeUtil.resolveDbType(objectMapper.readTree("{\"dbType\":\"starrocks\"}"), ""));
        // 缺失 dbType 时尊重调用方默认值（url-only 旧数据源不误判成 MySQL）
        assertEquals("", DbTypeUtil.resolveDbType(objectMapper.readTree("{}"), ""));
        assertEquals("mysql", DbTypeUtil.resolveDbType(objectMapper.readTree("{}")));
    }

    @Test
    void resolveDbTypeFromMapConfig() {
        assertEquals("starrocks", DbTypeUtil.resolveDbType(Map.of("dbType", "starrocks")));
        assertEquals("oceanbase-oracle",
                DbTypeUtil.resolveDbType(Map.of("dbType", "oceanbase", "oceanbaseMode", "oracle")));
        assertEquals("oceanbase", DbTypeUtil.resolveDbType(Map.of("dbType", "oceanbase")));
    }

    @Test
    void dialectClassification() {
        assertTrue(DbTypeUtil.isOracleLike("oracle"));
        assertTrue(DbTypeUtil.isOracleLike("dameng"));
        assertTrue(DbTypeUtil.isOracleLike("dm"));
        assertTrue(DbTypeUtil.isOracleLike("oceanbase-oracle"));
        assertFalse(DbTypeUtil.isOracleLike("oceanbase"));
        assertFalse(DbTypeUtil.isOracleLike("starrocks"));

        assertTrue(DbTypeUtil.usesDoubleQuote("oceanbase-oracle"));
        assertFalse(DbTypeUtil.usesDoubleQuote("oceanbase"));
        assertFalse(DbTypeUtil.usesDoubleQuote("starrocks"));

        assertTrue(DbTypeUtil.isInformationSchemaDialect("doris"));
        assertTrue(DbTypeUtil.isInformationSchemaDialect("starrocks"));
        assertTrue(DbTypeUtil.isInformationSchemaDialect("oceanbase"));
        assertFalse(DbTypeUtil.isInformationSchemaDialect("oceanbase-oracle"));

        assertEquals(9030, DbTypeUtil.defaultPort("starrocks"));
        assertEquals(2881, DbTypeUtil.defaultPort("oceanbase"));
        assertEquals(2881, DbTypeUtil.defaultPort("oceanbase-oracle"));
        assertEquals(3306, DbTypeUtil.defaultPort("mysql"));
    }

    @Test
    void systemSchemasFiltered() {
        assertTrue(DbTypeUtil.isSystemSchema("starrocks", "information_schema"));
        assertTrue(DbTypeUtil.isSystemSchema("starrocks", "_statistics_"));
        assertTrue(DbTypeUtil.isSystemSchema("oceanbase", "oceanbase"));
        assertTrue(DbTypeUtil.isSystemSchema("mysql", "mysql"));
        assertFalse(DbTypeUtil.isSystemSchema("mysql", "analytics"));
    }

    @Test
    void jdbcDriverResolution() {
        assertEquals("com.mysql.cj.jdbc.Driver", JdbcConnectionUtil.resolveDriverClass("jdbc:mysql://h:3306/db"));
        assertEquals("com.mysql.cj.jdbc.Driver", JdbcConnectionUtil.resolveDriverClass("jdbc:starrocks://h:9030/db"));
        assertEquals("com.oceanbase.jdbc.Driver", JdbcConnectionUtil.resolveDriverClass("jdbc:oceanbase://h:2881/db"));
        assertEquals("jdbc:mysql://h:9030/db",
                JdbcConnectionUtil.normalizeUrl("jdbc:starrocks://h:9030/db"));
        assertEquals("jdbc:oceanbase://h:2881/db",
                JdbcConnectionUtil.normalizeUrl("jdbc:oceanbase://h:2881/db"));
    }
}
