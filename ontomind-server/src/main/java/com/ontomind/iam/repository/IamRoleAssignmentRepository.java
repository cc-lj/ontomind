package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamRoleAssignment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface IamRoleAssignmentRepository extends JpaRepository<IamRoleAssignment, String> {

    List<IamRoleAssignment> findBySubjectTypeAndSubjectId(String subjectType, String subjectId);

    List<IamRoleAssignment> findBySubjectType(String subjectType);

    List<IamRoleAssignment> findBySubjectTypeAndSubjectIdIn(String subjectType, Collection<String> subjectIds);

    List<IamRoleAssignment> findByScopeTypeAndScopeId(String scopeType, String scopeId);

    List<IamRoleAssignment> findByRoleId(String roleId);

    List<IamRoleAssignment> findBySubjectTypeAndSubjectIdAndRoleIdAndScopeTypeAndScopeId(
            String subjectType, String subjectId, String roleId, String scopeType, String scopeId);

    List<IamRoleAssignment> findBySubjectTypeAndSubjectIdAndScopeType(
            String subjectType, String subjectId, String scopeType);

    List<IamRoleAssignment> findBySubjectTypeAndSubjectIdInAndScopeType(
            String subjectType, Collection<String> subjectIds, String scopeType);
}
