package com.ontomind.knowledgebase.repository;

import com.ontomind.knowledgebase.model.KnowledgeBase;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import org.springframework.data.jpa.repository.Query;

import java.util.List;

@Repository
public interface KnowledgeBaseRepository extends JpaRepository<KnowledgeBase, String> {

    List<KnowledgeBase> findByTenantIdAndCategory(String tenantId, KnowledgeBase.Category category);

    Page<KnowledgeBase> findByTenantId(String tenantId, Pageable pageable);

    Page<KnowledgeBase> findByTenantIdAndCategory(String tenantId, KnowledgeBase.Category category, Pageable pageable);

    long countByTenantIdAndCategory(String tenantId, KnowledgeBase.Category category);

    List<KnowledgeBase> findByCategory(KnowledgeBase.Category category);

    Page<KnowledgeBase> findByCategory(KnowledgeBase.Category category, Pageable pageable);

    long countByCategory(KnowledgeBase.Category category);

    @Query("SELECT COUNT(DISTINCT k.tenantId) FROM KnowledgeBase k")
    long countDistinctTenantIds();
}
