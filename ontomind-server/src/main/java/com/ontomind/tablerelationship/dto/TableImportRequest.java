package com.ontomind.tablerelationship.dto;

import jakarta.validation.constraints.NotEmpty;
import lombok.Data;

import java.util.List;

@Data
public class TableImportRequest {

    @NotEmpty(message = "至少需要引入一张表")
    private List<TableEntry> tables;

    @Data
    public static class TableEntry {
        private String datasourceId;
        private String schemaName;
        private String tableName;
    }
}
