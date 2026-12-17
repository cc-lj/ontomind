package com.ontomind.shacl.model;

import lombok.*;

import java.util.ArrayList;
import java.util.List;

/**
 * SHACL 校验聚合结果。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShaclValidationResultDto {

    @Builder.Default
    private boolean conforms = true;

    /** 是否实际配置并执行了形状校验（false 表示未配置形状、按无约束跳过）。 */
    @Builder.Default
    private boolean shapeConfigured = false;

    /** 形状 TTL 非法（解析失败）而无法执行校验（区别于「未配置形状」）。 */
    @Builder.Default
    private boolean shapeInvalid = false;

    @Builder.Default
    private int errorCount = 0;

    @Builder.Default
    private int warningCount = 0;

    @Builder.Default
    private List<ShaclViolationDto> entries = new ArrayList<>();

    /** 实例库过大、在线校验被跳过（避免 OOM）。此时 conforms/errorCount 无意义。 */
    @Builder.Default
    private boolean skipped = false;

    /** 跳过原因（人类可读，前端直接展示）。 */
    @Builder.Default
    private String skippedReason = null;
}
