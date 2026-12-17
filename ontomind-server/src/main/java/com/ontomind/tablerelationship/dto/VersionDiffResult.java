package com.ontomind.tablerelationship.dto;

import com.ontomind.tablerelationship.model.TableRelationship;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 两个版本的关系级 diff 结果
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class VersionDiffResult {

    private List<TableRelationship> added;

    private List<TableRelationship> removed;

    /** 修改前后的关系对 */
    private List<ModifiedPair> modified;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ModifiedPair {
        private TableRelationship before;
        private TableRelationship after;
    }
}
