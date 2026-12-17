package com.ontomind.connector.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.response.Result;
import com.ontomind.common.util.SqlStatementGuard;
import com.ontomind.mdp.MdpCatalogNotifier;
import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.model.PkOverride;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.connector.service.DataSourceService.KeysetDataResult;
import com.ontomind.connector.service.DataSourceService.TableDataResult;
import com.ontomind.iam.DatasourceGuard;
import com.ontomind.iam.SparqlGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 数据源管理控制器
 */
@Tag(name = "数据源管理", description = "数据连接器注册与管理")
@RestController
@RequestMapping("/api/v1/datasources")
@RequiredArgsConstructor
public class DataSourceController {

    private final DataSourceService dataSourceService;
    private final MdpCatalogNotifier mdpCatalogNotifier;
    private final ObjectMapper objectMapper;
    private final SparqlGuard sparqlGuard;
    private final DatasourceGuard datasourceGuard;

    @Operation(summary = "注册新数据源")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    public Result<DataSource> create(@Valid @RequestBody DataSource dataSource) {
        DataSource result = dataSourceService.create(dataSource);
        mdpCatalogNotifier.notifyRefresh("DataSourceController.create");
        return Result.success(maskSecrets(result));
    }

    @Operation(summary = "获取数据源列表")
    @GetMapping
    public Result<List<DataSource>> list(
            @RequestParam(defaultValue = "default") String tenantId,
            @RequestParam(required = false) String type,
            @RequestParam(required = false, defaultValue = "0") int page,
            @RequestParam(required = false, defaultValue = "1000") int size) {
        // IAM：数据源元数据列表按租户级 READ 鉴权，堵住「跨租户枚举数据源名/类型」的元数据泄露。
        // 密码已在 maskSecrets 脱敏，但数据源名/类型本身也应租户隔离。
        sparqlGuard.checkRead(tenantId);
        Pageable pageable = Pageable.unpaged();
        if (page >= 0 && size > 0) {
            pageable = PageRequest.of(page, size);
        }
        Page<DataSource> dataPage = dataSourceService.list(tenantId, type, pageable);
        List<DataSource> content = dataPage.getContent().stream().map(this::maskSecrets).toList();
        // 会话级数据源收口：范围化 token（智能体代码执行直连 REST）只返回白名单内的数据源，
        // 避免 LLM 拉全量清单把无关库塞进上下文 / 枚举未勾选库的元数据。
        Set<String> scope = datasourceGuard.resolveDatasourceScope();
        if (scope != null) {
            content = content.stream().filter(d -> scope.contains(d.getId())).toList();
        }
        return Result.success(content);
    }

    @Operation(summary = "获取数据源详情")
    @GetMapping("/{id}")
    public Result<DataSource> getById(@PathVariable String id) {
        return Result.success(maskSecrets(dataSourceService.getById(id)));
    }

    @Operation(summary = "获取当前用户对数据源的读写权限（供前端按只读收窄 SQL 执行窗口）")
    @GetMapping("/{id}/permissions")
    public Result<Map<String, Boolean>> getPermissions(@PathVariable String id) {
        DataSource ds = dataSourceService.getById(id);
        return Result.success(Map.of(
                "canRead", sparqlGuard.canRead(ds.getTenantId()),
                "canWrite", sparqlGuard.canWrite(ds.getTenantId())));
    }

    @Operation(summary = "获取数据源连接配置（含真实密码，供 Notebook %%osql 内部直连）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @GetMapping("/{id}/connection-config")
    public Result<DataSource> getConnectionConfig(@PathVariable String id) {
        // 不脱敏：Notebook 需真实密码拼 SQLAlchemy 连接串直连数据库。
        // 与 /model-providers（供 Agent 取真实 apiKey）、/mcp/servers/enabled（供 Agent 取真实 headers）同约定。
        return Result.success(dataSourceService.getById(id));
    }

    @Operation(summary = "更新数据源")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    public Result<DataSource> update(@PathVariable String id, @RequestBody DataSource dataSource) {
        DataSource result = dataSourceService.update(id, dataSource);
        mdpCatalogNotifier.notifyRefresh("DataSourceController.update");
        return Result.success(maskSecrets(result));
    }

    @Operation(summary = "删除数据源")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        dataSourceService.delete(id);
        mdpCatalogNotifier.notifyRefresh("DataSourceController.delete");
        return Result.success(null);
    }

