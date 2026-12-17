package com.ontomind.shacl.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 约束关系图中的单个类（NodeShape），对应 UML 类图的一个类盒子。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShaclGraphClass {

    /** 目标类（紧凑 IRI，如 :Person） */
    private String classIri;

    /** 该类的属性形状列表（按 TTL 顺序） */
    private List<ShaclGraphProperty> properties;
}
