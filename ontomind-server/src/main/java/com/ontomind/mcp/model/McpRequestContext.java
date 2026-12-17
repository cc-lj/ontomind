package com.ontomind.mcp.model;

import lombok.Data;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.RequestScope;

/**
 * MCP 请求级上下文 — 通过 URL 参数 ?ontology_id=xxx 限定范围
 * 外部客户端可通过不同 URL 连接不同的“虚拟” MCP Server
 */
@Data
@Component
@RequestScope
public class McpRequestContext {

    /** 请求级限定的本体 ID，为空则不限制 */
    private String scopedOntologyId;

    /** 请求级模型 Key（格式 providerId::modelId），由 MCP Client 通过 X-Ontomind-Model 头传递，
     *  用于需要调用 KBQA 的工具，确保 KBQA 使用与 chat 页面相同的模型 */
    private String modelKey;

    /** 请求级任务 ID，由 MCP Client 通过 X-Ontomind-Task-Id 头传递，
     *  用于 knowledge_update 等写工具记录决策时回填 taskId，使其与 hermes.py 的
     *  根决策/步骤决策共享同一任务流程（一次智能体运行 = 一个 taskId） */
    private String taskId;

    /** 请求级终端用户身份（username），由 MCP Client（agent bridge）通过 X-Ontomind-User 头
     *  转发，使 IAM 细粒度授权对「真实用户经智能体调用 MCP 工具」的场景生效。
     *  仅内部服务直连（无 X-Real-IP，由 InternalServiceAuthFilter 注入服务主体）时可信。 */
    private String username;
}
