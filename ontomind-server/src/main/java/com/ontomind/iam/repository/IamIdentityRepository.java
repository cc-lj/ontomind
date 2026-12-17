package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamIdentity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface IamIdentityRepository extends JpaRepository<IamIdentity, String> {

    Optional<IamIdentity> findBySourceAndExternalId(String source, String externalId);

    Optional<IamIdentity> findByLocalUserId(String localUserId);
}
