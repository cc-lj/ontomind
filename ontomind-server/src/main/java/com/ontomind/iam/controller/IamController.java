package com.ontomind.iam.controller;

import com.ontomind.common.response.Result;
import com.ontomind.iam.model.IamGroup;
import com.ontomind.iam.model.IamIdentity;
import com.ontomind.iam.model.IamOrganization;
import com.ontomind.iam.model.IamPolicy;
import com.ontomind.iam.model.IamRole;
import com.ontomind.iam.service.IamManagementService;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * IAM 权限管理 API（组织/组/角色/策略）。
 */
@RestController
@RequestMapping("/api/v1/iam")
@RequiredArgsConstructor
public class IamController {

    private final IamManagementService managementService;

    // ===== 组织 =====
    @PostMapping("/organizations")
    public Result<IamOrganization> createOrganization(@RequestBody IamOrganization org) {
        return Result.success(managementService.createOrganization(org));
    }

    @GetMapping("/organizations")
    public Result<List<IamOrganization>> listOrganizations() {
        return Result.success(managementService.listOrganizations());
    }

    @PutMapping("/organizations/{id}")
    public Result<IamOrganization> updateOrganization(@PathVariable String id, @RequestBody IamOrganization org) {
        return Result.success(managementService.updateOrganization(id, org));
    }

    @DeleteMapping("/organizations/{id}")
    public Result<Void> deleteOrganization(@PathVariable String id) {
        managementService.deleteOrganization(id);
        return Result.success(null);
    }

    @PostMapping("/organizations/batch-delete")
    @Transactional
    public Result<Void> batchDeleteOrganizations(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的组织");
        }
        for (String id : ids) {
            managementService.deleteOrganization(id);
        }
        return Result.success(null);
    }

    @PutMapping("/organizations/{id}/groups")
    public Result<Void> setOrganizationGroups(@PathVariable String id, @RequestBody Map<String, List<String>> body) {
        managementService.setOrganizationGroups(id, body.getOrDefault("groupIds", List.of()));
        return Result.success(null);
    }

    // ===== 组 =====
    @PostMapping("/groups")
    public Result<IamGroup> createGroup(@RequestBody IamGroup group) {
        return Result.success(managementService.createGroup(group));
    }

    @GetMapping("/groups")
    public Result<List<IamGroup>> listGroups(@RequestParam(required = false) String organizationId) {
        if (organizationId == null) {
            return Result.success(List.of());
        }
        return Result.success(managementService.listGroupsByOrganization(organizationId));
    }

    @GetMapping("/groups/all")
    public Result<List<IamGroup>> listAllGroups() {
        return Result.success(managementService.listAllGroups());
    }

    @PutMapping("/groups/{id}")
    public Result<IamGroup> updateGroup(@PathVariable String id, @RequestBody IamGroup updates) {
        return Result.success(managementService.updateGroup(id, updates));
    }

    @DeleteMapping("/groups/{id}")
    public Result<Void> deleteGroup(@PathVariable String id) {
        managementService.deleteGroup(id);
        return Result.success(null);
    }

    @PostMapping("/groups/batch-delete")
    @Transactional
    public Result<Void> batchDeleteGroups(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的组");
        }
        for (String id : ids) {
            managementService.deleteGroup(id);
        }
        return Result.success(null);
    }

    // ===== 身份（归一化主体，供授权选择器下拉） =====
    @GetMapping("/identities")
    public Result<List<IamIdentity>> listIdentities() {
        return Result.success(managementService.listIdentities());
    }

    @PostMapping("/groups/{groupId}/members")
    public Result<Void> addGroupMember(@PathVariable String groupId, @RequestBody Map<String, String> body) {
        managementService.addGroupMember(groupId, body.get("userId"));
        return Result.success(null);
    }

    @DeleteMapping("/groups/{groupId}/members/{userId}")
    public Result<Void> removeGroupMember(@PathVariable String groupId, @PathVariable String userId) {
        managementService.removeGroupMember(groupId, userId);
        return Result.success(null);
    }

    @GetMapping("/groups/{groupId}/members")
    public Result<List<IamIdentity>> listGroupMembers(@PathVariable String groupId) {
        return Result.success(managementService.listGroupMembers(groupId));
    }

    @GetMapping("/groups/{groupId}/roles")
    public Result<List<IamRole>> getGroupRoles(@PathVariable String groupId) {
        return Result.success(managementService.getGroupRoles(groupId));
    }

    @PutMapping("/groups/{groupId}/roles")
    public Result<Void> setGroupRoles(@PathVariable String groupId, @RequestBody Map<String, List<String>> body) {
        managementService.setGroupRoles(groupId, body.getOrDefault("roleIds", List.of()));
        return Result.success(null);
    }

    // ===== 角色 =====
    @GetMapping("/roles")
    public Result<List<IamRole>> listRoles() {
        return Result.success(managementService.listRoles());
    }

    @PostMapping("/roles")
    public Result<IamRole> createRole(@RequestBody IamRole role) {
        return Result.success(managementService.createRole(role));
    }

    @PutMapping("/roles/{id}")
    public Result<IamRole> updateRole(@PathVariable String id, @RequestBody IamRole role) {
        return Result.success(managementService.updateRole(id, role));
    }

    @DeleteMapping("/roles/{id}")
    public Result<Void> deleteRole(@PathVariable String id) {
        managementService.deleteRole(id);
        return Result.success(null);
    }

    @PostMapping("/roles/batch-delete")
    @Transactional
    public Result<Void> batchDeleteRoles(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的角色");
        }
        for (String id : ids) {
            managementService.deleteRole(id);
        }
        return Result.success(null);
    }

    @GetMapping("/roles/{roleId}/policies")
    public Result<List<IamPolicy>> listRolePolicies(@PathVariable String roleId) {
        return Result.success(managementService.listRolePolicies(roleId));
    }

    @PutMapping("/roles/{roleId}/policies")
    public Result<Void> setRolePolicies(@PathVariable String roleId, @RequestBody Map<String, List<String>> body) {
        managementService.setRolePolicies(roleId, body.getOrDefault("policyIds", List.of()));
        return Result.success(null);
    }

    // ===== 策略 =====
    @PostMapping("/policies")
    public Result<IamPolicy> createPolicy(@RequestBody IamPolicy policy) {
        return Result.success(managementService.createPolicy(policy));
    }

    @GetMapping("/policies")
    public Result<List<IamPolicy>> listPolicies() {
        return Result.success(managementService.listPolicies());
    }

    @PutMapping("/policies/{id}")
    public Result<IamPolicy> updatePolicy(@PathVariable String id, @RequestBody IamPolicy policy) {
        return Result.success(managementService.updatePolicy(id, policy));
    }

    @DeleteMapping("/policies/{id}")
    public Result<Void> deletePolicy(@PathVariable String id) {
        managementService.deletePolicy(id);
        return Result.success(null);
    }

    @PostMapping("/policies/batch-delete")
    @Transactional
    public Result<Void> batchDeletePolicies(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的策略");
        }
        for (String id : ids) {
            managementService.deletePolicy(id);
        }
        return Result.success(null);
    }
}
