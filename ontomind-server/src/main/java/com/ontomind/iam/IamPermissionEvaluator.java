package com.ontomind.iam;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.PermissionEvaluator;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.io.Serializable;

/**
 * Spring Security PermissionEvaluator，供 @PreAuthorize("hasPermission(#id, 'instance', 'read')") 使用。
 * <p>targetType ∈ {organization, tenant, instance}；permission ∈ {read, write, delete, admin}。
 * 注意：instance 的 targetId 须为 graphUri（命名图 URI），与 scope_id 规范一致。</p>
 */
@Component("iamPermissionEvaluator")
@RequiredArgsConstructor
public class IamPermissionEvaluator implements PermissionEvaluator {

    private final CurrentSubject currentSubject;
    private final PolicyDecisionPoint policyDecisionPoint;

    @Override
    public boolean hasPermission(Authentication authentication, Object targetDomainObject, Object permission) {
        // 域对象授权暂不使用
        return false;
    }

    @Override
    public boolean hasPermission(Authentication authentication, Serializable targetId, String targetType, Object permission) {
        Subject subject = currentSubject.resolve();
        if (subject == null || subject.anonymous()) {
            return false;
        }
        Action action = Action.valueOf(String.valueOf(permission).toUpperCase());
        Resource resource = toResource(targetType, String.valueOf(targetId));
        return policyDecisionPoint.decide(subject, action, resource).allow();
    }

    private Resource toResource(String targetType, String id) {
        return switch (targetType.toLowerCase()) {
            case "organization" -> Resource.organization(id);
            case "tenant" -> Resource.tenant(id);
            case "instance" -> Resource.instance(id);
            default -> Resource.tenant(id);
        };
    }
}
