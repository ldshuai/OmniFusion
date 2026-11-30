package com.datacollect.quality.engine;

import com.datacollect.common.BusinessException;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 自定义 SQL 与过滤条件只读安全沙箱校验器
 */
public final class SqlSafetyChecker {
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern LINE_COMMENT = Pattern.compile("--[^\\r\\n]*");
    private static final Pattern SINGLE_QUOTED = Pattern.compile("'(?:''|[^'])*'");
    private static final Pattern FORBIDDEN_KEYWORDS = Pattern.compile(
            "\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|CREATE|REPLACE|MERGE|GRANT|REVOKE|EXEC|EXECUTE|CALL|COPY|INTO\\s+OUTFILE|LOAD_FILE|PG_SLEEP|DBMS_LOCK)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private SqlSafetyChecker() {}

    /**
     * 校验自定义 SQL 必须为单条只读 SELECT / WITH 查询
     */
    public static String validateReadOnlySelect(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("自定义 SQL 不能为空");
        }
        String trimmed = sql.trim();
        // 允许末尾单个分号，清理后检查中间是否包含多语句分号
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        String sanitized = stripCommentsAndLiterals(trimmed);
        if (sanitized.contains(";")) {
            throw new BusinessException("安全拦截：自定义 SQL 禁止包含多条语句（分号）");
        }
        String upper = sanitized.trim().toUpperCase(Locale.ROOT);
        if (!upper.startsWith("SELECT ") && !upper.startsWith("WITH ") && !upper.startsWith("SELECT\n") && !upper.startsWith("WITH\n")) {
            throw new BusinessException("安全拦截：自定义 SQL 仅允许以 SELECT 或 WITH 开头的只读查询");
        }
        if (FORBIDDEN_KEYWORDS.matcher(sanitized).find()) {
            throw new BusinessException("安全拦截：自定义 SQL 包含禁止的写操作或危险关键字");
        }
        return trimmed;
    }

    /**
     * 校验方案增量过滤 WHERE 表达式安全（无分号、无写操作关键字）
     */
    public static String validateWhereClause(String whereClause) {
        if (whereClause == null || whereClause.isBlank()) return "";
        String trimmed = whereClause.trim();
        String sanitized = stripCommentsAndLiterals(trimmed);
        if (sanitized.contains(";")) {
            throw new BusinessException("安全拦截：过滤条件不允许包含分号");
        }
        if (FORBIDDEN_KEYWORDS.matcher(sanitized).find()) {
            throw new BusinessException("安全拦截：过滤条件包含禁止的写操作关键字");
        }
        return trimmed;
    }

    private static String stripCommentsAndLiterals(String sql) {
        String s = BLOCK_COMMENT.matcher(sql).replaceAll(" ");
        s = LINE_COMMENT.matcher(s).replaceAll(" ");
        s = SINGLE_QUOTED.matcher(s).replaceAll("''");
        return s;
    }
}
