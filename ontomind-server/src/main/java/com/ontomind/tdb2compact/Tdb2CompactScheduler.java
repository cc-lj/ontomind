package com.ontomind.tdb2compact;

import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * TDB2 定时压缩整理调度器。
 *
 * <p>每分钟轮询一次，命中 {@code tdb2.compact.schedule-time}（HH:mm，逗号分隔可配多个时间点，
 * 默认 03:00）且开关 {@code tdb2.compact.enabled} 开启时触发一次。同一时间点同一天内去重（只跑一次），
 * 多个时间点各自独立去重。实际执行与防重叠、与备份的协调都在
 * {@link Tdb2CompactService#triggerCompact()} 内部处理。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class Tdb2CompactScheduler {

    private final SystemConfigService systemConfigService;
    private final Tdb2CompactService compactService;

    /** 最近一次命中的日期（跨天时清空当日已触发集合） */
    private volatile LocalDate lastRunDate;

    /** 当日已触发过的时间点集合（每个配置时间点每天最多触发一次） */
    private final Set<LocalTime> firedToday = new HashSet<>();

    @Scheduled(cron = "0 * * * * ?")
    public void scheduledCompact() {
        if (!systemConfigService.getBoolean(SystemConfigService.KEY_TDB2_COMPACT_ENABLED,
                SystemConfigService.DEFAULT_TDB2_COMPACT_ENABLED)) {
            return;
        }
        String raw = systemConfigService.getString(SystemConfigService.KEY_TDB2_COMPACT_SCHEDULE_TIME,
                SystemConfigService.DEFAULT_TDB2_COMPACT_SCHEDULE_TIME);
        List<LocalTime> targets = parseScheduleTimes(raw);
        if (targets.isEmpty()) {
            log.warn("[TDB2压缩] 未配置合法的执行时间，跳过: {}", raw);
            return;
        }
        LocalTime now = LocalTime.now().withSecond(0).withNano(0);
        LocalDate today = LocalDate.now();
        synchronized (this) {
            if (lastRunDate == null || !lastRunDate.equals(today)) {
                lastRunDate = today;
                firedToday.clear();
            }
            for (LocalTime target : targets) {
                if (now.equals(target) && firedToday.add(target)) {
                    log.info("[TDB2压缩] 到达定时压缩时间点 {}，触发压缩", target);
                    compactService.triggerCompact();
                    break;
                }
            }
        }
    }

    /** 解析逗号分隔的 HH:mm 时间点列表；单个非法项忽略（记警告）不影响其它合法项。 */
    private List<LocalTime> parseScheduleTimes(String raw) {
        List<LocalTime> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String token : raw.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            // 允许 "H:mm"（如 9:00）手输写法，补零成 "HH:mm" 再解析
            String normalized = t;
            if (t.matches("\\d{1,2}:\\d{2}")) {
                int colon = t.indexOf(':');
                if (colon == 1) {
                    normalized = "0" + t;
                }
            }
            try {
                out.add(LocalTime.parse(normalized));
            } catch (Exception e) {
                log.warn("[TDB2压缩] 非法执行时间配置 {}，忽略: {}", t, e.getMessage());
            }
        }
        return out;
    }
}
