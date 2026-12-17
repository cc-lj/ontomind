package com.ontomind.connector.service;

import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.model.PkOverride;
import com.ontomind.connector.model.TableSchema;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 数据源服务接口
 */
public interface DataSourceService {

    DataSource create(DataSource dataSource);

    DataSource getById(String id);

    List<DataSource> list(String tenantId, String type);

    /**
     * 分页查询数据源列表
     * @param tenantId 租户ID
     * @param type 数据源类型（可选）
     * @param pageable 分页参数
     * @return 分页数据
     */
    Page<DataSource> list(String tenantId, String type, Pageable pageable);

    DataSource update(String id, DataSource dataSource);

    void delete(String id);

    ConnectionTestResult testConnection(String id);

    List<TableSchema> discoverTables(String id);

    /**
     * 轻量表摘要发现：返回表名/列数/主外键/注释，不含完整列定义。
     * 用于大数据源（如 8 万张表的 Oracle）的表列表分页展示，避免整库物化全列造成 OOM。
     */
    List<TableSchema> discoverTableSummaries(String id);

    /**
     * 轻量表摘要分页查询：在 {@link #discoverTableSummaries(String)} 缓存结果上做关键字过滤 + 分页，
     * 返回表名/列数/主外键/注释（不含列定义），供表列表分页展示，避免整库物化全列 OOM。
     */
    Page<TableSchema> discoverTableSummaries(String id, int page, int size, String keyword);

    TableSchema getTableSchema(String id, String schema, String tableName);

    /**
     * 列出数据源全部手工主键覆盖。
     */
    List<PkOverride> listPkOverrides(String id);

    /**
     * 保存/更新某张表的手工主键覆盖（多列即复合键；空列表视为清除）。
     * 保存前校验覆盖列均存在于表结构，否则抛出业务异常。
     */
    PkOverride savePkOverride(String id, String schema, String tableName, List<String> pkColumns);

    /**
     * 清除某张表的手工主键覆盖，恢复自动识别。
     */
    void deletePkOverride(String id, String schema, String tableName);

    record ConnectionTestResult(boolean connected, long latencyMs, String message) {}

    record TableDataResult(List<Map<String, Object>> rows, int total, List<String> columns) {}

    record KeysetDataResult(List<Map<String, Object>> rows, Object lastPkValue, boolean hasMore,
            List<String> columns, boolean incrementalFilterApplied) {}

    TableDataResult queryTableData(String id, String schema, String tableName, int page, int size, boolean count);

    KeysetDataResult queryTableDataKeyset(String id, String schema, String tableName, Object lastPkValue, int limit,
            String updatedSince, String columnPatterns);

    /**
     * 无主键表单次流式读取：fetch-size 分批逐行回调，不 ORDER BY / 不 LIMIT / 不 OFFSET，
     * 避免 OFFSET 分页每页全表排序导致的 O(n²)。返回 long[2] = {行数, 是否应用时间增量过滤(1/0)}。
     * 回调抛出的 RuntimeException（如 CSV 写盘 IOException 包装）会向上传播；驱动不支持 setFetchSize 时自动降级为整表缓冲。
     */
    long[] streamTableData(String id, String schema, String tableName, String updatedSince, String columnPatterns,
            Set<String> projectColumns, java.util.function.Consumer<Map<String, Object>> rowConsumer);

    /**
     * 有主键表单连接 keyset 流式读取：整表只开一个连接，内部按 batchSize 逐批 keyset 分页并逐行回调，
     * 避免每批新建裸连接（DriverManager.getConnection）带来的连接/认证/查询重规划开销。
     * 返回 long[2] = {行数, 是否应用时间增量过滤(1/0)}。无主键表应走 {@link #streamTableData}，此处遇无主键兜底降级。
     */
    long[] streamTableDataKeyset(String id, String schema, String tableName, String updatedSince,
            String columnPatterns, Set<String> projectColumns, int batchSize,
            java.util.function.Consumer<Map<String, Object>> rowConsumer);

    KeysetDataResult queryWithCustomSql(String id, String sql);

    /**
     * 通过自定义 SQL 执行增改删查与结构变更（SELECT / INSERT / UPDATE / DELETE / DDL，单条），SELECT 全量返回。
     * <p>等价于 {@link #executeCustomSql(String, String, int, int)} 传 page&lt;0（不分页），供全量查询调用方复用。</p>
     */
    SqlQueryResult executeCustomSql(String id, String sql);

