package com.ontomind.iam;

import com.ontomind.iam.model.IamPolicy;
import com.ontomind.iam.model.IamRoleAssignment;
import com.ontomind.iam.model.IamRolePolicy;
import com.ontomind.iam.repository.IamPolicyRepository;
import com.ontomind.iam.repository.IamRoleAssignmentRepository;
import com.ontomind.iam.repository.IamRolePolicyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

/**
 * MCP 工具访问守卫（P2）：按当前主体「有效角色」的 DENY TOOL 策略拦截工具调用。
 * <p>返回 deny 原因字符串（null = 放行），由调用方转为 McpToolCallResponse.error。
 * 当前 MCP 调用方为内部服务（agent），servicePrincipal 放行；待 P4 服务主体携带用户上下文后，
 * 该检查对「用户经 agent 调用工具」的场景生效。</p>
 */
@Component
@RequiredArgsConstructor
public class ToolAccessGuard {

    private final CurrentSubject currentSubject;
    private final IamRoleAssignmentRepository assignmentRepository;
    private final IamRolePolicyRepository rolePolicyRepository;
    private final IamPolicyRepository policyRepository;

    public String checkTool(String toolName) {
        Subject subject = currentSubject.resolve();
        if (subject == null || subject.anonymous()) {
            return "未认证";
        }
        if (subject.platformAdmin()) {
            return null; // 平台超管放行，不受 TOOL deny 策略钳制
        }
        if (subject.servicePrincipal()) {
            return null; // 内部服务暂放行（P4 建模后收口）
        }

        Set<String> roleIds = new HashSet<>();
        for (IamRoleAssignment a : assignmentRepository.findBySubjectTypeAndSubjectId(IamRoleAssignment.SUBJECT_USER, subject.id())) {
            if (IamRoleAssignment.EFFECT_ALLOW.equals(a.getEffect())) {
                roleIds.add(a.getRoleId());
            }
        }
        Set<String> policyIds = new HashSet<>();
        for (String roleId : roleIds) {
            for (IamRolePolicy rp : rolePolicyRepository.findByRoleId(roleId)) {
                policyIds.add(rp.getPolicyId());
            }
        }
        for (String pid : policyIds) {
            IamPolicy p = policyRepository.findById(pid).orElse(null);
            if (p != null && isDenyToolPolicy(p) && matchesTool(p.getResourcePattern(), toolName)) {
                return "无权限调用工具：" + toolName;
            }
        }
        return null;
    }

    private boolean isDenyToolPolicy(IamPolicy p) {
        return IamPolicy.RESOURCE_TOOL.equals(p.getResourceType())
                && IamRoleAssignment.EFFECT_DENY.equals(p.getEffect());
    }

    private boolean matchesTool(String pattern, String toolName) {
        if (pattern == null) {
            return false;
        }
        if (pattern.endsWith("*")) {
            return toolName != null && toolName.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return pattern.equals(toolName);
    }
}
