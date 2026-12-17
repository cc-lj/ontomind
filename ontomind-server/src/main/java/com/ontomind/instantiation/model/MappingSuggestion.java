package com.ontomind.instantiation.model;

import lombok.*;

import java.util.List;

/**
 * 字段映射建议
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MappingSuggestion {

    /** 表名 */
    private String tableName;

    /** 本体类IRI */
    private String classIri;

    /** 本体类标签 */
    private String classLabel;

    /** 单个字段映射 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FieldMapping {
        /** 数据库列名 */
        private String column;
        /** 数据库列类型 */
        private String columnType;
        /** 数据库列注释 */
        private String columnComment;

        /** 推荐的本体属性IRI */
        private String propertyIri;
        /** 推荐的本体属性标签 */
        private String propertyLabel;
        /** 推荐的数据类型 */
        private String dataType;
        /** 转换规则描述 */
        private String transformRule;
        /** 匹配置信度 0-1 */
        private double confidence;
        /** 置信度评估说明 */
        private String reason;
        /** 是否为多值属性（单列包含多个拆分值） */
        private Boolean isMultiValued;
        /** 多值分隔方式 */
        private String valueSeparator;    // comma | semicolon | pipe | json_array | custom
        /** 自定义分隔符（valueSeparator=custom 时使用） */
        private String customSeparator;
        /** 多值在 RDF 中的表达方式 */
        private String collectionType;    // "multi" (默认) | "rdf_list"

        /** 状态: suggested | confirmed | modified | removed */
        private String status;
    }

    /** 字段映射列表（数据属性） */
    private List<FieldMapping> mappings;

    /** 对象属性映射 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ObjectPropertyMapping {
        /** 对象属性IRI */
        private String objectPropertyIri;
        /** 对象属性标签 */
        private String objectPropertyLabel;
        /** 源类IRI（domain） */
        private String sourceClassIri;
        /** 源类匹配的数据库表名 */
        private String sourceTableName;
        /** 源表中作为外键的列名 */
        private String sourceMatchedColumn;
        /** 目标类IRI（range） */
        private String targetClassIri;
        /** 目标类标签 */
        private String targetClassLabel;
        /** 目标类匹配的数据库表名 */
        private String targetTableName;
        /** 目标表中被外键引用的主键/关联键列名 */
        private String targetMatchedColumn;
        /** 匹配到的外键列名（兼容旧字段，等价于 sourceMatchedColumn） */
        private String matchedColumn;
        /** 匹配置信度 0-1 */
        private double confidence;
        /** 匹配理由 */
        private String reason;
        /** 状态: suggested | confirmed | modified | removed */
        private String status;
    }

    /** 对象属性映射列表 */
    private List<ObjectPropertyMapping> objectPropertyMappings;
}
