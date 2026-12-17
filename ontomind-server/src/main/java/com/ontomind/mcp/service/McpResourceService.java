package com.ontomind.mcp.service;

import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.mcp.model.*;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.service.OntologyService;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import org.springframework.beans.factory.ObjectProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.query.*;
import org.apache.jena.rdf.model.Model;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * MCP 资源服务 - 提供本体资源访问
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class McpResourceService {

    private final ReasoningService reasoningService;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final OntologyInstanceRepository instanceRepository;
    private final OntologyService ontologyService;
    private final ObjectProvider<McpRequestContext> requestContextProvider;

    /**
     * 列出所有可用资源（已实例化的本体，与本体知识库列表一一对应）
     */
    public List<McpResource> listResources() {
        List<McpResource> resources = new ArrayList<>();

        // 检查是否有请求级限定（URL 参数 ?ontology_id=xxx）
        McpRequestContext ctx = requestContextProvider.getIfAvailable();
        String scopedOntologyId = ctx != null ? ctx.getScopedOntologyId() : null;

        // 第一遍：从 TDB2 已加载模型中收集，去重
        List<String> allModels = reasoningService.listLoadedModels();
        Map<String, String> dedupMap = new LinkedHashMap<>(); // resolvedOntologyId -> modelId
        for (String m : allModels) {
            if (m.startsWith("urn:ontomind:")) continue;
            if (m.equals("urn:x-arq:DefaultGraph")) continue;
            if (scopedOntologyId != null && !m.equals(scopedOntologyId)) continue;
            if (!hasCompletedInstantiation(m)) continue;

            String resolvedOntologyId = resolveOwningOntologyId(m);
            dedupMap.putIfAbsent(resolvedOntologyId, m);
        }

        // 第二遍：从 tm_ontology 表补全本体知识库中已存在但 TDB2 未加载的条目
        try {
            List<Ontology> allOntologies = ontologyService.findAll();
            for (Ontology ont : allOntologies) {
                String ontId = ont.getId();
                if (scopedOntologyId != null && !ontId.equals(scopedOntologyId)) continue;
                if (!dedupMap.containsKey(ontId)) {
                    if (hasCompletedInstantiation(ontId) || Boolean.TRUE.equals(ont.getInstantiated())) {
                        dedupMap.put(ontId, ontId);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("从 Ontology 表补全列表失败: {}", e.getMessage());
        }

        List<String> ontologyModels = new ArrayList<>(dedupMap.values());

        for (String modelId : ontologyModels) {
            long tripleCount = reasoningService.getTripleCount(resolveTenantId(modelId), modelId);
            String displayName = resolveOntologyName(modelId);
            resources.add(McpResource.builder()
                    .uri("ontology://" + modelId)
                    .name(displayName)
                    .description("本体知识库，包含 " + String.format("%,d", tripleCount) + " 个三元组")
                    .mimeType("application/rdf+xml")
                    .build());
        }

        // 添加 SPARQL 端点资源
        resources.add(McpResource.builder()
                .uri("sparql://endpoint")
                .name("SPARQL 查询端点")
                .description("执行 SPARQL 查询的端点")
                .mimeType("application/sparql-query")
                .build());

        return resources;
    }

    private boolean hasCompletedInstantiation(String modelId) {
        // 1. 按 ontologyId 查找
        List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(modelId);
        if (tasks.stream().anyMatch(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)) {
            return true;
        }

        // 2. 按 jenaModelName 查找（流水线加载的模型）
        List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(modelId);
        if (tasksByJena.stream().anyMatch(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)) {
            return true;
        }

        // 3. 按 OntologyInstance.graphUri 查找 -> 再查关联的 ontologyId
        try {
            Optional<OntologyInstance> instOpt = instanceRepository.findByGraphUri(modelId);
            if (instOpt.isPresent() && instOpt.get().getOntologyId() != null) {
                List<InstantiationTask> tasksByInstOntId =
                        instantiationTaskRepository.findByOntologyId(instOpt.get().getOntologyId());
                return tasksByInstOntId.stream()
                        .anyMatch(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED);
            }
        } catch (Exception ignored) {}

        // 4. 遍历所有 COMPLETED 任务，检查 resultInfo 中是否包含此 modelId
        try {
            List<InstantiationTask> allTasks = instantiationTaskRepository.findAllByOrderByCreatedAtDesc();
            for (InstantiationTask t : allTasks) {
                if (t.getStatus() != InstantiationTask.TaskStatus.COMPLETED) continue;
                if (t.getResultInfo() != null && t.getResultInfo().contains(modelId)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}

        return false;
    }

    private String resolveOntologyName(String modelId) {
        // 0. 优先从 OntologyInstance 表按 graphUri 查找 -> instance name
        try {
            Optional<OntologyInstance> instOpt = instanceRepository.findByGraphUri(modelId);
            if (instOpt.isPresent()) {
                OntologyInstance inst = instOpt.get();
                if (inst.getName() != null && !inst.getName().isBlank()) {
                    return inst.getName();
                }
                if (inst.getOntologyId() != null && !inst.getOntologyId().isBlank()) {
                    try {
                        Ontology ont = ontologyService.findById(inst.getOntologyId());
                        if (ont != null && ont.getName() != null && !ont.getName().isBlank()) {
                            return ont.getName();
                        }
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}

        // 1. 从 Ontology 表按 ID 查找
        try {
            Ontology ont = ontologyService.findById(modelId);
            if (ont != null && ont.getName() != null && !ont.getName().isBlank()) {
                List<OntologyInstance> instances = instanceRepository.findByOntologyId(modelId);
                if (!instances.isEmpty()) {
                    OntologyInstance firstInst = instances.get(0);
                    if (firstInst.getName() != null && !firstInst.getName().isBlank()) {
                        return firstInst.getName();
                    }
                }
                return ont.getName();
            }
        } catch (Exception ignored) {}

        // 2. 从 InstantiationTask 表按 ontologyId 查找
        List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(modelId);
        Optional<InstantiationTask> task = tasks.stream()
                .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .findFirst();
        if (task.isPresent() && task.get().getName() != null && !task.get().getName().isBlank()) {
            return task.get().getName();
        }

        // 3. 从 InstantiationTask 表按 jenaModelName 查找
        List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(modelId);
        Optional<InstantiationTask> taskByJena = tasksByJena.stream()
                .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .findFirst();
        if (taskByJena.isPresent() && taskByJena.get().getName() != null
                && !taskByJena.get().getName().isBlank()) {
            return taskByJena.get().getName();
        }

        return modelId;
    }

    /**
     * 解析租户 ID：优先从 OntologyInstance 表，其次从 Ontology 表，兜底返回 default。
     */
    private String resolveTenantId(String modelId) {
        if (modelId == null || modelId.isBlank()) return "default";
        // instanceId UUID 优先（与 QueryController 一致）：避免 findByGraphUri 因同名实例撞图
        // （非唯一）抛异常静默丢租户。
        try {
            Optional<OntologyInstance> byId = instanceRepository.findById(modelId);
            if (byId.isPresent() && byId.get().getTenantId() != null && !byId.get().getTenantId().isBlank()) {
                return byId.get().getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            Optional<OntologyInstance> inst = instanceRepository.findByGraphUri(modelId);
            if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                return inst.get().getTenantId();
            }
        } catch (Exception ignored) {}
        // graphUri 与 jenaModelName 同值，按任务反查兜底，覆盖 findByGraphUri 非唯一/异常场景。
        try {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByJenaModelName(modelId);
            for (InstantiationTask t : tasks) {
                if (t.getTenantId() != null && !t.getTenantId().isBlank()) {
                    return t.getTenantId();
                }
            }
        } catch (Exception ignored) {}
        try {
            Ontology ont = ontologyService.findById(modelId);
            if (ont != null && ont.getTenantId() != null && !ont.getTenantId().isBlank()) {
                return ont.getTenantId();
            }
        } catch (Exception ignored) {}
        return "default";
    }

    private String resolveOwningOntologyId(String modelId) {
        // 1. 检查是否为 OntologyInstance 的 graphUri
        try {
            Optional<OntologyInstance> instOpt = instanceRepository.findByGraphUri(modelId);
            if (instOpt.isPresent()) {
                OntologyInstance inst = instOpt.get();
                if (inst.getOntologyId() != null && !inst.getOntologyId().isBlank()) {
                    return inst.getOntologyId();
                }
                // ontologyId 为 null 时，通过任务的 resultInfo 反查（搜索 instanceId）
                String instanceId = inst.getId();
                List<InstantiationTask> allTasks = instantiationTaskRepository.findAllByOrderByCreatedAtDesc();
                for (InstantiationTask t2 : allTasks) {
                    if (t2.getStatus() != InstantiationTask.TaskStatus.COMPLETED) continue;
                    if (t2.getResultInfo() != null && t2.getResultInfo().contains(instanceId)
                            && t2.getOntologyId() != null && !t2.getOntologyId().isBlank()) {
                        return t2.getOntologyId();
                    }
                }
            }
        } catch (Exception ignored) {}

        // 2. 检查是否为 jenaModelName -> 找对应的 ontologyId
        List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(modelId);
        Optional<InstantiationTask> t = tasksByJena.stream()
                .filter(t2 -> t2.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .findFirst();
        if (t.isPresent() && t.get().getOntologyId() != null
                && !t.get().getOntologyId().isBlank()) {
            return t.get().getOntologyId();
        }

        // 3. 兼容旧数据
        try {
            List<InstantiationTask> allTasks = instantiationTaskRepository.findAllByOrderByCreatedAtDesc();
            for (InstantiationTask t2 : allTasks) {
                if (t2.getStatus() != InstantiationTask.TaskStatus.COMPLETED) continue;
                if (t2.getResultInfo() != null && t2.getResultInfo().contains(modelId)
                        && t2.getOntologyId() != null && !t2.getOntologyId().isBlank()) {
                    return t2.getOntologyId();
                }
            }
        } catch (Exception ignored) {}

        return modelId;
    }

    /**
     * 读取资源内容
     */
    public McpResourceReadResponse readResource(String uri) {
        log.info("读取资源: {}", uri);

        try {
            if (uri.startsWith("ontology://")) {
                return readOntologyResource(uri.substring("ontology://".length()));
            } else if (uri.equals("sparql://endpoint")) {
                return readSparqlEndpointResource();
            } else {
                return McpResourceReadResponse.builder()
                        .contents(List.of(McpContent.text("未知资源类型: " + uri)))
                        .build();
            }
        } catch (Exception e) {
            log.error("读取资源失败: {}", e.getMessage(), e);
            return McpResourceReadResponse.builder()
                    .contents(List.of(McpContent.text("读取资源失败: " + e.getMessage())))
                    .build();
        }
    }

    /**
     * 读取本体资源（导出为 Turtle 格式）
     */
    private McpResourceReadResponse readOntologyResource(String ontologyId) {
        Model model = reasoningService.getLoadedModel(resolveTenantId(ontologyId), ontologyId);
        if (model == null) {
            return McpResourceReadResponse.builder()
                    .contents(List.of(McpContent.text("本体未加载: " + ontologyId)))
                    .build();
        }

        try {
            // 导出为 Turtle 格式
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            model.write(baos, "TURTLE");
            String turtleContent = baos.toString("UTF-8");

            return McpResourceReadResponse.builder()
                    .contents(List.of(McpContent.text(turtleContent)))
                    .mimeType("text/turtle")
                    .build();
        } catch (Exception e) {
            log.error("导出本体失败", e);
            return McpResourceReadResponse.builder()
                    .contents(List.of(McpContent.text("导出失败: " + e.getMessage())))
                    .build();
        }
    }

    /**
     * 读取 SPARQL 端点资源说明
     */
    private McpResourceReadResponse readSparqlEndpointResource() {
        StringBuilder sb = new StringBuilder();
        sb.append("# SPARQL 查询端点\n\n");
        sb.append("## 使用方法\n\n");
        sb.append("使用 `sparql_query` 工具执行 SPARQL 查询。\n\n");
        sb.append("## 示例查询\n\n");
        sb.append("```sparql\n");
        sb.append("# 查询所有类\n");
        sb.append("PREFIX owl: <http://www.w3.org/2002/07/owl#>\n");
        sb.append("PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n");
        sb.append("SELECT ?class ?label WHERE {\n");
        sb.append("  ?class a owl:Class .\n");
        sb.append("  OPTIONAL { ?class rdfs:label ?label }\n");
        sb.append("}\n");
        sb.append("```\n");

        return McpResourceReadResponse.builder()
                .contents(List.of(McpContent.text(sb.toString())))
                .mimeType("text/markdown")
                .build();
    }
}
