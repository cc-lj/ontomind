package com.ontomind.shacl.model;

import lombok.*;

/**
 * 单条 SHACL 违规（对应 ValidationReport 的一个 ReportEntry）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShaclViolationDto {

    /** 焦点节点：IRI / _:blank / literal */
    private String focusNode;

    /** 结果路径（SPARQL path 语法；无路径时为 null） */
    private String resultPath;

    /** sh:resultMessage */
    private String message;

    /** "error" | "warning" */
    private String severity;

    /** 触发违规的形状节点 */
    private String sourceShape;

    /** 违规值（可选） */
    private String value;
}
