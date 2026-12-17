package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface IamRoleRepository extends JpaRepository<IamRole, String> {

    Optional<IamRole> findByName(String name);
}
