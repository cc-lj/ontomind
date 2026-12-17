package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamOrganization;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface IamOrganizationRepository extends JpaRepository<IamOrganization, String> {

    boolean existsByName(String name);
}
