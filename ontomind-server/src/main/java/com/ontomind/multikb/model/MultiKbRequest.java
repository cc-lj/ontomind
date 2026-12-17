package com.ontomind.multikb.model;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import lombok.Data;

import java.util.List;

public class MultiKbRequest {

    @Data
    @Schema(description = "多知识库 SPARQL 查询请求")
    public static class SparqlQueryRequest {
        @NotEmpty(message = "本体实例ID列表不能为空")
        @Schema(description = "本体实例ID列表 (instanceId 或 graphUri)", example = "[\"inst-uuid-1\", \"inst-uuid-2\"]")
        private List<String> instanceIds;

        @NotBlank(message = "SPARQL查询语句不能为空")
        @Schema(description = "SPARQL 查询语句", example = "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10")
        private String query;
    }

    @Data
    @Schema(description = "多知识库 Schema 探测请求")
    public static class ProbeSchemaRequest {
        @NotEmpty(message = "本体实例ID列表不能为空")
        @Schema(description = "本体实例ID列表")
        private List<String> instanceIds;
    }

    @Data
    @Schema(description = "获取知识库 RDF 数据请求")
    public static class RdfDataRequest {
        @NotBlank(message = "本体实例ID不能为空")
        @Schema(description = "本体实例ID")
        private String instanceId;

        @Schema(description = "RDF 格式: turtle, rdfxml, jsonld, ntriples", example = "turtle", defaultValue = "turtle")
        private String format;
    }
}
