package com.ontomind.rule.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 规则合并请求 DTO
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MergeRuleRequest {

    /** 第一条源规则 ID */
    @NotBlank(message = "第一条规则ID不能为空")
    private String ruleId1;

    /** 第二条源规则 ID */
    @NotBlank(message = "第二条规则ID不能为空")
    private String ruleId2;

    /** 合并后的完整规则对象 */
    @Valid
    private BusinessRule mergedRule;
}
