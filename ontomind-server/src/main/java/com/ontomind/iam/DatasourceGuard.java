package com.ontomind.iam;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.iam.model.IamAudit;
import com.ontomind.iam.repository.IamAuditRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 关系型数据源 SQL 访问守卫：表级 + 列级限制（fail-closed）。
 * <p>无第三方 SQL 解析依赖，采用保守词法扫描：只处理常见 SELECT 场景，遇到无法可靠判定的
 * 结构（UNION / 子查询 / CTE / SELECT *）一律按「无法证明安全」拒绝，绝不静默放行。</p>
 */
@Component
@RequiredArgsConstructor
public class DatasourceGuard {

    private final CurrentSubject currentSubject;
    private final PolicyDecisionPoint policyDecisionPoint;
    private final IamAuditRepository auditRepository;

    /** 列复合键分隔符：表名\u0001列名（与本体 graphUri\u0001type\u0001IRI 同款，避免表名/列名里的点号歧义）。 */
    private static final String COL_DELIM = "\u0001";

    /** SQL 关键字（小写），词法扫描时排除，避免把关键字当列名。 */
    private static final Set<String> KEYWORDS = Set.of(
            "select", "from", "where", "join", "inner", "left", "right", "outer", "full", "cross",
            "on", "group", "by", "order", "having", "limit", "offset", "as", "and", "or", "not",
            "in", "is", "null", "like", "between", "exists", "union", "all", "distinct", "case",
            "when", "then", "else", "end", "asc", "desc", "count", "sum", "avg", "min", "max",
            "with", "insert", "update", "delete", "into", "values", "set", "create", "drop", "alter",
            "table", "index", "primary", "key", "foreign", "references", "true", "false");

    private record Token(String text, String lower, boolean identifier) {
    }

    private record SqlRefs(Set<String> tables, Set<String> columns, boolean selectStar) {
    }

    /**
     * 会话级数据源收口：校验当前请求是否被授权访问指定数据源。
     * <p>范围来自范围化会话 token（v2），仅在「智能体代码执行直连 REST」路径存在；前端 JWT / 后台线程
     * 无范围化 token → 返回 null → 不限制。空集表示「未勾选任何库」→ 任何数据源都拒绝。</p>
     */
    public void checkDatasourceId(String datasourceId) {
        Set<String> scope = currentSubject.resolveDatasourceScope();
        if (scope == null) {
            return;
        }
        if (datasourceId == null || !scope.contains(datasourceId)) {
            auditDatasourceDeny(datasourceId);
            throw new BusinessException(403, "本会话未授权访问该数据源");
        }
    }

    /** 会话级数据源收口拒绝审计（匿名拒绝不记防刷；审计失败不影响主流程）。 */
    private void auditDatasourceDeny(String datasourceId) {
        Subject subject = currentSubject.resolve();
        if (subject == null || subject.anonymous()) {
            return;
        }
        try {
            IamAudit audit = IamAudit.builder()
                    .id(java.util.UUID.randomUUID().toString())
                    .subjectId(subject.id())
                    .action("DENY_ACCESS")
                    .target("DATASOURCE " + (datasourceId == null ? "" : datasourceId))
                    .detail("会话级数据源作用域收口拒绝")
                    .build();
            auditRepository.save(audit);
        } catch (Exception ignored) {
            // 审计失败不影响主流程
        }
    }

    /** 当前请求的数据源收口范围（null=不限制；空集=禁止任何；非空=白名单），供列表类端点过滤。 */
    public Set<String> resolveDatasourceScope() {
        return currentSubject.resolveDatasourceScope();
    }

