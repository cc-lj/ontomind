package com.ontomind.instantiation.repository;

import com.ontomind.instantiation.model.OntologyInstance;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface OntologyInstanceRepository extends JpaRepository<OntologyInstance, String> {
    List<OntologyInstance> findByTenantIdOrderByCreatedAtDesc(String tenantId);
    List<OntologyInstance> findByTenantId(String tenantId);
    boolean existsByTenantIdAndName(String tenantId, String name);
    boolean existsByOntologyId(String ontologyId);
    long countByOntologyId(String ontologyId);
    Optional<OntologyInstance> findByGraphUri(String graphUri);
    boolean existsByGraphUri(String graphUri);
    List<OntologyInstance> findByOntologyId(String ontologyId);

    /** 统计有实例的租户数（排除 default 系统租户） */
    @Query("SELECT COUNT(DISTINCT i.tenantId) FROM OntologyInstance i WHERE i.tenantId <> 'default'")
    long countDistinctTenantsExcludingDefault();

    /** 统计非 default 租户的实例总数 */
    @Query("SELECT COUNT(i) FROM OntologyInstance i WHERE i.tenantId <> 'default'")
    long countExcludingDefaultTenant();

    /**
     * 种子补建（幂等）：调用方指定 id，必须走原生 INSERT。
     * <p>{@code id} 上有 {@code @GeneratedValue(strategy = UUID)}，非 null id 的实体走
     * {@code JpaRepository.save} 会被判定为 detached → merge → UPDATE，行不存在时抛
     * {@code StaleObjectStateException}（启动自愈因此永远补不回 default 实例）。</p>
     */
    @Modifying
    @Transactional
    @Query(value = "INSERT INTO tm_ontology_instance "
            + "(id, tenant_id, name, graph_uri, description, created_at, updated_at) "
            + "VALUES (:id, :tenantId, :name, :graphUri, :description, :ts, :ts) "
            + "ON CONFLICT (id) DO NOTHING", nativeQuery = true)
    int insertSeedIfAbsent(@Param("id") String id,
                           @Param("tenantId") String tenantId,
                           @Param("name") String name,
                           @Param("graphUri") String graphUri,
                           @Param("description") String description,
                           @Param("ts") java.time.LocalDateTime ts);
}
