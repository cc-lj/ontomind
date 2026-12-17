package com.ontomind.instantiation.util;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.RDF;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析「由 SWRL 规则 head 推导出来的数据属性」。
 *
 * <p>这类数据属性的值来自推理（前向/后向链计算），并不存在于源数据表列中；实例化 Step2
 * 自动映射必须把它们从「类→数据属性」候选清单里剔除，否则 AI 会把它们硬匹配到某个列上，
 * 既产生无意义的三元组，也会与 SWRL 写回的值互相覆盖。</p>
 *
 * <p>两个数据来源：</p>
 * <ul>
 *   <li>{@link #fromTtl(String)}：本体 TTL 中的结构化 {@code swrl:Imp / swrl:head /
 *       swrl:DatavaluedPropertyAtom / swrl:propertyPredicate}（推理引擎实际执行的规则）；</li>
 *   <li>{@link #fromRuleExpressions(Collection)}：{@code tm_business_rule.swrl_rule} 表面语法
 *       （{@code body -> head}）兜底，覆盖「规则只在库里、尚未回写 TTL」的情况。</li>
 * </ul>
 *
 * <p>返回值统一为属性本地名（IRI {@code #}/{@code /} 之后的部分），调用方再与本体已声明的
 * 数据属性集合取交集，避免把 head 里的类/对象属性/builtin 误判成数据属性。</p>
 */
public final class SwrlDerivedProperties {

    private static final Logger log = LoggerFactory.getLogger(SwrlDerivedProperties.class);

    /**
     * TTL 结构化规则解析缓存：Step2 生成时同一份 TTL 会被确定性预映射、提示词属性清单、
     * OntologyProps 三处分别解析，Jena 解析大 TTL 开销明显。按 TTL 内容 SHA-256 做键，
     * 最多保留 4 份；返回给调用方的是深拷贝，缓存内容不会被 retainAll 等操作污染。
     */
    private static final int TTL_CLASS_CACHE_MAX = 4;
    private static final Map<String, Map<String, Set<String>>> TTL_CLASS_CACHE =
            java.util.Collections.synchronizedMap(
                    new LinkedHashMap<String, Map<String, Set<String>>>(8, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Map<String, Set<String>>> eldest) {
                            return size() > TTL_CLASS_CACHE_MAX;
                        }
                    });

    private static final String SWRL_NS = "http://www.w3.org/2003/11/swrl#";
    private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";

    /**
     * 表面语法原子：{@code :Prop(?x, ...)} / {@code <full-iri>(?x, ...)} / {@code ns:Prop(?x, ...)}。
     * 谓词名允许 Unicode（本体类/属性常用中文短名，如 {@code 台区(?x)}），否则中文类原子识别不到，
     * head 属性会全部落到「无法确定类」的全局桶，重新变成按属性名全局剔除。
     */
    private static final Pattern EXPR_ATOM = Pattern.compile(
            "(?:<([^>]+)>|([\\p{L}_][\\p{L}\\p{N}_.-]*)(?::([\\p{L}_][\\p{L}\\p{N}_.-]*))?)\\s*\\(");

    private SwrlDerivedProperties() {
    }

    /**
     * 从本体 TTL 的结构化 SWRL 规则中提取 head 推导的数据属性本地名。
     * TTL 中不含 swrl 内容时直接返回空集，不做昂贵的解析。
     */
    public static Set<String> fromTtl(String ttlContent) {
        Set<String> derived = new LinkedHashSet<>();
        if (ttlContent == null || ttlContent.isBlank()) {
            return derived;
        }
        if (!ttlContent.contains("swrl:") && !ttlContent.contains(SWRL_NS)) {
            return derived;
        }
        Model model = parseTolerant(ttlContent);
        if (model == null) {
            return derived;
        }
        try {
            Resource impType = model.getResource(SWRL_NS + "Imp");
            Resource dataAtomType = model.getResource(SWRL_NS + "DatavaluedPropertyAtom");
            Resource indAtomType = model.getResource(SWRL_NS + "IndividualPropertyAtom");
            Resource classAtomType = model.getResource(SWRL_NS + "ClassAtom");
            Property swrlBody = model.getProperty(SWRL_NS + "body");
            Property swrlHead = model.getProperty(SWRL_NS + "head");
            Property propertyPredicate = model.getProperty(SWRL_NS + "propertyPredicate");

            Set<String> allBodyProps = new LinkedHashSet<>();
            for (Resource imp : model.listResourcesWithProperty(RDF.type, impType).toList()) {
                // 规则 body 依赖的数据属性：即使同属性也出现在 head（累积/增量写回），也不能当纯结果剔除
                Set<String> bodyProps = new LinkedHashSet<>();
                for (Resource atom : traverseRdfList(model, imp.getProperty(swrlBody))) {
                    String prop = dataPropertyLocal(model, atom, dataAtomType, indAtomType,
                            classAtomType, propertyPredicate);
                    if (prop != null) bodyProps.add(prop);
                }
                allBodyProps.addAll(bodyProps);
                for (Resource atom : traverseRdfList(model, imp.getProperty(swrlHead))) {
                    String prop = dataPropertyLocal(model, atom, dataAtomType, indAtomType,
                            classAtomType, propertyPredicate);
                    if (prop == null || bodyProps.contains(prop)) continue;
                    derived.add(prop);
                }
            }
            // 跨规则去依赖：任何规则 body 依赖的属性都不算纯推导结果
            derived.removeAll(allBodyProps);
        } catch (Exception e) {
            log.warn("[SWRL] 解析 TTL 中规则 head 数据属性失败: {}", e.getMessage());
        } finally {
            try {
                model.close();
            } catch (Exception ignored) {
                // 关闭失败不影响结果
            }
        }
        return derived;
    }

    /**
     * 从 TTL 结构化规则中提取**所有 body 依赖的数据属性本地名**。
     *
     * <p>Step2 的类归属修正/推导属性剔除必须保护这批属性：LLM 生成的规则经常把
     * {@code dataTime/userNo/meterAssetNo/areaCode} 这类源属性同时写进 head（复制到别的类），
     * 仅凭 head 判定会把真实源列从映射中删掉，而规则 body 又依赖它 → 整条推理链 0 命中。</p>
     */
    public static Set<String> fromTtlBodyProps(String ttlContent) {
        Set<String> props = new LinkedHashSet<>();
        if (ttlContent == null || ttlContent.isBlank()) {
            return props;
        }
        if (!ttlContent.contains("swrl:") && !ttlContent.contains(SWRL_NS)) {
            return props;
        }
        Model model = parseTolerant(ttlContent);
        if (model == null) {
            return props;
        }
        try {
            Resource impType = model.getResource(SWRL_NS + "Imp");
            Resource dataAtomType = model.getResource(SWRL_NS + "DatavaluedPropertyAtom");
            Resource indAtomType = model.getResource(SWRL_NS + "IndividualPropertyAtom");
            Resource classAtomType = model.getResource(SWRL_NS + "ClassAtom");
            Property swrlBody = model.getProperty(SWRL_NS + "body");
            Property propertyPredicate = model.getProperty(SWRL_NS + "propertyPredicate");
            for (Resource imp : model.listResourcesWithProperty(RDF.type, impType).toList()) {
                for (Resource atom : traverseRdfList(model, imp.getProperty(swrlBody))) {
                    String prop = dataPropertyLocal(model, atom, dataAtomType, indAtomType,
                            classAtomType, propertyPredicate);
                    if (prop != null && !prop.isBlank()) {
                        props.add(prop);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[SWRL] 解析 TTL 规则 body 数据属性失败: {}", e.getMessage());
        } finally {
            try {
                model.close();
            } catch (Exception ignored) {
                // 关闭失败不影响结果
            }
        }
        return props;
    }

    /**
     * 从 TTL 结构化 SWRL 规则中提取 body 依赖的数据属性，按**主语变量的 ClassAtom** 分桶：
     * 类短名（小写）→ 属性本地名集合。
     *
     * <p>供实例化生成前校验「规则 body 需要读取的 (类, 数据属性) 在 Step2 映射里是否存在」：
     * body 原子读不到属性 → 该规则合取必 0 命中。与 {@link #fromTtlBodyProps}（属性名全局集合，
     * 用于保护映射不被推导属性剔除）互补：本方法保留类归属，能点出是哪个类缺了哪个属性。</p>
     *
     * <p>主语变量没有 ClassAtom 的 body 原子（作用域不明）不进类分桶，但可选回填到
     * {@code unscopedBodyPropsOut}，由调用方按属性唯一 rdfs:domain 兜底推断。</p>
     *
     * @param headPropsByClassOut  非空时回填「head 里由该类主语推导的数据属性」（类短名小写 → 属性），
     *                             供调用方区分「源列缺失」与「推导链上游未命中」
     * @param unscopedBodyPropsOut 非空时回填无类归属的 body 数据属性本地名（作用域不明）
     */
    public static Map<String, Set<String>> fromTtlBodyPropsByClass(String ttlContent,
                                                                   Map<String, Set<String>> headPropsByClassOut,
                                                                   Set<String> unscopedBodyPropsOut) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        if (ttlContent == null || ttlContent.isBlank()) {
            return result;
        }
        if (!ttlContent.contains("swrl:") && !ttlContent.contains(SWRL_NS)) {
            return result;
        }
        Model model = parseTolerant(ttlContent);
        if (model == null) {
            return result;
        }
        try {
            Resource impType = model.getResource(SWRL_NS + "Imp");
            Resource dataAtomType = model.getResource(SWRL_NS + "DatavaluedPropertyAtom");
            Resource indAtomType = model.getResource(SWRL_NS + "IndividualPropertyAtom");
            Resource classAtomType = model.getResource(SWRL_NS + "ClassAtom");
            Property swrlBody = model.getProperty(SWRL_NS + "body");
            Property swrlHead = model.getProperty(SWRL_NS + "head");
            Property propertyPredicate = model.getProperty(SWRL_NS + "propertyPredicate");
            Property classPredicate = model.getProperty(SWRL_NS + "classPredicate");
            Property argument1 = model.getProperty(SWRL_NS + "argument1");
            for (Resource imp : model.listResourcesWithProperty(RDF.type, impType).toList()) {
                // body：变量 → 类（同一变量取第一个 ClassAtom，与 fromTtlByClass 同口径）
                Map<String, String> bodyVarClass = new LinkedHashMap<>();
                for (Resource atom : traverseRdfList(model, imp.getProperty(swrlBody))) {
                    if (!model.contains(atom, RDF.type, classAtomType)) continue;
                    String cls = uriLocal(atom.getProperty(classPredicate));
                    String var = varKey(atom.getProperty(argument1));
                    if (cls != null && var != null) bodyVarClass.putIfAbsent(var, cls);
                }
                for (Resource atom : traverseRdfList(model, imp.getProperty(swrlBody))) {
                    String prop = dataPropertyLocal(model, atom, dataAtomType, indAtomType,
                            classAtomType, propertyPredicate);
                    if (prop == null || prop.isBlank()) continue;
                    String var = varKey(atom.getProperty(argument1));
                    String cls = var == null ? null : bodyVarClass.get(var);
                    if (cls == null || cls.isBlank()) {
                        if (unscopedBodyPropsOut != null) unscopedBodyPropsOut.add(prop);
                        continue;
                    }
                    result.computeIfAbsent(cls.toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>()).add(prop);
                }
                if (headPropsByClassOut == null) continue;
                // head：主语变量优先取 head 的 ClassAtom，回退 body 的同变量 ClassAtom
                List<Resource> headAtoms = traverseRdfList(model, imp.getProperty(swrlHead));
                Map<String, String> headVarClass = new LinkedHashMap<>();
                for (Resource atom : headAtoms) {
                    if (!model.contains(atom, RDF.type, classAtomType)) continue;
                    String cls = uriLocal(atom.getProperty(classPredicate));
                    String var = varKey(atom.getProperty(argument1));
                    if (cls != null && var != null) headVarClass.putIfAbsent(var, cls);
                }
                for (Resource atom : headAtoms) {
                    String prop = dataPropertyLocal(model, atom, dataAtomType, indAtomType,
                            classAtomType, propertyPredicate);
                    if (prop == null || prop.isBlank()) continue;
                    String var = varKey(atom.getProperty(argument1));
                    String cls = var == null ? null
                            : (headVarClass.containsKey(var) ? headVarClass.get(var) : bodyVarClass.get(var));
                    if (cls == null || cls.isBlank()) continue;
                    headPropsByClassOut.computeIfAbsent(cls.toLowerCase(Locale.ROOT),
                            k -> new LinkedHashSet<>()).add(prop);
                }
            }
        } catch (Exception e) {
            log.warn("[SWRL] 按类解析 TTL 规则 body/head 数据属性失败: {}", e.getMessage());
        } finally {
            try {
                model.close();
            } catch (Exception ignored) {
                // 关闭失败不影响结果
            }
        }
        return result;
    }

    /** 同 {@link #fromTtlBodyPropsByClass(String, Map, Set)}，只要 body/head 分桶（不需要 unscoped 时用）。 */
    public static Map<String, Set<String>> fromTtlBodyPropsByClass(String ttlContent,
                                                                   Map<String, Set<String>> headPropsByClassOut) {
        return fromTtlBodyPropsByClass(ttlContent, headPropsByClassOut, null);
    }

    /** 同 {@link #fromTtlBodyPropsByClass(String, Map, Set)}，只要 body 分桶。 */
    public static Map<String, Set<String>> fromTtlBodyPropsByClass(String ttlContent) {
        return fromTtlBodyPropsByClass(ttlContent, null, null);
    }

    /**
     * 从表面语法规则中提取**所有 body 依赖的数据属性本地名**（与 {@link #fromTtlBodyProps} 同口径）。
     * 一行多箭头的规则无法可靠切分 body/head，跳过。
     */
    public static Set<String> fromRuleExpressionsBodyProps(Collection<String> expressions) {
        Set<String> props = new LinkedHashSet<>();
        if (expressions == null || expressions.isEmpty()) {
            return props;
        }
        for (String expr : expressions) {
            if (expr == null || expr.isBlank()) continue;
            for (String line : expr.split("\\r?\\n")) {
                if (hasMultipleArrows(line)) continue;
                int arrow = firstArrow(line);
                if (arrow < 0) continue;
                for (Atom a : parseAtoms(line.substring(0, arrow))) {
                    if (a.pred != null && !isBuiltin(a) && !isClassAtom(a, Set.of())) {
                        props.add(a.pred);
                    }
                }
            }
        }
        return props;
    }

    /**
     * 从结构化 TTL 规则按「归属类」返回 head 推导的数据属性：类短名（小写）→ 属性短名集合。
     * 归属类取 head 里该主语变量的 ClassAtom；head 无 ClassAtom 时回退到 body 里同一变量的 ClassAtom；
     * 仍无法确定的用空串键（表示只能全局处理）。
     *
     * <p>为什么必须按类：同一属性可能只在某个类上由规则推导（如 dataTime 在
     * Branch15MinLineLoss 上由「…线损生成」规则复制），但在其它类上是真实源列，
     * 按属性名全局剔除会把这些类的合法映射一起删掉。</p>
     */
    public static Map<String, Set<String>> fromTtlByClass(String ttlContent) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        if (ttlContent == null || ttlContent.isBlank()) {
            return result;
        }
        if (!ttlContent.contains("swrl:") && !ttlContent.contains(SWRL_NS)) {
            return result;
        }
        String cacheKey = ttlCacheKey(ttlContent);
        Map<String, Set<String>> cached = TTL_CLASS_CACHE.get(cacheKey);
        if (cached != null) {
            return copyByClass(cached);
        }
        Model model = parseTolerant(ttlContent);
        if (model == null) {
            return result;
        }
        // 跨规则 body 依赖：某属性在规则2作为输入时，即使规则1把它写在 head，也不能剔除其映射
        Map<String, Set<String>> allBodyByClass = new LinkedHashMap<>();
        Set<String> allBodyUnscoped = new LinkedHashSet<>();
        try {
            Resource impType = model.getResource(SWRL_NS + "Imp");
            Resource dataAtomType = model.getResource(SWRL_NS + "DatavaluedPropertyAtom");
            Resource indAtomType = model.getResource(SWRL_NS + "IndividualPropertyAtom");
            Resource classAtomType = model.getResource(SWRL_NS + "ClassAtom");
            Property swrlBody = model.getProperty(SWRL_NS + "body");
            Property swrlHead = model.getProperty(SWRL_NS + "head");
            Property propertyPredicate = model.getProperty(SWRL_NS + "propertyPredicate");
            Property classPredicate = model.getProperty(SWRL_NS + "classPredicate");
            Property argument1 = model.getProperty(SWRL_NS + "argument1");

            for (Resource imp : model.listResourcesWithProperty(RDF.type, impType).toList()) {
                // body：变量 → 类（同一变量可能在多个 ClassAtom 中，取第一个）
                Map<String, String> bodyVarClass = new LinkedHashMap<>();
                for (Resource atom : traverseRdfList(model, imp.getProperty(swrlBody))) {
                    if (!model.contains(atom, RDF.type, classAtomType)) continue;
                    String cls = uriLocal(atom.getProperty(classPredicate));
                    String var = varKey(atom.getProperty(argument1));
                    if (cls != null && var != null) bodyVarClass.putIfAbsent(var, cls);
                }
                // body 依赖的数据属性（按类）：head 里同属性是「累积/增量写回」，不能当纯结果剔除
                Map<String, Set<String>> bodyPropsByClass = new LinkedHashMap<>();
                Set<String> bodyPropsUnscoped = new LinkedHashSet<>();
                for (Resource atom : traverseRdfList(model, imp.getProperty(swrlBody))) {
                    String prop = dataPropertyLocal(model, atom, dataAtomType, indAtomType,
                            classAtomType, propertyPredicate);
                    if (prop == null) continue;
                    String var = varKey(atom.getProperty(argument1));
                    String cls = var == null ? null : bodyVarClass.get(var);
                    if (cls != null) {
                        bodyPropsByClass.computeIfAbsent(cls.toLowerCase(Locale.ROOT),
                                k -> new LinkedHashSet<>()).add(prop);
                    } else {
                        bodyPropsUnscoped.add(prop);
                    }
                }
                bodyPropsByClass.forEach((c, ps) -> allBodyByClass
                        .computeIfAbsent(c, k -> new LinkedHashSet<>()).addAll(ps));
                allBodyUnscoped.addAll(bodyPropsUnscoped);
                // head：先收集 ClassAtom（显式声明的目标类），再归属性原子
                List<Resource> headAtoms = traverseRdfList(model, imp.getProperty(swrlHead));
                Map<String, String> headVarClass = new LinkedHashMap<>();
                for (Resource atom : headAtoms) {
                    if (!model.contains(atom, RDF.type, classAtomType)) continue;
                    String cls = uriLocal(atom.getProperty(classPredicate));
                    String var = varKey(atom.getProperty(argument1));
                    if (cls != null && var != null) headVarClass.putIfAbsent(var, cls);
                }
                for (Resource atom : headAtoms) {
                    Statement pred = atom.getProperty(propertyPredicate);
                    if (pred == null || !pred.getObject().isURIResource()) continue;
                    boolean isData = model.contains(atom, RDF.type, dataAtomType)
                            || (!model.contains(atom, RDF.type, indAtomType)
                                && !model.contains(atom, RDF.type, classAtomType));
                    if (!isData) continue;
                    String prop = localName(pred.getObject().asResource().getURI());
                    String var = varKey(atom.getProperty(argument1));
                    String cls = var == null ? null
                            : (headVarClass.containsKey(var) ? headVarClass.get(var) : bodyVarClass.get(var));
                    // 规则依赖的属性不剔除：同属性在 body 里作为输入（累积/增量）时，保留映射
                    if (bodyPropsUnscoped.contains(prop)) continue;
                    if (cls != null) {
                        Set<String> bodyForClass = bodyPropsByClass.get(cls.toLowerCase(Locale.ROOT));
                        if (bodyForClass != null && bodyForClass.contains(prop)) continue;
                    } else if (bodyPropsByClass.values().stream().anyMatch(s -> s.contains(prop))) {
                        continue;
                    }
                    add(result, cls, prop);
                }
            }
        } catch (Exception e) {
            log.warn("[SWRL] 按类解析 TTL 规则 head 数据属性失败: {}", e.getMessage());
        } finally {
            try {
                model.close();
            } catch (Exception ignored) {
                // 关闭失败不影响结果
            }
        }
        // 跨规则去依赖：任何规则 body 依赖的属性都不是纯推导结果，必须保留映射
        if (!allBodyUnscoped.isEmpty()) {
            result.values().forEach(s -> s.removeAll(allBodyUnscoped));
        }
        for (Map.Entry<String, Set<String>> e : result.entrySet()) {
            Set<String> body = allBodyByClass.get(e.getKey());
            if (body != null) e.getValue().removeAll(body);
        }
        result.entrySet().removeIf(e -> e.getValue().isEmpty());
        TTL_CLASS_CACHE.put(cacheKey, copyByClass(result));
        return result;
    }

    private static Map<String, Set<String>> copyByClass(Map<String, Set<String>> src) {
        Map<String, Set<String>> copy = new LinkedHashMap<>();
        if (src != null) {
            for (Map.Entry<String, Set<String>> e : src.entrySet()) {
                copy.put(e.getKey(), e.getValue() == null ? new LinkedHashSet<>() : new LinkedHashSet<>(e.getValue()));
            }
        }
        return copy;
    }

    private static String ttlCacheKey(String ttl) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(ttl.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return ttl.length() + ":" + ttl.hashCode();
        }
    }

    /**
     * 表面语法（{@code body -> head}）按类归属版本：类短名（小写）→ 属性短名集合。
     * 用 {@code knownClassLocals}（小写类短名）识别 {@code Class(?x)} 原子；
     * 传入空集时退化为「首字母大写视为类」的启发式。
     */
    public static Map<String, Set<String>> fromRuleExpressionsByClass(Collection<String> expressions,
                                                                     Set<String> knownClassLocals) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        if (expressions == null || expressions.isEmpty()) {
            return result;
        }
        Set<String> known = new LinkedHashSet<>();
        if (knownClassLocals != null) {
            for (String c : knownClassLocals) {
                if (c != null && !c.isBlank()) known.add(c.toLowerCase(Locale.ROOT));
            }
        }
        // 跨规则 body 依赖：某属性在规则2作为输入时，即使规则1把它写在 head，也不能剔除其映射
        Map<String, Set<String>> allBodyByClass = new LinkedHashMap<>();
        Set<String> allBodyUnscoped = new LinkedHashSet<>();
        for (String expr : expressions) {
            if (expr == null || expr.isBlank()) continue;
            for (String line : expr.split("\\r?\\n")) {
                // 一行多个箭头 = 多条规则/链式规则，无法可靠区分第二条规则的 body 与第一条的 head；
                // 平台本身也会标 needs_split。这里跳过，避免把后续规则的 body 依赖属性误当 head 结果剔除。
                if (hasMultipleArrows(line)) continue;
                int arrow = firstArrow(line);
                if (arrow < 0) continue;
                List<Atom> body = parseAtoms(line.substring(0, arrow));
                List<Atom> head = parseAtoms(line.substring(arrow));
                Map<String, String> bodyVarClass = new LinkedHashMap<>();
                for (Atom a : body) {
                    if (a.firstVar != null && isClassAtom(a, known)) bodyVarClass.putIfAbsent(a.firstVar, a.pred);
                }
                // body 依赖的数据属性（按类）：head 里同属性是累积/增量写回，不能当纯结果剔除
                Map<String, Set<String>> bodyPropsByClass = new LinkedHashMap<>();
                Set<String> bodyPropsUnscoped = new LinkedHashSet<>();
                for (Atom a : body) {
                    if (isClassAtom(a, known) || isBuiltin(a) || a.pred == null) continue;
                    String cls = a.firstVar == null ? null : bodyVarClass.get(a.firstVar);
                    if (cls != null) {
                        bodyPropsByClass.computeIfAbsent(cls.toLowerCase(Locale.ROOT),
                                k -> new LinkedHashSet<>()).add(a.pred);
                    } else {
                        bodyPropsUnscoped.add(a.pred);
                    }
                }
                bodyPropsByClass.forEach((c, ps) -> allBodyByClass
                        .computeIfAbsent(c, k -> new LinkedHashSet<>()).addAll(ps));
                allBodyUnscoped.addAll(bodyPropsUnscoped);
                Map<String, String> headVarClass = new LinkedHashMap<>();
                for (Atom a : head) {
                    if (a.firstVar != null && isClassAtom(a, known)) headVarClass.putIfAbsent(a.firstVar, a.pred);
                }
                for (Atom a : head) {
                    if (isClassAtom(a, known) || isBuiltin(a)) continue;
                    String cls = a.firstVar == null ? null
                            : (headVarClass.containsKey(a.firstVar) ? headVarClass.get(a.firstVar)
                                                                   : bodyVarClass.get(a.firstVar));
                    // 规则依赖的属性不剔除：同属性在 body 里作为输入（累积/增量）时，保留映射
                    if (bodyPropsUnscoped.contains(a.pred)) continue;
                    if (cls != null) {
                        Set<String> bodyForClass = bodyPropsByClass.get(cls.toLowerCase(Locale.ROOT));
                        if (bodyForClass != null && bodyForClass.contains(a.pred)) continue;
                    } else if (bodyPropsByClass.values().stream().anyMatch(s -> s.contains(a.pred))) {
                        continue;
                    }
                    add(result, cls, a.pred);
                }
            }
        }
        // 跨规则去依赖：任何规则 body 依赖的属性都不是纯推导结果，必须保留映射
        if (!allBodyUnscoped.isEmpty()) {
            result.values().forEach(s -> s.removeAll(allBodyUnscoped));
        }
        for (Map.Entry<String, Set<String>> e : result.entrySet()) {
            Set<String> body = allBodyByClass.get(e.getKey());
            if (body != null) e.getValue().removeAll(body);
        }
        result.entrySet().removeIf(e -> e.getValue().isEmpty());
        return result;
    }

    private static void add(Map<String, Set<String>> result, String cls, String prop) {
        if (prop == null || prop.isBlank()) return;
        String key = (cls == null || cls.isBlank()) ? "" : cls.toLowerCase(Locale.ROOT);
        result.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(prop);
    }

    /** 原子：谓词（含前缀）+ 第一个参数变量（若有）。 */
    private static final class Atom {
        String pred;
        String prefix;
        String firstVar;
    }

    private static List<Atom> parseAtoms(String segment) {
        List<Atom> atoms = new ArrayList<>();
        if (segment == null) return atoms;
        Matcher m = EXPR_ATOM.matcher(segment);
        while (m.find()) {
            Atom a = new Atom();
            if (m.group(1) != null) {
                a.pred = localName(m.group(1));
            } else if (m.group(3) != null) {
                a.prefix = m.group(2);
                a.pred = m.group(3);
            } else {
                a.pred = m.group(2);
            }
            int open = m.end() - 1; // '(' 的下标
            int close = matchingParen(segment, open);
            String args = close > open ? segment.substring(open + 1, close) : "";
            a.firstVar = firstVariable(args);
            atoms.add(a);
        }
        return atoms;
    }

    private static int matchingParen(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static final Pattern FIRST_VAR = Pattern.compile(
            "^(?:var:|\\?)([\\p{L}_][\\p{L}\\p{N}_.-]*)$");

    private static String firstVariable(String args) {
        if (args == null || args.isBlank()) return null;
        String first = args.split(",", 2)[0].trim();
        Matcher m = FIRST_VAR.matcher(first);
        return m.matches() ? m.group(1) : null;
    }

    /** swrlb:/swrlx: 是内置函数，不是数据属性。 */
    private static boolean isBuiltin(Atom a) {
        return a != null && a.prefix != null
                && (a.prefix.equalsIgnoreCase("swrlb") || a.prefix.equalsIgnoreCase("swrlx"));
    }

    private static boolean isClassAtom(Atom a, Set<String> knownClasses) {
        if (a == null || a.pred == null || a.pred.isBlank()) return false;
        if (a.prefix != null && (a.prefix.equalsIgnoreCase("swrlb") || a.prefix.equalsIgnoreCase("swrlx"))) {
            return false;
        }
        if (!knownClasses.isEmpty()) {
            return knownClasses.contains(a.pred.toLowerCase(Locale.ROOT));
        }
        char c = a.pred.charAt(0);
        return Character.isUpperCase(c);
    }

    /** 原子主语变量键：IRI {@code var:x} → {@code x}；空白节点 → {@code _:id}。 */
    private static String varKey(Statement stmt) {
        if (stmt == null || stmt.getObject() == null) return null;
        RDFNode n = stmt.getObject();
        if (n.isURIResource()) {
            String uri = n.asResource().getURI();
            if (uri == null) return null;
            int i = uri.lastIndexOf(':');
            return i >= 0 && i < uri.length() - 1 ? uri.substring(i + 1) : uri;
        }
        if (n.isAnon()) {
            return "_:" + n.asResource().getId().getLabelString();
        }
        return null;
    }

    private static String uriLocal(Statement stmt) {
        if (stmt == null || stmt.getObject() == null || !stmt.getObject().isURIResource()) return null;
        return localName(stmt.getObject().asResource().getURI());
    }

    /**
     * 从 {@code tm_business_rule.swrl_rule} 表面语法表达式提取 head 谓词本地名。
     * 每条表达式按行处理：只扫描第一个箭头（{@code ->}/{@code →}/{@code =>}）之后的部分；
     * 一行多箭头（多规则/链式）无法区分 body/head，直接跳过。
     * body 依赖的属性无论是否出现在其它规则的 head，都不算纯推导结果。
     */
    public static Set<String> fromRuleExpressions(Collection<String> expressions) {
        Set<String> derived = new LinkedHashSet<>();
        if (expressions == null || expressions.isEmpty()) {
            return derived;
        }
        Set<String> allBodyProps = new LinkedHashSet<>();
        for (String expr : expressions) {
            if (expr == null || expr.isBlank()) {
                continue;
            }
            for (String line : expr.split("\\r?\\n")) {
                // 多箭头行无法区分后续规则的 body 与 head，跳过以免误删 body 依赖属性
                if (hasMultipleArrows(line)) continue;
                int arrow = firstArrow(line);
                if (arrow < 0 || arrow >= line.length()) {
                    continue;
                }
                // body 依赖的数据属性：head 里同属性是累积/增量写回，不能当纯结果剔除
                Set<String> bodyProps = new LinkedHashSet<>();
                for (Atom a : parseAtoms(line.substring(0, arrow))) {
                    if (!isBuiltin(a) && !isClassAtom(a, Set.of()) && a.pred != null) bodyProps.add(a.pred);
                }
                allBodyProps.addAll(bodyProps);
                String head = line.substring(arrow);
                Matcher m = EXPR_ATOM.matcher(head);
                while (m.find()) {
                    String local;
                    if (m.group(1) != null) {
                        local = localName(m.group(1));
                    } else if (m.group(3) != null) {
                        local = m.group(3);
                    } else {
                        local = m.group(2);
                    }
                    if (local != null && !local.isBlank() && !bodyProps.contains(local)) {
                        derived.add(local);
                    }
                }
            }
        }
        // 跨规则去依赖：任何规则 body 依赖的属性都不算纯推导结果
        derived.removeAll(allBodyProps);
        return derived;
    }

    /** 返回第一个箭头（-> / → / =>）的起始下标，未找到返回 -1。 */
    private static int firstArrow(String line) {
        int best = -1;
        for (String arrow : new String[]{"->", "→", "=>"}) {
            int idx = line.indexOf(arrow);
            if (idx >= 0 && (best < 0 || idx < best)) {
                best = idx;
            }
        }
        return best;
    }

    /**
     * 找出含 ≥2 个箭头的规则行（多条规则/链式规则）。这类行不参与推导属性识别，
     * 调用方可据此提示用户先拆分规则。
     */
    public static List<String> findAmbiguousMultiArrowRules(Collection<String> expressions) {
        List<String> out = new ArrayList<>();
        if (expressions == null) return out;
        for (String expr : expressions) {
            if (expr == null || expr.isBlank()) continue;
            for (String line : expr.split("\\r?\\n")) {
                String t = line.trim();
                if (!t.isEmpty() && hasMultipleArrows(t)) out.add(t);
            }
        }
        return out;
    }

    /**
     * 判断属性是否在「该类或其任一祖先类」上由规则 head 推导。
     *
     * <p>规则用父类 ClassAtom 声明 head 时，子类实例同样会得到该推导属性；
     * 只看当前类会漏删子类的映射。反向不成立：规则只对子类推导时，父类的真实列不应被删。</p>
     */
    public static boolean isDerivedForClassOrAncestor(Map<String, Set<String>> derivedByClass,
                                                      Map<String, Set<String>> superClassByLower,
                                                      String classKey, String prop) {
        if (derivedByClass == null || derivedByClass.isEmpty() || prop == null || classKey == null) return false;
        String start = classKey.toLowerCase(Locale.ROOT);
        if (start.isEmpty()) return false;
        Set<String> visited = new HashSet<>();
        java.util.Deque<String> stack = new java.util.ArrayDeque<>();
        stack.push(start);
        while (!stack.isEmpty()) {
            String k = stack.pop();
            if (!visited.add(k)) continue;
            Set<String> props = derivedByClass.get(k);
            if (props != null && props.contains(prop)) return true;
            Set<String> parents = superClassByLower == null ? null : superClassByLower.get(k);
            if (parents != null) {
                for (String p : parents) {
                    if (p != null && !p.isBlank()) stack.push(p.toLowerCase(Locale.ROOT));
                }
            }
        }
        return false;
    }

    /** 一行内是否出现 ≥2 个规则箭头（多条规则或链式规则，body/head 边界不可靠）。 */
    private static boolean hasMultipleArrows(String line) {
        int count = 0;
        for (String arrow : new String[]{"->", "→", "=>"}) {
            int idx = 0;
            while ((idx = line.indexOf(arrow, idx)) >= 0) {
                if (++count > 1) return true;
                idx += arrow.length();
            }
        }
        return false;
    }

    /**
     * 若是数据属性原子则返回属性本地名，否则 null。
     * 极少数 TTL 缺 rdf:type：只要不是对象属性/类原子就按数据属性处理。
     */
    private static String dataPropertyLocal(Model model, Resource atom, Resource dataAtomType,
                                            Resource indAtomType, Resource classAtomType,
                                            Property propertyPredicate) {
        Statement pred = atom.getProperty(propertyPredicate);
        if (pred == null || !pred.getObject().isURIResource()) return null;
        boolean isData = model.contains(atom, RDF.type, dataAtomType)
                || (!model.contains(atom, RDF.type, indAtomType)
                    && !model.contains(atom, RDF.type, classAtomType));
        return isData ? localName(pred.getObject().asResource().getURI()) : null;
    }

    private static String localName(String iri) {
        if (iri == null) return "";
        int hash = iri.lastIndexOf('#');
        int slash = iri.lastIndexOf('/');
        int sep = Math.max(hash, slash);
        return sep >= 0 && sep < iri.length() - 1 ? iri.substring(sep + 1) : iri;
    }

    /** 与推理侧一致的容错解析：RIOT 失败回退 Model.read()。 */
    private static Model parseTolerant(String ttlContent) {
        String fixed;
        try {
            fixed = com.ontomind.common.util.TtlSyntaxFixer.fixAll(ttlContent);
        } catch (Exception e) {
            fixed = ttlContent;
        }
        Model model = ModelFactory.createDefaultModel();
        try {
            RDFParser.create()
                    .source(new ByteArrayInputStream(fixed.getBytes(StandardCharsets.UTF_8)))
                    .lang(Lang.TURTLE)
                    .checking(false)
                    .parse(model);
            if (model.size() > 0) {
                return model;
            }
        } catch (Exception e) {
            log.debug("[SWRL] RIOT 解析 TTL 失败，回退 Model.read(): {}", e.getMessage());
        }
        Model fallback = ModelFactory.createDefaultModel();
        try {
            fallback.read(new java.io.StringReader(fixed), null, "TURTLE");
            if (fallback.size() > 0) {
                model.close();
                return fallback;
            }
        } catch (Exception e) {
            log.warn("[SWRL] 解析 TTL 失败，跳过 SWRL 推导属性过滤: {}", e.getMessage());
        }
        model.close();
        fallback.close();
        return null;
    }

    /** 遍历 swrl:head 的 rdf:List，带环检测防止坏规则导致死循环。 */
    private static List<Resource> traverseRdfList(Model model, Statement listStmt) {
        List<Resource> items = new ArrayList<>();
        if (listStmt == null || listStmt.getObject() == null) {
            return items;
        }
        Property rdfFirst = model.getProperty(RDF_NS + "first");
        Property rdfRest = model.getProperty(RDF_NS + "rest");
        Resource rdfNil = model.getResource(RDF_NS + "nil");
        Resource current = listStmt.getObject().isResource()
                ? listStmt.getObject().asResource() : null;
        Set<Resource> visited = new LinkedHashSet<>();
        while (current != null && !current.equals(rdfNil) && visited.add(current)) {
            Statement first = current.getProperty(rdfFirst);
            if (first != null) {
                RDFNode node = first.getObject();
                if (node != null && node.isResource()) {
                    items.add(node.asResource());
                }
            }
            Statement rest = current.getProperty(rdfRest);
            current = (rest != null && rest.getObject() != null && rest.getObject().isResource())
                    ? rest.getObject().asResource() : null;
        }
        return items;
    }
}
