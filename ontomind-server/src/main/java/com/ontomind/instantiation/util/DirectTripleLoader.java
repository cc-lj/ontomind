package com.ontomind.instantiation.util;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResIterator;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 直接执行器：把 {@link RmlRuleGenerator#generateRmlRules} 产出的 RML 文本解析成结构化执行计划，
 * 并据此把数据库行直接生成三元组（不经 RMLMapper/SDM-RDFizer 子进程、不经 TTL 序列化+解析）。
 *
 * <p>设计要点：所有「复杂判定」（对象属性走模板直连还是 join、复合 join、N:N 跳过、值域匹配、
 * 列修正、目标主语键覆盖等）仍由 {@code generateRmlRules} 完成并忠实编码进 RML 文本；
 * 本类只做「解析 RML 文本 → 结构化计划」和「按计划生成三元组」，零复制判定逻辑，语义与引擎完全一致。</p>
 */
public final class DirectTripleLoader {

    private static final Logger log = LoggerFactory.getLogger(DirectTripleLoader.class);

    private DirectTripleLoader() {
    }

    // ---- R2RML / RML 词表（用字符串 URI 避免依赖未在 classpath 的词表包） ----
    private static final String RR = "http://www.w3.org/ns/r2rml#";
    private static final String RML = "http://semweb.mmlab.be/ns/rml#";
    private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
    private static final String OWL_NAMED_INDIVIDUAL = "http://www.w3.org/2002/07/owl#NamedIndividual";

    // ==================== 计划结构 ====================

    /** 数据属性：谓词 + 源列 + 数据类型（已解析为完整 IRI，可空表示无类型）。 */
    public static final class DataProp {
        public String propIri;
        public String column;
        public String datatypeIri; // null = 无类型字面量
    }

    /** 一个 TriplesMap：逻辑源表 + 主语模板 + 类 IRI + 数据属性 + rdfs:label 列。 */
    public static final class TripleMap {
        public String mapId;
        public String table;         // 逻辑源表（全局 tableKey，去掉 .csv 后缀）
        public String subjectPrefix; // 主语模板前缀（baseUri + short）
        public String idCol;         // 主语模板列（{...} 内）
        public String classIri;
        public String labelCol;      // rdfs:label 列（可空）
        public final List<DataProp> dataProps = new ArrayList<>();
    }

    /** 对象属性：mode = template（模板直连）/ join（单列 join）/ composite（复合 join）。 */
    public static final class ObjectProp {
        public String srcMapId;
        public String propIri;
        public String mode;
        public String templatePrefix;      // template：目标主语前缀
        public String templateCol;         // template：源列
        public String tgtMapId;            // join/composite：父 TriplesMap
        public String srcCol;              // join：child 列
        public String tgtCol;              // join：parent 列
        public final List<String> srcCols = new ArrayList<>(); // composite
        public final List<String> tgtCols = new ArrayList<>(); // composite
    }

    public static final class DirectPlan {
        public final Map<String, TripleMap> mapsById = new LinkedHashMap<>();
        public final List<TripleMap> maps = new ArrayList<>();
        public final List<ObjectProp> objectProps = new ArrayList<>();
    }

    // ==================== RML 文本 → 计划 ====================

    /** 解析 generateRmlRules 产出的 RML 文本为结构化计划（RML 是合法 Turtle，用 Jena 解析最稳）。 */
    public static DirectPlan parse(String rml) {
        Model model = ModelFactory.createDefaultModel();
        RDFParser.create().fromString(rml).lang(Lang.TURTLE).parse(model);

        DirectPlan plan = new DirectPlan();

        // 每个带 rml:logicalSource 的资源是一个 TriplesMap（对象属性 POM 以同名 <#TMx> 追加，Jena 自动合并）
        ResIterator maps = model.listResourcesWithProperty(model.createProperty(RML, "logicalSource"));
        while (maps.hasNext()) {
            Resource tm = maps.next();
            TripleMap map = new TripleMap();
            map.mapId = tm.getLocalName();

            // 逻辑源表
            Resource ls = tm.getPropertyResourceValue(model.createProperty(RML, "logicalSource"));
            Statement srcStmt = ls != null ? ls.getProperty(model.createProperty(RML, "source")) : null;
            if (srcStmt == null || !srcStmt.getObject().isLiteral()) {
                map.table = "";
            } else {
                String src = srcStmt.getObject().asLiteral().getString();
                map.table = src.endsWith(".csv") ? src.substring(0, src.length() - 4) : src;
            }

            // 主语模板
            Resource sm = tm.getPropertyResourceValue(model.createProperty(RR, "subjectMap"));
            if (sm != null) {
                Statement tpl = sm.getProperty(model.createProperty(RR, "template"));
                if (tpl != null) {
                    String t = tpl.getObject().asLiteral().getString();
                    int brace = t.lastIndexOf("_{");
                    if (brace > 0 && t.endsWith("}")) {
                        map.subjectPrefix = t.substring(0, brace);
                        map.idCol = t.substring(brace + 2, t.length() - 1);
                    }
                }
                for (StmtIterator cs = sm.listProperties(model.createProperty(RR, "class")); cs.hasNext(); ) {
                    String cls = cs.next().getObject().asResource().getURI();
                    if (!OWL_NAMED_INDIVIDUAL.equals(cls)) {
                        map.classIri = cls;
                    }
                }
            }

            // 谓词对象映射：数据属性 / rdfs:label / 对象属性
            for (StmtIterator pomIt = tm.listProperties(model.createProperty(RR, "predicateObjectMap")); pomIt.hasNext(); ) {
                Resource pom = pomIt.next().getObject().asResource();
                Statement predStmt = pom.getProperty(model.createProperty(RR, "predicate"));
                if (predStmt == null) continue;
                String propIri = predStmt.getObject().asResource().getURI();
                Resource om = pom.getPropertyResourceValue(model.createProperty(RR, "objectMap"));
                if (om == null) continue;

                Statement ref = om.getProperty(model.createProperty(RML, "reference"));
                Statement tpl = om.getProperty(model.createProperty(RR, "template"));
                Statement parentMap = om.getProperty(model.createProperty(RR, "parentTriplesMap"));

                if (ref != null) {
                    // 数据属性 或 rdfs:label
                    String col = ref.getObject().asLiteral().getString();
                    if (RDFS_LABEL.equals(propIri)) {
                        map.labelCol = col;
                    } else {
                        DataProp dp = new DataProp();
                        dp.propIri = propIri;
                        dp.column = col;
                        Statement dtStmt = om.getProperty(model.createProperty(RR, "datatype"));
                        if (dtStmt != null && dtStmt.getObject().isURIResource()) {
                            dp.datatypeIri = dtStmt.getObject().asResource().getURI();
                        }
                        map.dataProps.add(dp);
                    }
                } else if (tpl != null) {
                    // 对象属性模板直连 / 同表模板 / 模板兜底
                    String t = tpl.getObject().asLiteral().getString();
                    int brace = t.lastIndexOf("_{");
                    ObjectProp op = new ObjectProp();
                    op.srcMapId = map.mapId;
                    op.propIri = propIri;
                    op.mode = "template";
                    if (brace > 0 && t.endsWith("}")) {
                        op.templatePrefix = t.substring(0, brace);
                        op.templateCol = t.substring(brace + 2, t.length() - 1);
                    }
                    plan.objectProps.add(op);
                } else if (parentMap != null) {
                    // 对象属性 join / 复合 join
                    ObjectProp op = new ObjectProp();
                    op.srcMapId = map.mapId;
                    op.propIri = propIri;
                    op.tgtMapId = parentMap.getObject().asResource().getLocalName();
                    for (StmtIterator jcIt = om.listProperties(model.createProperty(RR, "joinCondition")); jcIt.hasNext(); ) {
                        Resource jc = jcIt.next().getObject().asResource();
                        Statement child = jc.getProperty(model.createProperty(RR, "child"));
                        Statement parent = jc.getProperty(model.createProperty(RR, "parent"));
                        if (child != null) op.srcCols.add(child.getObject().asLiteral().getString());
                        if (parent != null) op.tgtCols.add(parent.getObject().asLiteral().getString());
                    }
                    if (op.srcCols.size() > 1) {
                        op.mode = "composite";
                    } else {
                        op.mode = "join";
                        if (!op.srcCols.isEmpty()) op.srcCol = op.srcCols.get(0);
                        if (!op.tgtCols.isEmpty()) op.tgtCol = op.tgtCols.get(0);
                    }
                    plan.objectProps.add(op);
                }
            }

            plan.maps.add(map);
            plan.mapsById.put(map.mapId, map);
        }

        return plan;
    }

    // ==================== 三元组节点构建 ====================

    /**
     * 单元格序列化：null→空、数字→toString、其它→去空白+sanitize+日期时间规范化。
     * 实现与 CSV 导出/样本校验共用 {@link RmlEngineUtils#cellText}，保证两条执行路径一致。
     */
    public static String cellText(Object v) {
        return RmlEngineUtils.cellText(v);
    }

    /** 主语 IRI：subjectPrefix + "_" + idValue；idCol 为 _pk_id/_row_id 时用原始代理值（与 TableCsvSink 一致）。 */
    public static String subjectIri(TripleMap map, Map<String, Object> row,
                                    List<String> compositePkCols, long rowIndex) {
        String idValue;
        if (CompositeKeyUtil.SURROGATE_COL.equals(map.idCol)) {
            idValue = CompositeKeyUtil.encodeRow(row, compositePkCols == null ? List.of() : compositePkCols);
        } else if ("_row_id".equals(map.idCol)) {
            idValue = String.valueOf(rowIndex);
        } else {
            idValue = cellText(row.get(map.idCol));
        }
        return map.subjectPrefix + "_" + idValue;
    }

    // ==================== 带类型字面量的词法规范化 ====================

    /** 按目标 datatype 规范化词法（日期时间/布尔/数值/hex），实现统一在 {@link RmlEngineUtils#normalizeTypedLexical}。 */
    private static String normalizeLexical(String lexical, String datatypeIri) {
        return RmlEngineUtils.normalizeTypedLexical(lexical, datatypeIri);
    }

    /**
     * 字面量节点：datatypeIri 为 null 时无类型字面量；用 getSafeTypeByName 构造（未注册的自定义类型也返回占位 RDFDatatype，不会 NPE）。
     * <p>日期时间类先规范化词法（SQL 的 {@code YYYY-MM-DD HH:MM:SS} → {@code YYYY-MM-DDTHH:MM:SS}）；
     * 词法与声明类型不兼容时（如 ID 串配 xsd:integer、非法日期 0000-00-00）回退为 xsd:string，
     * 避免向 TDB2 写入非法类型字面量。TDB2 本身不限类型，存成 xsd:string 是因为这里传入的就是字符串节点。</p>
     */
    public static Node literalNode(String lexical, String datatypeIri) {
        if (datatypeIri == null || datatypeIri.isEmpty()) {
            return NodeFactory.createLiteralString(lexical);
        }
        // rdf:langString 必须带语言标签；实例数据没有语言信息，回退 xsd:string，避免写出非法 RDF
        if ("http://www.w3.org/1999/02/22-rdf-syntax-ns#langString".equals(datatypeIri)) {
            return NodeFactory.createLiteralString(lexical);
        }
        org.apache.jena.datatypes.TypeMapper typeMapper = org.apache.jena.datatypes.TypeMapper.getInstance();
        // XSD 类型统一按规范大小写重建；拼写错误（如 xsd:datatime）会拿到占位 RDFDatatype 并原样写入 TDB2，
        // 查询端无法识别，这里统一回退字符串。Jena 未注册但合法的类型（NMTOKENS/anyAtomicType）保留占位类型。
        if (datatypeIri.startsWith("http://www.w3.org/2001/XMLSchema#")) {
            String canonical = RmlEngineUtils.canonicalXsdDatatype(datatypeIri);
            if (canonical == null) {
                log.warn("[DIRECT] 未注册的 XSD 数据类型 {}，按字符串写入: {}", datatypeIri, lexical);
                return NodeFactory.createLiteralString(lexical);
            }
            datatypeIri = "http://www.w3.org/2001/XMLSchema#" + canonical.substring("xsd:".length());
        }
        org.apache.jena.datatypes.RDFDatatype dt = typeMapper.getSafeTypeByName(datatypeIri);
        String normalized = normalizeLexical(lexical, datatypeIri);
        if (!dt.isValid(normalized)) {
            if (log.isDebugEnabled()) {
                log.debug("[DIRECT] 词法与 {} 不兼容，回退 xsd:string: {}", datatypeIri, lexical);
            }
            return NodeFactory.createLiteralString(lexical);
        }
        return NodeFactory.createLiteralDT(normalized, dt);
    }
}
