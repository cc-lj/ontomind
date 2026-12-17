package com.ontomind.shacl.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 单条 SHACL 约束的自然语言说明（把形状 TTL 翻译成一条条可读规则）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShaclConstraintRule {

    /** 目标描述（如「每个 :Person 类的实例」），无 target 时为 null */
    private String target;

    /** 属性路径（如 :age），节点级约束时为 null */
    private String path;

    /** 整句自然语言描述 */
    private String description;

    /** 严重度：error / warning */
    private String severity;
}
