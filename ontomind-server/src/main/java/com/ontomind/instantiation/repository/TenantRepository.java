package com.ontomind.instantiation.repository;

import com.ontomind.instantiation.model.Tenant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface TenantRepository extends JpaRepository<Tenant, String> {
    Optional<Tenant> findByName(String name);
    boolean existsByName(String name);

    /** IAM：删除组织前校验该组织下是否仍有租户。 */
    List<Tenant> findByOrganizationId(String organizationId);

    /**
     * 种子补建（幂等）：同上，{@code id} 是 {@code @GeneratedValue(UUID)} 且由调用方指定，
     * 只能走原生 INSERT；{@code save} 会按 detached 做 merge/UPDATE 并抛
     * {@code StaleObjectStateException}。name 唯一冲突由调用方先给历史同名租户改名解决。
     */
    @Modifying
    @Transactional
    @Query(value = "INSERT INTO tm_tenant "
            + "(id, name, description, organization_id, created_at, updated_at) "
            + "VALUES (:id, :name, :description, :organizationId, :ts, :ts) "
            + "ON CONFLICT (id) DO NOTHING", nativeQuery = true)
    int insertSeedIfAbsent(@Param("id") String id,
                           @Param("name") String name,
                           @Param("description") String description,
                           @Param("organizationId") String organizationId,
                           @Param("ts") java.time.LocalDateTime ts);
}
