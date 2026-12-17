package com.ontomind.monitor.service;

import com.ontomind.monitor.model.ContainerLogAlert;
import com.ontomind.monitor.model.JobAlert;
import com.ontomind.monitor.repository.ContainerLogAlertRepository;
import com.ontomind.monitor.repository.JobAlertRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 历史日志告警统一查询服务：把容器告警（tm_container_log_alert）与作业告警（tm_job_alert）
 * 合并为统一视图，供「日志告警」面板的「查看历史」抽屉使用（表格 + 每日趋势图）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MonitorAlertService {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final ContainerLogAlertRepository containerRepository;
    private final JobAlertRepository jobRepository;

    /** 历史列表：两类告警内存合并、按时间倒序、手动分页 */
    public Map<String, Object> history(int page, int size, String status, String category, String keyword) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ContainerLogAlert a : containerRepository.findAllByDeletedFalseOrderByLastSeenAtDesc()) {
            rows.add(toContainerRow(a));
        }
        for (JobAlert j : jobRepository.findAllByDeletedFalseOrderByOccurredAtDesc()) {
            rows.add(toJobRow(j));
        }

        // 过滤：分类 / 状态 / 关键字（名称、说明、日志详情、建议）
        if (category != null && !category.isBlank()) {
            rows.removeIf(r -> !category.equals(r.get("category")));
        }
        if (status != null && !status.isBlank()) {
            rows.removeIf(r -> !status.equals(r.get("status")));
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.toLowerCase(Locale.ROOT);
            rows.removeIf(r -> !containsKeyword(r, kw));
        }

        // 时间倒序（字符串 yyyy-MM-dd HH:mm:ss 字典序即时间序；空串/null 排最后）
        rows.sort((a, b) -> {
            String ta = (String) a.get("occurredAt");
            String tb = (String) b.get("occurredAt");
            if (ta == null) ta = "";
            if (tb == null) tb = "";
            return tb.compareTo(ta);
        });

        int total = rows.size();
        int from = Math.min(page * size, total);
        int to = Math.min(from + size, total);
        List<Map<String, Object>> content = total == 0 ? new ArrayList<>() : rows.subList(from, to);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", content);
        result.put("totalElements", total);
        result.put("totalPages", size <= 0 ? 0 : (total + size - 1) / size);
        result.put("number", page);
        result.put("size", size);
        return result;
    }

    /** 每日告警数趋势：两类告警按首次出现日期求和，零填充最近 days 天 */
    public List<Map<String, Object>> trend(int days) {
        LocalDate today = LocalDate.now();
        LocalDateTime from = today.minusDays(days - 1L).atStartOfDay();

        Map<String, Long> byDate = new TreeMap<>();
        for (Object[] r : containerRepository.countByDaySince(from)) {
            byDate.merge(String.valueOf(r[0]), ((Number) r[1]).longValue(), Long::sum);
        }
        for (Object[] r : jobRepository.countByDaySince(from)) {
            byDate.merge(String.valueOf(r[0]), ((Number) r[1]).longValue(), Long::sum);
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < days; i++) {
            String d = today.minusDays(days - 1L - i).format(DATE_FMT);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", d);
            m.put("count", byDate.getOrDefault(d, 0L));
            result.add(m);
        }
        return result;
    }

    /** 删除告警（软删除，扫描器不再重建） */
    @Transactional
    public void delete(String category, String id) {
        if ("container".equals(category)) {
            containerRepository.softDeleteById(id);
        } else {
            jobRepository.softDeleteById(id);
        }
    }

    /** 手工恢复：置为 resolved 并打上手工恢复标记，扫描器不再强制回 active */
    @Transactional
    public void resolve(String category, String id) {
        if ("container".equals(category)) {
            containerRepository.manuallyResolveById(id);
        } else {
            jobRepository.manuallyResolveById(id);
        }
    }

    private Map<String, Object> toContainerRow(ContainerLogAlert a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("category", "container");
        m.put("name", firstNonBlank(a.getAiTitle(), a.getContainer() + " 容器日志错误"));
        m.put("description", firstNonBlank(a.getAiSummary(), a.getReason(), a.getContainer() + " 容器日志错误"));
        m.put("logDetail", a.getMessage());
        m.put("suggestion", a.getAiSuggestion());
        m.put("status", a.getStatus() == null ? "active" : a.getStatus());
        m.put("sourceId", a.getContainer());
        m.put("link", null);
        m.put("occurredAt", a.getFirstSeenAt() == null ? null : a.getFirstSeenAt().format(TIME_FMT));
        return m;
    }

    private Map<String, Object> toJobRow(JobAlert j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.getId());
        m.put("category", j.getCategory());
        m.put("name", firstNonBlank(j.getName(), (j.getSourceId() == null ? "" : j.getSourceId())));
        m.put("description", j.getDescription());
        m.put("logDetail", j.getLogDetail());
        m.put("suggestion", j.getSuggestion());
        m.put("status", j.getStatus() == null ? "active" : j.getStatus());
        m.put("sourceId", j.getSourceId());
        m.put("link", j.getLink());
        m.put("occurredAt", j.getOccurredAt() == null ? null : j.getOccurredAt().format(TIME_FMT));
        return m;
    }

    private boolean containsKeyword(Map<String, Object> row, String kw) {
        for (String key : new String[]{"name", "description", "logDetail", "suggestion", "sourceId"}) {
            Object v = row.get(key);
            if (v != null && v.toString().toLowerCase(Locale.ROOT).contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
