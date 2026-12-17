package com.ontomind.shacl.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 约束关系图中的单个属性形状（一行）。
 * 用于把 SHACL 形状渲染成 UML 类图：属性行 = pathIri + 类型（datatypeIri/valueClassIri/nodeKind）+ 约束标签。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShaclGraphProperty {

    /** 属性路径（紧凑 IRI，如 :age；复杂路径为 null） */
    private String pathIri;

    /** 数据属性类型（紧凑 IRI，如 xsd:integer），无则 null */
    private String datatypeIri;

    /** 对象属性目标类（sh:class，紧凑 IRI，如 :Address），无则 null */
    private String valueClassIri;

    /** sh:nodeKind（紧凑 IRI，如 sh:IRI），无则 null */
    private String nodeKind;

    /** 严重度：error / warning */
    private String severity;

    /** 除类型之外的约束（中文短语，如「至少 1 个值」「值 ≥ 0」） */
    private List<String> constraints;
}
