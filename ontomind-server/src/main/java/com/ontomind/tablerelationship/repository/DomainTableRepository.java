package com.ontomind.tablerelationship.repository;

import com.ontomind.tablerelationship.model.DomainTable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface DomainTableRepository extends JpaRepository<DomainTable, String> {

    List<DomainTable> findByDomainId(String domainId);

    void deleteByDomainId(String domainId);

    Optional<DomainTable> findByDomainIdAndDatasourceIdAndSchemaNameAndTableName(
            String domainId, String datasourceId, String schemaName, String tableName);
}
