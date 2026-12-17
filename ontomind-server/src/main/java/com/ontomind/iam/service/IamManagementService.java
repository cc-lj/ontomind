package com.ontomind.iam.service;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.iam.CurrentSubject;
import com.ontomind.iam.GrantCache;
import com.ontomind.iam.model.IamAudit;
import com.ontomind.iam.model.IamGroup;
import com.ontomind.iam.model.IamGroupMember;
import com.ontomind.iam.model.IamGroupMemberId;
import com.ontomind.iam.model.IamIdentity;
import com.ontomind.iam.model.IamOrganization;
import com.ontomind.iam.model.IamPolicy;
import com.ontomind.iam.model.IamRole;
import com.ontomind.iam.model.IamRoleAssignment;
import com.ontomind.iam.model.IamRolePolicy;
import com.ontomind.iam.repository.IamAuditRepository;
import com.ontomind.iam.repository.IamGroupMemberRepository;
import com.ontomind.iam.repository.IamGroupRepository;
import com.ontomind.iam.repository.IamIdentityRepository;
import com.ontomind.iam.repository.IamOrganizationRepository;
import com.ontomind.iam.repository.IamPolicyRepository;
import com.ontomind.iam.repository.IamRoleAssignmentRepository;
import com.ontomind.iam.repository.IamRolePolicyRepository;
import com.ontomind.iam.repository.IamRoleRepository;
import com.ontomind.instantiation.model.Tenant;
import com.ontomind.instantiation.repository.TenantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * IAM 管理：组织/组/角色/授权/策略 CRUD，变更写审计。
 */
@Service
@RequiredArgsConstructor
public class IamManagementService {

    private final IamOrganizationRepository organizationRepository;
    private final IamIdentityRepository identityRepository;
    private final IamGroupRepository groupRepository;
    private final IamGroupMemberRepository groupMemberRepository;
    private final IamRoleRepository roleRepository;
    private final IamRoleAssignmentRepository assignmentRepository;
    private final IamPolicyRepository policyRepository;
    private final IamRolePolicyRepository rolePolicyRepository;
    private final IamAuditRepository auditRepository;
    private final GrantCache grantCache;
    private final CurrentSubject currentSubject;
    private final TenantRepository tenantRepository;

    // ===== 组织 =====

    @Transactional
    public IamOrganization createOrganization(IamOrganization org) {
        if (org.getName() == null || org.getName().isBlank()) {
            throw new BusinessException("组织名称不能为空");
        }
        if (org.getId() == null || org.getId().isBlank()) {
            org.setId(UUID.randomUUID().toString());
        }
        return organizationRepository.save(org);
    }

    @Transactional
    public IamOrganization updateOrganization(String id, IamOrganization updates) {
        IamOrganization org = organizationRepository.findById(id)
                .orElseThrow(() -> new BusinessException("组织不存在"));
        if (updates.getName() != null && !updates.getName().isBlank()) {
            String name = updates.getName().trim();
            if (!name.equals(org.getName()) && organizationRepository.existsByName(name)) {
                throw new BusinessException("组织名称已存在: " + name);
            }
            org.setName(name);
        }
        if (updates.getDescription() != null) {
            org.setDescription(updates.getDescription());
        }
        IamOrganization saved = organizationRepository.save(org);
        audit(null, "ORG_UPDATE", "organization:" + id);
        return saved;
    }

    /** 关联组到组织：把选中的组重挂到该组织下（多选，全量替换这些组的归属）。 */
    @Transactional
    public void setOrganizationGroups(String orgId, List<String> groupIds) {
        organizationRepository.findById(orgId)
                .orElseThrow(() -> new BusinessException("组织不存在"));
        Set<String> selected = new HashSet<>(groupIds);
        // 该组织下已有的组，未勾选的解绑回默认组织（全量替换语义）
        for (IamGroup g : groupRepository.findByOrganizationId(orgId)) {
            if (!selected.contains(g.getId())) {
                g.setOrganizationId("default-org");
                groupRepository.save(g);
                rebindGroupRoleScope(g.getId(), "default-org");
            }
        }
        // 勾选的组挂到该组织
        for (String groupId : groupIds) {
            groupRepository.findById(groupId).ifPresent(g -> {
                g.setOrganizationId(orgId);
                groupRepository.save(g);
                rebindGroupRoleScope(groupId, orgId);
            });
        }
        grantCache.invalidateAll();
        audit(null, "ORG_GROUPS", "organization:" + orgId + " -> groups:" + groupIds);
    }

