package com.ontomind.shacl.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.repository.OntologyRepository;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.shacl.engine.ShaclConstraintExplainer;
import com.ontomind.shacl.engine.ShaclEngine;
import com.ontomind.shacl.model.ShaclConstraintRule;
import com.ontomind.shacl.model.ShaclGraphClass;
import com.ontomind.shacl.model.ShaclShape;
import com.ontomind.shacl.model.ShaclValidationResultDto;
import com.ontomind.shacl.model.ShaclViolation;
import com.ontomind.shacl.model.ShaclViolationDto;
import com.ontomind.shacl.repository.ShaclShapeRepository;
import com.ontomind.shacl.repository.ShaclViolationRepository;
import com.ontomind.shacl.service.ShaclValidationService;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.graph.Graph;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.RiotException;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class ShaclValidationServiceImpl implements ShaclValidationService {

    private final ShaclShapeRepository shapeRepository;
    private final ShaclViolationRepository violationRepository;
    private final ReasoningService reasoningService;
    private final SystemConfigService systemConfigService;
    private final OntologyInstanceRepository instanceRepository;
    private final OntologyRepository ontologyRepository;
    private final InstantiationTaskRepository instantiationTaskRepository;

    /**
     * 实例库在线 SHACL 校验的三元组数上限（系统配置键，运行时可在「系统配置」页调整）。
     * Jena SHACL 校验会把整个数据图物化进堆评估形状，超大实例库（数 GB）会直接 OOM。
     * 超过该阈值直接跳过校验（数据照常可浏览、可 SPARQL 查询），与 Pellet 物化规模守卫同理。
     */
    private static final String KEY_MAX_VALIDATE_TRIPLES = "shacl.instance.max-validate-triples";
    private static final int DEFAULT_MAX_VALIDATE_TRIPLES = 1_000_000;

    /**
     * 注意：本方法（及 validateSchema）刻意不加 {@code @Transactional}。
     * 内部 validateAgainstTdb2 会对共享 TDB2 Dataset 执行 begin(READ)，该调用在有活跃写事务时会阻塞；
     * 若再套一层 Spring 事务，阻塞期间会一直占着 PG 连接，多个请求叠加即可打满连接池
     * （TDB2 单写者 + PG 连接交叉吊死）。去掉后 PG 读写走各自自动事务，不再被 TDB2 锁拖住。
     */
    @Override
    public ShaclValidationResultDto validateInstances(String graphUri, String ontologyId) {
        if (graphUri == null || graphUri.isBlank()) {
            throw new BusinessException(400, "graphUri 不能为空");
        }
        ShaclShape shape = shapeRepository.findByGraphUri(graphUri).orElse(null);
        if (shape == null && ontologyId != null && !ontologyId.isBlank()) {
            // 无 graphUri 专属形状 → 回退到 ontologyId 派生合同（Markdown 提取闭环自动生成）
            List<ShaclShape> derived = shapeRepository.findByOntologyId(ontologyId);
            if (!derived.isEmpty()) {
                shape = derived.get(0);
            }
        }
        if (shape == null || shape.getTtlContent() == null || shape.getTtlContent().isBlank()) {
            // 无形状 → 视为无约束，跳过不阻断，并清除该数据图历史违规，避免残留
            return noShapeResult(null, graphUri);
        }
        Graph shapesGraph = parseShapesSafely(graphUri, shape.getTtlContent());
        if (shapesGraph == null) {
            return invalidShapeResult(null, graphUri);
        }
        Tdb2Outcome outcome = validateAgainstTdb2(resolveTenantId(graphUri, ontologyId), graphUri, shapesGraph);
        if (outcome.skipped()) {
            return buildSkippedResult(outcome.skipReason());
        }
        // B 点违规始终按 graphUri 维度落库（ontologyId 仅用于形状回退定位，不参与违规归属）
        persistViolations(null, graphUri, outcome.entries());
        return buildResult(outcome.entries());
    }

    @Override
    public ShaclValidationResultDto validateTtlString(String graphUri, String ttlContent) {
        ShaclShape shape = shapeRepository.findByGraphUri(graphUri).orElse(null);
        if (shape == null || shape.getTtlContent() == null || shape.getTtlContent().isBlank()) {
            return ShaclValidationResultDto.builder().conforms(true).build();
        }
        int maxChars = systemConfigService.getInt("shacl.instance.b1.max-chars", 5_000_000);
        if (ttlContent == null || ttlContent.length() > maxChars) {
            log.info("B1 预校验跳过：TTL 长度 {} 超过阈值 {}，改走 B2", ttlContent == null ? 0 : ttlContent.length(), maxChars);
            return ShaclValidationResultDto.builder().conforms(true).build();
        }
        Graph shapesGraph = parseShapesSafely(graphUri, shape.getTtlContent());
        if (shapesGraph == null) {
            return ShaclValidationResultDto.builder().conforms(true).shapeInvalid(true).build();
        }
        Model dataModel = ModelFactory.createDefaultModel();
        try {
            RDFParser.create()
                    .source(new ByteArrayInputStream(ttlContent.getBytes(StandardCharsets.UTF_8)))
                    .lang(Lang.TURTLE)
                    .parse(dataModel);
        } catch (RiotException e) {
            throw new BusinessException(400, "数据 TTL 语法非法: " + e.getMessage());
        }
        return buildResult(ShaclEngine.validate(shapesGraph, dataModel.getGraph()));
    }

    @Override
    public ShaclValidationResultDto validateSchema(String ontologyId, String shapesTtl) {
        if (ontologyId == null || ontologyId.isBlank()) {
            throw new BusinessException(400, "ontologyId 不能为空");
        }
        String ttl = resolveShapesTtl(ontologyId, shapesTtl);
        if (ttl == null || ttl.isBlank()) {
            // 未配置形状 → 无约束，跳过，并清除该本体历史违规，避免残留
            return noShapeResult(ontologyId, null);
        }
        Graph shapesGraph = parseShapesSafely(ontologyId, ttl);
        if (shapesGraph == null) {
            // 形状 TTL 非法 → 无法校验，同样跳过，但标记 shapeInvalid 供前端/智能体区分
            return invalidShapeResult(ontologyId, null);
        }
        Tdb2Outcome outcome = validateAgainstTdb2(resolveTenantId(null, ontologyId), ontologyId, shapesGraph);
        if (outcome.skipped()) {
            return buildSkippedResult(outcome.skipReason());
        }
        // 模式级（A 点）违规按 ontologyId 维度落库，graphUri 置空
        persistViolations(ontologyId, null, outcome.entries());
        return buildResult(outcome.entries());
    }

    @Override
    public List<ShaclViolation> listViolations(String graphUri, String ontologyId, String severity) {
        boolean hasGraph = graphUri != null && !graphUri.isBlank();
        boolean hasOnt = ontologyId != null && !ontologyId.isBlank();
        boolean hasSev = severity != null && !severity.isBlank();
        if (hasGraph && hasSev) {
            return violationRepository.findByGraphUriAndSeverity(graphUri, severity);
        }
        if (hasGraph) {
            return violationRepository.findByGraphUri(graphUri);
        }
        if (hasOnt && hasSev) {
            return violationRepository.findByOntologyIdAndSeverity(ontologyId, severity);
        }
        if (hasOnt) {
            return violationRepository.findByOntologyId(ontologyId);
        }
        return violationRepository.findAll();
    }

    @Override
    public List<ShaclConstraintRule> explainConstraints(String shapesTtl) {
        if (shapesTtl == null || shapesTtl.isBlank()) {
            throw new BusinessException(400, "形状 TTL 不能为空");
        }
        try {
            return ShaclConstraintExplainer.explain(shapesTtl);
        } catch (RiotException e) {
            throw new BusinessException(400, "形状 TTL 语法非法: " + e.getMessage());
        }
    }

    @Override
    public List<ShaclGraphClass> explainGraph(String shapesTtl) {
        if (shapesTtl == null || shapesTtl.isBlank()) {
            throw new BusinessException(400, "形状 TTL 不能为空");
        }
        try {
            return ShaclConstraintExplainer.explainGraph(shapesTtl);
        } catch (RiotException e) {
            throw new BusinessException(400, "形状 TTL 语法非法: " + e.getMessage());
        }
    }

    // ============ 内部工具 ============

    /** 从实例图 URI / 本体 ID 解析所属租户（TDB2 每租户独立 Dataset），查不到落 default。 */
    private String resolveTenantId(String graphUri, String ontologyId) {
        if (graphUri != null && graphUri.startsWith("http://ontomind.com/instance/")) {
            // 1) 实例 graphUri → tenantId
            try {
                Optional<OntologyInstance> inst = instanceRepository.findByGraphUri(graphUri);
                if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                    return inst.get().getTenantId();
                }
            } catch (Exception ignored) {}
            // 2) graphUri 与 jenaModelName 同值，按任务反查兜底，覆盖 findByGraphUri 非唯一/异常场景
            try {
                List<InstantiationTask> tasks = instantiationTaskRepository.findByJenaModelName(graphUri);
                for (InstantiationTask t : tasks) {
                    if (t.getTenantId() != null && !t.getTenantId().isBlank()) {
                        return t.getTenantId();
                    }
                }
            } catch (Exception ignored) {}
            return "default";
        }
        String id = (ontologyId != null && !ontologyId.isBlank()) ? ontologyId : graphUri;
        if (id != null && !id.isBlank()) {
            // 3) 实例 UUID → tenantId（传入的 ontologyId 可能实为实例 ID）
            try {
                Optional<OntologyInstance> byId = instanceRepository.findById(id);
                if (byId.isPresent() && byId.get().getTenantId() != null && !byId.get().getTenantId().isBlank()) {
                    return byId.get().getTenantId();
                }
            } catch (Exception ignored) {}
            // 4) 本体 UUID（TBox）→ tenantId
            return ontologyRepository.findById(id)
                    .map(Ontology::getTenantId)
                    .filter(t -> t != null && !t.isBlank())
                    .orElse("default");
        }
        return "default";
    }

    /** 解析用于模式级校验的形状 TTL：入参 shapesTtl 优先，否则回退到该本体已存形状；无则返回 null。 */
    private String resolveShapesTtl(String ontologyId, String shapesTtl) {
        if (shapesTtl != null && !shapesTtl.isBlank()) {
            return shapesTtl;
        }
        List<ShaclShape> shapes = shapeRepository.findByOntologyId(ontologyId);
        if (!shapes.isEmpty()) {
            String ttl = shapes.get(0).getTtlContent();
            if (ttl != null && !ttl.isBlank()) {
                return ttl;
            }
        }
        return null;
    }

    private Graph parseShapesSafely(String scope, String shapesTtl) {
        try {
            return ShaclEngine.parseShapesGraphRejectingSparql(shapesTtl);
        } catch (RiotException | IllegalArgumentException e) {
            log.warn("作用域 {} 的 SHACL 形状非法，跳过校验: {}", scope, e.getMessage());
            return null;
        }
    }

    private Tdb2Outcome validateAgainstTdb2(String tenantId, String graphUri, Graph shapesGraph) {
        Dataset ds = reasoningService.getDataset(tenantId);
        if (ds == null) {
            return Tdb2Outcome.done(List.of());
        }
        ds.begin(ReadWrite.READ);
        try {
            if (!ds.containsNamedModel(graphUri)) {
                // 命名图不存在 → 视为无数据，无违规
                return Tdb2Outcome.done(List.of());
            }
            Model dataModel = ds.getNamedModel(graphUri);
            long maxTriples = systemConfigService.getInt(KEY_MAX_VALIDATE_TRIPLES, DEFAULT_MAX_VALIDATE_TRIPLES);
            long triples = countTriplesBounded(dataModel, maxTriples);
            if (triples > maxTriples) {
                // 实例库过大：在线 SHACL 校验会把整图物化进堆导致 OOM，跳过（数据仍可浏览/SPARQL）
                log.warn("SHACL 校验跳过：图 {} 三元组数超过上限 {}（实际 ≥ {}），避免在线校验 OOM",
                        graphUri, maxTriples, triples);
                return Tdb2Outcome.skip("实例库过大（三元组数超过 " + maxTriples + "），无法在线执行 SHACL 校验");
            }
            return Tdb2Outcome.done(ShaclEngine.validate(shapesGraph, dataModel.getGraph()));
        } finally {
            ds.end();
        }
    }

    /** 有界统计命名图三元组数：超过 cap 立即返回 cap+1，避免对超大实例库全量计数（本身也昂贵）。 */
    private long countTriplesBounded(Model model, long cap) {
        StmtIterator it = model.listStatements();
        try {
            long n = 0;
            while (it.hasNext()) {
                it.next();
                if (++n > cap) {
                    return n;
                }
            }
            return n;
        } finally {
            it.close();
        }
    }

    /** 无形状早退：视为无约束不阻断，并清除该维度历史违规避免残留。 */
    private ShaclValidationResultDto noShapeResult(String ontologyId, String graphUri) {
        clearViolations(ontologyId, graphUri);
        return ShaclValidationResultDto.builder().conforms(true).build();
    }

    /** 形状 TTL 非法早退：无法执行校验，清除历史违规并标记 shapeInvalid 供前端/智能体区分。 */
    private ShaclValidationResultDto invalidShapeResult(String ontologyId, String graphUri) {
        clearViolations(ontologyId, graphUri);
        return ShaclValidationResultDto.builder().conforms(true).shapeInvalid(true).build();
    }

    private void clearViolations(String ontologyId, String graphUri) {
        if (ontologyId != null) {
            violationRepository.deleteByOntologyId(ontologyId);
        } else if (graphUri != null) {
            violationRepository.deleteByGraphUri(graphUri);
        }
    }

    private void persistViolations(String ontologyId, String graphUri, List<ShaclViolationDto> entries) {
        clearViolations(ontologyId, graphUri);
        if (entries.isEmpty()) {
            return;
        }
        List<ShaclViolation> entities = entries.stream().map(e -> ShaclViolation.builder()
                .ontologyId(ontologyId)
                .graphUri(graphUri)
                .focusNode(e.getFocusNode())
                .resultPath(e.getResultPath())
                .message(e.getMessage())
                .severity(e.getSeverity())
                .sourceShape(e.getSourceShape())
                .value(e.getValue())
                .build()).toList();
        violationRepository.saveAll(entities);
    }

    private ShaclValidationResultDto buildResult(List<ShaclViolationDto> entries) {
        int errors = 0;
        int warnings = 0;
        for (ShaclViolationDto e : entries) {
            if ("error".equals(e.getSeverity())) {
                errors++;
            } else if ("warning".equals(e.getSeverity())) {
                warnings++;
            }
        }
        return ShaclValidationResultDto.builder()
                .conforms(errors == 0)
                .shapeConfigured(true)
                .errorCount(errors)
                .warningCount(warnings)
                .entries(entries)
                .build();
    }

    /** 实例库过大跳过时的结果：conforms 置 true（未发现违规，因为根本没跑），skipped 标记让前端明确提示。 */
    private ShaclValidationResultDto buildSkippedResult(String reason) {
        return ShaclValidationResultDto.builder()
                .conforms(true)
                .shapeConfigured(true)
                .skipped(true)
                .skippedReason(reason)
                .build();
    }

    /** TDB2 校验输出：正常违规列表，或「实例库过大跳过」标记。 */
    private record Tdb2Outcome(List<ShaclViolationDto> entries, boolean skipped, String skipReason) {
        static Tdb2Outcome done(List<ShaclViolationDto> entries) {
            return new Tdb2Outcome(entries, false, null);
        }
        static Tdb2Outcome skip(String reason) {
            return new Tdb2Outcome(List.of(), true, reason);
        }
    }
}
