package com.ontomind.instantiation.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 流水线执行记录追加：定时调度与手动一键执行共用，统一「执行日志」弹窗的数据来源。
 * 只保留最近 {@link #MAX_LOGS} 条，避免 execution_logs 字段无限膨胀。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipelineExecutionLogService {

    private static final int MAX_LOGS = 20;

    private final InstantiationTaskRepository taskRepository;
    private final ObjectMapper objectMapper;

    /**
     * 追加一条执行记录。写入失败只记日志，不影响主流程。
     *
     * @param status 终态：SUCCESS / FAILED
     */
    public void append(String taskId, String logId, LocalDateTime startedAt, LocalDateTime finishedAt,
                       String status, String jobId, long triplesCount, String errorMessage) {
        try {
            InstantiationTask fresh = taskRepository.findById(taskId).orElse(null);
            if (fresh == null) return;

            List<Map<String, Object>> logs;
            try {
                logs = fresh.getExecutionLogs() != null
                        ? objectMapper.readValue(fresh.getExecutionLogs(), new TypeReference<List<Map<String, Object>>>() {})
                        : new ArrayList<>();
            } catch (Exception e) {
                logs = new ArrayList<>();
            }
            if (logs.size() >= MAX_LOGS) {
                logs.remove(0);
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", logId);
            entry.put("startedAt", startedAt.toString());
            entry.put("finishedAt", finishedAt.toString());
            entry.put("status", status);
            entry.put("jobId", jobId != null ? jobId : "");
            entry.put("triplesCount", triplesCount);
            if (errorMessage != null) entry.put("errorMessage", errorMessage);

            logs.add(entry);
            fresh.setExecutionLogs(objectMapper.writeValueAsString(logs));
            taskRepository.save(fresh);
        } catch (Exception e) {
            log.error("[执行日志] 追加失败: taskId={}, error={}", taskId, e.getMessage());
        }
    }
}