    /** 组移动组织后，同步该组作为主体的「组织作用域」角色授权的 scope_id，避免作用域漂移。 */
    private void rebindGroupRoleScope(String groupId, String newOrgId) {
        for (IamRoleAssignment a : assignmentRepository.findBySubjectTypeAndSubjectId(
                IamRoleAssignment.SUBJECT_GROUP, groupId)) {
            if (IamRoleAssignment.SCOPE_ORGANIZATION.equals(a.getScopeType())) {
                a.setScopeId(newOrgId);
                assignmentRepository.save(a);
            }
        }
    }

    public List<IamOrganization> listOrganizations() {
        List<IamOrganization> orgs = organizationRepository.findAll();
        // 批量填充每个组织关联的组名（避免逐组织 N+1）
        Map<String, List<String>> groupsByOrg = new HashMap<>();
        for (IamGroup g : groupRepository.findAll()) {
            groupsByOrg.computeIfAbsent(g.getOrganizationId(), k -> new ArrayList<>()).add(g.getName());
        }
        for (IamOrganization o : orgs) {
            o.setGroupNames(groupsByOrg.getOrDefault(o.getId(), List.of()));
        }
        return orgs;
    }

    @Transactional
    public void deleteOrganization(String id) {
        // 组织下仍有租户时禁止删除：先迁移/删除这些租户，否则租户 organization_id 悬空 → 整租户失去授权
        List<Tenant> tenants = tenantRepository.findByOrganizationId(id);
        if (!tenants.isEmpty()) {
            throw new BusinessException("该组织下仍有 " + tenants.size() + " 个租户，请先迁移或删除这些租户再删除组织");
        }

        // 组织下的组解绑回默认组织（组是独立资源，不随组织级联删除，与「组被组织关联不可删」策略对齐）
        for (IamGroup g : groupRepository.findByOrganizationId(id)) {
            g.setOrganizationId("default-org");
            groupRepository.save(g);
            rebindGroupRoleScope(g.getId(), "default-org");
        }

        // 1) 授权：组织作主体 / 组织作作用域（组作主体的授权保留，组已解绑未删除）
        List<IamRoleAssignment> assignments = new ArrayList<>();
        assignments.addAll(assignmentRepository.findBySubjectTypeAndSubjectId(IamRoleAssignment.SUBJECT_ORGANIZATION, id));
        assignments.addAll(assignmentRepository.findByScopeTypeAndScopeId(IamRoleAssignment.SCOPE_ORGANIZATION, id));
        assignmentRepository.deleteAll(assignments);

        // 2) 策略：组织作用域 + 其角色绑定一并清理
        List<IamPolicy> policies = policyRepository.findByScopeTypeAndScopeId(IamRoleAssignment.SCOPE_ORGANIZATION, id);
        if (!policies.isEmpty()) {
            rolePolicyRepository.deleteByPolicyIdIn(policies.stream().map(IamPolicy::getId).toList());
            policyRepository.deleteAll(policies);
        }

        // 3) 组织本身
        organizationRepository.deleteById(id);

        // 组织作主体的授权删除影响面广 → 全清缓存
        grantCache.invalidateAll();
        audit(null, "ORG_DELETE", "organization:" + id);
    }

    // ===== 组 =====

    @Transactional
    public IamGroup createGroup(IamGroup group) {
        if (group.getName() == null || group.getName().isBlank()) {
            throw new BusinessException("组名称不能为空");
        }
        // 组不再向上关联组织：未指定时默认归入默认组织，组织侧经「关联组」向下把组挂到具体组织
        if (group.getOrganizationId() == null || group.getOrganizationId().isBlank()) {
            group.setOrganizationId("default-org");
        }
        String name = group.getName().trim();
        String orgId = group.getOrganizationId();
        if (groupRepository.findByOrganizationIdAndName(orgId, name).isPresent()) {
            throw new BusinessException("该组织下已存在同名组：" + name);
        }
        group.setName(name);
        if (group.getId() == null || group.getId().isBlank()) {
            group.setId(UUID.randomUUID().toString());
        }
        return groupRepository.save(group);
    }

