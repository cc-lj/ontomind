package com.ontomind.tablerelationship.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 领域内引入的表 — N:N 领域↔数据源中的表
 */
@Data
@Entity
@Table(name = "tm_domain_table", uniqueConstraints = {
        @UniqueConstraint(columnNames = {"domain_id", "datasource_id", "schema_name", "table_name"})
})
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DomainTable {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(name = "domain_id", nullable = false, length = 36)
    private String domainId;

    @Column(name = "datasource_id", nullable = false, length = 36)
    private String datasourceId;

    @Column(name = "schema_name", length = 200)
    private String schemaName;

    @Column(name = "table_name", nullable = false, length = 200)
    private String tableName;
}
