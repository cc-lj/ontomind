package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;

/**
 * 角色 ↔ 策略绑定。
 */
@Data
@Entity
@Table(name = "iam_role_policy")
@IdClass(IamRolePolicyId.class)
@NoArgsConstructor
@AllArgsConstructor
public class IamRolePolicy {

    @Id
    @Column(name = "role_id", nullable = false, length = 36)
    private String roleId;

    @Id
    @Column(name = "policy_id", nullable = false, length = 36)
    private String policyId;
}
