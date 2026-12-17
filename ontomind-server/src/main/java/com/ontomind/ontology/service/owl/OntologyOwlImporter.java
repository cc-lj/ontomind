package com.ontomind.ontology.service.owl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.ontology.model.LinkType;
import com.ontomind.ontology.model.ObjectType;
import com.ontomind.ontology.model.Ontology;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.OWL;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.springframework.stereotype.Component;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OWL 2 本体导入器。
 * <p>把 RDF/XML、Turtle、JSON-LD 等 RDF 序列化的 OWL 本体解析为平台 DB 模型：
 * <ul>
 *   <li>owl:Class / rdfs:Class（含 rdfs:subClassOf 隐式声明的类）→ {@link ObjectType}</li>
 *   <li>owl:ObjectProperty / owl:AnnotationProperty → {@link LinkType}（domain/range 展开 owl:unionOf）</li>
 *   <li>owl:DatatypeProperty → 按 domain 分组写入对应 {@link ObjectType#propertiesJson}</li>
 * </ul>
 * 之前此处是 stub（直接返回空结果），导致 Protégé 导出的手工新增属性永远无法写回
 * tm_object_type / tm_link_type。
 */
@Slf4j
@Component
public class OntologyOwlImporter {

    private final ObjectMapper objectMapper;

    public OntologyOwlImporter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * OWL导入结果
     */
    public static class OwlImportResult {
        private Ontology ontology;
        private List<ObjectType> objectTypes;
        private List<LinkType> linkTypes;

        public OwlImportResult(Ontology ontology, List<ObjectType> objectTypes, List<LinkType> linkTypes) {
            this.ontology = ontology;
            this.objectTypes = objectTypes;
            this.linkTypes = linkTypes;
        }

        public Ontology getOntology() { return ontology; }
        public List<ObjectType> getObjectTypes() { return objectTypes; }
        public List<LinkType> getLinkTypes() { return linkTypes; }
    }

    /**
     * 导入OWL格式的本体
     *
     * @param content OWL内容字符串
     * @param format  格式 (rdfxml, turtle, jsonld, ntriples, ...)
     * @return 导入结果，包含本体、对象类型和关联类型
     */
    public OwlImportResult importFromOwl(String content, String format) {
        try {
            log.info("导入OWL本体: format={}, content长度={}", format, content == null ? 0 : content.length());
            Lang lang = resolveLang(format);
            Model model = ModelFactory.createDefaultModel();
            if (!parse(content, lang, model)) {
                throw new BusinessException("OWL 内容解析失败（未产生任何三元组）");
            }

            Ontology ontology = Ontology.builder()
                    .name(extractOntologyName(model))
                    .description(extractOntologyComment(model))
                    .build();

            List<ObjectType> objectTypes = new ArrayList<>();
            List<LinkType> linkTypes = new ArrayList<>();

            // 1. 类
            for (Resource r : collectClassResources(model)) {
                String iri = r.getURI();
                if (iri == null || iri.startsWith("http://www.w3.org/")) continue;
                String label = literalValue(r, RDFS.label);
                if (label == null || label.isBlank()) label = localName(iri);
                objectTypes.add(ObjectType.builder()
                        .iri(iri)
                        .label(label)
                        .parentIri(firstObjectUri(r, RDFS.subClassOf))
                        .description(literalValue(r, RDFS.comment))
                        .build());
            }

            // 2. 对象属性 / 注解属性 → LinkType（domain/range 展开 owl:unionOf，各组合一条）
            for (Resource r : typedResources(model, OWL.ObjectProperty, OWL.AnnotationProperty)) {
                String iri = r.getURI();
                if (iri == null || iri.startsWith("http://www.w3.org/")) continue;
                String label = literalValue(r, RDFS.label);
                if (label == null || label.isBlank()) label = localName(iri);
                String description = literalValue(r, RDFS.comment);
                List<String> domains = collectClassIris(model, r, RDFS.domain);
                List<String> ranges = collectClassIris(model, r, RDFS.range);
                if (domains.isEmpty()) domains.add(null);
                if (ranges.isEmpty()) ranges.add(null);
                for (String d : domains) {
                    for (String rg : ranges) {
                        linkTypes.add(LinkType.builder()
                                .iri(iri).label(label).sourceType(d).targetType(rg).description(description).build());
                    }
                }
            }

            // 3. 数据属性 → 按 domain 分组 → 写回对应 ObjectType.propertiesJson
            Map<String, List<Map<String, String>>> dataPropsByDomain = new LinkedHashMap<>();
            for (Resource r : typedResources(model, OWL.DatatypeProperty)) {
                String iri = r.getURI();
                if (iri == null || iri.startsWith("http://www.w3.org/")) continue;
                String label = literalValue(r, RDFS.label);
                if (label == null || label.isBlank()) label = localName(iri);
                String range = firstObjectString(r, RDFS.range);
                if (range == null || range.isBlank()) range = "http://www.w3.org/2001/XMLSchema#string";
                List<String> domains = collectClassIris(model, r, RDFS.domain);
                if (domains.isEmpty()) domains.add("");
                for (String dm : domains) {
                    Map<String, String> entry = new LinkedHashMap<>();
                    entry.put("iri", iri);
                    entry.put("label", label);
                    entry.put("range", range);
                    if (dm != null && !dm.isBlank()) entry.put("domain", dm);
                    dataPropsByDomain.computeIfAbsent(dm == null ? "" : dm, k -> new ArrayList<>()).add(entry);
                }
            }
            if (!dataPropsByDomain.isEmpty()) {
                attachDataProps(objectTypes, dataPropsByDomain);
            }

            log.info("OWL导入解析完成: 类={}, 对象属性={}, 数据属性域组={}",
                    objectTypes.size(), linkTypes.size(), dataPropsByDomain.size());
            return new OwlImportResult(ontology, objectTypes, linkTypes);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("OWL导入失败", e);
            throw new BusinessException("OWL导入失败: " + e.getMessage());
        }
    }

    /** 格式 → Jena Lang。仅支持 RDF 序列化格式；OWL/XML、functional、manchester 非 RDF 序列化，Jena 无法解析。 */
    private Lang resolveLang(String format) {
        if (format == null) return Lang.TURTLE;
        return switch (format.toLowerCase()) {
            case "rdfxml", "xml", "rdf/xml" -> Lang.RDFXML;
            case "turtle", "ttl" -> Lang.TURTLE;
            case "jsonld", "json-ld" -> Lang.JSONLD;
            case "ntriples", "nt" -> Lang.NTRIPLES;
            case "trig" -> Lang.TRIG;
            case "nquads", "nq" -> Lang.NQUADS;
            default -> throw new BusinessException("不支持的 OWL 格式: " + format + "（支持 rdfxml/turtle/jsonld/ntriples 等 RDF 序列化）");
        };
    }

    /** 解析内容到模型：RDFParser 优先，失败回退 Model.read；返回是否产生新三元组。 */
    private boolean parse(String content, Lang lang, Model model) {
        if (content == null || content.isBlank()) return false;
        long before = model.size();
        try {
            RDFParser.create().fromString(content).lang(lang).checking(false).parse(model);
        } catch (Exception e) {
            log.warn("RDFParser 解析失败，回退 Model.read: {}", e.getMessage());
            try {
                model.read(new StringReader(content), null, lang.getName());
            } catch (Exception e2) {
                log.warn("Model.read 回退也失败: {}", e2.getMessage());
            }
        }
        return model.size() > before;
    }

    /** 本体名：owl:Ontology 的 rdfs:label，缺省用固定名。 */
    private String extractOntologyName(Model model) {
        for (Resource r : typedResources(model, OWL.Ontology)) {
            String label = literalValue(r, RDFS.label);
            if (label != null && !label.isBlank()) return label;
        }
        return "导入的本体";
    }

    private String extractOntologyComment(Model model) {
        for (Resource r : typedResources(model, OWL.Ontology)) {
            String c = literalValue(r, RDFS.comment);
            if (c != null && !c.isBlank()) return c;
        }
        return null;
    }

    /** 收集显式 owl:Class / rdfs:Class 声明 + rdfs:subClassOf 隐式声明的类，剔除 owl:Ontology 实例。 */
    private Set<Resource> collectClassResources(Model model) {
        Set<Resource> out = new LinkedHashSet<>();
        out.addAll(typedResources(model, OWL.Class, RDFS.Class));
        StmtIterator it = model.listStatements(null, RDFS.subClassOf, (RDFNode) null);
        while (it.hasNext()) {
            Statement st = it.next();
            if (st.getSubject().isURIResource()) out.add(st.getSubject());
        }
        out.removeAll(typedResources(model, OWL.Ontology));
        return out;
    }

    /** 所有 rdf:type 命中给定类型之一的主语（URI 资源）。 */
    private Set<Resource> typedResources(Model model, Resource... types) {
        Set<String> typeUris = new HashSet<>();
        for (Resource t : types) typeUris.add(t.getURI());
        Set<Resource> out = new LinkedHashSet<>();
        StmtIterator it = model.listStatements(null, RDF.type, (RDFNode) null);
        while (it.hasNext()) {
            Statement st = it.next();
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()
                    && typeUris.contains(st.getObject().asResource().getURI())) {
                out.add(st.getSubject());
            }
        }
        return out;
    }

    /** 取某属性的所有对象类 IRI，展开 owl:unionOf / owl:intersectionOf 匿名类表达式。 */
    private List<String> collectClassIris(Model model, Resource subject, Property prop) {
        List<String> out = new ArrayList<>();
        StmtIterator it = subject.listProperties(prop);
        while (it.hasNext()) {
            RDFNode node = it.next().getObject();
            if (node.isURIResource()) {
                out.add(node.asResource().getURI());
            } else if (node.isAnon()) {
                collectAnonMembers(model, node.asResource(), out);
            }
        }
        return out;
    }

    private void collectAnonMembers(Model model, Resource anon, List<String> out) {
        for (Property listProp : new Property[]{ OWL.unionOf, OWL.intersectionOf }) {
            StmtIterator it = anon.listProperties(listProp);
            while (it.hasNext()) {
                RDFNode head = it.next().getObject();
                if (head.isResource()) collectRdfList(head.asResource(), out);
            }
        }
    }

    private void collectRdfList(Resource head, List<String> out) {
        Set<Resource> seen = new HashSet<>();
        Resource cur = head;
        while (cur != null && cur.isAnon() && seen.add(cur)) {
            Statement first = cur.getProperty(RDF.first);
            if (first != null && first.getObject().isURIResource()) {
                out.add(first.getObject().asResource().getURI());
            }
            Statement rest = cur.getProperty(RDF.rest);
            if (rest == null || !rest.getObject().isResource() || rest.getObject().equals(RDF.nil)) break;
            cur = rest.getObject().asResource();
        }
    }

    /** 把按 domain 分组的数据属性写回对应 ObjectType.propertiesJson；domain 未精确命中时按命名空间兜底。 */
    private void attachDataProps(List<ObjectType> objectTypes, Map<String, List<Map<String, String>>> dataPropsByDomain) {
        Set<String> matched = new HashSet<>();
        for (ObjectType ot : objectTypes) {
            List<Map<String, String>> props = dataPropsByDomain.get(ot.getIri());
            if (props == null || props.isEmpty()) continue;
            setPropertiesJson(ot, props);
            matched.add(ot.getIri());
        }
        for (Map.Entry<String, List<Map<String, String>>> e : dataPropsByDomain.entrySet()) {
            if (matched.contains(e.getKey()) || e.getKey() == null || e.getKey().isBlank()) continue;
            String ns = namespaceOf(e.getKey());
            if (ns == null) continue;
            for (ObjectType ot : objectTypes) {
                if (ot.getIri() != null && ns.equals(namespaceOf(ot.getIri()))) {
                    setPropertiesJson(ot, e.getValue());
                    matched.add(e.getKey());
                    break;
                }
            }
        }
        if (matched.size() < dataPropsByDomain.size()) {
            log.warn("OWL导入: {} 组数据属性的 domain 未匹配到任何类，已丢弃", dataPropsByDomain.size() - matched.size());
        }
    }

    private void setPropertiesJson(ObjectType ot, List<Map<String, String>> props) {
        try {
            ot.setPropertiesJson(objectMapper.writeValueAsString(props));
        } catch (Exception e) {
            log.warn("序列化数据属性 propertiesJson 失败: iri={}", ot.getIri(), e);
        }
    }

    private String literalValue(Resource res, Property prop) {
        Statement st = res.getProperty(prop);
        if (st != null && st.getObject().isLiteral()) return st.getObject().asLiteral().getString();
        return null;
    }

    private String firstObjectUri(Resource res, Property prop) {
        StmtIterator it = res.listProperties(prop);
        while (it.hasNext()) {
            RDFNode n = it.next().getObject();
            if (n.isURIResource()) return n.asResource().getURI();
        }
        return null;
    }

    private String firstObjectString(Resource res, Property prop) {
        StmtIterator it = res.listProperties(prop);
        while (it.hasNext()) {
            RDFNode n = it.next().getObject();
            if (n.isURIResource()) return n.asResource().getURI();
            if (n.isLiteral()) return n.asLiteral().getString();
        }
        return null;
    }

    private String localName(String iri) {
        if (iri == null || iri.isBlank()) return null;
        int i = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
        return i >= 0 ? iri.substring(i + 1) : iri;
    }

    private String namespaceOf(String iri) {
        if (iri == null) return null;
        int i = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
        return i >= 0 ? iri.substring(0, i + 1) : iri;
    }
}
