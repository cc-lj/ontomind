package com.ontomind.tablerelationship.service;

import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.tablerelationship.model.DomainTable;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 列级画像采样 —— 为列填充 sampleValues 与 isUnique（就地修改 ColumnSchema）。
 *
 * <p>是未声明 FK 推断、
 * 样本值 join 验证、LLM 语义发现的共同数据基座。采样为有界只读查询（DISTINCT + LIMIT/ROWNUM），
 * 大对象列与日期时间列跳过，避免传输与内存膨胀。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ColumnProfileService {

    private static final int SAMPLE_LIMIT = 5;
    private static final int MAX_WORKERS = 8;
    private static final long COLUMN_TIMEOUT_SECONDS = 30;

    private final DataSourceService dataSourceService;

    /**
     * 为一张表的列填充 sampleValues / isUnique。非 JDBC 数据源（无法安全采样）直接跳过。
     */
    public void profile(DomainTable table, TableSchema schema) {
        if (table == null || schema == null || schema.getColumns() == null || schema.getColumns().isEmpty()) {
            return;
        }
        DataSource ds = dataSourceService.getById(table.getDatasourceId());
        if (ds == null || ds.getType() != DataSource.ConnectorType.jdbc) {
            return;
        }

        List<TableSchema.ColumnSchema> targets = new ArrayList<>();
        for (TableSchema.ColumnSchema col : schema.getColumns()) {
            if (col.getName() == null || col.getName().isBlank()) {
                continue;
            }
            // 大对象列按 ColumnSchema.lob 标记跳过（col.type 已被归一化成 integer/decimal/.../string，
            // 无法再从中判断 BLOB/CLOB/LONGTEXT）；日期时间列仍按归一化类型名跳过。
            if (Boolean.TRUE.equals(col.getLob()) || isDateTimeType(col.getType())) {
                continue;
            }
            targets.add(col);
        }
        if (targets.isEmpty()) {
            return;
        }

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(MAX_WORKERS, targets.size()));
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (TableSchema.ColumnSchema col : targets) {
                futures.add(pool.submit(() -> profileColumn(table, col)));
            }
            for (Future<?> f : futures) {
                try {
                    f.get(COLUMN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // 单列超时/失败不阻断整表画像
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void profileColumn(DomainTable table, TableSchema.ColumnSchema col) {
        try {
            col.setSampleValues(dataSourceService.sampleColumnValues(
                    table.getDatasourceId(), table.getSchemaName(), table.getTableName(),
                    col.getName(), SAMPLE_LIMIT));
        } catch (Exception e) {
            col.setSampleValues(List.of());
        }
        // 唯一性校验是全表 COUNT(*) + COUNT(DISTINCT col) 全扫描，代价高；只对具备 FK 候选命名形态的列计算
        // （这些列才是 join 目标/未声明 FK 推断会用到的），其余列唯一性对关系发现无意义，跳过以免大表成片全扫描。
        if (isIdLike(col.getName())) {
            try {
                col.setIsUnique(dataSourceService.isColumnUnique(
                        table.getDatasourceId(), table.getSchemaName(), table.getTableName(),
                        col.getName()));
            } catch (Exception e) {
                col.setIsUnique(null);
            }
        }
    }

    /** 是否具备 FK 候选命名形态（id / *_id / *_key / *_code / *_no / *_uuid / *_guid / *_ref 及其 camelCase）。 */
    private boolean isIdLike(String name) {
        if (name == null) {
            return false;
        }
        String n = name.toLowerCase();
        if (n.equals("id") || n.equals("uuid") || n.equals("guid")) {
            return true;
        }
        for (String suffix : new String[]{"_id", "_key", "_code", "_no", "_fk", "_uuid", "_guid", "_ref"}) {
            if (n.endsWith(suffix)) {
                return true;
            }
        }
        for (String suffix : new String[]{"id", "key", "code", "no", "fk", "uuid", "guid", "ref"}) {
            if (n.endsWith(suffix) && n.length() > suffix.length()) {
                char prev = n.charAt(n.length() - suffix.length() - 1);
                if (Character.isLowerCase(prev) || Character.isDigit(prev)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isDateTimeType(String type) {
        if (type == null) {
            return false;
        }
        String t = type.toLowerCase();
        return t.contains("date") || t.contains("time") || t.contains("timestamp")
                || t.contains("interval");
    }
}
