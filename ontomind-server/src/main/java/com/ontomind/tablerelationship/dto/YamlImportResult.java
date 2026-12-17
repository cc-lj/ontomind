package com.ontomind.tablerelationship.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * YAML 导入结果
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class YamlImportResult {

    /** 新增的关系数 */
    @Builder.Default
    private int imported = 0;

    /** 覆盖更新的关系数 */
    @Builder.Default
    private int updated = 0;

    /** 跳过的关系数 */
    @Builder.Default
    private int skipped = 0;

    /** 错误信息列表 */
    @Builder.Default
    private List<String> errors = new ArrayList<>();
}