    @Operation(summary = "批量删除数据源")
    @PostMapping("/batch-delete")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public Result<Void> batchDelete(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的数据源");
        }
        for (String id : ids) {
            dataSourceService.delete(id);
        }
        mdpCatalogNotifier.notifyRefresh("DataSourceController.batchDelete");
        return Result.success(null);
    }

    @Operation(summary = "测试数据源连接")
    @PostMapping("/{id}/test-connection")
    public Result<DataSourceService.ConnectionTestResult> testConnection(@PathVariable String id) {
        return Result.success(dataSourceService.testConnection(id));
    }

    @Operation(summary = "获取数据源中的表列表")
    @GetMapping("/{id}/tables")
    public Result<List<TableSchema>> listTables(@PathVariable String id) {
        DataSource ds = dataSourceService.getById(id);
        sparqlGuard.checkRead(ds.getTenantId());
        return Result.success(filterVisibleTables(id, dataSourceService.discoverTables(id)));
    }

    @Operation(summary = "获取数据源表摘要（轻量分页，不含列定义）")
    @GetMapping("/{id}/tables/summary")
    public Result<Map<String, Object>> listTableSummaries(
            @PathVariable String id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "100") int size,
            @RequestParam(required = false) String keyword) {
        DataSource ds = dataSourceService.getById(id);
        sparqlGuard.checkRead(ds.getTenantId());
        Page<TableSchema> dataPage = dataSourceService.discoverTableSummaries(id, page, size, keyword);
        List<TableSchema> content = filterVisibleTables(id, dataPage.getContent());
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("content", content);
        result.put("totalElements", dataPage.getTotalElements());
        result.put("totalPages", dataPage.getTotalPages());
        result.put("number", dataPage.getNumber());
        result.put("size", dataPage.getSize());
        return Result.success(result);
    }

    @Operation(summary = "获取数据源全部表摘要（轻量，不含列定义，供后台富化描述/主键/外键）")
    @GetMapping("/{id}/tables/summary-all")
    public Result<List<TableSchema>> listAllTableSummaries(@PathVariable String id) {
        DataSource ds = dataSourceService.getById(id);
        sparqlGuard.checkRead(ds.getTenantId());
        return Result.success(filterVisibleTables(id, dataSourceService.discoverTableSummaries(id)));
    }

    @Operation(summary = "自动发现数据源中的所有表")
    @GetMapping("/{id}/discover-tables")
    public Result<List<TableSchema>> discoverTables(@PathVariable String id) {
        DataSource ds = dataSourceService.getById(id);
        sparqlGuard.checkRead(ds.getTenantId());
        return Result.success(filterVisibleTables(id, dataSourceService.discoverTables(id)));
    }

    @Operation(summary = "获取指定表的详细 Schema")
    @GetMapping("/{id}/tables/{tableName}/schema")
    public Result<TableSchema> getTableSchema(
            @PathVariable String id,
            @PathVariable String tableName,
            @RequestParam(required = false) String schema) {
        DataSource ds = dataSourceService.getById(id);
        sparqlGuard.checkRead(ds.getTenantId());
        datasourceGuard.checkTableRead(id, tableName);
        return Result.success(dataSourceService.getTableSchema(id, schema, tableName));
    }

    @Operation(summary = "获取数据源手工主键覆盖列表")
    @GetMapping("/{id}/pk-overrides")
    public Result<List<PkOverride>> listPkOverrides(@PathVariable String id) {
        return Result.success(dataSourceService.listPkOverrides(id));
    }

    @Operation(summary = "保存某表的手工主键覆盖（多列即复合键，空数组=清除）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/pk-overrides/{tableName}")
    public Result<PkOverride> savePkOverride(
            @PathVariable String id,
            @PathVariable String tableName,
            @RequestParam(required = false) String schema,
            @RequestBody List<String> pkColumns) {
        return Result.success(dataSourceService.savePkOverride(id, schema, tableName, pkColumns));
    }

    @Operation(summary = "清除某表的手工主键覆盖，恢复自动识别")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/pk-overrides/{tableName}")
    public Result<Void> deletePkOverride(
            @PathVariable String id,
            @PathVariable String tableName,
            @RequestParam(required = false) String schema) {
        dataSourceService.deletePkOverride(id, schema, tableName);
        return Result.success(null);
    }

    @Operation(summary = "查询表数据")
    @GetMapping("/{id}/tables/{tableName}/data")
    public Result<TableDataResult> queryTableData(
            @PathVariable String id,
            @PathVariable String tableName,
            @RequestParam(required = false) String schema,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "1000") int size,
            @RequestParam(defaultValue = "true") boolean count) {
        DataSource ds = dataSourceService.getById(id);
        sparqlGuard.checkRead(ds.getTenantId());
        datasourceGuard.checkTableRead(id, tableName);
        TableDataResult result = dataSourceService.queryTableData(id, schema, tableName, page, size, count);
        List<String> columns = datasourceGuard.redactColumns(id, tableName, result.rows(), result.columns());
        return Result.success(new TableDataResult(result.rows(), result.total(), columns));
    }

    @Operation(summary = "查询表全部数据（不分页，用于批量导出）")
    @GetMapping("/{id}/tables/{tableName}/all-data")
    public Result<TableDataResult> queryAllTableData(
            @PathVariable String id,
            @PathVariable String tableName,
            @RequestParam(required = false) String schema,
            @RequestParam(defaultValue = "10000") int maxRows) {
        DataSource ds = dataSourceService.getById(id);
        sparqlGuard.checkRead(ds.getTenantId());
        datasourceGuard.checkTableRead(id, tableName);
        TableDataResult result = dataSourceService.queryTableData(id, schema, tableName, 0, maxRows, true);
        List<String> columns = datasourceGuard.redactColumns(id, tableName, result.rows(), result.columns());
        return Result.success(new TableDataResult(result.rows(), result.total(), columns));
    }

    @Operation(summary = "Keyset分页查询表数据（高效大数据量表遍历）")
    @GetMapping("/{id}/tables/{tableName}/data-keyset")
    public Result<KeysetDataResult> queryTableDataKeyset(
            @PathVariable String id,
            @PathVariable String tableName,
            @RequestParam(required = false) String schema,
            @RequestParam(defaultValue = "") String lastPkValue,
            @RequestParam(defaultValue = "10000") int limit,
            @RequestParam(defaultValue = "") String updatedSince,
            @RequestParam(defaultValue = "") String columnPatterns) {
        DataSource ds = dataSourceService.getById(id);
        sparqlGuard.checkRead(ds.getTenantId());
        datasourceGuard.checkTableRead(id, tableName);
        KeysetDataResult result = dataSourceService.queryTableDataKeyset(id, schema, tableName, lastPkValue, limit, updatedSince, columnPatterns);
        List<String> columns = datasourceGuard.redactColumns(id, tableName, result.rows(), result.columns());
        return Result.success(new KeysetDataResult(result.rows(), result.lastPkValue(), result.hasMore(), columns, result.incrementalFilterApplied()));
    }

    @Operation(summary = "通过自定义SQL查询数据（仅允许SELECT语句）")
    @PostMapping("/{id}/query-sql")
    public Result<KeysetDataResult> queryWithCustomSql(
            @PathVariable String id,
            @RequestBody Map<String, String> body) {
        String sql = body.get("sql");
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("SQL语句不能为空");
        }
        DataSource ds = dataSourceService.getById(id);
        // IAM：关系型数据源查询按租户级 READ 鉴权（堵 agent 代码执行直连 / 租户隔离）
        sparqlGuard.checkRead(ds.getTenantId());
        // IAM：表级 + 列级数据策略（fail-closed）
        datasourceGuard.checkQuerySql(id, sql);
        return Result.success(dataSourceService.queryWithCustomSql(id, sql));
    }

    @Operation(summary = "通过自定义SQL执行增改删查与结构变更（SELECT/INSERT/UPDATE/DELETE/DDL，单条）")
    @PostMapping("/{id}/execute-sql")
    public Result<DataSourceService.SqlQueryResult> executeWithCustomSql(
            @PathVariable String id,
            @RequestBody Map<String, String> body) {
        String sql = body.get("sql");
        // 白名单校验：仅单条 DML + DDL（非法在鉴权前即拒绝，避免越权探测）
        SqlStatementGuard.Kind kind = SqlStatementGuard.classify(sql);
        DataSource ds = dataSourceService.getById(id);
        if (SqlStatementGuard.isRead(kind)) {
            // 读语句：租户级 READ + 表/列级数据策略（与 /query-sql 同口径）
            sparqlGuard.checkRead(ds.getTenantId());
            datasourceGuard.checkQuerySql(id, sql);
        } else {
            // 写语句（DML 写 / DDL）：租户级 WRITE（表/列级写策略待 IAM 后续扩展）
            sparqlGuard.checkWrite(ds.getTenantId());
        }
        // 可选分页参数（仅 SELECT 生效）：page 从 0 起、pageSize 为每页行数；缺省不分页（全量返回）
        int page = parseInt(body.get("page"), -1);
        int pageSize = parseInt(body.get("pageSize"), 0);
        return Result.success(dataSourceService.executeCustomSql(id, sql, page, pageSize));
    }

    @Operation(summary = "通过自定义SQL流式查询数据（NDJSON逐行返回，避免大结果集全量缓冲）")
    @PostMapping(value = "/{id}/query-sql-stream", produces = "application/x-ndjson")
    public ResponseEntity<StreamingResponseBody> streamWithCustomSql(
            @PathVariable String id,
            @RequestBody Map<String, String> body) {
        String sql = body.get("sql");
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("SQL语句不能为空");
        }
        // 仅允许 SELECT：提前校验，保证非法 SQL 在流式响应开始前就以 JSON 错误返回
        String trimmed = sql.trim().toUpperCase();
        if (!trimmed.startsWith("SELECT") || trimmed.contains(";DROP") || trimmed.contains(";DELETE")
                || trimmed.contains(";INSERT") || trimmed.contains(";UPDATE") || trimmed.contains(";ALTER")) {
            throw new BusinessException("仅允许SELECT查询语句，禁止修改操作");
        }
        // 提前校验数据源存在且为 JDBC，保证非法请求在流式响应开始前就以 JSON 错误返回
        DataSource ds = dataSourceService.getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("只有JDBC数据源支持自定义SQL查询");
        }
        // IAM：关系型数据源查询按租户级 READ 鉴权
        sparqlGuard.checkRead(ds.getTenantId());
        // IAM：表级 + 列级数据策略（fail-closed）
        datasourceGuard.checkQuerySql(id, sql);
        StreamingResponseBody stream = out -> dataSourceService.streamWithCustomSql(id, sql, out);
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("application/x-ndjson"))
                .body(stream);
    }

    /**
     * 表名列表按表级数据策略（DENY/ALLOW）过滤；无表级限制时原样返回。
     * <p>与 /query-sql 的 {@code checkQuerySql} 同口径，堵住「表列表/表浏览接口绕过 IAM」的越权读。</p>
     */
    private List<TableSchema> filterVisibleTables(String datasourceId, List<TableSchema> tables) {
        if (tables == null || tables.isEmpty()) {
            return tables;
        }
        List<String> visible = datasourceGuard.filterVisibleTables(datasourceId,
                tables.stream().map(TableSchema::getTableName).toList());
        if (visible == null) {
            return tables;
        }
        Set<String> set = new HashSet<>(visible);
        return tables.stream().filter(t -> set.contains(t.getTableName())).toList();
    }

    /**
     * 回显脱敏：把 configJson 里的连接密码置空，仅用 hasPassword 标记“已配置密码”，
     * 避免列表/详情把明文密码返回给前端（安全规范要求密码不可回显）。
     * 内部连接（测试/表发现/查询）走 service.getById 拿真实密码，不受影响。
     */
    private DataSource maskSecrets(DataSource ds) {
        if (ds == null || ds.getConfigJson() == null || ds.getConfigJson().isBlank()) {
            return ds;
        }
        try {
            JsonNode root = objectMapper.readTree(ds.getConfigJson());
            if (root instanceof ObjectNode node) {
                if (node.hasNonNull("password")) {
                    ds.setHasPassword(!node.get("password").asText().isEmpty());
                    node.put("password", "");
                }
                ds.setConfigJson(objectMapper.writeValueAsString(node));
            }
        } catch (Exception e) {
            // configJson 不是合法 JSON（如加密残留/手工写入异常），整体置空以防泄漏
            ds.setConfigJson("");
        }
        return ds;
    }

    /** 解析请求体中的可选整数参数（body 为 Map&lt;String,String&gt;），缺失/非法返回默认值。 */
    private static int parseInt(String raw, int def) {
        if (raw == null || raw.isBlank()) {
            return def;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
