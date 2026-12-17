package com.ontomind.connector.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.common.util.CsvCharsetDetector;
import com.ontomind.common.util.DbTypeUtil;
import com.ontomind.common.util.ExcelStreamReader;
import com.ontomind.connector.model.DataImportJob;
import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.model.FileUpload;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.repository.DataImportJobRepository;
import com.ontomind.connector.repository.DataSourceRepository;
import com.ontomind.connector.repository.FileUploadRepository;
import com.ontomind.connector.service.DataImportService;
import com.ontomind.connector.service.DataImportService.ExistingTableInfo;
import com.ontomind.connector.service.DataImportService.ImportPreviewResult;
import com.ontomind.connector.service.FileUploadService;
import com.ontomind.connector.storage.StorageStrategy;
import com.ontomind.connector.storage.StorageStrategyFactory;
import com.ontomind.mdp.MdpCatalogNotifier;
import com.ontomind.systemconfig.service.SystemConfigService;
import com.ontomind.virtualtable.model.VirtualTable;
import com.ontomind.virtualtable.repository.VirtualTableRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 数据导入服务实现（Excel/CSV → fd schema 物理表）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataImportServiceImpl implements DataImportService {

    private static final String IMPORTED_SCHEMA = "imported";
    private static final int DEFAULT_BATCH_SIZE = 1000;
    private static final int MAX_COLUMNS_TO_ANALYZE = 200;

    private final DataImportJobRepository importJobRepository;
    private final FileUploadRepository fileUploadRepository;
    private final DataSourceRepository dataSourceRepository;
    private final FileUploadService fileUploadService;
    private final DataSourceServiceImpl dataSourceServiceImpl;
    private final VirtualTableRepository virtualTableRepository;
    private final StorageStrategyFactory storageStrategyFactory;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final SystemConfigService systemConfigService;

    /** 安全表名校验正则：仅允许 schema.table 或 table，字母数字下划线组成（允许数字开头），防 SQL 注入 */
    private static final Pattern SAFE_TABLE_NAME = Pattern.compile(
            "^\\w+(\\.\\w+)?$");

    /**
     * 校验表名安全，防止 SQL 注入。
     * @throws BusinessException 表名包含非法字符时抛出
     */
    private String validateTableName(String tableName) {
        if (tableName == null || tableName.isBlank()) {
            throw new BusinessException("表名不能为空");
        }
        if (!SAFE_TABLE_NAME.matcher(tableName).matches()) {
            throw new BusinessException("无效的表名，仅允许字母、数字和下划线: " + tableName);
        }
        return tableName;
    }

    /**
     * 为 schema-qualified 表名添加双引号，支持数字开头的标识符。
     * "imported.12121abc" → "\"imported\".\"12121abc\""
     */
    private String quoteQualifiedName(String fullTableName) {
        String[] parts = fullTableName.split("\\.", 2);
        if (parts.length == 2) {
            return "\"" + parts[0] + "\".\"" + parts[1] + "\"";
        }
        return "\"" + parts[0] + "\"";
    }
    private final MdpCatalogNotifier mdpCatalogNotifier;
    private final ApplicationContext applicationContext;

    /** 取消标志：jobId → cancelled */
    private final ConcurrentHashMap<String, Boolean> cancelFlags = new ConcurrentHashMap<>();

    /** 进度回写节流：jobId → 最近一次已落库的进度桶（每 5% 一桶），避免逐批写元数据库 */
    private final ConcurrentHashMap<String, Integer> lastPersistedProgress = new ConcurrentHashMap<>();

    // ==================== 类型映射 ====================

    /**
     * 判断文件类型是否可导入
     */
    private boolean isImportableFileType(String fileType) {
        return "EXCEL".equalsIgnoreCase(fileType)
                || "CSV".equalsIgnoreCase(fileType)
                || "TEXT".equalsIgnoreCase(fileType);
    }

    private String mapToPostgresType(String platformType) {
        return switch (platformType) {
            case "string" -> "TEXT";
            case "integer" -> "BIGINT";
            case "float" -> "DOUBLE PRECISION";
            case "decimal" -> "NUMERIC(38,10)";
            case "boolean" -> "BOOLEAN";
            case "date" -> "DATE";
            case "datetime" -> "TIMESTAMP";
            default -> "TEXT";
        };
    }

    /**
     * 平台类型 → Doris 物理类型。
     * 注意：Doris 不支持 PostgreSQL 的 TEXT/TIMESTAMP/DOUBLE PRECISION，需单独映射；
     * string 用 VARCHAR(65533) 而非 STRING，因为 STRING 不能作为键列（DUPLICATE KEY/HASH 分布需要键列）。
     */
    private String mapToDorisType(String platformType) {
        return switch (platformType) {
            case "string" -> "VARCHAR(65533)";
            case "integer" -> "BIGINT";
            case "float" -> "DOUBLE";
            case "decimal" -> "DECIMAL(38,10)";
            case "boolean" -> "BOOLEAN";
            case "date" -> "DATE";
            case "datetime" -> "DATETIME";
            default -> "VARCHAR(65533)";
        };
    }

    /**
     * 平台类型 → StarRocks 物理类型。
     * 与 Doris 同属 MySQL 协议 OLAP 引擎：不支持 TEXT/DOUBLE PRECISION，string 用 VARCHAR(65533)
     * （可作键列），时间用 DATETIME。
     */
    private String mapToStarRocksType(String platformType) {
        return mapToDorisType(platformType);
    }

    /**
     * 平台类型 → OceanBase MySQL 兼容模式物理类型。
     * 兼容 MySQL 类型体系：string 用 TEXT、datetime 用 DATETIME、boolean 用 BOOLEAN。
     */
    private String mapToOceanBaseMysqlType(String platformType) {
        return switch (platformType) {
            case "string" -> "TEXT";
            case "integer" -> "BIGINT";
            case "float" -> "DOUBLE";
            case "decimal" -> "DECIMAL(38,10)";
            case "boolean" -> "BOOLEAN";
            case "date" -> "DATE";
            case "datetime" -> "DATETIME";
            default -> "TEXT";
        };
    }

    /**
     * 平台类型 → Hive 物理类型。
     * Hive 不支持 PostgreSQL 的 TEXT/DOUBLE PRECISION，string 用 STRING、float 用 DOUBLE。
     */
    private String mapToHiveType(String platformType) {
        return switch (platformType) {
            case "string" -> "STRING";
            case "integer" -> "BIGINT";
            case "float" -> "DOUBLE";
            case "decimal" -> "DECIMAL(38,10)";
            case "boolean" -> "BOOLEAN";
            case "date" -> "DATE";
            case "datetime" -> "TIMESTAMP";
            default -> "STRING";
        };
    }

    /**
     * 平台类型 → ClickHouse 物理类型。
     */
    private String mapToClickHouseType(String platformType) {
        return switch (platformType) {
            case "string" -> "String";
            case "integer" -> "Int64";
            case "float" -> "Float64";
            case "decimal" -> "Decimal(38,10)";
            case "boolean" -> "Boolean";
            case "date" -> "Date";
            case "datetime" -> "DateTime";
            default -> "String";
        };
    }

    /**
     * 平台类型 → Oracle / 达梦 DM 物理类型。
     * 注意：Oracle 19c/21c 与达梦 DM 均无 BOOLEAN 列类型，boolean 用 NUMBER(1) 表示；
     * string 用 VARCHAR2(4000)（超过 4000 字节需改用 CLOB，导入场景按常规长度处理）。
     */
    private String mapToOracleType(String platformType) {
        return switch (platformType) {
            case "string" -> "VARCHAR2(4000)";
            case "integer" -> "NUMBER(19)";
            case "float" -> "BINARY_DOUBLE";
            case "decimal" -> "NUMBER(38,10)";
            case "boolean" -> "NUMBER(1)";
            case "date" -> "DATE";
            case "datetime" -> "TIMESTAMP";
            default -> "VARCHAR2(4000)";
        };
    }

    /**
     * 根据用户配置覆盖列类型
     */
    private String resolveColumnType(String columnName, String inferredType, String configJson) {
        if (configJson == null || configJson.isEmpty()) {
            return mapToPostgresType(inferredType);
        }
        try {
            JsonNode config = objectMapper.readTree(configJson);
            JsonNode overrides = config.get("typeOverrides");
            if (overrides != null && overrides.has(columnName)) {
                String overrideType = overrides.get(columnName).asText();
                // 验证是否是合法的 PostgreSQL 类型
                if (isValidPostgresType(overrideType)) {
                    return overrideType;
                }
                log.warn("无效的列类型覆盖 '{}' for column '{}', 使用推断类型", overrideType, columnName);
            }
        } catch (Exception e) {
            log.warn("解析 configJson 失败: {}", e.getMessage());
        }
        return mapToPostgresType(inferredType);
    }

    private boolean isValidPostgresType(String type) {
        String upper = type.toUpperCase();
        return Set.of("TEXT", "VARCHAR", "CHAR", "BIGINT", "INTEGER", "SMALLINT",
                "DOUBLE PRECISION", "REAL", "NUMERIC", "DECIMAL", "BOOLEAN",
                "DATE", "TIMESTAMP", "TIMESTAMPTZ").contains(upper)
                || upper.startsWith("VARCHAR(")
                || upper.startsWith("NUMERIC(");
    }

    /**
     * 将 PostgreSQL 类型反向映射为平台类型，用于值转换时确定正确的转换策略。
     */
    private String pgTypeToPlatformType(String pgType) {
        if (pgType == null) return "string";
        String upper = pgType.toUpperCase();
        if (upper.startsWith("VARCHAR") || upper.equals("TEXT") || upper.equals("CHAR")) return "string";
        if (upper.equals("BIGINT") || upper.equals("INTEGER") || upper.equals("SMALLINT")) return "integer";
        if (upper.equals("DOUBLE PRECISION") || upper.equals("REAL")) return "float";
        if (upper.startsWith("NUMERIC") || upper.startsWith("DECIMAL")) return "decimal";
        if (upper.equals("BOOLEAN")) return "boolean";
        if (upper.equals("DATE")) return "date";
        if (upper.equals("TIMESTAMP") || upper.equals("TIMESTAMPTZ")) return "datetime";
        return "string";
    }

    /**
     * 解析列的有效平台类型，优先考虑用户在 configJson 中的类型覆盖设置。
     * 这样可以确保 value conversion 和 DDL 使用一致的类型。
     */
    private String resolveEffectivePlatformType(TableSchema.ColumnSchema col, String configJson) {
        String inferredType = col.getType() != null ? col.getType() : "string";
        String resolvedPgType = resolveColumnType(col.getName(), inferredType, configJson);
        return pgTypeToPlatformType(resolvedPgType);
    }

    /**
     * 一次性解析所有列的有效平台类型。列类型在整个导入过程中保持不变，
     * 逐单元格调用 resolveEffectivePlatformType 会对同一份 configJson 反复做
     * JSON 反序列化，是大量行导入时的主要 CPU 浪费点，故在此预计算一次。
     */
    private String[] resolvePlatformTypes(TableSchema schema, String configJson) {
        List<TableSchema.ColumnSchema> cols = schema.getColumns();
        String[] types = new String[cols.size()];
        for (int i = 0; i < cols.size(); i++) {
            types[i] = resolveEffectivePlatformType(cols.get(i), configJson);
        }
        return types;
    }

    // ==================== 列名清理 ====================

    /**
     * 清理列名，使其符合 PostgreSQL 标识符规范
     */
    private String sanitizeColumnName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "column";
        }
        // 替换非字母数字和中文为下划线
        String sanitized = name.trim()
                .replaceAll("[^\\w\\u4e00-\\u9fff]", "_")
                .replaceAll("_+", "_")
                .replaceAll("^_|_$", "");
        if (sanitized.isEmpty()) {
            return "column";
        }
        // PostgreSQL 列名小写
        return sanitized.toLowerCase();
    }

    /**
     * 清理并去重列名列表
     */
    private List<String> sanitizeColumnNames(List<TableSchema.ColumnSchema> columns) {
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (TableSchema.ColumnSchema col : columns) {
            String base = sanitizeColumnName(col.getName());
            String unique = base;
            int suffix = 1;
            while (seen.contains(unique)) {
                unique = base + "_" + suffix;
                suffix++;
            }
            seen.add(unique);
            result.add(unique);
        }
        return result;
    }

    // ==================== 值转换 ====================

    /**
     * 将单元格字符串值转换为目标 Java 类型（用于 PreparedStatement）
     *
     * 重要：对于非 string 类型，转换失败时返回 null 而非原始字符串，
     * 避免因类型推断不准确（如前100行全为整数但后续行出现小数）
     * 导致将字符串插入 BIGINT 等数值列而引发数据库错误。
     */
    private Object convertValue(String value, String platformType) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        String trimmed = value.trim();

        return switch (platformType) {
            case "integer" -> {
                try {
                    yield Long.parseLong(trimmed);
                } catch (NumberFormatException e) {
                    // 尝试解析为浮点数——类型推断可能不准确（前N行全是整数，后面出现小数）
                    try {
                        double d = Double.parseDouble(trimmed);
                        if (d == Math.floor(d) && !Double.isInfinite(d)) {
                            log.debug("值 '{}' 为整数形式的浮点数，已转为 long", trimmed);
                            yield (long) d;
                        }
                        log.warn("值 '{}' 为小数但列类型被推断为 integer，已设为 null。" +
                                "建议在导入配置中手动将该列类型覆盖为 float/decimal 后重新导入", trimmed);
                        yield null;
                    } catch (NumberFormatException e2) {
                        log.warn("值 '{}' 无法转换为 integer，已设为 null", trimmed);
                        yield null;
                    }
                }
            }
            case "float" -> {
                try {
                    yield Double.parseDouble(trimmed);
                } catch (NumberFormatException e) {
                    log.warn("值 '{}' 无法转换为 float，已设为 null", trimmed);
                    yield null;
                }
            }
            case "decimal" -> {
                try {
                    yield new BigDecimal(trimmed);
                } catch (NumberFormatException e) {
                    log.warn("值 '{}' 无法转换为 decimal，已设为 null", trimmed);
                    yield null;
                }
            }
            case "boolean" -> {
                if (trimmed.equalsIgnoreCase("true") || trimmed.equalsIgnoreCase("yes") || trimmed.equals("1")) {
                    yield true;
                } else if (trimmed.equalsIgnoreCase("false") || trimmed.equalsIgnoreCase("no") || trimmed.equals("0")) {
                    yield false;
                }
                // 无法识别的布尔值，返回 null
                log.warn("值 '{}' 无法转换为 boolean，已设为 null", trimmed);
                yield null;
            }
            case "date" -> {
                // 去除时间部分（可能跟在空格或 T 之后），仅保留日期部分
                String datePart = trimmed;
                int spaceIdx = trimmed.indexOf(' ');
                int tIdx = trimmed.indexOf('T');
                if (spaceIdx > 0) {
                    datePart = trimmed.substring(0, spaceIdx);
                } else if (tIdx > 0) {
                    datePart = trimmed.substring(0, tIdx);
                }
                // 尝试多种日期格式：双位/单位 月日，-/ 分隔
                String[] datePatterns = {
                    "yyyy-MM-dd", "yyyy/MM/dd",
                    "yyyy-M-d",   "yyyy/M/d",
                    "yyyy-MM-d",  "yyyy/M/dd",
                    "yyyy-M-dd",  "yyyy/MM/d",
                };
                for (String pattern : datePatterns) {
                    try {
                        yield java.sql.Date.valueOf(LocalDate.parse(datePart,
                                DateTimeFormatter.ofPattern(pattern)));
                    } catch (DateTimeParseException ignored) { }
                }
                log.warn("值 '{}' 无法转换为 date，已设为 null", trimmed);
                yield null;
            }
            case "datetime" -> {
                // 尝试多种日期时间格式：双位/单位 月日时分秒，-/T/空格 分隔
                String[] dtPatterns = {
                    "yyyy-MM-dd HH:mm:ss",   "yyyy/MM/dd HH:mm:ss",
                    "yyyy-MM-dd'T'HH:mm:ss", "yyyy/MM/dd'T'HH:mm:ss",
                    "yyyy-M-d H:mm:ss",      "yyyy/M/d H:mm:ss",
                    "yyyy-M-d H:mm",         "yyyy/M/d H:mm",
                    "yyyy-M-d'T'H:mm:ss",    "yyyy/M/d'T'H:mm:ss",
                    "yyyy-M-d'T'H:mm",       "yyyy/M/d'T'H:mm",
                    "yyyy-MM-dd H:mm:ss",    "yyyy/MM/dd H:mm:ss",
                    "yyyy-MM-dd H:mm",       "yyyy/MM/dd H:mm",
                    "yyyy-M-d HH:mm:ss",     "yyyy/M/d HH:mm:ss",
                };
                for (String pattern : dtPatterns) {
                    try {
                        yield Timestamp.valueOf(LocalDateTime.parse(trimmed,
                                DateTimeFormatter.ofPattern(pattern)));
                    } catch (DateTimeParseException ignored) { }
                }
                // 尝试作为纯日期（无时间部分），附加 T00:00:00
                String[] dateOnlyPatterns = {
                    "yyyy-MM-dd", "yyyy/MM/dd", "yyyy-M-d", "yyyy/M/d",
                };
                for (String pattern : dateOnlyPatterns) {
                    try {
                        LocalDate ld = LocalDate.parse(trimmed,
                                DateTimeFormatter.ofPattern(pattern));
                        yield Timestamp.valueOf(ld.atStartOfDay());
                    } catch (DateTimeParseException ignored) { }
                }
                log.warn("值 '{}' 无法转换为 datetime，已设为 null", trimmed);
                yield null;
            }
            default -> trimmed; // string 类型直接返回
        };
    }

    // ==================== 公共 API ====================

    @Override
    public ImportPreviewResult previewImport(String fileUploadId, String sheetName, String configJson) {
        FileUpload fileUpload = getFileUpload(fileUploadId);
        if (!isImportableFileType(fileUpload.getFileType())) {
            throw new BusinessException("仅支持 Excel、CSV 和 TXT 文件导入数据库");
        }

        // 单次读取文件，同时得到 schema、样本数据与总行数。
        // 原先 testFileParse + previewFileContent + countFileRows 会对大文件各下载/解析一遍
        // （对象存储下要远程下载 3 遍、POI 解析 3 遍），是「结构预览」卡顿的主因。
        FileUploadService.FilePreviewResult preview = fileUploadService.parseFilePreview(fileUploadId, 20, configJson);

        TableSchema schema = preview.tableSchema();
        List<List<String>> sampleData = preview.sampleData();
        int totalRows = preview.totalRows();

        return new ImportPreviewResult(
                schema,
                sampleData,
                totalRows,
                schema.getColumns() != null ? schema.getColumns().size() : 0,
                sheetName != null ? sheetName : "Sheet1"
        );
    }

    @Override
    @Transactional
    public DataImportJob startImport(String fileUploadId, String datasourceId, String sheetName,
                                     String configJson, String targetTable, int totalRows) {
        DataImportJob job = createJob(fileUploadId, datasourceId, sheetName, configJson, targetTable, totalRows, true);
        // 异步执行导入（通过 ApplicationContext 获取代理以触发 @Async）
        applicationContext.getBean(DataImportServiceImpl.class).executeImport(job);
        return job;
    }

    @Override
    @Transactional
    public List<DataImportJob> startBatchImport(List<String> fileUploadIds, String datasourceId, String sheetName,
                                                String configJson, String targetTable, int totalRows) {
        if (fileUploadIds == null || fileUploadIds.isEmpty()) {
            throw new BusinessException("请选择至少一个文件");
        }
        boolean appendMode = isImportModeAppend(configJson);

        List<DataImportJob> jobs = new ArrayList<>();
        String resolvedTarget = targetTable;
        for (int i = 0; i < fileUploadIds.size(); i++) {
            String fid = fileUploadIds.get(i);
            DataImportJob job;
            if (appendMode) {
                // 追加模式：所有文件追加到指定目标表（目标表已存在，需校验）
                job = createJob(fid, datasourceId, sheetName, configJson, targetTable, i == 0 ? totalRows : 0, true);
            } else if (i == 0) {
                // 创建模式：第一个文件建表并导入（结构以首文件为准）
                // 透传前端 targetTable（create 模式下为 "schema.自定义表名" 或 null），
                // 保证用户选择的 schema/自定义表名在批量导入下依然生效。
                job = createJob(fid, datasourceId, sheetName, configJson, targetTable, totalRows, true);
                resolvedTarget = job.getPhysicalTableName();
            } else {
                // 创建模式：其余文件追加到首文件建出的表。
                // 注意：此时目标表尚未创建（由首文件异步建表），故跳过「目标表是否存在」的提前校验，
                // 交由 executeImport 在建表完成后做真实的列校验（validateAndResolveTargetColumnsJdbc）。
                String appendConfig = addAppendFlag(configJson, resolvedTarget);
                job = createJob(fid, datasourceId, sheetName, appendConfig, resolvedTarget, 0, false);
            }
            jobs.add(job);
        }

        // 同一线程内串行执行，避免「首文件建表」与「后续文件校验目标表」之间的竞态
        applicationContext.getBean(DataImportServiceImpl.class).executeBatchImport(jobs);
        return jobs;
    }

    /**
     * 创建（并持久化）单个导入任务，不触发异步执行。
     * 由 {@link #startImport} / {@link #startBatchImport} 在事务内调用。
     *
     * @param validateTarget 追加模式下是否提前校验目标表是否存在。批量「创建模式」的后续文件
     *                       目标是首文件异步建出的表，此时应传 false 跳过提前校验。
     */
    private DataImportJob createJob(String fileUploadId, String datasourceId, String sheetName,
                                    String configJson, String targetTable, int totalRows, boolean validateTarget) {
        FileUpload fileUpload = getFileUpload(fileUploadId);

        if (!isImportableFileType(fileUpload.getFileType())) {
            throw new BusinessException("仅支持 Excel、CSV 和 TXT 文件导入数据库");
        }

        if (fileUpload.getStatus() != FileUpload.UploadStatus.COMPLETED) {
            throw new BusinessException("文件未完成解析，无法导入，当前状态: " + fileUpload.getStatus());
        }

        // File 目标源已移除：导入目标仅支持 JDBC 数据源。此处前置拦截，
        // 避免为 file/rest/mq 目标创建无意义的 PENDING 任务（executeImport 里另有兜底拦截）。
        DataSource targetDs = dataSourceRepository.findById(datasourceId)
                .orElseThrow(() -> new BusinessException("数据源不存在: " + datasourceId));
        if (targetDs.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("仅支持 JDBC 数据源作为导入目标，当前类型: " + targetDs.getType());
        }

        // 从 configJson.importMode 判断是否追加模式（而非从 targetTable 是否为空）
        boolean appendMode = isImportModeAppend(configJson);
        if (appendMode) {
            if (targetTable == null || targetTable.isBlank()) {
                throw new BusinessException("追加模式必须指定目标表");
            }
            if (validateTarget) {
                validateTargetTable(datasourceId, targetTable);
            }
        }

        // 检查重复导入：同一文件 + 同一目标表才视为重复（仅创建模式）
        if (!appendMode) {
            String checkTableName;
            DataSource dsForCheck = dataSourceRepository.findById(datasourceId).orElse(null);
            if (dsForCheck != null && dsForCheck.getType() == DataSource.ConnectorType.jdbc) {
                String baseName = (fileUpload.getOriginalFilename() != null
                        ? fileUpload.getOriginalFilename().replaceAll("\\.[^.]+$", "")
                        : fileUpload.getFilename().replaceAll("\\.[^.]+$", ""));
                String safeName = baseName.replaceAll("[^\\w\\u4e00-\\u9fff]", "_").replaceAll("_+", "_").replaceAll("^_|_$", "");
                String customName = getCustomTableName(configJson);
                checkTableName = (customName != null && !customName.isBlank()) ? customName : safeName;
            } else {
                String customName = getCustomTableName(configJson);
                if (customName != null && !customName.isBlank()) {
                    checkTableName = IMPORTED_SCHEMA + "." + customName;
                } else {
                    checkTableName = null; // 自动命名的不检查，因为每次可能不同
                }
            }

            if (checkTableName != null) {
                final String finalName = checkTableName;
                List<DataImportJob> existingJobs = importJobRepository.findByFileUploadId(fileUploadId);
                boolean alreadyImported = existingJobs.stream()
                        .anyMatch(j -> j.getStatus() == DataImportJob.ImportStatus.COMPLETED
                                && finalName.equals(j.getPhysicalTableName())
                                && (sheetName == null || sheetName.equals(j.getSheetName())));
                if (alreadyImported) {
                    throw new BusinessException("该文件已经导入到表 " + finalName + "，请勿重复导入到同一张表");
                }
            }
        }

        // 确定物理表名
        String tableName;
        if (appendMode || (targetTable != null && !targetTable.isBlank())) {
            // 用户指定的表名必须经过安全校验，防止 SQL 注入
            tableName = validateTableName(targetTable);
        } else {
            // 从文件名生成默认表名（去掉扩展名，清理特殊字符）
            String baseName = (fileUpload.getOriginalFilename() != null
                    ? fileUpload.getOriginalFilename().replaceAll("\\.[^.]+$", "")
                    : fileUpload.getFilename().replaceAll("\\.[^.]+$", ""));
            String safeName = baseName.replaceAll("[^\\w\\u4e00-\\u9fff]", "_")
                    .replaceAll("_+", "_")
                    .replaceAll("^_|_$", "");
            if (safeName.isEmpty()) safeName = "imported_data";

            // 用户可通过 configJson.customTableName 自定义表名
            String customName = getCustomTableName(configJson);
            String finalName = (customName != null && !customName.isBlank())
                    ? customName.replaceAll("[^\\w\\u4e00-\\u9fff]", "_").replaceAll("_+", "_").replaceAll("^_|_$", "")
                    : safeName;

            DataSource dsForName = dataSourceRepository.findById(datasourceId).orElse(null);
            if (dsForName != null && dsForName.getType() == DataSource.ConnectorType.jdbc) {
                tableName = finalName;
            } else {
                tableName = IMPORTED_SCHEMA + "." + finalName;
            }
        }

        // 总行数直接用预览阶段已统计的结果（避免导入时再读一遍文件统计）。
        // 未传（0）时按不确定处理，进度改按每批写入行数兜底更新。
        // 创建导入任务（configJson 中标记 append 模式）
        String finalConfig = appendMode
                ? addAppendFlag(configJson, targetTable)
                : configJson;

        DataImportJob job = DataImportJob.builder()
                .tenantId(fileUpload.getTenantId())
                .fileUploadId(fileUploadId)
                .datasourceId(datasourceId)
                .physicalTableName(tableName)
                .sheetName(sheetName)
                .totalRows(Math.max(0, totalRows))
                .batchSize(getBatchSize(configJson))
                .configJson(finalConfig)
                .status(DataImportJob.ImportStatus.PENDING)
                .startedAt(LocalDateTime.now())
                .build();

        return importJobRepository.save(job);
    }

    @Override
    public List<String> listSchemas(String datasourceId) {
        List<String> schemas = new ArrayList<>();
        try {
            DataSource ds = dataSourceServiceImpl.getById(datasourceId);
            if (ds.getType() == DataSource.ConnectorType.jdbc) {
                // 只用轻量摘要（表名/列数），避免为取 distinct schema 而触发整库列元数据全量扫描
                List<TableSchema> tables = dataSourceServiceImpl.discoverTableSummaries(datasourceId);
                schemas = tables.stream()
                        .map(t -> t.getSchema() != null ? t.getSchema() : "public")
                        .distinct()
                        .sorted()
                        .collect(java.util.stream.Collectors.toList());
            } else {
                schemas.add("imported");
            }
        } catch (Exception e) {
            log.warn("获取 schema 列表失败: {}", datasourceId, e);
            schemas.add("public");
        }
        if (schemas.isEmpty()) schemas.add("public");
        return schemas;
    }

    @Override
    public List<ExistingTableInfo> listExistingTables(String datasourceId) {
        List<ExistingTableInfo> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        // 判断数据源类型，决定默认 schema
        String defaultSchema = IMPORTED_SCHEMA;
        try {
            DataSource ds = dataSourceServiceImpl.getById(datasourceId);
            if (ds.getType() == DataSource.ConnectorType.jdbc) {
                defaultSchema = "public"; // JDBC 目标库默认 schema
            }
        } catch (Exception ignored) {}

        // 1. 先收集 DataImportJob 中的表名（去重用，但先不放结果——后面合并时以实际 DB 查询为准）
        Map<String, String> importJobTables = new LinkedHashMap<>(); // key -> schema
        List<DataImportJob> jobs = importJobRepository.findByDatasourceId(datasourceId);
        for (DataImportJob job : jobs) {
            if (job.getStatus() == DataImportJob.ImportStatus.COMPLETED) {
                String[] parts = job.getPhysicalTableName().split("\\.");
                String schema, table;
                if (parts.length >= 2) {
                    table = parts[parts.length - 1];
                    schema = String.join(".", java.util.Arrays.copyOf(parts, parts.length - 1));
                } else {
                    table = parts[0];
                    schema = defaultSchema;
                }
                importJobTables.putIfAbsent(schema + "." + table, schema);
            }
        }

        // 2. 对于 JDBC 数据源，从目标数据库实际发现表（最可靠）
        try {
            DataSource ds = dataSourceServiceImpl.getById(datasourceId);
            if (ds.getType() == DataSource.ConnectorType.jdbc) {
                // 追加模式选目标表只需列名/列数，走轻量发现，避免整库列元数据全量扫描（Doris 尤其明显）
                List<TableSchema> discovered = dataSourceServiceImpl.discoverTableColumnNames(datasourceId);
                for (TableSchema tbl : discovered) {
                    String schema = tbl.getSchema() != null ? tbl.getSchema() : defaultSchema;
                    String table = tbl.getTableName();
                    String key = schema + "." + table;
                    if (seen.add(key)) {
                        List<String> colNames = tbl.getColumns() != null
                                ? tbl.getColumns().stream().map(TableSchema.ColumnSchema::getName).toList()
                                : List.of();
                        result.add(new ExistingTableInfo(table, schema, colNames.size(), colNames));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("发现 JDBC 数据源表失败: {}", datasourceId, e);
        }

        // 3. 补充未被步骤2覆盖的导入表（file 数据源的表，或 JDBC 表但 discover 没返回的）
        for (Map.Entry<String, String> entry : importJobTables.entrySet()) {
            String key = entry.getKey();
            if (!seen.contains(key)) {
                String[] parts = key.split("\\.", 2);
                String schema = parts.length > 1 ? parts[0] : defaultSchema;
                String table = parts.length > 1 ? parts[1] : parts[0];
                ExistingTableInfo info = buildExistingTableInfo(schema, table);
                if (info.columnCount() > 0) {
                    result.add(info);
                    seen.add(key);
                }
            }
        }

        return result;
    }

    private ExistingTableInfo buildExistingTableInfo(String schema, String table) {
        List<String> colNames = new ArrayList<>();
        try {
            List<Map<String, Object>> columns = jdbcTemplate.queryForList(
                    "SELECT column_name FROM information_schema.columns " +
                    "WHERE table_schema = ? AND table_name = ? ORDER BY ordinal_position",
                    schema, table);
            for (Map<String, Object> col : columns) {
                String colName = (String) col.get("column_name");
                colNames.add(colName);
            }
        } catch (Exception e) {
            log.warn("获取表列信息失败: {}.{}", schema, table, e);
        }
        return new ExistingTableInfo(table, schema, colNames.size(), colNames);
    }

    /**
     * 校验目标表是否存在
     */
    private void validateTargetTable(String datasourceId, String targetTable) {
        DataSource ds = dataSourceServiceImpl.getById(datasourceId);

        String[] parts = targetTable.split("\\.");
        String schema, table;
        if (parts.length >= 2) {
            table = parts[parts.length - 1];
            schema = String.join(".", java.util.Arrays.copyOf(parts, parts.length - 1));
        } else {
            // JDBC 目标：schema 交由统一表结构解析按方言回退（MySQL 库名 / Oracle 当前用户 / PG public）
            schema = (ds.getType() == DataSource.ConnectorType.jdbc) ? null : IMPORTED_SCHEMA;
            table = targetTable;
        }

        try {
            if (ds.getType() == DataSource.ConnectorType.jdbc) {
                // 走统一表结构解析，兼容 information_schema / Oracle ALL_* 数据字典等不同方言，
                // 避免 OceanBase Oracle / Oracle / 达梦等无 information_schema.tables 的库校验失效
                TableSchema targetSchema = dataSourceServiceImpl.getTableSchema(datasourceId, schema, table);
                if (targetSchema == null || targetSchema.getColumns() == null || targetSchema.getColumns().isEmpty()) {
                    throw new BusinessException("目标表不存在: " + (schema != null ? schema + "." : "") + table);
                }
            } else {
                Long count = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = ?",
                        Long.class, schema, table);
                if (count == null || count == 0) {
                    throw new BusinessException("目标表不存在: " + targetTable);
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("校验目标表失败: " + e.getMessage());
        }
    }

    /**
     * 在 configJson 中添加 append 模式标记。
     * 同时写入 importMode=append，使批量导入中「创建模式后续文件」也能被 {@code isImportModeAppend}
     * 正确识别为追加（跳过重复导入检查、复用目标表名校验）。
     */
    private String addAppendFlag(String configJson, String targetTable) {
        try {
            JsonNode config = configJson != null ? objectMapper.readTree(configJson) : objectMapper.createObjectNode();
            var mutableConfig = objectMapper.createObjectNode();
            config.fields().forEachRemaining(f -> mutableConfig.set(f.getKey(), f.getValue()));
            mutableConfig.put("importMode", "append");
            mutableConfig.put("appendMode", true);
            mutableConfig.put("targetTable", targetTable);
            return objectMapper.writeValueAsString(mutableConfig);
        } catch (Exception e) {
            return "{\"importMode\":\"append\",\"appendMode\":true,\"targetTable\":\"" + targetTable + "\"}";
        }
    }

    @Override
    public DataImportJob getImportJob(String jobId) {
        return importJobRepository.findById(jobId)
                .orElseThrow(() -> new NotFoundException("导入任务不存在: " + jobId));
    }

    @Override
    public List<DataImportJob> listImportJobs(String tenantId, String datasourceId) {
        boolean hasTenant = tenantId != null && !tenantId.isBlank();
        boolean hasDatasource = datasourceId != null && !datasourceId.isBlank();

        List<DataImportJob> jobs;
        if (hasDatasource) {
            // 加载记录以数据源为视角：同一数据源可能被不同租户上传的文件导入过，
            // 未显式指定 tenantId 时不应漏掉这些历史记录。
            jobs = hasTenant
                    ? importJobRepository.findByTenantIdAndDatasourceId(tenantId, datasourceId)
                    : importJobRepository.findByDatasourceId(datasourceId);
        } else {
            jobs = hasTenant ? importJobRepository.findByTenantId(tenantId) : importJobRepository.findAll();
        }

        // 按创建时间倒序，最近的加载排在最前
        jobs.sort(Comparator.comparing(DataImportJob::getCreatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return jobs;
    }

    @Override
    @Transactional
    public DataImportJob cancelImport(String jobId) {
        DataImportJob job = getImportJob(jobId);
        if (job.getStatus() != DataImportJob.ImportStatus.PROCESSING
                && job.getStatus() != DataImportJob.ImportStatus.PENDING) {
            throw new BusinessException("只能取消进行中或等待中的导入任务，当前状态: " + job.getStatus());
        }
        cancelFlags.put(jobId, true);
        job.setStatus(DataImportJob.ImportStatus.CANCELLED);
        return importJobRepository.save(job);
    }

    @Override
    @Transactional
    public void deleteImportAndTable(String jobId) {
        DataImportJob job = getImportJob(jobId);

        // 删除物理表（纵深防御：校验表名，防止 SQL 注入）
        try {
            String tableName = validateTableName(job.getPhysicalTableName());
            jdbcTemplate.execute("DROP TABLE IF EXISTS " + quoteQualifiedName(tableName));
            log.info("已删除物理表: {}", job.getPhysicalTableName());
        } catch (Exception e) {
            log.warn("删除物理表失败: {}", job.getPhysicalTableName(), e);
        }

        // 删除 VirtualTable
        if (job.getVirtualTableId() != null) {
            virtualTableRepository.deleteById(job.getVirtualTableId());
            log.info("已删除虚拟表: {}", job.getVirtualTableId());
        }

        importJobRepository.deleteById(jobId);
        cancelFlags.remove(jobId);

        // 通知 MDP 目录刷新
        try {
            mdpCatalogNotifier.notifyRefresh("DataImportServiceImpl.deleteImportAndTable");
        } catch (Exception e) {
            log.debug("MDP 目录刷新通知失败（非关键）", e);
        }
    }

    @Override
    @Transactional
    public void deleteHistoryRecord(String jobId) {
        DataImportJob job = getImportJob(jobId);
        if (job.getStatus() == DataImportJob.ImportStatus.PENDING
                || job.getStatus() == DataImportJob.ImportStatus.PROCESSING) {
            throw new BusinessException("进行中的加载任务不能删除历史记录，请先取消任务");
        }
        // 只删历史记录，不 DROP 物理表，也不删 VirtualTable。
        // 用已加载实体删除，避免 deleteById 的二次查询及并发删除时的竞态异常。
        importJobRepository.delete(job);
        cancelFlags.remove(jobId);
        log.info("已删除加载历史记录: jobId={}, fileUploadId={}, table={}",
                jobId, job.getFileUploadId(), job.getPhysicalTableName());
    }

    @Override
    @Transactional
    public int cleanupHistory(LocalDateTime cutoff) {
        EnumSet<DataImportJob.ImportStatus> terminalStatuses = EnumSet.of(
                DataImportJob.ImportStatus.COMPLETED,
                DataImportJob.ImportStatus.FAILED,
                DataImportJob.ImportStatus.CANCELLED);
        return importJobRepository.deleteByCreatedAtBeforeAndStatusIn(cutoff, terminalStatuses);
    }

    @Override
    public boolean isFileAlreadyImported(String fileUploadId) {
        List<DataImportJob> jobs = importJobRepository.findByFileUploadId(fileUploadId);
        return jobs.stream().anyMatch(j -> j.getStatus() == DataImportJob.ImportStatus.COMPLETED);
    }

    // ==================== 异步导入核心 ====================

    /**
     * 异步执行数据导入。
     * 注意：不使用类级别 @Transactional，避免在文件下载/解析（耗时数分钟）期间
     * 一直持有 HikariCP 连接导致连接池耗尽。
     * 各步骤独立使用事务（通过 self 代理调用），仅在必须原子化的 DB 操作时开启事务。
     */
    @Async("dataImportExecutor")
    public void executeImport(DataImportJob job) {
        runImport(job);
    }

    /**
     * 批量串行导入：在同一线程内逐个执行 {@link #runImport}，避免「首文件建表」与
     * 「后续文件校验目标表」之间的竞态（线程池并发时，后续文件可能在建表完成前就去校验）。
     * 取消/失败语义：
     * <ul>
     *   <li>执行前检查任务状态，若已被取消则跳过；</li>
     *   <li>创建模式首文件失败时，后续追加文件必然失败（目标表不存在），直接标记失败并中止。</li>
     * </ul>
     */
    @Async("dataImportExecutor")
    public void executeBatchImport(List<DataImportJob> jobs) {
        DataImportServiceImpl self = applicationContext.getBean(DataImportServiceImpl.class);
        boolean abort = false;
        for (DataImportJob job : jobs) {
            // 先检查是否已被取消（用户取消整批时，尚未开始的任务会被 cancelImport 置为 CANCELLED）
            DataImportJob fresh = importJobRepository.findById(job.getId()).orElse(null);
            if (fresh != null && fresh.getStatus() == DataImportJob.ImportStatus.CANCELLED) {
                log.info("批量导入任务已取消，跳过: {}", job.getId());
                continue;
            }
            if (abort) {
                self.updateJobStatusWithError(job.getId(), "前置文件导入失败，批量导入中止");
                continue;
            }
            runImport(job);
            DataImportJob after = importJobRepository.findById(job.getId()).orElse(null);
            if (after != null && after.getStatus() == DataImportJob.ImportStatus.FAILED
                    && !isAppendMode(job.getConfigJson())) {
                // 建表文件失败 → 后续追加文件没有目标表，直接中止避免一串误导性失败
                abort = true;
            }
        }
    }

    private void runImport(DataImportJob job) {
        String jobId = job.getId();
        cancelFlags.remove(jobId);

        // 通过代理获取 self，确保 @Transactional 生效
        DataImportServiceImpl self = applicationContext.getBean(DataImportServiceImpl.class);

        try {
            // 1. 更新状态为 PROCESSING（独立事务，获取连接 → 更新 → 立即归还）
            self.updateJobStatus(jobId, DataImportJob.ImportStatus.PROCESSING);

            FileUpload fileUpload = getFileUpload(job.getFileUploadId());
            DataSource ds = dataSourceServiceImpl.getById(job.getDatasourceId());
            boolean isJdbcTarget = ds.getType() == DataSource.ConnectorType.jdbc;

            // 2. 文件下载 + 解析（不持有数据库连接！）
            StorageStrategy storageStrategy = resolveStorageStrategy(fileUpload);
            TableSchema schema;
            List<String> sanitizedColumns;
            int[] sourceIndex;

            try (InputStream inputStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
                FileUploadService.FileParseTestResult testResult = fileUploadService.testFileParse(job.getFileUploadId(), job.getConfigJson());
                if (!testResult.success() || testResult.tableSchema() == null) {
                    throw new BusinessException("文件解析失败: " + testResult.message());
                }
                schema = testResult.tableSchema();
                sanitizedColumns = sanitizeColumnNames(schema.getColumns());

                // 处理用户排除的列
                List<String> excludedCols = getExcludedColumns(job.getConfigJson());
                if (!excludedCols.isEmpty()) {
                    List<TableSchema.ColumnSchema> filteredSchemaCols = new ArrayList<>();
                    List<String> filteredSanitized = new ArrayList<>();
                    for (int i = 0; i < schema.getColumns().size(); i++) {
                        if (!excludedCols.contains(schema.getColumns().get(i).getName())) {
                            filteredSchemaCols.add(schema.getColumns().get(i));
                            if (i < sanitizedColumns.size()) filteredSanitized.add(sanitizedColumns.get(i));
                        }
                    }
                    schema = TableSchema.builder()
                            .tableName(schema.getTableName())
                            .schema(schema.getSchema())
                            .columns(filteredSchemaCols)
                            .primaryKey(schema.getPrimaryKey())
                            .foreignKeys(schema.getForeignKeys())
                            .build();
                    sanitizedColumns = filteredSanitized;
                    log.info("排除了 {} 列，剩余 {} 列", excludedCols.size(), sanitizedColumns.size());
                }

                // 保存 schema 快照（通过代理调用确保事务生效）
                self.updateJobSchema(jobId, objectMapper.writeValueAsString(schema));

                boolean appendMode = isAppendMode(job.getConfigJson());

                if (isJdbcTarget) {
                    // JDBC 数据源：通过外部 JDBC 连接操作，不消耗 HikariCP 连接
                    try (java.sql.Connection jdbcConn = dataSourceServiceImpl.createJdbcConnection(ds)) {
                        if (!appendMode) {
                            createPhysicalTableViaJdbc(jdbcConn, ds, job.getPhysicalTableName(),
                                    schema.getColumns(), sanitizedColumns, job.getConfigJson());
                            sourceIndex = identityMapping(sanitizedColumns.size());
                        } else {
                            ResolvedTargetColumns resolved = validateAndResolveTargetColumnsJdbc(jdbcConn, ds,
                                    job.getPhysicalTableName(), schema, sanitizedColumns);
                            sanitizedColumns = resolved.names();
                            sourceIndex = resolved.sourceIndex();
                        }
                        importDataViaJdbc(jdbcConn, ds, job, fileUpload, schema, sanitizedColumns, sourceIndex, storageStrategy);
                    }
                } else {
                    // File 目标源已移除：任何非 JDBC 目标直接判失败。
                    // 旧 File 导入路径会在 @Transactional 内包住整个文件解析 + 逐批 INSERT，
                    // 长期占用 HikariCP 连接导致连接池耗尽，故在此兜底拦截，杜绝再次触发。
                    throw new BusinessException("不支持的导入目标类型: " + ds.getType()
                            + "，当前仅支持 JDBC 数据源");
                }
            }

            if (Boolean.TRUE.equals(cancelFlags.get(jobId))) {
                cleanupFailedImport(job);
                self.updateJobStatusWithError(jobId, "用户取消");
                return;
            }

            // 3. 创建 VirtualTable + 更新状态（独立事务）
            self.finalizeImport(job, fileUpload, isJdbcTarget, schema, sanitizedColumns);

            log.info("数据导入完成: jobId={}, table={}, rows={}", jobId, job.getPhysicalTableName(), job.getTotalRows());

            // 通知 MDP 目录刷新
            try {
                mdpCatalogNotifier.notifyRefresh("DataImportServiceImpl.executeImport");
            } catch (Exception e) {
                log.debug("MDP 目录刷新通知失败（非关键）", e);
            }

        } catch (Exception e) {
            log.error("数据导入失败: jobId={}", jobId, e);
            cleanupFailedImport(job);
            self.updateJobStatusWithError(jobId, e.getMessage() != null ? e.getMessage() : "未知错误");
        } finally {
            cancelFlags.remove(jobId);
            lastPersistedProgress.remove(jobId);
        }
    }

    /** 独立事务：更新任务状态为 PROCESSING */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateJobStatus(String jobId, DataImportJob.ImportStatus status) {
        DataImportJob job = importJobRepository.findById(jobId).orElse(null);
        if (job != null) {
            job.setStatus(status);
            importJobRepository.save(job);
        }
    }

    /** 独立事务：保存 schema 快照 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateJobSchema(String jobId, String schemaJson) {
        DataImportJob job = importJobRepository.findById(jobId).orElse(null);
        if (job != null) {
            job.setSchemaJson(schemaJson);
            importJobRepository.save(job);
        }
    }

    /** 独立事务：完成导入（VirtualTable + 状态更新） */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finalizeImport(DataImportJob job, FileUpload fileUpload, boolean isJdbcTarget,
                                TableSchema schema, List<String> sanitizedColumns) {
        DataImportJob fresh = importJobRepository.findById(job.getId()).orElse(null);
        if (fresh == null) return;

        if (!isJdbcTarget) {
            String virtualTableId = createVirtualTable(fresh, fileUpload, schema, sanitizedColumns);
            fresh.setVirtualTableId(virtualTableId);
            fileUpload.setVirtualTableId(virtualTableId);
            fileUploadRepository.save(fileUpload);
        }

        // 各导入方法在结束时会把 job.totalRows 回填为实际写入行数（而非预览时的预估总数），
        // 此处以该实际行数同时落 totalRows 与 importedRows，保证列表页展示准确。
        int actualRows = job.getTotalRows() != null ? job.getTotalRows() : 0;
        fresh.setStatus(DataImportJob.ImportStatus.COMPLETED);
        fresh.setTotalRows(actualRows);
        fresh.setImportedRows(actualRows);
        fresh.setProgressPercent(100.0);
        fresh.setCompletedAt(LocalDateTime.now());
        importJobRepository.save(fresh);
    }

    /** 独立事务：更新失败状态 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateJobStatusWithError(String jobId, String errorMessage) {
        DataImportJob job = importJobRepository.findById(jobId).orElse(null);
        if (job != null) {
            job.setStatus(DataImportJob.ImportStatus.FAILED);
            job.setErrorMessage(sanitizeErrorMessage(errorMessage));
            job.setCompletedAt(LocalDateTime.now());
            importJobRepository.save(job);
        }
    }

    /**
     * 落库前清洗异常消息：PostgreSQL TEXT/UTF8 不接受 NUL(0x00) 字节，而网络层异常
     * （如 Doris 端点返回非 HTTP 响应）的消息里可能夹带二进制片段，直接保存会触发
     * "invalid byte sequence for encoding UTF8: 0x00"，导致 FAILED 状态写库失败、
     * 任务永远停在 PROCESSING、前端一直转圈。这里剔除 NUL 与其余控制字符
     * （保留 \t\n\r 便于阅读），并截断超长消息防止误存大字段。
     */
    private static String sanitizeErrorMessage(String message) {
        if (message == null || message.isEmpty()) {
            return "未知错误";
        }
        String cleaned = message.replace("\u0000", "")
                .replaceAll("[\\p{Cntrl}&&[^\\t\\n\\r]]", "");
        return cleaned.length() > 4000 ? cleaned.substring(0, 4000) : cleaned;
    }

    // ==================== JDBC 目标数据库操作 ====================

    private void createPhysicalTableViaJdbc(java.sql.Connection conn, DataSource ds, String tableName,
                                             List<TableSchema.ColumnSchema> columns,
                                             List<String> sanitizedColumns, String configJson) throws Exception {
        // 防 SQL 注入：表名必须在入口层已校验，此处二次确认
        validateTableName(tableName);
        JsonNode config = objectMapper.readTree(ds.getConfigJson());
        String dbType = DbTypeUtil.resolveDbType(config);
        boolean isDoris = DbTypeUtil.isDoris(dbType);
        boolean isStarRocks = DbTypeUtil.isStarRocks(dbType);
        boolean isOceanBaseMysql = DbTypeUtil.isOceanBaseMysql(dbType);
        boolean isHive = "hive".equals(dbType);
        boolean isClickHouse = "clickhouse".equals(dbType);
        boolean isOracleLike = DbTypeUtil.isOracleLike(dbType);
        String quote = DbTypeUtil.usesDoubleQuote(dbType) ? "\"" : "`";

        // 如果指定了 schema，先建 schema（IF NOT EXISTS）
        String[] parts = tableName.split("\\.", 2);
        if (parts.length == 2) {
            // Oracle 兼容方言（Oracle/达梦/OceanBase Oracle 模式）的 schema 即用户，不支持 CREATE SCHEMA ... IF NOT EXISTS，
            // 跳过建 schema，直接使用已存在的 schema
            if (!isOracleLike) {
                // MySQL 协议系（Doris/StarRocks/ClickHouse/OceanBase MySQL）建库用 CREATE DATABASE（CREATE SCHEMA 并非所有版本都支持）
                String createSchema = ((isDoris || isStarRocks || isClickHouse || isOceanBaseMysql)
                        ? "CREATE DATABASE" : "CREATE SCHEMA")
                        + " IF NOT EXISTS " + quote + parts[0] + quote;
                log.info("JDBC 建 Schema: {}", createSchema);
                try (java.sql.Statement stmt = conn.createStatement()) {
                    stmt.execute(createSchema);
                }
            }
        }

        StringBuilder ddl = new StringBuilder();
        String qt = (parts.length == 2)
                ? quote + parts[0] + quote + "." + quote + parts[1] + quote
                : quote + tableName + quote;
        ddl.append("CREATE TABLE ").append(qt).append(" (\n");

        for (int i = 0; i < columns.size(); i++) {
            TableSchema.ColumnSchema col = columns.get(i);
            String colName = sanitizedColumns.get(i);
            String colType;
            if (isDoris) {
                colType = mapToDorisType(col.getType());
            } else if (isStarRocks) {
                colType = mapToStarRocksType(col.getType());
            } else if (isOceanBaseMysql) {
                colType = mapToOceanBaseMysqlType(col.getType());
            } else if (isHive) {
                colType = mapToHiveType(col.getType());
            } else if (isClickHouse) {
                colType = mapToClickHouseType(col.getType());
            } else if (isOracleLike) {
                colType = mapToOracleType(col.getType());
            } else {
                colType = resolveColumnType(col.getName(), col.getType(), configJson);
            }
            ddl.append("    ").append(quote).append(colName).append(quote).append(" ").append(colType);
            if (i < columns.size() - 1) { ddl.append(",\n"); } else { ddl.append("\n"); }
        }
        ddl.append(")");

        // Doris / StarRocks 建表必须显式指定存储引擎与分布方式，否则 DDL 不合法。
        // 键列取首个非 float 列（DOUBLE 不建议作键列），全部为 float 时退回首列。
        if ((isDoris || isStarRocks) && !columns.isEmpty()) {
            int keyIdx = 0;
            for (int i = 0; i < columns.size(); i++) {
                if (!"float".equals(columns.get(i).getType())) { keyIdx = i; break; }
            }
            String keyCol = quote + sanitizedColumns.get(keyIdx) + quote;
            ddl.append("\nENGINE=OLAP\nDUPLICATE KEY(").append(keyCol).append(")\n")
               .append("DISTRIBUTED BY HASH(").append(keyCol).append(")");
            // Doris 需显式 BUCKETS；StarRocks 3.1+（含 2026 发布的 4.x）支持自动分桶，省略 BUCKETS 更兼容
            if (isDoris) {
                ddl.append(" BUCKETS 10");
            }
        } else if (isClickHouse && !columns.isEmpty()) {
            // ClickHouse 建表必须指定 ENGINE，否则 DDL 不合法；MergeTree + 空排序键
            ddl.append("\nENGINE = MergeTree ORDER BY tuple()");
        }

        log.info("JDBC 建表 DDL: {}", ddl);
        try (java.sql.Statement stmt = conn.createStatement()) {
            stmt.execute(ddl.toString());
        }
        log.info("JDBC 建表成功: {}", tableName);
    }

    @Override
    public List<ColumnMapping> previewColumnMapping(String fileUploadId, String datasourceId, String targetTable,
                                                    String configJson) {
        FileUpload fileUpload = getFileUpload(fileUploadId);
        if (!isImportableFileType(fileUpload.getFileType())) {
            throw new BusinessException("仅支持 Excel、CSV 和 TXT 文件导入数据库");
        }
        if (targetTable == null || targetTable.isBlank()) {
            throw new BusinessException("追加模式必须指定目标表");
        }
        // 源文件列（与导入执行一致：testFileParse；此处不应用排除列，前端按排除列自行过滤展示）
        FileUploadService.FileParseTestResult testResult = fileUploadService.testFileParse(fileUploadId, configJson);
        if (!testResult.success() || testResult.tableSchema() == null) {
            throw new BusinessException("文件解析失败: " + testResult.message());
        }
        TableSchema sourceSchema = testResult.tableSchema();
        List<String> sanitized = sanitizeColumnNames(sourceSchema.getColumns());

        // 目标表结构（与追加校验一致）
        String[] parts = targetTable.split("\\.", 2);
        String tblSchema = parts.length == 2 ? parts[0] : null;
        String tblName = parts.length == 2 ? parts[1] : targetTable;
        TableSchema targetSchema = dataSourceServiceImpl.getTableSchema(datasourceId, tblSchema, tblName);
        List<TableSchema.ColumnSchema> targetColumns = targetSchema.getColumns() != null
                ? targetSchema.getColumns() : List.of();

        return resolveMapping(sourceSchema, sanitized, targetColumns).mappings();
    }

    /**
     * 追加模式目标列解析结果：目标表物理列名（顺序 = 目标表物理列顺序）+ 目标列到源文件列的映射。
     * sourceIndex[t] = 目标表第 t 列对应的源文件列下标，据此把源文件按目标表列序重排后写入。
     */
    private record ResolvedTargetColumns(List<String> names, int[] sourceIndex) {}

    private ResolvedTargetColumns validateAndResolveTargetColumnsJdbc(java.sql.Connection conn, DataSource ds,
                                                                      String tableName, TableSchema schema,
                                                                      List<String> excelColumns) throws Exception {
        String[] parts = tableName.split("\\.", 2);
        String tblSchema = parts.length == 2 ? parts[0] : null;
        String tblName = parts.length == 2 ? parts[1] : tableName;

        // 与预览（listExistingTables → discoverTableColumnNames）保持一致，走统一的单表结构解析：
        // Doris 必须用 information_schema.columns，而非 DatabaseMetaData.getColumns（底层 SHOW FULL COLUMNS），
        // 否则会把隐藏列/物化视图影子列也计入，导致预览显示 7 列、导入校验却数出 14 列的不一致。
        TableSchema targetSchema = dataSourceServiceImpl.getTableSchema(ds.getId(), tblSchema, tblName);
        List<TableSchema.ColumnSchema> targetColumns = targetSchema.getColumns() != null
                ? targetSchema.getColumns() : List.of();
        List<String> targetColumnNames = targetColumns.stream()
                .map(TableSchema.ColumnSchema::getName).toList();

        if (excelColumns.size() != targetColumnNames.size()) {
            throw new BusinessException(String.format(
                    "列数不匹配：Excel %d 列，目标表 %s 有 %d 列", excelColumns.size(), tableName, targetColumnNames.size()));
        }
        // 目标表列序可能与 Excel 列序不一致（列名是英文、注释是中文，Excel 表头是中文），
        // 按「列名 → 注释」匹配源列并重排；未命中时退化为按位置映射，保持旧行为。
        int[] sourceIndex = resolveColumnMapping(schema, excelColumns, targetColumns);
        log.info("JDBC 追加模式列校验通过: {} 列", targetColumnNames.size());
        return new ResolvedTargetColumns(targetColumnNames, sourceIndex);
    }

    /**
     * 把源文件列（表头，可能为中文）按名称/注释匹配到目标表物理列，返回 targetIndex → sourceIndex 的映射。
     * 匹配优先级：源表头 == 目标列名 → 清理后 == 目标列名 → 源表头 == 目标列注释（中文表头 ↔ 中文注释）
     * → 清理后 == 清理后注释；均未命中则退化为按位置（s = t）。这样目标表列序与源文件列序无关。
     */
    private int[] resolveColumnMapping(TableSchema sourceSchema, List<String> sourceSanitized,
                                       List<TableSchema.ColumnSchema> targetColumns) {
        return resolveMapping(sourceSchema, sourceSanitized, targetColumns).sourceIndex();
    }

    /** 目标列 → 源列下标 + 源列序映射明细（供导入写数据与前端确认预览共用） */
    private record MappingResolution(int[] sourceIndex, List<ColumnMapping> mappings) {}

    /**
     * 计算目标表列与源文件列的对应关系（含匹配方式），同时产出：
     * - sourceIndex[t]：目标表第 t 列对应的源文件列下标（导入写数据用）
     * - mappings：源文件列序的映射明细（前端确认用，sourceColumn → targetColumn + 匹配方式）
     */
    private MappingResolution resolveMapping(TableSchema sourceSchema, List<String> sourceSanitized,
                                             List<TableSchema.ColumnSchema> targetColumns) {
        List<String> sourceRaw = sourceSchema.getColumns().stream()
                .map(TableSchema.ColumnSchema::getName)
                .map(n -> n == null ? "" : n.trim())
                .toList();
        int n = targetColumns.size();
        int ns = sourceSanitized.size();
        int[] sourceIndex = new int[n];
        String[] matchType = new String[n];
        boolean[] used = new boolean[ns];
        for (int t = 0; t < n; t++) {
            String targetName = targetColumns.get(t).getName();
            String targetComment = targetColumns.get(t).getComment();
            int matched = -1;
            String type = "position";
            for (int s = 0; s < sourceRaw.size() && matched < 0; s++) {
                if (!used[s] && targetName != null && targetName.equals(sourceRaw.get(s))) { matched = s; type = "name"; }
            }
            for (int s = 0; s < ns && matched < 0; s++) {
                if (!used[s] && sanitizeColumnName(targetName).equals(sourceSanitized.get(s))) { matched = s; type = "name"; }
            }
            if (targetComment != null && !targetComment.isBlank()) {
                for (int s = 0; s < sourceRaw.size() && matched < 0; s++) {
                    if (!used[s] && targetComment.trim().equals(sourceRaw.get(s))) { matched = s; type = "comment"; }
                }
                for (int s = 0; s < ns && matched < 0; s++) {
                    if (!used[s] && sanitizeColumnName(targetComment).equals(sourceSanitized.get(s))) { matched = s; type = "comment"; }
                }
            }
            sourceIndex[t] = matched >= 0 ? matched : t;
            if (matched >= 0) used[matched] = true;
            matchType[t] = type;
        }
        // 反转为源列序（前端按 Excel 列序展示）
        String[] targetFor = new String[ns];
        String[] commentFor = new String[ns];
        String[] typeFor = new String[ns];
        boolean[] hasTarget = new boolean[ns];
        for (int t = 0; t < n; t++) {
            int s = sourceIndex[t];
            if (s >= 0 && s < ns) {
                targetFor[s] = targetColumns.get(t).getName();
                commentFor[s] = targetColumns.get(t).getComment();
                typeFor[s] = matchType[t];
                hasTarget[s] = true;
            }
        }
        List<ColumnMapping> mappings = new ArrayList<>(ns);
        for (int s = 0; s < ns; s++) {
            boolean hasT = hasTarget[s];
            String type = hasT ? typeFor[s] : "unmatched";
            boolean matchedFlag = hasT && !"position".equals(type);
            mappings.add(new ColumnMapping(
                    sourceRaw.get(s),
                    hasT ? targetFor[s] : null,
                    hasT ? commentFor[s] : null,
                    matchedFlag,
                    type));
        }
        return new MappingResolution(sourceIndex, mappings);
    }

    private static int[] identityMapping(int n) {
        int[] m = new int[n];
        for (int i = 0; i < n; i++) m[i] = i;
        return m;
    }

    private void bindValue(java.sql.PreparedStatement pstmt, int idx, Object value, boolean isOracleLike)
            throws java.sql.SQLException {
        // Oracle/达梦无 BOOLEAN 列类型（boolean 映射为 NUMBER(1)/BIT），绑定 1/0 而非 Boolean 对象，避免驱动转换不确定
        if (isOracleLike && value instanceof Boolean b) {
            pstmt.setInt(idx, b ? 1 : 0);
        } else {
            pstmt.setObject(idx, value);
        }
    }

    private void importDataViaJdbc(java.sql.Connection conn, DataSource ds, DataImportJob job,
                                    FileUpload fileUpload, TableSchema schema,
                                    List<String> sanitizedColumns, int[] sourceIndex,
                                    StorageStrategy storageStrategy) throws Exception {
        JsonNode config = objectMapper.readTree(ds.getConfigJson());
        String dbType = DbTypeUtil.resolveDbType(config);
        boolean isOracleLike = DbTypeUtil.isOracleLike(dbType);

        // Doris 优先走 Stream Load（HTTP 直连 BE 批量导入），比 JDBC 逐批 INSERT 快一个数量级。
        // 仅当 Stream Load 不适用（未开启或缺 host）时才回退到 JDBC 批量 INSERT。
        if ("doris".equals(dbType)
                && importDataViaDorisStreamLoad(ds, job, fileUpload, schema, sanitizedColumns, sourceIndex, storageStrategy)) {
            return;
        }

        String quote = DbTypeUtil.usesDoubleQuote(dbType) ? "\"" : "`";

        String[] parts = job.getPhysicalTableName().split("\\.", 2);
        String qt = (parts.length == 2)
                ? quote + parts[0] + quote + "." + quote + parts[1] + quote
                : quote + job.getPhysicalTableName() + quote;
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(qt).append(" (");
        for (int i = 0; i < sanitizedColumns.size(); i++) {
            sb.append(quote).append(sanitizedColumns.get(i)).append(quote);
            if (i < sanitizedColumns.size() - 1) sb.append(", ");
        }
        sb.append(") VALUES (");
        for (int i = 0; i < sanitizedColumns.size(); i++) { sb.append("?"); if (i < sanitizedColumns.size() - 1) sb.append(", "); }
        sb.append(")");
        String insertSql = sb.toString();
        log.info("JDBC INSERT SQL: {}", insertSql);

        String[] platformTypes = resolvePlatformTypes(schema, job.getConfigJson());

        try {
            conn.setAutoCommit(false);
        } catch (java.sql.SQLException e) {
            // Hive/ClickHouse 等不支持事务的数据库：忽略，按自动提交模式逐批写入
            log.debug("数据库不支持事务，按自动提交模式导入: {}", e.getMessage());
        }
        int imported = 0;
        int batchSize = job.getBatchSize();

        try (java.io.InputStream inputStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
            if ("EXCEL".equalsIgnoreCase(fileUpload.getFileType())) {
                JsonNode fileCfg = parseConfig(job.getConfigJson());
                boolean hasHeader = fileCfg.path("hasHeader").asBoolean(true);
                int headerIdx = fileCfg.path("headerRowIndex").asInt(0);

                java.sql.PreparedStatement pstmt = conn.prepareStatement(insertSql);
                int[] batchCount = {0};
                int[] importedRef = {0};
                boolean[] cancelled = {false};
                ExcelStreamReader.forEachRow(inputStream, job.getSheetName(), (rowIndex, rowValues) -> {
                    if (hasHeader && rowIndex == headerIdx) return;
                    if (Boolean.TRUE.equals(cancelFlags.get(job.getId()))) { cancelled[0] = true; throw new ExcelStreamReader.StopSignal(); }
                    boolean hasData = false;
                    for (int i = 0; i < sanitizedColumns.size(); i++) {
                        int src = sourceIndex[i];
                        String val = src < rowValues.size() ? rowValues.get(src) : "";
                        if (!val.isEmpty()) hasData = true;
                        String platformType = src < platformTypes.length ? platformTypes[src] : "string";
                        bindValue(pstmt, i + 1, convertValue(val, platformType), isOracleLike);
                    }
                    if (!hasData) return;
                    pstmt.addBatch();
                    batchCount[0]++;
                    importedRef[0]++;
                    if (batchCount[0] >= batchSize) {
                        pstmt.executeBatch();
                        conn.commit();
                        pstmt.clearBatch();
                        batchCount[0] = 0;
                        updateProgress(job, importedRef[0]);
                    }
                });
                if (cancelled[0]) return;
                if (batchCount[0] > 0) { pstmt.executeBatch(); conn.commit(); updateProgress(job, importedRef[0]); }
                imported += importedRef[0];
            } else if ("CSV".equalsIgnoreCase(fileUpload.getFileType())) {
                JsonNode fileCfg = parseConfig(fileUpload.getConfigJson());
                JsonNode jobCfg = parseConfig(job.getConfigJson());
                char delimiter = fileCfg.path("delimiter").asText(",").charAt(0);
                String encoding = fileCfg.path("encoding").asText(null);
                // hasHeader 以导入配置为准（可切换「首行是否表头」），缺省回退文件配置
                boolean hasHeader = jobCfg.path("hasHeader").asBoolean(fileCfg.path("hasHeader").asBoolean(true));
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        CsvCharsetDetector.openAutoDetectReader(inputStream, encoding));
                     org.apache.commons.csv.CSVParser parser = org.apache.commons.csv.CSVFormat.newFormat(delimiter)
                             .withIgnoreEmptyLines(true).withTrim(true).withQuote('"').parse(reader)) {
                    java.sql.PreparedStatement pstmt = conn.prepareStatement(insertSql);
                    int batchCount = 0;
                    boolean isFirst = true;
                    for (org.apache.commons.csv.CSVRecord record : parser) {
                        if (isFirst && hasHeader) { isFirst = false; continue; }
                        isFirst = false;
                        if (Boolean.TRUE.equals(cancelFlags.get(job.getId()))) return;
                        for (int i = 0; i < sanitizedColumns.size(); i++) {
                            int src = sourceIndex[i];
                            String val = src < record.size() ? record.get(src) : null;
                            String platformType = src < platformTypes.length ? platformTypes[src] : "string";
                            bindValue(pstmt, i + 1, convertValue(val, platformType), isOracleLike);
                        }
                        pstmt.addBatch();
                        batchCount++;
                        imported++;
                        if (batchCount >= batchSize) { pstmt.executeBatch(); conn.commit(); pstmt.clearBatch(); batchCount = 0; updateProgress(job, imported); }
                    }
                    if (batchCount > 0) { pstmt.executeBatch(); conn.commit(); updateProgress(job, imported); }
                }
            } else if ("TEXT".equalsIgnoreCase(fileUpload.getFileType())) {
                // 检测是否为 CSV 格式内容（通过 sanitizedColumns 列数判断：parseFile 已自动识别多列 CSV）
                boolean isCsvLike = sanitizedColumns.size() > 1;
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(inputStream, java.nio.charset.StandardCharsets.UTF_8))) {
                    java.sql.PreparedStatement pstmt = conn.prepareStatement(insertSql);
                    int batchCount = 0;
                    String line;
                    boolean foundHeader = false;
                    while ((line = reader.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        if (Boolean.TRUE.equals(cancelFlags.get(job.getId()))) return;

                        if (isCsvLike) {
                            // 检测当前行是否为 CSV 格式行（quote-aware，引号内的逗号不算分隔符）
                            List<String> values = parseCsvLine(line, ',');
                            if (values.size() <= 1) {
                                values = parseCsvLine(line, '\t');
                            }
                            boolean isCsvRow = values.size() > 1;

                            if (!foundHeader) {
                                if (isCsvRow) {
                                    // 第一条 CSV 行是表头，跳过它
                                    foundHeader = true;
                                }
                                // 非 CSV 行（标题等），继续跳过
                                continue;
                            }

                            // 非 CSV 行，跳过
                            if (!isCsvRow) continue;

                            for (int i = 0; i < sanitizedColumns.size(); i++) {
                                int src = sourceIndex[i];
                                String val = src < values.size() ? values.get(src).trim() : null;
                                String platformType = src < platformTypes.length ? platformTypes[src] : "string";
                                bindValue(pstmt, i + 1, convertValue(val, platformType), isOracleLike);
                            }
                        } else {
                            // 纯文本：整行作为单列
                            pstmt.setObject(1, line);
                        }
                        pstmt.addBatch();
                        batchCount++;
                        imported++;
                        if (batchCount >= batchSize) { pstmt.executeBatch(); conn.commit(); pstmt.clearBatch(); batchCount = 0; updateProgress(job, imported); }
                    }
                    if (batchCount > 0) { pstmt.executeBatch(); conn.commit(); updateProgress(job, imported); }
                }
            }
        }
        job.setTotalRows(imported);
    }

    // ==================== Doris Stream Load 导入 ====================

    /**
     * Doris 走 Stream Load（HTTP PUT 到 /api/{db}/{table}/_stream_load）批量导入。
     * 返回 true 表示已通过 Stream Load 完成；返回 false 表示不适用（未开启或缺少 host），
     * 调用方回退到 JDBC 批量 INSERT。一旦开始上传，失败直接抛异常（不回退，避免重复导入）。
     */
    private boolean importDataViaDorisStreamLoad(DataSource ds, DataImportJob job, FileUpload fileUpload,
                                                 TableSchema schema, List<String> sanitizedColumns,
                                                 int[] sourceIndex, StorageStrategy storageStrategy) throws Exception {
        JsonNode config = objectMapper.readTree(ds.getConfigJson());
        // 全局开关（系统配置）与数据源级开关（configJson 的 useStreamLoad，默认 true）同时生效：
        // 任一关闭即回退 JDBC，便于对单个异常的 Doris 集群单独降级。
        boolean globalEnabled = systemConfigService.getBoolean(SystemConfigService.KEY_DORIS_STREAM_LOAD_ENABLED,
                SystemConfigService.DEFAULT_DORIS_STREAM_LOAD_ENABLED);
        boolean dsEnabled = config.path("useStreamLoad").asBoolean(true);
        if (!globalEnabled || !dsEnabled) {
            // 显式记录回退原因，便于确认开关是否生效（此前静默回退，无法判断走了哪条通道）
            log.info("Doris Stream Load 未启用（global={}, useStreamLoad={}），回退 JDBC 批量 INSERT",
                    globalEnabled, dsEnabled);
            return false;
        }
        String host = config.path("host").asText("").trim();
        if (host.isEmpty() && config.has("url")) {
            host = extractHostFromJdbcUrl(config.get("url").asText());
        }
        if (host.isEmpty()) {
            log.warn("Doris 数据源缺少 host，无法使用 Stream Load，回退 JDBC");
            return false;
        }
        // httpPort 优先取数据源 configJson（不同集群端口不同），否则回退系统配置，再回退 8030
        int httpPort = config.path("httpPort").asInt(config.path("feHttpPort").asInt(
                systemConfigService.getInt(SystemConfigService.KEY_DORIS_STREAM_LOAD_HTTP_PORT,
                        SystemConfigService.DEFAULT_DORIS_STREAM_LOAD_HTTP_PORT)));
        String username = config.path("username").asText("root");
        String password = config.path("password").asText("");

        String[] parts = job.getPhysicalTableName().split("\\.", 2);
        String db = parts.length == 2 ? parts[0] : config.path("database").asText("");
        String table = parts.length == 2 ? parts[1] : job.getPhysicalTableName();

        log.info("Doris Stream Load 开始: host={}, httpPort={}, 目标表={}.{}", host, httpPort, db, table);

        DorisStreamLoader loader = new DorisStreamLoader(host, httpPort, db, table, username, password,
                "ontomind_" + job.getId(),
                systemConfigService.getInt(SystemConfigService.KEY_DORIS_STREAM_LOAD_CHUNK_MB,
                        SystemConfigService.DEFAULT_DORIS_STREAM_LOAD_CHUNK_MB) * 1024 * 1024,
                objectMapper);

        int imported = 0;
        try (java.io.InputStream inputStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
            if ("EXCEL".equalsIgnoreCase(fileUpload.getFileType())) {
                JsonNode fileCfg = parseConfig(job.getConfigJson());
                boolean hasHeader = fileCfg.path("hasHeader").asBoolean(true);
                int headerIdx = fileCfg.path("headerRowIndex").asInt(0);
                int[] importedRef = {0};
                boolean[] cancelled = {false};
                ExcelStreamReader.forEachRow(inputStream, job.getSheetName(), (rowIndex, rowValues) -> {
                    if (hasHeader && rowIndex == headerIdx) return;
                    if (Boolean.TRUE.equals(cancelFlags.get(job.getId()))) { cancelled[0] = true; throw new ExcelStreamReader.StopSignal(); }

                    String[] values = new String[sanitizedColumns.size()];
                    boolean hasData = false;
                    for (int i = 0; i < sanitizedColumns.size(); i++) {
                        int src = sourceIndex[i];
                        String val = src < rowValues.size() ? rowValues.get(src) : "";
                        if (!val.isEmpty()) hasData = true;
                        values[i] = val;
                    }
                    if (!hasData) return;
                    int flushed = loader.addRow(values);
                    if (flushed > 0) { importedRef[0] += flushed; updateProgress(job, importedRef[0]); }
                });
                if (cancelled[0]) return true;
                imported += importedRef[0];
            } else if ("CSV".equalsIgnoreCase(fileUpload.getFileType())) {
                JsonNode fileCfg = parseConfig(fileUpload.getConfigJson());
                JsonNode jobCfg = parseConfig(job.getConfigJson());
                char delimiter = fileCfg.path("delimiter").asText(",").charAt(0);
                String encoding = fileCfg.path("encoding").asText(null);
                // hasHeader 以导入配置为准（可切换「首行是否表头」），缺省回退文件配置
                boolean hasHeader = jobCfg.path("hasHeader").asBoolean(fileCfg.path("hasHeader").asBoolean(true));
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        CsvCharsetDetector.openAutoDetectReader(inputStream, encoding));
                     org.apache.commons.csv.CSVParser parser = org.apache.commons.csv.CSVFormat.newFormat(delimiter)
                             .withIgnoreEmptyLines(true).withTrim(true).withQuote('"').parse(reader)) {
                    boolean isFirst = true;
                    for (org.apache.commons.csv.CSVRecord record : parser) {
                        if (isFirst && hasHeader) { isFirst = false; continue; }
                        isFirst = false;
                        if (Boolean.TRUE.equals(cancelFlags.get(job.getId()))) return true;

                        String[] values = new String[sanitizedColumns.size()];
                        for (int i = 0; i < sanitizedColumns.size(); i++) {
                            int src = sourceIndex[i];
                            values[i] = src < record.size() ? record.get(src) : null;
                        }
                        int flushed = loader.addRow(values);
                        if (flushed > 0) { imported += flushed; updateProgress(job, imported); }
                    }
                }
            } else if ("TEXT".equalsIgnoreCase(fileUpload.getFileType())) {
                JsonNode fileCfg = parseConfig(fileUpload.getConfigJson());
                String encoding = fileCfg.path("encoding").asText(null);
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        CsvCharsetDetector.openAutoDetectReader(inputStream, encoding))) {
                    String line;
                    // 与 JDBC 的 TEXT 导入路径及 parseFile 的 findCsvStartLine 语义保持一致：
                    // 跳过前导非 CSV 行（标题行），并把第一条多列 CSV 行当作表头跳过；
                    // 分隔符在逗号/制表符之间自动探测。此前 Stream Load 的 TEXT 路径只跳过
                    // 首行、且只按逗号解析，遇到「标题行 + 表头」的 .txt 会把表头当数据行导入，
                    // 命中目标表非空列（如 seq_no）导致 "[DATA_QUALITY_ERROR]too many filtered rows"。
                    boolean isCsvLike = sanitizedColumns.size() > 1;
                    boolean foundHeader = false;
                    while ((line = reader.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        if (Boolean.TRUE.equals(cancelFlags.get(job.getId()))) return true;

                        if (isCsvLike) {
                            List<String> raw = parseCsvLine(line, ',');
                            if (raw.size() <= 1) {
                                raw = parseCsvLine(line, '\t');
                            }
                            boolean isCsvRow = raw.size() > 1;

                            if (!foundHeader) {
                                if (isCsvRow) {
                                    foundHeader = true; // 第一条多列 CSV 行 = 表头
                                }
                                continue; // 跳过标题行与表头
                            }
                            if (!isCsvRow) continue; // 跳过表头之后的非 CSV 行（如尾部说明）

                            String[] values = new String[sanitizedColumns.size()];
                            for (int i = 0; i < sanitizedColumns.size(); i++) {
                                int src = sourceIndex[i];
                                values[i] = src < raw.size() && raw.get(src) != null ? raw.get(src).trim() : null;
                            }
                            int flushed = loader.addRow(values);
                            if (flushed > 0) { imported += flushed; updateProgress(job, imported); }
                        } else {
                            // 纯文本：整行作为单列
                            String[] values = new String[sanitizedColumns.size()];
                            values[0] = line;
                            int flushed = loader.addRow(values);
                            if (flushed > 0) { imported += flushed; updateProgress(job, imported); }
                        }
                    }
                }
            }
        }

        imported += loader.flush();
        updateProgress(job, imported);
        job.setTotalRows(imported);
        log.info("Doris Stream Load 完成: rows={}, table={}", imported, job.getPhysicalTableName());
        return true;
    }

    /** 从 jdbc:mysql://host:port/db 中提取 host（供缺少 host 字段的 url 型配置回退使用）。 */
    private static String extractHostFromJdbcUrl(String url) {
        if (url == null) return "";
        int scheme = url.indexOf("://");
        if (scheme < 0) return "";
        String rest = url.substring(scheme + 3);
        int slash = rest.indexOf('/');
        if (slash >= 0) rest = rest.substring(0, slash);
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        int colon = rest.lastIndexOf(':');
        return colon > 0 ? rest.substring(0, colon) : rest;
    }

    /**
     * 用 Apache Commons CSV 解析单行，正确处理引号包裹的逗号（与 .csv 导入路径同解析器）。
     * TEXT 型文件（.txt/.bin）若实为逗号/制表符分隔内容，字段里的逗号必须用引号包裹；
     * 此前用 String.split(",") 会把引号内的逗号误当分隔符，把单个单元格拆成多列，导致导入后数据错列。
     */
    private static List<String> parseCsvLine(String line, char delimiter) {
        try (org.apache.commons.csv.CSVParser parser = org.apache.commons.csv.CSVFormat.newFormat(delimiter)
                .withQuote('"')
                .parse(new java.io.StringReader(line))) {
            java.util.Iterator<org.apache.commons.csv.CSVRecord> it = parser.iterator();
            if (!it.hasNext()) {
                return List.of();
            }
            List<String> fields = new ArrayList<>();
            for (String v : it.next()) {
                fields.add(v);
            }
            return fields;
        } catch (java.io.IOException e) {
            // StringReader 不会抛 IOException，兜底整行作为单字段，避免解析异常中断导入
            return List.of(line);
        }
    }

    /**
     * 将单元格字符串编码为 Doris Stream Load 的 CSV 字段。
     * \N 表示 NULL；含列分隔符(,)/enclose 字符(")/行分隔符(\n,\r)/escape 字符(\) 的字段加引号，
     * 并按 Doris 的 escape='\\' 约定转义：反斜杠 → \\，双引号 → \"（先转义反斜杠，再转义引号）。
     * 这样引号内的逗号/换行/引号/反斜杠都不会被 Doris 误拆或误转义。
     */
    private static String dorisCsvField(String v) {
        if (v == null || v.isEmpty()) {
            return "\\N";
        }
        if (v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0
                || v.indexOf('\r') >= 0 || v.indexOf('\\') >= 0) {
            return '"' + v.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
        }
        return v;
    }

    /** Doris Stream Load 分块上传器：行 → CSV 缓冲 → HTTP PUT 到 /api/{db}/{table}/_stream_load。 */
    private static final class DorisStreamLoader {
        private static final HttpClient HTTP = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .version(HttpClient.Version.HTTP_1_1)
                .build();

        private final String url;
        private final String authHeader;
        private final String labelPrefix;
        private final int chunkBytes;
        private final ObjectMapper objectMapper;

        private final StringBuilder buffer = new StringBuilder();
        private int bufferedBytes = 0;
        private int bufferedRows = 0;
        private int labelSeq = 0;

        DorisStreamLoader(String host, int port, String db, String table,
                          String username, String password, String labelPrefix, int chunkBytes,
                          ObjectMapper objectMapper) {
            this.url = "http://" + host + ":" + port + "/api/" + db + "/" + table + "/_stream_load";
            this.authHeader = "Basic " + Base64.getEncoder()
                    .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
            this.labelPrefix = labelPrefix;
            this.chunkBytes = chunkBytes;
            this.objectMapper = objectMapper;
        }

        /** 追加一行；若达到分块大小则触发上传，返回本次上传实际导入的行数（0 表示未触发）。 */
        int addRow(String[] values) throws Exception {
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < values.length; i++) {
                if (i > 0) line.append(',');
                line.append(dorisCsvField(values[i]));
            }
            line.append('\n');
            String s = line.toString();
            buffer.append(s);
            bufferedBytes += s.getBytes(StandardCharsets.UTF_8).length;
            bufferedRows++;
            if (bufferedBytes >= chunkBytes) {
                return flush();
            }
            return 0;
        }

        /** 上传当前缓冲，返回实际导入行数。 */
        int flush() throws Exception {
            if (bufferedRows == 0) return 0;
            byte[] body = buffer.toString().getBytes(StandardCharsets.UTF_8);
            buffer.setLength(0);
            bufferedBytes = 0;
            int fallbackRows = bufferedRows;
            bufferedRows = 0;

            String label = labelPrefix + "_" + labelSeq++ + "_" + System.currentTimeMillis();
            HttpResponse<String> resp;
            try {
                resp = sendWithRedirect(label, body);
            } catch (IOException e) {
                throw new BusinessException("无法连接 Doris Stream Load 端点 " + url
                        + "，请检查数据源的 host 以及 http-port 配置（数据源 configJson 或系统配置 doris.stream-load.http-port），"
                        + "或到系统配置关闭 doris.stream-load.enabled 回退 JDBC 导入: " + e.getMessage(), e);
            }
            return checkResponse(resp, label, fallbackRows);
        }

        /**
         * 发送 Stream Load 请求并跟随 Doris FE 的 307 重定向。
         * FE 收到 PUT 后会 307 重定向到 BE 节点（官方 curl 示例需 --location-trusted 跟随）。
         * 关键：开启 Expect: 100-continue，让 FE 在读取请求体之前就返回 307/100；
         * 否则 JDK HttpClient 会先把整个 body 写过去，FE 却已重定向并关闭连接，
         * 触发 "Broken pipe" 并最终表现为 "chunked transfer encoding, state: READING_DATA"。
         */
        private HttpResponse<String> sendWithRedirect(String label, byte[] body) throws IOException, InterruptedException {
            HttpResponse<String> resp = HTTP.send(buildRequest(url, label, body), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int redirects = 0;
            while (isRedirect(resp.statusCode()) && redirects < 3) {
                String location = resp.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    break;
                }
                URI target = URI.create(location);
                if (!target.isAbsolute()) {
                    target = URI.create(url).resolve(target);
                }
                // Doris FE 会把凭据回显进 Location（如 http://root:pass@be:8040/...），
                // 剥离 userinfo（Authorization 头已单独携带），避免 JDK HttpClient 对 URI userinfo 的处理差异。
                if (target.getUserInfo() != null) {
                    target = URI.create(target.toString().replace(target.getUserInfo() + "@", ""));
                }
                log.info("Doris Stream Load 307 重定向到 {}", target);
                resp = HTTP.send(buildRequest(target.toString(), label, body), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                redirects++;
            }
            return resp;
        }

        private HttpRequest buildRequest(String endpoint, String label, byte[] body) {
            return HttpRequest.newBuilder(URI.create(endpoint))
                    .header("Authorization", authHeader)
                    .header("format", "csv")
                    .header("column_separator", ",")
                    // 显式指定 enclose/escape：部分 Doris 版本默认 enclose 为空，导致 dorisCsvField 为
                    // 含逗号字段加的引号被当普通字符，逗号仍被误当列分隔符拆成多列（JDBC 逐列绑定不受影响，
                    // 故此前只有 Stream Load 导入报错）。escape 用反斜杠，与 dorisCsvField 的转义约定一致。
                    .header("enclose", "\"")
                    .header("escape", "\\")
                    // 不发送 columns 头：其值须为目标表物理列名，而列名含中文/括号/连字符等非 ASCII 字符，
                    // JDK HttpClient 会直接抛 "invalid header value"（且 Doris 对 columns 头不做 URL 解码，
                    // 百分号编码亦无法绕过）。文件列始终按 sanitizedColumns（= 目标表物理列顺序）写入，
                    // 缺省 columns 时 Doris 按位置一一映射，效果与显式 identity 映射等价，故省略。
                    .header("label", label)
                    .header("strict_mode", "false")
                    .header("Content-Type", "text/plain; charset=UTF-8")
                    .timeout(Duration.ofMinutes(10))
                    .expectContinue(true)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
        }

        private static boolean isRedirect(int status) {
            return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
        }

        private int checkResponse(HttpResponse<String> resp, String label, int fallbackRows) throws Exception {
            String body = resp.body();
            String bodyForLog = body == null ? "" : body;
            if (bodyForLog.length() > 2000) {
                bodyForLog = bodyForLog.substring(0, 2000);
            }
            try {
                JsonNode root = objectMapper.readTree(body);
                String status = root.path("Status").asText("");
                if ("Success".equalsIgnoreCase(status)) {
                    return root.path("NumberLoadedRows").asInt(fallbackRows);
                }
                // Doris 返回非 Success：把原始 body 一并带出，避免 Status/Message 都为空时看不到拒绝原因
                log.warn("Doris Stream Load 失败响应: label={}, HTTP={}, body={}", label, resp.statusCode(), bodyForLog);
                String message = root.path("Message").asText("");
                StringBuilder err = new StringBuilder("Doris Stream Load 失败(label=").append(label)
                        .append(", HTTP ").append(resp.statusCode()).append(")");
                if (!message.isBlank()) {
                    err.append(": ").append(message);
                }
                err.append("; 响应: ").append(bodyForLog);
                throw new BusinessException(err.toString());
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                log.warn("Doris Stream Load 响应解析失败: label={}, HTTP={}, body={}", label, resp.statusCode(), bodyForLog);
                throw new BusinessException("Doris Stream Load 响应解析失败(label=" + label + ", HTTP " + resp.statusCode() + "): " + bodyForLog, e);
            }
        }
    }

    // ==================== VirtualTable 创建 ====================

    private String createVirtualTable(DataImportJob job, FileUpload fileUpload,
                                       TableSchema schema, List<String> sanitizedColumns) {
        // 解析物理表名：fd.fd_xxx_Sheet1 → schema="fd", table="fd_xxx_Sheet1"
        String[] parts = job.getPhysicalTableName().split("\\.");
        String schemaName = parts.length > 1 ? parts[0] : IMPORTED_SCHEMA;
        String tableName = parts.length > 1 ? parts[1] : parts[0];

        // 更新 schema 中的列名为实际物理列名
        List<TableSchema.ColumnSchema> updatedColumns = new ArrayList<>();
        for (int i = 0; i < schema.getColumns().size(); i++) {
            TableSchema.ColumnSchema original = schema.getColumns().get(i);
            TableSchema.ColumnSchema updated = TableSchema.ColumnSchema.builder()
                    .name(sanitizedColumns.get(i))
                    .type(original.getType())
                    .nullable(true)
                    .comment(original.getComment())
                    .build();
            updatedColumns.add(updated);
        }

        try {
            String sourceRefJson = objectMapper.writeValueAsString(
                    Map.of("schema", schemaName, "table", tableName));

            String schemaJson = objectMapper.writeValueAsString(
                    TableSchema.builder()
                            .tableName(tableName)
                            .schema(schemaName)
                            .columns(updatedColumns)
                            .primaryKey(schema.getPrimaryKey() != null ? schema.getPrimaryKey() : List.of())
                            .foreignKeys(new ArrayList<>())
                            .build());

            VirtualTable vt = VirtualTable.builder()
                    .tenantId(fileUpload.getTenantId())
                    .datasourceId(job.getDatasourceId())
                    .name(fileUpload.getOriginalFilename() != null
                            ? fileUpload.getOriginalFilename().replaceAll("\\.[^.]*$", "")
                            : tableName)
                    .sourceRefJson(sourceRefJson)
                    .schemaJson(schemaJson)
                    .refreshPolicy(VirtualTable.RefreshPolicy.manual)
                    .build();

            vt = virtualTableRepository.save(vt);
            log.info("虚拟表创建成功: id={}, name={}", vt.getId(), vt.getName());
            return vt.getId();
        } catch (Exception e) {
            log.error("创建虚拟表失败", e);
            throw new BusinessException("创建虚拟表失败: " + e.getMessage());
        }
    }

    // ==================== 辅助方法 ====================

    private void updateProgress(DataImportJob job, int importedRows) {
        job.setImportedRows(importedRows);
        Integer totalRows = job.getTotalRows();
        boolean indeterminate = totalRows == null || totalRows <= 0;
        double pct = indeterminate
                ? 0.0
                : Math.min(100.0, (double) importedRows / totalRows * 100.0);
        job.setProgressPercent(pct);

        // 进度回写节流：总行数确定（预览已统计）时每 5% 一桶落库；
        // 总行数不确定（未传 totalRows 的兜底）时每 1000 行一档，避免每个批次都写元数据库。
        int bucket = indeterminate ? importedRows / 1000 : (int) (pct / 5.0);
        Integer lastBucket = lastPersistedProgress.get(job.getId());
        boolean persist = lastBucket == null || bucket != lastBucket || pct >= 100.0;
        if (persist) {
            lastPersistedProgress.put(job.getId(), bucket);
            importJobRepository.save(job);
        }
        log.debug("导入进度: jobId={}, {}/{}", job.getId(), importedRows, totalRows);
    }

    private void cleanupFailedImport(DataImportJob job) {
        // 删除已创建的物理表（仅在非追加模式时删除，追加模式不创建新表）
        // 注意：不仅取消时需要清理，任何导入失败（如 finalizeImport 抛异常）都应清理孤儿表
        if (!isAppendMode(job.getConfigJson())) {
            try {
                String tableName = validateTableName(job.getPhysicalTableName());
                jdbcTemplate.execute("DROP TABLE IF EXISTS " + quoteQualifiedName(tableName));
                log.info("已清理物理表: {}", job.getPhysicalTableName());
            } catch (Exception e) {
                log.warn("清理物理表失败: {}", job.getPhysicalTableName(), e);
            }
        }
    }

    /**
     * 判断是否为追加模式
     */
    private boolean isAppendMode(String configJson) {
        if (configJson == null || configJson.isEmpty()) return false;
        try {
            JsonNode config = objectMapper.readTree(configJson);
            return config.path("appendMode").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 从前端 importMode 字段判断是否为追加模式
     */
    private boolean isImportModeAppend(String configJson) {
        if (configJson == null || configJson.isEmpty()) return false;
        try {
            JsonNode config = objectMapper.readTree(configJson);
            String mode = config.path("importMode").asText("create");
            return "append".equalsIgnoreCase(mode);
        } catch (Exception e) {
            return false;
        }
    }

    private StorageStrategy resolveStorageStrategy(FileUpload fileUpload) {
        if (fileUpload.getStorageType() != null) {
            return storageStrategyFactory.getStrategy(
                    StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        }
        return storageStrategyFactory.getDefaultStrategy();
    }

    private FileUpload getFileUpload(String fileUploadId) {
        return fileUploadRepository.findById(fileUploadId)
                .orElseThrow(() -> new NotFoundException("文件不存在: " + fileUploadId));
    }

    private JsonNode parseConfig(String configJson) {
        if (configJson == null || configJson.isEmpty()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(configJson);
        } catch (Exception e) {
            log.warn("解析配置JSON失败: {}", e.getMessage());
            return objectMapper.createObjectNode();
        }
    }

    private int getBatchSize(String configJson) {
        JsonNode config = parseConfig(configJson);
        return config.path("batchSize").asInt(DEFAULT_BATCH_SIZE);
    }

    private List<String> getExcludedColumns(String configJson) {
        JsonNode config = parseConfig(configJson);
        JsonNode arr = config.get("excludedColumns");
        if (arr != null && arr.isArray()) {
            List<String> result = new ArrayList<>();
            for (JsonNode node : arr) {
                result.add(node.asText());
            }
            return result;
        }
        return List.of();
    }

    private String getCustomTableName(String configJson) {
        JsonNode config = parseConfig(configJson);
        String name = config.path("customTableName").asText(null);
        return (name != null && !name.isBlank()) ? name : null;
    }
}
