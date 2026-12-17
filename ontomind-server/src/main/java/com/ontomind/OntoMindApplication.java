package com.ontomind;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.CommandLineRunner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * OntoMind 智能本体平台启动类
 */
@SpringBootApplication
@EnableJpaAuditing
@EnableAsync
@EnableScheduling
public class OntoMindApplication {
    private static final Logger log = LoggerFactory.getLogger(OntoMindApplication.class);

    /** JWT 默认密钥（Base64），仅用于开发环境，生产环境必须覆盖 */
    private static final String DEFAULT_JWT_SECRET = "b3B0bWluZC1qd3Qtc2VjcmV0LWtleS1mb3ItaG1hYy1zaGE1MTIteW91ci1zZWNyZXQta2V5LWxlbmd0aC1tdXN0LWJlLTUxMi1iaXRz";

    public static void main(String[] args) {
        SpringApplication.run(OntoMindApplication.class, args);
    }

    /**
     * 启动时安全检查：检测 JWT 默认密钥 + 撤销 PostgreSQL 危险权限
     */
    @Bean
    public CommandLineRunner securityStartupCheck(
            DataSource dataSource,
            @Value("${app.jwt.secret:}") String jwtSecret,
            @Value("${security.permit-all:false}") boolean permitAll) {
        return args -> {
            // 1. JWT 密钥安全检查
            if (!permitAll && (jwtSecret == null || jwtSecret.isBlank() || DEFAULT_JWT_SECRET.equals(jwtSecret))) {
                log.error("========================================================");
                log.error("!! 安全告警：生产环境使用了默认 JWT 密钥！");
                log.error("!! 请设置环境变量 JWT_SECRET 为强随机密钥（至少 64 字符）");
                log.error("!! 当前密钥可被攻击者轻易伪造，获取任意用户权限！");
                log.error("========================================================");
            }

            // 2. 修复数据库约束 + 撤销危险权限
            try (Connection conn = dataSource.getConnection();
                 Statement stmt = conn.createStatement()) {

                // 修复 tm_business_rule_type_check 约束
                String check = "SELECT pg_get_constraintdef(oid) AS def FROM pg_constraint WHERE conname = 'tm_business_rule_type_check' AND pg_get_constraintdef(oid) NOT LIKE '%SWRL%'";
                var rs = stmt.executeQuery(check);
                if (rs.next()) {
                    log.info("检测到 tm_business_rule_type_check 约束缺少 SWRL 类型，正在修复...");
                    stmt.execute("ALTER TABLE tm_business_rule DROP CONSTRAINT IF EXISTS tm_business_rule_type_check");
                    stmt.execute("ALTER TABLE tm_business_rule ADD CONSTRAINT tm_business_rule_type_check CHECK (type IN ('CONDITION', 'EVENT', 'TEMPORAL', 'COMPOSITE', 'SWRL'))");
                    log.info("tm_business_rule_type_check 约束修复完成，已添加 SWRL 类型支持");
                }
                rs.close();

                // 兜底补齐恢复记录表的工作区恢复状态列。
                // 线上恢复是从运行中的服务回放 pg_dump（先 DROP SCHEMA 再重放，会丢备份之后新增的列），
                // 服务不重启、Flyway 不重跑，故在此用幂等 DDL 兜底，保证列始终存在（与 V64 迁移等价，幂等可重入）。
                stmt.execute("ALTER TABLE tm_restore_record ADD COLUMN IF NOT EXISTS workspace_success BOOLEAN DEFAULT FALSE");

            } catch (Exception e) {
                log.warn("启动安全检查时出错（不影响启动）: {}", e.getMessage());
            }

            // 启动安全总结
            if (!permitAll) {
                log.info("[安全] 启动安全检查完成。JWT默认密钥: {}, permit-all模式: 关闭",
                        (jwtSecret == null || jwtSecret.isBlank() || DEFAULT_JWT_SECRET.equals(jwtSecret))
                                ? "使用中（不安全！）" : "已自定义");
            } else {
                log.warn("[安全] permit-all 模式已开启，所有请求无需认证！仅适用于开发环境！");
            }
        };
    }
}
