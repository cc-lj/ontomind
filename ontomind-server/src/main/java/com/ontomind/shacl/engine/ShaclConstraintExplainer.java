package com.ontomind.shacl.engine;

import com.ontomind.shacl.model.ShaclConstraintRule;
import com.ontomind.shacl.model.ShaclGraphClass;
import com.ontomind.shacl.model.ShaclGraphProperty;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFList;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.ResIterator;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.RDF;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 把 SHACL 形状 TTL 翻译成一条条中文自然语言约束规则。
 * 纯 Jena RDF 工具（无 Spring 依赖），只读不校验，供「约束规则说明」展示用。
 */
public final class ShaclConstraintExplainer {

    private static final String SH = "http://www.w3.org/ns/shacl#";

    private ShaclConstraintExplainer() {
    }

    public static List<ShaclConstraintRule> explain(String shapesTtl) {
        Model m = parse(shapesTtl);
        List<ShaclConstraintRule> out = new ArrayList<>();
        ResIterator it = m.listSubjectsWithProperty(RDF.type, shRes("NodeShape"));
        while (it.hasNext()) {
            explainNodeShape(it.next(), out);
        }
        return out;
    }

    /** 把形状 TTL 解析成「类 → 属性 → 约束」的图结构，供 UML 类图渲染。无 sh:targetClass 的形状跳过。 */
    public static List<ShaclGraphClass> explainGraph(String shapesTtl) {
        Model m = parse(shapesTtl);
        List<ShaclGraphClass> out = new ArrayList<>();
        ResIterator it = m.listSubjectsWithProperty(RDF.type, shRes("NodeShape"));
        while (it.hasNext()) {
            Resource shape = it.next();
            List<String> targets = targetClassIris(shape);
            for (String target : targets) {
                List<ShaclGraphProperty> props = new ArrayList<>();
                StmtIterator propIt = shape.listProperties(sh("property"));
                while (propIt.hasNext()) {
                    RDFNode pn = propIt.next().getObject();
                    if (!pn.isResource()) {
                        continue;
                    }
                    Resource ps = pn.asResource();
                    String path = pathIri(ps);
                    if (path == null) {
                        continue; // 复杂路径（如 sh:path 列表）无法落进类图，跳过
                    }
                    props.add(ShaclGraphProperty.builder()
                            .pathIri(path)
                            .datatypeIri(compactResourceIri(ps, sh("datatype")))
                            .valueClassIri(compactResourceIri(ps, sh("class")))
                            .nodeKind(compactResourceIri(ps, sh("nodeKind")))
                            .severity(severityOf(ps))
                            .constraints(constraintParts(ps, false))
                            .build());
                }
                if (!props.isEmpty()) {
                    out.add(ShaclGraphClass.builder().classIri(target).properties(props).build());
                }
            }
        }
        return out;
    }

    private static Model parse(String shapesTtl) {
        Model m = ModelFactory.createDefaultModel();
        RDFParser.create()
                .source(new ByteArrayInputStream(shapesTtl.getBytes(StandardCharsets.UTF_8)))
                .lang(Lang.TURTLE)
                .parse(m);
        return m;
    }

    private static void explainNodeShape(Resource shape, List<ShaclConstraintRule> out) {
        String target = targetDescription(shape);

        boolean any = false;
        StmtIterator props = shape.listProperties(sh("property"));
        while (props.hasNext()) {
            RDFNode pn = props.next().getObject();
            if (!pn.isResource()) {
                continue;
            }
            Resource ps = pn.asResource();
            String path = pathDescription(ps);
            List<String> parts = constraintParts(ps, true);
            if (parts.isEmpty()) {
                continue;
            }
            String desc = (target == null ? "所有节点" : target)
                    + (path == null ? "" : " 的 " + path)
                    + "：" + String.join("，且 ", parts);
            out.add(ShaclConstraintRule.builder()
                    .target(target)
                    .path(path)
                    .description(desc)
                    .severity(severityOf(ps))
                    .build());
            any = true;
        }

        // 无 sh:property 的顶层节点级约束（直接挂在 NodeShape 上的 sh:class / sh:node 等）
        if (!any) {
            List<String> parts = constraintParts(shape, true);
            if (!parts.isEmpty()) {
                String desc = (target == null ? "所有节点" : target) + "：" + String.join("，且 ", parts);
                out.add(ShaclConstraintRule.builder()
                        .target(target)
                        .path(null)
                        .description(desc)
                        .severity(severityOf(shape))
                        .build());
            }
        }
    }

