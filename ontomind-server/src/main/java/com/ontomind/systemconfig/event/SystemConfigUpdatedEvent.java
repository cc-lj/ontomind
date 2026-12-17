package com.ontomind.systemconfig.event;

import java.util.Map;

/**
 * 系统配置批量保存（upsert）后发布的事件。
 * 供关心特定配置键的组件（如 Redis 持久化配置下发）在保存后即时重应用。
 */
public class SystemConfigUpdatedEvent {

    private final Map<String, String> changedEntries;

    public SystemConfigUpdatedEvent(Map<String, String> changedEntries) {
        this.changedEntries = changedEntries;
    }

    public Map<String, String> getChangedEntries() {
        return changedEntries;
    }
}
