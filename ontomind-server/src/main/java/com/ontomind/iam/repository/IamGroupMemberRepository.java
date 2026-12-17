package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamGroupMember;
import com.ontomind.iam.model.IamGroupMemberId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface IamGroupMemberRepository extends JpaRepository<IamGroupMember, IamGroupMemberId> {

    List<IamGroupMember> findByUserId(String userId);

    List<IamGroupMember> findByUserIdIn(Collection<String> userIds);

    List<IamGroupMember> findByGroupId(String groupId);

    void deleteByGroupIdAndUserId(String groupId, String userId);
}
