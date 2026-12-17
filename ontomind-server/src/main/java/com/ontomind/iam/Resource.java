package com.ontomind.iam;

import com.ontomind.iam.model.IamRoleAssignment;

/**
 * 资源作用域：(scopeType, scopeId)。
 * scopeType ∈ {ORGANIZATION, TENANT, INSTANCE}。
 */
public record Resource(String scopeType, String scopeId) {

    public static Resource tenant(String tenantId) {
        return new Resource(IamRoleAssignment.SCOPE_TENANT, tenantId);
    }

    public static Resource instance(String graphUri) {
        return new Resource(IamRoleAssignment.SCOPE_INSTANCE, graphUri);
    }

    public static Resource organization(String organizationId) {
        return new Resource(IamRoleAssignment.SCOPE_ORGANIZATION, organizationId);
    }

    public static Resource datasource(String datasourceId) {
        return new Resource(IamRoleAssignment.SCOPE_DATASOURCE, datasourceId);
    }
}