    /** 编辑组：只改名称/描述；组织归属走组织侧「关联组」，角色配置走 setGroupRoles。 */
    @Transactional
    public IamGroup updateGroup(String groupId, IamGroup updates) {
        IamGroup group = groupRepository.findById(groupId)
                .orElseThrow(() -> new BusinessException("组不存在"));
        if (updates.getName() != null && !updates.getName().isBlank()) {
            String name = updates.getName().trim();
            groupRepository.findByOrganizationIdAndName(group.getOrganizationId(), name)
                    .filter(g -> !g.getId().equals(groupId))
                    .ifPresent(g -> {
                        throw new BusinessException("该组织下已存在同名组：" + name);
                    });
            group.setName(name);
        }
        if (updates.getDescription() != null) {
            group.setDescription(updates.getDescription());
        }
        IamGroup saved = groupRepository.save(group);
        grantCache.invalidateAll();
        audit(null, "GROUP_UPDATE", "group:" + groupId);
        return saved;
    }

    public List<IamGroup> listGroupsByOrganization(String organizationId) {
        return groupRepository.findByOrganizationId(organizationId);
    }

    public List<IamGroup> listAllGroups() {
        List<IamGroup> groups = groupRepository.findAll();
        // 批量填充每个组已配置的角色名（避免逐组 N+1）
        Map<String, List<String>> rolesByGroup = new HashMap<>();
        for (IamRoleAssignment a : assignmentRepository.findBySubjectType(IamRoleAssignment.SUBJECT_GROUP)) {
            rolesByGroup.computeIfAbsent(a.getSubjectId(), k -> new ArrayList<>()).add(a.getRoleId());
        }
        Set<String> allRoleIds = rolesByGroup.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        Map<String, String> roleNameMap = new HashMap<>();
        for (IamRole r : roleRepository.findAllById(allRoleIds)) {
            roleNameMap.put(r.getId(), r.getName());
        }
        for (IamGroup g : groups) {
            List<String> names = rolesByGroup.getOrDefault(g.getId(), List.of()).stream()
                    .map(id -> roleNameMap.getOrDefault(id, id)).toList();
            g.setRoleNames(names);
        }
        return groups;
    }

    public List<IamIdentity> listIdentities() {
        return identityRepository.findAll();
    }

    @Transactional
    public void addGroupMember(String groupId, String userId) {
        groupMemberRepository.save(new IamGroupMember(groupId, userId));
        grantCache.invalidateSubject(userId);
    }

    @Transactional
    public void removeGroupMember(String groupId, String userId) {
        groupMemberRepository.deleteById(new IamGroupMemberId(groupId, userId));
        grantCache.invalidateSubject(userId);
    }

    /** 列出组内成员（归一化身份，供成员管理 UI 展示/增删）。 */
    public List<IamIdentity> listGroupMembers(String groupId) {
        List<String> userIds = groupMemberRepository.findByGroupId(groupId).stream()
                .map(IamGroupMember::getUserId).toList();
        if (userIds.isEmpty()) {
            return List.of();
        }
        return identityRepository.findAllById(userIds);
    }

    /** 删除组：被具体组织关联或有成员时禁止删除；否则清理该组作为主体的授权 + 组本身。 */
    @Transactional
    public void deleteGroup(String groupId) {
        IamGroup group = groupRepository.findById(groupId)
                .orElseThrow(() -> new BusinessException("组不存在"));
        // 组被具体组织关联（非默认组织）时，需先在组织中解绑
        if (!"default-org".equals(group.getOrganizationId())) {
            throw new BusinessException("该组已被组织关联，请先在组织中解绑后再删除");
        }
        List<IamGroupMember> members = groupMemberRepository.findByGroupId(groupId);
        if (!members.isEmpty()) {
            throw new BusinessException("该组下仍有 " + members.size() + " 个成员，请先移除成员后再删除");
        }
        assignmentRepository.deleteAll(
                assignmentRepository.findBySubjectTypeAndSubjectId(IamRoleAssignment.SUBJECT_GROUP, groupId));
        groupRepository.deleteById(groupId);
        grantCache.invalidateAll();
        audit(null, "GROUP_DELETE", "group:" + groupId);
    }

    /** 列出组已配置的角色（组 → 角色）。 */
    public List<IamRole> getGroupRoles(String groupId) {
        List<String> roleIds = assignmentRepository.findBySubjectTypeAndSubjectId(
                IamRoleAssignment.SUBJECT_GROUP, groupId).stream()
                .map(IamRoleAssignment::getRoleId).toList();
        if (roleIds.isEmpty()) {
            return List.of();
        }
        return roleRepository.findAllById(roleIds);
    }

