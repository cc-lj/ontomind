package com.ontomind.auth.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 用户统计数据（总数、在线、离线）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserStats {
    private long total;
    private long online;
    private long offline;
}
