package com.ontomind.tablerelationship.repository;

import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface TableRelationshipRepository extends JpaRepository<TableRelationship, String> {

    Page<TableRelationship> findByDomainId(String domainId, Pageable pageable);

    Page<TableRelationship> findByDomainIdAndDiscoveryMethod(String domainId, DiscoveryMethod method, Pageable pageable);

    Page<TableRelationship> findByDomainIdAndConfidenceGreaterThanEqual(String domainId, Double minConfidence, Pageable pageable);

    List<TableRelationship> findByDomainId(String domainId);

    List<TableRelationship> findByVersionId(String versionId);

    void deleteByDomainId(String domainId);
}
