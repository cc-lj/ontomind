package com.ontomind.tablerelationship.dto;

import com.ontomind.tablerelationship.model.TableRelationship;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DiscoveryProgress {

    private String taskId;

    private String status;      // PENDING, RUNNING, COMPLETED, FAILED

    private String progress;    // Human-readable progress message

    private List<TableRelationship> relationships;  // null until COMPLETED

    private String error;       // null unless FAILED
}