    /**
     * 通过自定义 SQL 执行增改删查与结构变更（SELECT / INSERT / UPDATE / DELETE / DDL，单条）。
     * <p>SELECT 且 page≥0 且 pageSize&gt;0 时走后端分页：把用户 SQL 包成外层子查询，按 {@code LIMIT/OFFSET}
     * （Oracle/达梦用 ROWNUM 双层子查询）只取当前页，并用 COUNT(*) 返回总数，避免大结果集一次性物化到内存；
     * 否则（非 SELECT 或 page&lt;0）走全量/写路径。INSERT/UPDATE/DELETE 走 {@code executeUpdate} 返回影响行数；
     * DDL（CREATE/DROP/ALTER/TRUNCATE/RENAME）无行数语义，仅返回成功。{@code kind} 标明语句类型，
     * 前端据此决定展示结果表 / 「影响 N 行」 / 「执行成功」。</p>
     */
    SqlQueryResult executeCustomSql(String id, String sql, int page, int pageSize);

    /**
     * 自定义 SQL 执行结果：查询返回 rows/columns，DML 返回 affectedRows，DDL 两者皆空。
     * {@code kind} 取值 SELECT / INSERT / UPDATE / DELETE / DDL；{@code total} 为 SELECT 分页时的总数
     * （全量查询或 COUNT 失败时为 null）；{@code hasMore} 为 SELECT 分页时「是否还有下一页」
     * （COUNT 失败降级时前端据此继续翻页，全量查询为 null）。
     */
    record SqlQueryResult(List<Map<String, Object>> rows, List<String> columns, Integer affectedRows, String kind,
            Integer total, Boolean hasMore) {}

    /**
     * 通过自定义 SQL 流式查询数据：逐行写 NDJSON 到输出流，不把整张结果集缓冲进内存。
     * 供 Notebook 脚本替代一次性 SELECT 大结果集（避免服务端全量缓冲导致请求长时间无响应）。
     * 仅允许 SELECT；慢查询由 applyStatementHints 的 setQueryTimeout 兜底。
     */
    void streamWithCustomSql(String id, String sql, java.io.OutputStream outputStream);

    /**
     * 返回表的有效主键列名列表（来自 JDBC 元数据 {@code getPrimaryKeys}，无主键返回空列表）。
     * 供实例化在 keyset 分页与流式全表扫描之间选路：selectedTables 里的配置主键可能过期/缺失，
     * 若仍按配置非空走 keyset，queryTableDataKeyset 会退化成 OFFSET 分页每页全表排序 O(n²)。
     * 失败（非 JDBC / 元数据异常）回退空列表。
     */
    List<String> getPrimaryKeyColumns(String id, String schema, String tableName);

    /**
     * 判断某列在表中是否唯一（COUNT(*) == COUNT(DISTINCT col)）。
     * 用于 Step2 多对多探测：目标匹配列唯一则 1:1/1:N/N:1 均合法，非唯一才提示多对多风险。
     * 查询失败或非 JDBC 数据源时 fail-open 返回 true（不误伤合法映射）。
     */
    boolean isColumnUnique(String id, String schema, String tableName, String column);

    /**
     * 判断多列组合在表中是否唯一（GROUP BY 多列 + HAVING COUNT(*) &gt; 1 无结果）。
     * 用于 Step2 复合主键目标表的多对多探测：复合主键的任一单列不唯一，须按整组列判定。
     * 列数 &lt; 2、查询失败或非 JDBC 数据源时 fail-open 返回 true（不误伤合法映射）。
     */
    boolean isColumnGroupUnique(String id, String schema, String tableName, List<String> columns);

    /**
     * 采样某列的 DISTINCT 值（上限 limit 条），用于关系发现的语义判断与 join 验证。
     * 采样失败或非 JDBC 数据源时返回空列表（fail-open，不阻断发现流程）。
     */
    List<String> sampleColumnValues(String id, String schema, String tableName, String column, int limit);

    /**
     * 随机采样某列的去重值（上限 limit 条），dbType 感知随机序（mysql/doris/starrocks/oceanbase(MySQL)=RAND()、postgres=RANDOM()、oracle/dameng/oceanbase-oracle=DBMS_RANDOM.VALUE），
     * 用于值域精确复核时让源列样本比「顺序前 N 行」更有代表性（消除顺序采样的偏斜）。
     * 采样失败或非 JDBC 数据源时返回空列表（fail-open，不阻断发现流程）。
     */
    List<String> sampleColumnValuesRandom(String id, String schema, String tableName, String column, int limit);

    /**
     * 统计给定值集合中有多少个实际存在于目标列（SELECT COUNT(DISTINCT col) WHERE col IN (...)）。
     * 用于 join 验证：FK 源列样本值在目标列中命中越多，越可信。失败返回 0。
     */
    int countMatchingValues(String id, String schema, String tableName, String column, List<String> values);
}
