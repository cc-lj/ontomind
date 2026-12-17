package com.ontomind.iam;

import com.ontomind.auth.model.User;
import com.ontomind.iam.model.IamGroupMember;
import com.ontomind.iam.model.IamIdentity;
import com.ontomind.iam.model.IamRoleAssignment;
import com.ontomind.iam.repository.IamGroupMemberRepository;
import com.ontomind.iam.repository.IamGroupRepository;
import com.ontomind.iam.repository.IamIdentityRepository;
import com.ontomind.iam.repository.IamRoleAssignmentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户 IAM 属性供给 / 维护：归一化身份 + 组成员关系。
 * <p>数据角色统一挂在「组」上（组→角色授权，作用域=组所属组织），用户经组成员关系继承；
 * 不再支持「用户直挂数据角色」的组织级授权。注册与 admin 建用户两条路径共用；
 * admin 编辑用户时经 {@link #updateAccess} 维护组成员关系。</p>
 */
@Component
@RequiredArgsConstructor
public class IdentityProvisioner {

    private final IamIdentityRepository identityRepository;
    private final IamRoleAssignmentRepository assignmentRepository;
    private final IamGroupMemberRepository groupMemberRepository;
    private final IamGroupRepository groupRepository;
    private final GrantCache grantCache;

    /** 系统默认组（带读写授权，作用域 default-org）：未显式选组时的兜底归属。 */
    public static final String DEFAULT_GROUP_ID = "default-group";

    /** 创建用户：建归一化身份 + 加入指定组（未指定则不入组；数据角色经组继承）。 */
    @Transactional
    public void provision(User user, List<String> groupIds) {
        if (identityRepository.findById(user.getId()).isEmpty()) {
            IamIdentity identity = IamIdentity.builder()
                    .id(user.getId())
                    .source("local")
                    .localUserId(user.getId())
                    .displayName(user.getUsername())
                    .build();
            identityRepository.save(identity);
        }
        if (groupIds != null && !groupIds.isEmpty()) {
            replaceGroupMemberships(user.getId(), groupIds);
        }
        grantCache.invalidateSubject(user.getId());
    }

    /**
     * 更新用户组成员关系（数据角色由组继承，不在用户侧维护）。
     * <p>{@code null}=不改；空数组=清空全部组；非空=全量替换。</p>
     */
    @Transactional
    public void updateAccess(String userId, List<String> groupIds) {
        if (groupIds != null) {
            replaceGroupMemberships(userId, groupIds);
            grantCache.invalidateSubject(userId);
        }
    }

    /** 读取用户当前的数据角色（组继承）+ 组（供列表/编辑回显）。 */
    public UserAccessInfo getAccess(String userId) {
        return getAccessBatch(List.of(userId)).get(userId);
    }

    /** 批量读取用户 IAM 访问属性（消除列表 N+1）：组 + 经组继承的数据角色（去重）。 */
    public Map<String, UserAccessInfo> getAccessBatch(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        // 1) 组成员关系
        Map<String, List<String>> groupsByUser = new HashMap<>();
        Set<String> allGroupIds = new HashSet<>();
        for (IamGroupMember m : groupMemberRepository.findByUserIdIn(userIds)) {
            groupsByUser.computeIfAbsent(m.getUserId(), k -> new ArrayList<>()).add(m.getGroupId());
            allGroupIds.add(m.getGroupId());
        }
        // 2) 组 → 角色
        Map<String, Set<String>> roleIdsByGroup = new HashMap<>();
        if (!allGroupIds.isEmpty()) {
            for (IamRoleAssignment a : assignmentRepository.findBySubjectTypeAndSubjectIdIn(
                    IamRoleAssignment.SUBJECT_GROUP, allGroupIds)) {
                roleIdsByGroup.computeIfAbsent(a.getSubjectId(), k -> new LinkedHashSet<>()).add(a.getRoleId());
            }
        }
        // 3) 每用户 → 去重数据角色
        Map<String, UserAccessInfo> result = new HashMap<>();
        for (String uid : userIds) {
            List<String> groups = groupsByUser.getOrDefault(uid, List.of());
            LinkedHashSet<String> roleIds = new LinkedHashSet<>();
            for (String gid : groups) {
                Set<String> rs = roleIdsByGroup.get(gid);
                if (rs != null) {
                    roleIds.addAll(rs);
                }
            }
            result.put(uid, new UserAccessInfo(new ArrayList<>(roleIds), groups));
        }
        return result;
    }

    /** 删除用户：清理归一化身份 + 其作为主体的授权 + 组成员关系，避免悬空。 */
    @Transactional
    public void removeUser(String userId) {
        identityRepository.deleteById(userId);
        for (IamRoleAssignment a : assignmentRepository.findBySubjectTypeAndSubjectId(
                IamRoleAssignment.SUBJECT_USER, userId)) {
            assignmentRepository.delete(a);
        }
        for (IamGroupMember m : groupMemberRepository.findByUserId(userId)) {
            groupMemberRepository.delete(m);
        }
        grantCache.invalidateSubject(userId);
    }

    private void replaceGroupMemberships(String userId, List<String> groupIds) {
        for (IamGroupMember m : groupMemberRepository.findByUserId(userId)) {
            groupMemberRepository.delete(m);
        }
        if (groupIds != null) {
            for (String gid : groupIds) {
                if (groupRepository.existsById(gid)) {
                    groupMemberRepository.save(new IamGroupMember(gid, userId));
                }
            }
        }
    }

    /** 用户 IAM 访问属性（供 DTO 回显）：数据角色（组继承）+ 组。 */
    public record UserAccessInfo(List<String> dataRoleIds, List<String> groupIds) {
    }
}
