package com.ontomind.tdb2compact;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 手动/定时触发压缩整理的受理结果。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CompactTriggerResult {

    /** 是否已受理（false 表示已有任务进行中，见 reason） */
    private boolean accepted;

    /** 未受理原因 */
    private String reason;
}
