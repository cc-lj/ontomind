package com.ontomind.gitconfig.repository;

import com.ontomind.gitconfig.model.GitConnection;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/**
 * Notebook AI 全局 Git 连接仓储
 */
@Repository
public interface GitConnectionRepository extends JpaRepository<GitConnection, String> {
}
