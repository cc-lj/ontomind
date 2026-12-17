package com.ontomind.tablerelationship.repository;

import com.ontomind.tablerelationship.model.BusinessDomain;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface BusinessDomainRepository extends JpaRepository<BusinessDomain, String> {

    Page<BusinessDomain> findByTenantIdAndNameContainingIgnoreCase(String tenantId, String keyword, Pageable pageable);

    List<BusinessDomain> findByTenantId(String tenantId);
}
