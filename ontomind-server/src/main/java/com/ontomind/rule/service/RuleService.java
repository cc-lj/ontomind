package com.ontomind.rule.service;

import com.ontomind.rule.engine.RuleEngine;
import com.ontomind.rule.extraction.RuleExtractor;
import com.ontomind.rule.validation.RuleValidator;

import com.ontomind.rule.model.BusinessRule;
import com.ontomind.rule.model.SimilarRulePair;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;

/**
 * 业务规则服务接口
 */
public interface RuleService {

    /**
     * 创建规则
     */
    BusinessRule create(BusinessRule rule);

    /**
     * 查询所有规则
     */
    List<BusinessRule> findAll();

    /**
     * 分页查询所有规则
     */
    Page<BusinessRule> findAll(Pageable pageable);

    /**
     * 根据ID查询规则
     */
    BusinessRule findById(String id);

    /**
     * 根据本体ID查询规则列表
     */
    List<BusinessRule> findByOntologyId(String ontologyId);

    /**
     * 分页查询指定本体下的规则
     */
    Page<BusinessRule> findByOntologyId(String ontologyId, Pageable pageable);

    /**
     * 查询某本体最近一次 Step2 映射里断链的对象属性本地名集合（_joinUnsafe 或 join 键值域 0%），
     * 供规则列表「断链风险」徽标与规则保存交叉校验共用。
     */
    java.util.Set<String> findBrokenObjectProps(String ontologyId);

    /**
     * 更新规则
     */
    BusinessRule update(String id, BusinessRule rule);

    /**
     * 记录最近一次「仅测试规则(dry-run)」的命中/新推导结果（NULL 前一次覆盖为最后一次）
     */
    void saveDryRunResult(String ruleId, int matched, int derived);

    /**
     * 记录最近一次「测试并写入TDB2」的 SWRL 推断结果（跨实例累加，覆盖为最后一次）
     */
    void saveApplyResult(String ruleId, int inferred);

    /**
     * 删除规则
     */
    void delete(String id);

    /**
     * 激活规则
     */
    BusinessRule activate(String id);

    /**
     * 停用规则
     */
    BusinessRule deactivate(String id);

    /**
     * 从文本中提取规则
     */
    List<BusinessRule> extractRulesFromText(String text, String ontologyId);

    /**
     * 验证单个规则
     */
    RuleValidator.ValidationResult validateRule(String ruleId);

    /**
     * 批量验证规则
     */
    List<RuleValidator.ValidationResult> validateRules(List<String> ruleIds);

    /**
     * 检测规则冲突
     */
    RuleValidator.ConflictDetectionResult detectConflicts(String ontologyId);

    /**
     * 执行单个规则
     */
    RuleEngine.RuleExecutionResult executeRule(String ruleId, Map<String, Object> context);

    /**
     * 批量执行规则
     */
    List<RuleEngine.RuleExecutionResult> executeRules(List<String> ruleIds, Map<String, Object> context);

    /**
     * 执行规则链
     */
    RuleEngine.RuleChainExecutionResult executeRuleChain(List<String> ruleIds, Map<String, Object> context);

    /**
     * 获取规则执行统计
     */
    RuleEngine.RuleExecutionStats getRuleStats(String ruleId);

    /**
     * 根据本体ID删除所有规则
     */
    void deleteByOntologyId(String ontologyId);

    /**
     * 根据本体ID和规则类型删除规则
     */
    void deleteByOntologyIdAndType(String ontologyId, BusinessRule.RuleType type);

    /**
     * 统计SWRL规则数量
     */
    long countSwrlRules();

    /**
     * 查找相似规则对（结构 + LLM 语义综合评分）
     * @param ontologyId 本体 ID
     * @param threshold  相似度阈值（0.0 - 1.0）
     * @param model      可选的 LLM 模型标识（providerId::modelId），为 null 时用系统默认
     * @return 相似规则对列表，按相似度降序排列
     */
    List<SimilarRulePair> findSimilarRules(String ontologyId, double threshold, String model);

    /**
     * 合并两条规则：创建新规则，将原规则标记为已弃用
     * @param ruleId1     第一条源规则 ID
     * @param ruleId2     第二条源规则 ID
     * @param mergedRule  合并后的规则对象
     * @return 创建成功的合并规则
     */
    BusinessRule mergeRules(String ruleId1, String ruleId2, BusinessRule mergedRule);
}
