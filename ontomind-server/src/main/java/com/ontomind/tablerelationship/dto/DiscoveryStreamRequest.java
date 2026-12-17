package com.ontomind.tablerelationship.dto;

import lombok.Data;

@Data
public class DiscoveryStreamRequest {

    private String providerId;

    private String modelId;

    /** 用户自定义版本标签 */
    private String versionLabel;

    /** 用户提供的文档/代码上下文，辅助 LLM 语义分析 */
    private String contextText;

    /** 用户自定义系统提示词，覆盖默认的发现提示词 */
    private String systemPrompt;
}
