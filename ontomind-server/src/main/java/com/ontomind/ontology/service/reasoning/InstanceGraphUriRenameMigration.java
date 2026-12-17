package com.ontomind.ontology.service.reasoning;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.decision.model.Decision;
import com.ontomind.decision.repository.DecisionRepository;
import com.ontomind.iam.InstanceGrantMaintainer;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.model.Tenant;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.instantiation.repository.TenantRepository;
import com.ontomind.shacl.model.ShaclShape;
import com.ontomind.shacl.model.ShaclViolation;
import com.ontomind.shacl.repository.ShaclShapeRepository;
import com.ontomind.shacl.repository.ShaclViolationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

/**
 * 实例 graph_uri 一次性迁移：把旧格式 {@code http://ontomind.com/instance/{租户UUID}/{实例名}}
 * 改为新格式 {@code http://ontomind.com/instance/{租户名}/{实例名}}。
 * <p>幂等（marker 文件防重跑），只处理命中 UUID 租户段的实例。除 TDB2 命名图（实例 ABox 图 +
 * {@code :prov:rule:}/{@code :prov:decision:} 溯源图）前缀搬迁外，还同步以下 DB 列：</p>
 * <ul>
 *   <li>{@code tm_ontology_instance.graph_uri}</li>
 *   <li>{@code tm_instantiation_task.jena_model_name}</li>
 *   <li>{@code tm_decision.instance_graph_uri} / {@code tm_decision.decision_graph_uri}</li>
 *   <li>{@code tm_shacl_shape.graph_uri} / {@code tm_shacl_violation.graph_uri}</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InstanceGraphUriRenameMigration implements CommandLineRunner {

    /** 迁移完成标记文件名（位于 tdb2 根目录） */
    private static final String MARKER = ".instance-graphuri-rename-done";

    /** 旧格式：租户段为 UUID 的命名图 URI */
    private static final Pattern UUID_SEGMENT = Pattern.compile(
            "^http://ontomind\\.com/instance/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/.+$");

    private static final String URI_PREFIX = "http://ontomind.com/instance/";

    private final OntologyInstanceRepository instanceRepository;
    private final TenantRepository tenantRepository;
    private final InstantiationTaskRepository taskRepository;
    private final DecisionRepository decisionRepository;
    private final ShaclShapeRepository shapeRepository;
    private final ShaclViolationRepository violationRepository;
    private final ReasoningService reasoningService;
    private final ObjectMapper objectMapper;
    private final InstanceGrantMaintainer instanceGrantMaintainer;

    @Value("${jena.tdb2.storage-path:./storage/tdb2}")
    private String storagePath;

    @Override
    public void run(String... args) {
        try {
            migrateIfNeeded();
        } catch (Exception e) {
            // 迁移失败不阻断启动：本体实例库/推理能力照常可用，下次启动重试（幂等）
            log.error("[实例图URI迁移] 迁移失败，将在下次启动重试: {}", e.getMessage(), e);
        }
    }

    private void migrateIfNeeded() {
        Path marker = Paths.get(storagePath).resolve(MARKER);
        if (Files.exists(marker)) {
            return;
        }
        List<OntologyInstance> targets = instanceRepository.findAll().stream()
                .filter(i -> i.getGraphUri() != null && UUID_SEGMENT.matcher(i.getGraphUri()).matches())
                .collect(Collectors.toList());
        if (targets.isEmpty()) {
            writeMarker(marker, "nothing-to-do");
            return;
        }

        int renamed = 0;
        long triples = 0;
        // 预载租户名到 map，避免逐个 findById 的 N+1（一次性迁移也可能命中上百实例）；
        // 空名/未命中时沿用原逻辑回退 tenantId。
        java.util.Map<String, String> tenantNames = new java.util.HashMap<>();
        for (Tenant t : tenantRepository.findAll()) {
            if (t.getName() != null && !t.getName().isBlank()) {
                tenantNames.put(t.getId(), t.getName());
            }
        }
        for (OntologyInstance inst : targets) {
            String oldUri = inst.getGraphUri();
            String tenantName = tenantNames.getOrDefault(inst.getTenantId(), inst.getTenantId());
            String newUri = URI_PREFIX + slugify(tenantName) + "/" + slugify(inst.getName());
            if (oldUri.equals(newUri)) {
                continue; // 已符合新格式（防御）
            }
            log.info("[实例图URI迁移] {}: {} → {}", inst.getName(), oldUri, newUri);
            // 1) 先迁 TDB2 命名图（无 PG 连接占用），再写 DB 记录
            long n = reasoningService.renameGraphByUri(inst.getTenantId(), oldUri, newUri);
            triples += n;

            // 2) 实例本体记录 + 历史任务（加载时把命名图名写进 jena_model_name）
            inst.setGraphUri(newUri);
            instanceRepository.save(inst);
            // 实例级授权（scope=INSTANCE, scopeId=graphUri）随换图重绑，避免指向旧图的授权失效
            instanceGrantMaintainer.rebind(oldUri, newUri);
            for (InstantiationTask task : taskRepository.findByJenaModelName(oldUri)) {
                task.setJenaModelName(newUri);
                rewriteResultInfoGraphUri(task, oldUri, newUri);
                taskRepository.save(task);
            }

            // 3) 决策审计：instance_graph_uri 直改，decision_graph_uri 按前缀重绑
            for (Decision d : decisionRepository.findByInstanceId(inst.getId())) {
                d.setInstanceGraphUri(rebind(d.getInstanceGraphUri(), oldUri, newUri));
                d.setDecisionGraphUri(rebind(d.getDecisionGraphUri(), oldUri, newUri));
                decisionRepository.save(d);
            }

            // 4) SHACL：实例级形状（B 点按 graph_uri 维度）与违规记录
            shapeRepository.findByGraphUri(oldUri).ifPresent(shape -> {
                shape.setGraphUri(newUri);
                shapeRepository.save(shape);
            });
            for (ShaclViolation v : violationRepository.findByGraphUri(oldUri)) {
                v.setGraphUri(newUri);
                violationRepository.save(v);
            }

            reasoningService.clearPelletCache(inst.getTenantId(), oldUri);
            renamed++;
        }

        writeMarker(marker, "renamed=" + renamed + ", triples=" + triples);
        log.info("[实例图URI迁移] 完成: 实例={}, 三元组={}", renamed, triples);
    }

    /**
     * result_info JSON 里也持久化了加载时的 graphUri（InstantiationServiceImpl Step5 落库），
     * 同步改写，避免迁移后 result_info 残留旧 UUID 图名、与 jena_model_name 不一致。
     */
    private void rewriteResultInfoGraphUri(InstantiationTask task, String oldUri, String newUri) {
        try {
            if (task.getResultInfo() == null || task.getResultInfo().isBlank()) {
                return;
            }
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> ri = objectMapper.readValue(task.getResultInfo(), java.util.Map.class);
            Object g = ri.get("graphUri");
            if (g != null && oldUri.equals(String.valueOf(g))) {
                ri.put("graphUri", newUri);
                task.setResultInfo(objectMapper.writeValueAsString(ri));
            }
        } catch (Exception e) {
            log.warn("[实例图URI迁移] 改写任务 {} 的 result_info.graphUri 失败（不影响图名迁移）: {}",
                    task.getId(), e.getMessage());
        }
    }

    private void writeMarker(Path marker, String detail) {
        try {
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, detail + " @"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        } catch (Exception e) {
            log.warn("[实例图URI迁移] 写标记文件失败: {}", e.getMessage());
        }
    }

    /** 与前端 autoGenerateGraphUri 同一套 slug 规则：去空白 + 仅保留字母/数字/中文/横线/下划线。 */
    private static String slugify(String s) {
        if (s == null) return "";
        return s.trim()
                .replaceAll("\\s+", "-")
                .replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fa5\\-_]", "");
    }

    /** 把指向旧实例 URI 的图名/前缀重绑到新 URI；非该前缀的值原样返回。 */
    private static String rebind(String value, String oldUri, String newUri) {
        if (value == null) return null;
        if (value.equals(oldUri)) return newUri;
        if (value.startsWith(oldUri + ":")) return newUri + value.substring(oldUri.length());
        return value;
    }
}
