package com.ontomind.decision.scheduler;

import com.ontomind.decision.service.DecisionService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 启动时确保「决策归档」目录在「非结构化数据管理」中默认存在（幂等）。
 * 归档对象会被登记为 tenantId=/决策归档 的文件记录，用户无需登录 MinIO 控制台即可浏览/下载。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DecisionArchiveFolderInitializer {

    private final DecisionService decisionService;

    @PostConstruct
    public void init() {
        try {
            decisionService.ensureArchiveFolder();
        } catch (Exception e) {
            log.warn("[Decision] 初始化归档目录失败（不影响启动）: {}", e.getMessage());
        }
    }
}
