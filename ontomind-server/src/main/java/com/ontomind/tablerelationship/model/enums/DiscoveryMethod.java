package com.ontomind.tablerelationship.model.enums;

/**
 * 关系发现方法
 */
public enum DiscoveryMethod {
    FOREIGN_KEY,
    /** 未声明外键推断（命名约定 + 唯一性门控） */
    INFERRED_FK,
    /** 桥接表合成的多对多关系 */
    BRIDGE,
    COLUMN_MATCH,
    LLM_SEMANTIC,
    MANUAL
}