    /** 目标描述：sh:targetClass / targetNode / targetSubjectsOf / targetObjectsOf。 */
    private static String targetDescription(Resource shape) {
        List<String> targets = new ArrayList<>();

        List<String> classes = new ArrayList<>();
        StmtIterator tc = shape.listProperties(sh("targetClass"));
        while (tc.hasNext()) {
            classes.add(compactNode(tc.next().getObject()));
        }
        if (!classes.isEmpty()) {
            targets.add("每个 " + String.join("、", classes) + " 类的实例");
        }

        Resource tn = shape.getPropertyResourceValue(sh("targetNode"));
        if (tn != null) {
            targets.add("节点 " + compactNode(tn));
        }
        Resource ts = shape.getPropertyResourceValue(sh("targetSubjectsOf"));
        if (ts != null) {
            targets.add("属性 " + compactNode(ts) + " 的主语");
        }
        Resource to = shape.getPropertyResourceValue(sh("targetObjectsOf"));
        if (to != null) {
            targets.add("属性 " + compactNode(to) + " 的宾语");
        }
        return targets.isEmpty() ? null : String.join(" 或 ", targets);
    }

    /** 形状的 sh:targetClass 紧凑 IRI 列表（图结构用，无 targetClass 返回空）。 */
    private static List<String> targetClassIris(Resource shape) {
        List<String> out = new ArrayList<>();
        StmtIterator tc = shape.listProperties(sh("targetClass"));
        while (tc.hasNext()) {
            RDFNode n = tc.next().getObject();
            if (n.isURIResource()) {
                out.add(compact(n.asResource().getURI()));
            }
        }
        return out;
    }

    /** 属性路径：简单 IRI 走 compact；复杂/空白路径给占位说明。 */
    private static String pathDescription(Resource ps) {
        Statement st = ps.getProperty(sh("path"));
        if (st == null) {
            return null;
        }
        RDFNode n = st.getObject();
        if (n.isURIResource()) {
            return compact(n.asResource().getURI());
        }
        return "（复杂路径）";
    }

    /** 属性路径紧凑 IRI（图结构用），复杂/空白路径返回 null。 */
    private static String pathIri(Resource ps) {
        Statement st = ps.getProperty(sh("path"));
        if (st == null) {
            return null;
        }
        RDFNode n = st.getObject();
        if (n.isURIResource()) {
            return compact(n.asResource().getURI());
        }
        return null;
    }

    /** 读取某个 IRI 值谓词（sh:datatype / sh:class / sh:nodeKind），返回紧凑 IRI 或 null。 */
    private static String compactResourceIri(Resource r, Property p) {
        Resource v = r.getPropertyResourceValue(p);
        return (v != null && v.isURIResource()) ? compact(v.getURI()) : null;
    }

    /** 逐条读取约束谓词，生成中文片段。includeType=false 时跳过 datatype/class/nodeKind（图结构已单独携带）。 */
    private static List<String> constraintParts(Resource r, boolean includeType) {
        List<String> parts = new ArrayList<>();

        Integer minCount = intValue(r, sh("minCount"));
        Integer maxCount = intValue(r, sh("maxCount"));
        Integer minLen = intValue(r, sh("minLength"));
        Integer maxLen = intValue(r, sh("maxLength"));
        if (minCount != null) {
            parts.add("至少有 " + minCount + " 个值");
        }
        if (maxCount != null) {
            parts.add("至多有 " + maxCount + " 个值");
        }
        if (minLen != null) {
            parts.add("文本长度 ≥ " + minLen);
        }
        if (maxLen != null) {
            parts.add("文本长度 ≤ " + maxLen);
        }

        String minInc = literalValue(r, sh("minInclusive"));
        String maxInc = literalValue(r, sh("maxInclusive"));
        String minExc = literalValue(r, sh("minExclusive"));
        String maxExc = literalValue(r, sh("maxExclusive"));
        if (minInc != null) {
            parts.add("值 ≥ " + minInc);
        }
        if (maxInc != null) {
            parts.add("值 ≤ " + maxInc);
        }
        if (minExc != null) {
            parts.add("值 > " + minExc);
        }
        if (maxExc != null) {
            parts.add("值 < " + maxExc);
        }

        String pattern = literalValue(r, sh("pattern"));
        if (pattern != null) {
            parts.add("文本匹配正则 /" + pattern + "/");
        }

        Resource datatype = r.getPropertyResourceValue(sh("datatype"));
        if (includeType && datatype != null && datatype.isURIResource()) {
            parts.add("值类型为 " + compact(datatype.getURI()));
        }
        Resource clazz = r.getPropertyResourceValue(sh("class"));
        if (includeType && clazz != null && clazz.isURIResource()) {
            parts.add("值必须属于 " + compact(clazz.getURI()) + " 类");
        }
        Resource nk = r.getPropertyResourceValue(sh("nodeKind"));
        if (includeType && nk != null && nk.isURIResource()) {
            String label = nodeKindLabel(nk.getURI());
            if (label != null) {
                parts.add("值必须为 " + label);
            }
        }

        String inList = inList(r);
        if (inList != null) {
            parts.add(inList);
        }
        String hasValue = literalValue(r, sh("hasValue"));
        if (hasValue != null) {
            parts.add("必须包含值 " + hasValue);
        }
        if (r.hasProperty(sh("node"))) {
            parts.add("值须满足嵌套形状约束");
        }
        if (r.hasProperty(sh("not"))) {
            parts.add("值不得满足该嵌套形状约束");
        }
        return parts;
    }

