package com.ontomind.agenttoken.repository;

import com.ontomind.agenttoken.model.AgentApiToken;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/**
 * 本体智能体对外服务 API Token 数据访问
 */
@Repository
public interface AgentApiTokenRepository extends JpaRepository<AgentApiToken, String> {

    /**
     * 按账号 + 作用域分页查询（自管理：仅返回当前用户自己的 Token）
     */
    Page<AgentApiToken> findByUsernameAndScopeOrderByCreatedAtDesc(String username, String scope, Pageable pageable);

    /**
     * 按哈希 + 作用域查找启用的 Token（SHA-256 匹配，O(1) 查询，供 agent 校验外部调用）
     */
    Optional<AgentApiToken> findByEnabledTrueAndKeyHashAndScope(String keyHash, String scope);

    /**
     * 按 id + 账号查找（确保操作不越权到其他账号）
     */
    Optional<AgentApiToken> findByIdAndUsername(String id, String username);
}
