package com.ontomind.tablerelationship.dto;

import com.ontomind.tablerelationship.model.enums.JoinType;
import com.ontomind.tablerelationship.model.enums.RelationshipType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.util.List;

@Data
public class RelationshipCreateRequest {

    @NotBlank(message = "源表不能为空")
    private String sourceTableId;

    @NotBlank(message = "目标表不能为空")
    private String targetTableId;

    @NotNull(message = "源列不能为空")
    private List<String> sourceColumns;

    @NotNull(message = "目标列不能为空")
    private List<String> targetColumns;

    private RelationshipType relationshipType;

    private JoinType joinType;

    private String joinCondition;

    private String description;

    private Double confidence;

    private String semanticLabel;

    private String businessRule;
}
