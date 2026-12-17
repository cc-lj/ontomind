package com.ontomind.instantiation.bootstrap;

import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.instantiation.repository.TenantRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动自愈：确保系统默认租户（id=default）与默认本体实例（id=default）始终存在。
 *
 * <p>「default」是流水线前端的兜底默认值。若默认实例被误删，任何 resultInfo.instanceId='default'
 * 的任务都会在列表渲染 / {@code OrphanedTaskCleanupRunner} 里被判为孤儿 → 实例化成功却显示「已回滚」。
 * 本 Runner 幂等补建这两条种子记录，从根上消除该误判。</p>
 *
 * <p>注意：仅补 DB 记录，不触发 TDB2 建库（default 租户的 dataset 由 {@code Tdb2TenantManager}
 * 按需懒加载）；且 {@link Order}{@code (0)} 保证先于 {@link OrphanedTaskCleanupRunner} 执行，
 * 避免孤儿清理在种子补齐前误杀仍指向 default 实例的任务。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(0)
public class DefaultTenantInstanceBootstrap implements CommandLineRunner {

    private static final String DEFAULT_TENANT_ID = "default";
    private static final String DEFAULT_INSTANCE_ID = "default";
    private static final String DEFAULT_INSTANCE_GRAPH_URI = "http://ontomind.com/instance/default";

    /** 默认租户规范名（与 V166 迁移一致，name 有唯一约束）。 */
    private static final String DEFAULT_TENANT_NAME = "默认租户";
    /** 历史同名租户让位后的名字（只改名，不动 id，避免破坏其数据源/实例/TDB2 目录引用）。 */
    private static final String LEGACY_TENANT_NAME = "默认租户(历史)";

    private final TenantRepository tenantRepository;
    private final OntologyInstanceRepository instanceRepository;

    @Override
    public void run(String... args) {
        try {
            if (!tenantRepository.existsById(DEFAULT_TENANT_ID)) {
                // name 有唯一约束：库内已存在同名「默认租户」但 id 不同（历史人工创建/备份恢复）时，
                // 直接插会 DataIntegrityViolation 被外层 catch 吞掉 → default 租户永久缺失 →
                // PDP 租户→组织祖先链断裂 → 非管理员「无授权」。
                // 处理与 V166 一致：先把历史同名租户改名让位（只改名、不动 id），再用规范名补建。
                tenantRepository.findByName(DEFAULT_TENANT_NAME)
                        .filter(t -> !DEFAULT_TENANT_ID.equals(t.getId()))
                        .ifPresent(legacy -> {
                            String idSuffix = legacy.getId() != null && legacy.getId().length() > 8
                                    ? legacy.getId().substring(0, 8) : legacy.getId();
                            String legacyName = tenantRepository.existsByName(LEGACY_TENANT_NAME)
                                    ? LEGACY_TENANT_NAME + "-" + idSuffix
                                    : LEGACY_TENANT_NAME;
                            legacy.setName(legacyName);
                            tenantRepository.save(legacy);
                            log.info("[默认租户种子] 历史同名租户 id={} 已改名 {} 让位", legacy.getId(), legacyName);
                        });
                // 必须走原生 INSERT：Tenant.id 是 @GeneratedValue(UUID) 且这里手工指定，
                // save() 会按 detached 走 merge → UPDATE 0 行 → StaleObjectStateException。
                int inserted = tenantRepository.insertSeedIfAbsent(
                        DEFAULT_TENANT_ID, DEFAULT_TENANT_NAME, "系统默认租户", "default-org",
                        java.time.LocalDateTime.now());
                if (inserted > 0) {
                    log.info("[默认租户种子] 已补建 default 租户");
                }
            } else {
                // 兼容旧兜底名「默认租户(default)」：default 行已存在但名字是兜底名时恢复规范名
                // （仅在规范名未被占用时，避免撞 unique(name)）。与 V166 第 3 步同口径。
                String fallbackName = DEFAULT_TENANT_NAME + "(default)";
                tenantRepository.findById(DEFAULT_TENANT_ID)
                        .filter(t -> fallbackName.equals(t.getName()))
                        .filter(t -> !tenantRepository.existsByName(DEFAULT_TENANT_NAME))
                        .ifPresent(t -> {
                            t.setName(DEFAULT_TENANT_NAME);
                            tenantRepository.save(t);
                            log.info("[默认租户种子] 默认租户名称已由 {} 恢复为 {}", fallbackName, DEFAULT_TENANT_NAME);
                        });
            }
            if (!instanceRepository.existsById(DEFAULT_INSTANCE_ID)) {
                // 同上：OntologyInstance.id 是 @GeneratedValue(UUID)，手工指定 id 时 save()
                // 会 merge 成 UPDATE，行不存在直接抛 StaleObjectStateException —— 这正是
                // 「启动自愈永远补不回 default 实例」的原因（日志：初始化失败，Row was updated
                // or deleted by another transaction: OntologyInstance#default）。
                int inserted = instanceRepository.insertSeedIfAbsent(
                        DEFAULT_INSTANCE_ID, DEFAULT_TENANT_ID, "默认实例",
                        DEFAULT_INSTANCE_GRAPH_URI, "系统默认本体实例",
                        java.time.LocalDateTime.now());
                if (inserted > 0) {
                    log.info("[默认实例种子] 已补建 default 实例");
                }
            }
        } catch (Exception e) {
            // 种子补建失败不阻断启动：下次启动重试（幂等）。这是 IAM 授权链的关键种子，
            // 升级为 ERROR 并带堆栈，避免"静默缺失、只报无授权"难以定位。
            log.error("[默认租户种子] 初始化失败，将在下次启动重试", e);
        }
    }
}
