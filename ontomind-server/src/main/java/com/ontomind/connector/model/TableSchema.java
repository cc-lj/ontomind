package com.ontomind.connector.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 表结构 Schema DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TableSchema {

    /** 表名 */
    private String tableName;

    /** 所属schema（如 public, bdsp_fh4000 等），可为null表示默认schema */
    private String schema;

    /** 列信息 */
    private List<ColumnSchema> columns;

    /** 主键 */
    private List<String> primaryKey;

    /** 主键来源：auto=自动识别（无覆盖）；override=手工覆盖生效且与源库一致；override-stale=手工覆盖生效但源库已变化 */
    private String pkSource;

    /** 外键 */
    private List<ForeignKeySchema> foreignKeys;

    /** 表级注释（JDBC REMARKS） */
    private String remarks;

    /** 列数量（轻量表摘要用；全量发现路径为 null） */
    private Integer columnCount;

    /**
     * 是否具备 SELECT 权限（数据可读）。
     * null=未探测/未知；true=可读；false=无 SELECT 权限（元数据可读、但数据查询受限）。
     * 供 MCP 同步跳过无权限表、前端标记「权限受限」使用。
     */
    private Boolean readable;

    /** 虚拟表ID（用于文件上传生成的虚拟表） */
    private String virtualTableId;

    /**
     * 全限定名（schema.table），无 schema 时返回裸表名。
     * 用于跨 schema 授权场景下唯一标识一张表，避免下游仅用 tableName 造成的同名冲突。
     */
    public String getQualifiedName() {
        return (schema != null && !schema.isEmpty()) ? schema + "." + tableName : tableName;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColumnSchema {
        private String name;
        private String type;
        private boolean nullable;
        private String comment;

        /** 采样值（列内 DISTINCT 样本，用于语义判断与 join 验证）；未采样时为 null */
        private List<String> sampleValues;

        /** 列值是否唯一（COUNT(*) == COUNT(DISTINCT col)）；未采样时为 null */
        private Boolean isUnique;

        /** 是否大对象列（BLOB/CLOB/LONG/LONGTEXT 等）。画像采样据此跳过 DISTINCT 采样，避免巨值膨胀；null=未知（按非大对象处理） */
        private Boolean lob;

        /** 是否自增/自动生成列（JDBC IS_AUTOINCREMENT=YES / Oracle IDENTITY）。null=未知/驱动不支持，
         *  下游（实例化值域检测）据此识别自增代理键：自增序列天然重合，值域重合无法证明两列同域。 */
        private Boolean autoIncrement;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ForeignKeySchema {
        private String column;
        private String targetTable;
        private String targetColumn;

        /** 外键约束名（JDBC FK_NAME / Oracle CONSTRAINT_NAME）。复合外键据此把多列归组到同一约束。 */
        private String constraintName;

        /** 列在约束内的位置序号（JDBC KEY_SEQ / Oracle POSITION，1-based）。复合外键据此确定列配对顺序。 */
        private Integer position;
    }
}
