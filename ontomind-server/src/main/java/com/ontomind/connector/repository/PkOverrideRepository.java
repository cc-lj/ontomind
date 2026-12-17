package com.ontomind.connector.repository;

import com.ontomind.connector.model.PkOverride;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 手工主键覆盖 Repository
 */
@Repository
public interface PkOverrideRepository extends JpaRepository<PkOverride, String> {

    List<PkOverride> findByDatasourceId(String datasourceId);

    Optional<PkOverride> findByDatasourceIdAndSchemaNameAndTableName(String datasourceId, String schemaName, String tableName);

    long deleteByDatasourceIdAndSchemaNameAndTableName(String datasourceId, String schemaName, String tableName);
}
