package com.ontomind.rule.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.rule.engine.RuleEngine;
import com.ontomind.rule.extraction.RuleExtractor;
import com.ontomind.rule.validation.RuleValidator;
import com.ontomind.rule.model.BusinessRule;
import com.ontomind.rule.model.SimilarRulePair;
import com.ontomind.rule.repository.BusinessRuleRepository;
import com.ontomind.rule.service.RuleService;
import com.ontomind.rule.validation.SwrlSimilarityCalculator;
import com.ontomind.rule.validation.SwrlSyntaxValidator;
import com.ontomind.sop.service.AgentLLMService;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 业务规则服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RuleServiceImpl implements RuleService {

    private final BusinessRuleRepository businessRuleRepository;
    private final RuleExtractor ruleExtractor;
    private final RuleValidator ruleValidator;
    private final RuleEngine ruleEngine;
    private final SwrlSimilarityCalculator similarityCalculator = new SwrlSimilarityCalculator();
    private final AgentLLMService agentLLMService;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final ObjectMapper objectMapper;

    /** 查询本体最近一次 Step2 映射里断链的对象属性本地名集合（_joinUnsafe 或 join 键值域 0%）。 */
    @Override
    public java.util.Set<String> findBrokenObjectProps(String ontologyId) {
        java.util.Set<String> broken = new java.util.LinkedHashSet<>();
        if (ontologyId == null || ontologyId.isBlank()) return broken;
        try {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(ontologyId);
            InstantiationTask latest = tasks.stream()
                    .filter(t -> t.getPreviewInfo() != null && !t.getPreviewInfo().isBlank())
                    .max(Comparator.comparing(InstantiationTask::getUpdatedAt,
                            Comparator.nullsLast(Comparator.naturalOrder())))
                    .orElse(null);
            if (latest == null) return broken;
            List<Map<String, Object>> opList = objectMapper.readValue(
                    latest.getPreviewInfo(), new TypeReference<List<Map<String, Object>>>() {});
            if (opList == null || opList.isEmpty()) return broken;
            for (Map<String, Object> op : opList) {
                String iri = op.get("objectPropertyIri") == null ? "" : op.get("objectPropertyIri").toString();
                if (iri.isBlank()) continue;
                boolean unsafe = Boolean.TRUE.equals(op.get("_joinUnsafe"));
                double ratio = 1.0;
                if (op.get("_valueDomainRatio") instanceof Number) {
                    ratio = ((Number) op.get("_valueDomainRatio")).doubleValue();
                }
                if (!unsafe && ratio >= 0.05) continue;
                broken.add(iri.contains("#") ? iri.substring(iri.lastIndexOf('#') + 1) : iri);
            }
        } catch (Exception e) {
            log.warn("[对象属性断链] 查询断链对象属性失败（忽略）: {}", e.getMessage());
        }
        return broken;
    }

    /**
     * 交叉校验：规则 body 引用的对象属性若在本体最近一次 Step2 映射里标记为断链，
     * 打 [对象属性断链] 告警，提醒用户规则会 0 命中、需回 Step2 修 join 键或改用数据属性 join。
     * 仅告警不拦截——Step2 映射可能尚未配置或非权威，不能阻塞规则保存。
     */
    private void warnBrokenObjectProps(BusinessRule rule) {
        if (rule == null || rule.getSwrlRule() == null || rule.getSwrlRule().isBlank()
                || rule.getOntologyId() == null || rule.getOntologyId().isBlank()) {
            return;
        }
        for (String local : findBrokenObjectProps(rule.getOntologyId())) {
            if (!rule.getSwrlRule().contains(local + "(")) continue;
            log.warn("[对象属性断链] 规则「{}」引用了对象属性 {}（实例化流水线 Step2 映射断链），规则会 0 命中。建议回「实例化流水线 Step2」修改 join 键或改用数据属性 join。",
                    rule.getName(), local);
        }
    }

    /**
     * SWRL 硬化提示：head 主语变量在 body 中没有 ClassAtom（只通过对象/数据属性引入）时，
     * 推理写回可能无法确定目标类，导致「规则命中但图里查不到」。仅告警不阻断保存——
     * 自动生成/补全/导入链路会在 alignSwrlAtomsToOntology 里按对象属性 range 自动补齐。
     */
    private void warnHeadSubjectWithoutClassAtom(BusinessRule rule) {
        if (rule == null || rule.getSwrlRule() == null || rule.getSwrlRule().isBlank()) return;
        String swrl = rule.getSwrlRule();
        int asciiArrow = swrl.indexOf("->");
        int unicodeArrow = swrl.indexOf("→");
        int idx;
        if (asciiArrow < 0 && unicodeArrow < 0) return;
        idx = (asciiArrow >= 0 && (unicodeArrow < 0 || asciiArrow < unicodeArrow)) ? asciiArrow : unicodeArrow;
        int len = swrl.startsWith("->", idx) ? 2 : 1;
        // 多箭头（多条规则未拆分/链式）无法可靠判断单条 head，跳过
        if (swrl.indexOf("->", idx + len) >= 0 || swrl.indexOf("→", idx + len) >= 0
                || swrl.indexOf("=>", idx + len) >= 0) return;
        String body = swrl.substring(0, idx);
        String head = swrl.substring(idx + len);
        java.util.Set<String> bodyClassVars = new java.util.HashSet<>();
        java.util.regex.Matcher bm = java.util.regex.Pattern.compile(
                "([\\p{L}_][\\p{L}\\p{N}_.:\\-]*)\\s*\\(\\s*\\?(\\w[\\w-]*)\\s*\\)").matcher(body);
        while (bm.find()) bodyClassVars.add(bm.group(2));
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.regex.Matcher hm = java.util.regex.Pattern.compile(
                "([\\p{L}_][\\p{L}\\p{N}_.:\\-]*)\\s*\\(\\s*\\?(\\w[\\w-]*)\\s*,").matcher(head);
        while (hm.find()) {
            String var = hm.group(2);
            if (bodyClassVars.contains(var) || !seen.add(var)) continue;
            log.warn("[SWRL硬化] 规则「{}」head 主语 ?{} 在 body 中没有 ClassAtom，写回目标类可能无法确定；"
                            + "建议补 Class(?{})（通过对象属性引入时用该属性的 range 类）",
                    rule.getName(), var, var);
        }
    }

    @Override
    @Transactional
    public BusinessRule create(BusinessRule rule) {
        // 检查同名规则是否已存在
        if (rule.getName() != null && rule.getOntologyId() != null
                && businessRuleRepository.existsByOntologyIdAndName(rule.getOntologyId(), rule.getName())) {
            throw new BusinessException(409,
                    "规则 '" + rule.getName() + "' 已存在，请使用不同的规则名称");
        }
        // 检查相同 SWRL 表达式的规则是否已存在
        if (rule.getSwrlRule() != null && !rule.getSwrlRule().isBlank() && rule.getOntologyId() != null
                && businessRuleRepository.existsByOntologyIdAndSwrlRule(rule.getOntologyId(), rule.getSwrlRule())) {
            throw new BusinessException(409,
                    "相同的 SWRL 规则表达式已存在（规则名: " + rule.getName() + "），请勿重复添加");
        }
        // SWRL 聚合反模式自检（自引用退化 / 被聚合值未绑定 / count 与 0 比较）→ 恒 0 命中死规则，落库前拦下
        if (rule.getSwrlRule() != null && !rule.getSwrlRule().isBlank()) {
            String anti = swrlAntiPattern(rule.getSwrlRule());
            if (anti != null) {
                throw new BusinessException(400, "SWRL 规则无法执行（恒 0 命中）: " + anti);
            }
        }
        // 手动创建（前端不传 involved）时，从 swrlRule 推导涉及的类/数据属性，避免列表/详情显示「-」；
        // TTL 导入路径已显式传入更精确的解析结果，此处不覆盖。
        if (rule.getSwrlRule() != null && !rule.getSwrlRule().isBlank()
                && (rule.getInvolvedClasses() == null || rule.getInvolvedDataProperties() == null)) {
            String[] involved = parseSwrlInvolved(rule.getSwrlRule());
            if (rule.getInvolvedClasses() == null) rule.setInvolvedClasses(involved[0]);
            if (rule.getInvolvedDataProperties() == null) rule.setInvolvedDataProperties(involved[1]);
        }
        // 交叉校验：规则引用的对象属性是否在 Step2 映射里断链（仅告警，不拦截保存）
        warnBrokenObjectProps(rule);
        warnHeadSubjectWithoutClassAtom(rule);
        BusinessRule saved = businessRuleRepository.save(rule);
        log.info("业务规则创建成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    public List<BusinessRule> findAll() {
        return businessRuleRepository.findAll();
    }

    @Override
    public org.springframework.data.domain.Page<BusinessRule> findAll(org.springframework.data.domain.Pageable pageable) {
        return businessRuleRepository.findAll(pageable);
    }

    @Override
    public BusinessRule findById(String id) {
        return businessRuleRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("业务规则", id));
    }

    @Override
    public List<BusinessRule> findByOntologyId(String ontologyId) {
        return businessRuleRepository.findByOntologyId(ontologyId);
    }

    @Override
    public org.springframework.data.domain.Page<BusinessRule> findByOntologyId(String ontologyId, org.springframework.data.domain.Pageable pageable) {
        return businessRuleRepository.findByOntologyId(ontologyId, pageable);
    }

    @Override
    @Transactional
    public BusinessRule update(String id, BusinessRule rule) {
        BusinessRule existing = findById(id);
        if (rule.getName() != null) {
            // 检查新名称是否与同本体下其他规则重名
            if (!rule.getName().equals(existing.getName())
                    && businessRuleRepository.existsByOntologyIdAndName(existing.getOntologyId(), rule.getName())) {
                throw new BusinessException(409,
                        "规则 '" + rule.getName() + "' 已存在，请使用不同的规则名称");
            }
            existing.setName(rule.getName());
        }
        if (rule.getDescription() != null) {
            existing.setDescription(rule.getDescription());
        }
        if (rule.getType() != null) {
            existing.setType(rule.getType());
        }
        if (rule.getPriority() != null) {
            existing.setPriority(rule.getPriority());
        }
        if (rule.getConditionJson() != null) {
            existing.setConditionJson(rule.getConditionJson());
        }
        if (rule.getActionJson() != null) {
            existing.setActionJson(rule.getActionJson());
        }
        if (rule.getSource() != null) {
            existing.setSource(rule.getSource());
        }
        if (rule.getConfidence() != null) {
            existing.setConfidence(rule.getConfidence());
        }
        if (rule.getEffectiveFrom() != null) {
            existing.setEffectiveFrom(rule.getEffectiveFrom());
        }
        if (rule.getEffectiveUntil() != null) {
            existing.setEffectiveUntil(rule.getEffectiveUntil());
        }
        if (rule.getSwrlRule() != null) {
            existing.setSwrlRule(rule.getSwrlRule());
        }
        // SWRL 聚合反模式自检（自引用退化 / 被聚合值未绑定 / count 与 0 比较）→ 恒 0 命中死规则，落库前拦下
        if (rule.getSwrlRule() != null && !rule.getSwrlRule().isBlank()) {
            String anti = swrlAntiPattern(rule.getSwrlRule());
            if (anti != null) {
                throw new BusinessException(400, "SWRL 规则无法执行（恒 0 命中）: " + anti);
            }
        }
        // 手动编辑（前端不传 involved）时，从更新后的 swrlRule 重新推导涉及的类/数据属性，避免旧值残留；
        // TTL 导入 / SWRL 补全路径显式传入更精确的解析结果，尊重其值不覆盖。
        String[] derivedInvolved = null;
        if (rule.getInvolvedClasses() == null || rule.getInvolvedDataProperties() == null) {
            derivedInvolved = parseSwrlInvolved(existing.getSwrlRule());
        }
        if (rule.getInvolvedClasses() != null) {
            existing.setInvolvedClasses(rule.getInvolvedClasses());
        } else if (derivedInvolved != null) {
            existing.setInvolvedClasses(derivedInvolved[0]);
        }
        if (rule.getInvolvedDataProperties() != null) {
            existing.setInvolvedDataProperties(rule.getInvolvedDataProperties());
        } else if (derivedInvolved != null) {
            existing.setInvolvedDataProperties(derivedInvolved[1]);
        }
        if (rule.getStatus() != null) {
            existing.setStatus(rule.getStatus());
        }
        // 交叉校验：规则引用的对象属性是否在 Step2 映射里断链（仅告警，不拦截保存）
        warnBrokenObjectProps(existing);
        warnHeadSubjectWithoutClassAtom(existing);
        BusinessRule saved = businessRuleRepository.save(existing);
        log.info("业务规则更新成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    /**
     * 手动创建/更新时的 SWRL 聚合反模式自检：自引用退化 / 被聚合值未绑定 / count 与 0 比较，
     * 三者都是「恒 0 命中」死规则（生成/补全/提取路径均已拦下），手动编辑也须一致。
     *
     * @return 命中反模式的人类可读原因，无问题返回 null
     */
    private String swrlAntiPattern(String swrlRule) {
        String selfRef = SwrlSyntaxValidator.detectSelfReferencingAggregate(swrlRule);
        if (selfRef != null) return selfRef;
        String unboundAgg = SwrlSyntaxValidator.detectUnboundAggregateValue(swrlRule);
        if (unboundAgg != null) return unboundAgg;
        String countZero = SwrlSyntaxValidator.detectCountZeroMatch(swrlRule);
        if (countZero != null) return countZero;
        String aggCompared = SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrlRule);
        if (aggCompared != null) return aggCompared;
        return null;
    }

    /**
     * 从 SWRL 表达式推导涉及的类与数据属性，返回 [classesJson, dataPropsJson]。
     * 与 OntologyController.parseSwrlInvolved 同口径（对象属性为 @Transient，由 RuleController 在线推导）：
     * <ul>
     *   <li>单参数原子 {@code Name(?var)} → 类（ClassAtom）；</li>
     *   <li>双参数原子第二参为字面量/数字/布尔 → 数据属性；</li>
     *   <li>swrlb:/swrl:/swrlx: 内置函数跳过。</li>
     * </ul>
     */
    private static String[] parseSwrlInvolved(String swrl) {
        java.util.LinkedHashSet<String> classes = new java.util.LinkedHashSet<>();
        java.util.LinkedHashSet<String> dataProps = new java.util.LinkedHashSet<>();
        if (swrl != null && !swrl.isBlank()) {
            for (String atom : swrl.split("\\^|->|→|=>")) {
                atom = atom.trim();
                if (atom.isEmpty() || atom.startsWith("swrlb:") || atom.startsWith("swrl:")
                        || atom.startsWith("swrlx:")) {
                    continue;
                }
                // 单参数 ClassAtom: Name(?var)
                java.util.regex.Matcher cm = java.util.regex.Pattern
                        .compile("^([a-zA-Z_]\\w*(?::[a-zA-Z_]\\w*)?)\\(\\?\\w+\\)$").matcher(atom);
                if (cm.matches()) {
                    String name = cm.group(1);
                    if (!name.equals("owl:Thing")) {
                        classes.add(name.startsWith(":") ? name : ":" + name);
                    }
                    continue;
                }
                // 双参数 PropertyAtom: prop(?v1, ?v2_or_literal)
                java.util.regex.Matcher pm = java.util.regex.Pattern
                        .compile("^([a-zA-Z_]\\w*)\\(\\?\\w+\\s*,\\s*(.+)\\)$").matcher(atom);
                if (pm.matches()) {
                    String propName = pm.group(1);
                    String arg2 = pm.group(2).trim();
                    if (arg2.startsWith("\"") || arg2.startsWith("'")
                            || arg2.matches("-?\\d+(\\.\\d+)?")
                            || arg2.equals("true") || arg2.equals("false")) {
                        dataProps.add(propName.startsWith(":") ? propName : ":" + propName);
                    }
                }
            }
        }
        try {
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            return new String[]{
                    om.writeValueAsString(new ArrayList<>(classes)),
                    om.writeValueAsString(new ArrayList<>(dataProps))};
        } catch (Exception e) {
            return new String[]{"[]", "[]"};
        }
    }

    @Override
    @Transactional
    public void saveDryRunResult(String ruleId, int matched, int derived) {
        BusinessRule existing = findById(ruleId);
        existing.setDryRunMatched(matched);
        existing.setDryRunDerived(derived);
        businessRuleRepository.save(existing);
    }

    @Override
    @Transactional
    public void saveApplyResult(String ruleId, int inferred) {
        BusinessRule existing = findById(ruleId);
        existing.setApplyInferred(inferred);
        businessRuleRepository.save(existing);
    }

    @Override
    @Transactional
    public void delete(String id) {
        BusinessRule existing = findById(id);
        businessRuleRepository.delete(existing);
        log.info("业务规则删除成功: {} ({})", existing.getName(), existing.getId());
    }

    @Override
    @Transactional
    public void deleteByOntologyId(String ontologyId) {
        businessRuleRepository.deleteByOntologyId(ontologyId);
        log.info("已删除本体 {} 的所有业务规则", ontologyId);
    }

    @Override
    @Transactional
    public void deleteByOntologyIdAndType(String ontologyId, BusinessRule.RuleType type) {
        businessRuleRepository.deleteByOntologyIdAndType(ontologyId, type);
        log.info("已删除本体 {} 的 {} 类型业务规则", ontologyId, type);
    }

    @Override
    @Transactional
    public BusinessRule activate(String id) {
        BusinessRule existing = findById(id);
        existing.setStatus(BusinessRule.RuleStatus.ACTIVE);
        BusinessRule saved = businessRuleRepository.save(existing);
        log.info("业务规则激活: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    @Transactional
    public BusinessRule deactivate(String id) {
        BusinessRule existing = findById(id);
        existing.setStatus(BusinessRule.RuleStatus.DRAFT);
        BusinessRule saved = businessRuleRepository.save(existing);
        log.info("业务规则停用: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    @Transactional
    public List<BusinessRule> extractRulesFromText(String text, String ontologyId) {
        try {
            log.info("从文本中提取规则: ontologyId={}", ontologyId);

            List<BusinessRule> extractedRules = ruleExtractor.extractRulesFromText(text, ontologyId);

            // 保存提取的规则
            List<BusinessRule> savedRules = new ArrayList<>();
            for (BusinessRule rule : extractedRules) {
                BusinessRule saved = businessRuleRepository.save(rule);
                savedRules.add(saved);
            }

            log.info("规则提取完成: 提取{}条，保存{}条", extractedRules.size(), savedRules.size());
            return savedRules;

        } catch (Exception e) {
            log.error("提取规则失败", e);
            throw new RuntimeException("提取规则失败: " + e.getMessage());
        }
    }

    @Override
    public RuleValidator.ValidationResult validateRule(String ruleId) {
        try {
            BusinessRule rule = findById(ruleId);
            return ruleValidator.validateRule(rule);
        } catch (Exception e) {
            log.error("验证规则失败: {}", ruleId, e);
            throw new RuntimeException("验证规则失败: " + e.getMessage());
        }
    }

    @Override
    public List<RuleValidator.ValidationResult> validateRules(List<String> ruleIds) {
        try {
            List<BusinessRule> rules = new ArrayList<>();
            for (String ruleId : ruleIds) {
                BusinessRule rule = findById(ruleId);
                rules.add(rule);
            }
            return ruleValidator.validateRules(rules);
        } catch (Exception e) {
            log.error("批量验证规则失败", e);
            throw new RuntimeException("批量验证规则失败: " + e.getMessage());
        }
    }

    @Override
    public RuleValidator.ConflictDetectionResult detectConflicts(String ontologyId) {
        try {
            List<BusinessRule> rules = findByOntologyId(ontologyId);
            return ruleValidator.detectConflicts(rules);
        } catch (Exception e) {
            log.error("检测规则冲突失败: {}", ontologyId, e);
            throw new RuntimeException("检测规则冲突失败: " + e.getMessage());
        }
    }

    @Override
    public RuleEngine.RuleExecutionResult executeRule(String ruleId, Map<String, Object> context) {
        try {
            BusinessRule rule = findById(ruleId);
            return ruleEngine.executeRule(rule, context);
        } catch (Exception e) {
            log.error("执行规则失败: {}", ruleId, e);
            throw new RuntimeException("执行规则失败: " + e.getMessage());
        }
    }

    @Override
    public List<RuleEngine.RuleExecutionResult> executeRules(List<String> ruleIds, Map<String, Object> context) {
        try {
            List<BusinessRule> rules = new ArrayList<>();
            for (String ruleId : ruleIds) {
                BusinessRule rule = findById(ruleId);
                rules.add(rule);
            }
            return ruleEngine.executeRules(rules, context);
        } catch (Exception e) {
            log.error("批量执行规则失败", e);
            throw new RuntimeException("批量执行规则失败: " + e.getMessage());
        }
    }

    @Override
    public RuleEngine.RuleChainExecutionResult executeRuleChain(List<String> ruleIds, Map<String, Object> context) {
        try {
            List<BusinessRule> rules = new ArrayList<>();
            for (String ruleId : ruleIds) {
                BusinessRule rule = findById(ruleId);
                rules.add(rule);
            }
            return ruleEngine.executeRuleChain(rules, context);
        } catch (Exception e) {
            log.error("执行规则链失败", e);
            throw new RuntimeException("执行规则链失败: " + e.getMessage());
        }
    }

    @Override
    public RuleEngine.RuleExecutionStats getRuleStats(String ruleId) {
        try {
            return ruleEngine.getRuleStats(ruleId);
        } catch (Exception e) {
            log.error("获取规则统计失败: {}", ruleId, e);
            throw new RuntimeException("获取规则统计失败: " + e.getMessage());
        }
    }

    @Override
    public long countSwrlRules() {
        return businessRuleRepository.countByType(BusinessRule.RuleType.SWRL);
    }

    @Override
    public List<SimilarRulePair> findSimilarRules(String ontologyId, double threshold, String model) {
        List<BusinessRule> allRules = findByOntologyId(ontologyId);

        // 只比较 SWRL 类型且有表达式内容的规则
        List<BusinessRule> swrlRules = allRules.stream()
                .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                .filter(r -> r.getSwrlRule() != null && !r.getSwrlRule().isBlank())
                .collect(Collectors.toList());

        if (swrlRules.size() < 2) return Collections.emptyList();

        List<SimilarRulePair> pairs = new ArrayList<>();
        similarityCalculator.clearCache();

        for (int i = 0; i < swrlRules.size(); i++) {
            for (int j = i + 1; j < swrlRules.size(); j++) {
                BusinessRule r1 = swrlRules.get(i);
                BusinessRule r2 = swrlRules.get(j);

                SwrlSimilarityCalculator.SimilarityScore score =
                        similarityCalculator.compute(r1.getSwrlRule(), r2.getSwrlRule());

                if (score != null && score.getCombined() >= threshold) {
                    SimilarRulePair pair = buildSimilarPair(r1, r2, score);

                    // 始终启用语义评分，透传 model 参数
                    computeSemanticScore(pair, r1, r2, model);
                    double structural = score.getCombined();
                    double semScore = pair.getSemanticScore() != null ? pair.getSemanticScore() : structural;
                    pair.setSimilarityScore(0.5 * structural + 0.5 * semScore);

                    pairs.add(pair);
                }
            }
        }

        // 按相似度降序排列
        pairs.sort((a, b) -> Double.compare(b.getSimilarityScore(), a.getSimilarityScore()));
        return pairs;
    }

    @Override
    @Transactional
    public BusinessRule mergeRules(String ruleId1, String ruleId2, BusinessRule mergedRule) {
        BusinessRule source1 = findById(ruleId1);
        BusinessRule source2 = findById(ruleId2);

        // 确保合并规则有基本字段
        if (mergedRule.getName() == null || mergedRule.getName().isBlank()) {
            mergedRule.setName(source1.getName() + " + " + source2.getName() + " (合并)");
        }
        if (mergedRule.getOntologyId() == null || mergedRule.getOntologyId().isBlank()) {
            mergedRule.setOntologyId(source1.getOntologyId());
        }
        if (mergedRule.getType() == null) {
            mergedRule.setType(BusinessRule.RuleType.SWRL);
        }
        if (mergedRule.getPriority() == null) {
            mergedRule.setPriority(BusinessRule.RulePriority.MEDIUM);
        }
        if (mergedRule.getSource() == null || mergedRule.getSource().isBlank()) {
            mergedRule.setSource("合并");
        }
        if (mergedRule.getConfidence() == null) {
            mergedRule.setConfidence(Math.max(
                    source1.getConfidence() != null ? source1.getConfidence() : 1.0,
                    source2.getConfidence() != null ? source2.getConfidence() : 1.0));
        }

        // 创建合并后的规则
        BusinessRule saved = create(mergedRule);

        // 将原规则标记为已弃用（保留审计轨迹）
        source1.setStatus(BusinessRule.RuleStatus.DEPRECATED);
        source2.setStatus(BusinessRule.RuleStatus.DEPRECATED);
        businessRuleRepository.save(source1);
        businessRuleRepository.save(source2);

        log.info("规则合并成功: {} + {} → {} ({})",
                source1.getName(), source2.getName(), saved.getName(), saved.getId());
        return saved;
    }

    /**
     * 构建相似规则对 DTO，使用 similarityCalculator 中缓存的规范化解析结果
     */
    private SimilarRulePair buildSimilarPair(
            BusinessRule r1, BusinessRule r2,
            SwrlSimilarityCalculator.SimilarityScore score) {

        SwrlSimilarityCalculator.ParseResult pr1 = score.getPr1();
        SwrlSimilarityCalculator.ParseResult pr2 = score.getPr2();

        // 使用规范化后的 atom 数据构建前端展示用 Map
        List<Map<String, Object>> r1Body = toAtomMapsFromParseResult(pr1.getBodyAtoms());
        List<Map<String, Object>> r1Head = toAtomMapsFromParseResult(pr1.getHeadAtoms());
        List<Map<String, Object>> r2Body = toAtomMapsFromParseResult(pr2.getBodyAtoms());
        List<Map<String, Object>> r2Head = toAtomMapsFromParseResult(pr2.getHeadAtoms());

        // 构建 diff 条目（body/head 分离，状态正确）
        List<SimilarRulePair.AtomDiffEntry> diffs = buildDiffEntries(score);

        return SimilarRulePair.builder()
                .rule1(r1).rule2(r2)
                .similarityScore(score.getCombined())
                .headSimilarity(score.getHead())
                .bodySimilarity(score.getBody())
                .commonAtoms(score.getCommonSignatures())
                .diffAtoms(diffs)
                .rule1ParsedBody(r1Body).rule1ParsedHead(r1Head)
                .rule2ParsedBody(r2Body).rule2ParsedHead(r2Head)
                .build();
    }

    /**
     * 将规范化后的 ParsedAtom 列表转换为 Map 列表
     */
    private List<Map<String, Object>> toAtomMapsFromParseResult(
            List<SwrlSyntaxValidator.ParsedAtom> atoms) {
        return atoms.stream()
                .map(a -> {
                    Map<String, Object> m = new LinkedHashMap<>(a.getFields());
                    m.put("type", a.getType());
                    return m;
                })
                .collect(Collectors.toList());
    }

    /**
     * 构建 body/head 分离的 atom 差异条目
     * 使用规范化签名与原始 atom 数据的索引对齐
     */
    private List<SimilarRulePair.AtomDiffEntry> buildDiffEntries(
            SwrlSimilarityCalculator.SimilarityScore score) {

        List<SimilarRulePair.AtomDiffEntry> diffs = new ArrayList<>();
        SwrlSimilarityCalculator.ParseResult pr1 = score.getPr1();
        SwrlSimilarityCalculator.ParseResult pr2 = score.getPr2();

        // 建立规范化签名 → atom 数据的映射（按索引对齐）
        Map<String, SwrlSyntaxValidator.ParsedAtom> sigToAtom1 = buildSigToAtomMap(pr1);
        Map<String, SwrlSyntaxValidator.ParsedAtom> sigToAtom2 = buildSigToAtomMap(pr2);

        // Body: common
        for (String sig : score.getBodyCommon()) {
            SwrlSyntaxValidator.ParsedAtom atom = sigToAtom1.getOrDefault(sig,
                    sigToAtom2.get(sig));
            diffs.add(buildDiffEntry(sig, "MATCH", "body", atom));
        }
        // Body: only in rule1
        for (String sig : score.getBodyOnly1()) {
            diffs.add(buildDiffEntry(sig, "ONLY_IN_RULE1", "body", sigToAtom1.get(sig)));
        }
        // Body: only in rule2
        for (String sig : score.getBodyOnly2()) {
            diffs.add(buildDiffEntry(sig, "ONLY_IN_RULE2", "body", sigToAtom2.get(sig)));
        }

        // Head: common
        for (String sig : score.getHeadCommon()) {
            SwrlSyntaxValidator.ParsedAtom atom = sigToAtom1.getOrDefault(sig,
                    sigToAtom2.get(sig));
            diffs.add(buildDiffEntry(sig, "MATCH", "head", atom));
        }
        // Head: only in rule1
        for (String sig : score.getHeadOnly1()) {
            diffs.add(buildDiffEntry(sig, "ONLY_IN_RULE1", "head", sigToAtom1.get(sig)));
        }
        // Head: only in rule2
        for (String sig : score.getHeadOnly2()) {
            diffs.add(buildDiffEntry(sig, "ONLY_IN_RULE2", "head", sigToAtom2.get(sig)));
        }

        return diffs;
    }

    /** 建立规范化签名 → ParsedAtom 的映射 */
    private Map<String, SwrlSyntaxValidator.ParsedAtom> buildSigToAtomMap(
            SwrlSimilarityCalculator.ParseResult pr) {
        Map<String, SwrlSyntaxValidator.ParsedAtom> map = new LinkedHashMap<>();
        List<String> sigs = new ArrayList<>();
        sigs.addAll(pr.getBodySignatures());
        sigs.addAll(pr.getHeadSignatures());
        List<SwrlSyntaxValidator.ParsedAtom> atoms = new ArrayList<>();
        atoms.addAll(pr.getBodyAtoms());
        atoms.addAll(pr.getHeadAtoms());
        for (int i = 0; i < Math.min(sigs.size(), atoms.size()); i++) {
            map.put(sigs.get(i), atoms.get(i));
        }
        return map;
    }

    /**
     * 调用 LLM Agent 评估两条规则的语义相似度，结果直接写入 pair
     */
    private void computeSemanticScore(SimilarRulePair pair, BusinessRule r1, BusinessRule r2, String model) {
        try {
            String prompt = buildSemanticComparePrompt(r1, r2);
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("query", prompt);
            if (model != null && !model.isBlank()) {
                request.put("model", model);
            }

            log.info("语义评分请求: {} vs {} model={}", r1.getName(), r2.getName(),
                    model != null ? model : "默认");
            String response = agentLLMService.callAgentChat(request);

            if (response == null || response.isBlank()) {
                log.warn("语义评分失败(Agent无响应): {} vs {}", r1.getName(), r2.getName());
                return;
            }

            log.info("语义评分响应({} 字符): {}", response.length(),
                    response.substring(0, Math.min(200, response.length())));

            // 尝试解析 JSON 响应
            String json = extractJson(response);
            if (json != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> result = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(json, Map.class);
                if (result.containsKey("semanticScore")) {
                    Object scoreObj = result.get("semanticScore");
                    double semScore = scoreObj instanceof Number
                            ? ((Number) scoreObj).doubleValue() : Double.parseDouble(scoreObj.toString());
                    pair.setSemanticScore(Math.max(0.0, Math.min(1.0, semScore)));
                }
                if (result.containsKey("explanation")) {
                    pair.setSemanticExplanation(result.get("explanation").toString());
                }
                log.info("语义评分成功: {} vs {} → score={}, explanation={}",
                        r1.getName(), r2.getName(), pair.getSemanticScore(),
                        pair.getSemanticExplanation() != null
                                ? pair.getSemanticExplanation().substring(0, Math.min(80, pair.getSemanticExplanation().length()))
                                : "null");
            } else {
                log.warn("语义评分JSON解析失败: {} vs {} — 响应前200字符: {}",
                        r1.getName(), r2.getName(),
                        response.substring(0, Math.min(200, response.length())));
            }
        } catch (Exception e) {
            log.warn("语义相似度评估异常: {} vs {} — {}", r1.getName(), r2.getName(), e.getMessage());
        }
    }

    /**
     * 构建语义比较的 LLM prompt（强制 JSON 输出，不依赖 agent format 参数）
     */
    private String buildSemanticComparePrompt(BusinessRule r1, BusinessRule r2) {
        return """
                你是一个 SWRL 规则语义分析专家。请比较以下两条规则的业务语义相似度。

                规则 A — 名称: %s
                描述: %s
                SWRL: %s

                规则 B — 名称: %s
                描述: %s
                SWRL: %s

                评分标准:
                - 1.0: 完全相同的业务逻辑
                - 0.8-0.9: 核心逻辑一致，仅参数略有差异
                - 0.6-0.7: 逻辑部分重叠，涉及相同的类和属性
                - 0.4-0.5: 涉及相同领域但逻辑不同
                - 0.2-0.3: 仅共享少量概念
                - 0.0-0.1: 语义完全无关

                你的回复必须是纯JSON，一行，不要markdown代码块，不要任何解释文字:
                {"semanticScore":0.85,"explanation":"两条规则都判断配电变压器的电压状态，区别在于A规则针对月数据B相，B规则针对日数据A相"}
                """.formatted(
                        r1.getName() != null ? r1.getName() : "",
                        r1.getDescription() != null ? r1.getDescription() : "",
                        r1.getSwrlRule() != null ? r1.getSwrlRule() : "",
                        r2.getName() != null ? r2.getName() : "",
                        r2.getDescription() != null ? r2.getDescription() : "",
                        r2.getSwrlRule() != null ? r2.getSwrlRule() : "");
    }

    /**
     * 从 LLM 响应中提取 JSON 对象
     */
    private String extractJson(String response) {
        if (response == null || response.isBlank()) return null;
        // 尝试直接解析
        String trimmed = response.trim();
        if (trimmed.startsWith("{")) {
            int end = trimmed.lastIndexOf("}");
            if (end > 0) return trimmed.substring(0, end + 1);
        }
        // 查找 ```json ... ``` 代码块
        int start = trimmed.indexOf("```json");
        if (start >= 0) {
            start = trimmed.indexOf("{", start);
            int end = trimmed.lastIndexOf("}");
            if (start >= 0 && end > start) return trimmed.substring(start, end + 1);
        }
        // 查找第一个 {...}
        int firstBrace = trimmed.indexOf("{");
        int lastBrace = trimmed.lastIndexOf("}");
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1);
        }
        return null;
    }

    /** 构建单个 diff 条目 */
    private SimilarRulePair.AtomDiffEntry buildDiffEntry(
            String signature, String status, String side,
            SwrlSyntaxValidator.ParsedAtom atom) {
        Map<String, Object> atomMap = atom != null
                ? new LinkedHashMap<>(atom.getFields())
                : new LinkedHashMap<>();
        if (atom != null) atomMap.put("type", atom.getType());
        return SimilarRulePair.AtomDiffEntry.builder()
                .signature(signature).status(status).side(side).atom(atomMap)
                .build();
    }
}
