package com.ontomind.iam;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.iam.model.IamAudit;
import com.ontomind.iam.repository.IamAuditRepository;
import lombok.RequiredArgsConstructor;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.core.TriplePath;
import org.apache.jena.sparql.modify.request.UpdateDataDelete;
import org.apache.jena.sparql.modify.request.UpdateDataInsert;
import org.apache.jena.sparql.modify.request.UpdateDeleteWhere;
import org.apache.jena.sparql.modify.request.UpdateModify;
import org.apache.jena.update.Update;
import org.apache.jena.update.UpdateRequest;
import org.apache.jena.sparql.expr.E_Exists;
import org.apache.jena.sparql.expr.E_NotExists;
import org.apache.jena.sparql.expr.Expr;
import org.apache.jena.sparql.algebra.Algebra;
import org.apache.jena.sparql.algebra.Op;
import org.apache.jena.sparql.core.Var;
import org.apache.jena.sparql.util.ExprUtils;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.sparql.syntax.Element;
import org.apache.jena.sparql.syntax.ElementFilter;
import org.apache.jena.sparql.syntax.ElementGroup;
import org.apache.jena.sparql.syntax.ElementNamedGraph;
import org.apache.jena.sparql.syntax.ElementPathBlock;
import org.apache.jena.sparql.syntax.ElementSubQuery;
import org.apache.jena.sparql.syntax.ElementTriplesBlock;
import org.apache.jena.sparql.syntax.ElementVisitorBase;
import org.apache.jena.sparql.syntax.ElementWalker;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * SPARQL 访问守卫：授权判定 + 谓词级 deny-list 改写。
 * <p>谓词过滤 fail-closed：改写失败则拒绝查询，绝不静默泄漏被禁谓词。支持通配 {@code *#}（STRSTARTS）。</p>
 */
@Component
@RequiredArgsConstructor
public class SparqlGuard {

    private final CurrentSubject currentSubject;
    private final PolicyDecisionPoint policyDecisionPoint;
    private final IamAuditRepository auditRepository;

    public void checkRead(String tenantId) {
        Subject subject = currentSubject.resolve();
        denyIfNeeded(subject, Action.READ, "tenant:" + tenantId,
                policyDecisionPoint.decide(subject, Action.READ, Resource.tenant(tenantId)));
    }

    /**
     * 实例级读授权：单实例 SPARQL 查询入口按 graphUri 判定 READ。
     * <p>资源祖先链 instance → tenant → organization，因此租户级/组织级授权同样命中；
     * 仅持有其它实例授权的主体在此被拒（堵住「租户级放行 + 实例级授权未生效」的横向越权）。</p>
     * <p>graphUri 未映射到租户（非实例图，如 jenaModelName/兜底 graphUri）时才回退租户级判定，
     * 避免误拒组织/租户级授权；已映射则尊重实例级判定（含实例级显式 DENY，防止回退放宽隔离）。</p>
     */
    public void checkInstanceRead(String tenantId, String graphUri) {
        Subject subject = currentSubject.resolve();
        Decision instanceDecision = policyDecisionPoint.decide(subject, Action.READ, Resource.instance(graphUri));
        if (instanceDecision.allow()) {
            return;
        }
        if (policyDecisionPoint.resolveGraphTenant(graphUri).isEmpty()) {
            // 非实例图（无租户归属）→ 回退租户级判定
            denyIfNeeded(subject, Action.READ, "tenant:" + tenantId,
                    policyDecisionPoint.decide(subject, Action.READ, Resource.tenant(tenantId)));
        } else {
            denyIfNeeded(subject, Action.READ, "instance:" + graphUri, instanceDecision);
        }
    }

    /**
     * 实例级写授权：单实例 SPARQL Update 入口按 graphUri 判定 WRITE。
     * <p>资源祖先链 instance → tenant → organization，与 {@link #checkInstanceRead} 同口径，
     * 堵住「租户级写放行但实例级授权未生效」的横向越权。</p>
     */
    public void checkInstanceWrite(String tenantId, String graphUri) {
        Subject subject = currentSubject.resolve();
        Decision instanceDecision = policyDecisionPoint.decide(subject, Action.WRITE, Resource.instance(graphUri));
        if (instanceDecision.allow()) {
            return;
        }
        if (policyDecisionPoint.resolveGraphTenant(graphUri).isEmpty()) {
            denyIfNeeded(subject, Action.WRITE, "tenant:" + tenantId,
                    policyDecisionPoint.decide(subject, Action.WRITE, Resource.tenant(tenantId)));
        } else {
            denyIfNeeded(subject, Action.WRITE, "instance:" + graphUri, instanceDecision);
        }
    }

    public void checkWrite(String tenantId) {
        Subject subject = currentSubject.resolve();
        denyIfNeeded(subject, Action.WRITE, "tenant:" + tenantId,
                policyDecisionPoint.decide(subject, Action.WRITE, Resource.tenant(tenantId)));
    }

    /** 主体是否可写某租户（不抛异常，供前端按权限收窄 SQL 执行窗口为只读 SELECT）。 */
    public boolean canWrite(String tenantId) {
        Subject subject = currentSubject.resolve();
        return policyDecisionPoint.decide(subject, Action.WRITE, Resource.tenant(tenantId)).allow();
    }

    /** 主体是否可读某租户（不抛异常，供前端判断数据源可见性）。 */
    public boolean canRead(String tenantId) {
        Subject subject = currentSubject.resolve();
        return policyDecisionPoint.decide(subject, Action.READ, Resource.tenant(tenantId)).allow();
    }

    /**
     * 主体是否可读某实例图（不抛异常，供 list_ontologies 等列表类工具过滤可见实例）。
     * <p>判定口径与 {@link #checkInstanceRead} 一致：实例级祖先链优先，非实例图回退租户级。</p>
     */
    public boolean canReadInstance(String tenantId, String graphUri) {
        Subject subject = currentSubject.resolve();
        Decision d = policyDecisionPoint.decide(subject, Action.READ, Resource.instance(graphUri));
        if (d.allow()) {
            return true;
        }
        if (policyDecisionPoint.resolveGraphTenant(graphUri).isEmpty()) {
            return policyDecisionPoint.decide(subject, Action.READ, Resource.tenant(tenantId)).allow();
        }
        return false;
    }

    /**
     * 图级读限制：对 dataset 级查询，按主体可读图集合限定。
     * <ul>
     *   <li>租户级/组织级授权 → 不限制（返回原查询）；</li>
     *   <li>实例级授权 → 裸查询注入 FROM、GRAPH ?g 注入 FILTER、GRAPH &lt;常量&gt; 校验成员。</li>
     * </ul>
     */
    public String applyGraphRestriction(String sparql, String tenantId) {
        Subject subject = currentSubject.resolve();
        Set<String> allowed = policyDecisionPoint.resolveReadableGraphs(subject, tenantId);
        if (allowed == null) {
            return sparql;
        }
        if (allowed.isEmpty()) {
            throw new BusinessException(403, "无权限访问该租户数据");
        }
        try {
            Query query = QueryFactory.create(sparql);
            Set<String> graphVars = new LinkedHashSet<>();
            Set<String> constantGraphs = new LinkedHashSet<>();
            ElementWalker.walk(query.getQueryPattern(), new ElementVisitorBase() {
                @Override
                public void visit(ElementNamedGraph el) {
                    Node n = el.getGraphNameNode();
                    if (n != null) {
                        if (n.isVariable()) {
                            graphVars.add(n.getName());
                        } else if (n.isURI()) {
                            constantGraphs.add(n.getURI());
                        }
                    }
                }
            });

            for (String cg : constantGraphs) {
                if (!allowed.contains(cg)) {
                    throw new BusinessException(403, "无权访问命名图：" + cg);
                }
            }

            if (!graphVars.isEmpty()) {
                String uris = allowed.stream().map(u -> "<" + u + ">").collect(Collectors.joining(", "));
                Element pattern = query.getQueryPattern();
                ElementGroup group = (pattern instanceof ElementGroup g) ? g : null;
                for (String var : graphVars) {
                    Expr expr = ExprUtils.parse("?" + var + " IN (" + uris + ")", query.getPrefixMapping());
                    group = addFilter(query, pattern, group, expr);
                }
            } else if (query.getGraphURIs().isEmpty() && query.getNamedGraphURIs().isEmpty()) {
                for (String g : allowed) {
                    query.addGraphURI(g);
                }
            }
            return query.serialize();
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500, "图限制改写失败，已拒绝查询");
        }
    }

    /**
     * 谓词级限制改写：自动探测 BGP 谓词变量，注入 FILTER 排除被禁谓词 / 限定允许谓词。
     * <ul>
     *   <li>DENY 精确 URI 走 {@code !(?p IN (...))}，通配 {@code *#} 走 {@code !STRSTARTS(STR(?p), ...)}；</li>
     *   <li>ALLOW 走 {@code (?p IN (...) || 结构化命名空间)}——rdf/rdfs/owl 结构化谓词始终可见，仅收窄业务数据属性。</li>
     * </ul>
     * 改写失败 fail-closed（拒绝），不静默返回原始查询。
     */
    public String applyPredicateFilter(String sparql, String tenantId, String graphUri) {
        Subject subject = currentSubject.resolve();
        Restrictions r = resolveRestrictions(subject, tenantId, graphUri);
        return applyPredicateFilterCore(sparql, r.deniedPredicates(), r.allowedPredicates());
    }

    /** 谓词级改写核心（入参为已解析的拒绝/允许名单，供单实例与数据集级复用）。 */
    private String applyPredicateFilterCore(String sparql, Set<String> denied, Set<String> allowed) {
        if ((denied == null || denied.isEmpty()) && (allowed == null || allowed.isEmpty())) {
            return sparql;
        }

        List<String> exactUris = new ArrayList<>();
        List<String> prefixes = new ArrayList<>();
        for (String p : denied) {
            if (p.endsWith("*")) {
                prefixes.add(p.substring(0, p.length() - 1));
            } else {
                exactUris.add(p);
            }
        }

        try {
            Query query = QueryFactory.create(sparql);
            // 常量谓词命中 deny-list（或 ALLOW 白名单未放行）时：查询显式引用受限谓词，
            // 无谓词变量可下推，抛出「无权限」业务异常——前端实例浏览侧捕获后展示空，
            // chat 侧经 MCP 工具把异常消息回传 LLM，使其在回答中说明「因权限限制无法读取」。
            for (String constant : collectPredicateConstants(query)) {
                if (predicateDenied(constant, denied)) {
                    throw new BusinessException(403, "无权读取受限谓词: " + constant);
                }
                if (!allowed.isEmpty() && !predicateAllowed(constant, allowed)) {
                    throw new BusinessException(403, "无权读取受限谓词: " + constant);
                }
            }
            Set<String> predicateVars = collectPredicateVariables(query);
            if (predicateVars.isEmpty()) {
                // 既无谓词变量、也无常量命中受限谓词 → 查询不触及受限谓词，原样放行
                return sparql;
            }
            Element pattern = query.getQueryPattern();
            ElementGroup group = (pattern instanceof ElementGroup g) ? g : null;
            for (String var : predicateVars) {
                String v = "?" + var;
                if (!exactUris.isEmpty()) {
                    String uris = exactUris.stream().map(u -> "<" + u + ">").collect(Collectors.joining(", "));
                    group = addFilter(query, pattern, group, ExprUtils.parse("!(" + v + " IN (" + uris + "))", query.getPrefixMapping()));
                }
                for (String prefix : prefixes) {
                    group = addFilter(query, pattern, group, ExprUtils.parse("!STRSTARTS(STR(" + v + "), \"" + prefix + "\")", query.getPrefixMapping()));
                }
                if (!allowed.isEmpty()) {
                    group = addFilter(query, pattern, group, ExprUtils.parse(buildAllowedPredicateExpr(v, allowed), query.getPrefixMapping()));
                }
            }
            return query.serialize();
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            // fail-closed：改写异常拒绝，不静默泄漏
            throw new BusinessException(500, "谓词过滤改写失败，已拒绝查询");
        }
    }

    private ElementGroup addFilter(Query query, Element pattern, ElementGroup group, Expr expr) {
        if (group != null) {
            group.addElementFilter(new ElementFilter(expr));
            return group;
        }
        ElementGroup g = new ElementGroup();
        g.addElement(pattern);
        g.addElementFilter(new ElementFilter(expr));
        query.setQueryPattern(g);
        return g;
    }

    /** 解析主体对 (tenantId, graphUri) 的谓词/类限制（拒绝名单 + 允许名单）：实例级祖先链优先，非实例图回退租户级。 */
    private Restrictions resolveRestrictions(Subject subject, String tenantId, String graphUri) {
        Decision d = policyDecisionPoint.decide(subject, Action.READ, Resource.instance(graphUri));
        Set<String> deniedPredicates = d.deniedPredicates();
        Set<String> deniedClasses = d.deniedClasses();
        Set<String> allowedPredicates = d.allowedPredicates();
        Set<String> allowedClasses = d.allowedClasses();
        if (policyDecisionPoint.resolveGraphTenant(graphUri).isEmpty()) {
            Decision t = policyDecisionPoint.decide(subject, Action.READ, Resource.tenant(tenantId));
            if (deniedPredicates == null || deniedPredicates.isEmpty()) {
                deniedPredicates = t.deniedPredicates();
            }
            if (deniedClasses == null || deniedClasses.isEmpty()) {
                deniedClasses = t.deniedClasses();
            }
            if (allowedPredicates == null || allowedPredicates.isEmpty()) {
                allowedPredicates = t.allowedPredicates();
            }
            if (allowedClasses == null || allowedClasses.isEmpty()) {
                allowedClasses = t.allowedClasses();
            }
        }
        return new Restrictions(deniedPredicates, deniedClasses, allowedPredicates, allowedClasses);
    }

    /** 谓词/类限制结果（拒绝名单 + 允许名单）。 */
    private record Restrictions(Set<String> deniedPredicates, Set<String> deniedClasses,
                                Set<String> allowedPredicates, Set<String> allowedClasses) {
    }

    /** rdf/rdfs/owl 结构化命名空间：ALLOW 白名单下这些谓词始终可见（识别实例、展示标签、schema 结构）。 */
    private static final List<String> STRUCTURAL_NS = List.of(
            "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
            "http://www.w3.org/2000/01/rdf-schema#",
            "http://www.w3.org/2002/07/owl#");

    private boolean isStructuralPredicate(String predicate) {
        for (String ns : STRUCTURAL_NS) {
            if (predicate.startsWith(ns)) {
                return true;
            }
        }
        return false;
    }

    /** ALLOW 白名单下谓词是否可见：命中白名单或属于结构化命名空间。 */
    private boolean predicateAllowed(String predicate, Set<String> allowed) {
        if (allowed.contains(predicate)) {
            return true;
        }
        return isStructuralPredicate(predicate);
    }

    /** 构造 ALLOW 谓词 FILTER 表达式：{@code (?p IN (允许列表) || STRSTARTS 结构化命名空间...)}。 */
    private String buildAllowedPredicateExpr(String var, Set<String> allowed) {
        StringBuilder sb = new StringBuilder("(");
        if (!allowed.isEmpty()) {
            String uris = allowed.stream().map(u -> "<" + u + ">").collect(Collectors.joining(", "));
            sb.append(var).append(" IN (").append(uris).append(")");
        }
        for (String ns : STRUCTURAL_NS) {
            if (sb.length() > 1) {
                sb.append(" || ");
            }
            sb.append("STRSTARTS(STR(").append(var).append("), \"").append(ns).append("\")");
        }
        return sb.append(")").toString();
    }

    /** 探测 BGP 中出现在谓词位置的变量名（如 ?p）。 */
    private Set<String> collectPredicateVariables(Query query) {
        Set<String> vars = new LinkedHashSet<>();
        ElementWalker.walk(query.getQueryPattern(), new ElementVisitorBase() {
            @Override
            public void visit(ElementTriplesBlock el) {
                Iterator<Triple> it = el.patternElts();
                while (it.hasNext()) {
                    Node p = it.next().getPredicate();
                    if (p != null && p.isVariable()) {
                        vars.add(p.getName());
                    }
                }
            }

            @Override
            public void visit(ElementPathBlock el) {
                Iterator<TriplePath> it = el.patternElts();
                while (it.hasNext()) {
                    Node p = it.next().getPredicate();
                    if (p != null && p.isVariable()) {
                        vars.add(p.getName());
                    }
                }
            }

            @Override
            public void visit(ElementSubQuery el) {
                ElementWalker.walk(el.getQuery().getQueryPattern(), this);
            }
        });
        return vars;
    }

    /** 探测 BGP 中出现在谓词位置的常量 URI（如 <http://ontomind.org/ontology#hasScore>，含 rdf:type 即 a）。 */
    private Set<String> collectPredicateConstants(Query query) {
        Set<String> uris = new LinkedHashSet<>();
        ElementWalker.walk(query.getQueryPattern(), new ElementVisitorBase() {
            @Override
            public void visit(ElementTriplesBlock el) {
                Iterator<Triple> it = el.patternElts();
                while (it.hasNext()) {
                    Node p = it.next().getPredicate();
                    if (p != null && p.isURI()) {
                        uris.add(p.getURI());
                    }
                }
            }

            @Override
            public void visit(ElementPathBlock el) {
                Iterator<TriplePath> it = el.patternElts();
                while (it.hasNext()) {
                    Node p = it.next().getPredicate();
                    if (p != null && p.isURI()) {
                        uris.add(p.getURI());
                    }
                }
            }

            @Override
            public void visit(ElementSubQuery el) {
                ElementWalker.walk(el.getQuery().getQueryPattern(), this);
            }
        });
        return uris;
    }

    /**
     * 类级限制改写：
     * <ul>
     *   <li>DENY：对 BGP 中每个主体变量注入 {@code FILTER NOT EXISTS { ?s rdf:type ?t . FILTER(?t IN (被禁类)) }}，
     *       排除属于被禁类的实例数据（NOT EXISTS 在非实例主体上天然为真，无害）。</li>
     *   <li>ALLOW：仅对「是 {@code rdf:type/a} 主体的实例变量」注入 {@code FILTER EXISTS { ?s rdf:type ?t . FILTER(?t IN (允许类)) }}，
     *       只保留允许类的实例。EXISTS 若误加到类位置主体会把类当实例过滤掉，故只作用于带类型三元的实例主体。</li>
     * </ul>
     * 改写失败 fail-closed。
     */
    public String applyClassFilter(String sparql, String tenantId, String graphUri) {
        Subject subject = currentSubject.resolve();
        Restrictions r = resolveRestrictions(subject, tenantId, graphUri);
        return applyClassFilterCore(sparql, r.deniedClasses(), r.allowedClasses());
    }

    /** 类级改写核心（入参为已解析的拒绝/允许类名单，供单实例与数据集级复用）。 */
    private String applyClassFilterCore(String sparql, Set<String> deniedClasses, Set<String> allowedClasses) {
        if ((deniedClasses == null || deniedClasses.isEmpty()) && (allowedClasses == null || allowedClasses.isEmpty())) {
            return sparql;
        }
        try {
            Query query = QueryFactory.create(sparql);
            Element pattern = query.getQueryPattern();
            ElementGroup group = (pattern instanceof ElementGroup g) ? g : null;
            if (deniedClasses != null && !deniedClasses.isEmpty()) {
                Set<String> subjectVars = collectSubjectVariables(query);
                for (String var : subjectVars) {
                    group = addDeniedClassFilter(query, pattern, group, var, deniedClasses);
                }
            }
            if (allowedClasses != null && !allowedClasses.isEmpty()) {
                Set<String> instanceVars = collectInstanceSubjectVariables(query);
                for (String var : instanceVars) {
                    group = addAllowedClassFilter(query, pattern, group, var, allowedClasses);
                }
            }
            return query.serialize();
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500, "类过滤改写失败，已拒绝查询");
        }
    }

    /**
     * 按 IAM 类级限制过滤「按类实例统计」（classStats 的 {@code type} 字段）。
     * <p>DENY 隐藏被禁类（含「*」全类隐藏），ALLOW 只保留放行类；无类级限制时原样返回。
     * 用于概览统计侧栏与实例数据浏览的按类统计——持久化统计是无 IAM 上下文的离线值，
     * 若不在读侧过滤，被 DENY 的类（及其计数）仍会出现在侧栏，与实例表「该类被隐藏」自相矛盾。</p>
     */
    public List<Map<String, String>> filterClassStats(List<Map<String, String>> classStats, String tenantId, String graphUri) {
        if (classStats == null || classStats.isEmpty()) {
            return classStats;
        }
        Subject subject = currentSubject.resolve();
        Restrictions r = resolveRestrictions(subject, tenantId, graphUri);
        Set<String> denied = r.deniedClasses();
        Set<String> allowed = r.allowedClasses();
        if ((denied == null || denied.isEmpty()) && (allowed == null || allowed.isEmpty())) {
            return classStats;
        }
        // 类级「全选」（DENY *）：隐藏所有有类型实例 → 侧栏为空
        if (denied != null && denied.contains("*")) {
            return List.of();
        }
        List<Map<String, String>> out = new ArrayList<>();
        for (Map<String, String> row : classStats) {
            String type = row.get("type");
            if (type == null || type.isBlank()) {
                continue;
            }
            if (denied != null && denied.contains(type)) {
                continue;
            }
            if (allowed != null && !allowed.isEmpty() && !allowed.contains(type)) {
                continue;
            }
            out.add(row);
        }
        return out;
    }

    /**
     * 按 IAM 谓词级限制过滤「业务属性频次统计」（propertyStats 的 {@code property} 字段）。
     * <p>DENY 隐藏被禁谓词（含前缀通配 {@code ns#*}），ALLOW 只保留放行谓词（结构化谓词始终可见）。
     * 与 {@link #filterClassStats} 同口径，用于 MCP 聚合拦截/本体概览直接合成持久化统计时的读侧过滤。</p>
     */
    public List<Map<String, String>> filterPredicateStats(List<Map<String, String>> propStats, String tenantId, String graphUri) {
        if (propStats == null || propStats.isEmpty()) {
            return propStats;
        }
        Subject subject = currentSubject.resolve();
        Restrictions r = resolveRestrictions(subject, tenantId, graphUri);
        Set<String> denied = r.deniedPredicates();
        Set<String> allowed = r.allowedPredicates();
        if ((denied == null || denied.isEmpty()) && (allowed == null || allowed.isEmpty())) {
            return propStats;
        }
        List<Map<String, String>> out = new ArrayList<>();
        for (Map<String, String> row : propStats) {
            String prop = row.get("property");
            if (prop == null || prop.isBlank()) {
                continue;
            }
            if (denied != null && predicateDenied(prop, denied)) {
                continue;
            }
            if (allowed != null && !allowed.isEmpty() && !predicateAllowed(prop, allowed)) {
                continue;
            }
            out.add(row);
        }
        return out;
    }

    /**
     * 数据集级查询的谓词/类级限制（fail-closed）。
     * <p>谓词/类策略是 per-instance 的，跨图 union 查询无法用单个 FILTER 精确表达，故：</p>
     * <ul>
     *   <li>DENY：取各可读图拒绝名单的并集全局应用（只会多隐藏、不泄漏，fail-closed）；</li>
     *   <li>ALLOW：任一所读图存在白名单即无法安全合并，直接拒绝，引导改用单实例查询。</li>
     * </ul>
     */
    public String applyDatasetPredicateClassFilter(String sparql, String tenantId) {
        Subject subject = currentSubject.resolve();
        Set<String> graphs = policyDecisionPoint.resolveReadableGraphs(subject, tenantId);
        if (graphs == null) {
            graphs = policyDecisionPoint.resolveAllTenantGraphs(tenantId);
        }
        if (graphs == null || graphs.isEmpty()) {
            return sparql; // 无可读图（applyGraphRestriction 已对空权限抛 403）；无图也无可限制
        }
        Set<String> deniedPredicates = new HashSet<>();
        Set<String> deniedClasses = new HashSet<>();
        for (String g : graphs) {
            Restrictions r = resolveRestrictions(subject, tenantId, g);
            if ((r.allowedPredicates() != null && !r.allowedPredicates().isEmpty())
                    || (r.allowedClasses() != null && !r.allowedClasses().isEmpty())) {
                throw new BusinessException(403, "该主体存在谓词/类级白名单策略，数据集级查询无法安全执行，请改用单实例查询");
            }
            if (r.deniedPredicates() != null && !r.deniedPredicates().isEmpty()) {
                deniedPredicates.addAll(r.deniedPredicates());
            }
            if (r.deniedClasses() != null && !r.deniedClasses().isEmpty()) {
                deniedClasses.addAll(r.deniedClasses());
            }
        }
        return applyClassFilterCore(
                applyPredicateFilterCore(sparql, deniedPredicates, Set.of()),
                deniedClasses, Set.of());
    }

    /** 探测 BGP 中出现在主体位置的变量名（如 ?s）。 */
    private Set<String> collectSubjectVariables(Query query) {
        Set<String> vars = new LinkedHashSet<>();
        ElementWalker.walk(query.getQueryPattern(), new ElementVisitorBase() {
            @Override
            public void visit(ElementTriplesBlock el) {
                Iterator<Triple> it = el.patternElts();
                while (it.hasNext()) {
                    Node s = it.next().getSubject();
                    if (s != null && s.isVariable()) {
                        vars.add(s.getName());
                    }
                }
            }

            @Override
            public void visit(ElementPathBlock el) {
                Iterator<TriplePath> it = el.patternElts();
                while (it.hasNext()) {
                    Node s = it.next().getSubject();
                    if (s != null && s.isVariable()) {
                        vars.add(s.getName());
                    }
                }
            }

            @Override
            public void visit(ElementSubQuery el) {
                ElementWalker.walk(el.getQuery().getQueryPattern(), this);
            }
        });
        return vars;
    }

    /**
     * 探测 BGP 中的「实例主体」变量（ALLOW 白名单下才被类级 EXISTS 限定）。
     * <p>与 DENY 的「所有主体变量」不同，EXISTS 误加到类位置主体会把类当实例过滤掉，故只认两类信号：</p>
     * <ul>
     *   <li>{@code rdf:type/a} 主体，且类型宾语不是 owl:/rdfs: 命名空间常量（排除 {@code ?c a owl:Class} 这类 schema 声明）；</li>
     *   <li>非结构化（业务）常量谓词的主体（如 {@code ?s <name> ?o}，业务数据属性定义域必是实例）。</li>
     * </ul>
     * 纯 {@code ?s ?p ?o}（谓词也是变量、无 rdf:type）无法静态判定，不在此列——这是白名单在任意 SPARQL 上的固有局限。
     */
    private Set<String> collectInstanceSubjectVariables(Query query) {
        Set<String> vars = new LinkedHashSet<>();
        ElementWalker.walk(query.getQueryPattern(), new ElementVisitorBase() {
            @Override
            public void visit(ElementTriplesBlock el) {
                Iterator<Triple> it = el.patternElts();
                while (it.hasNext()) {
                    Triple t = it.next();
                    collectInstanceSubject(t.getSubject(), t.getPredicate(), t.getObject(), vars);
                }
            }

            @Override
            public void visit(ElementPathBlock el) {
                Iterator<TriplePath> it = el.patternElts();
                while (it.hasNext()) {
                    TriplePath tp = it.next();
                    collectInstanceSubject(tp.getSubject(), tp.getPredicate(), tp.getObject(), vars);
                }
            }

            @Override
            public void visit(ElementSubQuery el) {
                ElementWalker.walk(el.getQuery().getQueryPattern(), this);
            }
        });
        return vars;
    }

    /** 单个三元组的实例主体判定（见 {@link #collectInstanceSubjectVariables}）。 */
    private void collectInstanceSubject(Node s, Node p, Node o, Set<String> vars) {
        if (s == null || !s.isVariable() || p == null) {
            return;
        }
        if (RDF.type.asNode().equals(p)) {
            // rdf:type/a 主体：类型宾语是变量或非 owl:/rdfs: 常量 → 实例主体
            if (!isSchemaTypeObject(o)) {
                vars.add(s.getName());
            }
        } else if (p.isURI() && !isStructuralPredicate(p.getURI())) {
            // 业务（非结构化命名空间）常量谓词的主体 → 实例主体
            vars.add(s.getName());
        }
    }

    /** 是否为 schema 声明类类型宾语（owl:/rdfs: 命名空间常量，如 owl:Class / rdfs:Class）。 */
    private boolean isSchemaTypeObject(Node o) {
        if (o == null || !o.isURI()) {
            return false;
        }
        String uri = o.getURI();
        return uri.startsWith("http://www.w3.org/2002/07/owl#")
                || uri.startsWith("http://www.w3.org/2000/01/rdf-schema#");
    }

    /** 为单个主体变量注入类级 NOT EXISTS 过滤（DENY）。 */
    private ElementGroup addDeniedClassFilter(Query query, Element pattern, ElementGroup group, String subjectVar, Set<String> classes) {
        String typeVarName = "__type_" + subjectVar;

        ElementTriplesBlock block = new ElementTriplesBlock();
        block.addTriple(Triple.create(
                Var.alloc(subjectVar),
                RDF.type.asNode(),
                Var.alloc(typeVarName)));

        ElementGroup subGroup = new ElementGroup();
        subGroup.addElement(block);
        // 「*」= 全选：隐藏所有有类型的实例（NOT EXISTS { ?s rdf:type ?t } 不加 IN），
        // 避免把 <*> 当裸 IRI 塞进 ?t IN (...) 生成非法 SPARQL；此时精确类 IRI 是冗余子集，一并覆盖。
        if (!classes.contains("*")) {
            String uris = classes.stream().map(u -> "<" + u + ">").collect(Collectors.joining(", "));
            subGroup.addElementFilter(new ElementFilter(
                    ExprUtils.parse("?" + typeVarName + " IN (" + uris + ")", query.getPrefixMapping())));
        }

        Op op = Algebra.compile(subGroup);
        E_NotExists notExists = new E_NotExists(op);

        if (group != null) {
            group.addElementFilter(new ElementFilter(notExists));
            return group;
        }
        ElementGroup g = new ElementGroup();
        g.addElement(pattern);
        g.addElementFilter(new ElementFilter(notExists));
        query.setQueryPattern(g);
        return g;
    }

    /** 为单个实例主体变量注入类级 EXISTS 过滤（ALLOW）。 */
    private ElementGroup addAllowedClassFilter(Query query, Element pattern, ElementGroup group, String subjectVar, Set<String> classes) {
        String uris = classes.stream().map(u -> "<" + u + ">").collect(Collectors.joining(", "));
        String typeVarName = "__atype_" + subjectVar;

        ElementTriplesBlock block = new ElementTriplesBlock();
        block.addTriple(Triple.create(
                Var.alloc(subjectVar),
                RDF.type.asNode(),
                Var.alloc(typeVarName)));

        ElementGroup subGroup = new ElementGroup();
        subGroup.addElement(block);
        subGroup.addElementFilter(new ElementFilter(
                ExprUtils.parse("?" + typeVarName + " IN (" + uris + ")", query.getPrefixMapping())));

        Op op = Algebra.compile(subGroup);
        E_Exists exists = new E_Exists(op);

        if (group != null) {
            group.addElementFilter(new ElementFilter(exists));
            return group;
        }
        ElementGroup g = new ElementGroup();
        g.addElement(pattern);
        g.addElementFilter(new ElementFilter(exists));
        query.setQueryPattern(g);
        return g;
    }

    /**
     * 写路径谓词级 deny 校验：解析 Update 中 INSERT/DELETE 触及的谓词，命中 DENY PREDICATE 策略即整体拒绝。
     * fail-closed：语句含变量谓词、无法静态排除时一律拒绝，绝不静默放行被禁谓词写入。
     */
    public void checkUpdatePredicates(UpdateRequest update, String graphUri) {
        Subject subject = currentSubject.resolve();
        Set<String> inserted = new HashSet<>();
        Set<String> deleted = new HashSet<>();
        Set<String> insertVars = new HashSet<>();
        Set<String> deleteVars = new HashSet<>();
        for (Update op : update.getOperations()) {
            if (op instanceof UpdateDataInsert data) {
                collectQuads(data.getQuads(), inserted, insertVars);
            } else if (op instanceof UpdateDataDelete data) {
                collectQuads(data.getQuads(), deleted, deleteVars);
            } else if (op instanceof UpdateDeleteWhere data) {
                collectQuads(data.getQuads(), deleted, deleteVars);
            } else if (op instanceof UpdateModify mod) {
                if (mod.hasInsertClause()) collectQuads(mod.getInsertQuads(), inserted, insertVars);
                if (mod.hasDeleteClause()) collectQuads(mod.getDeleteQuads(), deleted, deleteVars);
            }
        }
        denyIfPredicateForbidden(subject, Action.WRITE, Resource.instance(graphUri), inserted, insertVars, "写");
        denyIfPredicateForbidden(subject, Action.DELETE, Resource.instance(graphUri), deleted, deleteVars, "删除");
    }

    private void collectQuads(List<Quad> quads, Set<String> out, Set<String> varPredicates) {
        for (Quad q : quads) {
            Node p = q.getPredicate();
            if (p == null) {
                continue;
            }
            if (p.isURI()) {
                out.add(p.getURI());
            } else if (p.isVariable()) {
                varPredicates.add(p.getName());
            }
        }
    }

    private void denyIfPredicateForbidden(Subject subject, Action action, Resource resource,
                                          Set<String> predicates, Set<String> varPredicates, String actionLabel) {
        if (predicates.isEmpty() && varPredicates.isEmpty()) {
            return;
        }
        Decision d = policyDecisionPoint.decide(subject, action, resource);
        Set<String> denied = d.deniedPredicates();
        Set<String> allowed = d.allowedPredicates();
        if ((denied == null || denied.isEmpty()) && (allowed == null || allowed.isEmpty())) {
            return;
        }
        if (!varPredicates.isEmpty()) {
            // 语句含变量谓词：DENY 与 ALLOW 白名单都无法静态判定，fail-closed 拒绝
            throw new BusinessException(403, "无权" + actionLabel + "受限谓词（语句含变量谓词，无法静态判定）");
        }
        for (String p : predicates) {
            if (!denied.isEmpty() && predicateDenied(p, denied)) {
                throw new BusinessException(403, "无权" + actionLabel + "受限谓词: " + p);
            }
            // ALLOW 白名单：仅当角色被白名单收窄（allowed 非空）时校验；结构化谓词（rdf:type 等）始终可写
            if (!allowed.isEmpty() && !predicateAllowed(p, allowed)) {
                throw new BusinessException(403, "无权" + actionLabel + "受限谓词: " + p);
            }
        }
    }

    /** 谓词命中 deny-list（精确 URI 或 `*` 通配前缀）。 */
    private boolean predicateDenied(String predicate, Set<String> denied) {
        for (String d : denied) {
            if (d.endsWith("*")) {
                if (predicate.startsWith(d.substring(0, d.length() - 1))) {
                    return true;
                }
            } else if (d.equals(predicate)) {
                return true;
            }
        }
        return false;
    }

    private void denyIfNeeded(Subject subject, Action action, String target, Decision decision) {
        if (!decision.allow()) {
            auditDeny(subject, action, target, decision.denyReason());
            String reason = decision.denyReason() == null ? "" : "：" + decision.denyReason();
            throw new BusinessException(403, "无权限访问该租户数据" + reason);
        }
    }

    /** 拒绝访问审计（匿名拒绝不记防刷；审计失败不影响主流程）。 */
    private void auditDeny(Subject subject, Action action, String target, String reason) {
        if (subject == null || subject.anonymous()) {
            return;
        }
        try {
            IamAudit audit = IamAudit.builder()
                    .id(UUID.randomUUID().toString())
                    .subjectId(subject.id())
                    .action("DENY_ACCESS")
                    .target(action.name() + " " + target)
                    .detail(reason)
                    .build();
            auditRepository.save(audit);
        } catch (Exception ignored) {
            // 审计失败不影响主流程
        }
    }
}
