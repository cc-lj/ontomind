package com.ontomind.connector.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.common.util.DbTypeUtil;
import com.ontomind.common.util.JdbcConnectionUtil;
import com.ontomind.common.util.SqlStatementGuard;
import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.model.PkOverride;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.repository.DataSourceRepository;
import com.ontomind.connector.repository.PkOverrideRepository;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.iam.DatasourceGuard;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 数据源服务实现
 * 支持 JDBC 数据源的连接测试和表发现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataSourceServiceImpl implements DataSourceService {

    private final DataSourceRepository dataSourceRepository;
    private final PkOverrideRepository pkOverrideRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final SystemConfigService systemConfigService;
    private final DatasourceGuard datasourceGuard;

    /**
     * MySQL 系统库：跨库枚举表时要排除，避免把 information_schema 等系统表扫进来。
     */
    private static final Set<String> MYSQL_SYSTEM_CATALOGS = Set.of(
            "information_schema", "performance_schema", "mysql", "sys");

    /** keyset 分页每页预取行数：Oracle 默认 rowPrefetch=10 会造成海量网络往返，这里一次预取更多行 */
    private static final int KEYSET_FETCH_SIZE = 1000;
    /** JDBC 查询超时（秒），避免慢查询无限期阻塞 */
    private static final int KEYSET_QUERY_TIMEOUT_SECONDS = 120;
    /** 表元数据缓存 TTL：避免 keyset 分页每页重复执行 getPrimaryKeys/getColumns */
    private static final long TABLE_META_CACHE_TTL_MS = 5 * 60 * 1000L;
    /** discoverTables 整库发现结果缓存 TTL：getDataSourceInfo 会被前端 Step1/Step2、Python agent 反复调用 */
    private static final long DISCOVER_CACHE_TTL_MS = 5 * 60 * 1000L;

    /** 表元数据缓存：key = datasourceId|schema|tableName */
    private final Map<String, CachedTableMeta> tableMetaCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** discoverTables 整库发现结果缓存：key = datasourceId，避免每次 getDataSourceInfo 都全量扫描 Oracle ALL_* 视图 */
    private final Map<String, CachedDiscover> discoverCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** discoverTableSummaries 轻量摘要结果缓存：与 discoverCache 分离，表列表分页只命中轻量结果 */
    private final Map<String, CachedDiscover> summaryDiscoverCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** Oracle 轻量发现的外键跳过阈值：表数超过该值时跳过 ALL_CONSTRAINTS 双自关联外键查询（超大源通常未建外键约束，代价高且几乎无结果） */
    private static final int ORACLE_FK_SKIP_THRESHOLD = 5000;

    /** 缓存整库表发现结果（表名、列、主外键、注释），TTL 内复用 */
    private static final class CachedDiscover {
        final List<TableSchema> tables;
        final long createdAt;
        CachedDiscover(List<TableSchema> tables) {
            this.tables = tables;
            this.createdAt = System.currentTimeMillis();
        }
        boolean expired() {
            return System.currentTimeMillis() - createdAt > DISCOVER_CACHE_TTL_MS;
        }
    }

    /** 缓存表元数据：列名顺序列表、列名(小写)->SQL类型、列名(小写)->原始类型名(TYPE_NAME)、主键列列表 */
    private static final class CachedTableMeta {
        final List<String> columns;
        final Map<String, Integer> columnTypes;
        final Map<String, String> columnTypeNames;
        final List<String> pkColumns;
        final long createdAt;
        CachedTableMeta(List<String> columns, Map<String, Integer> columnTypes, Map<String, String> columnTypeNames,
                List<String> pkColumns) {
            this.columns = columns;
            this.columnTypes = columnTypes;
            this.columnTypeNames = columnTypeNames;
            this.pkColumns = pkColumns;
            this.createdAt = System.currentTimeMillis();
        }
        boolean expired() {
            return System.currentTimeMillis() - createdAt > TABLE_META_CACHE_TTL_MS;
        }
    }

    /**
     * 带缓存获取表元数据（列名、SQL 类型、主键列）。keyset 分页每页都会请求一次，
     * Oracle 的 getPrimaryKeys/getColumns 会扫描 ALL_* 视图，代价昂贵，是分页超时的重要放大因素。
     */
    private CachedTableMeta getCachedTableMeta(DataSource ds, Connection conn, SchemaContainer c,
            String dbType, String schema, String tableName) throws SQLException {
        String cacheKey = ds.getId() + "|" + (schema == null ? "" : schema) + "|" + tableName;
        CachedTableMeta cached = tableMetaCache.get(cacheKey);
        if (cached != null && !cached.expired()) {
            return cached;
        }

        DatabaseMetaData meta = conn.getMetaData();
        List<String> pkColumns;
        List<Map<String, Object>> colInfo;
        if (DbTypeUtil.isInformationSchemaDialect(dbType)) {
            // Doris / StarRocks / OceanBase MySQL 模式走 information_schema.columns 直查：
            // getPrimaryKeys 会触发 SHOW KEYS、getColumns 通配符兼容差，用 COLUMN_KEY 识别主键列
            // （与各数据库的 getXxxTableSchema 口径一致），否则主键判空会退化成 OFFSET 分页、复合主键无法 keyset 展开。
            DorisKeysetMeta dm = getDorisKeysetMeta(conn, ds, schema, tableName, dbType);
            colInfo = dm.columns();
            pkColumns = dm.pkColumns();
        } else {
            pkColumns = new ArrayList<>();
            try (ResultSet rs = meta.getPrimaryKeys(c.catalog(), c.schema(), tableName)) {
                while (rs.next()) {
                    pkColumns.add(rs.getString("COLUMN_NAME"));
                }
            } catch (SQLException e) {
                log.debug("获取主键信息不支持，跳过: {}", e.getMessage());
            }

            if ("clickhouse".equals(dbType)) {
                colInfo = getClickHouseKeysetColumns(conn, ds, schema, tableName);
            } else {
                colInfo = new ArrayList<>();
                try (ResultSet rs = meta.getColumns(c.catalog(), c.schema(), tableName, "%")) {
                    while (rs.next()) {
                        Map<String, Object> info = new LinkedHashMap<>();
                        info.put("name", rs.getString("COLUMN_NAME"));
                        info.put("sqlType", rs.getInt("DATA_TYPE"));
                        info.put("typeName", rs.getString("TYPE_NAME"));
                        colInfo.add(info);
                    }
                }
            }
        }

        List<String> columns = new ArrayList<>();
        Map<String, Integer> columnTypes = new java.util.HashMap<>();
        Map<String, String> columnTypeNames = new java.util.HashMap<>();
        for (Map<String, Object> info : colInfo) {
            String colName = (String) info.get("name");
            if (colName == null || colName.isEmpty()) {
                continue;
            }
            columns.add(colName);
            String lower = colName.toLowerCase(Locale.ROOT);
            columnTypes.put(lower, (Integer) info.get("sqlType"));
            String typeName = (String) info.get("typeName");
            if (typeName != null && !typeName.isEmpty()) {
                columnTypeNames.put(lower, typeName);
            }
        }

        // 手工主键覆盖优先于自动识别（含列存在性校验：覆盖列被删则回退自动）
        Set<String> colNames = columns.stream().map(col -> col.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        List<String> effectivePk = resolvePkColumns(ds.getId(), schema, tableName, pkColumns, colNames);

        CachedTableMeta built = new CachedTableMeta(columns, columnTypes, columnTypeNames, effectivePk);
        tableMetaCache.put(cacheKey, built);
        return built;
    }

    /** 返回参与 SELECT 的列。此前按类型剔除大对象列；现所有列类型均可处理（字符 CLOB 有界读、二进制 base64、
     *  BFILE 反射取定位器），故不再剔除。保留 columnTypes/columnTypeNames 参数以备未来需按类型过滤。 */
    private List<String> buildSelectColumns(List<String> columns, Map<String, Integer> columnTypes,
            Map<String, String> columnTypeNames) {
        return columns;
    }

    /** 列投影：把待查询列收窄到映射/join 实际引用的列（∪ 主键 ∪ 时间过滤列），降低宽表 SELECT 与 CSV 体积。
     *  projectColumns 为空、或投影后为空（说明引用的列名与表真实列名对不上）时回退全列，保证不因投影缺列丢三元组。 */
    private List<String> applyColumnProjection(List<String> columns, Set<String> projectColumns,
            List<String> pkColumns, String updatedCol) {
        if (projectColumns == null || projectColumns.isEmpty()) {
            return columns;
        }
        Set<String> wanted = new LinkedHashSet<>(projectColumns);
        if (pkColumns != null) wanted.addAll(pkColumns);
        if (updatedCol != null && !updatedCol.isEmpty()) wanted.add(updatedCol);
        Set<String> wantedLower = new HashSet<>();
        for (String w : wanted) wantedLower.add(w.toLowerCase(Locale.ROOT));
        List<String> filtered = new ArrayList<>();
        for (String c : columns) {
            if (wantedLower.contains(c.toLowerCase(Locale.ROOT))) filtered.add(c);
        }
        return filtered.isEmpty() ? columns : filtered;
    }

    private boolean isLobType(int sqlType) {
        return sqlType == Types.BLOB || sqlType == Types.CLOB || sqlType == Types.NCLOB
                || sqlType == Types.LONGVARBINARY || sqlType == Types.LONGVARCHAR
                || sqlType == Types.LONGNVARCHAR || sqlType == Types.SQLXML;
    }

    /** 字符大对象的 JDBC 类型：放行但读取时按上限有界截断（Clob 懒加载 / 部分驱动把 TEXT 族物化成 String）。 */
    private static boolean isCharLobType(int sqlType) {
        return sqlType == Types.CLOB || sqlType == Types.NCLOB
                || sqlType == Types.LONGVARCHAR || sqlType == Types.LONGNVARCHAR
                || sqlType == Types.SQLXML;
    }

    /**
     * 任意大对象（字符+二进制）判定：画像采样/列元数据 lob 标记用。优先按原始类型名(TYPE_NAME)区分，
     * 无类型名时回退 JDBC 类型黑名单。
     *
     * <p>之所以不能只看 DATA_TYPE：MySQL 家族（mysql/mariadb/doris 走 MySQL 协议）驱动把
     * TEXT 与 LONGTEXT 都上报成 {@code Types.LONGVARCHAR}，光看整数会把普通 TEXT(64KB) 误杀。
     * 按类型名精确区分后，只有真正的巨列（blob 全族 / mediumtext+ / longtext / clob / long raw）才标记为 lob。
     */
    private boolean isAnyLobColumn(Integer sqlType, String typeName) {
        if (normalizeTypeName(typeName) != null) {
            return isLobTypeName(typeName);
        }
        return sqlType != null && isLobType(sqlType);
    }

    /** 任意大对象（字符+二进制）按原始类型名判定（内部归一化）。 */
    private boolean isLobTypeName(String rawTypeName) {
        String tn = normalizeTypeName(rawTypeName);
        if (tn == null) {
            return false;
        }
        return switch (tn) {
            // 二进制大对象（MySQL/Doris/PG/Oracle/DM 等）
            case "blob", "tinyblob", "mediumblob", "longblob",
                 // MySQL 巨文本（TEXT/TINYTEXT 放行，普通文本列）
                 "mediumtext", "longtext",
                 // Oracle/达梦 字符/文件大对象
                 "clob", "nclob", "bfile", "long", "long raw",
                 // 其它驱动可能上报的巨列名
                 "long varchar", "long nvarchar", "long varbinary", "image", "sqlxml" -> true;
            default -> false;
        };
    }

    /** 类型名归一化：小写、去 Nullable(...) 包装、去 unsigned 修饰、去长度/精度后缀（varchar(255)→varchar）。 */
    private String normalizeTypeName(String typeName) {
        if (typeName == null) {
            return null;
        }
        String t = typeName.toLowerCase(Locale.ROOT).trim();
        if (t.startsWith("nullable(") && t.endsWith(")")) {
            t = t.substring("nullable(".length(), t.length() - 1).trim();
        }
        t = t.replace(" unsigned", "").replace(" signed", "");
        int paren = t.indexOf('(');
        if (paren >= 0) {
            t = t.substring(0, paren).trim();
        }
        return t.isEmpty() ? null : t;
    }

    /** 字符大对象单值读取上限（字符数），走 application.yml 配置下发。 */
    private int lobMaxChars() {
        return systemConfigService.getInt(
                SystemConfigService.KEY_DATASOURCE_LOB_MAX_CHARS,
                SystemConfigService.DEFAULT_DATASOURCE_LOB_MAX_CHARS);
    }

    /**
     * 大对象值有界读取：把 getObject 取出的值归一化为有界字符串，防止单行巨值(CLOB/LONGTEXT)拖垮流式读/CSV 导出。
     * Clob/Blob/byte[]/SQLXML 的 Java 类型本身就说明是大对象；String 只有 sqlType 是字符大对象时才有界截断，
     * 避免误伤普通 varchar/text（如 PG 无上限 text 列）。其它类型（数值/时间）原样返回以保留类型语义。
     */
    private static Object cellValue(Object v, int maxChars, int sqlType) {
        if (v == null) {
            return null;
        }
        // 布尔列统一成 XSD 词法：驱动可能返回 Boolean / 0-1 数字 / t-f / Y-N 字符串
        if (sqlType == Types.BOOLEAN || sqlType == Types.BIT) {
            String b = booleanCell(v);
            if (b != null) {
                return b;
            }
        }
        // 浮点特殊值：Java 的 Infinity 不是 xsd:double/float 词法（应为 INF/-INF）
        if (v instanceof Double d && (d.isInfinite() || d.isNaN())) {
            return d.isNaN() ? "NaN" : (d > 0 ? "INF" : "-INF");
        }
        if (v instanceof Float f && (f.isInfinite() || f.isNaN())) {
            return f.isNaN() ? "NaN" : (f > 0 ? "INF" : "-INF");
        }
        if (v instanceof Clob c) {
            try {
                long len = c.length();
                int read = (int) Math.min(len, maxChars);
                return read <= 0 ? "" : c.getSubString(1, read);
            } catch (SQLException e) {
                return null;
            }
        }
        if (v instanceof Blob b) {
            try {
                long len = b.length();
                int read = (int) Math.min(len, maxChars);
                return read <= 0 ? "" : java.util.Base64.getEncoder().encodeToString(b.getBytes(1, read));
            } catch (SQLException e) {
                return null;
            }
        }
        if (v instanceof byte[] ba) {
            // MySQL BIT(1) 以 byte[] 返回、语义是布尔；仅 0/1 视为布尔，BIT(n>1) 的其它值仍按二进制编码，
            // 避免把小整数位串（如 BIT(3)=5）错误压成 "1"。
            if (sqlType == Types.BIT && ba.length == 1 && (ba[0] == 0 || ba[0] == 1)) {
                return ba[0] == 0 ? "0" : "1";
            }
            byte[] cut = ba.length > maxChars ? java.util.Arrays.copyOf(ba, maxChars) : ba;
            return java.util.Base64.getEncoder().encodeToString(cut);
        }
        if (v instanceof SQLXML x) {
            try {
                String s = x.getString();
                return s != null && s.length() > maxChars ? s.substring(0, maxChars) : s;
            } catch (SQLException e) {
                return null;
            }
        }
        if (v instanceof String s && isCharLobType(sqlType) && s.length() > maxChars) {
            return s.substring(0, maxChars);
        }
        // Oracle BFILE：文件定位器（目录别名 + 文件名），真实内容在库外。其 JDBC 类型为 OracleTypes.BFILE = -13
        // （标准 Types 无此值，Oracle 驱动唯一占用），用反射取 getDirAlias()/getName() 拼路径串，
        // 避免引入 Oracle 驱动编译依赖；反射失败则返回 null。
        if (sqlType == -13) {
            try {
                java.lang.reflect.Method getDirAlias = v.getClass().getMethod("getDirAlias");
                java.lang.reflect.Method getName = v.getClass().getMethod("getName");
                Object dir = getDirAlias.invoke(v);
                Object name = getName.invoke(v);
                String dirStr = dir == null ? "" : String.valueOf(dir);
                String nameStr = name == null ? "" : String.valueOf(name);
                return dirStr.isEmpty() ? nameStr : dirStr + "/" + nameStr;
            } catch (Exception e) {
                return null;
            }
        }
        return v;
    }

    /** 布尔列归一化：Boolean / 0-1 数字 / t-f、Y-N、是-否 字符串 → "true"/"false"；无法识别返回 null 走原逻辑。 */
    private static String booleanCell(Object v) {
        if (v instanceof Boolean b) {
            return b ? "true" : "false";
        }
        if (v instanceof Number n) {
            long l = n.longValue();
            if (l == 0) return "false";
            if (l == 1) return "true";
            return null; // BIT(n>1)/其它数值不是布尔，按原值序列化
        }
        if (v instanceof String s) {
            switch (s.strip().toLowerCase()) {
                case "t": case "true": case "y": case "yes": case "1": case "是": return "true";
                case "f": case "false": case "n": case "no": case "0": case "否": return "false";
                default: return null;
            }
        }
        return null;
    }

    /**
     * 读取一列：时区感知时间戳（timestamptz / datetimeoffset）优先按 OffsetDateTime 读取，保留原始偏移。
     * pgjdbc 的 {@code getObject()} 对 timestamptz 返回 java.sql.Timestamp（无偏移，已按会话时区换算），
     * 会把 {@code +08:00} 这类偏移丢掉；这里先试 OffsetDateTime，驱动不支持再退回通用取值。
     */
    private static Object readColumn(ResultSet rs, int idx, int maxChars, int sqlType) throws SQLException {
        // 标准 TIMESTAMP_WITH_TIMEZONE(2014) + 驱动私有类型：
        // Oracle TIMESTAMP WITH TIME ZONE(-101) / WITH LOCAL TIME ZONE(-102)、SQL Server datetimeoffset(-155)
        boolean zonedTimestamp = sqlType == Types.TIMESTAMP_WITH_TIMEZONE
                || sqlType == -101 || sqlType == -102 || sqlType == -155;
        if (zonedTimestamp) {
            try {
                Object odt = rs.getObject(idx, java.time.OffsetDateTime.class);
                if (odt != null) {
                    return odt;
                }
            } catch (SQLException | AbstractMethodError | UnsupportedOperationException ignored) {
                // 驱动不支持按 OffsetDateTime 取值，退回 getObject()
            }
        }
        if (sqlType == Types.TIME_WITH_TIMEZONE) {
            try {
                Object ot = rs.getObject(idx, java.time.OffsetTime.class);
                if (ot != null) {
                    return ot;
                }
            } catch (SQLException | AbstractMethodError | UnsupportedOperationException ignored) {
                // 同上
            }
        }
        return cellValue(rs.getObject(idx), maxChars, sqlType);
    }

    /** 设置查询预取行数与超时，部分驱动（Hive 等）不支持时静默降级 */
    private void applyStatementHints(PreparedStatement pstmt) {
        try {
            pstmt.setFetchSize(KEYSET_FETCH_SIZE);
        } catch (SQLException e) {
            log.debug("setFetchSize 不支持: {}", e.getMessage());
        }
        try {
            pstmt.setQueryTimeout(KEYSET_QUERY_TIMEOUT_SECONDS);
        } catch (SQLException e) {
            log.debug("setQueryTimeout 不支持: {}", e.getMessage());
        }
    }

    @Override
    @Transactional
    public DataSource create(DataSource dataSource) {
        log.info("创建数据源: {}", dataSource.getName());
        dataSource.setStatus(DataSource.ConnectionStatus.disconnected);
        return dataSourceRepository.save(dataSource);
    }

    @Override
    public DataSource getById(String id) {
        // 会话级数据源收口：范围化会话 token（智能体代码执行直连 REST）仅允许访问白名单内的数据源；
        // 前端 JWT / 后台线程无范围化 token → 不限制（旧行为）。所有 /{id} 读端点统一经此收口。
        datasourceGuard.checkDatasourceId(id);
        return dataSourceRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("数据源不存在: " + id));
    }

    @Override
    public List<DataSource> list(String tenantId, String type) {
        // 调用分页方法，获取所有数据
        return list(tenantId, type, Pageable.unpaged()).getContent();
    }

    @Override
    public Page<DataSource> list(String tenantId, String type, Pageable pageable) {
        if (type != null && !type.isEmpty()) {
            try {
                // 目前 findByTenantIdAndType 不支持分页，需要添加分页方法或返回所有数据
                // 临时方案：获取所有数据后手动分页（不推荐用于大数据集）
                List<DataSource> allData = dataSourceRepository.findByTenantIdAndType(tenantId, DataSource.ConnectorType.valueOf(type.toUpperCase()));
                // 简单实现：这里应该添加分页查询到Repository
                // 暂时返回包含所有数据的Page
                return PageableExecutionUtils.getPage(
                    allData,
                    pageable,
                    () -> dataSourceRepository.countByTenantIdAndType(tenantId, DataSource.ConnectorType.valueOf(type.toUpperCase()))
                );
            } catch (IllegalArgumentException e) {
                throw new BusinessException("无效的数据源类型: " + type);
            }
        }
        return dataSourceRepository.findByTenantId(tenantId, pageable);
    }

    @Override
    @Transactional
    public DataSource update(String id, DataSource dataSource) {
        DataSource existing = getById(id);
        if (dataSource.getName() != null) existing.setName(dataSource.getName());
        if (dataSource.getConfigJson() != null) {
            // 前端“留空则不修改”语义：incoming 的 password 为空/缺失时保留存量密码，避免编辑时把密码冲掉
            existing.setConfigJson(mergePasswordIfBlank(existing.getConfigJson(), dataSource.getConfigJson()));
        }
        DataSource saved = dataSourceRepository.save(existing);
        // 配置可能变更（连接信息/库名等），失效整库发现缓存与表元数据缓存
        invalidateCaches(id);
        return saved;
    }

    /** incoming 密码为空时回填 existing 密码；incoming 非空则用新密码。JSON 解析失败时原样返回 incoming。 */
    private String mergePasswordIfBlank(String existingJson, String incomingJson) {
        try {
            JsonNode incoming = objectMapper.readTree(incomingJson);
            if (!(incoming instanceof com.fasterxml.jackson.databind.node.ObjectNode node)) {
                return incomingJson;
            }
            if (!node.has("password") || node.get("password").asText().isEmpty()) {
                String existingPwd = objectMapper.readTree(existingJson).path("password").asText("");
                node.put("password", existingPwd);
            }
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            return incomingJson;
        }
    }

    @Override
    @Transactional
    public void delete(String id) {
        DataSource ds = dataSourceRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("数据源不存在: " + id));
        // 保护：被「多表关系发现」域表(tm_domain_table)引用的数据源不允许直接删除，
        // 否则会触发外键 fk_domain_table_datasource 违反而 500。先引导用户到「多表关系发现」清理。
        Long refCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tm_domain_table WHERE datasource_id = ?", Long.class, id);
        if (refCount != null && refCount > 0) {
            throw new BusinessException("数据源「" + ds.getName() + "」已被「多表关系发现」中的 "
                    + refCount + " 张表引用，请先在「多表关系发现」中删除相关业务域或表后再删除");
        }
        dataSourceRepository.deleteById(id);
        invalidateCaches(id);
        log.info("删除数据源: {}", id);
    }

    /** 数据源配置变更/删除后，失效其整库发现缓存与表元数据缓存 */
    private void invalidateCaches(String id) {
        discoverCache.remove(id);
        summaryDiscoverCache.remove(id);
        tableMetaCache.keySet().removeIf(key -> key.startsWith(id + "|"));
    }

    @Override
    public ConnectionTestResult testConnection(String id) {
        DataSource ds = getById(id);
        long start = System.currentTimeMillis();

        try {
            long latency = System.currentTimeMillis() - start;

            switch (ds.getType()) {
                case jdbc:
                    try (Connection conn = createJdbcConnection(ds)) {
                        ds.setStatus(DataSource.ConnectionStatus.connected);
                        ds.setLastConnectedAt(LocalDateTime.now());
                        dataSourceRepository.save(ds);
                        return new ConnectionTestResult(true, latency, "JDBC连接成功");
                    }
                case rest:
                    // REST API连接测试
                    boolean restConnected = testRestConnection(ds);
                    if (restConnected) {
                        ds.setStatus(DataSource.ConnectionStatus.connected);
                        ds.setLastConnectedAt(LocalDateTime.now());
                        dataSourceRepository.save(ds);
                        return new ConnectionTestResult(true, latency, "REST API连接成功");
                    } else {
                        ds.setStatus(DataSource.ConnectionStatus.error);
                        dataSourceRepository.save(ds);
                        return new ConnectionTestResult(false, latency, "REST API连接失败");
                    }
                case mq:
                    // 消息队列连接测试
                    boolean mqConnected = testMqConnection(ds);
                    if (mqConnected) {
                        ds.setStatus(DataSource.ConnectionStatus.connected);
                        ds.setLastConnectedAt(LocalDateTime.now());
                        dataSourceRepository.save(ds);
                        return new ConnectionTestResult(true, latency, "消息队列连接成功");
                    } else {
                        ds.setStatus(DataSource.ConnectionStatus.error);
                        dataSourceRepository.save(ds);
                        return new ConnectionTestResult(false, latency, "消息队列连接失败");
                    }
                default:
                    ds.setStatus(DataSource.ConnectionStatus.error);
                    dataSourceRepository.save(ds);
                    return new ConnectionTestResult(false, latency, "不支持的数据源类型: " + ds.getType());
            }
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            ds.setStatus(DataSource.ConnectionStatus.error);
            dataSourceRepository.save(ds);
            String hint = e.getMessage() != null && e.getMessage().contains("Communications link failure")
                    ? "（请检查数据源「" + ds.getName() + "」的网络连通性，确认目标数据库是否可访问）"
                    : "";
            return new ConnectionTestResult(false, latency, "连接失败[" + ds.getName() + "]: " + e.getMessage() + hint);
        }
    }

    @Override
    public List<TableSchema> discoverTables(String id) {
        // 命中缓存直接复用：getDataSourceInfo 会被前端 Step1/Step2、Python agent 反复调用，
        // 整库元数据发现（尤其 Oracle ALL_* 视图扫描）代价昂贵，TTL 内只需扫描一次。
        CachedDiscover cached = discoverCache.get(id);
        if (cached != null && !cached.expired()) {
            log.debug("命中 discoverTables 缓存: datasource={}", id);
            return cached.tables;
        }

        DataSource ds = getById(id);

        List<TableSchema> tables;
        switch (ds.getType()) {
            case jdbc:
                tables = discoverJdbcTables(ds);
                break;
            case rest:
                tables = discoverRestEndpoints(ds);
                break;
            case mq:
                tables = discoverMqTopics(ds);
                break;
            default:
                throw new BusinessException("不支持的数据源类型: " + ds.getType());
        }

        // 手工主键覆盖优先于自动识别
        applyPkOverrides(id, tables);

        // 仅缓存 jdbc 类型：rest/mq 类型的结果依赖实时状态，缓存会导致列表过期
        if (ds.getType() == DataSource.ConnectorType.jdbc) {
            discoverCache.put(id, new CachedDiscover(tables));
        }
        return tables;
    }

    @Override
    public List<TableSchema> discoverTableSummaries(String id) {
        CachedDiscover cached = summaryDiscoverCache.get(id);
        if (cached != null && !cached.expired()) {
            log.debug("命中 discoverTableSummaries 缓存: datasource={}", id);
            return cached.tables;
        }

        DataSource ds = getById(id);

        List<TableSchema> tables;
        switch (ds.getType()) {
            case jdbc:
                try (Connection conn = createJdbcConnection(ds)) {
                    if (isInfoSchemaMysql(ds)) {
                        tables = discoverDorisTableSummaries(conn, ds);
                    } else if (isClickHouse(ds)) {
                        tables = discoverClickHouseTableSummaries(conn, ds);
                    } else if (isOracle(ds) || isDameng(ds) || isOceanBaseOracle(ds)) {
                        tables = discoverOracleTableSummaries(conn, ds);
                    } else {
                        tables = discoverJdbcTableSummaries(conn, ds);
                    }
                    log.info("数据源 {} 轻量发现 {} 个表", ds.getId(), tables.size());
                } catch (Exception e) {
                    log.error("轻量发现JDBC表失败: datasource={}, name={}", ds.getId(), ds.getName(), e);
                    throw new BusinessException("发现表失败[" + ds.getName() + "]: " + e.getMessage());
                }
                break;
            default:
                tables = List.of();
        }

        // 手工主键覆盖优先于自动识别
        applyPkOverrides(id, tables);

        if (ds.getType() == DataSource.ConnectorType.jdbc) {
            summaryDiscoverCache.put(id, new CachedDiscover(tables));
        }
        return tables;
    }

    @Override
    public Page<TableSchema> discoverTableSummaries(String id, int page, int size, String keyword) {
        // 轻量分页：复用 discoverTableSummaries 的缓存结果（表名/列数/主外键/注释，不含列定义），
        // 内存过滤 + 分页。首次触发做一次全库摘要扫描（summaryDiscoverCache TTL 内只扫一次），
        // 后续翻页命中缓存；相比全量 discoverTables 省去整库列对象物化，避免大数据源 OOM 与超大响应体。
        List<TableSchema> all = discoverTableSummaries(id);
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim().toLowerCase();
            all = all.stream()
                    .filter(t -> t.getQualifiedName().toLowerCase().contains(kw))
                    .toList();
        }
        final List<TableSchema> filtered = all;
        int safePage = Math.max(page, 0);
        int safeSize = (size > 0 && size <= 500) ? size : 100;
        int from = Math.min(safePage * safeSize, filtered.size());
        int to = Math.min(from + safeSize, filtered.size());
        Pageable pageable = PageRequest.of(safePage, safeSize);
        return PageableExecutionUtils.getPage(filtered.subList(from, to), pageable, () -> (long) filtered.size());
    }

    /**
     * 轻量发现：仅返回每张表的列名列表（不取列类型/可空/注释/主外键），
     * 供「追加模式选择目标表」等只关心列名与列数的场景使用，避免整库列元数据全量扫描。
     * 非 information_schema 系的 JDBC 数据源暂回退到全量发现。
     */
    public List<TableSchema> discoverTableColumnNames(String id) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            return discoverTables(id);
        }
        if (isInfoSchemaMysql(ds)) {
            try (Connection conn = createJdbcConnection(ds)) {
                return discoverDorisColumnNames(conn, ds);
            } catch (Exception e) {
                log.warn("轻量列名发现失败，回退全量发现: datasource={}, error={}", ds.getId(), e.getMessage());
            }
        }
        return discoverTables(id);
    }

    /**
     * MySQL 协议系（Doris / StarRocks / OceanBase MySQL）轻量列名发现：
     * 只取 (TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME)，不取 DATA_TYPE/IS_NULLABLE/COLUMN_COMMENT，
     * 结果按表分组、列按 ORDINAL_POSITION 排序。
     */
    private List<TableSchema> discoverDorisColumnNames(Connection conn, DataSource ds) throws SQLException {
        String database = "";
        try {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            database = config.path("database").asText("");
        } catch (Exception ignored) {
            // 配置读取失败则回退到 catalog
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }
        boolean hasDatabase = database != null && !database.isEmpty();

        List<String[]> tableRefs = new ArrayList<>();
        Map<String, List<String>> allColumnNames = new LinkedHashMap<>();
        String colsSql = "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME FROM information_schema.columns" +
                (hasDatabase ? " WHERE TABLE_SCHEMA = ?" : "") +
                " ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            if (hasDatabase) {
                ps.setString(1, database);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sch = rs.getString("TABLE_SCHEMA");
                    String tbl = rs.getString("TABLE_NAME");
                    // 未指定 database 时枚举到系统 schema：跳过，避免 information_schema/_statistics_ 等进入数据资产
                    if (!hasDatabase && DbTypeUtil.isSystemSchema(null, sch)) {
                        continue;
                    }
                    String key = (sch != null ? sch + "." : "") + tbl;
                    if (!allColumnNames.containsKey(key)) {
                        tableRefs.add(new String[]{sch, tbl});
                    }
                    allColumnNames.computeIfAbsent(key, k -> new ArrayList<>())
                            .add(rs.getString("COLUMN_NAME"));
                }
            }
        }

        List<TableSchema> tables = new ArrayList<>();
        for (String[] ref : tableRefs) {
            String key = (ref[0] != null ? ref[0] + "." : "") + ref[1];
            List<TableSchema.ColumnSchema> cols = new ArrayList<>();
            for (String colName : allColumnNames.getOrDefault(key, List.of())) {
                TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                col.setName(colName);
                cols.add(col);
            }
            tables.add(TableSchema.builder()
                    .tableName(ref[1])
                    .schema(ref[0])
                    .columns(cols)
                    .primaryKey(List.of())
                    .foreignKeys(List.of())
                    .build());
        }
        return tables;
    }

    /**
     * 通用 JDBC 轻量表摘要：仅取表名 + 主外键 + 列数（流式计数不物化列对象），不返回列定义。
     * 覆盖 MySQL / PostgreSQL / Hive 等走 DatabaseMetaData 的数据库。
     */
    private List<TableSchema> discoverJdbcTableSummaries(Connection conn, DataSource ds) throws SQLException {
        List<TableSchema> tables = new ArrayList<>();
        DatabaseMetaData meta = conn.getMetaData();
        List<SchemaContainer> containers = resolveDiscoveryContainers(conn, meta, ds);

        // PG 系（含 GaussDB）元数据 world-readable，但数据查询受 SELECT 权限约束：
        // 一次批量探测无权限表，标记 readable=false，供 MCP 跳过 / 前端标记「权限受限」。
        boolean pgFamily = isPostgresFamily(conn);
        Set<String> unreadable = pgFamily ? queryUnreadableTables(conn) : Collections.emptySet();

        List<String[]> tableRefs = new ArrayList<>();
        Map<String, String> tableRemarks = new LinkedHashMap<>();
        Map<String, Integer> colCounts = new LinkedHashMap<>();
        Map<String, List<String>> allPrimaryKeys = new LinkedHashMap<>();
        Map<String, List<TableSchema.ForeignKeySchema>> allForeignKeys = new LinkedHashMap<>();

        for (SchemaContainer container : containers) {
            String catalog = container.catalog();
            String schemaPattern = container.schema();
            try (ResultSet rs = meta.getTables(catalog, schemaPattern, "%", tableDiscoveryTypes(meta))) {
                while (rs.next()) {
                    String sch = schemaOrCatalog(rs);
                    String tbl = rs.getString("TABLE_NAME");
                    tableRefs.add(new String[]{sch, tbl});
                    String key = (sch != null ? sch + "." : "") + tbl;
                    String remarks = rs.getString("REMARKS");
                    if (remarks != null && !remarks.isEmpty()) {
                        tableRemarks.put(key, remarks);
                    }
                }
            }

            // 列数：流式遍历 getColumns 仅计数，不分配 ColumnSchema，避免大数据源 OOM
            try (ResultSet rs = meta.getColumns(catalog, schemaPattern, "%", "%")) {
                while (rs.next()) {
                    String sch = schemaOrCatalog(rs);
                    String tbl = rs.getString("TABLE_NAME");
                    colCounts.merge((sch != null ? sch + "." : "") + tbl, 1, Integer::sum);
                }
            }

            try (ResultSet rs = meta.getPrimaryKeys(catalog, schemaPattern, "%")) {
                while (rs.next()) {
                    String sch = schemaOrCatalog(rs);
                    String tbl = rs.getString("TABLE_NAME");
                    String key = (sch != null ? sch + "." : "") + tbl;
                    allPrimaryKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString("COLUMN_NAME"));
                }
            } catch (SQLException e) {
                log.debug("获取主键信息不支持，跳过: {}", e.getMessage());
            }

            try (ResultSet rs = meta.getImportedKeys(catalog, schemaPattern, "%")) {
                while (rs.next()) {
                    String sch = fkSchemaOrCatalog(rs);
                    String tbl = rs.getString("FKTABLE_NAME");
                    String key = (sch != null ? sch + "." : "") + tbl;
                    TableSchema.ForeignKeySchema fk = new TableSchema.ForeignKeySchema();
                    fk.setColumn(rs.getString("FKCOLUMN_NAME"));
                    fk.setTargetTable(rs.getString("PKTABLE_NAME"));
                    fk.setTargetColumn(rs.getString("PKCOLUMN_NAME"));
                    fk.setConstraintName(rs.getString("FK_NAME"));
                    int keySeq = rs.getInt("KEY_SEQ");
                    if (keySeq > 0) fk.setPosition(keySeq);
                    allForeignKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(fk);
                }
            } catch (SQLException e) {
                log.debug("获取外键信息不支持，跳过: {}", e.getMessage());
            }
        }

        if (tableRefs.isEmpty()) {
            log.info("JDBC数据源 {} 未发现任何表", ds.getId());
            return tables;
        }

        for (String[] ref : tableRefs) {
            String key = (ref[0] != null ? ref[0] + "." : "") + ref[1];
            tables.add(TableSchema.builder()
                    .tableName(ref[1])
                    .schema(ref[0])
                    .columnCount(colCounts.getOrDefault(key, 0))
                    .primaryKey(allPrimaryKeys.getOrDefault(key, List.of()))
                    .foreignKeys(allForeignKeys.getOrDefault(key, List.of()))
                    .remarks(tableRemarks.get(key))
                    .readable(pgFamily ? !unreadable.contains(key) : null)
                    .build());
        }
        return tables;
    }

    /**
     * Oracle 轻量表摘要：ALL_TAB_COMMENTS 取表名/注释，ALL_TAB_COLUMNS GROUP BY 取列数，
     * 主外键走 ALL_CONSTRAINTS。不读取每列详情，避免 8 万表规模的内存暴涨。
     */
    private List<TableSchema> discoverOracleTableSummaries(Connection conn, DataSource ds) throws SQLException {
        List<TableSchema> tables = new ArrayList<>();
        DatabaseMetaData meta = conn.getMetaData();

        List<String> owners = resolveDiscoveryContainers(conn, meta, ds).stream()
                .map(SchemaContainer::schema)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (owners.isEmpty()) {
            log.info("Oracle数据源 {} 未发现可访问的 schema", ds.getId());
            return tables;
        }

        List<String[]> tableRefs = new ArrayList<>();
        Map<String, String> tableRemarks = new LinkedHashMap<>();
        Map<String, Integer> colCounts = new LinkedHashMap<>();
        Map<String, List<String>> allPrimaryKeys = new LinkedHashMap<>();
        Map<String, List<TableSchema.ForeignKeySchema>> allForeignKeys = new LinkedHashMap<>();

        final int batch = 900;
        // 第一阶段：表/视图名 + 表级注释 + 列数（GROUP BY 计数，不拉取列详情）
        for (int start = 0; start < owners.size(); start += batch) {
            List<String> chunk = owners.subList(start, Math.min(start + batch, owners.size()));
            String inClause = String.join(",", Collections.nCopies(chunk.size(), "?"));

            // Step 1: 表/视图名 + 表级注释
            String tablesSql = "SELECT OWNER, TABLE_NAME, COMMENTS FROM ALL_TAB_COMMENTS WHERE OWNER IN (" + inClause + ")";
            try (PreparedStatement ps = conn.prepareStatement(tablesSql)) {
                for (int i = 0; i < chunk.size(); i++) ps.setString(i + 1, chunk.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String sch = rs.getString("OWNER");
                        String tbl = rs.getString("TABLE_NAME");
                        tableRefs.add(new String[]{sch, tbl});
                        String remarks = rs.getString("COMMENTS");
                        if (remarks != null && !remarks.isEmpty()) {
                            tableRemarks.put(sch + "." + tbl, remarks);
                        }
                    }
                }
            }

            // Step 2: 列数（GROUP BY 计数，不拉取列详情）
            String countSql = "SELECT OWNER, TABLE_NAME, COUNT(*) AS CNT FROM ALL_TAB_COLUMNS WHERE OWNER IN (" + inClause + ") GROUP BY OWNER, TABLE_NAME";
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                for (int i = 0; i < chunk.size(); i++) ps.setString(i + 1, chunk.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        colCounts.put(rs.getString("OWNER") + "." + rs.getString("TABLE_NAME"), rs.getInt("CNT"));
                    }
                }
            }
        }

        if (tableRefs.isEmpty()) {
            log.info("Oracle数据源 {} 未发现任何表", ds.getId());
            return tables;
        }

        // 第二阶段：主外键。表数过多时跳过外键（超大源通常未建外键约束，代价高且几乎无结果）。
        boolean skipForeignKeys = tableRefs.size() > ORACLE_FK_SKIP_THRESHOLD;
        if (skipForeignKeys) {
            log.info("Oracle数据源 {} 表数 {} 超过阈值 {}，跳过外键发现", ds.getId(), tableRefs.size(), ORACLE_FK_SKIP_THRESHOLD);
        }
        for (int start = 0; start < owners.size(); start += batch) {
            List<String> chunk = owners.subList(start, Math.min(start + batch, owners.size()));
            String inClause = String.join(",", Collections.nCopies(chunk.size(), "?"));

            // Step 3: 主键
            String pkSql = "SELECT cc.OWNER, cc.TABLE_NAME, cc.COLUMN_NAME "
                    + "FROM ALL_CONSTRAINTS con JOIN ALL_CONS_COLUMNS cc "
                    + "ON cc.OWNER = con.OWNER AND cc.CONSTRAINT_NAME = con.CONSTRAINT_NAME AND cc.TABLE_NAME = con.TABLE_NAME "
                    + "WHERE con.CONSTRAINT_TYPE = 'P' AND con.OWNER IN (" + inClause + ") "
                    + "ORDER BY cc.OWNER, cc.TABLE_NAME, cc.POSITION";
            try (PreparedStatement ps = conn.prepareStatement(pkSql)) {
                for (int i = 0; i < chunk.size(); i++) ps.setString(i + 1, chunk.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String key = rs.getString("OWNER") + "." + rs.getString("TABLE_NAME");
                        allPrimaryKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString("COLUMN_NAME"));
                    }
                }
            }

            // Step 4: 外键（超大源跳过）
            if (!skipForeignKeys) {
                String fkSql = "SELECT fkcc.OWNER, fkcc.TABLE_NAME, fkcc.COLUMN_NAME, "
                        + "pkcc.TABLE_NAME AS PK_TABLE, pkcc.COLUMN_NAME AS PK_COLUMN "
                        + "FROM ALL_CONSTRAINTS fkcon "
                        + "JOIN ALL_CONS_COLUMNS fkcc ON fkcc.OWNER = fkcon.OWNER AND fkcc.CONSTRAINT_NAME = fkcon.CONSTRAINT_NAME AND fkcc.TABLE_NAME = fkcon.TABLE_NAME "
                        + "JOIN ALL_CONSTRAINTS pkcon ON pkcon.OWNER = fkcon.R_OWNER AND pkcon.CONSTRAINT_NAME = fkcon.R_CONSTRAINT_NAME "
                        + "JOIN ALL_CONS_COLUMNS pkcc ON pkcc.OWNER = pkcon.OWNER AND pkcc.CONSTRAINT_NAME = pkcon.CONSTRAINT_NAME AND pkcc.POSITION = fkcc.POSITION "
                        + "WHERE fkcon.CONSTRAINT_TYPE = 'R' AND fkcon.OWNER IN (" + inClause + ") "
                        + "ORDER BY fkcc.OWNER, fkcc.TABLE_NAME, fkcc.POSITION";
                try (PreparedStatement ps = conn.prepareStatement(fkSql)) {
                    for (int i = 0; i < chunk.size(); i++) ps.setString(i + 1, chunk.get(i));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String key = rs.getString("OWNER") + "." + rs.getString("TABLE_NAME");
                            TableSchema.ForeignKeySchema fk = new TableSchema.ForeignKeySchema();
                            fk.setColumn(rs.getString("COLUMN_NAME"));
                            fk.setTargetTable(rs.getString("PK_TABLE"));
                            fk.setTargetColumn(rs.getString("PK_COLUMN"));
                            allForeignKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(fk);
                        }
                    }
                }
            }
        }

        for (String[] ref : tableRefs) {
            String key = ref[0] + "." + ref[1];
            tables.add(TableSchema.builder()
                    .tableName(ref[1])
                    .schema(ref[0])
                    .columnCount(colCounts.getOrDefault(key, 0))
                    .primaryKey(allPrimaryKeys.getOrDefault(key, List.of()))
                    .foreignKeys(allForeignKeys.getOrDefault(key, List.of()))
                    .remarks(tableRemarks.get(key))
                    .build());
        }
        return tables;
    }

    /**
     * MySQL 协议系（Doris / StarRocks / OceanBase MySQL）轻量表摘要：
     * information_schema.tables 取表名，information_schema.columns GROUP BY 取列数。
     * 主键取 COLUMN_KEY 标记的主键列；此类库无标准外键，外键留空。
     */
    private List<TableSchema> discoverDorisTableSummaries(Connection conn, DataSource ds) throws SQLException {
        List<TableSchema> tables = new ArrayList<>();

        String database = "";
        String dbType = "doris";
        try {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            database = config.path("database").asText("");
            dbType = DbTypeUtil.resolveDbType(config);
        } catch (Exception ignored) {
            // 配置读取失败则回退到 catalog
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }
        boolean hasDatabase = database != null && !database.isEmpty();

        List<String[]> tableRefs = new ArrayList<>();
        Map<String, String> tableRemarks = new LinkedHashMap<>();
        String tablesSql = "SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_COMMENT FROM information_schema.tables" +
                (hasDatabase ? " WHERE TABLE_SCHEMA = ?" : "");
        try (PreparedStatement ps = conn.prepareStatement(tablesSql)) {
            if (hasDatabase) ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sch = rs.getString("TABLE_SCHEMA");
                    String tbl = rs.getString("TABLE_NAME");
                    if (!hasDatabase && DbTypeUtil.isSystemSchema(dbType, sch)) {
                        continue;
                    }
                    tableRefs.add(new String[]{sch, tbl});
                    String remark = rs.getString("TABLE_COMMENT");
                    if (remark != null && !remark.isEmpty()) {
                        tableRemarks.put((sch != null ? sch + "." : "") + tbl, remark);
                    }
                }
            }
        }
        if (tableRefs.isEmpty()) {
            return tables;
        }

        Map<String, Integer> colCounts = new LinkedHashMap<>();
        String colsSql = "SELECT TABLE_SCHEMA, TABLE_NAME, COUNT(*) AS CNT FROM information_schema.columns" +
                (hasDatabase ? " WHERE TABLE_SCHEMA = ?" : "") + " GROUP BY TABLE_SCHEMA, TABLE_NAME";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            if (hasDatabase) ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sch = rs.getString("TABLE_SCHEMA");
                    String tbl = rs.getString("TABLE_NAME");
                    colCounts.put((sch != null ? sch + "." : "") + tbl, rs.getInt("CNT"));
                }
            }
        }

        // 主键列：COLUMN_KEY 标记主键列（Java 侧过滤，规避不同版本 COLUMN_KEY 空串/NULL 差异）
        Map<String, List<String>> allPrimaryKeys = new LinkedHashMap<>();
        String keySql = "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, COLUMN_KEY FROM information_schema.columns" +
                (hasDatabase ? " WHERE TABLE_SCHEMA = ?" : "") +
                " ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION";
        try (PreparedStatement ps = conn.prepareStatement(keySql)) {
            if (hasDatabase) ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sch = rs.getString("TABLE_SCHEMA");
                    if (!hasDatabase && DbTypeUtil.isSystemSchema(dbType, sch)) {
                        continue;
                    }
                    if (isKeyColumn(dbType, rs.getString("COLUMN_KEY"))) {
                        String tbl = rs.getString("TABLE_NAME");
                        allPrimaryKeys.computeIfAbsent((sch != null ? sch + "." : "") + tbl, k -> new ArrayList<>())
                                .add(rs.getString("COLUMN_NAME"));
                    }
                }
            }
        }

        for (String[] ref : tableRefs) {
            String key = (ref[0] != null ? ref[0] + "." : "") + ref[1];
            tables.add(TableSchema.builder()
                    .tableName(ref[1])
                    .schema(ref[0])
                    .columnCount(colCounts.getOrDefault(key, 0))
                    .primaryKey(allPrimaryKeys.getOrDefault(key, List.of()))
                    .foreignKeys(List.of())
                    .remarks(tableRemarks.get(key))
                    .build());
        }
        return tables;
    }

    /**
     * ClickHouse 轻量表摘要：system.tables 取表名，system.columns GROUP BY 取列数。主外键留空。
     */
    private List<TableSchema> discoverClickHouseTableSummaries(Connection conn, DataSource ds) throws SQLException {
        List<TableSchema> tables = new ArrayList<>();

        String database = "";
        try {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            database = config.path("database").asText("");
        } catch (Exception ignored) {
            // 配置读取失败则回退到连接元数据
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }
        if (database == null || database.isEmpty()) {
            database = conn.getSchema();
        }
        boolean hasDatabase = database != null && !database.isEmpty();

        List<String[]> tableRefs = new ArrayList<>();
        String tablesSql = "SELECT database, name FROM system.tables" +
                (hasDatabase ? " WHERE database = ?" : "") + " ORDER BY database, name";
        try (PreparedStatement ps = conn.prepareStatement(tablesSql)) {
            if (hasDatabase) ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tableRefs.add(new String[]{rs.getString("database"), rs.getString("name")});
                }
            }
        }
        if (tableRefs.isEmpty()) {
            return tables;
        }

        Map<String, Integer> colCounts = new LinkedHashMap<>();
        String colsSql = "SELECT database, table, COUNT(*) AS CNT FROM system.columns" +
                (hasDatabase ? " WHERE database = ?" : "") + " GROUP BY database, table";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            if (hasDatabase) ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sch = rs.getString("database");
                    String tbl = rs.getString("table");
                    colCounts.put((sch != null ? sch + "." : "") + tbl, rs.getInt("CNT"));
                }
            }
        }

        for (String[] ref : tableRefs) {
            String key = (ref[0] != null ? ref[0] + "." : "") + ref[1];
            tables.add(TableSchema.builder()
                    .tableName(ref[1])
                    .schema(ref[0])
                    .columnCount(colCounts.getOrDefault(key, 0))
                    .primaryKey(List.of())
                    .foreignKeys(List.of())
                    .build());
        }
        return tables;
    }

    /**
     * 发现JDBC数据源的表（批量元数据查询优化，避免 N+1 问题）
     */
    private List<TableSchema> discoverJdbcTables(DataSource ds) {
        List<TableSchema> tables = new ArrayList<>();
        try (Connection conn = createJdbcConnection(ds)) {
            // Doris 通过 MySQL 协议接入，SHOW FULL COLUMNS / SHOW KEYS 等语句不支持 '%' 通配符，
            // DatabaseMetaData.getColumns/getPrimaryKeys 会触发 "Unknown table '%'" 错误，
            // 因此 Doris 走 information_schema 直查路径。
            // Doris / StarRocks / OceanBase MySQL 模式通过 MySQL 协议接入，SHOW FULL COLUMNS / SHOW KEYS 等语句
            // 存在通配符/主外键兼容问题，因此走 information_schema 直查路径。
            if (isInfoSchemaMysql(ds)) {
                List<TableSchema> dorisTables = discoverDorisTables(conn, ds);
                log.info("Doris/StarRocks/OceanBase(MySQL模式)数据源 {} 发现 {} 个表", ds.getId(), dorisTables.size());
                return dorisTables;
            }
            // ClickHouse 的 DatabaseMetaData 对 '%' 通配符与主外键支持不完整，走 system 表直查路径。
            if (isClickHouse(ds)) {
                List<TableSchema> chTables = discoverClickHouseTables(conn, ds);
                log.info("ClickHouse数据源 {} 发现 {} 个表", ds.getId(), chTables.size());
                return chTables;
            }
            // Oracle（含 OceanBase Oracle 模式）/达梦 的 DatabaseMetaData.getTables/getColumns/getPrimaryKeys/getImportedKeys
            // 用 "%" 模式会扫描 ALL_TABLES/ALL_TAB_COLUMNS/ALL_CONSTRAINTS 等视图，代价随 schema 规模线性增长，
            // 与所选表数量无关。改走 ALL_* 视图按 owner 直查，命中索引、只扫当前用户可访问的对象。
            if (isOracle(ds) || isDameng(ds) || isOceanBaseOracle(ds)) {
                List<TableSchema> oracleTables = discoverOracleTables(conn, ds);
                log.info("Oracle兼容数据源 {} 发现 {} 个表", ds.getId(), oracleTables.size());
                return oracleTables;
            }

            DatabaseMetaData meta = conn.getMetaData();

            // 解析需要扫描的「表归属单元」（catalog/schema 组合）：
            // 既要覆盖「当前用户被其他用户 grant 赋权」的表（跨 schema / 跨库），
            // 又要避免把数据库系统表（如 MySQL 的 information_schema、Oracle 的 SYS）也扫进来。
            List<SchemaContainer> containers = resolveDiscoveryContainers(conn, meta, ds);

            // PG 系（含 GaussDB）元数据 world-readable，但数据查询受 SELECT 权限约束：
            // 一次批量探测无权限表，标记 readable=false，供 MCP 跳过 / 前端标记「权限受限」。
            boolean pgFamily = isPostgresFamily(conn);
            Set<String> unreadable = pgFamily ? queryUnreadableTables(conn) : Collections.emptySet();

            List<String[]> tableRefs = new ArrayList<>();
            Map<String, String> tableRemarks = new LinkedHashMap<>();
            Map<String, List<TableSchema.ColumnSchema>> allColumns = new LinkedHashMap<>();
            Map<String, List<String>> allPrimaryKeys = new LinkedHashMap<>();
            Map<String, List<TableSchema.ForeignKeySchema>> allForeignKeys = new LinkedHashMap<>();

            for (SchemaContainer container : containers) {
                String catalog = container.catalog();
                String schemaPattern = container.schema();
                // Step 1: 一次性获取该 schema 下所有表/视图及表级注释
                try (ResultSet rs = meta.getTables(catalog, schemaPattern, "%", tableDiscoveryTypes(meta))) {
                    while (rs.next()) {
                        String sch = schemaOrCatalog(rs);
                        String tbl = rs.getString("TABLE_NAME");
                        tableRefs.add(new String[]{sch, tbl});
                        String key = (sch != null ? sch + "." : "") + tbl;
                        String remarks = rs.getString("REMARKS");
                        if (remarks != null && !remarks.isEmpty()) {
                            tableRemarks.put(key, remarks);
                        }
                    }
                }

                // Step 2: 批量获取所有列信息（一次 JDBC 调用替代 N 次）
                try (ResultSet rs = meta.getColumns(catalog, schemaPattern, "%", "%")) {
                    while (rs.next()) {
                        String sch = schemaOrCatalog(rs);
                        String tbl = rs.getString("TABLE_NAME");
                        String key = (sch != null ? sch + "." : "") + tbl;
                        TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                        col.setName(rs.getString("COLUMN_NAME"));
                        col.setType(mapSqlType(rs.getInt("DATA_TYPE"), rs.getString("TYPE_NAME")));
                        col.setLob(isAnyLobColumn(rs.getInt("DATA_TYPE"), rs.getString("TYPE_NAME")));
                        col.setNullable(rs.getInt("NULLABLE") == DatabaseMetaData.columnNullable);
                        col.setComment(rs.getString("REMARKS"));
                        List<TableSchema.ColumnSchema> cols = allColumns.computeIfAbsent(key, k -> new ArrayList<>());
                        // 部分 JDBC 驱动/视图会把同一列返回两次（如测量表 time_00..time_23），
                        // 去重防止下游建 Iceberg 表时字段重名被 Polaris 400 拒绝。
                        if (cols.stream().noneMatch(c -> Objects.equals(c.getName(), col.getName()))) {
                            cols.add(col);
                        }
                    }
                }

                // Step 3: 批量获取所有主键信息（Hive/ClickHouse 等不支持主键的数据库会抛异常，容错降级为空）
                try (ResultSet rs = meta.getPrimaryKeys(catalog, schemaPattern, "%")) {
                    while (rs.next()) {
                        String sch = schemaOrCatalog(rs);
                        String tbl = rs.getString("TABLE_NAME");
                        String key = (sch != null ? sch + "." : "") + tbl;
                        allPrimaryKeys.computeIfAbsent(key, k -> new ArrayList<>())
                                .add(rs.getString("COLUMN_NAME"));
                    }
                } catch (SQLException e) {
                    log.debug("获取主键信息不支持，跳过: {}", e.getMessage());
                }

                // Step 4: 批量获取所有外键信息（同上容错）
                try (ResultSet rs = meta.getImportedKeys(catalog, schemaPattern, "%")) {
                    while (rs.next()) {
                        String sch = fkSchemaOrCatalog(rs);
                        String tbl = rs.getString("FKTABLE_NAME");
                        String key = (sch != null ? sch + "." : "") + tbl;
                        TableSchema.ForeignKeySchema fk = new TableSchema.ForeignKeySchema();
                        fk.setColumn(rs.getString("FKCOLUMN_NAME"));
                        fk.setTargetTable(rs.getString("PKTABLE_NAME"));
                        fk.setTargetColumn(rs.getString("PKCOLUMN_NAME"));
                        fk.setConstraintName(rs.getString("FK_NAME"));
                        int keySeq = rs.getInt("KEY_SEQ");
                        if (keySeq > 0) fk.setPosition(keySeq);
                        allForeignKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(fk);
                    }
                } catch (SQLException e) {
                    log.debug("获取外键信息不支持，跳过: {}", e.getMessage());
                }
            }

            if (tableRefs.isEmpty()) {
                log.info("JDBC数据源 {} 未发现任何表", ds.getId());
                return tables;
            }

            // Step 5: 组装结果（纯内存操作）
            for (String[] ref : tableRefs) {
                String key = (ref[0] != null ? ref[0] + "." : "") + ref[1];
                tables.add(TableSchema.builder()
                        .tableName(ref[1])
                        .schema(ref[0])
                        .columns(allColumns.getOrDefault(key, List.of()))
                        .primaryKey(allPrimaryKeys.getOrDefault(key, List.of()))
                        .foreignKeys(allForeignKeys.getOrDefault(key, List.of()))
                        .remarks(tableRemarks.get(key))
                        .readable(pgFamily ? !unreadable.contains(key) : null)
                        .build());
            }

            log.info("JDBC数据源 {} 发现 {} 个表（批量元数据查询优化）", ds.getId(), tables.size());
            return tables;
        } catch (Exception e) {
            log.error("发现JDBC表失败: datasource={}, name={}", ds.getId(), ds.getName(), e);
            String hint = e.getMessage() != null && e.getMessage().contains("Communications link failure")
                    ? "（请检查数据源「" + ds.getName() + "」的网络连通性，确认目标数据库是否可访问）"
                    : "";
            throw new BusinessException("发现表失败[" + ds.getName() + "]: " + e.getMessage() + hint);
        }
    }

    /** 读取数据源归一化后的 dbType（OceanBase 按兼容模式归一化为 oceanbase / oceanbase-oracle）。 */
    private String effectiveDbType(DataSource ds) {
        try {
            return DbTypeUtil.resolveDbType(objectMapper.readTree(ds.getConfigJson()), "");
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 判断数据源是否为 Doris 类型
     */
    private boolean isDoris(DataSource ds) {
        return DbTypeUtil.isDoris(effectiveDbType(ds));
    }

    /**
     * 判断数据源是否为 StarRocks 类型
     */
    private boolean isStarRocks(DataSource ds) {
        return DbTypeUtil.isStarRocks(effectiveDbType(ds));
    }

    /**
     * 判断数据源是否为 OceanBase（MySQL 兼容模式）
     */
    private boolean isOceanBaseMysql(DataSource ds) {
        return DbTypeUtil.isOceanBaseMysql(effectiveDbType(ds));
    }

    /**
     * 判断数据源是否为 OceanBase Oracle 兼容模式
     */
    private boolean isOceanBaseOracle(DataSource ds) {
        return DbTypeUtil.isOceanBaseOracle(effectiveDbType(ds));
    }

    /**
     * 是否走 information_schema 直查元数据的 MySQL 协议系数据源（Doris / StarRocks / OceanBase MySQL 模式）
     */
    private boolean isInfoSchemaMysql(DataSource ds) {
        return DbTypeUtil.isInformationSchemaDialect(effectiveDbType(ds));
    }

    /**
     * 判断数据源是否为 ClickHouse 类型
     */
    private boolean isClickHouse(DataSource ds) {
        try {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            return "clickhouse".equals(config.path("dbType").asText("").toLowerCase().trim());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 判断数据源是否为 Oracle 类型
     */
    private boolean isOracle(DataSource ds) {
        return "oracle".equals(effectiveDbType(ds));
    }

    /**
     * 判断数据源是否为达梦 DM 类型（Oracle 兼容方言：schema 即用户、ROWNUM 分页、ALL_* 数据字典）
     */
    private boolean isDameng(DataSource ds) {
        String dbType = effectiveDbType(ds);
        return "dameng".equals(dbType) || "dm".equals(dbType);
    }

    /**
     * Oracle / 达梦 DM / OceanBase Oracle 模式等「无 catalog、schema 即用户名、用 ROWNUM 分页」的方言判断。
     * GaussDB（PostgreSQL 兼容）不在此列，走通用 DatabaseMetaData 路径。
     */
    private boolean isOracleLike(String dbType) {
        return DbTypeUtil.isOracleLike(dbType);
    }

    /**
     * 判断数据源是否为 MySQL 类型
     */
    private boolean isMysql(DataSource ds) {
        return "mysql".equals(effectiveDbType(ds));
    }

    /**
     * 兜底识别真实方言是否为 MySQL/MariaDB（基于 JDBC 产品名，而非配置 dbType）。
     *
     * 老数据源 / 通过 API 导入的数据源 config 里可能缺 dbType，此时 isMysql(ds) 判 false
     * 会落到「catalog=数据库、schema=null」的通用分支；MySQL 驱动在 catalog 为空时会连同
     * information_schema 等系统库的表一起返回，导致 information_schema.FILES 被当成数据资产
     * 同步（Polaris 侧 create_table 抛 invalid_path_key_for_passthrough_resolved_path 500）。
     */
    private boolean isMysqlDialect(DatabaseMetaData meta) throws SQLException {
        String product = meta.getDatabaseProductName().toLowerCase(Locale.ROOT);
        return product.contains("mysql") || product.contains("mariadb")
                || product.contains("doris") || product.contains("starrocks")
                || product.contains("oceanbase");
    }

    /**
     * 是否 MySQL/MariaDB 线缆驱动。只有这类驱动会忽略正数 fetchSize 而整表物化进内存，
     * 需要 Integer.MIN_VALUE 触发逐行流式返回；PG/Oracle/DM 等驱动正数 fetchSize 即真游标。
     * 依据实际连接 URL 判断（而非配置 dbType），覆盖「URL 直填 jdbc:mysql: 但 config 缺 dbType」的场景。
     */
    private boolean isMysqlUrl(Connection conn) {
        try {
            String url = conn.getMetaData().getURL();
            return url != null && (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")
                    || url.startsWith("jdbc:starrocks:") || url.startsWith("jdbc:oceanbase:"));
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * 是否 PG 系数据库（PostgreSQL / GaussDB / openGauss）。
     * 这些库的 DatabaseMetaData 读 pg_catalog 系统表，元数据对所有用户可见（world-readable），
     * 但数据查询受 SELECT 权限约束；需用 has_table_privilege 单独探测可读性，供 MCP 跳过无权限表。
     * 依据实际连接 URL 判断，覆盖「URL 直填但 config 缺 dbType」的场景。
     */
    private boolean isPostgresFamily(Connection conn) {
        try {
            String url = conn.getMetaData().getURL();
            return url != null && (url.startsWith("jdbc:postgresql:")
                    || url.startsWith("jdbc:gaussdb:")
                    || url.startsWith("jdbc:opengauss:"));
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * 表发现 / 单表结构解析用 JDBC tableTypes。
     * PostgreSQL 系（PostgreSQL / GaussDB / openGauss）的声明式分区父表 relkind='p'，
     * 而 pgjdbc getTables 的 "TABLE" 只匹配 relkind='r'，不加 "PARTITIONED TABLE" 会漏掉分区父表
     * （表发现只列出分区子表、父表不可见；用户通常只对父表有 SELECT 权限 → 选子表查询报 permission denied）。
     * MySQL 等其它驱动不识别 "PARTITIONED TABLE"，按 JDBC 语义会忽略该类型，故仅对 PG 系方言追加。
     */
    private String[] tableDiscoveryTypes(DatabaseMetaData meta) {
        String url = null;
        try {
            url = meta.getURL();
        } catch (SQLException e) {
            // 取不到 URL 时按通用类型处理
        }
        boolean pgFamily = url != null && (url.startsWith("jdbc:postgresql:")
                || url.startsWith("jdbc:gaussdb:")
                || url.startsWith("jdbc:opengauss:"));
        return pgFamily
                ? new String[]{"TABLE", "VIEW", "PARTITIONED TABLE"}
                : new String[]{"TABLE", "VIEW"};
    }

    /**
     * 批量探测 PG 系「无 SELECT 权限」的表集合（一次 SQL，避免逐表 N+1）。
     * pg_class 对所有用户可见，has_table_privilege(oid, 'SELECT') 判断当前用户是否可读该表。
     * 返回 key = "schema.table"（与 tableRefs 的 key 格式一致）；探测失败（方言不支持等）返回空集，不阻断表发现。
     */
    private Set<String> queryUnreadableTables(Connection conn) {
        Set<String> unreadable = new HashSet<>();
        String sql = "SELECT n.nspname, c.relname FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE c.relkind IN ('r','v','m','f','p') "
                + "AND NOT has_table_privilege(c.oid, 'SELECT')";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String sch = rs.getString(1);
                String tbl = rs.getString(2);
                unreadable.add((sch != null && !sch.isEmpty() ? sch + "." : "") + tbl);
            }
        } catch (SQLException e) {
            log.debug("探测 PG 系表 SELECT 权限失败，跳过权限过滤: {}", e.getMessage());
            return Collections.emptySet();
        }
        return unreadable;
    }

    /**
     * 元数据扫描容器：表的「归属单元」。不同数据库对 catalog/schema 语义不同：
     * <ul>
     *   <li>MySQL：catalog 即数据库，schema 为 null；</li>
     *   <li>PostgreSQL/Hive：catalog 即数据库，schema 为 null 表示该库下所有 schema；</li>
     *   <li>Oracle：catalog 恒为 null，schema 即用户名（owner）。</li>
     * </ul>
     */
    private record SchemaContainer(String catalog, String schema) {}

    /**
     * 读取数据源配置里的 database 字段（MySQL/Doris/ClickHouse=数据库，达梦=模式名，Oracle=服务名/SID）。
     * 未配置或为空返回 null。
     */
    private String configuredDatabase(DataSource ds) {
        try {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String database = config.path("database").asText("");
            return (database == null || database.isEmpty()) ? null : database;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 是否 Hive 连接（依据实际连接 URL 判断，覆盖「URL 直填 jdbc:hive2: 但 config 缺 dbType」的场景）。
     * Hive 的 DatabaseMetaData 把「schema」当作数据库（database），getCatalog() 可能返回 null/default，
     * 需单独收敛到配置的 database 字段，避免把该连接能访问的所有 Hive 库的表都返回。
     */
    private boolean isHiveConnection(Connection conn) {
        try {
            String url = conn.getMetaData().getURL();
            return url != null && url.startsWith("jdbc:hive2:");
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * 解析达梦 DM 配置的「模式名」对应的真实 owner（大小写不敏感）。
     * DM 默认把非引号标识符存为大写，用户填小写模式名时 WHERE OWNER = 原值 会匹配不到而返回空列表；
     * 这里用 UPPER(OWNER) = UPPER(?) 拿到数据字典里的规范 owner 名。解析失败则回退原值。
     */
    private String resolveDamengOwner(Connection conn, String configuredSchema) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT DISTINCT OWNER FROM ALL_OBJECTS WHERE UPPER(OWNER) = UPPER(?)")) {
            ps.setString(1, configuredSchema);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("OWNER");
                }
            }
        } catch (SQLException e) {
            log.debug("解析达梦模式名失败，回退原值: {}", e.getMessage());
        }
        return configuredSchema;
    }

    /**
     * 解析需要扫描的「表归属单元」集合。
     * 目标：覆盖「当前用户被其他用户 grant 赋权」的表（跨 schema / 跨库），
     * 同时避免把数据库系统表（如 MySQL 的 information_schema、Oracle 的 SYS）也扫进来。
     */
    private List<SchemaContainer> resolveDiscoveryContainers(Connection conn, DatabaseMetaData meta, DataSource ds)
            throws SQLException {
        List<SchemaContainer> containers = new ArrayList<>();

        if (isOracle(ds) || isDameng(ds) || isOceanBaseOracle(ds)) {
            // Oracle 兼容方言（Oracle / 达梦 / OceanBase Oracle 模式）：schema 即用户名。
            // 达梦/OceanBase Oracle 的 config.database 可填模式名（可选）；配置了只扫该模式，
            // 避免 ALL_OBJECTS 把当前用户可访问的所有模式（owner）都扫进来造成跨模式泄漏。
            if (isDameng(ds) || isOceanBaseOracle(ds)) {
                String configuredSchema = configuredDatabase(ds);
                if (configuredSchema != null && !configuredSchema.isBlank()) {
                    containers.add(new SchemaContainer(null, resolveDamengOwner(conn, configuredSchema)));
                    return containers;
                }
            }
            // Oracle/达梦/OceanBase Oracle：只扫当前登录用户自己的 schema，
            // 不再用 ALL_OBJECTS 枚举被授权的其它 schema，避免数据预览泄漏到别的 schema。
            String currentUser = resolveOracleCurrentSchema(conn, meta, ds);
            if (currentUser != null && !currentUser.isBlank()) {
                containers.add(new SchemaContainer(null, currentUser));
            }
        } else if (isMysql(ds) || isOceanBaseMysql(ds) || isStarRocks(ds) || isMysqlDialect(meta)) {
            // MySQL / OceanBase MySQL / StarRocks：catalog 即数据库。优先收敛到配置的「数据库」字段；
            // 未配置时（如 URL 直填 jdbc:mysql://host/db）用连接当前 catalog 作为默认库，只展示该库下的表，
            // 避免 getCatalogs()（等价 SHOW DATABASES）把该用户能访问的所有库都扫进来造成跨库泄漏。
            String configuredDb = configuredDatabase(ds);
            if (configuredDb == null || configuredDb.isBlank()) {
                String current = conn.getCatalog();
                if (current != null && !current.isBlank()) {
                    configuredDb = current;
                }
            }
            if (configuredDb != null && !configuredDb.isBlank()) {
                containers.add(new SchemaContainer(configuredDb, null));
                return containers;
            }
            // 连接也没带默认库时（jdbc:mysql://host:port/ 无库名）才枚举全部：跨库 grant 的表在其它数据库下，
            // 仅扫连接 catalog 会漏掉。getCatalogs() 等价于 SHOW DATABASES，只列出当前用户有权限的库；再过滤掉系统库。
            Set<String> catalogs = new LinkedHashSet<>();
            try (ResultSet rs = meta.getCatalogs()) {
                while (rs.next()) {
                    String cat = rs.getString("TABLE_CAT");
                    if (cat != null && !MYSQL_SYSTEM_CATALOGS.contains(cat.toLowerCase(Locale.ROOT))
                            && !DbTypeUtil.isSystemSchema(null, cat)) {
                        catalogs.add(cat);
                    }
                }
            }
            if (catalogs.isEmpty()) {
                String current = conn.getCatalog();
                if (current != null && !current.isBlank()) {
                    catalogs.add(current);
                }
            }
            for (String cat : catalogs) {
                containers.add(new SchemaContainer(cat, null));
            }
        } else if (isHiveConnection(conn)) {
            // Hive：schema 即数据库（database）。配置了 database 时只扫该库，
            // 避免 getTables(null,null,%) 把该连接能访问的所有 Hive 库的表都返回造成跨库泄漏。
            String configuredDb = configuredDatabase(ds);
            if (configuredDb != null && !configuredDb.isBlank()) {
                containers.add(new SchemaContainer(null, configuredDb));
            } else {
                containers.add(new SchemaContainer(conn.getCatalog(), null));
            }
        } else {
            // PostgreSQL / GaussDB / openGauss 等：catalog 即数据库，schema=null 表示该库下所有 schema，
            // 已覆盖跨 schema 授权表（PostgreSQL 的 grant 按 schema 授予）。
            containers.add(new SchemaContainer(conn.getCatalog(), null));
        }

        return containers;
    }

    /**
     * 解析单表元数据查询所需的 (catalog, schema) 组合，与 {@link #resolveDiscoveryContainers} 保持同一套语义，
     * 保证跨库/跨 schema 授权的表在「查看表结构」「预览数据」时也能正确命中。
     */
    private SchemaContainer resolveTableContainer(DataSource ds, Connection conn, String schema) throws SQLException {
        if (isOracle(ds) || isDameng(ds) || isOceanBaseOracle(ds)) {
            // Oracle/达梦/OceanBase Oracle：catalog 恒为 null，schema 即用户名（owner）
            return new SchemaContainer(null, schema);
        }
        if (isMysql(ds) || isOceanBaseMysql(ds) || isStarRocks(ds) || isMysqlDialect(conn.getMetaData())) {
            // MySQL / OceanBase MySQL / StarRocks：catalog 即数据库，schema 字段存的是数据库名，应作为 catalog 传入。
            // 历史脏数据自愈：发现曾读 TABLE_SCHEM（MySQL 恒 null）并把 null 兜底成 "public" 落库，
            // 使 MySQL 表 schema_name='public'（非真实库名）→ getColumns('public') 查空、列信息全丢。
            // 这里识别 "public"（PG 默认 schema，MySQL 无此语义）并回退到连接默认库，免迁移自愈存量数据。
            String catalog = (schema != null && !schema.isEmpty() && !"public".equalsIgnoreCase(schema))
                    ? schema
                    : conn.getCatalog();
            return new SchemaContainer(catalog, null);
        }
        // PostgreSQL / Hive 等：catalog 即数据库，schema 即命名空间
        return new SchemaContainer(conn.getCatalog(), schema);
    }

    /**
     * 解析 Oracle 兼容方言的当前 schema（owner）。
     * OceanBase Oracle 模式的登录用户名可能带 tenant/cluster 后缀（如 SYS@tenant#cluster），
     * DatabaseMetaData.getUserName() 不一定等于数据字典 OWNER；优先查 SELECT USER FROM DUAL 取真实 schema，
     * 失败则回退 getMetaData().getUserName()。Oracle / 达梦保持原有 getUserName() 行为。
     */
    private String resolveOracleCurrentSchema(Connection conn, DatabaseMetaData meta, DataSource ds) {
        if (isOceanBaseOracle(ds)) {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT USER FROM DUAL")) {
                if (rs.next()) {
                    String user = rs.getString(1);
                    if (user != null && !user.isBlank()) {
                        return user;
                    }
                }
            } catch (SQLException e) {
                log.debug("OceanBase Oracle 查询当前用户失败，回退 getUserName(): {}", e.getMessage());
            }
        }
        try {
            return meta.getUserName();
        } catch (SQLException e) {
            return null;
        }
    }

    /**
     * 读取表归属的 schema 名。JDBC 元数据里 MySQL 把库名放在 TABLE_CAT（catalog）、TABLE_SCHEM 恒为 null；
     * schema 为空时回退到 TABLE_CAT（即 MySQL 库名），使发现结果能拿到正确库名，
     * 避免下游把 null 兜底成 PostgreSQL 的 "public" 导致 MySQL 取不到列（列信息全丢）。
     * PostgreSQL 的 TABLE_SCHEM 非空，回退不会触发。
     */
    private static String schemaOrCatalog(java.sql.ResultSet rs) throws SQLException {
        String sch = rs.getString("TABLE_SCHEM");
        return (sch == null || sch.isEmpty()) ? rs.getString("TABLE_CAT") : sch;
    }

    /** getImportedKeys 返回的外键子表归属：FKTABLE_SCHEM 为空时回退 FKTABLE_CAT（MySQL）。 */
    private static String fkSchemaOrCatalog(java.sql.ResultSet rs) throws SQLException {
        String sch = rs.getString("FKTABLE_SCHEM");
        return (sch == null || sch.isEmpty()) ? rs.getString("FKTABLE_CAT") : sch;
    }

    /**
     * 发现 MySQL 协议系（Doris / StarRocks / OceanBase MySQL）数据源的表
     * （通过 information_schema 直查，规避 DatabaseMetaData 的通配符兼容问题）
     */
    private List<TableSchema> discoverDorisTables(Connection conn, DataSource ds) throws SQLException {
        List<TableSchema> tables = new ArrayList<>();

        // 优先使用配置中的库名（未编码），其次回退到连接 catalog
        String database = "";
        String dbType = "doris";
        try {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            database = config.path("database").asText("");
            dbType = DbTypeUtil.resolveDbType(config);
        } catch (Exception ignored) {
            // 配置读取失败则回退到 catalog
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }
        boolean hasDatabase = database != null && !database.isEmpty();

        // Step 1: 一次性获取所有表名及表级注释
        List<String[]> tableRefs = new ArrayList<>();
        Map<String, String> tableRemarks = new LinkedHashMap<>();
        String tablesSql = "SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_COMMENT FROM information_schema.tables" +
                (hasDatabase ? " WHERE TABLE_SCHEMA = ?" : "");
        try (PreparedStatement ps = conn.prepareStatement(tablesSql)) {
            if (hasDatabase) {
                ps.setString(1, database);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sch = rs.getString("TABLE_SCHEMA");
                    String tbl = rs.getString("TABLE_NAME");
                    if (!hasDatabase && DbTypeUtil.isSystemSchema(dbType, sch)) {
                        continue;
                    }
                    tableRefs.add(new String[]{sch, tbl});
                    String remark = rs.getString("TABLE_COMMENT");
                    if (remark != null && !remark.isEmpty()) {
                        tableRemarks.put((sch != null ? sch + "." : "") + tbl, remark);
                    }
                }
            }
        }
        if (tableRefs.isEmpty()) {
            log.info("数据源 {} 未发现任何表", ds.getId());
            return tables;
        }

        // Step 2: 一次性获取所有列信息（含 COLUMN_KEY，用于识别主键列）
        Map<String, List<TableSchema.ColumnSchema>> allColumns = new LinkedHashMap<>();
        Map<String, List<String>> allPrimaryKeys = new LinkedHashMap<>();
        String colsSql = "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, DATA_TYPE, IS_NULLABLE, COLUMN_COMMENT, COLUMN_KEY" +
                " FROM information_schema.columns" + (hasDatabase ? " WHERE TABLE_SCHEMA = ?" : "") +
                " ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            if (hasDatabase) {
                ps.setString(1, database);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sch = rs.getString("TABLE_SCHEMA");
                    String tbl = rs.getString("TABLE_NAME");
                    if (!hasDatabase && DbTypeUtil.isSystemSchema(dbType, sch)) {
                        continue;
                    }
                    String key = (sch != null ? sch + "." : "") + tbl;
                    TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                    col.setName(rs.getString("COLUMN_NAME"));
                    col.setType(mapDorisType(rs.getString("DATA_TYPE")));
                    col.setLob(isLobTypeName(rs.getString("DATA_TYPE")));
                    col.setNullable("YES".equalsIgnoreCase(rs.getString("IS_NULLABLE")));
                    col.setComment(rs.getString("COLUMN_COMMENT"));
                    allColumns.computeIfAbsent(key, k -> new ArrayList<>()).add(col);
                    if (isKeyColumn(dbType, rs.getString("COLUMN_KEY"))) {
                        allPrimaryKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString("COLUMN_NAME"));
                    }
                }
            }
        }

        // Step 3: 组装结果（此类库无标准外键，外键留空；主键取自 COLUMN_KEY）
        for (String[] ref : tableRefs) {
            String key = (ref[0] != null ? ref[0] + "." : "") + ref[1];
            tables.add(TableSchema.builder()
                    .tableName(ref[1])
                    .schema(ref[0])
                    .columns(allColumns.getOrDefault(key, List.of()))
                    .primaryKey(allPrimaryKeys.getOrDefault(key, List.of()))
                    .foreignKeys(List.of())
                    .remarks(tableRemarks.get(key))
                    .build());
        }
        return tables;
    }

    /**
     * MySQL 协议系 information_schema 的 DATA_TYPE（字符串）映射到平台类型。
     * 覆盖 Doris / StarRocks / OceanBase MySQL 模式类型（含 Doris/StarRocks 的 V2 类型、LARGEINT、
     * OceanBase 的 TIMESTAMP/BIT/UNSIGNED 整型等）。
     */
    private String mapDorisType(String dataType) {
        if (dataType == null) {
            return "string";
        }
        String t = dataType.toUpperCase(Locale.ROOT).trim()
                .replace(" UNSIGNED", "").replace(" SIGNED", "").trim();
        return switch (t) {
            case "TINYINT", "SMALLINT", "MEDIUMINT", "INT", "INTEGER", "BIGINT", "LARGEINT" -> "integer";
            case "DECIMAL", "DECIMALV3", "NUMERIC" -> "decimal";
            case "FLOAT", "DOUBLE" -> "float";
            case "BOOLEAN", "BOOL", "BIT" -> "boolean";
            case "DATE", "DATEV2" -> "date";
            case "DATETIME", "DATETIMEV2", "TIMESTAMP" -> "datetime";
            case "BLOB", "TINYBLOB", "MEDIUMBLOB", "LONGBLOB", "BINARY", "VARBINARY" -> "binary";
            default -> "string";
        };
    }

    /**
     * information_schema.columns.COLUMN_KEY 判断是否为主键列。
     * <ul>
     *   <li>Doris / StarRocks：Unique 模型列标记为 'UNI'、Primary 模型列标记为 'PRI'，两者均视为主键；</li>
     *   <li>OceanBase MySQL 模式：仅 'PRI' 是真正主键（UNI 为普通唯一索引，可含 NULL，不用于 keyset 游标）。</li>
     * </ul>
     */
    private boolean isKeyColumn(String dbType, String columnKey) {
        if (columnKey == null) {
            return false;
        }
        String k = columnKey.trim().toUpperCase(Locale.ROOT);
        if ("PRI".equals(k)) {
            return true;
        }
        if ("UNI".equals(k)) {
            return !DbTypeUtil.isOceanBaseMysql(dbType);
        }
        return false;
    }

    /** information_schema.columns.DATA_TYPE → java.sql.Types（keyset 分页的游标/增量类型判定）。 */
    private int mapDorisTypeToSqlType(String dataType) {
        if (dataType == null) {
            return Types.VARCHAR;
        }
        String t = dataType.toUpperCase(Locale.ROOT).trim()
                .replace(" UNSIGNED", "").replace(" SIGNED", "").trim();
        return switch (t) {
            case "TINYINT", "SMALLINT", "MEDIUMINT" -> Types.SMALLINT;
            case "INT", "INTEGER" -> Types.INTEGER;
            case "BIGINT", "LARGEINT" -> Types.BIGINT;
            case "DECIMAL", "DECIMALV3", "NUMERIC" -> Types.DECIMAL;
            case "FLOAT" -> Types.FLOAT;
            case "DOUBLE" -> Types.DOUBLE;
            case "BOOLEAN", "BOOL" -> Types.BOOLEAN;
            case "BIT" -> Types.BIT;
            case "DATE", "DATEV2" -> Types.DATE;
            case "DATETIME", "DATETIMEV2", "TIMESTAMP" -> Types.TIMESTAMP;
            default -> Types.VARCHAR;
        };
    }

    /**
     * ClickHouse system.columns 的 type 字符串映射到平台类型。
     * 类型形如 Int64/UInt64/Float64/Decimal(38,10)/String/Date/DateTime/Nullable(...) 等。
     */
    private String mapClickHouseType(String type) {
        if (type == null) {
            return "string";
        }
        String upper = type.toUpperCase().trim();
        // 去掉 Nullable(...) 包装
        if (upper.startsWith("NULLABLE(") && upper.endsWith(")")) {
            upper = upper.substring("NULLABLE(".length(), upper.length() - 1).trim();
        }
        if (upper.startsWith("DATETIME")) {
            return "datetime";
        }
        if (upper.startsWith("DATE")) {
            return "date";
        }
        if (upper.startsWith("INT") || upper.startsWith("UINT")) {
            return "integer";
        }
        if (upper.startsWith("FLOAT") || upper.startsWith("DOUBLE")) {
            return "float";
        }
        if (upper.startsWith("DECIMAL")) {
            return "decimal";
        }
        if (upper.equals("BOOL") || upper.equals("BOOLEAN")) {
            return "boolean";
        }
        // 其余（String/FixedString/Enum/Array/Map/Tuple 等）视为 string
        return "string";
    }

    /**
     * 发现 ClickHouse 数据源的表（通过 system 表直查，规避 DatabaseMetaData 的主外键/通配符兼容问题）
     */
    private List<TableSchema> discoverClickHouseTables(Connection conn, DataSource ds) throws SQLException {
        List<TableSchema> tables = new ArrayList<>();

        // 优先使用配置中的库名，其次回退到连接 catalog/schema
        String database = "";
        try {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            database = config.path("database").asText("");
        } catch (Exception ignored) {
            // 配置读取失败则回退到连接元数据
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }
        if (database == null || database.isEmpty()) {
            database = conn.getSchema();
        }
        boolean hasDatabase = database != null && !database.isEmpty();

        // Step 1: 一次性获取所有表名
        List<String[]> tableRefs = new ArrayList<>();
        String tablesSql = "SELECT database, name FROM system.tables" +
                (hasDatabase ? " WHERE database = ?" : "") + " ORDER BY database, name";
        try (PreparedStatement ps = conn.prepareStatement(tablesSql)) {
            if (hasDatabase) {
                ps.setString(1, database);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tableRefs.add(new String[]{rs.getString("database"), rs.getString("name")});
                }
            }
        }
        if (tableRefs.isEmpty()) {
            log.info("ClickHouse数据源 {} 未发现任何表", ds.getId());
            return tables;
        }

        // Step 2: 一次性获取所有列信息
        Map<String, List<TableSchema.ColumnSchema>> allColumns = new LinkedHashMap<>();
        String colsSql = "SELECT database, table, name, type FROM system.columns" +
                (hasDatabase ? " WHERE database = ?" : "") + " ORDER BY database, table, position";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            if (hasDatabase) {
                ps.setString(1, database);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String sch = rs.getString("database");
                    String tbl = rs.getString("table");
                    String key = (sch != null ? sch + "." : "") + tbl;
                    TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                    col.setName(rs.getString("name"));
                    col.setType(mapClickHouseType(rs.getString("type")));
                    col.setNullable(true);
                    col.setComment(null);
                    allColumns.computeIfAbsent(key, k -> new ArrayList<>()).add(col);
                }
            }
        }

        // Step 3: 组装结果（ClickHouse 主外键不在浏览场景使用，留空）
        for (String[] ref : tableRefs) {
            String key = (ref[0] != null ? ref[0] + "." : "") + ref[1];
            tables.add(TableSchema.builder()
                    .tableName(ref[1])
                    .schema(ref[0])
                    .columns(allColumns.getOrDefault(key, List.of()))
                    .primaryKey(List.of())
                    .foreignKeys(List.of())
                    .build());
        }
        return tables;
    }

    /**
     * 发现 Oracle 数据源的表/视图（通过 ALL_* 数据字典按 owner 直查，规避 DatabaseMetaData "%" 模式的全量扫描）
     */
    private List<TableSchema> discoverOracleTables(Connection conn, DataSource ds) throws SQLException {
        List<TableSchema> tables = new ArrayList<>();
        DatabaseMetaData meta = conn.getMetaData();

        // 枚举 owner：当前用户 + ALL_OBJECTS 中可访问的 TABLE/VIEW 所属 schema（与 resolveDiscoveryContainers 一致）
        List<String> owners = resolveDiscoveryContainers(conn, meta, ds).stream()
                .map(SchemaContainer::schema)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (owners.isEmpty()) {
            log.info("Oracle数据源 {} 未发现可访问的 schema", ds.getId());
            return tables;
        }

        // Oracle IN 列表上限 1000 个表达式，owner 过多时按批查询、跨批合并结果（结果以 owner.table 为 key）
        List<String[]> tableRefs = new ArrayList<>();
        Map<String, String> tableRemarks = new LinkedHashMap<>();
        Map<String, List<TableSchema.ColumnSchema>> allColumns = new LinkedHashMap<>();
        Map<String, List<String>> allPrimaryKeys = new LinkedHashMap<>();
        Map<String, List<TableSchema.ForeignKeySchema>> allForeignKeys = new LinkedHashMap<>();

        final int batch = 900;
        for (int start = 0; start < owners.size(); start += batch) {
            List<String> chunk = owners.subList(start, Math.min(start + batch, owners.size()));
            String inClause = String.join(",", Collections.nCopies(chunk.size(), "?"));

            // Step 1: 表/视图名 + 表级注释（ALL_TAB_COMMENTS 同时覆盖 TABLE 与 VIEW）
            String tablesSql = "SELECT OWNER, TABLE_NAME, COMMENTS FROM ALL_TAB_COMMENTS WHERE OWNER IN (" + inClause + ")";
            try (PreparedStatement ps = conn.prepareStatement(tablesSql)) {
                for (int i = 0; i < chunk.size(); i++) ps.setString(i + 1, chunk.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String sch = rs.getString("OWNER");
                        String tbl = rs.getString("TABLE_NAME");
                        tableRefs.add(new String[]{sch, tbl});
                        String remarks = rs.getString("COMMENTS");
                        if (remarks != null && !remarks.isEmpty()) {
                            tableRemarks.put(sch + "." + tbl, remarks);
                        }
                    }
                }
            }

            // Step 2: 列信息（含类型标度、可空、列注释）
            String colsSql = "SELECT c.OWNER, c.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.NULLABLE, c.DATA_SCALE, "
                    + "cc.COMMENTS AS COL_COMMENT "
                    + "FROM ALL_TAB_COLUMNS c "
                    + "LEFT JOIN ALL_COL_COMMENTS cc ON cc.OWNER = c.OWNER AND cc.TABLE_NAME = c.TABLE_NAME AND cc.COLUMN_NAME = c.COLUMN_NAME "
                    + "WHERE c.OWNER IN (" + inClause + ") "
                    + "ORDER BY c.OWNER, c.TABLE_NAME, c.COLUMN_ID";
            try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
                for (int i = 0; i < chunk.size(); i++) ps.setString(i + 1, chunk.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String sch = rs.getString("OWNER");
                        String tbl = rs.getString("TABLE_NAME");
                        String key = sch + "." + tbl;
                        TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                        col.setName(rs.getString("COLUMN_NAME"));
                        col.setType(mapOracleType(rs.getString("DATA_TYPE"), rs.getObject("DATA_SCALE")));
                    col.setLob(isLobTypeName(rs.getString("DATA_TYPE")));
                        col.setNullable("Y".equalsIgnoreCase(rs.getString("NULLABLE")));
                        col.setComment(rs.getString("COL_COMMENT"));
                        allColumns.computeIfAbsent(key, k -> new ArrayList<>()).add(col);
                    }
                }
            }

            // Step 3: 主键（ALL_CONSTRAINTS type='P' + ALL_CONS_COLUMNS）
            String pkSql = "SELECT cc.OWNER, cc.TABLE_NAME, cc.COLUMN_NAME "
                    + "FROM ALL_CONSTRAINTS con JOIN ALL_CONS_COLUMNS cc "
                    + "ON cc.OWNER = con.OWNER AND cc.CONSTRAINT_NAME = con.CONSTRAINT_NAME AND cc.TABLE_NAME = con.TABLE_NAME "
                    + "WHERE con.CONSTRAINT_TYPE = 'P' AND con.OWNER IN (" + inClause + ") "
                    + "ORDER BY cc.OWNER, cc.TABLE_NAME, cc.POSITION";
            try (PreparedStatement ps = conn.prepareStatement(pkSql)) {
                for (int i = 0; i < chunk.size(); i++) ps.setString(i + 1, chunk.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String key = rs.getString("OWNER") + "." + rs.getString("TABLE_NAME");
                        allPrimaryKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString("COLUMN_NAME"));
                    }
                }
            }

            // Step 4: 外键（ALL_CONSTRAINTS type='R' + ALL_CONS_COLUMNS，关联被引用主键表/列）
            String fkSql = "SELECT fkcc.OWNER, fkcc.TABLE_NAME, fkcc.COLUMN_NAME, "
                    + "pkcc.TABLE_NAME AS PK_TABLE, pkcc.COLUMN_NAME AS PK_COLUMN, "
                    + "fkcon.CONSTRAINT_NAME, fkcc.POSITION "
                    + "FROM ALL_CONSTRAINTS fkcon "
                    + "JOIN ALL_CONS_COLUMNS fkcc ON fkcc.OWNER = fkcon.OWNER AND fkcc.CONSTRAINT_NAME = fkcon.CONSTRAINT_NAME AND fkcc.TABLE_NAME = fkcon.TABLE_NAME "
                    + "JOIN ALL_CONSTRAINTS pkcon ON pkcon.OWNER = fkcon.R_OWNER AND pkcon.CONSTRAINT_NAME = fkcon.R_CONSTRAINT_NAME "
                    + "JOIN ALL_CONS_COLUMNS pkcc ON pkcc.OWNER = pkcon.OWNER AND pkcc.CONSTRAINT_NAME = pkcon.CONSTRAINT_NAME AND pkcc.POSITION = fkcc.POSITION "
                    + "WHERE fkcon.CONSTRAINT_TYPE = 'R' AND fkcon.OWNER IN (" + inClause + ") "
                    + "ORDER BY fkcc.OWNER, fkcc.TABLE_NAME, fkcon.CONSTRAINT_NAME, fkcc.POSITION";
            try (PreparedStatement ps = conn.prepareStatement(fkSql)) {
                for (int i = 0; i < chunk.size(); i++) ps.setString(i + 1, chunk.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String key = rs.getString("OWNER") + "." + rs.getString("TABLE_NAME");
                        TableSchema.ForeignKeySchema fk = new TableSchema.ForeignKeySchema();
                        fk.setColumn(rs.getString("COLUMN_NAME"));
                        fk.setTargetTable(rs.getString("PK_TABLE"));
                        fk.setTargetColumn(rs.getString("PK_COLUMN"));
                        fk.setConstraintName(rs.getString("CONSTRAINT_NAME"));
                        int pos = rs.getInt("POSITION");
                        if (pos > 0) fk.setPosition(pos);
                        allForeignKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(fk);
                    }
                }
            }
        }

        if (tableRefs.isEmpty()) {
            log.info("Oracle数据源 {} 未发现任何表", ds.getId());
            return tables;
        }

        // Step 5: 组装
        for (String[] ref : tableRefs) {
            String key = ref[0] + "." + ref[1];
            tables.add(TableSchema.builder()
                    .tableName(ref[1])
                    .schema(ref[0])
                    .columns(allColumns.getOrDefault(key, List.of()))
                    .primaryKey(allPrimaryKeys.getOrDefault(key, List.of()))
                    .foreignKeys(allForeignKeys.getOrDefault(key, List.of()))
                    .remarks(tableRemarks.get(key))
                    .build());
        }
        return tables;
    }

    /**
     * Oracle / 达梦 DM 的 ALL_TAB_COLUMNS.DATA_TYPE 字符串映射到平台类型。
     * NUMBER/DEC/DECIMAL/NUMERIC 按标度区分整数/小数（主键、计数类 NUMBER(p,0) 视为整数）；
     * 达梦额外支持 BIGINT/TINYINT/BIT/BOOLEAN/VARCHAR/TEXT 等，此处一并覆盖（对 Oracle 无副作用）。
     */
    private String mapOracleType(String dataType, Object scaleObj) {
        if (dataType == null) {
            return "string";
        }
        String upper = dataType.toUpperCase(Locale.ROOT).trim();
        if (upper.startsWith("NUMBER") || upper.equals("DEC") || upper.equals("DECIMAL") || upper.equals("NUMERIC")) {
            return (scaleObj instanceof Number n && n.intValue() == 0) ? "integer" : "decimal";
        }
        if (upper.equals("INTEGER") || upper.equals("INT") || upper.equals("SMALLINT")
                || upper.equals("BIGINT") || upper.equals("TINYINT")) {
            return "integer";
        }
        if (upper.startsWith("BINARY_FLOAT") || upper.startsWith("BINARY_DOUBLE")
                || upper.startsWith("FLOAT") || upper.equals("REAL") || upper.equals("DOUBLE")
                || upper.startsWith("DOUBLE PRECISION")) {
            return "float";
        }
        if (upper.equals("DATE")) {
            return "date";
        }
        if (upper.startsWith("TIMESTAMP") || upper.equals("DATETIME") || upper.equals("TIME")) {
            return "datetime";
        }
        if (upper.equals("BIT") || upper.equals("BOOLEAN") || upper.equals("BOOL")) {
            return "boolean";
        }
        // 二进制：BLOB / RAW / LONG RAW（值经 base64 编码）；BFILE 是文件定位器，读出来是路径串，仍按 string
        if (upper.equals("BLOB") || upper.equals("RAW") || upper.equals("LONG RAW")) {
            return "binary";
        }
        return "string";
    }

    /**
     * 获取 ClickHouse 数据源的表结构（通过 system.columns 直查，规避 DatabaseMetaData 主外键兼容问题）
     */
    private TableSchema getClickHouseTableSchema(Connection conn, DataSource ds, String schema, String tableName) throws SQLException {
        validateIdentifier(tableName, "表名");

        String database = (schema != null && !schema.isEmpty()) ? schema : null;
        if (database == null || database.isEmpty()) {
            try {
                JsonNode config = objectMapper.readTree(ds.getConfigJson());
                database = config.path("database").asText("");
            } catch (Exception ignored) {
                // 配置读取失败则回退到连接元数据
            }
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }
        if (database == null || database.isEmpty()) {
            database = conn.getSchema();
        }

        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        String colsSql = "SELECT name, type FROM system.columns WHERE database = ? AND table = ? ORDER BY position";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            ps.setString(1, database);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                    col.setName(rs.getString("name"));
                    col.setType(mapClickHouseType(rs.getString("type")));
                    col.setNullable(true);
                    col.setComment(null);
                    columns.add(col);
                }
            }
        }

        return TableSchema.builder()
                .tableName(tableName)
                .schema(database)
                .columns(columns)
                .primaryKey(List.of())
                .foreignKeys(List.of())
                .build();
    }

    /**
     * 获取 ClickHouse 表的列名及对应 SQL 类型（用于 keyset 分页，规避 DatabaseMetaData.getColumns 对 CH 支持不完整的问题）
     */
    private List<Map<String, Object>> getClickHouseKeysetColumns(Connection conn, DataSource ds, String schema, String tableName) throws SQLException {
        String database = (schema != null && !schema.isEmpty()) ? schema : null;
        if (database == null || database.isEmpty()) {
            try {
                JsonNode config = objectMapper.readTree(ds.getConfigJson());
                database = config.path("database").asText("");
            } catch (Exception ignored) {
                // 配置读取失败则回退到连接元数据
            }
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }
        if (database == null || database.isEmpty()) {
            database = conn.getSchema();
        }

        List<Map<String, Object>> result = new ArrayList<>();
        String colsSql = "SELECT name, type FROM system.columns WHERE database = ? AND table = ? ORDER BY position";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            ps.setString(1, database);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> info = new LinkedHashMap<>();
                    info.put("name", rs.getString("name"));
                    info.put("sqlType", mapClickHouseTypeToSqlType(rs.getString("type")));
                    info.put("typeName", rs.getString("type"));
                    result.add(info);
                }
            }
        }
        return result;
    }

    /** Doris keyset 分页元数据：列（名 + SQL 类型）+ 主键列（COLUMN_KEY 识别）。 */
    private record DorisKeysetMeta(List<Map<String, Object>> columns, List<String> pkColumns) {}

    /**
     * 获取 MySQL 协议系（Doris / StarRocks / OceanBase MySQL）表的列名/类型与主键列（用于 keyset 分页），
     * information_schema.columns 直查，规避 DatabaseMetaData.getColumns/getPrimaryKeys 的通配符兼容问题；
     * 主键列由 COLUMN_KEY 识别，与 getDorisTableSchema 口径一致。
     */
    private DorisKeysetMeta getDorisKeysetMeta(Connection conn, DataSource ds, String schema, String tableName,
            String dbType) throws SQLException {
        String database = (schema != null && !schema.isEmpty()) ? schema : null;
        if (database == null || database.isEmpty()) {
            try {
                JsonNode config = objectMapper.readTree(ds.getConfigJson());
                database = config.path("database").asText("");
            } catch (Exception ignored) {
                // 配置读取失败则回退到 catalog
            }
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }

        List<Map<String, Object>> columns = new ArrayList<>();
        List<String> pkColumns = new ArrayList<>();
        String colsSql = "SELECT COLUMN_NAME, DATA_TYPE, COLUMN_KEY FROM information_schema.columns" +
                " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            ps.setString(1, database);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString("COLUMN_NAME");
                    String dataType = rs.getString("DATA_TYPE");
                    Map<String, Object> info = new LinkedHashMap<>();
                    info.put("name", name);
                    info.put("sqlType", mapDorisTypeToSqlType(dataType));
                    info.put("typeName", dataType);
                    columns.add(info);
                    if (isKeyColumn(dbType, rs.getString("COLUMN_KEY"))) {
                        pkColumns.add(name);
                    }
                }
            }
        }
        return new DorisKeysetMeta(columns, pkColumns);
    }

    /**
     * ClickHouse 类型字符串映射到 java.sql.Types（用于 keyset 分页的增量时间戳转换）
     */
    private int mapClickHouseTypeToSqlType(String type) {
        if (type == null) {
            return Types.VARCHAR;
        }
        String upper = type.toUpperCase().trim();
        if (upper.startsWith("NULLABLE(") && upper.endsWith(")")) {
            upper = upper.substring("NULLABLE(".length(), upper.length() - 1).trim();
        }
        if (upper.startsWith("DATETIME") || upper.startsWith("TIMESTAMP")) {
            return Types.TIMESTAMP;
        }
        if (upper.startsWith("DATE")) {
            return Types.DATE;
        }
        if (upper.startsWith("INT") || upper.startsWith("UINT")) {
            return Types.BIGINT;
        }
        if (upper.startsWith("FLOAT")) {
            return Types.FLOAT;
        }
        if (upper.startsWith("DOUBLE")) {
            return Types.DOUBLE;
        }
        if (upper.startsWith("DECIMAL")) {
            return Types.DECIMAL;
        }
        if (upper.equals("BOOL") || upper.equals("BOOLEAN")) {
            return Types.BOOLEAN;
        }
        return Types.VARCHAR;
    }

    @Override
    public TableSchema getTableSchema(String id, String schema, String tableName) {
        DataSource ds = getById(id);
        TableSchema result;
        try (Connection conn = createJdbcConnection(ds)) {
            // Doris / StarRocks / OceanBase MySQL 通过 MySQL 协议接入，getImportedKeys/getPrimaryKeys
            // 会触发 SHOW KEYS / 外键查询，存在兼容风险，因此走 information_schema 直查路径。
            if (isInfoSchemaMysql(ds)) {
                result = getDorisTableSchema(conn, ds, schema, tableName);
            } else if (isClickHouse(ds)) {
                // ClickHouse 的 DatabaseMetaData 主外键/通配符支持不完整，走 system 表直查路径。
                result = getClickHouseTableSchema(conn, ds, schema, tableName);
            } else if (isOracle(ds) || isDameng(ds) || isOceanBaseOracle(ds)) {
                // Oracle（含 OceanBase Oracle 模式）单表结构走 ALL_* 视图按 owner+table 直查，
                // 规避 DatabaseMetaData 的 "%" 全量扫描
                result = getOracleTableSchema(conn, ds, schema, tableName);
            } else {
                DatabaseMetaData meta = conn.getMetaData();
                // 解析单表查询的 catalog/schema 组合（Oracle 无 catalog；MySQL catalog 即数据库）
                SchemaContainer c = resolveTableContainer(ds, conn, schema);
                result = getTableSchemaFromMeta(meta, c.catalog(), c.schema(), tableName);
            }
        } catch (Exception e) {
            throw new BusinessException("获取表结构失败[" + ds.getName() + "]: " + e.getMessage());
        }
        // 手工主键覆盖优先于自动识别（含列存在性校验与漂移标记）；用原始 schema 入参查覆盖，
        // 与 savePkOverride 存储时用的 schema 一致，避免 getTableSchema 内部规范化后 schema 不一致导致查不到。
        applySinglePkOverride(id, schema, result);
        return result;
    }

    // ==================== 手工主键覆盖（PK Override） ====================

    @Override
    public List<PkOverride> listPkOverrides(String id) {
        getById(id); // 校验数据源存在
        return pkOverrideRepository.findByDatasourceId(id);
    }

    @Override
    @Transactional
    public PkOverride savePkOverride(String id, String schema, String tableName, List<String> pkColumns) {
        DataSource ds = getById(id);
        String normSchema = normalizeSchema(schema);
        if (tableName == null || tableName.isBlank()) {
            throw new BusinessException("表名不能为空");
        }
        // 去重、去空、保持顺序
        List<String> cols = (pkColumns == null ? List.<String>of() : pkColumns)
                .stream().filter(c -> c != null && !c.isBlank())
                .map(String::trim).distinct().collect(Collectors.toList());
        // 空列表视为清除覆盖，恢复自动识别
        if (cols.isEmpty()) {
            deletePkOverride(id, schema, tableName);
            return null;
        }
        // 仅 JDBC 数据源有物理主键概念
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("仅 JDBC 数据源支持手工主键配置");
        }
        // 校验覆盖列均存在于表结构：配置指向不存在列会让 keyset 分页/实例身份列直接报错；
        // getTableSchema 在表不存在时抛异常，天然拒绝保存孤儿覆盖。
        Set<String> actual = tableColumnNames(getTableSchema(id, schema, tableName));
        if (actual.isEmpty()) {
            throw new BusinessException("无法获取表结构列信息: " + tableName);
        }
        for (String c : cols) {
            if (!actual.contains(c.toLowerCase(Locale.ROOT))) {
                throw new BusinessException("列不存在于表中，无法设为主键: " + c);
            }
        }
        PkOverride override = findPkOverride(id, normSchema, tableName).orElse(null);
        if (override == null) {
            override = PkOverride.builder()
                    .datasourceId(id).schemaName(normSchema).tableName(tableName).build();
        } else if (!normSchema.equals(override.getSchemaName())) {
            // 旧空 schema 覆盖迁移到真实库名，避免后续按库名查不到
            override.setSchemaName(normSchema);
        }
        override.setTenantId(ds.getTenantId() != null ? ds.getTenantId() : "default");
        try {
            override.setPkColumns(objectMapper.writeValueAsString(cols));
        } catch (Exception e) {
            throw new BusinessException("序列化主键列失败: " + e.getMessage());
        }
        invalidateTableCaches(id);
        return pkOverrideRepository.save(override);
    }

    @Override
    @Transactional
    public void deletePkOverride(String id, String schema, String tableName) {
        findPkOverride(id, schema, tableName).ifPresent(pkOverrideRepository::delete);
        invalidateTableCaches(id);
    }

    /** 归一 schema：null/空串统一为空串，保证唯一键与查询一致。 */
    private String normalizeSchema(String schema) {
        return (schema == null || schema.isEmpty()) ? "" : schema;
    }

    /**
     * 查找主键覆盖，兼容历史空 schema key：改前 MySQL 表发现 schema 为 null，
     * savePkOverride 归一为 "" 落库；改后表 schema 变真实库名，主 key 查不到时回退 "" 自愈存量覆盖，无需迁移。
     */
    private Optional<PkOverride> findPkOverride(String datasourceId, String schema, String tableName) {
        String primary = normalizeSchema(schema);
        Optional<PkOverride> ov = pkOverrideRepository
                .findByDatasourceIdAndSchemaNameAndTableName(datasourceId, primary, tableName);
        if (ov.isPresent() || primary.isEmpty()) {
            return ov;
        }
        return pkOverrideRepository.findByDatasourceIdAndSchemaNameAndTableName(datasourceId, "", tableName);
    }

    /** override map 的定位键。 */
    private String overrideKey(String schema, String tableName) {
        return normalizeSchema(schema) + "\u0000" + tableName;
    }

    /** 解析 pk_columns JSON 数组为列名列表。 */
    private List<String> parsePkColumns(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonNode node = objectMapper.readTree(json);
            if (!node.isArray()) return List.of();
            List<String> cols = new ArrayList<>();
            for (JsonNode c : node) cols.add(c.asText());
            return cols;
        } catch (Exception e) {
            log.warn("解析 pk_columns JSON 失败: {}", json, e);
            return List.of();
        }
    }

    /** 一次性加载某数据源全部 override → 定位键 → 列名列表。 */
    private Map<String, List<String>> loadPkOverrideMap(String datasourceId) {
        List<PkOverride> all = pkOverrideRepository.findByDatasourceId(datasourceId);
        if (all == null || all.isEmpty()) return Map.of();
        Map<String, List<String>> map = new HashMap<>();
        for (PkOverride o : all) {
            List<String> cols = parsePkColumns(o.getPkColumns());
            if (!cols.isEmpty()) map.put(overrideKey(o.getSchemaName(), o.getTableName()), cols);
        }
        return map;
    }

    /** 从 TableSchema 取列名集合（小写）。 */
    private Set<String> tableColumnNames(TableSchema t) {
        if (t == null || t.getColumns() == null) return Set.of();
        return t.getColumns().stream().map(c -> c.getName().toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    /** 批量应用手工主键覆盖（discoverTables/discoverTableSummaries 返回前调用）。 */
    private void applyPkOverrides(String datasourceId, List<TableSchema> tables) {
        if (tables == null || tables.isEmpty()) return;
        Map<String, List<String>> overrides = loadPkOverrideMap(datasourceId);
        if (overrides.isEmpty()) return;
        for (TableSchema t : tables) {
            List<String> ov = overrides.get(overrideKey(t.getSchema(), t.getTableName()));
            if (ov == null && t.getSchema() != null && !t.getSchema().isEmpty()) {
                // 存量自愈：旧 MySQL 覆盖以空 schema 落库，改后表 schema 变真实库名，回退查空 schema
                ov = overrides.get(overrideKey("", t.getTableName()));
            }
            if (ov == null) continue;
            List<String> autoPk = t.getPrimaryKey() == null ? List.of() : t.getPrimaryKey();
            // 有列信息时做列存在性校验：覆盖列被源库删除则回退自动识别，防 keyset 分页引用不存在列
            Set<String> colSet = tableColumnNames(t);
            if (!colSet.isEmpty() && ov.stream().anyMatch(c -> !colSet.contains(c.toLowerCase(Locale.ROOT)))) {
                t.setPkSource("auto");
                continue;
            }
            t.setPrimaryKey(ov);
            t.setPkSource(sameColumns(autoPk, ov) ? "override" : "override-stale");
        }
    }

    /** 单表应用手工主键覆盖（getTableSchema 返回前调用，含列存在性校验与漂移标记）。 */
    private void applySinglePkOverride(String datasourceId, String schema, TableSchema t) {
        if (t == null) return;
        Optional<PkOverride> ov = findPkOverride(datasourceId, schema, t.getTableName());
        if (ov.isEmpty()) { t.setPkSource("auto"); return; }
        List<String> cols = parsePkColumns(ov.get().getPkColumns());
        if (cols.isEmpty()) { t.setPkSource("auto"); return; }
        List<String> autoPk = t.getPrimaryKey() == null ? List.of() : t.getPrimaryKey();
        Set<String> colSet = tableColumnNames(t);
        if (!colSet.isEmpty() && cols.stream().anyMatch(c -> !colSet.contains(c.toLowerCase(Locale.ROOT)))) {
            t.setPkSource("auto"); // 覆盖列已不存在，回退自动识别
            return;
        }
        t.setPrimaryKey(cols);
        t.setPkSource(sameColumns(autoPk, cols) ? "override" : "override-stale");
    }

    /** 单表主键解析：应用手工覆盖（带列存在性校验），返回最终主键列，供 keyset 分页等使用。 */
    private List<String> resolvePkColumns(String datasourceId, String schema, String tableName,
            List<String> autoPk, Set<String> colNames) {
        Optional<PkOverride> ov = findPkOverride(datasourceId, schema, tableName);
        if (ov.isEmpty()) return autoPk;
        List<String> cols = parsePkColumns(ov.get().getPkColumns());
        if (cols.isEmpty()) return autoPk;
        if (colNames != null && !colNames.isEmpty()
                && cols.stream().anyMatch(c -> !colNames.contains(c.toLowerCase(Locale.ROOT)))) {
            return autoPk; // 覆盖列已不存在，回退自动识别
        }
        return cols;
    }

    private boolean sameColumns(List<String> a, List<String> b) {
        if (a == null || b == null) return false;
        if (a.size() != b.size()) return false;
        List<String> la = a.stream().map(c -> c.toLowerCase(Locale.ROOT)).sorted().toList();
        List<String> lb = b.stream().map(c -> c.toLowerCase(Locale.ROOT)).sorted().toList();
        return la.equals(lb);
    }

    /** 失效表发现/元数据缓存，使覆盖修改立即生效。 */
    private void invalidateTableCaches(String datasourceId) {
        discoverCache.remove(datasourceId);
        summaryDiscoverCache.remove(datasourceId);
        tableMetaCache.clear();
    }

    /**
     * 获取 Doris 数据源的表结构（通过 information_schema 直查，规避 DatabaseMetaData 外键/通配符兼容问题）
     */
    private TableSchema getDorisTableSchema(Connection conn, DataSource ds, String schema, String tableName) throws SQLException {
        validateIdentifier(tableName, "表名");

        // 库名解析：优先入参 schema，其次配置，最后连接 catalog
        String database = (schema != null && !schema.isEmpty()) ? schema : null;
        String dbType = "doris";
        if (database == null || database.isEmpty()) {
            try {
                JsonNode config = objectMapper.readTree(ds.getConfigJson());
                database = config.path("database").asText("");
                dbType = DbTypeUtil.resolveDbType(config);
            } catch (Exception ignored) {
                // 配置读取失败则回退到 catalog
            }
        } else {
            dbType = effectiveDbType(ds);
        }
        if (database == null || database.isEmpty()) {
            database = conn.getCatalog();
        }

        // 列信息（含 COLUMN_KEY，用于识别主键列）。部分 StarRocks 版本的 information_schema.columns
        // 可能没有 EXTRA 列，先按完整列查询，失败后自动回退到不含 EXTRA 的查询。
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        List<String> primaryKey = new ArrayList<>();
        String colsSql = "SELECT COLUMN_NAME, DATA_TYPE, IS_NULLABLE, COLUMN_COMMENT, EXTRA, COLUMN_KEY" +
                " FROM information_schema.columns WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?" +
                " ORDER BY ORDINAL_POSITION";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            ps.setString(1, database);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                    col.setName(rs.getString("COLUMN_NAME"));
                    col.setType(mapDorisType(rs.getString("DATA_TYPE")));
                    col.setLob(isLobTypeName(rs.getString("DATA_TYPE")));
                    col.setNullable("YES".equalsIgnoreCase(rs.getString("IS_NULLABLE")));
                    col.setComment(rs.getString("COLUMN_COMMENT"));
                    // MySQL 协议的 information_schema 兼容：auto_increment 列在 EXTRA 含 "auto_increment"
                    String extra = rs.getString("EXTRA");
                    col.setAutoIncrement(extra != null && extra.toLowerCase(Locale.ROOT).contains("auto_increment"));
                    columns.add(col);
                    if (isKeyColumn(dbType, rs.getString("COLUMN_KEY"))) {
                        primaryKey.add(rs.getString("COLUMN_NAME"));
                    }
                }
            }
        } catch (SQLException e) {
            // 回退：不含 EXTRA 列（StarRocks 部分版本）
            columns.clear();
            primaryKey.clear();
            String fallbackSql = "SELECT COLUMN_NAME, DATA_TYPE, IS_NULLABLE, COLUMN_COMMENT, COLUMN_KEY" +
                    " FROM information_schema.columns WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?" +
                    " ORDER BY ORDINAL_POSITION";
            try (PreparedStatement ps = conn.prepareStatement(fallbackSql)) {
                ps.setString(1, database);
                ps.setString(2, tableName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                        col.setName(rs.getString("COLUMN_NAME"));
                        col.setType(mapDorisType(rs.getString("DATA_TYPE")));
                        col.setLob(isLobTypeName(rs.getString("DATA_TYPE")));
                        col.setNullable("YES".equalsIgnoreCase(rs.getString("IS_NULLABLE")));
                        col.setComment(rs.getString("COLUMN_COMMENT"));
                        columns.add(col);
                        if (isKeyColumn(dbType, rs.getString("COLUMN_KEY"))) {
                            primaryKey.add(rs.getString("COLUMN_NAME"));
                        }
                    }
                }
            }
        }

        // 表级注释（部分版本无 TABLE_COMMENT 时降级为空，不影响表结构）
        String tableRemarks = null;
        String remarksSql = "SELECT TABLE_COMMENT FROM information_schema.tables WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try (PreparedStatement ps = conn.prepareStatement(remarksSql)) {
            ps.setString(1, database);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    tableRemarks = rs.getString("TABLE_COMMENT");
                }
            }
        } catch (SQLException e) {
            log.debug("读取表注释失败，忽略: {}", e.getMessage());
        }

        // 此类库无标准外键，外键留空；主键取自 COLUMN_KEY
        return TableSchema.builder()
                .tableName(tableName)
                .schema(database)
                .columns(columns)
                .primaryKey(primaryKey)
                .foreignKeys(List.of())
                .remarks(tableRemarks)
                .build();
    }

    /**
     * 获取 Oracle 数据源的表结构（通过 ALL_* 数据字典按 owner+table 直查）
     */
    private TableSchema getOracleTableSchema(Connection conn, DataSource ds, String schema, String tableName) throws SQLException {
        validateIdentifier(tableName, "表名");

        // Oracle 的 schema 即用户名（owner）；未传入时回退到当前连接用户
        String owner = (schema != null && !schema.isEmpty()) ? schema
                : resolveOracleCurrentSchema(conn, conn.getMetaData(), ds);
        if (owner == null || owner.isEmpty()) {
            owner = resolveDiscoveryContainers(conn, conn.getMetaData(), ds).stream()
                    .map(SchemaContainer::schema)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        }
        if (owner == null || owner.isEmpty()) {
            throw new BusinessException("无法确定 Oracle 表所属 schema: " + tableName);
        }
        validateIdentifier(owner, "schema");

        // 表级注释
        String tableRemarks = null;
        String remarksSql = "SELECT COMMENTS FROM ALL_TAB_COMMENTS WHERE OWNER = ? AND TABLE_NAME = ?";
        try (PreparedStatement ps = conn.prepareStatement(remarksSql)) {
            ps.setString(1, owner);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    tableRemarks = rs.getString("COMMENTS");
                }
            }
        }

        // 列信息（含列注释、可空、类型标度）
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        // Oracle 12c+ IDENTITY 列识别：11g 无 ALL_TAB_IDENTITY_COLS 视图、达梦也可能无，容错忽略（autoIncrement 保持 null 回退白名单）。
        boolean oracleIdentityAvailable = false;
        Set<String> oracleIdentityCols = new LinkedHashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COLUMN_NAME FROM ALL_TAB_IDENTITY_COLS WHERE OWNER = ? AND TABLE_NAME = ?")) {
            ps.setString(1, owner);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    oracleIdentityCols.add(rs.getString("COLUMN_NAME"));
                }
            }
            oracleIdentityAvailable = true;
        } catch (SQLException ignore) {
            // 视图不存在（11g/达梦）或权限不足：autoIncrement 保持 null，由下游回退列名白名单
        }
        String colsSql = "SELECT c.COLUMN_NAME, c.DATA_TYPE, c.NULLABLE, c.DATA_SCALE, "
                + "cc.COMMENTS AS COL_COMMENT "
                + "FROM ALL_TAB_COLUMNS c "
                + "LEFT JOIN ALL_COL_COMMENTS cc ON cc.OWNER = c.OWNER AND cc.TABLE_NAME = c.TABLE_NAME AND cc.COLUMN_NAME = c.COLUMN_NAME "
                + "WHERE c.OWNER = ? AND c.TABLE_NAME = ? "
                + "ORDER BY c.COLUMN_ID";
        try (PreparedStatement ps = conn.prepareStatement(colsSql)) {
            ps.setString(1, owner);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                    col.setName(rs.getString("COLUMN_NAME"));
                    col.setType(mapOracleType(rs.getString("DATA_TYPE"), rs.getObject("DATA_SCALE")));
                    col.setLob(isLobTypeName(rs.getString("DATA_TYPE")));
                    col.setNullable("Y".equalsIgnoreCase(rs.getString("NULLABLE")));
                    col.setComment(rs.getString("COL_COMMENT"));
                    // IDENTITY 列：视图可用时精确识别（命中=自增 true / 未命中=非自增 false），不可用时保持 null
                    if (oracleIdentityAvailable) {
                        col.setAutoIncrement(oracleIdentityCols.contains(col.getName()));
                    }
                    columns.add(col);
                }
            }
        }

        // 主键
        List<String> primaryKeys = new ArrayList<>();
        String pkSql = "SELECT cc.COLUMN_NAME "
                + "FROM ALL_CONSTRAINTS con JOIN ALL_CONS_COLUMNS cc "
                + "ON cc.OWNER = con.OWNER AND cc.CONSTRAINT_NAME = con.CONSTRAINT_NAME AND cc.TABLE_NAME = con.TABLE_NAME "
                + "WHERE con.CONSTRAINT_TYPE = 'P' AND con.OWNER = ? AND con.TABLE_NAME = ? "
                + "ORDER BY cc.POSITION";
        try (PreparedStatement ps = conn.prepareStatement(pkSql)) {
            ps.setString(1, owner);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    primaryKeys.add(rs.getString("COLUMN_NAME"));
                }
            }
        }

        // 外键
        List<TableSchema.ForeignKeySchema> foreignKeys = new ArrayList<>();
        String fkSql = "SELECT fkcc.COLUMN_NAME, pkcc.TABLE_NAME AS PK_TABLE, pkcc.COLUMN_NAME AS PK_COLUMN, "
                + "fkcon.CONSTRAINT_NAME, fkcc.POSITION "
                + "FROM ALL_CONSTRAINTS fkcon "
                + "JOIN ALL_CONS_COLUMNS fkcc ON fkcc.OWNER = fkcon.OWNER AND fkcc.CONSTRAINT_NAME = fkcon.CONSTRAINT_NAME AND fkcc.TABLE_NAME = fkcon.TABLE_NAME "
                + "JOIN ALL_CONSTRAINTS pkcon ON pkcon.OWNER = fkcon.R_OWNER AND pkcon.CONSTRAINT_NAME = fkcon.R_CONSTRAINT_NAME "
                + "JOIN ALL_CONS_COLUMNS pkcc ON pkcc.OWNER = pkcon.OWNER AND pkcc.CONSTRAINT_NAME = pkcon.CONSTRAINT_NAME AND pkcc.POSITION = fkcc.POSITION "
                + "WHERE fkcon.CONSTRAINT_TYPE = 'R' AND fkcon.OWNER = ? AND fkcon.TABLE_NAME = ? "
                + "ORDER BY fkcon.CONSTRAINT_NAME, fkcc.POSITION";
        try (PreparedStatement ps = conn.prepareStatement(fkSql)) {
            ps.setString(1, owner);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TableSchema.ForeignKeySchema fk = new TableSchema.ForeignKeySchema();
                    fk.setColumn(rs.getString("COLUMN_NAME"));
                    fk.setTargetTable(rs.getString("PK_TABLE"));
                    fk.setTargetColumn(rs.getString("PK_COLUMN"));
                    fk.setConstraintName(rs.getString("CONSTRAINT_NAME"));
                    int pos = rs.getInt("POSITION");
                    if (pos > 0) fk.setPosition(pos);
                    foreignKeys.add(fk);
                }
            }
        }

        return TableSchema.builder()
                .tableName(tableName)
                .schema(owner)
                .columns(columns)
                .primaryKey(primaryKeys)
                .foreignKeys(foreignKeys)
                .remarks(tableRemarks)
                .build();
    }

    /**
     * 创建 JDBC 连接
     */
    Connection createJdbcConnection(DataSource ds) throws Exception {
        JsonNode config = objectMapper.readTree(ds.getConfigJson());

        String driver;
        String url;
        String username = config.path("username").asText("root");
        String password = config.path("password").asText("");

        String host = config.path("host").asText("localhost");
        String database = config.path("database").asText("");
        String encodedDatabase = database.isEmpty() ? "" : URLEncoder.encode(database, StandardCharsets.UTF_8);

        switch (ds.getType()) {
            case jdbc:
                // 根据URL或参数构建连接
                if (config.has("url") && !config.get("url").asText().isEmpty()) {
                    url = config.get("url").asText();
                    // StarRocks 的 jdbc:starrocks:// 前缀归一化为 MySQL 驱动可识别的 jdbc:mysql://
                    url = JdbcConnectionUtil.normalizeUrl(url);
                    // 从URL推断driver
                    if (url.startsWith("jdbc:mysql:")) {
                        driver = "com.mysql.cj.jdbc.Driver";
                        // 注入连接超时参数，避免连接不可达时长时间阻塞
                        if (!url.contains("connectTimeout=")) {
                            url += (url.contains("?") ? "&" : "?") + "connectTimeout=5000";
                        }
                        if (!url.contains("socketTimeout=")) {
                            url += "&socketTimeout=30000";
                        }
                        // 重写批量 INSERT 为多值单语句，否则 addBatch/executeBatch 被静默降级为逐条执行
                        if (!url.contains("rewriteBatchedStatements=")) {
                            url += "&rewriteBatchedStatements=true";
                        }
                        // MySQL 8 默认 caching_sha2_password，非 SSL 连接需允许公钥检索，否则报 Public Key Retrieval is not allowed
                        if (!url.contains("allowPublicKeyRetrieval=")) {
                            url += "&allowPublicKeyRetrieval=true";
                        }
                    } else if (url.startsWith("jdbc:oceanbase:")) {
                        driver = "com.oceanbase.jdbc.Driver";
                        // OceanBase Connector/J（MariaDB 系驱动）：超时单位为毫秒；注入基础参数避免连接/查询无限阻塞
                        url = appendJdbcParamIfMissing(url, "connectTimeout", "5000");
                        url = appendJdbcParamIfMissing(url, "socketTimeout", "30000");
                        url = appendJdbcParamIfMissing(url, "rewriteBatchedStatements", "true");
                        url = appendJdbcParamIfMissing(url, "useSSL", "false");
                    } else if (url.startsWith("jdbc:postgresql:")) {
                        driver = "org.postgresql.Driver";
                        // 确保PostgreSQL返回列注释（COMMENT ON COLUMN）
                        if (!url.contains("remarksReporting=true")) {
                            url += (url.contains("?") ? "&" : "?") + "remarksReporting=true";
                        }
                        // 批量 INSERT 重写为多值单语句，大幅减少往返次数
                        if (!url.contains("reWriteBatchedInserts=")) {
                            url += "&reWriteBatchedInserts=true";
                        }
                        // PG 系列驱动默认 socketTimeout=0（读永不超时），连接/查询挂起会无限阻塞
                        // 直至占满 Tomcat 线程池；显式注入秒级超时兜底（PG 驱动单位为秒，非毫秒）
                        if (!url.contains("connectTimeout=")) {
                            url += "&connectTimeout=10";
                        }
                        if (!url.contains("socketTimeout=")) {
                            url += "&socketTimeout=30";
                        }
                    } else if (url.startsWith("jdbc:hive2:")) {
                        driver = "org.apache.hive.jdbc.HiveDriver";
                    } else if (url.startsWith("jdbc:clickhouse:") || url.startsWith("jdbc:ch:")) {
                        driver = "com.clickhouse.jdbc.ClickHouseDriver";
                    } else if (url.startsWith("jdbc:dm:")) {
                        driver = "dm.jdbc.driver.DmDriver";
                    } else if (url.startsWith("jdbc:gaussdb:")) {
                        // 华为商用 GaussDB（分布式数据库）：虽与 PG 线缆兼容，但 SCRAM 认证不兼容，
                        // 复用 stock pgjdbc 会报 "Invalid SCRAM client initialization"，必须用华为官方驱动。
                        // com.huawei.gaussdb.jdbc.Driver 使用独立包名，不会与 org.postgresql.Driver 类冲突。
                        driver = "com.huawei.gaussdb.jdbc.Driver";
                        if (!url.contains("remarksReporting=true")) {
                            url += (url.contains("?") ? "&" : "?") + "remarksReporting=true";
                        }
                        if (!url.contains("reWriteBatchedInserts=")) {
                            url += "&reWriteBatchedInserts=true";
                        }
                        // 华为 GaussDB 驱动默认 socketTimeout=0（读永不超时），连接/查询挂起会无限阻塞
                        // 直至占满 Tomcat 线程池；显式注入秒级超时兜底（PG 系列驱动单位为秒，非毫秒）
                        if (!url.contains("connectTimeout=")) {
                            url += "&connectTimeout=10";
                        }
                        if (!url.contains("socketTimeout=")) {
                            url += "&socketTimeout=30";
                        }
                        // 默认 defaultRowFetchSize=0（一次性把整张结果集读进内存），getColumns 扫 4.8 万张表
                        // 会把全部列元数据灌进 JVM 堆 → "Ran out of memory retrieving query results"；
                        // 设为流式分批读取（每次 10000 行：比 1000 少 10 倍往返，单批约 5MB 内存仍可忽略）。
                        if (!url.contains("defaultRowFetchSize=")) {
                            url += "&defaultRowFetchSize=10000";
                        }
                    } else if (url.startsWith("jdbc:opengauss:")) {
                        // openGauss（开源）与 PostgreSQL 驱动线缆兼容，复用 PG 驱动；
                        // 与 postgresql 分支一致，确保返回列注释（COMMENT ON COLUMN）
                        driver = "org.postgresql.Driver";
                        if (!url.contains("remarksReporting=true")) {
                            url += (url.contains("?") ? "&" : "?") + "remarksReporting=true";
                        }
                        if (!url.contains("reWriteBatchedInserts=")) {
                            url += "&reWriteBatchedInserts=true";
                        }
                        // PG 系列驱动默认 socketTimeout=0（读永不超时），连接/查询挂起会无限阻塞
                        // 直至占满 Tomcat 线程池；显式注入秒级超时兜底（PG 驱动单位为秒，非毫秒）
                        if (!url.contains("connectTimeout=")) {
                            url += "&connectTimeout=10";
                        }
                        if (!url.contains("socketTimeout=")) {
                            url += "&socketTimeout=30";
                        }
                        // 默认 defaultRowFetchSize=0（整表物化），大 schema 下 getColumns 会打爆 JVM 堆；
                        // 改为流式分批读取（每次 10000 行），避免整表列元数据一次性灌进内存导致 OOM。
                        if (!url.contains("defaultRowFetchSize=")) {
                            url += "&defaultRowFetchSize=10000";
                        }
                    } else if (url.startsWith("jdbc:oracle:thin:")) {
                        driver = "oracle.jdbc.OracleDriver";
                    } else {
                        throw new BusinessException("无法从URL推断数据库驱动类型: " + url + "，请显式配置driver字段");
                    }
                } else {
                    String dbType = DbTypeUtil.resolveDbType(config);
                    int port = config.path("port").asInt(getDefaultPort(dbType));
                    switch (dbType) {
                        case "postgresql":
                        case "postgres":
                            url = "jdbc:postgresql://" + host + ":" + port + "/" + encodedDatabase + "?remarksReporting=true&reWriteBatchedInserts=true&connectTimeout=10&socketTimeout=30";
                            driver = "org.postgresql.Driver";
                            break;
                        case "hive":
                            url = "jdbc:hive2://" + host + ":" + port + "/" + encodedDatabase;
                            driver = "org.apache.hive.jdbc.HiveDriver";
                            break;
                        case "doris":
                            url = "jdbc:mysql://" + host + ":" + port + "/" + encodedDatabase + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf-8&connectTimeout=5000&socketTimeout=30000";
                            driver = "com.mysql.cj.jdbc.Driver";
                            break;
                        case "starrocks":
                            // StarRocks 兼容 MySQL 协议，走 MySQL Connector/J；默认 FE 查询端口 9030
                            url = "jdbc:mysql://" + host + ":" + port + "/" + encodedDatabase + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf-8&connectTimeout=5000&socketTimeout=30000&rewriteBatchedStatements=true";
                            driver = "com.mysql.cj.jdbc.Driver";
                            break;
                        case "oceanbase":
                        case "oceanbase-oracle":
                            // OceanBase Connector/J 同时支持 MySQL / Oracle 兼容模式，默认 SQL 端口 2881（OBProxy 常见 2883）
                            url = "jdbc:oceanbase://" + host + ":" + port + "/" + encodedDatabase
                                    + "?useUnicode=true&characterEncoding=utf-8&useSSL=false&connectTimeout=5000&socketTimeout=30000&rewriteBatchedStatements=true";
                            driver = "com.oceanbase.jdbc.Driver";
                            break;
                        case "clickhouse":
                            url = "jdbc:clickhouse://" + host + ":" + port + "/" + encodedDatabase;
                            driver = "com.clickhouse.jdbc.ClickHouseDriver";
                            break;
                        case "gaussdb":
                            // 华为商用 GaussDB（分布式数据库）：SCRAM 认证与 stock pgjdbc 不兼容，
                            // 复用 PG 驱动会报 "Invalid SCRAM client initialization"，改用华为官方驱动。
                            // connectTimeout/socketTimeout 秒级兜底（驱动单位为秒），防连接/查询挂起占满线程池；
                            // defaultRowFetchSize=10000 流式分批读列元数据，避免大 schema 下 getColumns 整表物化 OOM。
                            url = "jdbc:gaussdb://" + host + ":" + port + "/" + encodedDatabase + "?remarksReporting=true&reWriteBatchedInserts=true&connectTimeout=10&socketTimeout=30&defaultRowFetchSize=10000";
                            driver = "com.huawei.gaussdb.jdbc.Driver";
                            break;
                        case "opengauss":
                            // openGauss（开源）PostgreSQL 兼容，复用 PG 驱动与 remarksReporting
                            // connectTimeout/socketTimeout 秒级兜底（驱动单位为秒），防连接/查询挂起占满线程池；
                            // defaultRowFetchSize=10000 流式分批读列元数据，避免大 schema 下 getColumns 整表物化 OOM。
                            url = "jdbc:postgresql://" + host + ":" + port + "/" + encodedDatabase + "?remarksReporting=true&reWriteBatchedInserts=true&connectTimeout=10&socketTimeout=30&defaultRowFetchSize=10000";
                            driver = "org.postgresql.Driver";
                            break;
                        case "dameng":
                        case "dm":
                            // 达梦 DM：jdbc:dm://host:port，schema（=用户）可用 ?schema= 指定；未填 database 则用登录用户默认 schema
                            url = "jdbc:dm://" + host + ":" + port
                                    + (encodedDatabase.isEmpty() ? "" : "?schema=" + encodedDatabase);
                            driver = "dm.jdbc.driver.DmDriver";
                            break;
                        case "oracle":
                            // 默认 service name 格式：jdbc:oracle:thin:@//host:port/service
                            // Oracle 11g 传统实例常用 SID 格式：jdbc:oracle:thin:@host:port:SID
                            if (config.path("sid").asBoolean(false)) {
                                url = "jdbc:oracle:thin:@" + host + ":" + port + ":" + encodedDatabase;
                            } else {
                                url = "jdbc:oracle:thin:@//" + host + ":" + port + "/" + encodedDatabase;
                            }
                            driver = "oracle.jdbc.OracleDriver";
                            break;
                        case "mysql":
                        default:
                            url = "jdbc:mysql://" + host + ":" + port + "/" + encodedDatabase + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC&characterEncoding=utf-8&connectTimeout=5000&socketTimeout=30000&rewriteBatchedStatements=true";
                            driver = "com.mysql.cj.jdbc.Driver";
                            break;
                    }
                }
                Connection conn = JdbcConnectionUtil.connect(url, username, password);
                if ("oracle.jdbc.OracleDriver".equals(driver)) {
                    // Oracle 默认不返回表/列注释（REMARKS），需调用 setRemarksReporting(true)，
                    // 对应 ALL_TAB_COMMENTS / ALL_COL_COMMENTS，否则元数据工作台与 LLM 关系发现的注释为空。
                    ((oracle.jdbc.OracleConnection) conn).setRemarksReporting(true);
                }
                return conn;
            default:
                throw new BusinessException("不支持的数据源类型: " + ds.getType());
        }
    }

    /**
     * 从 DatabaseMetaData 构建表结构
     */
    private TableSchema getTableSchemaFromMeta(DatabaseMetaData meta, String catalog, String schema, String tableName) throws SQLException {
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        List<String> primaryKeys = new ArrayList<>();
        List<TableSchema.ForeignKeySchema> foreignKeys = new ArrayList<>();
        String tableRemarks = null;

        // 获取表级注释
        try (ResultSet rs = meta.getTables(catalog, schema, tableName, tableDiscoveryTypes(meta))) {
            if (rs.next()) {
                tableRemarks = rs.getString("REMARKS");
            }
        }

        // 获取列信息
        try (ResultSet rs = meta.getColumns(catalog, schema, tableName, "%")) {
            while (rs.next()) {
                TableSchema.ColumnSchema col = new TableSchema.ColumnSchema();
                col.setName(rs.getString("COLUMN_NAME"));
                col.setType(mapSqlType(rs.getInt("DATA_TYPE"), rs.getString("TYPE_NAME")));
                col.setLob(isAnyLobColumn(rs.getInt("DATA_TYPE"), rs.getString("TYPE_NAME")));
                col.setNullable(rs.getInt("NULLABLE") == DatabaseMetaData.columnNullable);
                col.setComment(rs.getString("REMARKS"));
                // 自增标志：MySQL AUTO_INCREMENT / PG SERIAL-IDENTITY 经 JDBC getColumns 返回 IS_AUTOINCREMENT=YES。
                // 部分驱动不返回该列（抛 SQLException）或返回 null（未知），均保持 null，由下游回退列名白名单识别。
                try {
                    String autoInc = rs.getString("IS_AUTOINCREMENT");
                    if (autoInc != null && !autoInc.isEmpty()) {
                        col.setAutoIncrement("YES".equalsIgnoreCase(autoInc));
                    }
                } catch (SQLException ignore) {
                    // 驱动不支持 IS_AUTOINCREMENT 列，保持 null（未知）
                }
                columns.add(col);
            }
        }

        // 获取主键（Hive/ClickHouse 等不支持主键的数据库会抛异常，容错降级为空）
        try (ResultSet rs = meta.getPrimaryKeys(catalog, schema, tableName)) {
            while (rs.next()) {
                primaryKeys.add(rs.getString("COLUMN_NAME"));
            }
        } catch (SQLException e) {
            log.debug("获取主键信息不支持，跳过: {}", e.getMessage());
        }

        // 获取外键（同上容错）
        try (ResultSet rs = meta.getImportedKeys(catalog, schema, tableName)) {
            while (rs.next()) {
                TableSchema.ForeignKeySchema fk = new TableSchema.ForeignKeySchema();
                fk.setColumn(rs.getString("FKCOLUMN_NAME"));
                fk.setTargetTable(rs.getString("PKTABLE_NAME"));
                fk.setTargetColumn(rs.getString("PKCOLUMN_NAME"));
                fk.setConstraintName(rs.getString("FK_NAME"));
                int keySeq = rs.getInt("KEY_SEQ");
                if (keySeq > 0) fk.setPosition(keySeq);
                foreignKeys.add(fk);
            }
        } catch (SQLException e) {
            log.debug("获取外键信息不支持，跳过: {}", e.getMessage());
        }

        return TableSchema.builder()
                .tableName(tableName)
                .schema(schema)
                .columns(columns)
                .primaryKey(primaryKeys)
                .foreignKeys(foreignKeys)
                .remarks(tableRemarks)
                .build();
    }

    /**
     * SQL 类型映射到平台类型
     */
    private String mapSqlType(int sqlType, String typeName) {
        return switch (sqlType) {
            case Types.INTEGER, Types.BIGINT, Types.SMALLINT, Types.TINYINT -> "integer";
            case Types.DECIMAL, Types.NUMERIC -> "decimal";
            case Types.FLOAT, Types.REAL, Types.DOUBLE -> "float";
            case Types.BOOLEAN, Types.BIT -> "boolean";
            case Types.DATE -> "date";
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> "datetime";
            // 二进制：BLOB/LONGVARBINARY（大对象）、BINARY/VARBINARY（定长/变长二进制），值经 base64 编码
            case Types.BLOB, Types.LONGVARBINARY, Types.BINARY, Types.VARBINARY -> "binary";
            default -> "string";
        };
    }

    /**
     * 获取各数据库类型的默认端口
     */
    private int getDefaultPort(String dbType) {
        return DbTypeUtil.defaultPort(dbType);
    }

    /** 追加 JDBC URL 参数（已存在同名参数时不覆盖）。 */
    private static String appendJdbcParamIfMissing(String url, String key, String value) {
        if (url.contains(key + "=")) {
            return url;
        }
        return url + (url.contains("?") ? "&" : "?") + key + "=" + value;
    }

    /**
     * 根据数据库类型引用标识符
     */
    private String quoteIdentifier(String dbType, String identifier) {
        if (DbTypeUtil.usesDoubleQuote(dbType)) {
            return "\"" + identifier + "\"";
        }
        return "`" + identifier + "`";
    }

    /**
     * 构建完全限定的表名（schema.tableName），若schema为null或空则仅返回表名
     */
    private String buildQualifiedTable(String dbType, String schema, String tableName) {
        if (schema != null && !schema.isEmpty()) {
            return quoteIdentifier(dbType, schema) + "." + quoteIdentifier(dbType, tableName);
        }
        return quoteIdentifier(dbType, tableName);
    }

    /**
     * 验证标识符（schema或表名）格式，防止SQL注入
     */
    private void validateIdentifier(String identifier, String label) {
        if (identifier == null || identifier.isEmpty()
                || identifier.contains("`")
                || identifier.contains("\"")
                || identifier.contains(";")
                || identifier.contains("\0")) {
            throw new BusinessException("无效的" + label + "格式");
        }
    }

    /**
     * 将URL参数中的 lastPkValue 字符串转换为 PK 列对应的 SQL 类型
     */
    private Object convertPkValue(Object val, int sqlType) {
        if (val == null) return null;
        String s = String.valueOf(val);
        if (s.isEmpty()) return null;
        try {
            return switch (sqlType) {
                case Types.INTEGER, Types.SMALLINT, Types.TINYINT -> Integer.parseInt(s);
                case Types.BIGINT -> Long.parseLong(s);
                case Types.DECIMAL, Types.NUMERIC -> new java.math.BigDecimal(s);
                case Types.FLOAT, Types.REAL, Types.DOUBLE -> Double.parseDouble(s);
                case Types.BOOLEAN, Types.BIT -> Boolean.parseBoolean(s);
                case Types.DATE -> java.sql.Date.valueOf(s);
                case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> java.sql.Timestamp.valueOf(s);
                default -> s; // string/varchar 保持字符串
            };
        } catch (Exception e) {
            return s; // 转换失败则保留字符串
        }
    }

    /**
     * 将 HTTP 传输的复合主键 keyset 游标还原为 List。
     * 复合主键路径上一页返回的 lastPkValue 是 JSON 数组（如 ["a", 123]），经 URL 参数传到服务端
     * 仍是字符串，这里解析回 List 供 queryTableDataKeysetComposite 使用；
     * 非数组字符串 / 解析失败返回 null（视为第一页）。
     */
    private List<?> parseKeysetCursorList(Object lastPkValue) {
        if (!(lastPkValue instanceof String s)) {
            return null;
        }
        String t = s.trim();
        if (t.isEmpty() || !t.startsWith("[") || !t.endsWith("]")) {
            return null;
        }
        try {
            Object parsed = objectMapper.readValue(t, List.class);
            return parsed instanceof List<?> l ? l : null;
        } catch (Exception e) {
            log.warn("复合主键 keyset 游标解析失败，按第一页处理: {}", t);
            return null;
        }
    }

    /**
     * 测试REST API连接
     */
    private boolean testRestConnection(DataSource ds) {
        try {
            log.info("测试REST API连接: {}", ds.getId());
            // 这里实现实际的REST连接测试逻辑
            // 暂时返回模拟成功
            return true;
        } catch (Exception e) {
            log.error("REST API连接测试失败: {}", ds.getId(), e);
            return false;
        }
    }

    /**
     * 测试消息队列连接
     */
    private boolean testMqConnection(DataSource ds) {
        try {
            log.info("测试消息队列连接: {}", ds.getId());
            // 这里实现实际的MQ连接测试逻辑
            // 暂时返回模拟成功
            return true;
        } catch (Exception e) {
            log.error("消息队列连接测试失败: {}", ds.getId(), e);
            return false;
        }
    }

    /**
     * 发现REST API端点
     */
    private List<TableSchema> discoverRestEndpoints(DataSource ds) {
        log.info("发现REST API端点: {}", ds.getId());
        List<TableSchema> tables = new ArrayList<>();
        // 这里实现REST端点发现逻辑
        // 暂时返回模拟数据
        TableSchema endpoint = TableSchema.builder()
                .tableName("api_endpoints")
                .columns(List.of(
                        TableSchema.ColumnSchema.builder().name("path").type("string").build(),
                        TableSchema.ColumnSchema.builder().name("method").type("string").build(),
                        TableSchema.ColumnSchema.builder().name("description").type("string").build()
                ))
                .build();
        tables.add(endpoint);
        return tables;
    }

    /**
     * 发现消息队列主题
     */
    private List<TableSchema> discoverMqTopics(DataSource ds) {
        log.info("发现消息队列主题: {}", ds.getId());
        List<TableSchema> tables = new ArrayList<>();
        // 这里实现MQ主题发现逻辑
        // 暂时返回模拟数据
        TableSchema topic = TableSchema.builder()
                .tableName("mq_topics")
                .columns(List.of(
                        TableSchema.ColumnSchema.builder().name("topic_name").type("string").build(),
                        TableSchema.ColumnSchema.builder().name("partition_count").type("integer").build(),
                        TableSchema.ColumnSchema.builder().name("description").type("string").build()
                ))
                .build();
        tables.add(topic);
        return tables;
    }

    @Override
    public TableDataResult queryTableData(String id, String schema, String tableName, int page, int size, boolean count) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("只有JDBC数据源支持数据查询");
        }

        validateIdentifier(tableName, "表名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }

        int offset = page * size;
        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> columns = new ArrayList<>();

        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            boolean isHive = "hive".equals(dbType);
            boolean isOracleLike = isOracleLike(dbType);

            // 获取列信息（Oracle/达梦无 catalog；MySQL catalog 即数据库）
            DatabaseMetaData meta = conn.getMetaData();
            SchemaContainer c = resolveTableContainer(ds, conn, schema);
            try (ResultSet rs = meta.getColumns(c.catalog(), c.schema(), tableName, "%")) {
                while (rs.next()) {
                    columns.add(rs.getString("COLUMN_NAME"));
                }
            }

            if (columns.isEmpty()) {
                throw new BusinessException("表不存在或无列信息: " + (schema != null ? schema + "." : "") + tableName);
            }

            // 构建分页查询
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            // Hive 不支持 LIMIT ... OFFSET，改为 LIMIT 拉取 offset+size 行后客户端跳过前 offset 行；
            // Oracle 11g/达梦不支持 OFFSET ... FETCH，用 ROWNUM 双层子查询分页，外层枚举真实列避免 ROWNUM 别名泄漏
            String sql;
            if (isHive) {
                sql = String.format("SELECT * FROM %s LIMIT %d", qualifiedTable, offset + size);
            } else if (isOracleLike) {
                String selectCols = String.join(", ", columns.stream()
                        .map(col -> quoteIdentifier(dbType, col)).toList());
                sql = "SELECT " + selectCols + " FROM ("
                        + "SELECT a.*, ROWNUM rn FROM (SELECT * FROM " + qualifiedTable + ") a"
                        + " WHERE ROWNUM <= " + (offset + size) + ")"
                        + " WHERE rn > " + offset;
            } else {
                sql = String.format("SELECT * FROM %s LIMIT %d OFFSET %d", qualifiedTable, size, offset);
            }

            log.info("执行数据查询: {}.{}, SQL: {}", schema, tableName, sql);
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {

                ResultSetMetaData rsmd = rs.getMetaData();
                int columnCount = rsmd.getColumnCount();

                int skipped = 0;
                int lobMax = lobMaxChars();
                while (rs.next()) {
                    if (isHive && skipped < offset) { skipped++; continue; }
                    if (rows.size() >= size) break;
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= columnCount; i++) {
                        String colName = rsmd.getColumnName(i);
                        Object value = readColumn(rs, i, lobMax, rsmd.getColumnType(i));
                        row.put(colName, value);
                    }
                    rows.add(row);
                }
            }

            // 获取总行数（count=false 时跳过，避免大表 COUNT(*) 全表扫描拖慢详情展示，返回 -1 表示未知）
            int total = -1;
            if (count) {
                String countSql = String.format("SELECT COUNT(*) as total FROM %s", qualifiedTable);
                try (Statement stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery(countSql)) {
                    if (rs.next()) {
                        total = rs.getInt(1);
                    }
                }
            }

            log.info("数据查询完成: {}.{}, 返回 {} 行，总计 {} 行", schema, tableName, rows.size(), total);
            return new TableDataResult(rows, total, columns);

        } catch (Exception e) {
            log.error("查询表数据失败: {}.{}, {}", schema, tableName, e.getMessage(), e);
            throw new BusinessException("查询表数据失败[" + ds.getName() + "]: " + e.getMessage());
        }
    }

    /** 实例化增量过滤更新时间列白名单（小写集合），值来自系统配置 instantiation.update-time-columns（逗号分隔）。
     *  遥测/量测表的时间列（data_time/time/ymd/rq/sj 等）不在默认名单时，可在「系统配置参数」追加，
     *  使 timeRange 增量过滤真正生效；名单命中才做增量，否则该表退化为全量抽取。 */
    private Set<String> updateTimeColumns() {
        String raw = systemConfigService.getString(
                SystemConfigService.KEY_UPDATE_TIME_COLUMNS,
                SystemConfigService.DEFAULT_UPDATE_TIME_COLUMNS);
        Set<String> set = new LinkedHashSet<>();
        if (raw != null) {
            for (String s : raw.split(",")) {
                String t = s.trim().toLowerCase(Locale.ROOT);
                if (!t.isEmpty()) {
                    set.add(t);
                }
            }
        }
        return set;
    }

    /**
     * 从 JSON 数组字符串中编译正则模式列表。
     * JSON 格式: [{"regex":"(?i).*update.*","flags":"i"}, ...]
     */
    private List<java.util.regex.Pattern> compileColumnPatterns(String columnPatternsJson) {
        List<java.util.regex.Pattern> result = new ArrayList<>();
        if (columnPatternsJson == null || columnPatternsJson.isEmpty()) {
            return result;
        }
        try {
            JsonNode patterns = objectMapper.readTree(columnPatternsJson);
            if (patterns.isArray()) {
                for (JsonNode node : patterns) {
                    String regex = node.path("regex").asText();
                    if (regex != null && !regex.isEmpty()) {
                        String flags = node.path("flags").asText("");
                        int flagBits = 0;
                        if (flags.contains("i")) flagBits |= java.util.regex.Pattern.CASE_INSENSITIVE;
                        flagBits |= java.util.regex.Pattern.UNICODE_CASE;
                        result.add(java.util.regex.Pattern.compile(regex, flagBits));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("解析 columnPatterns 失败: {}", e.getMessage());
        }
        return result;
    }

    @Override
    public KeysetDataResult queryTableDataKeyset(String id, String schema, String tableName, Object lastPkValue, int limit,
            String updatedSince, String columnPatterns) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("只有JDBC数据源支持数据查询");
        }

        validateIdentifier(tableName, "表名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }

        boolean hasUpdatedSince = updatedSince != null && !updatedSince.isEmpty();
        List<String> columns = new ArrayList<>();

        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            boolean isOracleLike = isOracleLike(dbType);
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            // 解析单表查询的 catalog/schema 组合（Oracle/达梦无 catalog；MySQL catalog 即数据库）
            SchemaContainer c = resolveTableContainer(ds, conn, schema);

            // 编译用户提供的正则模式（如果有的话）
            List<java.util.regex.Pattern> compiledPatterns = compileColumnPatterns(columnPatterns);
            boolean useRegexMatching = !compiledPatterns.isEmpty();

            // 表元数据带缓存获取：keyset 分页每页都会请求一次，避免每页重复执行 getPrimaryKeys/getColumns
            CachedTableMeta tableMeta = getCachedTableMeta(ds, conn, c, dbType, schema, tableName);
            List<String> pkColumns = tableMeta.pkColumns;
            Map<String, Integer> columnTypes = tableMeta.columnTypes;
            columns.addAll(tableMeta.columns);

            if (columns.isEmpty()) {
                throw new BusinessException("表不存在或无列信息: " + (schema != null ? schema + "." : "") + tableName);
            }

            String pkCol = pkColumns.isEmpty() ? null : pkColumns.get(0);

            // 更新列检测（增量过滤）：基于缓存的列信息重算，避免依赖昂贵的元数据查询
            String updatedCol = null;
            int updatedColSqlType = Types.TIMESTAMP;
            Set<String> updateTimeCols = updateTimeColumns();
            if (hasUpdatedSince) {
                for (String colName : columns) {
                    boolean matched = useRegexMatching
                            && compiledPatterns.stream().anyMatch(p -> p.matcher(colName).matches());
                    if (!matched) {
                        matched = updateTimeCols.contains(colName.toLowerCase());
                    }
                    if (matched) {
                        updatedCol = colName;
                        updatedColSqlType = columnTypes.getOrDefault(colName.toLowerCase(Locale.ROOT), Types.TIMESTAMP);
                        break;
                    }
                }
            }
            String quotedUpdatedCol = updatedCol != null ? quoteIdentifier(dbType, updatedCol) : null;

            // 无主键时 keyset 游标无法推进，退化为 OFFSET 分页（lastPkValue 作为偏移量），避免增量同步死循环
            if (pkCol == null) {
                return queryTableDataKeysetNoPk(conn, dbType, qualifiedTable, lastPkValue, limit,
                        updatedSince, quotedUpdatedCol, updatedColSqlType, columns, columnTypes,
                        tableMeta.columnTypeNames, ds);
            }

            // 复合主键：只取第一列主键做 > 过滤会跳过「首列值相同、后续列不同」的行，
            // 改走完整主键元组的字典序 keyset 展开，保证不漏行
            if (pkColumns.size() > 1) {
                return queryTableDataKeysetComposite(conn, dbType, qualifiedTable, pkColumns, columnTypes,
                        tableMeta.columnTypeNames, columns,
                        lastPkValue, limit, updatedSince, quotedUpdatedCol, updatedColSqlType, tableName);
            }

            // 主键 SQL 类型：从列元数据精确获取，避免默认 INTEGER 导致隐式类型转换、索引失效
            int pkSqlType = columnTypes.getOrDefault(pkCol.toLowerCase(Locale.ROOT), Types.VARCHAR);
            return queryTableDataKeysetSinglePk(conn, dbType, qualifiedTable, pkCol, pkSqlType,
                    lastPkValue, limit, updatedSince, quotedUpdatedCol, updatedColSqlType,
                    columns, columnTypes, tableMeta.columnTypeNames, tableName, isOracleLike);

        } catch (Exception e) {
            log.error("Keyset查询表数据失败: {}, {}", tableName, e.getMessage(), e);
            throw new BusinessException("Keyset查询表数据失败[" + ds.getName() + "]: " + e.getMessage());
        }
    }

    /** 单主键 keyset 单批查询：复用调用方传入的连接（整表只开一次连接），列名循环外一次性取好，避免逐行逐列 getColumnName。 */
    private KeysetDataResult queryTableDataKeysetSinglePk(Connection conn, String dbType, String qualifiedTable,
            String pkCol, int pkSqlType, Object lastPkValue, int limit, String updatedSince,
            String quotedUpdatedCol, int updatedColSqlType, List<String> columns, Map<String, Integer> columnTypes,
            Map<String, String> columnTypeNames, String tableName, boolean isOracleLike) {
        Object convertedPk = convertPkValue(lastPkValue, pkSqlType);
        Object nextLastPk = lastPkValue;

        // 构建 SELECT 列（大对象列不再剔除，由 cellValue 有界归一化，防单行巨值拖垮内存）
        List<String> selectColumns = buildSelectColumns(columns, columnTypes, columnTypeNames);
        String selectExpr = selectColumns.isEmpty()
                ? "*"
                : String.join(", ", selectColumns.stream().map(col -> quoteIdentifier(dbType, col)).toList());

        String quotedPk = quoteIdentifier(dbType, pkCol);
        StringBuilder sqlBuilder = new StringBuilder("SELECT ").append(selectExpr)
                .append(" FROM ").append(qualifiedTable).append(" WHERE 1=1");
        if (convertedPk != null) {
            sqlBuilder.append(" AND ").append(quotedPk).append(" > ?");
        }
        if (quotedUpdatedCol != null) {
            sqlBuilder.append(" AND ").append(quotedUpdatedCol).append(" > ?");
        }
        sqlBuilder.append(" ORDER BY ").append(quotedPk);
        String sql;
        if (isOracleLike) {
            // Oracle 11g/达梦不支持 FETCH FIRST，用 ROWNUM <= n 限制行数（ORDER BY 在内层，先排序再截断）
            sql = "SELECT * FROM (" + sqlBuilder.toString() + ") WHERE ROWNUM <= " + (limit + 1);
        } else {
            sql = sqlBuilder.append(" LIMIT ").append(limit + 1).toString();
        }
        log.info("Keyset查询: {}, SQL: {}, lastPk={}, updatedSince={}, updatedCol={}",
                tableName, sql, lastPkValue, updatedSince, quotedUpdatedCol);

        try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
            applyStatementHints(pstmt);
            int paramIdx = 1;
            if (convertedPk != null) {
                pstmt.setObject(paramIdx++, convertedPk);
            }
            if (quotedUpdatedCol != null) {
                pstmt.setObject(paramIdx++, convertPkValue(updatedSince, updatedColSqlType));
            }
            try (ResultSet rs = pstmt.executeQuery()) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int columnCount = rsmd.getColumnCount();
                // 列名恒定，循环外一次性取好，避免大表逐行逐列重复 getColumnName（上亿次元数据调用）
                String[] columnNames = new String[columnCount];
                for (int i = 1; i <= columnCount; i++) {
                    columnNames[i - 1] = rsmd.getColumnName(i);
                }
                List<Map<String, Object>> rows = new ArrayList<>(limit);
                int count = 0;
                int lobMax = lobMaxChars();
                while (count < limit && rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 0; i < columnCount; i++) {
                        row.put(columnNames[i], readColumn(rs, i + 1, lobMax, rsmd.getColumnType(i + 1)));
                    }
                    rows.add(row);
                    nextLastPk = rs.getObject(pkCol);
                    count++;
                }
                boolean hasMore = rs.next();
                log.info("Keyset查询完成: {}, 返回 {} 行, hasMore={}, lastPk={}, incrementalFilter={}",
                        tableName, rows.size(), hasMore, nextLastPk, quotedUpdatedCol != null);
                return new KeysetDataResult(rows, nextLastPk, hasMore, columns, quotedUpdatedCol != null);
            }
        } catch (SQLException e) {
            log.error("Keyset查询表数据失败: {}, {}", tableName, e.getMessage(), e);
            throw new BusinessException("Keyset查询表数据失败[" + tableName + "]: " + e.getMessage());
        }
    }

    /**
     * 复合主键表的 keyset 分页：用完整主键元组的字典序游标展开为 OR 链。
     * 元组比较语法（(a,b) > (?,?)）跨库不通用，展开成 (p1>?) OR (p1=? AND p2>?) ... 可移植到 MySQL/PG/Oracle/达梦 等；
     * lastPkValue 为上一页末行各主键列的取值列表（null 表示第一页），返回的 lastPkValue 同为列表供下页透传。
     */
    private KeysetDataResult queryTableDataKeysetComposite(Connection conn, String dbType, String qualifiedTable,
            List<String> pkColumns, Map<String, Integer> columnTypes, Map<String, String> columnTypeNames,
            List<String> columns,
            Object lastPkValue, int limit, String updatedSince, String quotedUpdatedCol, int updatedColSqlType,
            String tableName) {
        // 上一页游标：必须是列表且长度与主键列数一致，否则视为第一页。
        // 复合主键游标经 HTTP 传输是 JSON 数组字符串（如 ["a",123]），这里先还原回 List。
        List<?> lastPk = (lastPkValue instanceof List<?> l) ? l : parseKeysetCursorList(lastPkValue);
        if (lastPk != null && lastPk.size() != pkColumns.size()) {
            lastPk = null;
        }

        List<String> quotedPks = pkColumns.stream().map(c -> quoteIdentifier(dbType, c)).toList();
        int[] pkSqlTypes = new int[pkColumns.size()];
        for (int i = 0; i < pkColumns.size(); i++) {
            pkSqlTypes[i] = columnTypes.getOrDefault(pkColumns.get(i).toLowerCase(Locale.ROOT), Types.VARCHAR);
        }

        // 构建 SELECT 列（大对象列不再剔除，由 cellValue 有界归一化，防单行巨值拖垮内存）
        List<String> selectColumns = buildSelectColumns(columns, columnTypes, columnTypeNames);
        String selectExpr = selectColumns.isEmpty()
                ? "*"
                : String.join(", ", selectColumns.stream().map(c -> quoteIdentifier(dbType, c)).toList());

        StringBuilder sqlBuilder = new StringBuilder("SELECT ").append(selectExpr)
                .append(" FROM ").append(qualifiedTable).append(" WHERE 1=1");

        // 字典序游标：AND ((p1>?) OR (p1=? AND p2>?) OR ...)，参数按等值列再大于列的顺序绑定
        if (lastPk != null) {
            sqlBuilder.append(" AND (");
            for (int i = 0; i < pkColumns.size(); i++) {
                if (i > 0) sqlBuilder.append(" OR ");
                sqlBuilder.append("(");
                for (int j = 0; j < i; j++) {
                    if (j > 0) sqlBuilder.append(" AND ");
                    sqlBuilder.append(quotedPks.get(j)).append(" = ?");
                }
                if (i > 0) sqlBuilder.append(" AND ");
                sqlBuilder.append(quotedPks.get(i)).append(" > ?");
                sqlBuilder.append(")");
            }
            sqlBuilder.append(")");
        }
        if (quotedUpdatedCol != null) {
            sqlBuilder.append(" AND ").append(quotedUpdatedCol).append(" > ?");
        }
        sqlBuilder.append(" ORDER BY ").append(String.join(", ", quotedPks));

        String sql;
        if (isOracleLike(dbType)) {
            // Oracle 11g/达梦不支持 FETCH FIRST，用 ROWNUM <= n 限制行数（ORDER BY 在内层，先排序再截断）
            sql = "SELECT * FROM (" + sqlBuilder.toString() + ") WHERE ROWNUM <= " + (limit + 1);
        } else {
            sql = sqlBuilder.append(" LIMIT ").append(limit + 1).toString();
        }
        log.info("Keyset(复合主键)查询: {}, SQL: {}, lastPk={}, updatedSince={}, updatedCol={}",
                tableName, sql, lastPk, updatedSince, quotedUpdatedCol);

        List<Map<String, Object>> rows = new ArrayList<>();
        List<Object> nextLastPk = null;
        try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
            applyStatementHints(pstmt);
            int paramIdx = 1;
            if (lastPk != null) {
                for (int i = 0; i < pkColumns.size(); i++) {
                    for (int j = 0; j < i; j++) {
                        pstmt.setObject(paramIdx++, convertPkValue(lastPk.get(j), pkSqlTypes[j]));
                    }
                    pstmt.setObject(paramIdx++, convertPkValue(lastPk.get(i), pkSqlTypes[i]));
                }
            }
            if (quotedUpdatedCol != null) {
                pstmt.setObject(paramIdx++, convertPkValue(updatedSince, updatedColSqlType));
            }

            try (ResultSet rs = pstmt.executeQuery()) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int columnCount = rsmd.getColumnCount();
                String[] columnNames = new String[columnCount];
                for (int i = 1; i <= columnCount; i++) {
                    columnNames[i - 1] = rsmd.getColumnName(i);
                }
                int count = 0;
                int lobMax = lobMaxChars();
                // 条件顺序与单主键 keyset 一致：count 达 limit 即退出，不吞哨兵行（LIMIT limit+1 的第 limit+1 行）
                while (count < limit && rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 0; i < columnCount; i++) {
                        row.put(columnNames[i], readColumn(rs, i + 1, lobMax, rsmd.getColumnType(i + 1)));
                    }
                    rows.add(row);
                    nextLastPk = new ArrayList<>(pkColumns.size());
                    for (String pk : pkColumns) {
                        nextLastPk.add(rs.getObject(pk));
                    }
                    count++;
                }

                boolean hasMore = rs.next();
                log.info("Keyset(复合主键)查询完成: {}, 返回 {} 行, hasMore={}, lastPk={}",
                        tableName, rows.size(), hasMore, nextLastPk);
                return new KeysetDataResult(rows, nextLastPk, hasMore, columns, quotedUpdatedCol != null);
            }
        } catch (SQLException e) {
            log.error("Keyset(复合主键)查询失败: {}, {}", tableName, e.getMessage(), e);
            throw new BusinessException("Keyset(复合主键)查询失败[" + tableName + "]: " + e.getMessage());
        }
    }

    /**
     * 无主键表的 keyset 分页退化为 OFFSET 分页：lastPkValue 作为偏移量推进游标，避免增量同步死循环。
     * Hive 不支持 LIMIT ... OFFSET，改为 LIMIT 拉取后客户端跳过前 offset 行。
     */
    private KeysetDataResult queryTableDataKeysetNoPk(Connection conn, String dbType, String qualifiedTable,
            Object lastPkValue, int limit, String updatedSince, String quotedUpdatedCol, int updatedColSqlType,
            List<String> columns, Map<String, Integer> columnTypes, Map<String, String> columnTypeNames, DataSource ds) {
        int offset = 0;
        if (lastPkValue instanceof Number num) {
            offset = num.intValue();
        } else if (lastPkValue != null) {
            try {
                offset = Integer.parseInt(String.valueOf(lastPkValue).trim());
            } catch (NumberFormatException ignored) {
                offset = 0;
            }
        }

        boolean hasUpdatedSince = updatedSince != null && !updatedSince.isEmpty();
        boolean isHive = "hive".equals(dbType);
        boolean isOracleLike = isOracleLike(dbType);

        List<Map<String, Object>> fetched = new ArrayList<>();
        // 构建 SELECT 列（大对象列不再剔除，由 cellValue 有界归一化，防单行巨值拖垮内存）
        List<String> selectColumns = buildSelectColumns(columns, columnTypes, columnTypeNames);
        String selectExpr = selectColumns.isEmpty()
                ? "*"
                : String.join(", ", selectColumns.stream()
                        .map(c -> quoteIdentifier(dbType, c)).toList());
        StringBuilder sqlBuilder = new StringBuilder("SELECT ").append(selectExpr)
                .append(" FROM ").append(qualifiedTable).append(" WHERE 1=1");
        if (quotedUpdatedCol != null && hasUpdatedSince) {
            sqlBuilder.append(" AND ").append(quotedUpdatedCol).append(" > ?");
        }
        // 无主键时用第一列做稳定排序，尽量保证 OFFSET 分页结果可复现
        if (!columns.isEmpty()) {
            sqlBuilder.append(" ORDER BY ").append(quoteIdentifier(dbType, columns.get(0)));
        }
        String sql;
        if (isHive) {
            sql = sqlBuilder.append(" LIMIT ").append(offset + limit + 1).toString();
        } else if (isOracleLike) {
            // Oracle 11g/达梦不支持 OFFSET ... FETCH，用 ROWNUM 双层子查询分页，外层枚举真实列避免 ROWNUM 别名泄漏
            sql = "SELECT " + selectExpr + " FROM ("
                    + "SELECT a.*, ROWNUM rn FROM (" + sqlBuilder.toString() + ") a"
                    + " WHERE ROWNUM <= " + (offset + limit + 1) + ")"
                    + " WHERE rn > " + offset;
        } else {
            sql = sqlBuilder.append(" LIMIT ").append(limit + 1).append(" OFFSET ").append(offset).toString();
        }

        log.info("Keyset(无主键, OFFSET退化)查询: SQL: {}, offset={}, updatedSince={}", sql, offset, updatedSince);

        try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
            applyStatementHints(pstmt);
            if (quotedUpdatedCol != null && hasUpdatedSince) {
                Object ts = convertPkValue(updatedSince, updatedColSqlType);
                pstmt.setObject(1, ts);
            }
            try (ResultSet rs = pstmt.executeQuery()) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int columnCount = rsmd.getColumnCount();
                String[] columnNames = new String[columnCount];
                for (int i = 1; i <= columnCount; i++) {
                    columnNames[i - 1] = rsmd.getColumnName(i);
                }
                int skipped = 0;
                int lobMax = lobMaxChars();
                while (rs.next()) {
                    if (isHive && skipped < offset) {
                        skipped++;
                        continue;
                    }
                    if (fetched.size() >= limit + 1) {
                        break;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 0; i < columnCount; i++) {
                        row.put(columnNames[i], readColumn(rs, i + 1, lobMax, rsmd.getColumnType(i + 1)));
                    }
                    fetched.add(row);
                }
            }
        } catch (SQLException e) {
            log.error("Keyset(无主键)查询失败: {}", e.getMessage(), e);
            throw new BusinessException("Keyset(无主键)查询失败[" + ds.getName() + "]: " + e.getMessage());
        }

        boolean hasMore = fetched.size() > limit;
        List<Map<String, Object>> rows = hasMore ? fetched.subList(0, limit) : fetched;
        int nextOffset = offset + rows.size();
        log.info("Keyset(无主键)查询完成: 返回 {} 行, hasMore={}, nextOffset={}, incrementalFilter={}",
                rows.size(), hasMore, nextOffset, quotedUpdatedCol != null);
        return new KeysetDataResult(rows, nextOffset, hasMore, columns, quotedUpdatedCol != null);
    }

    @Override
    public long[] streamTableData(String id, String schema, String tableName, String updatedSince,
            String columnPatterns, Set<String> projectColumns,
            java.util.function.Consumer<Map<String, Object>> rowConsumer) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("只有JDBC数据源支持数据查询");
        }

        validateIdentifier(tableName, "表名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }

        boolean hasUpdatedSince = updatedSince != null && !updatedSince.isEmpty();

        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            SchemaContainer c = resolveTableContainer(ds, conn, schema);

            List<java.util.regex.Pattern> compiledPatterns = compileColumnPatterns(columnPatterns);
            boolean useRegexMatching = !compiledPatterns.isEmpty();

            CachedTableMeta tableMeta = getCachedTableMeta(ds, conn, c, dbType, schema, tableName);
            List<String> columns = tableMeta.columns;
            Map<String, Integer> columnTypes = tableMeta.columnTypes;
            if (columns.isEmpty()) {
                throw new BusinessException("表不存在或无列信息: " + (schema != null ? schema + "." : "") + tableName);
            }

            String updatedCol = null;
            int updatedColSqlType = Types.TIMESTAMP;
            Set<String> updateTimeCols = updateTimeColumns();
            if (hasUpdatedSince) {
                for (String colName : columns) {
                    boolean matched = useRegexMatching
                            && compiledPatterns.stream().anyMatch(p -> p.matcher(colName).matches());
                    if (!matched) {
                        matched = updateTimeCols.contains(colName.toLowerCase());
                    }
                    if (matched) {
                        updatedCol = colName;
                        updatedColSqlType = columnTypes.getOrDefault(colName.toLowerCase(Locale.ROOT), Types.TIMESTAMP);
                        break;
                    }
                }
            }
            String quotedUpdatedCol = updatedCol != null ? quoteIdentifier(dbType, updatedCol) : null;

            // 列投影：只读映射/join 实际引用的列（∪ 时间过滤列），降低宽表 SELECT 与 CSV 体积
            columns = applyColumnProjection(columns, projectColumns, List.of(), updatedCol);

            // 构建 SELECT 列（大对象列不再剔除，由 cellValue 有界归一化）
            List<String> selectColumns = buildSelectColumns(columns, columnTypes, tableMeta.columnTypeNames);
            String selectExpr = selectColumns.isEmpty()
                    ? "*"
                    : String.join(", ", selectColumns.stream().map(col -> quoteIdentifier(dbType, col)).toList());

            StringBuilder sqlBuilder = new StringBuilder("SELECT ").append(selectExpr)
                    .append(" FROM ").append(qualifiedTable).append(" WHERE 1=1");
            if (quotedUpdatedCol != null && hasUpdatedSince) {
                sqlBuilder.append(" AND ").append(quotedUpdatedCol).append(" > ?");
            }
            // 不 ORDER BY / 不 LIMIT / 不 OFFSET：单次顺序扫描，依赖驱动流式返回（fetch-size 分批）
            String sql = sqlBuilder.toString();
            log.info("无主键流式读取: {}.{}, SQL: {}, updatedSince={}, updatedCol={}",
                    schema, tableName, sql, updatedSince, updatedCol);

            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                // 无主键全表扫描是流式读取，不套用 keyset 的 120s 查询超时：大表逐行流式可运行数分钟，
                // 短超时会在长读中途 cancel；连接级 socketTimeout=30s 已兜底死连接，故这里置 0 不限时。
                try {
                    pstmt.setQueryTimeout(0);
                } catch (SQLException e) {
                    log.debug("setQueryTimeout 不支持: {}", e.getMessage());
                }
                // MySQL 家族驱动（mysql-connector-j / mariadb）会忽略正数 fetchSize，仍把整张结果集
                // 物化进内存（executeQuery 阶段 readAllResults 一次读全表），大表直接 Java heap space OOM。
                // 必须用 Integer.MIN_VALUE 触发逐行流式返回（要求 forward-only ResultSet，prepareStatement 默认即满足）。
                // 其余驱动（PG/Oracle/DM/OceanBase Oracle 等）正数 fetchSize 即真游标/预取，保持 5000。
                // 注意：OceanBase Oracle 模式驱动（2.4.7+）调用 setFetchSize(Integer.MIN_VALUE) 会抛
                // "invalid fetch size ... extendOracleResultSetClass must be set to true"，
                // 因此仅对非 Oracle 模式的 MySQL 协议连接使用 MIN_VALUE 流式触发。
                boolean useMysqlStreaming = isMysqlUrl(conn) && !DbTypeUtil.isOceanBaseOracle(dbType);
                try {
                    pstmt.setFetchSize(useMysqlStreaming ? Integer.MIN_VALUE : 5000);
                } catch (SQLException e) {
                    log.debug("setFetchSize 不支持: {}", e.getMessage());
                }
                if (quotedUpdatedCol != null && hasUpdatedSince) {
                    pstmt.setObject(1, convertPkValue(updatedSince, updatedColSqlType));
                }
                try (ResultSet rs = pstmt.executeQuery()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int columnCount = rsmd.getColumnCount();
                    // 列名在整个结果集内恒定，提到循环外一次性取好，避免每行每列重复调用 getColumnName（大表下上亿次元数据调用）
                    String[] columnNames = new String[columnCount];
                    for (int i = 1; i <= columnCount; i++) {
                        columnNames[i - 1] = rsmd.getColumnName(i);
                    }
                    int initialCapacity = columnCount * 4 / 3 + 1; // 按 0.75 负载因子预分配，避免逐行 rehash
                    long count = 0;
                    int lobMax = lobMaxChars();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>(initialCapacity);
                        for (int i = 0; i < columnCount; i++) {
                            row.put(columnNames[i], readColumn(rs, i + 1, lobMax, rsmd.getColumnType(i + 1)));
                        }
                        rowConsumer.accept(row);
                        count++;
                    }
                    log.info("无主键流式读取完成: {}, 行数={}, incrementalFilter={}",
                            tableName, count, quotedUpdatedCol != null);
                    return new long[]{count, quotedUpdatedCol != null ? 1L : 0L};
                }
            }
        } catch (RuntimeException e) {
            // 消费端抛出的 RuntimeException（如 CSV 写盘 IOException 包装）原样上抛，不被 BusinessException 吞掉错误信息
            throw e;
        } catch (Exception e) {
            log.error("无主键流式读取失败: {}, {}", tableName, e.getMessage(), e);
            throw new BusinessException("无主键流式读取失败[" + ds.getName() + "]: " + e.getMessage());
        }
    }

    @Override
    public List<String> getPrimaryKeyColumns(String id, String schema, String tableName) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            return List.of();
        }
        validateIdentifier(tableName, "表名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }
        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            SchemaContainer c = resolveTableContainer(ds, conn, schema);
            CachedTableMeta tableMeta = getCachedTableMeta(ds, conn, c, dbType, schema, tableName);
            return new ArrayList<>(tableMeta.pkColumns);
        } catch (Exception e) {
            log.warn("获取主键列失败，回退空列表: {}.{} - {}", schema, tableName, e.getMessage());
            return List.of();
        }
    }

    @Override
    public long[] streamTableDataKeyset(String id, String schema, String tableName, String updatedSince,
            String columnPatterns, Set<String> projectColumns, int batchSize,
            java.util.function.Consumer<Map<String, Object>> rowConsumer) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("只有JDBC数据源支持数据查询");
        }
        validateIdentifier(tableName, "表名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }
        int limit = Math.max(1, batchSize);
        boolean hasUpdatedSince = updatedSince != null && !updatedSince.isEmpty();
        long count = 0;
        boolean incrementalApplied = false;

        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            boolean isOracleLike = isOracleLike(dbType);
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            SchemaContainer c = resolveTableContainer(ds, conn, schema);

            List<java.util.regex.Pattern> compiledPatterns = compileColumnPatterns(columnPatterns);
            boolean useRegexMatching = !compiledPatterns.isEmpty();

            CachedTableMeta tableMeta = getCachedTableMeta(ds, conn, c, dbType, schema, tableName);
            List<String> pkColumns = tableMeta.pkColumns;
            Map<String, Integer> columnTypes = tableMeta.columnTypes;
            List<String> columns = tableMeta.columns;
            if (columns.isEmpty()) {
                throw new BusinessException("表不存在或无列信息: " + (schema != null ? schema + "." : "") + tableName);
            }
            // 无主键表不应进入本方法（调用方已按 JDBC 主键判空走 streamTableData），兜底降级为单次流式
            if (pkColumns.isEmpty()) {
                return streamTableData(id, schema, tableName, updatedSince, columnPatterns, projectColumns, rowConsumer);
            }
            String pkCol = pkColumns.get(0);
            int pkSqlType = columnTypes.getOrDefault(pkCol.toLowerCase(Locale.ROOT), Types.VARCHAR);

            // 更新列检测（增量过滤）：基于缓存的列信息重算，避免每批重复
            String updatedCol = null;
            int updatedColSqlType = Types.TIMESTAMP;
            Set<String> updateTimeCols = updateTimeColumns();
            if (hasUpdatedSince) {
                for (String colName : columns) {
                    boolean matched = useRegexMatching
                            && compiledPatterns.stream().anyMatch(p -> p.matcher(colName).matches());
                    if (!matched) {
                        matched = updateTimeCols.contains(colName.toLowerCase());
                    }
                    if (matched) {
                        updatedCol = colName;
                        updatedColSqlType = columnTypes.getOrDefault(colName.toLowerCase(Locale.ROOT), Types.TIMESTAMP);
                        break;
                    }
                }
            }
            String quotedUpdatedCol = updatedCol != null ? quoteIdentifier(dbType, updatedCol) : null;

            // 列投影：只读映射/join 实际引用的列（∪ 主键 ∪ 时间过滤列），降低宽表 SELECT 与 CSV 体积
            columns = applyColumnProjection(columns, projectColumns, pkColumns, updatedCol);

            Object lastPk = null;
            while (true) {
                KeysetDataResult r;
                if (pkColumns.size() > 1) {
                    r = queryTableDataKeysetComposite(conn, dbType, qualifiedTable, pkColumns, columnTypes,
                            tableMeta.columnTypeNames, columns,
                            lastPk, limit, updatedSince, quotedUpdatedCol, updatedColSqlType, tableName);
                } else {
                    r = queryTableDataKeysetSinglePk(conn, dbType, qualifiedTable, pkCol, pkSqlType, lastPk, limit,
                            updatedSince, quotedUpdatedCol, updatedColSqlType, columns, columnTypes,
                            tableMeta.columnTypeNames, tableName, isOracleLike);
                }
                for (Map<String, Object> row : r.rows()) {
                    rowConsumer.accept(row);
                    count++;
                }
                if (r.incrementalFilterApplied()) {
                    incrementalApplied = true;
                }
                lastPk = r.lastPkValue();
                if (!r.hasMore() || r.rows().isEmpty()) {
                    break;
                }
            }
            log.info("Keyset流式读取完成: {}, 行数={}, incrementalFilter={}",
                    tableName, count, quotedUpdatedCol != null);
        } catch (RuntimeException e) {
            // 消费端抛出的 RuntimeException（如 CSV 写盘 IOException 包装）原样上抛，不被 BusinessException 吞掉错误信息
            throw e;
        } catch (Exception e) {
            log.error("Keyset流式读取失败: {}, {}", tableName, e.getMessage(), e);
            throw new BusinessException("Keyset流式读取失败[" + ds.getName() + "]: " + e.getMessage());
        }
        return new long[]{count, incrementalApplied ? 1L : 0L};
    }

    @Override
    public KeysetDataResult queryWithCustomSql(String id, String sql) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("只有JDBC数据源支持自定义SQL查询");
        }

        // 安全检查：仅允许SELECT语句
        String trimmed = sql.trim().toUpperCase();
        if (!trimmed.startsWith("SELECT") || trimmed.contains(";DROP") || trimmed.contains(";DELETE")
                || trimmed.contains(";INSERT") || trimmed.contains(";UPDATE") || trimmed.contains(";ALTER")) {
            throw new BusinessException("仅允许SELECT查询语句，禁止修改操作");
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> columns = new ArrayList<>();

        try (Connection conn = createJdbcConnection(ds);
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            // 与 keyset 分页一致：设置查询超时 + fetchSize，避免慢查询无限期阻塞
            applyStatementHints(pstmt);
            try (ResultSet rs = pstmt.executeQuery()) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int columnCount = rsmd.getColumnCount();
                for (int i = 1; i <= columnCount; i++) {
                    columns.add(rsmd.getColumnName(i));
                }

                int lobMax = lobMaxChars();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= columnCount; i++) {
                        row.put(rsmd.getColumnName(i), readColumn(rs, i, lobMax, rsmd.getColumnType(i)));
                    }
                    rows.add(row);
                }

                log.info("自定义SQL查询完成: {}, 返回 {} 行", sql, rows.size());
                return new KeysetDataResult(rows, null, false, columns, true);
            }
        } catch (Exception e) {
            log.error("自定义SQL查询失败: {}, error={}", sql, e.getMessage(), e);
            throw new BusinessException("自定义SQL查询失败[" + ds.getName() + "]: " + e.getMessage());
        }
    }

    @Override
    public DataSourceService.SqlQueryResult executeCustomSql(String id, String sql) {
        return executeCustomSql(id, sql, -1, 0);
    }

    @Override
    public DataSourceService.SqlQueryResult executeCustomSql(String id, String sql, int page, int pageSize) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("只有JDBC数据源支持自定义SQL查询");
        }

        // 白名单校验：仅单条 DML（SELECT/INSERT/UPDATE/DELETE）+ DDL（CREATE/DROP/ALTER/TRUNCATE/RENAME）
        SqlStatementGuard.Kind kind = SqlStatementGuard.classify(sql);

        try (Connection conn = createJdbcConnection(ds)) {
            // SELECT 且显式请求分页：走后端分页（外层子查询 LIMIT/OFFSET 或 ROWNUM），避免大结果集一次性物化
            if (kind == SqlStatementGuard.Kind.SELECT && page >= 0 && pageSize > 0) {
                return executeSelectPaged(conn, ds, sql, page, pageSize);
            }

            List<Map<String, Object>> rows = new ArrayList<>();
            List<String> columns = new ArrayList<>();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                // 与 keyset 分页一致：查询超时兜底，避免慢 SQL 无限期阻塞（fetchSize 对写语句为无害 no-op）
                applyStatementHints(pstmt);
                boolean isQuery = pstmt.execute();
                if (isQuery) {
                    try (ResultSet rs = pstmt.getResultSet()) {
                        ResultSetMetaData rsmd = rs.getMetaData();
                        int columnCount = rsmd.getColumnCount();
                        for (int i = 1; i <= columnCount; i++) {
                            columns.add(rsmd.getColumnName(i));
                        }

                        int lobMax = lobMaxChars();
                        while (rs.next()) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= columnCount; i++) {
                                row.put(rsmd.getColumnName(i), readColumn(rs, i, lobMax, rsmd.getColumnType(i)));
                            }
                            rows.add(row);
                        }
                    }
                    log.info("自定义SQL查询完成: {}, 返回 {} 行", sql, rows.size());
                    return new DataSourceService.SqlQueryResult(rows, columns, null, kind.name(), null, null);
                } else if (SqlStatementGuard.isDdl(kind)) {
                    // DDL 无「影响行数」语义，仅返回成功
                    log.info("自定义SQL结构变更完成: {}", sql);
                    return new DataSourceService.SqlQueryResult(List.of(), List.of(), null, kind.name(), null, null);
                } else {
                    int affected = pstmt.getUpdateCount();
                    log.info("自定义SQL写操作完成: {}, 影响 {} 行", sql, affected);
                    return new DataSourceService.SqlQueryResult(List.of(), List.of(), affected, kind.name(), null, null);
                }
            }
        } catch (Exception e) {
            log.error("自定义SQL执行失败: {}, error={}", sql, e.getMessage(), e);
            throw new BusinessException("自定义SQL执行失败[" + ds.getName() + "]: " + e.getMessage());
        }
    }

    /**
     * SELECT 后端分页：把用户 SQL 包成外层子查询，只取当前页，另用 COUNT(*) 求总数。
     * <ul>
     *   <li>MySQL/PostgreSQL/Doris/ClickHouse 等：{@code SELECT * FROM (原SQL) __omt_sub LIMIT size OFFSET offset}</li>
     *   <li>Oracle/达梦：ROWNUM 双层子查询（外层多一列 ROWNUM 别名，读取时剔除）</li>
     *   <li>Hive：不支持 LIMIT ... OFFSET，改为 LIMIT 拉 offset+size 行后跳过前 offset 行</li>
     * </ul>
     * COUNT 失败（如原 SQL 含 ORDER BY 在 11g 下不合法、FOR UPDATE 等）时降级为 unknown（total=null），不阻断分页数据返回。
     */
    private DataSourceService.SqlQueryResult executeSelectPaged(Connection conn, DataSource ds, String sql,
            int page, int pageSize) throws Exception {
        JsonNode config = objectMapper.readTree(ds.getConfigJson());
        String dbType = DbTypeUtil.resolveDbType(config);
        boolean isHive = "hive".equals(dbType);
        boolean isOracleLike = isOracleLike(dbType);

        String inner = stripTrailingSemicolon(sql);
        int offset = page * pageSize;
        // 多取 1 行探测「是否还有下一页」，COUNT 失败降级时前端据此继续翻页
        int fetch = pageSize + 1;
        String sub = "__omt_sub";
        String rn = "__omt_rn";

        String pageSql;
        boolean skipHead = false;
        if (isHive) {
            pageSql = "SELECT * FROM (" + inner + ") " + sub + " LIMIT " + (offset + fetch);
            skipHead = true;
        } else if (isOracleLike) {
            pageSql = "SELECT * FROM (SELECT a.*, ROWNUM " + rn + " FROM (" + inner + ") a WHERE ROWNUM <= "
                    + (offset + fetch) + ") WHERE " + rn + " > " + offset;
        } else {
            pageSql = "SELECT * FROM (" + inner + ") " + sub + " LIMIT " + fetch + " OFFSET " + offset;
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> columns = new ArrayList<>();
        boolean hasMore = false;
        int lobMax = lobMaxChars();
        try (PreparedStatement pstmt = conn.prepareStatement(pageSql)) {
            applyStatementHints(pstmt);
            try (ResultSet rs = pstmt.executeQuery()) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int columnCount = rsmd.getColumnCount();
                // Oracle 分支外层多一列 ROWNUM 别名（__OMT_RN），剔除
                int dataCols = isOracleLike ? columnCount - 1 : columnCount;
                for (int i = 1; i <= dataCols; i++) {
                    columns.add(rsmd.getColumnName(i));
                }
                int skipped = 0;
                while (rs.next()) {
                    if (skipHead && skipped < offset) {
                        skipped++;
                        continue;
                    }
                    if (rows.size() >= pageSize) {
                        hasMore = true;
                        break;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= dataCols; i++) {
                        row.put(rsmd.getColumnName(i), readColumn(rs, i, lobMax, rsmd.getColumnType(i)));
                    }
                    rows.add(row);
                }
            }
        }

        Integer total = null;
        try (PreparedStatement cnt = conn.prepareStatement("SELECT COUNT(*) FROM (" + inner + ") " + sub)) {
            applyStatementHints(cnt);
            try (ResultSet rs = cnt.executeQuery()) {
                if (rs.next()) {
                    total = rs.getInt(1);
                }
            }
        } catch (Exception e) {
            log.warn("自定义SQL分页 COUNT 失败，降级为未知总数: {}, error={}", sql, e.getMessage());
        }

        log.info("自定义SQL分页查询完成: {}, page={}, size={}, 返回 {} 行, 总数 {}, hasMore {}", sql, page, pageSize,
                rows.size(), total, hasMore);
        return new DataSourceService.SqlQueryResult(rows, columns, null, SqlStatementGuard.Kind.SELECT.name(), total,
                hasMore);
    }

    /** 剥掉结尾分号（含重复分号与尾随空白），避免包成子查询时语法错误。 */
    private String stripTrailingSemicolon(String sql) {
        String s = sql == null ? "" : sql.trim();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    @Override
    public void streamWithCustomSql(String id, String sql, java.io.OutputStream out) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            throw new BusinessException("只有JDBC数据源支持自定义SQL查询");
        }

        // 安全检查：仅允许SELECT语句（与 queryWithCustomSql 一致）
        String trimmed = sql.trim().toUpperCase();
        if (!trimmed.startsWith("SELECT") || trimmed.contains(";DROP") || trimmed.contains(";DELETE")
                || trimmed.contains(";INSERT") || trimmed.contains(";UPDATE") || trimmed.contains(";ALTER")) {
            throw new BusinessException("仅允许SELECT查询语句，禁止修改操作");
        }

        long count = 0;
        try (Connection conn = createJdbcConnection(ds);
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            // fetchSize 分批取 + 查询超时兜底，避免整表物化/慢查询阻塞
            applyStatementHints(pstmt);
            try (ResultSet rs = pstmt.executeQuery()) {
                ResultSetMetaData rsmd = rs.getMetaData();
                int columnCount = rsmd.getColumnCount();
                String[] columnNames = new String[columnCount];
                for (int i = 1; i <= columnCount; i++) {
                    columnNames[i - 1] = rsmd.getColumnName(i);
                }

                int lobMax = lobMaxChars();
                byte[] newline = "\n".getBytes(StandardCharsets.UTF_8);
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>(columnCount);
                    for (int i = 1; i <= columnCount; i++) {
                        row.put(columnNames[i - 1], readColumn(rs, i, lobMax, rsmd.getColumnType(i)));
                    }
                    out.write(objectMapper.writeValueAsBytes(row));
                    out.write(newline);
                    count++;
                }
                out.flush();
            }
            log.info("自定义SQL流式查询完成: {}, 返回 {} 行", sql, count);
        } catch (Exception e) {
            // 流式响应开始后无法再回 JSON 错误体。区分两类失败：
            // 1) 写任何行之前失败（查询/连接错误，且非写流 IOException）→ 回写一行 {"__error__":...} 让客户端明确感知；
            // 2) 已开始输出，或写流本身抛 IOException（客户端断开）→ 只记录，避免刷屏。
            if (count == 0 && !(e instanceof java.io.IOException)) {
                try {
                    String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("__error__", errMsg);
                    out.write(objectMapper.writeValueAsBytes(err));
                    out.write('\n');
                    out.flush();
                } catch (Exception ignored) {
                    // 客户端可能已断开，忽略写错误行失败
                }
                log.warn("自定义SQL流式查询失败: {}, error={}", sql, e.getMessage());
            } else {
                log.warn("自定义SQL流式查询中断: {}, 已写 {} 行, error={}", sql, count, e.getMessage());
            }
        }
    }

    @Override
    public boolean isColumnUnique(String id, String schema, String tableName, String column) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            return true; // 非 JDBC 无法校验，fail-open
        }
        validateIdentifier(tableName, "表名");
        validateIdentifier(column, "列名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }
        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            String quotedCol = quoteIdentifier(dbType, column);
            // 不用 AS 别名（Oracle 不支持列别名 AS），按位置取值
            String sql = "SELECT COUNT(*), COUNT(DISTINCT " + quotedCol + ") FROM " + qualifiedTable;
            try (PreparedStatement pstmt = conn.prepareStatement(sql);
                 ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    long total = rs.getLong(1);
                    long distinct = rs.getLong(2);
                    return distinct == total;
                }
            }
        } catch (Exception e) {
            log.warn("列唯一性校验失败: {}.{}.{} error={}", schema, tableName, column, e.getMessage());
        }
        return true; // fail-open，避免误伤合法映射
    }

    @Override
    public boolean isColumnGroupUnique(String id, String schema, String tableName, List<String> columns) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            return true; // 非 JDBC 无法校验，fail-open
        }
        if (columns == null || columns.size() < 2) {
            return true; // 单列或空退化为单列唯一性，此处按唯一放行（调用方在复合键场景才使用）
        }
        validateIdentifier(tableName, "表名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }
        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            List<String> quoted = new ArrayList<>(columns.size());
            for (String c : columns) {
                validateIdentifier(c, "列名");
                quoted.add(quoteIdentifier(dbType, c));
            }
            String cols = String.join(", ", quoted);
            // 复合列组合唯一：存在重复组 → 返回行数 > 0。GROUP BY 多列 + HAVING COUNT(*) > 1。
            String sql = "SELECT COUNT(*) FROM (SELECT " + cols + " FROM " + qualifiedTable
                    + " GROUP BY " + cols + " HAVING COUNT(*) > 1) x";
            try (PreparedStatement pstmt = conn.prepareStatement(sql);
                 ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1) == 0;
                }
            }
        } catch (Exception e) {
            log.warn("列组合唯一性校验失败: {}.{}.{} error={}", schema, tableName, columns, e.getMessage());
        }
        return true; // fail-open，避免误伤合法映射
    }

    @Override
    public List<String> sampleColumnValues(String id, String schema, String tableName, String column, int limit) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            return List.of();
        }
        validateIdentifier(tableName, "表名");
        validateIdentifier(column, "列名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }
        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            String quotedCol = quoteIdentifier(dbType, column);
            String inner = "SELECT DISTINCT " + quotedCol + " FROM " + qualifiedTable;
            // Oracle 11g/达梦不支持 LIMIT，用 ROWNUM 外层截断
            String sql = isOracleLike(dbType)
                    ? "SELECT * FROM (" + inner + ") WHERE ROWNUM <= " + limit
                    : inner + " LIMIT " + limit;
            List<String> out = new ArrayList<>();
            try (PreparedStatement pstmt = conn.prepareStatement(sql);
                 ResultSet rs = pstmt.executeQuery()) {
                while (rs.next() && out.size() < limit) {
                    Object v = rs.getObject(1);
                    if (v != null) out.add(String.valueOf(v));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("列样本采样失败: {}.{}.{} error={}", schema, tableName, column, e.getMessage());
            return List.of();
        }
    }

    @Override
    public List<String> sampleColumnValuesRandom(String id, String schema, String tableName, String column, int limit) {
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            return List.of();
        }
        validateIdentifier(tableName, "表名");
        validateIdentifier(column, "列名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }
        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            String quotedCol = quoteIdentifier(dbType, column);
            // dbType 感知随机序：postgres=RANDOM()、oracle/达梦=DBMS_RANDOM.VALUE（需授权，失败则 fail-open 返回空）、其余=RAND()
            String randFn = ("postgresql".equals(dbType) || "postgres".equals(dbType)) ? "RANDOM()"
                    : isOracleLike(dbType) ? "DBMS_RANDOM.VALUE" : "RAND()";
            // DB 端随机取 limit 个「不同值」：先 DISTINCT 去重再随机排序，保证返回的是 N 个不同值而非 N 行
            // （外键列重复多时，若只取随机 N 行去重后可能只剩几个值，覆盖率分母过小、样本代表性差）。
            String sql = isOracleLike(dbType)
                    ? "SELECT * FROM (SELECT DISTINCT " + quotedCol + " FROM " + qualifiedTable
                            + " WHERE " + quotedCol + " IS NOT NULL ORDER BY " + randFn + ") WHERE ROWNUM <= " + limit
                    : "SELECT DISTINCT " + quotedCol + " FROM " + qualifiedTable
                            + " WHERE " + quotedCol + " IS NOT NULL ORDER BY " + randFn + " LIMIT " + limit;
            LinkedHashSet<String> seen = new LinkedHashSet<>();
            try (PreparedStatement pstmt = conn.prepareStatement(sql);
                 ResultSet rs = pstmt.executeQuery()) {
                while (rs.next() && seen.size() < limit) {
                    Object v = rs.getObject(1);
                    if (v != null) seen.add(String.valueOf(v));
                }
            }
            return new ArrayList<>(seen);
        } catch (Exception e) {
            log.warn("列随机采样失败: {}.{}.{} error={}", schema, tableName, column, e.getMessage());
            return List.of();
        }
    }

    @Override
    public int countMatchingValues(String id, String schema, String tableName, String column, List<String> values) {
        if (values == null || values.isEmpty()) {
            return 0;
        }
        DataSource ds = getById(id);
        if (ds.getType() != DataSource.ConnectorType.jdbc) {
            return 0;
        }
        validateIdentifier(tableName, "表名");
        validateIdentifier(column, "列名");
        if (schema != null && !schema.isEmpty()) {
            validateIdentifier(schema, "schema");
        }
        try (Connection conn = createJdbcConnection(ds)) {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = DbTypeUtil.resolveDbType(config);
            String qualifiedTable = buildQualifiedTable(dbType, schema, tableName);
            String quotedCol = quoteIdentifier(dbType, column);
            StringBuilder sql = new StringBuilder("SELECT COUNT(DISTINCT ")
                    .append(quotedCol).append(") FROM ").append(qualifiedTable)
                    .append(" WHERE ").append(quotedCol).append(" IN (");
            for (int i = 0; i < values.size(); i++) {
                sql.append(i == 0 ? "?" : ", ?");
            }
            sql.append(")");
            try (PreparedStatement pstmt = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < values.size(); i++) {
                    pstmt.setString(i + 1, values.get(i));
                }
                try (ResultSet rs = pstmt.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt(1);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("值匹配校验失败: {}.{}.{} error={}", schema, tableName, column, e.getMessage());
        }
        return 0;
    }
}
