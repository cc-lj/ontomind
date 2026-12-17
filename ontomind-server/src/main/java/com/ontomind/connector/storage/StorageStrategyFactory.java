package com.ontomind.connector.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 存储策略工厂
 * 根据配置选择合适的存储策略
 */
@Slf4j
@Component
public class StorageStrategyFactory {

    @Value("${file.storage.default-strategy:minio}")
    private String defaultStrategyName;

    private final Map<String, StorageStrategy> strategies = new HashMap<>();
    private StorageStrategy defaultStrategy;

    @Autowired
    public StorageStrategyFactory(List<StorageStrategy> strategyList) {
        // 自动注入所有StorageStrategy实现
        for (StorageStrategy strategy : strategyList) {
            String strategyKey = strategy.getType().name().toLowerCase();
            strategies.put(strategyKey, strategy);
            log.info("注册存储策略: {} -> {}", strategyKey, strategy.getClass().getSimpleName());
        }
    }

    @PostConstruct
    public void initialize() {
        // 初始化默认策略
        String defaultKey = defaultStrategyName.toLowerCase();
        defaultStrategy = strategies.get(defaultKey);

        if (defaultStrategy == null) {
            log.warn("默认存储策略 {} 未找到，使用第一个可用策略", defaultStrategyName);
            if (!strategies.isEmpty()) {
                defaultStrategy = strategies.values().iterator().next();
            } else {
                throw new IllegalStateException("没有可用的存储策略");
            }
        }

        log.info("默认存储策略: {} -> {}", defaultKey, defaultStrategy.getClass().getSimpleName());

        // 异步初始化所有策略，避免网络策略（如 MinIO 连桶探测）阻塞主启动线程。
        // 各策略自身都带惰性兜底（ensureInitialized / initializeIfNeeded），首次真正使用时也会自愈。
        for (StorageStrategy strategy : strategies.values()) {
            CompletableFuture.runAsync(() -> {
                try {
                    strategy.initialize();
                    log.info("存储策略 {} 初始化成功", strategy.getType());
                } catch (Exception e) {
                    log.error("存储策略 {} 初始化失败", strategy.getType(), e);
                }
            });
        }
    }

    /**
     * 获取默认存储策略
     */
    public StorageStrategy getDefaultStrategy() {
        return defaultStrategy;
    }

    /**
     * 根据类型获取存储策略
     * @param type 存储类型（local/minio/s3）
     */
    public StorageStrategy getStrategy(String type) {
        if (type == null || type.trim().isEmpty()) {
            return getDefaultStrategy();
        }

        String key = type.toLowerCase();
        StorageStrategy strategy = strategies.get(key);
        if (strategy == null) {
            log.warn("存储策略 {} 未找到，使用默认策略", type);
            return getDefaultStrategy();
        }
        return strategy;
    }

    /**
     * 根据存储类型枚举获取存储策略
     */
    public StorageStrategy getStrategy(StorageStrategy.StorageType type) {
        return getStrategy(type.name().toLowerCase());
    }

    /**
     * 获取所有可用的存储策略
     */
    public Map<String, StorageStrategy> getAvailableStrategies() {
        Map<String, StorageStrategy> available = new HashMap<>();
        for (Map.Entry<String, StorageStrategy> entry : strategies.entrySet()) {
            try {
                if (entry.getValue().isAvailable()) {
                    available.put(entry.getKey(), entry.getValue());
                }
            } catch (Exception e) {
                log.warn("存储策略 {} 可用性检查失败", entry.getKey(), e);
            }
        }
        return available;
    }

    /**
     * 检查存储策略是否可用
     */
    public boolean isStrategyAvailable(String type) {
        StorageStrategy strategy = getStrategy(type);
        return strategy != null && strategy.isAvailable();
    }

    /**
     * 获取当前存储配置信息
     */
    public Map<String, Object> getStorageConfig() {
        Map<String, Object> config = new HashMap<>();
        config.put("defaultStrategy", defaultStrategyName);
        config.put("availableStrategies", getAvailableStrategies().keySet());

        Map<String, Boolean> availability = new HashMap<>();
        for (Map.Entry<String, StorageStrategy> entry : strategies.entrySet()) {
            availability.put(entry.getKey(), entry.getValue().isAvailable());
        }
        config.put("availability", availability);

        return config;
    }
}