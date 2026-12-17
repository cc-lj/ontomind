package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamGroup;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface IamGroupRepository extends JpaRepository<IamGroup, String> {

    List<IamGroup> findByOrganizationId(String organizationId);

    List<IamGroup> findByParentId(String parentId);

    Optional<IamGroup> findByOrganizationIdAndName(String organizationId, String name);
}
