package com.ontomind.agenttoken.service;

import com.ontomind.agenttoken.model.AgentApiToken;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/**
 * 本体智能体对外服务 API Token 管理服务
 */
public interface AgentApiTokenService {

    /** 作用域：本体智能体对外服务（ontoagent_） */
    String SCOPE_AGENT = "AGENT";
    /** 作用域：notebook chat/git 对外服务（ontonb_） */
    String SCOPE_NOTEBOOK = "NOTEBOOK";

    /**
     * 分页查询当前账号指定作用域的 Token 列表（不返回完整 Token）
     */
    Page<AgentApiToken> getTokens(String username, String scope, Pageable pageable);

    /**
     * 生成新的 API Token
     * @param name 名称标识
     * @param username 所属账号
     * @param scope 作用域（AGENT / NOTEBOOK）
     * @return 创建结果（含一次性完整 Token）
     */
    CreateTokenResult createToken(String name, String username, String scope);

    /**
     * 切换启用/停用状态（仅限本人 Token）
     */
    AgentApiToken toggleToken(String id, String username);

    /**
     * 删除 Token（仅限本人 Token）
     */
    void deleteToken(String id, String username);

    /**
     * 解密并返回完整 Token（仅限本人 Token，用于复制）
     * @return 原始 Token，若未存储加密副本则返回 null
     */
    String revealToken(String id, String username);

    /**
     * 校验提供的 Token 是否有效（供 agent 校验外部调用），返回对应实体（null = 无效）
     * @param scope 作用域（AGENT / NOTEBOOK），保证跨作用域隔离
     */
    AgentApiToken validateToken(String providedToken, String scope);

    /**
     * 创建结果：包含实体和一次性完整 Token
     */
    record CreateTokenResult(AgentApiToken token, String fullToken) {}
}
