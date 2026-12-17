package com.ontomind.sop.model;

import lombok.Data;

/**
 * LLM 生成 SOP 请求
 */
@Data
public class SopGenerateRequest {
    /** 业务需求自然语言描述 */
    private String requirement;
    /** 关联的本体 ID */
    private String ontologyId;
    /** 可选：流程名称 */
    private String name;
}
