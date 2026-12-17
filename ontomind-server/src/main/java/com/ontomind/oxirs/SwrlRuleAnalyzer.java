package com.ontomind.oxirs;

import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Analyzes the structure of SWRL rules from a Jena Model:
 * - Extracts body/head predicate URIs
 * - Classifies rule type (structural closure vs conditional derivation vs builtin)
 * - Estimates expansion ratio
 */
public class SwrlRuleAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(SwrlRuleAnalyzer.class);

    private static final String SWRL_NS = "http://www.w3.org/2003/11/swrl#";
    private static final String SWRLB_NS = "http://www.w3.org/2003/11/swrlb#";
    private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    private static final String OWL_NS = "http://www.w3.org/2002/07/owl#";
    private static final String RDFS_NS = "http://www.w3.org/2000/01/rdf-schema#";

    // Structural closure predicates (always FC)
    private static final Set<String> STRUCTURAL_PREDICATES = Set.of(
            RDFS_NS + "subClassOf",
            OWL_NS + "equivalentClass",
            OWL_NS + "equivalentProperty",
            OWL_NS + "sameAs",
            OWL_NS + "TransitiveProperty",
            OWL_NS + "SymmetricProperty",
            OWL_NS + "inverseOf"
    );

    // OxiRS BC 引擎（backward.rs 的 evaluate_builtin + NotEqual/GreaterThan/LessThan 独立变体）
    // 实际支持的 builtin 白名单。注意：BC 只有 GreaterThan/LessThan 独立变体，**没有**
    // greaterThanOrEqual/lessThanOrEqual（它们落到 Builtin 分支被静默丢弃）。白名单外的 builtin
    // （算术 add/subtract/multiply/divide、字符串 concat/substring/replace、聚合 count/sum/avg/min/max、
    // 日期时间 swrlx:dateAdd/dateDiff/now、以及 greaterThanOrEqual/lessThanOrEqual）必须强制 FC。
    public static final Set<String> BC_SUPPORTED_BUILTINS = Set.of(
            "equal", "notEqual", "bound", "unbound",
            "greaterThan", "lessThan",
            "eq", "ne", "gt", "lt"
    );

    private final Resource swrlImpType;
    private final Resource classAtomType;
    private final Resource dataPropAtomType;
    private final Resource indPropAtomType;
    private final Resource builtinAtomType;
    private final Resource variableType;
    private final Property swrlBody;
    private final Property swrlHead;
    private final Property classPred;
    private final Property propertyPred;
    private final Property builtinAttr;
    private final Property arg1;
    private final Property rdfFirst;
    private final Property rdfRest;
    private final Resource rdfNil;

    public SwrlRuleAnalyzer() {
        this.swrlImpType = ResourceFactory.createResource(SWRL_NS + "Imp");
        this.classAtomType = ResourceFactory.createResource(SWRL_NS + "ClassAtom");
        this.dataPropAtomType = ResourceFactory.createResource(SWRL_NS + "DatavaluedPropertyAtom");
        this.indPropAtomType = ResourceFactory.createResource(SWRL_NS + "IndividualPropertyAtom");
        this.builtinAtomType = ResourceFactory.createResource(SWRL_NS + "BuiltinAtom");
        this.variableType = ResourceFactory.createResource(SWRL_NS + "Variable");
        this.swrlBody = ResourceFactory.createProperty(SWRL_NS + "body");
        this.swrlHead = ResourceFactory.createProperty(SWRL_NS + "head");
        this.classPred = ResourceFactory.createProperty(SWRL_NS + "classPredicate");
        this.propertyPred = ResourceFactory.createProperty(SWRL_NS + "propertyPredicate");
        this.builtinAttr = ResourceFactory.createProperty(SWRL_NS + "builtin");
        this.arg1 = ResourceFactory.createProperty(SWRL_NS + "argument1");
        this.rdfFirst = ResourceFactory.createProperty(RDF_NS + "first");
        this.rdfRest = ResourceFactory.createProperty(RDF_NS + "rest");
        this.rdfNil = ResourceFactory.createResource(RDF_NS + "nil");
    }

    /**
     * Analyzes all SWRL Imps in the model and returns rule profiles.
     */
    public List<RuleProfile> analyze(Model model) {
        List<Resource> swrlImps = model.listResourcesWithProperty(RDF.type, swrlImpType).toList();
        List<RuleProfile> profiles = new ArrayList<>();

        for (Resource swrlImp : swrlImps) {
            try {
                RuleProfile profile = analyzeSingle(swrlImp, model);
                if (profile != null) {
                    profiles.add(profile);
                }
            } catch (Exception e) {
                log.warn("[SwrlAnalyzer] Failed to analyze rule {}: {}",
                        swrlImp.getURI(), e.getMessage());
            }
        }
        log.info("[SwrlAnalyzer] Analyzed {} SWRL rules", profiles.size());
        return profiles;
    }

    private RuleProfile analyzeSingle(Resource swrlImp, Model model) {
        String ruleId = swrlImp.getURI() != null ? swrlImp.getURI() : swrlImp.getId().toString();
        String ruleName = extractSwrlRuleName(swrlImp);

        // Extract SWRL text from label or rdfs:comment
        String swrlText = extractSwrlText(swrlImp);

        List<Resource> bodyAtoms = traverseRdfList(model, swrlImp.getProperty(swrlBody));
        List<Resource> headAtoms = traverseRdfList(model, swrlImp.getProperty(swrlHead));

        Set<String> bodyPredicates = new HashSet<>();
        Set<String> headPredicates = new HashSet<>();
        boolean hasBuiltin = false;
        boolean hasBcUnsupportedBuiltin = false;

        for (Resource atom : bodyAtoms) {
            if (model.contains(atom, RDF.type, builtinAtomType)) {
                hasBuiltin = true;
                Statement builtinStmt = atom.getProperty(builtinAttr);
                if (builtinStmt != null && builtinStmt.getObject().isURIResource()) {
                    String builtinUri = builtinStmt.getObject().asResource().getURI();
                    bodyPredicates.add(builtinUri);
                    // 白名单外的 builtin（算术/字符串/聚合/日期时间）在 BC 里被静默丢弃 → 必须强制 FC
                    if (!BC_SUPPORTED_BUILTINS.contains(builtinShortName(builtinUri))) {
                        hasBcUnsupportedBuiltin = true;
                    }
                } else {
                    // 畸形 builtin（缺 swrl:builtin 谓词或 object 非 URI）→ 无法确认 BC 是否支持，
                    // 保守标记为「BC 不支持」强制 FC，避免 BC 静默丢弃。
                    hasBcUnsupportedBuiltin = true;
                }
            } else {
                extractPredicate(model, atom, bodyPredicates);
            }
        }

        for (Resource atom : headAtoms) {
            extractPredicate(model, atom, headPredicates);
        }

        RuleProfile.RuleType type = classifyRuleType(bodyPredicates, headPredicates);
        RuleProfile profile = new RuleProfile(ruleId, ruleName, swrlText, type);
        profile.getBodyPredicates().addAll(bodyPredicates);
        profile.getHeadPredicates().addAll(headPredicates);

        // 自连接检测：同一类谓词绑定 ≥2 个不同变量（如 ?a rdf:type C、?b rdf:type C）→ 笛卡尔积 O(N²)，
        // 即便带 notEqual/equal 等 builtin 也不能判为「低扩张 FC 安全」，否则 Jena 前向推理会组合爆炸。
        profile.setSelfJoin(detectSelfJoin(bodyAtoms, model));
        // 记录 body 是否含 builtin：BC 引擎会把 equal/notEqual 等约束静默丢弃，分类器须据此避免把带 builtin 的自连接规则判 BC。
        profile.setHasBuiltin(hasBuiltin);
        // 记录 body 是否含「BC 不支持的 builtin」（算术/字符串/聚合/日期时间）→ 分类器据此强制 FC
        profile.setHasBcUnsupportedBuiltin(hasBcUnsupportedBuiltin);

        if (hasBuiltin) {
            profile.setExpansionRatio(estimateBuiltinExpansion(bodyPredicates, headPredicates, bodyAtoms, model));
        }
        if (type == RuleProfile.RuleType.STRUCTURAL_CLOSURE) {
            profile.setExpansionRatio(1.0);
        }
        if (type == RuleProfile.RuleType.CONDITIONAL_DERIVATION && !hasBuiltin) {
            profile.setExpansionRatio(estimateConditionalExpansion(bodyPredicates, headPredicates, model));
        }

        return profile;
    }

    private void extractPredicate(Model model, Resource atom, Set<String> predicates) {
        if (model.contains(atom, RDF.type, classAtomType)) {
            Statement stmt = atom.getProperty(classPred);
            if (stmt != null && stmt.getObject().isURIResource()) {
                predicates.add(stmt.getObject().asResource().getURI());
            }
        } else if (model.contains(atom, RDF.type, dataPropAtomType)
                || model.contains(atom, RDF.type, indPropAtomType)) {
            Statement stmt = atom.getProperty(propertyPred);
            if (stmt != null && stmt.getObject().isURIResource()) {
                predicates.add(stmt.getObject().asResource().getURI());
            }
        }
    }

    private RuleProfile.RuleType classifyRuleType(Set<String> bodyPreds, Set<String> headPreds) {
        boolean bodyHasStructural = bodyPreds.stream().anyMatch(STRUCTURAL_PREDICATES::contains);
        boolean headHasStructural = headPreds.stream().anyMatch(STRUCTURAL_PREDICATES::contains);

        if (bodyHasStructural || headHasStructural) {
            return RuleProfile.RuleType.STRUCTURAL_CLOSURE;
        }
        if (!bodyPreds.isEmpty() && bodyPreds.stream().anyMatch(p -> p.startsWith(SWRLB_NS))) {
            return RuleProfile.RuleType.BUILTIN;
        }
        return RuleProfile.RuleType.CONDITIONAL_DERIVATION;
    }

    private double estimateConditionalExpansion(Set<String> bodyPreds, Set<String> headPreds, Model model) {
        // Conservative estimate: if head has more predicates than body, expansion > 1
        if (headPreds.isEmpty() || bodyPreds.isEmpty()) return 1.0;
        return (double) headPreds.size() / Math.max(1, bodyPreds.size());
    }

    private double estimateBuiltinExpansion(Set<String> bodyPreds, Set<String> headPreds,
                                             List<Resource> bodyAtoms, Model model) {
        // Builtins like swrlb:greaterThan typically don't expand
        // Builtins like swrlb:add/swrlb:multiply can be expensive
        for (Resource atom : bodyAtoms) {
            Statement builtinStmt = atom.getProperty(builtinAttr);
            if (builtinStmt != null && builtinStmt.getObject().isURIResource()) {
                String builtinUri = builtinStmt.getObject().asResource().getURI();
                if (builtinUri.contains("greaterThan") || builtinUri.contains("lessThan")
                        || builtinUri.contains("equal") || builtinUri.contains("notEqual")) {
                    return 1.0;
                }
                if (builtinUri.contains("add") || builtinUri.contains("multiply")
                        || builtinUri.contains("concat")) {
                    return 5.0;
                }
            }
        }
        return 3.0;
    }

    /**
     * 检测 body 中的自连接：同一类谓词（swrl:classPredicate）被 ≥2 个<b>不同变量</b>绑定。
     * 例如 {@code (?a rdf:type :C) (?b rdf:type :C)} 是笛卡尔积 O(N²)；只有常量或同一变量重复则不算。
     */
    private boolean detectSelfJoin(List<Resource> bodyAtoms, Model model) {
        Map<String, Set<String>> classVars = new java.util.HashMap<>();
        for (Resource atom : bodyAtoms) {
            if (!model.contains(atom, RDF.type, classAtomType)) {
                continue;
            }
            Statement classStmt = atom.getProperty(classPred);
            if (classStmt == null || !classStmt.getObject().isURIResource()) {
                continue;
            }
            String clsIri = classStmt.getObject().asResource().getURI();
            Statement arg1Stmt = atom.getProperty(arg1);
            if (arg1Stmt == null || !arg1Stmt.getObject().isResource()) {
                continue;
            }
            String varKey = variableIdentity(arg1Stmt.getObject().asResource(), model);
            if (varKey == null) {
                continue; // 常量个体，非变量，不参与自连接判定
            }
            classVars.computeIfAbsent(clsIri, k -> new java.util.HashSet<>()).add(varKey);
        }
        for (Set<String> vars : classVars.values()) {
            if (vars.size() >= 2) {
                return true;
            }
        }
        return false;
    }

    /** 提取 builtin URI 的 short name（swrlb:add / http://...#add → add），用于比对 BC 支持白名单。 */
    private String builtinShortName(String uri) {
        if (uri == null) return "";
        int hash = uri.lastIndexOf('#');
        int slash = uri.lastIndexOf('/');
        int sep = Math.max(hash, slash);
        return sep >= 0 && sep < uri.length() - 1 ? uri.substring(sep + 1) : uri;
    }

    /** 返回变量的稳定标识（URI/匿名标签）；非变量（命名个体常量）返回 null。 */
    private String variableIdentity(Resource res, Model model) {
        if (model.contains(res, RDF.type, variableType)) {
            return res.getURI() != null ? res.getURI() : res.getId().getLabelString();
        }
        if (res.isAnon()) {
            return res.getId().getLabelString();
        }
        String uri = res.getURI();
        if (uri != null && (uri.contains("/variable#") || uri.contains("/Variable#"))) {
            return uri;
        }
        // ★ LLM Protégé 约定：local name 以 Var_ 开头视为变量（如 :Var_score），
        //   缺 swrl:Variable 声明时兜底，避免被当成命名个体常量导致自连接/分类误判。
        if (uri != null) {
            int hash = uri.lastIndexOf('#');
            int slash = uri.lastIndexOf('/');
            int sep = Math.max(hash, slash);
            String local = sep >= 0 && sep < uri.length() - 1 ? uri.substring(sep + 1) : uri;
            if (local.startsWith("Var_")) {
                return uri;
            }
        }
        return null;
    }

    private String extractSwrlRuleName(Resource swrlImp) {
        Statement labelStmt = swrlImp.getProperty(RDFS.label);
        if (labelStmt != null) return labelStmt.getObject().toString();
        Statement commentStmt = swrlImp.getProperty(RDFS.comment);
        if (commentStmt != null) return commentStmt.getObject().toString();
        if (swrlImp.getURI() != null) {
            String uri = swrlImp.getURI();
            return uri.substring(uri.lastIndexOf('#') + 1);
        }
        return swrlImp.getId().toString();
    }

    private String extractSwrlText(Resource swrlImp) {
        Statement labelStmt = swrlImp.getProperty(RDFS.label);
        if (labelStmt != null) return labelStmt.getObject().toString();
        if (swrlImp.getURI() != null) return swrlImp.getURI();
        return "";
    }

    private List<Resource> traverseRdfList(Model model, Statement listStmt) {
        List<Resource> items = new ArrayList<>();
        if (listStmt == null) return items;
        Resource current = listStmt.getResource();
        // 防御环状 rdf:List：visited 集合记录已遍历节点，rest 指回已访问节点时立即中断，
        // 避免 malformed/自指 rdf:List 导致无限循环（ArrayList 无界增长 → OOM）。
        Set<Resource> visited = new HashSet<>();
        List<Resource> chain = new ArrayList<>();
        while (current != null && !current.equals(rdfNil) && visited.add(current)) {
            chain.add(current);
            Statement firstStmt = current.getProperty(rdfFirst);
            if (firstStmt != null && firstStmt.getObject().isResource()) {
                items.add(firstStmt.getObject().asResource());
            }
            Statement restStmt = current.getProperty(rdfRest);
            current = (restStmt != null && restStmt.getObject().isResource())
                    ? restStmt.getObject().asResource() : null;
        }
        if (current != null && !current.equals(rdfNil)) {
            // visited.add 返回 false → 检测到环，已截断；打印完整链与环回节点便于定位坏规则
            log.warn("[SwrlAnalyzer] 检测到环状 rdf:List（规则 {} 的 body/head）：链 {} -> 环回到 {}，已截断遍历防止 OOM",
                    listStmt != null ? listStmt.getSubject() : "?", chain, current);
        }
        return items;
    }
}
