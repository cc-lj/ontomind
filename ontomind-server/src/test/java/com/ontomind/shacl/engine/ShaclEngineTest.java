package com.ontomind.shacl.engine;

import com.ontomind.shacl.model.ShaclViolationDto;
import org.apache.jena.graph.Graph;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SHACL 引擎纯内存单测：覆盖形状解析、sh:sparql 拒收、违规/合规判定与 severity 映射。
 */
class ShaclEngineTest {

    private static final String SHAPES =
            "@prefix sh: <http://www.w3.org/ns/shacl#> .\n"
            + "@prefix ex: <http://example.org/> .\n"
            + "ex:PersonShape a sh:NodeShape ;\n"
            + "    sh:targetClass ex:Person ;\n"
            + "    sh:property [ sh:path ex:name ; sh:minCount 1 ] .\n";

    private static final String SHAPES_WARNING =
            "@prefix sh: <http://www.w3.org/ns/shacl#> .\n"
            + "@prefix ex: <http://example.org/> .\n"
            + "ex:PersonShape a sh:NodeShape ;\n"
            + "    sh:targetClass ex:Person ;\n"
            + "    sh:property [ sh:path ex:name ; sh:minCount 1 ; sh:severity sh:Warning ] .\n";

    private static final String SHAPES_SPARQL =
            "@prefix sh: <http://www.w3.org/ns/shacl#> .\n"
            + "@prefix ex: <http://example.org/> .\n"
            + "ex:PersonShape a sh:NodeShape ;\n"
            + "    sh:targetClass ex:Person ;\n"
            + "    sh:sparql [ a sh:SPARQLConstraint ; sh:message \"no\" ; sh:select \"SELECT $this WHERE { }\" ] .\n";

    private static final String DATA_OK =
            "@prefix ex: <http://example.org/> .\n"
            + "ex:alice a ex:Person ; ex:name \"Alice\" .\n";

    private static final String DATA_MISSING_NAME =
            "@prefix ex: <http://example.org/> .\n"
            + "ex:alice a ex:Person .\n";

    private static Graph graph(String ttl) {
        Model m = ModelFactory.createDefaultModel();
        RDFParser.create()
                .source(new ByteArrayInputStream(ttl.getBytes(StandardCharsets.UTF_8)))
                .lang(Lang.TURTLE)
                .parse(m);
        return m.getGraph();
    }

    @Test
    void parseShapesGraph_parsesValidTtl() {
        Graph g = ShaclEngine.parseShapesGraph(SHAPES);
        assertFalse(g.isEmpty());
    }

    @Test
    void containsSparqlConstraint_detectsShSparql() {
        assertFalse(ShaclEngine.containsSparqlConstraint(graph(SHAPES)));
        assertTrue(ShaclEngine.containsSparqlConstraint(graph(SHAPES_SPARQL)));
    }

    @Test
    void parseShapesGraphRejectingSparql_throwsOnSparql() {
        assertThrows(IllegalArgumentException.class,
                () -> ShaclEngine.parseShapesGraphRejectingSparql(SHAPES_SPARQL));
        assertNotNull(ShaclEngine.parseShapesGraphRejectingSparql(SHAPES));
    }

    @Test
    void validate_conformingDataYieldsNoViolations() {
        List<ShaclViolationDto> entries = ShaclEngine.validate(graph(SHAPES), graph(DATA_OK));
        assertTrue(entries.isEmpty());
    }

    @Test
    void validate_violatingDataYieldsErrorEntry() {
        List<ShaclViolationDto> entries = ShaclEngine.validate(graph(SHAPES), graph(DATA_MISSING_NAME));
        assertFalse(entries.isEmpty());
        ShaclViolationDto e = entries.get(0);
        assertEquals("error", e.getSeverity());
        assertNotNull(e.getFocusNode());
        assertNotNull(e.getResultPath());
    }

    @Test
    void validate_mapsWarningSeverity() {
        List<ShaclViolationDto> entries = ShaclEngine.validate(graph(SHAPES_WARNING), graph(DATA_MISSING_NAME));
        assertFalse(entries.isEmpty());
        assertEquals("warning", entries.get(0).getSeverity());
    }
}
