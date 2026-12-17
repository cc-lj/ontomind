package com.ontomind.oxirs;

import com.ontomind.oxirs.grpc.Triple;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 逐条校验零分配 wire size 与 protobuf 实际序列化大小一致（字段/空串/UTF-8/blank/typed literal）。 */
class IncrementalUpdateServiceWireSizeTest {

    @Test
    void fastSizeMatchesProtobufSerializedSize() {
        Model m = ModelFactory.createDefaultModel();
        String ns = "http://example.org/中文#";
        Resource s = m.createResource(ns + "s");
        Resource b = m.createResource();
        var p = m.createProperty(ns + "p");
        m.add(s, RDF.type, m.createResource(ns + "C"));
        m.add(s, p, "plain");
        m.add(s, p, "中文测试");
        m.add(s, p, "emoji 😀");
        m.add(s, p, "");
        m.add(s, p, m.createLiteral("lang", "zh-CN"));
        m.add(s, p, m.createTypedLiteral(42));
        m.add(s, p, m.createTypedLiteral("2026-12-16", "http://www.w3.org/2001/XMLSchema#date"));
        m.add(b, p, s);
        m.add(s, p, b);
        m.add(s, p, "x".repeat(300));   // 2 字节 varint 长度

        StmtIterator it = m.listStatements();
        int checked = 0;
        while (it.hasNext()) {
            Statement st = it.nextStatement();
            assertEquals(toProtoTriple(st).getSerializedSize(), IncrementalUpdateService.serializedSizeOf(st),
                    "wire size mismatch for " + st);
            checked++;
        }
        it.close();
        assertEquals(11, checked);
    }

    private static Triple toProtoTriple(Statement st) {
        Triple.Builder b = Triple.newBuilder();
        if (st.getSubject().isURIResource()) b.setSubject(st.getSubject().getURI());
        else b.setSubject("_:" + st.getSubject().getId().getLabelString());
        b.setPredicate(st.getPredicate().getURI());
        if (st.getObject().isLiteral()) {
            b.setObject(st.getObject().asLiteral().getString()).setIsLiteral(true);
            String dt = st.getObject().asLiteral().getDatatypeURI();
            if (dt != null) b.setDatatype(dt);
            String lang = st.getObject().asLiteral().getLanguage();
            if (lang != null && !lang.isEmpty()) b.setLanguage(lang);
        } else if (st.getObject().isURIResource()) {
            b.setObject(st.getObject().asResource().getURI()).setIsLiteral(false);
        } else {
            b.setObject("_:" + st.getObject().asResource().getId().getLabelString()).setIsLiteral(false);
        }
        return b.build();
    }
}
