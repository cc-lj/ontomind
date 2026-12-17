package com.ontomind.sop.model;

import lombok.Data;

/**
 * LLM 生成 SOP → SKILL.md 请求
 */
@Data
public class SopGenerateSkillRequest {
    /** SOP ID */
    private String sopId;
}
