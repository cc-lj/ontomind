package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamRolePolicy;
import com.ontomind.iam.model.IamRolePolicyId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface IamRolePolicyRepository extends JpaRepository<IamRolePolicy, IamRolePolicyId> {

    List<IamRolePolicy> findByRoleId(String roleId);

    List<IamRolePolicy> findByPolicyId(String policyId);

    /** 删除策略/组织时，清理指向这些策略的角色绑定，避免残留悬空绑定。 */
    void deleteByPolicyIdIn(Collection<String> policyIds);
}
