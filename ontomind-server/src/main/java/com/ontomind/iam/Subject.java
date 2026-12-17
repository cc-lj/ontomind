package com.ontomind.iam;

import java.util.Map;

/**
 * 归一化主体（授权层唯一输入）。
 * <p>四种形态：匿名（anonymous）、服务主体（servicePrincipal，id 为 iam_identity.id）、真实用户（id 为 iam_identity.id）、
 * 平台超管（platformAdmin，真实用户且 tm_user.role=ADMIN，跨组织全权限，与 Spring Security hasRole('ADMIN') 口径对齐）。
 * attributes 来自 iam_identity.attributes_json，供 ABAC 条件（SpEL）求值。</p>
 */
public record Subject(String id, String displayName, boolean servicePrincipal, boolean anonymous,
                      boolean platformAdmin, Map<String, Object> attributes) {

    public static Subject anonymousSubject() {
        return new Subject(null, null, false, true, false, Map.of());
    }

    public static Subject service(String id, String displayName) {
        return new Subject(id, displayName, true, false, false, Map.of());
    }

    public static Subject user(String id, String displayName, Map<String, Object> attributes) {
        return user(id, displayName, attributes, false);
    }

    public static Subject user(String id, String displayName, Map<String, Object> attributes, boolean platformAdmin) {
        return new Subject(id, displayName, false, false, platformAdmin, attributes == null ? Map.of() : attributes);
    }
}