    private static String inList(Resource r) {
        Statement st = r.getProperty(sh("in"));
        if (st == null || !st.getObject().isResource()) {
            return null;
        }
        List<RDFNode> list;
        try {
            list = st.getResource().as(RDFList.class).asJavaList();
        } catch (Exception e) {
            return null;
        }
        List<String> vals = new ArrayList<>();
        for (RDFNode v : list) {
            vals.add(compactNode(v));
        }
        return "取值限定为 {" + String.join("、", vals) + "}";
    }

    private static String severityOf(Resource r) {
        Resource sev = r.getPropertyResourceValue(sh("severity"));
        if (sev != null && sev.isURIResource() && sev.getURI().endsWith("#Warning")) {
            return "warning";
        }
        return "error"; // 缺省即 sh:Violation（error）；sh:Warning 才降级为 warning
    }

    private static Integer intValue(Resource r, Property p) {
        Statement st = r.getProperty(p);
        if (st == null || !st.getObject().isLiteral()) {
            return null;
        }
        try {
            return st.getObject().asLiteral().getInt();
        } catch (Exception e) {
            return null;
        }
    }

    private static String literalValue(Resource r, Property p) {
        Statement st = r.getProperty(p);
        if (st == null) {
            return null;
        }
        return compactNode(st.getObject());
    }

    private static String compactNode(RDFNode n) {
        if (n.isURIResource()) {
            return compact(n.asResource().getURI());
        }
        if (n.isLiteral()) {
            return n.asLiteral().getLexicalForm();
        }
        return n.toString();
    }

    private static String nodeKindLabel(String uri) {
        String local = uri.substring(uri.lastIndexOf('#') + 1);
        switch (local) {
            case "IRI":
                return "IRI";
            case "Literal":
                return "字面量";
            case "BlankNode":
                return "空白节点";
            case "BlankNodeOrIRI":
                return "空白节点或 IRI";
            case "BlankNodeOrLiteral":
                return "空白节点或字面量";
            case "IRIOrLiteral":
                return "IRI 或字面量";
            default:
                return local;
        }
    }

    /** IRI → 短前缀（覆盖常用命名空间），未知保留完整 URI。 */
    private static String compact(String uri) {
        if (uri == null) {
            return null;
        }
        String[][] prefixes = {
                {"http://www.w3.org/ns/shacl#", "sh:"},
                {"http://www.w3.org/2000/01/rdf-schema#", "rdfs:"},
                {"http://www.w3.org/2002/07/owl#", "owl:"},
                {"http://www.w3.org/2001/XMLSchema#", "xsd:"},
                {"http://www.w3.org/1999/02/22-rdf-syntax-ns#", "rdf:"},
                {"http://ontomind.org/ontology#", ":"},
        };
        for (String[] p : prefixes) {
            if (uri.startsWith(p[0])) {
                return p[1] + uri.substring(p[0].length());
            }
        }
        return uri;
    }

    private static Property sh(String local) {
        return ResourceFactory.createProperty(SH, local);
    }

    private static Resource shRes(String local) {
        return ResourceFactory.createResource(SH + local);
    }
}
