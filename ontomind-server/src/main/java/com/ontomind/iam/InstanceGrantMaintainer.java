package com.ontomind.iam;

import com.ontomind.iam.model.IamPolicy;
import com.ontomind.iam.model.IamRoleAssignment;
import com.ontomind.iam.repository.IamPolicyRepository;
import com.ontomind.iam.repository.IamRoleAssignmentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * IAM 授权 / 数据策略随实例、租户生命周期维护。
 * <p>实例「换图不删图」（{@code clearData} / 覆盖换图 / 修改 graphUri / 一次性迁移）会改变 graphUri；指向旧图的
 * 实例级授权（{@code iam_role_assignment}）与实例级数据策略（{@code iam_policy}）若不随换图重绑，授权会失效、
 * 更严重的是 DENY 策略会静默失配导致本应被拒的数据变成可读。实例/租户删除后须清理指向其 scope 的授权与策略，
 * 避免残留悬空记录。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InstanceGrantMaintainer {

    private final IamRoleAssignmentRepository assignmentRepository;
    private final IamPolicyRepository policyRepository;
    private final GrantCache grantCache;

    /** 换图：把旧 graphUri 的实例级授权/策略重绑到新 graphUri（幂等，无记录时 no-op）。 */
    @Transactional
    public void rebind(String oldGraphUri, String newGraphUri) {
        if (oldGraphUri == null || oldGraphUri.equals(newGraphUri)) {
            return;
        }
        List<IamRoleAssignment> assignments = assignmentRepository.findByScopeTypeAndScopeId(
                IamRoleAssignment.SCOPE_INSTANCE, oldGraphUri);
        for (IamRoleAssignment a : assignments) {
            a.setScopeId(newGraphUri);
            assignmentRepository.save(a);
            invalidate(a);
        }
        if (!assignments.isEmpty()) {
            log.info("[IAM] 实例级授权随换图重绑: {} -> {}，共 {} 条", oldGraphUri, newGraphUri, assignments.size());
        }

        List<IamPolicy> policies = policyRepository.findByScopeTypeAndScopeId(
                IamRoleAssignment.SCOPE_INSTANCE, oldGraphUri);
        for (IamPolicy p : policies) {
            p.setScopeId(newGraphUri);
            policyRepository.save(p);
        }
        if (!policies.isEmpty()) {
            // 策略作用域变化影响所有绑定该策略角色的 deny-list，逐角色失效成本高 → 全清（低频操作）
            grantCache.invalidateAll();
            log.info("[IAM] 实例级策略随换图重绑: {} -> {}，共 {} 条", oldGraphUri, newGraphUri, policies.size());
        }
    }

    /** 删除实例：清理指向该 graphUri 的实例级授权/策略。 */
    @Transactional
    public void remove(String graphUri) {
        removeAssignments(IamRoleAssignment.SCOPE_INSTANCE, graphUri, "graphUri");
        removePolicies(IamRoleAssignment.SCOPE_INSTANCE, graphUri, "graphUri");
    }

    /** 删除租户：清理指向该 tenantId 的租户级授权/策略。 */
    @Transactional
    public void removeTenant(String tenantId) {
        removeAssignments(IamRoleAssignment.SCOPE_TENANT, tenantId, "tenantId");
        removePolicies(IamRoleAssignment.SCOPE_TENANT, tenantId, "tenantId");
    }

    private void removeAssignments(String scopeType, String scopeId, String label) {
        List<IamRoleAssignment> list = assignmentRepository.findByScopeTypeAndScopeId(scopeType, scopeId);
        if (list.isEmpty()) {
            return;
        }
        for (IamRoleAssignment a : list) {
            assignmentRepository.delete(a);
            invalidate(a);
        }
        log.info("[IAM] 清理已删资源的授权: {}={}，共 {} 条", label, scopeId, list.size());
    }

    private void removePolicies(String scopeType, String scopeId, String label) {
        List<IamPolicy> list = policyRepository.findByScopeTypeAndScopeId(scopeType, scopeId);
        if (list.isEmpty()) {
            return;
        }
        policyRepository.deleteAll(list);
        grantCache.invalidateAll();
        log.info("[IAM] 清理已删资源的策略: {}={}，共 {} 条", label, scopeId, list.size());
    }

    /** USER/SERVICE 精准失效；GROUP/ORGANIZATION 影响面广 → 全清（与 IamManagementService 同口径）。 */
    private void invalidate(IamRoleAssignment a) {
        if (IamRoleAssignment.SUBJECT_USER.equals(a.getSubjectType())
                || IamRoleAssignment.SUBJECT_SERVICE.equals(a.getSubjectType())) {
            grantCache.invalidateSubject(a.getSubjectId());
        } else {
            grantCache.invalidateAll();
        }
    }
}
