package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamPolicy;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface IamPolicyRepository extends JpaRepository<IamPolicy, String> {

    List<IamPolicy> findByScopeTypeAndScopeId(String scopeType, String scopeId);

    List<IamPolicy> findByResourceType(String resourceType);
}
