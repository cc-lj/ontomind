package com.ontomind.instantiation.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.iam.InstanceGrantMaintainer;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.instantiation.service.InstantiationService;
import com.ontomind.instantiation.util.GraphUriUtil;
import com.ontomind.instantiation.service.OntologyInstanceService;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.repository.OntologyRepository;
import com.ontomind.ontology.service.OverviewStatsService;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.shacl.repository.ShaclShapeRepository;
import com.ontomind.shacl.repository.ShaclViolationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class OntologyInstanceServiceImpl implements OntologyInstanceService {

    private static final String DEFAULT_TENANT_ID = "default";
    private static final String DEFAULT_INSTANCE_NAME = "默认实例";
    private static final String DEFAULT_GRAPH_URI = "http://ontomind.com/instance/default";

    private final OntologyInstanceRepository instanceRepository;
    private final ReasoningService reasoningService;
    private final InstantiationService instantiationService;
    private final OntologyRepository ontologyRepository;
    private final ShaclShapeRepository shaclShapeRepository;
    private final ShaclViolationRepository shaclViolationRepository;
    private final InstanceGrantMaintainer instanceGrantMaintainer;
    private final OverviewStatsService overviewStatsService;

    @Override
    @Transactional
    public OntologyInstance create(OntologyInstance instance) {
        String name = instance.getName() == null ? null : instance.getName().trim();
        if (name == null || name.isBlank()) {
            throw new BusinessException("本体实例名称不能为空");
        }
        if (instance.getTenantId() == null || instance.getTenantId().isBlank()) {
            throw new BusinessException("租户不能为空");
        }
        if (instance.getGraphUri() == null || instance.getGraphUri().isBlank()) {
            throw new BusinessException("命名图URI不能为空");
        }
        if (instanceRepository.existsByGraphUri(instance.getGraphUri())
                || reasoningService.isGraphDeletionPending(instance.getGraphUri())) {
            throw new BusinessException("命名图URI已被其他实例占用或正在后台清理中: " + instance.getGraphUri());
        }
        if (instanceRepository.existsByTenantIdAndName(instance.getTenantId(), name)) {
            throw new BusinessException("该租户下已存在同名本体实例: " + name);
        }
        validateDefaultInstancePlacement(instance.getTenantId(), name, instance.getGraphUri());
        instance.setName(name);
        OntologyInstance saved = instanceRepository.save(instance);
        enrichOntologyNames(List.of(saved));
        return saved;
    }

    @Override
    public OntologyInstance get(String id) {
        OntologyInstance instance = instanceRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("本体实例不存在: " + id));
        enrichOntologyNames(List.of(instance));
        return instance;
    }

    @Override
    public List<OntologyInstance> listByTenant(String tenantId, boolean withStorage) {
        List<OntologyInstance> instances = instanceRepository.findByTenantIdOrderByCreatedAtDesc(tenantId);
        enrichOntologyNames(instances);
        if (withStorage) {
            enrichStorageStats(instances);
        }
        return instances;
    }

    @Override
    public List<OntologyInstance> listAll(boolean withStorage) {
        List<OntologyInstance> instances = instanceRepository.findAll();
        enrichOntologyNames(instances);
        if (withStorage) {
            enrichStorageStats(instances);
        }
        return instances;
    }

    @Override
    @Transactional
    public OntologyInstance update(String id, OntologyInstance updates) {
        OntologyInstance inst = get(id);
        if (updates.getName() != null && !updates.getName().isBlank()) {
            String name = updates.getName().trim();
            if (!name.equals(inst.getName())
                    && instanceRepository.existsByTenantIdAndName(inst.getTenantId(), name)) {
                throw new BusinessException("该租户下已存在同名本体实例: " + name);
            }
            inst.setName(name);
        }
        if (updates.getGraphUri() != null && !updates.getGraphUri().isBlank()) {
            String newGraphUri = updates.getGraphUri();
            Optional<OntologyInstance> existing = instanceRepository.findByGraphUri(newGraphUri);
            if ((existing.isPresent() && !existing.get().getId().equals(id))
                    || reasoningService.isGraphDeletionPending(newGraphUri)) {
                throw new BusinessException("命名图URI已被其他实例占用或正在后台清理中: " + newGraphUri);
            }
            String oldGraphUri = inst.getGraphUri();
            inst.setGraphUri(newGraphUri);
            // 实例级授权（scope=INSTANCE, scopeId=graphUri）随换图重绑，避免指向旧图的授权失效
            instanceGrantMaintainer.rebind(oldGraphUri, newGraphUri);
        }
        if (updates.getDescription() != null) {
            inst.setDescription(updates.getDescription());
        }
        if (updates.getOntologyId() != null) {
            inst.setOntologyId(updates.getOntologyId());
        }
        validateDefaultInstancePlacement(inst.getTenantId(), inst.getName(), inst.getGraphUri());
        OntologyInstance saved = instanceRepository.save(inst);
        enrichOntologyNames(List.of(saved));
        return saved;
    }

    // 刻意不加 @Transactional：内部经 TDB2 单写者队列拿写锁，若套 Spring 事务会在等待写锁期间
    // 一直占着 PG 连接，多请求叠加即可打满连接池。
    @Override
    public void delete(String id) {
        OntologyInstance instance = instanceRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("本体实例不存在: " + id));
        if ("default".equals(id)) {
            throw new BusinessException("系统默认实例（default）不可删除");
        }
        String tenantId = instance.getTenantId();
        String graphUri = instance.getGraphUri();
        // 先回滚关联的流水线任务（置 ROLLED_BACK + 清 instanceId/jenaModelName），
        // 否则实例删除后任务仍为 loaded，聊天/数据浏览下拉会残留「未命名实例」孤儿项。
        instantiationService.rollbackTasksForGraphUri(graphUri);
        // 只按 jena_model_name 回滚会漏掉「从未执行加载、result_info.instanceId 已绑定」的草稿任务，
        // 它们会带着悬空 instanceId 继续执行（回退到兜底 base 图 / 跨租户装载）。按实例 id 再兜一轮。
        instantiationService.rollbackTasksForInstanceId(id);
        // 「换图不删图」：先删实例元数据行（瞬时，读者立即看不到该实例），旧命名图成孤儿后
        // 交给后台异步删除，不再在请求线程逐条分批同步删旧图（大图数千万条会挂十几分钟）。
        instanceRepository.deleteById(id);
        // 清理指向该 graphUri 的实例级授权（scope=INSTANCE），避免残留悬空授权
        instanceGrantMaintainer.remove(graphUri);
        reasoningService.clearPelletCache(tenantId, graphUri);
        // 实例已删，SHACL 实例级形状/违规记录随之成为孤儿，一并清除，避免残留旧图的验证合同与违规。
        shaclShapeRepository.findByGraphUri(graphUri).ifPresent(shaclShapeRepository::delete);
        shaclViolationRepository.deleteByGraphUri(graphUri);
        // 后台删除主图 + 规则/Pellet 溯源图（决策审计图保留），否则残留溯源图会让规则浏览的命中计数不死。
        // 旧图已孤儿，删除失败重试耗尽留给 compact 回收，不影响实例已删的事实。
        // 删图前先打断在途推理：否则后台删图霸占单写线程，在途推理攥着推理锁卡死 → 后续推理永久超时。
        reasoningService.cancelInFlightReasoning(graphUri);
        reasoningService.deleteAllGraphsByUriPrefixAsync(tenantId, graphUri);
        log.info("本体实例 {} 已删除，旧命名图 {} 交由后台异步清理", id, graphUri);
    }

    // 刻意不加 @Transactional：同上，避免 TDB2 写锁等待吊住 PG 连接。
    @Override
    public void clearData(String id) {
        OntologyInstance instance = instanceRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("本体实例不存在: " + id));
        String tenantId = instance.getTenantId();
        String oldGraphUri = instance.getGraphUri();
        // 「换图不删图」快速清空：把实例 graph_uri 指针原子切到一个全新的空命名图（瞬时），
        // 读者立即看到空数据；旧图成孤儿后交给后台异步删除，不再在请求线程逐条分批同步删旧图。
        // 只清 ABox 实例数据（主图 + 规则/Pellet 溯源图），不触碰本体模型定义（类/对象属性/规则等 TBox），
        // 决策审计图 {graphUri}:prov:decision:* 保留；否则规则浏览里「实例化命中」仍读到旧推断三元组。
        // 先剥掉历史版本后缀，只保留一层新指纹，避免反复清空把 graph_uri 叠到超出列宽
        String newGraphUri = GraphUriUtil.nextVersionedUri(oldGraphUri, System.currentTimeMillis());
        instance.setGraphUri(newGraphUri);
        instanceRepository.save(instance);
        // 实例级授权（scope=INSTANCE, scopeId=graphUri）随换图重绑，避免指向旧图的授权失效
        instanceGrantMaintainer.rebind(oldGraphUri, newGraphUri);
        reasoningService.clearPelletCache(tenantId, oldGraphUri);
        // SHACL 实例级形状是随实例的验证合同，随换图重绑到新命名图（保留用户定制的形状，供下次加载复用）；
        // 违规记录是旧数据的校验结果，旧数据已清空，直接删除。
        shaclShapeRepository.findByGraphUri(oldGraphUri).ifPresent(shape -> {
            shape.setGraphUri(newGraphUri);
            shaclShapeRepository.save(shape);
        });
        shaclViolationRepository.deleteByGraphUri(oldGraphUri);
        // 关联任务的 jenaModelName 重绑到新命名图并重置概览统计为 0：任务保持 COMPLETED、与新（空）命名图
        // 同身份，否则旧图后台删除后任务沦为指向已删命名图的孤儿，「知识库管理-概览」读不到归零统计。
        instantiationService.rebindTasksToGraphUriAndResetStats(oldGraphUri, newGraphUri);
        // 后台删除旧主图 + 规则/Pellet 溯源图；删图前先打断在途推理，避免被后台删图霸占单写线程卡死
        reasoningService.cancelInFlightReasoning(oldGraphUri);
        reasoningService.deleteAllGraphsByUriPrefixAsync(tenantId, oldGraphUri);

        log.info("已清空本体实例 {} 的数据（换图不删图: {} -> {}，旧图后台异步清理）", id, oldGraphUri, newGraphUri);
    }

    @Override
    public String getGraphUri(String instanceId) {
        return instanceRepository.findById(instanceId)
                .map(OntologyInstance::getGraphUri)
                .orElse("http://ontomind.com/instance/" + instanceId);
    }

    /**
     * 「默认实例」只允许存在于 default 租户下，防止被建到业务租户造成跨租户污染。
     * 判据：实例名为「默认实例」或命名图 URI 为系统默认 URI（{@code http://ontomind.com/instance/default}）。
     */
    private void validateDefaultInstancePlacement(String tenantId, String name, String graphUri) {
        if (tenantId == null || DEFAULT_TENANT_ID.equals(tenantId)) {
            return;
        }
        if (DEFAULT_INSTANCE_NAME.equals(name)) {
            throw new BusinessException("「默认实例」只能创建在 default 租户下");
        }
        if (DEFAULT_GRAPH_URI.equals(graphUri)) {
            throw new BusinessException("默认实例的命名图URI仅限 default 租户使用");
        }
    }

    /**
     * 反查关联本体名称并填充到 {@link OntologyInstance#getOntologyName()} / {@code ontologyVersionName}，
     * 供前端「关联本体」列直接展示本体名称，避免退化为展示 ontologyId（UUID）。
     */
    private void enrichOntologyNames(List<OntologyInstance> instances) {
        if (instances == null || instances.isEmpty()) {
            return;
        }
        Set<String> ontologyIds = instances.stream()
                .map(OntologyInstance::getOntologyId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toSet());
        if (ontologyIds.isEmpty()) {
            return;
        }
        Map<String, Ontology> ontologyMap = ontologyRepository.findAllById(ontologyIds).stream()
                .collect(Collectors.toMap(Ontology::getId, o -> o, (a, b) -> a));
        for (OntologyInstance instance : instances) {
            if (instance.getOntologyId() == null) {
                continue;
            }
            Ontology ontology = ontologyMap.get(instance.getOntologyId());
            if (ontology != null) {
                instance.setOntologyName(ontology.getName());
                instance.setOntologyVersionName(ontology.getVersionName());
            }
        }
    }

    /**
     * 填充实例的「占用空间」：优先读 COMPLETED 任务持久化的三元组总数（result_info，DB 读、不扫 TDB2），
     * 无缓存任务时才在线实时计数兜底；再按统一系数（{@link OverviewStatsService#estimateStorageBytes}）估算磁盘字节。
     * 两路都拿不到（大图在线计数超时等）置 null（前端展示为「-」），不阻断列表加载。
     */
    private void enrichStorageStats(List<OntologyInstance> instances) {
        if (instances == null || instances.isEmpty()) {
            return;
        }
        // 活三元组 + 按租户目录实测字节标定的磁盘估算（不写死系数）
        overviewStatsService.enrichStorageEstimates(instances);
    }
}
