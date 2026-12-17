package com.ontomind.workshop.repository;

import com.ontomind.workshop.model.WorkshopApp;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Workshop App Repository
 */
@Repository
public interface WorkshopAppRepository extends JpaRepository<WorkshopApp, String> {

    /** 按名称模糊搜索 */
    List<WorkshopApp> findByNameContainingIgnoreCase(String name);

    /** 按状态查找 */
    List<WorkshopApp> findByStatus(WorkshopApp.AppStatus status);

    /** 按发布短链查找 */
    Optional<WorkshopApp> findByPublishedSlug(String slug);

    /** 按关联本体实例查找 */
    List<WorkshopApp> findByOntologyModelId(String ontologyModelId);

    /** 搜索（名称或描述匹配），分页 */
    @Query("SELECT a FROM WorkshopApp a WHERE " +
           "LOWER(a.name) LIKE LOWER(CONCAT('%', :keyword, '%')) OR " +
           "LOWER(a.description) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
           "ORDER BY a.updatedAt DESC")
    List<WorkshopApp> search(@Param("keyword") String keyword);
}
