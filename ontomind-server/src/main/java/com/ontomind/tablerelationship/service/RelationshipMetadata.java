package com.ontomind.tablerelationship.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.tablerelationship.model.TableRelationship;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 关系元数据（metadata_json）读写工具。
 *
 * <p>metadata_json 是一个 JSON 对象，同时承载业务规则（business_rule）与自动发现标记
 * （如 {@code is_default_join}：同一表对存在多列外键角色时，标记哪一条是「无条件 join」的默认角色）。
 * 缺省读取一律按「默认」处理，保证单角色关系的调用方无需感知该字段。
 */
public final class RelationshipMetadata {

    public static final String KEY_DEFAULT_JOIN = "is_default_join";
    public static final String KEY_SAMPLE_VERIFIED = "sample_verified";
    public static final String KEY_MATCHED_SAMPLES = "matched_samples";

    private RelationshipMetadata() {}

    /** 解析 metadata_json；缺失或损坏时返回空 Map（不回抛）。 */
    public static Map<String, Object> read(ObjectMapper om, TableRelationship rel) {
        if (rel.getMetadataJson() == null || rel.getMetadataJson().isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> m = om.readValue(rel.getMetadataJson(),
                    new TypeReference<Map<String, Object>>() {});
            return m == null ? new LinkedHashMap<>() : m;
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    /** 写入一个标记，保留已有键。 */
    public static void put(ObjectMapper om, TableRelationship rel, String key, Object value) {
        Map<String, Object> m = read(om, rel);
        m.put(key, value);
        try {
            rel.setMetadataJson(om.writeValueAsString(m));
        } catch (Exception ignored) {
        }
    }

    /** 读取布尔标记，缺省返回 defaultVal。 */
    public static boolean bool(ObjectMapper om, TableRelationship rel, String key, boolean defaultVal) {
        Object v = read(om, rel).get(key);
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v != null) {
            return Boolean.parseBoolean(v.toString());
        }
        return defaultVal;
    }

    /** 标记是否为「默认 join 角色」。 */
    public static void setDefaultJoin(ObjectMapper om, TableRelationship rel, boolean isDefault) {
        put(om, rel, KEY_DEFAULT_JOIN, isDefault);
    }

    /** 是否为默认 join 角色；未标记（单角色）视为默认。 */
    public static boolean isDefaultJoin(ObjectMapper om, TableRelationship rel) {
        return bool(om, rel, KEY_DEFAULT_JOIN, true);
    }

    /** 是否已通过样本值 join 验证。 */
    public static boolean isSampleVerified(ObjectMapper om, TableRelationship rel) {
        return bool(om, rel, KEY_SAMPLE_VERIFIED, false);
    }

    /** 样本值验证命中的目标列样本数。 */
    public static int matchedSamples(ObjectMapper om, TableRelationship rel) {
        Object v = read(om, rel).get(KEY_MATCHED_SAMPLES);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v != null) {
            try {
                return Integer.parseInt(v.toString());
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    /** 记录样本值验证结果。 */
    public static void setSampleVerified(ObjectMapper om, TableRelationship rel, int matched) {
        put(om, rel, KEY_SAMPLE_VERIFIED, true);
        put(om, rel, KEY_MATCHED_SAMPLES, matched);
    }

    /**
     * 列对级别的稳定身份键：sourceTable:sourceCols(排序):targetTable:targetCols(排序)。
     * 用于在「同一表对多条角色」时区分不同外键列，避免合并/还原时把多角色压成一条。
     */
    public static String columnPairKey(ObjectMapper om, TableRelationship rel) {
        return columnPairKey(rel.getSourceTableId(), parseColumns(om, rel.getSourceColumns()),
                rel.getTargetTableId(), parseColumns(om, rel.getTargetColumns()));
    }

    /** 无 ObjectMapper 的列对键重载（供还原 YAML 快照时使用）。 */
    public static String columnPairKey(String sourceTableId, List<String> sourceCols,
                                       String targetTableId, List<String> targetCols) {
        List<String> sc = new ArrayList<>(sourceCols == null ? Collections.emptyList() : sourceCols);
        List<String> tc = new ArrayList<>(targetCols == null ? Collections.emptyList() : targetCols);
        Collections.sort(sc);
        Collections.sort(tc);
        return sourceTableId + ":" + String.join(",", sc)
                + ":" + targetTableId + ":" + String.join(",", tc);
    }

    /** 解析 source_columns / target_columns 的 JSON 数组；缺失或损坏返回空列表。 */
    public static List<String> parseColumns(ObjectMapper om, String json) {
        try {
            List<String> list = om.readValue(json, new TypeReference<List<String>>() {});
            return list == null ? Collections.emptyList() : list;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }
}
