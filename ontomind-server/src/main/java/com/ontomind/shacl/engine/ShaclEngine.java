package com.ontomind.shacl.engine;

import com.ontomind.shacl.model.ShaclViolationDto;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.shacl.validation.ReportEntry;
import org.apache.jena.shacl.validation.Severity;
import org.apache.jena.shacl.vocabulary.SHACL;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 纯 Jena SHACL 管线（无 Spring 依赖，可独立单测）。
 * 封装 Jena 5.6.0 jena-shacl 的底层 API，供 REST / MCP / 实例化闸门复用。
 */
public final class ShaclEngine {

    private ShaclEngine() {
    }

    /**
     * 解析 SHACL 形状 TTL 字符串为内存形状 Graph（形状图不需要推理）。
     *
     * @throws org.apache.jena.riot.RiotException 语法非法时抛出
     */
    public static Graph parseShapesGraph(String shapesTtl) {
        Model model = ModelFactory.createDefaultModel();
        RDFParser.create()
                .source(new ByteArrayInputStream(shapesTtl.getBytes(StandardCharsets.UTF_8)))
                .lang(Lang.TURTLE)
                .parse(model);
        return model.getGraph();
    }

    /**
     * 检测形状图中是否包含任何 sh:sparql 约束（Spec 禁 sh:sparql，避免大图逐焦点节点跑查询爆炸）。
     */
    public static boolean containsSparqlConstraint(Graph shapesGraph) {
        return shapesGraph.find(Node.ANY, SHACL.sparql, Node.ANY).hasNext();
    }

    /**
     * 解析形状 TTL 并拒绝含 sh:sparql 的形状（Spec 形状编写禁令统一入口）。
     *
     * @throws org.apache.jena.riot.RiotException 语法非法时抛出
     * @throws IllegalArgumentException          含 sh:sparql 约束时抛出
     */
    public static Graph parseShapesGraphRejectingSparql(String shapesTtl) {
        Graph graph = parseShapesGraph(shapesTtl);
        if (containsSparqlConstraint(graph)) {
            throw new IllegalArgumentException("SHACL 形状禁止使用 sh:sparql 约束（大图逐焦点节点跑查询会爆炸）");
        }
        return graph;
    }

    /**
     * 运行 SHACL 校验。dataGraph 可为 TDB2 磁盘图（流式、零额外堆内存）。
     * 仅上报 sh:Violation → error / sh:Warning → warning；Info 与自定义严重度跳过。
     */
    public static List<ShaclViolationDto> validate(Graph shapesGraph, Graph dataGraph) {
        ValidationReport report = ShaclValidator.get().validate(shapesGraph, dataGraph);
        List<ShaclViolationDto> out = new ArrayList<>();
        for (ReportEntry entry : report.getEntries()) {
            Severity severity = entry.severity();
            Node level = severity == null ? null : severity.level();
            boolean isError = SHACL.Violation.equals(level);
            boolean isWarning = SHACL.Warning.equals(level);
            if (!isError && !isWarning) {
                continue;
            }
            out.add(ShaclViolationDto.builder()
                    .focusNode(renderNode(entry.focusNode()))
                    .resultPath(entry.resultPath() == null ? null : entry.resultPath().toString())
                    .message(entry.message())
                    .severity(isError ? "error" : "warning")
                    .sourceShape(renderNode(entry.source()))
                    .value(renderNode(entry.value()))
                    .build());
        }
        return out;
    }

    private static String renderNode(Node node) {
        if (node == null) {
            return null;
        }
        if (node.isURI()) {
            return node.getURI();
        }
        if (node.isBlank()) {
            return "_:" + node.getBlankNodeLabel();
        }
        if (node.isLiteral()) {
            return node.getLiteralLexicalForm();
        }
        return node.toString();
    }
}
