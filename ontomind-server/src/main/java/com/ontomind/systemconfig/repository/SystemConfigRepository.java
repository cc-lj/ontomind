package com.ontomind.systemconfig.repository;

import com.ontomind.systemconfig.model.SystemConfig;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SystemConfigRepository extends JpaRepository<SystemConfig, String> {
}
