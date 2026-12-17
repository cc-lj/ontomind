package com.ontomind.tablerelationship.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.util.LlmHttpClientFactory;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.repository.ModelConfigRepository;
import com.ontomind.modelconfig.repository.ModelProviderRepository;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.RelationshipType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * 默认 join 角色选择 —— 对同一 (源表, 目标表) 的多条单列关系，选定「无条件 join」的默认角色。
 *
 * <p>先确定性兜底（源列名字典序最小），
 * 若配置了 LLM 则优先询问 LLM，弃权/失败时保留确定性结果。多角色外键（billing/shipping address）
 * 由此在语义层获得唯一的默认连接路径。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DefaultJoinSelector {

    private final ModelProviderRepository modelProviderRepository;
    private final ModelConfigRepository modelConfigRepository;
    private final ObjectMapper objectMapper;

    private static final String SYSTEM_PROMPT = """
            你在为两张表选择默认的外键连接关系。同一张源表可能有多列指向同一目标表，每列代表不同的业务角色。
            请选出「无条件 join 两表」时最自然的一条。只返回一个 JSON 对象：{"source_column": "列名"}。
            若上下文不足以判断则返回 {"source_column": null}。不要编造列名。""";

    /**
     * 统一重打默认 join 标记：确定性基线 + 可选 LLM 覆盖。覆盖 FK / 推断 FK / LLM 发现的所有
     * MANY_TO_ONE 单列角色。失败一律回退确定性结果，绝不抛异常。
     */
    public void refineDefaultJoins(List<TableRelationship> relationships, String providerId,
                                   String modelId, Map<String, DomainTable> tablesById) {
        Map<String, List<TableRelationship>> groups = new LinkedHashMap<>();
        for (TableRelationship r : relationships) {
            if (r.getRelationshipType() != RelationshipType.MANY_TO_ONE) {
                continue;
            }
            List<String> src = RelationshipMetadata.parseColumns(objectMapper, r.getSourceColumns());
            if (src.size() != 1) {
                continue;
            }
            groups.computeIfAbsent(r.getSourceTableId() + ":" + r.getTargetTableId(),
                    k -> new ArrayList<>()).add(r);
        }

        boolean hasLlm = providerId != null && modelId != null && !modelId.isBlank();
        for (List<TableRelationship> group : groups.values()) {
            if (group.size() == 1) {
                RelationshipMetadata.setDefaultJoin(objectMapper, group.get(0), true);
                continue;
            }
            TableRelationship def = deterministicDefault(group);
            if (hasLlm) {
                String chosen = selectWithLlm(group, providerId, modelId, tablesById);
                if (chosen != null) {
                    for (TableRelationship r : group) {
                        List<String> src = RelationshipMetadata.parseColumns(objectMapper, r.getSourceColumns());
                        if (src.size() == 1 && src.get(0).equalsIgnoreCase(chosen)) {
                            def = r;
                        }
                    }
                }
            }
            for (TableRelationship r : group) {
                RelationshipMetadata.setDefaultJoin(objectMapper, r, r == def);
            }
        }
    }

    private TableRelationship deterministicDefault(List<TableRelationship> group) {
        return group.stream()
                .min(Comparator
                        .comparing((TableRelationship r) -> firstSourceCol(r).toLowerCase())
                        .thenComparing(r -> r.getId() == null ? "" : r.getId()))
                .orElse(group.get(0));
    }

    private String firstSourceCol(TableRelationship r) {
        List<String> src = RelationshipMetadata.parseColumns(objectMapper, r.getSourceColumns());
        return src.isEmpty() ? "" : src.get(0);
    }

    private String selectWithLlm(List<TableRelationship> group, String providerId, String modelId,
                                 Map<String, DomainTable> tablesById) {
        try {
            ModelProvider provider = modelProviderRepository.findById(providerId).orElse(null);
            if (provider == null) {
                return null;
            }
            ModelConfig config = modelConfigRepository.findByProviderIdAndModelId(providerId, modelId).orElse(null);
            int maxTokens = (config != null && config.getMaxTokens() != null) ? config.getMaxTokens() : 65536;

            String apiUrl = provider.getApiUrl().trim()
                    .replaceAll("^(https?://)+", "$1").replaceAll("/$", "").replaceAll("/responses$", "");
            if (!apiUrl.endsWith("/chat/completions")) {
                apiUrl = apiUrl + "/chat/completions";
            }
            String apiKey = provider.getApiKey() != null ? provider.getApiKey() : "";

            TableRelationship first = group.get(0);
            DomainTable srcTbl = tablesById.get(first.getSourceTableId());
            DomainTable tgtTbl = tablesById.get(first.getTargetTableId());
            String srcName = srcTbl != null ? srcTbl.getTableName() : first.getSourceTableId();
            String tgtName = tgtTbl != null ? tgtTbl.getTableName() : first.getTargetTableId();

            StringBuilder candidates = new StringBuilder();
            for (TableRelationship r : group) {
                candidates.append("- ").append(firstSourceCol(r)).append("\n");
            }
            String user = "源表: " + srcName + "\n目标表: " + tgtName
                    + "\n候选源列:\n" + candidates + "\n请返回 JSON。";

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", modelId);
            body.put("messages", List.of(
                    Map.of("role", "system", "content", SYSTEM_PROMPT),
                    Map.of("role", "user", "content", user)));
            body.put("temperature", 0.0);
            body.put("max_tokens", maxTokens);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", ModelProvider.authHeaderValue(apiKey, provider.getAuthScheme()))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .timeout(Duration.ofSeconds(60))
                    .build();

            HttpResponse<String> resp = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors())
                    .send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("默认join选择 LLM 返回 {}", resp.statusCode());
                return null;
            }
            String content = extractContent(resp.body());
            if (content == null) {
                return null;
            }
            int a = content.indexOf("{");
            int b = content.lastIndexOf("}");
            if (a < 0 || b < a) {
                return null;
            }
            Map<String, Object> map = objectMapper.readValue(content.substring(a, b + 1),
                    new TypeReference<Map<String, Object>>() {});
            Object sc = map.get("source_column");
            if (sc == null) {
                return null;
            }
            String chosen = sc.toString().trim();
            for (TableRelationship r : group) {
                List<String> src = RelationshipMetadata.parseColumns(objectMapper, r.getSourceColumns());
                if (src.size() == 1 && src.get(0).equalsIgnoreCase(chosen)) {
                    return src.get(0);
                }
            }
            return null;
        } catch (Exception e) {
            log.warn("默认join选择 LLM 失败: {}", e.getMessage());
            return null;
        }
    }

    private String extractContent(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode msg = root.path("choices").path(0).path("message").path("content");
            return msg.isTextual() ? msg.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
