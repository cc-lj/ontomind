package com.ontomind.rule.repository;

import com.ontomind.rule.model.BusinessRule;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 业务规则数据访问层
 */
@Repository
public interface BusinessRuleRepository extends JpaRepository<BusinessRule, String> {

    /**
     * 根据本体ID查找规则列表
     */
    List<BusinessRule> findByOntologyId(String ontologyId);

    /** 分页查询指定本体下的规则 */
    Page<BusinessRule> findByOntologyId(String ontologyId, Pageable pageable);

    /**
     * 根据本体ID和状态查找规则列表
     */
    List<BusinessRule> findByOntologyIdAndStatus(String ontologyId, BusinessRule.RuleStatus status);

    /**
     * 根据本体ID和类型查找规则列表
     */
    List<BusinessRule> findByOntologyIdAndType(String ontologyId, BusinessRule.RuleType type);

    /**
     * 根据类型统计规则数量
     */
    long countByType(BusinessRule.RuleType type);

    /**
     * 根据本体ID删除所有规则
     */
    @Modifying
    @Query("DELETE FROM BusinessRule br WHERE br.ontologyId = :ontologyId")
    void deleteByOntologyId(String ontologyId);

    /**
     * 根据本体ID和规则类型删除规则
     */
    @Modifying
    @Query("DELETE FROM BusinessRule br WHERE br.ontologyId = :ontologyId AND br.type = :type")
    void deleteByOntologyIdAndType(String ontologyId, BusinessRule.RuleType type);

    /**
     * 检查指定本体下是否已存在同名规则
     */
    boolean existsByOntologyIdAndName(String ontologyId, String name);

    /**
     * 检查指定本体下是否已存在相同 SWRL 表达式的规则
     */
    boolean existsByOntologyIdAndSwrlRule(String ontologyId, String swrlRule);
}