    /** 全量替换组配置的角色：先删旧授权，再按角色集合重建（作用域=组所属组织）。 */
    @Transactional
    public void setGroupRoles(String groupId, List<String> roleIds) {
        IamGroup group = groupRepository.findById(groupId)
                .orElseThrow(() -> new BusinessException("组不存在"));
        String orgId = group.getOrganizationId();
        assignmentRepository.deleteAll(assignmentRepository.findBySubjectTypeAndSubjectId(
                IamRoleAssignment.SUBJECT_GROUP, groupId));
        for (String roleId : roleIds) {
            IamRoleAssignment a = IamRoleAssignment.builder()
                    .id(UUID.randomUUID().toString())
                    .subjectType(IamRoleAssignment.SUBJECT_GROUP)
                    .subjectId(groupId)
                    .roleId(roleId)
                    .scopeType(IamRoleAssignment.SCOPE_ORGANIZATION)
                    .scopeId(orgId)
                    .effect(IamRoleAssignment.EFFECT_ALLOW)
                    .build();
            assignmentRepository.save(a);
        }
        grantCache.invalidateAll();
        audit(null, "GROUP_ROLES", "group:" + groupId + " -> roles:" + roleIds);
    }

    // ===== 角色 =====

    public List<IamRole> listRoles() {
        List<IamRole> roles = roleRepository.findAll();
        // 批量填充每个角色绑定的数据策略名（避免逐角色 N+1）
        List<IamRolePolicy> bindings = rolePolicyRepository.findAll();
        if (bindings.isEmpty()) {
            roles.forEach(r -> r.setPolicyNames(List.of()));
            return roles;
        }
        Map<String, List<String>> policyIdsByRole = new HashMap<>();
        for (IamRolePolicy rp : bindings) {
            policyIdsByRole.computeIfAbsent(rp.getRoleId(), k -> new ArrayList<>()).add(rp.getPolicyId());
        }
        Set<String> allPolicyIds = bindings.stream().map(IamRolePolicy::getPolicyId).collect(Collectors.toSet());
        Map<String, String> policyNameMap = new HashMap<>();
        for (IamPolicy p : policyRepository.findAllById(allPolicyIds)) {
            policyNameMap.put(p.getId(), p.getName());
        }
        for (IamRole role : roles) {
            List<String> names = policyIdsByRole.getOrDefault(role.getId(), List.of()).stream()
                    .map(id -> policyNameMap.getOrDefault(id, id)).toList();
            role.setPolicyNames(names);
        }
        return roles;
    }

    @Transactional
    public IamRole createRole(IamRole role) {
        if (role.getName() == null || role.getName().isBlank()) {
            throw new BusinessException("角色名称不能为空");
        }
        String name = role.getName().trim();
        if (roleRepository.findByName(name).isPresent()) {
            throw new BusinessException("角色名称已存在: " + name);
        }
        role.setName(name);
        if (role.getId() == null || role.getId().isBlank()) {
            role.setId(UUID.randomUUID().toString());
        }
        if (role.getIsBuiltin() == null) {
            role.setIsBuiltin(false);
        }
        return roleRepository.save(role);
    }

    @Transactional
    public IamRole updateRole(String id, IamRole updates) {
        IamRole role = roleRepository.findById(id)
                .orElseThrow(() -> new BusinessException("角色不存在"));
        if (updates.getName() != null && !updates.getName().isBlank()) {
            String name = updates.getName().trim();
            roleRepository.findByName(name).ifPresent(r -> {
                if (!r.getId().equals(id)) {
                    throw new BusinessException("角色名称已存在: " + name);
                }
            });
            role.setName(name);
        }
        if (updates.getDescription() != null) {
            role.setDescription(updates.getDescription());
        }
        if (updates.getPermissions() != null) {
            role.setPermissions(updates.getPermissions());
        }
        IamRole saved = roleRepository.save(role);
        grantCache.invalidateRole(id);
        audit(null, "ROLE_UPDATE", "role:" + id);
        return saved;
    }

    /** 删除自定义角色：有授权引用（组/用户/组织）时禁止删除；内置角色不可删。 */
    @Transactional
    public void deleteRole(String roleId) {
        IamRole role = roleRepository.findById(roleId)
                .orElseThrow(() -> new BusinessException("角色不存在"));
        if (Boolean.TRUE.equals(role.getIsBuiltin())) {
            throw new BusinessException("内置角色不可删除");
        }
        List<IamRoleAssignment> refs = assignmentRepository.findByRoleId(roleId);
        if (!refs.isEmpty()) {
            throw new BusinessException("该角色已被 " + refs.size() + " 处授权引用，请先在组中移除该角色后再删除");
        }
        // 策略绑定是「向下」引用，随角色一并清理，不影响策略本身
        rolePolicyRepository.deleteAll(rolePolicyRepository.findByRoleId(roleId));
        roleRepository.delete(role);
        grantCache.invalidateRole(roleId);
        audit(null, "ROLE_DELETE", "role:" + roleId);
    }

