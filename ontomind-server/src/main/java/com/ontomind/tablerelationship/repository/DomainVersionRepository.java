package com.ontomind.tablerelationship.repository;

import com.ontomind.tablerelationship.model.DomainVersion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface DomainVersionRepository extends JpaRepository<DomainVersion, String> {

    List<DomainVersion> findByDomainIdOrderByVersionNumberDesc(String domainId);

    Optional<DomainVersion> findByDomainIdAndVersionNumber(String domainId, Integer versionNumber);

    Optional<DomainVersion> findTopByDomainIdOrderByVersionNumberDesc(String domainId);
}
