package com.ontomind.common.util;

import com.ontomind.common.exception.BusinessException;

import java.util.Locale;

/**
 * 自定义 SQL 语句白名单校验：只放行单条 DML（SELECT / INSERT / UPDATE / DELETE）与
 * DDL（CREATE / DROP / ALTER / TRUNCATE / RENAME），其余（GRANT/SET/多语句等）一律拒绝。
 *
 * <p>供结构化数据管理的 SQL 执行窗口与 {@code /execute-sql} 端点使用；控制器据 {@link Kind} 选择 READ/WRITE 鉴权，
 * 服务层据其分支「查询结果集 / 影响行数 / DDL 无行数」三种执行路径，保证二者对同一 SQL 的口径一致（避免多处各写各的白名单）。
 */
public final class SqlStatementGuard {

    /** SQL 语句类型（DML 增改删查 + DDL）。 */
    public enum Kind { SELECT, INSERT, UPDATE, DELETE, DDL }

    private SqlStatementGuard() {
    }

    /** 解析并校验：返回语句类型，非法（空 / 非白名单 / 多语句）直接抛 {@link BusinessException}。 */
    public static Kind classify(String sql) {
        String stripped = stripComments(sql == null ? "" : sql);
        String first = firstKeyword(stripped);
        if (first == null) {
            throw new BusinessException("SQL语句不能为空");
        }
        Kind kind = switch (first) {
            case "select" -> Kind.SELECT;
            case "insert" -> Kind.INSERT;
            case "update" -> Kind.UPDATE;
            case "delete" -> Kind.DELETE;
            case "create", "drop", "alter", "truncate", "rename" -> Kind.DDL;
            default -> null;
        };
        if (kind == null) {
            throw new BusinessException("仅支持 SELECT / INSERT / UPDATE / DELETE / CREATE / DROP / ALTER / TRUNCATE / RENAME 语句，禁止其它操作");
        }
        if (hasMultipleStatements(stripped)) {
            throw new BusinessException("仅支持执行单条 SQL 语句，禁止多语句");
        }
        return kind;
    }

    /** 是否读语句（SELECT）；其余（DML 写 / DDL）走 WRITE 鉴权。 */
    public static boolean isRead(Kind kind) {
        return kind == Kind.SELECT;
    }

    /** 是否 DDL 结构变更语句（CREATE/DROP/ALTER/TRUNCATE/RENAME）。 */
    public static boolean isDdl(Kind kind) {
        return kind == Kind.DDL;
    }

    /** 去掉注释后取首个关键字（首字母序列），无内容返回 null。 */
    private static String firstKeyword(String stripped) {
        String s = stripped.trim();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (Character.isLetter(c)) {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) {
                    i++;
                }
                return s.substring(start, i).toLowerCase(Locale.ROOT);
            }
            // 前导非字母符号（如括号/分号）视为非法语句
            return null;
        }
        return null;
    }

    /**
     * 是否含多语句：忽略字符串/标识符引号内的分号后，若存在分号且其后还有非空白内容，即为多语句。
     * 单个尾随分号（其后仅空白）放行，与 JDBC 驱动的「单语句」口径一致。
     */
    private static boolean hasMultipleStatements(String stripped) {
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inBacktick = false;
        int n = stripped.length();
        for (int i = 0; i < n; i++) {
            char c = stripped.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < n && stripped.charAt(i + 1) == '\'') {
                        i++;
                        continue;
                    }
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (inBacktick) {
                if (c == '`') {
                    inBacktick = false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                continue;
            }
            if (c == '"') {
                inDouble = true;
                continue;
            }
            if (c == '`') {
                inBacktick = true;
                continue;
            }
            if (c == ';') {
                for (int j = i + 1; j < n; j++) {
                    if (!Character.isWhitespace(stripped.charAt(j))) {
                        return true;
                    }
                }
                return false;
            }
        }
        return false;
    }

    /** 去掉行注释（--）与块注释（&#47;* *&#47;）。 */
    private static String stripComments(String sql) {
        String noLine = sql.replaceAll("(?s)--[^\\r\\n]*", " ");
        return noLine.replaceAll("(?s)/\\*.*?\\*/", " ");
    }
}
