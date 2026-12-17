package com.ontomind.instantiation.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.iam.GrantCache;
import com.ontomind.iam.InstanceGrantMaintainer;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.model.Tenant;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.instantiation.repository.TenantRepository;
import com.ontomind.instantiation.service.InstantiationService;
import com.ontomind.instantiation.service.TenantService;
import com.ontomind.ontology.service.OverviewStatsService;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class TenantServiceImpl implements TenantService {

    private final TenantRepository tenantRepository;
    private final OntologyInstanceRepository instanceRepository;
    private final ReasoningService reasoningService;
    private final InstantiationService instantiationService;
    private final InstanceGrantMaintainer instanceGrantMaintainer;
    private final GrantCache grantCache;
    private final OverviewStatsService overviewStatsService;

    /** 新建租户默认归属组织：与 IAM 默认组织一致，保证组织级授权（admin 的 org-admin 作用域）能覆盖新建租户。 */
    @Value("${iam.default-organization-id:default-org}")
    private String defaultOrganizationId;

    @Override
    @Transactional
    public Tenant createTenant(Tenant tenant) {
        String name = tenant.getName() == null ? null : tenant.getName().trim();
        if (name == null || name.isBlank()) {
            throw new BusinessException("租户名称不能为空");
        }
        if (tenantRepository.existsByName(name)) {
            throw new BusinessException("租户名称已存在: " + name);
        }
        tenant.setName(name);
        // IAM：新建租户未指定组织时归入默认组织，否则组织级授权（org-admin）覆盖不到 → 访问报「无权限」。
        if (tenant.getOrganizationId() == null || tenant.getOrganizationId().isBlank()) {
            tenant.setOrganizationId(defaultOrganizationId);
        }
        Tenant saved = tenantRepository.save(tenant);
        // 新建租户 = 创建一个独立 TDB2 dataset（单写多读，写并发隔离）
        reasoningService.createTenant(saved.getId());
        return saved;
    }

    @Override
    public Tenant getTenant(String id) {
        return tenantRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("租户不存在: " + id));
    }

    @Override
    public List<Tenant> listTenants(boolean withStorage) {
        List<Tenant> tenants = tenantRepository.findAll();
        if (withStorage) {
            // 「占用空间」= 各实例估算之和，系数按「该租户目录实测字节 ÷ 活三元组总数」标定
            // （与实例页口径一致，各实例之和 ≈ 目录实测大小，含 schema/溯源等按比例摊入）；
            // 目录实测原值另存 directorySizeBytes，供租户列表主显示与 df/du 对账。
            for (Tenant tenant : tenants) {
                List<OntologyInstance> instances = instanceRepository.findByTenantId(tenant.getId());
                // 活三元组 + 按租户目录实测字节标定的估算（各实例之和 ≈ 目录实测，不写死系数）
                overviewStatsService.enrichStorageEstimates(instances);
                long sumBytes = 0L;
                for (OntologyInstance instance : instances) {
                    if (instance.getStorageSizeBytes() != null) {
                        sumBytes += instance.getStorageSizeBytes();
                    }
                }
                tenant.setStorageSizeBytes(sumBytes);
                tenant.setInstanceCount((long) instances.size());
                tenant.setDirectorySizeBytes(reasoningService.getTenantStorageSizeBytes(tenant.getId()));
            }
        }
        return tenants;
    }

    @Override
    @Transactional
    public Tenant updateTenant(String id, Tenant updates) {
        Tenant tenant = getTenant(id);
        if (updates.getName() != null && !updates.getName().isBlank()) {
            String name = updates.getName().trim();
            if (!name.equals(tenant.getName()) && tenantRepository.existsByName(name)) {
                throw new BusinessException("租户名称已存在: " + name);
            }
            tenant.setName(name);
        }
        if (updates.getDescription() != null) {
            tenant.setDescription(updates.getDescription());
        }
        if (updates.getOrganizationId() != null && !updates.getOrganizationId().isBlank()) {
            tenant.setOrganizationId(updates.getOrganizationId().trim());
            // IAM：组织归属变更影响资源祖先链（tenant→organization）与可读图解析，
            // 立即失效租户缓存，避免授权变化延迟 60s 才生效导致「改完仍无权限/越权」的困惑。
            grantCache.invalidateTenant(id);
        }
        return tenantRepository.save(tenant);
    }

    // 刻意不加 @Transactional：内部 dropTenant 经 TDB2 单写者队列拿写锁，
    // 若套 Spring 事务会在等待写锁期间一直占着 PG 连接，多请求叠加即可打满连接池。
    @Override
    public void deleteTenant(String id) {
        if (!tenantRepository.existsById(id)) {
            throw new NotFoundException("租户不存在: " + id);
        }
        if ("default".equals(id)) {
            throw new BusinessException("系统默认租户（default）不可删除");
        }
        List<OntologyInstance> instances = instanceRepository.findByTenantId(id);
        // 先回滚该租户下各实例关联的流水线任务，再级联删除实例 DB 记录，避免残留 loaded 孤儿任务
        for (OntologyInstance instance : instances) {
            instantiationService.rollbackTasksForGraphUri(instance.getGraphUri());
            // 从未加载过（jena_model_name 为空）但 result_info.instanceId 已绑定的任务，
            // 只按 graph_uri 回滚会漏掉，租户删除后留下悬空绑定。
            instantiationService.rollbackTasksForInstanceId(instance.getId());
        }
        instanceRepository.deleteAll(instances);
        tenantRepository.deleteById(id);
        // IAM：清理指向该租户及其实例的授权（租户级 + 实例级），避免残留悬空授权
        for (OntologyInstance instance : instances) {
            instanceGrantMaintainer.remove(instance.getGraphUri());
        }
        instanceGrantMaintainer.removeTenant(id);
        // 同步删除该租户的独立 TDB2 dataset：dropTenant 关闭 Dataset 并递归删除
        // storage/tdb2/{tenantId}/ 目录，租户下所有命名图一并带走，无需再逐图分批删除（原逐图删除大图极慢）。
        reasoningService.dropTenant(id);
        // 清理该租户各实例残留的推理物化缓存标记（纯内存操作，秒级）
        for (OntologyInstance instance : instances) {
            reasoningService.clearPelletCache(instance.getTenantId(), instance.getGraphUri());
        }
    }
}
