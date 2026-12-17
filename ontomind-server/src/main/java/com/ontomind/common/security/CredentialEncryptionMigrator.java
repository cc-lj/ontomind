package com.ontomind.common.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 存量明文凭据启动迁移：把落库里仍为明文的凭据列（无 {@code enc:v1:} 前缀）一次性原地加密。
 *
 * <p>在启动时（Flyway 建表之后）扫描凭据表，对未加密行用 {@link SecretCipher} 加密后回写。
 * 幂等：已加密行（前缀匹配）不会被再次处理，重复启动无副作用。业务层 {@link EncryptedAttributeConverter}
 * 也保留惰性加密兜底，故此迁移失败只告警、不阻断启动。</p>
 */
@Slf4j
@Component
public class CredentialEncryptionMigrator implements CommandLineRunner {

    /** {表名, 凭据列名}；id 列统一为 UUID 主键 */
    private static final String[][] TARGETS = {
            {"tm_datasource", "config_json"},
            {"tm_knowledge_base", "config_json"},
            {"tm_model_provider", "api_key"},
            {"tm_mcp_server", "headers_json"},
            {"tm_api_service_config", "auth_token"},
    };

    private final JdbcTemplate jdbcTemplate;

    public CredentialEncryptionMigrator(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(String... args) {
        for (String[] target : TARGETS) {
            migrateTable(target[0], target[1]);
        }
    }

    private void migrateTable(String table, String column) {
        try {
            String selectSql = "SELECT id, " + column + " FROM " + table
                    + " WHERE " + column + " IS NOT NULL AND " + column + " <> ''"
                    + " AND " + column + " NOT LIKE 'enc:v1:%'";
            List<String[]> rows = jdbcTemplate.query(selectSql,
                    (rs, rowNum) -> new String[]{rs.getString(1), rs.getString(2)});
            int migrated = 0;
            for (String[] row : rows) {
                String id = row[0];
                String plain = row[1];
                if (plain == null || plain.isEmpty() || SecretCipher.isEncrypted(plain)) {
                    continue;
                }
                String encrypted = SecretCipher.encrypt(plain);
                jdbcTemplate.update("UPDATE " + table + " SET " + column + " = ? WHERE id = ?", encrypted, id);
                migrated++;
            }
            if (migrated > 0) {
                log.info("[安全] 存量明文凭据加密完成: table={}, column={}, rows={}", table, column, migrated);
            }
        } catch (Exception e) {
            log.warn("[安全] 存量明文凭据加密跳过: table={}, column={}, reason={}",
                    table, column, e.getMessage());
        }
    }
}
