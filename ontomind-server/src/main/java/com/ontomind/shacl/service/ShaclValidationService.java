package com.ontomind.shacl.service;

import com.ontomind.shacl.model.ShaclConstraintRule;
import com.ontomind.shacl.model.ShaclGraphClass;
import com.ontomind.shacl.model.ShaclValidationResultDto;
import com.ontomind.shacl.model.ShaclViolation;

import java.util.List;

public interface ShaclValidationService {

    /** 插入点 B2（实例级，默认）：校验已落 TDB2 的实例命名图，零额外堆内存。
     *  形状优先按 graphUri 取；无 graphUri 专属形状时回退到 ontologyId 派生合同。 */
    ShaclValidationResultDto validateInstances(String graphUri, String ontologyId);

    /** 插入点 B1（小文件预校验）：TTL 小于阈值时校验内存 Model，不落库。 */
    ShaclValidationResultDto validateTtlString(String graphUri, String ttlContent);

    /** 插入点 A（模式级）：校验本体模式(TBox)命名图。shapesTtl 可内联传入，否则按 ontologyId 取形状库。 */
    ShaclValidationResultDto validateSchema(String ontologyId, String shapesTtl);

    /** 违规看板查询：按 graphUri / ontology / severity 过滤。 */
    List<ShaclViolation> listViolations(String graphUri, String ontologyId, String severity);

    /** 把 SHACL 形状 TTL 翻译成一条条自然语言约束规则（供「约束规则说明」展示）。 */
    List<ShaclConstraintRule> explainConstraints(String shapesTtl);

    /** 把 SHACL 形状 TTL 解析成「类 → 属性 → 约束」图结构（供 UML 约束关系图渲染）。 */
    List<ShaclGraphClass> explainGraph(String shapesTtl);
}
