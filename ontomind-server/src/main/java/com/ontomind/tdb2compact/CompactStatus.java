package com.ontomind.tdb2compact;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/**
 * TDB2 压缩整理（compact）的运行状态与上次结果（内存态，重启即清）。
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CompactStatus {

    /** 当前是否有压缩任务正在执行 */
    private boolean running;

    /** 是否至少执行过一次（区分「从未运行」与「运行过但失败」） */
    private boolean everRun;

    /** 上次开始时间 */
    private LocalDateTime lastStartedAt;

    /** 上次结束时间 */
    private LocalDateTime lastFinishedAt;

    /** 上次是否成功 */
    private boolean lastSuccess;

    /** 上次失败原因（失败时） */
    private String lastError;

    /** 上次跳过原因（如备份进行中） */
    private String skippedReason;

    /** 上次耗时（毫秒） */
    private long lastDurationMs;

    /** 压缩前总大小（字节） */
    private long sizeBeforeBytes;

    /** 压缩后总大小（字节） */
    private long sizeAfterBytes;

    /** 压缩的存储位置列表 */
    private List<String> targets;

    /** 实时运行日志（环形缓冲最近 N 行，滚动输出，供前端轮询展示） */
    private List<String> logs;

    /** 当前阶段描述（如「正在压缩 2/5」） */
    private String currentStep;

    /** 当前目标序号（1-based，0 表示尚未开始压缩） */
    private int currentTargetIndex;

    /** 目标总数 */
    private int totalTargets;

    /** 当前目标名称（租户/目录名） */
    private String currentTarget;
}