    // ===== 策略 =====

    @Transactional
    public IamPolicy createPolicy(IamPolicy policy) {
        if (policy.getId() == null || policy.getId().isBlank()) {
            policy.setId(UUID.randomUUID().toString());
        }
        if (policy.getPriority() == null) {
            policy.setPriority(0);
        }
        return policyRepository.save(policy);
    }

    @Transactional
    public IamPolicy updatePolicy(String id, IamPolicy updates) {
        IamPolicy policy = policyRepository.findById(id)
                .orElseThrow(() -> new BusinessException("策略不存在"));
        if (updates.getName() != null && !updates.getName().isBlank()) {
            policy.setName(updates.getName().trim());
        }
        if (updates.getScopeType() != null) {
            policy.setScopeType(updates.getScopeType());
        }
        if (updates.getScopeId() != null) {
            policy.setScopeId(updates.getScopeId());
        }
        if (updates.getEffect() != null) {
            policy.setEffect(updates.getEffect());
        }
        if (updates.getAction() != null) {
            policy.setAction(updates.getAction());
        }
        if (updates.getResourcePattern() != null) {
            policy.setResourcePattern(updates.getResourcePattern());
        }
        if (updates.getClassPattern() != null) {
            policy.setClassPattern(updates.getClassPattern());
        }
        if (updates.getResourceType() != null) {
            policy.setResourceType(updates.getResourceType());
        }
        if (updates.getConditionJson() != null) {
            policy.setConditionJson(updates.getConditionJson());
        }
        IamPolicy saved = policyRepository.save(policy);
        grantCache.invalidateAll();
        audit(null, "POLICY_UPDATE", "policy:" + id);
        return saved;
    }

    public List<IamPolicy> listPolicies() {
        return policyRepository.findAll();
    }

    /** 列出角色已绑定的数据策略（角色 → 数据策略）。 */
    public List<IamPolicy> listRolePolicies(String roleId) {
        List<String> policyIds = rolePolicyRepository.findByRoleId(roleId).stream()
                .map(IamRolePolicy::getPolicyId).toList();
        if (policyIds.isEmpty()) {
            return List.of();
        }
        return policyRepository.findAllById(policyIds);
    }

    /** 全量替换角色绑定的数据策略：先删旧绑定，再插新绑定。 */
    @Transactional
    public void setRolePolicies(String roleId, List<String> policyIds) {
        rolePolicyRepository.deleteAll(rolePolicyRepository.findByRoleId(roleId));
        for (String policyId : policyIds) {
            rolePolicyRepository.save(new IamRolePolicy(roleId, policyId));
        }
        grantCache.invalidateRole(roleId);
        audit(null, "ROLE_POLICY_BIND", "role:" + roleId + " -> policies:" + policyIds);
    }

    @Transactional
    public void deletePolicy(String policyId) {
        IamPolicy policy = policyRepository.findById(policyId)
                .orElseThrow(() -> new BusinessException("策略不存在"));
        // 内置策略（系统兜底，如默认基础权限策略）直接放行删除，并清理其角色绑定；自定义策略走角色引用拦截
        if (Boolean.TRUE.equals(policy.getIsBuiltin())) {
            rolePolicyRepository.deleteByPolicyIdIn(List.of(policyId));
            policyRepository.deleteById(policyId);
            grantCache.invalidateAll();
            return;
        }
        List<IamRolePolicy> refs = rolePolicyRepository.findByPolicyId(policyId);
        if (!refs.isEmpty()) {
            throw new BusinessException("该策略已被 " + refs.size() + " 个角色引用，请先在角色中解绑该策略后再删除");
        }
        policyRepository.deleteById(policyId);
        grantCache.invalidateAll();
    }

    private void audit(String subjectId, String action, String target) {
        String actorId = subjectId;
        if (actorId == null) {
            actorId = currentSubject.resolve().id();
        }
        IamAudit audit = IamAudit.builder()
                .id(UUID.randomUUID().toString())
                .subjectId(actorId)
                .action(action)
                .target(target)
                .build();
        auditRepository.save(audit);
    }
}
