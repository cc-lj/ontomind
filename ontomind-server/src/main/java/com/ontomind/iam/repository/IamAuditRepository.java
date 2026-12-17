package com.ontomind.iam.repository;

import com.ontomind.iam.model.IamAudit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface IamAuditRepository extends JpaRepository<IamAudit, String> {
}
