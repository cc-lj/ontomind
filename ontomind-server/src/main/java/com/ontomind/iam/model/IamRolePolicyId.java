package com.ontomind.iam.model;

import java.io.Serializable;

/**
 * iam_role_policy 复合主键。
 */
public class IamRolePolicyId implements Serializable {
    private String roleId;
    private String policyId;

    public IamRolePolicyId() {
    }

    public IamRolePolicyId(String roleId, String policyId) {
        this.roleId = roleId;
        this.policyId = policyId;
    }
}