    /**
     * 校验主体对 datasource 的 SQL 查询是否符合表/列级限制。
     * <p>租户级 READ 由调用方（controller）经 {@code checkRead} 把关，这里只做表/列级。</p>
     */
    public void checkQuerySql(String datasourceId, String sql) {
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("SQL语句不能为空");
        }
        Subject subject = currentSubject.resolve();
        DatasourceRestrictions r = policyDecisionPoint.resolveDatasourceRestrictions(subject, datasourceId);
        if (r.unrestricted()) {
            return;
        }
        // 复杂结构 fail-closed：UNION / CTE(WITH) / 子查询无法可靠提取表列，直接拒绝（词法扫描的保守兜底）
        String stripped = stripComments(sql).toLowerCase(Locale.ROOT);
        if (stripped.matches("(?s).*\\bunion\\b.*") || stripped.matches("(?s).*\\bwith\\b.*")
                || stripped.contains("from (")) {
            throw new BusinessException(403, "SQL 含 UNION/CTE/子查询，无法可靠校验表列权限，已拒绝");
        }
        SqlRefs refs = extract(sql);
        // 策略键按数据源收窄：class_pattern/resource_pattern 存 dsId\u0001表名 / dsId\u0001表名\u0001列名，
        // 这里只取当前数据源的表/列（其它数据源的键丢弃），保证多数据源策略各管各的、编辑不丢失归属。
        Set<String> deniedTables = scopeKeys(r.deniedTables(), datasourceId);
        Set<String> allowedTables = scopeKeys(r.allowedTables(), datasourceId);
        Set<String> deniedColumns = scopeKeys(r.deniedColumns(), datasourceId);
        Set<String> allowedColumns = scopeKeys(r.allowedColumns(), datasourceId);
        checkTables(refs.tables(), deniedTables, allowedTables);
        checkColumns(refs, deniedColumns, allowedColumns);
    }

    /**
     * 表级读校验（单表 schema/data 端点）：无权读该表则抛 403。
     * <p>租户级 READ 由调用方（controller）经 {@code checkRead} 把关，这里只做表级。</p>
     */
    public void checkTableRead(String datasourceId, String tableName) {
        if (tableName == null || tableName.isBlank()) {
            return;
        }
        Subject subject = currentSubject.resolve();
        DatasourceRestrictions r = policyDecisionPoint.resolveDatasourceRestrictions(subject, datasourceId);
        if (r.unrestricted()) {
            return;
        }
        Set<String> denied = scopeKeys(r.deniedTables(), datasourceId);
        Set<String> allowed = scopeKeys(r.allowedTables(), datasourceId);
        if (denied.contains(tableName) || denied.contains("*")) {
            throw new BusinessException(403, "无权读取受限数据表: " + tableName);
        }
        if (allowed != null && !allowed.isEmpty() && !allowed.contains(tableName) && !allowed.contains("*")) {
            throw new BusinessException(403, "无权读取数据表: " + tableName);
        }
    }

    /**
     * 表名列表过滤（list 端点）：按表级 DENY/ALLOW 过滤，返回可见表名。
     * <p>无表级限制时返回 {@code null}（调用方不过滤）；否则返回过滤后的可见表名（保持入参顺序）。</p>
     */
    public List<String> filterVisibleTables(String datasourceId, List<String> tableNames) {
        if (tableNames == null || tableNames.isEmpty()) {
            return tableNames;
        }
        Subject subject = currentSubject.resolve();
        DatasourceRestrictions r = policyDecisionPoint.resolveDatasourceRestrictions(subject, datasourceId);
        if (r.unrestricted()) {
            return null;
        }
        Set<String> denied = scopeKeys(r.deniedTables(), datasourceId);
        Set<String> allowed = scopeKeys(r.allowedTables(), datasourceId);
        if (denied.isEmpty() && allowed.isEmpty()) {
            return null;
        }
        List<String> visible = new ArrayList<>();
        for (String t : tableNames) {
            if (denied.contains(t) || denied.contains("*")) {
                continue;
            }
            if (!allowed.isEmpty() && !allowed.contains(t) && !allowed.contains("*")) {
                continue;
            }
            visible.add(t);
        }
        return visible;
    }

    /**
     * 列级脱敏（表 data 端点）：返回脱敏后的列名列表，并就地剔除 rows 中被禁列。
     * <p>无列级限制时原样返回 {@code columns}；否则 DENY 列隐藏、ALLOW 白名单只留放行列。</p>
     */
    public List<String> redactColumns(String datasourceId, String tableName,
                                      List<Map<String, Object>> rows, List<String> columns) {
        if (columns == null || columns.isEmpty()) {
            return columns;
        }
        Subject subject = currentSubject.resolve();
        DatasourceRestrictions r = policyDecisionPoint.resolveDatasourceRestrictions(subject, datasourceId);
        if (r.unrestricted()) {
            return columns;
        }
        Set<String> denied = scopeKeys(r.deniedColumns(), datasourceId);
        Set<String> allowed = scopeKeys(r.allowedColumns(), datasourceId);
        if (denied.isEmpty() && allowed.isEmpty()) {
            return columns;
        }
        List<String> visible = new ArrayList<>();
        for (String col : columns) {
            if (!isColumnHidden(col, tableName, denied, allowed)) {
                visible.add(col);
            }
        }
        if (visible.size() == columns.size()) {
            return columns;
        }
        Set<String> hidden = new HashSet<>(columns);
        hidden.removeAll(visible);
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                for (String h : hidden) {
                    row.remove(h);
                }
            }
        }
        return visible;
    }

    /** 列是否被隐藏（DENY 命中 或 ALLOW 白名单未放行）。 */
    private boolean isColumnHidden(String col, String tableName, Set<String> deniedCols, Set<String> allowedCols) {
        for (String d : deniedCols) {
            if ("*".equals(d)) {
                return true;
            }
            if (columnKeyMatches(d, col, tableName)) {
                return true;
            }
        }
        if (allowedCols != null && !allowedCols.isEmpty()) {
            for (String a : allowedCols) {
                if ("*".equals(a) || columnKeyMatches(a, col, tableName)) {
                    return false; // 白名单放行
                }
            }
            return true; // 白名单未放行 → 隐藏
        }
        return false;
    }

    /** 复合键「表名\u0001列名」（或裸列名）是否命中某列。 */
    private boolean columnKeyMatches(String key, String col, String tableName) {
        int idx = key.lastIndexOf(COL_DELIM);
        if (idx < 0) {
            return key.equals(col);
        }
        String kTable = key.substring(0, idx);
        String kCol = key.substring(idx + 1);
        return kCol.equals(col) && (kTable.isEmpty() || kTable.equals(tableName));
    }

    /** 从 datasource-scoped 键中提取当前数据源的表/列（dsId\u0001X → X；* 保留；其它数据源的键丢弃）。 */
    private Set<String> scopeKeys(Set<String> keys, String datasourceId) {
        if (keys == null || keys.isEmpty()) {
            return Set.of();
        }
        String prefix = datasourceId + COL_DELIM;
        Set<String> out = new HashSet<>();
        for (String k : keys) {
            if ("*".equals(k)) {
                out.add("*");
            } else if (k.startsWith(prefix)) {
                out.add(k.substring(prefix.length()));
            }
        }
        return out;
    }

    private void checkTables(Set<String> tables, Set<String> denied, Set<String> allowed) {
        if (tables.isEmpty()) {
            return;
        }
        for (String t : tables) {
            if (denied.contains(t) || denied.contains("*")) {
                throw new BusinessException(403, "无权读取受限数据表: " + t);
            }
        }
        if (allowed != null && !allowed.isEmpty()) {
            for (String t : tables) {
                if (!allowed.contains(t) && !allowed.contains("*")) {
                    throw new BusinessException(403, "无权读取数据表: " + t);
                }
            }
        }
    }

    private void checkColumns(SqlRefs refs, Set<String> deniedCols, Set<String> allowedCols) {
        boolean hasColRestriction = !deniedCols.isEmpty() || !allowedCols.isEmpty();
        if (!hasColRestriction) {
            return;
        }
        // SELECT * / a.*：无法静态确定列，只要存在列级限制即 fail-closed 拒绝（须显式列出允许列）。
        if (refs.selectStar()) {
            throw new BusinessException(403, "存在列级权限限制，禁止使用 SELECT *，请显式列出允许访问的列");
        }
        for (String col : refs.columns()) {
            if (!deniedCols.isEmpty() && isDeniedColumn(col, deniedCols, refs.tables())) {
                throw new BusinessException(403, "无权读取受限列: " + col);
            }
            if (!allowedCols.isEmpty() && !isAllowedColumn(col, allowedCols)) {
                throw new BusinessException(403, "无权读取列: " + col);
            }
        }
    }

    /** 判定某列是否被 DENY（表感知：裸列名只有在被禁表被引用时才拒，避免跨表同名列误伤）。 */
    private boolean isDeniedColumn(String col, Set<String> deniedCols, Set<String> tables) {
        String name = colName(col);
        String table = tableOf(col);
        for (String d : deniedCols) {
            if ("*".equals(d)) {
                return true;
            }
            String dTable = tableOf(d);
            String dName = colName(d);
            if (!dName.equals(name)) {
                continue;
            }
            if (!table.isEmpty()) {
                if (table.equals(dTable)) {
                    return true;
                }
            } else if (dTable.isEmpty() || tables.contains(dTable)) {
                return true;
            }
        }
        return false;
    }

    private boolean isAllowedColumn(String col, Set<String> allowedCols) {
        if (allowedCols.contains("*") || allowedCols.contains(col)) {
            return true;
        }
        String name = colName(col);
        String table = tableOf(col);
        for (String a : allowedCols) {
            if (colName(a).equals(name)) {
                String aTable = tableOf(a);
                if (aTable.isEmpty() || table.isEmpty() || aTable.equals(table)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 复合键「表名\u0001列名」→ 列名（裸列名原样返回）。 */
    private String colName(String key) {
        int idx = key.lastIndexOf(COL_DELIM);
        return idx >= 0 ? key.substring(idx + 1) : key;
    }

    /** 复合键「表名\u0001列名」→ 表名（裸列名返回空串）。 */
    private String tableOf(String key) {
        int idx = key.lastIndexOf(COL_DELIM);
        return idx >= 0 ? key.substring(0, idx) : "";
    }

    // ==================== 词法扫描 ====================

    /** 提取 SQL 引用的表名、列名，及是否 SELECT *。 */
    private SqlRefs extract(String sql) {
        List<Token> tokens = tokenize(stripComments(sql));

        // 第一遍：提取表名（FROM / JOIN 之后的标识符）。
        Set<String> tables = new LinkedHashSet<>();
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.identifier() && ("from".equals(t.lower()) || "join".equals(t.lower()))) {
                Token next = nextIdentifier(tokens, i + 1);
                if (next != null) {
                    tables.add(stripQualifier(next.text()));
                }
            }
        }

        // 第二遍：提取列名（非关键字、非表名、非函数名），并检测 SELECT *。
        Set<String> columns = new LinkedHashSet<>();
        boolean selectStar = false;
        boolean beforeFrom = true;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.identifier() && "from".equals(t.lower())) {
                beforeFrom = false;
            }
            if (!t.identifier()) {
                if ("*".equals(t.text()) && beforeFrom) {
                    // 排除函数内的 *（如 COUNT(*)）：紧邻前一个 token 是 '(' 时不是列通配
                    Token prev = i > 0 ? tokens.get(i - 1) : null;
                    if (prev == null || !"(".equals(prev.text())) {
                        selectStar = true;
                    }
                }
                continue;
            }
            String low = t.lower();
            if (KEYWORDS.contains(low)) {
                continue;
            }
            // 函数名（后跟 '('）不算列
            if (i + 1 < tokens.size() && "(".equals(tokens.get(i + 1).text())) {
                continue;
            }
            String name = stripQualifier(t.text());
            if (tables.contains(name)) {
                continue;
            }
            columns.add(name);
        }
        return new SqlRefs(tables, columns, selectStar);
    }

    /** 去掉 schema 前缀：`schema.table` → `table`。 */
    private String stripQualifier(String name) {
        int idx = name.indexOf('.');
        return idx > 0 ? name.substring(idx + 1) : name;
    }

    private Token nextIdentifier(List<Token> tokens, int from) {
        for (int i = from; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.identifier()) {
                return t;
            }
            if ("(".equals(t.text()) || ";".equals(t.text())) {
                return null;
            }
        }
        return null;
    }

    /** 去掉注释（-- 与 /\* *\/）。 */
    private String stripComments(String sql) {
        String noLine = sql.replaceAll("(?s)--[^\\r\\n]*", " ");
        return noLine.replaceAll("(?s)/\\*.*?\\*/", " ");
    }

    /** 词法分词：区分标识符 / 单引号字符串 / 数字 / 其它符号。 */
    private List<Token> tokenize(String sql) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '\'') {
                int end = i + 1;
                while (end < n) {
                    if (sql.charAt(end) == '\'' && end + 1 < n && sql.charAt(end + 1) == '\'') {
                        end += 2;
                        continue;
                    }
                    if (sql.charAt(end) == '\'') {
                        break;
                    }
                    end++;
                }
                tokens.add(new Token(sql.substring(i, Math.min(end + 1, n)), "", false));
                i = Math.min(end + 1, n);
                continue;
            }
            if (c == '"' || c == '`') {
                int end = i + 1;
                while (end < n && sql.charAt(end) != c) {
                    end++;
                }
                String inner = sql.substring(i + 1, Math.min(end, n));
                tokens.add(new Token(inner, inner.toLowerCase(Locale.ROOT), true));
                i = Math.min(end + 1, n);
                continue;
            }
            if (Character.isLetter(c) || c == '_' || c == '$') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }
                String word = sql.substring(start, i);
                tokens.add(new Token(word, word.toLowerCase(Locale.ROOT), true));
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '.')) {
                    i++;
                }
                tokens.add(new Token(sql.substring(start, i), "", false));
                continue;
            }
            tokens.add(new Token(String.valueOf(c), String.valueOf(c), false));
            i++;
        }
        return tokens;
    }
}
