package com.datacollect.quality.engine;

import com.datacollect.common.BusinessException;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 关系型数据库 SQL 方言适配器（支持 PostgreSQL / MySQL / Oracle / 达梦 DAMENG 及 ETL 内嵌 DuckDB）
 */
public enum DqSqlDialect {
    POSTGRESQL,
    MYSQL,
    ORACLE,
    DAMENG,
    DUCKDB;

    private static final Pattern SAFE_IDENT = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private static final Pattern SAFE_TABLE = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_$.]*$");

    public static DqSqlDialect fromDsType(String dsType) {
        if (dsType == null) return POSTGRESQL;
        return switch (dsType.trim().toUpperCase(Locale.ROOT)) {
            case "MYSQL" -> MYSQL;
            case "ORACLE" -> ORACLE;
            case "DAMENG", "DM", "DM8" -> DAMENG;
            case "DUCKDB" -> DUCKDB;
            case "POSTGRESQL", "PG" -> POSTGRESQL;
            default -> throw new BusinessException("数据质量引擎仅支持关系型数据库 (PostgreSQL/MySQL/Oracle/达梦)，当前类型: " + dsType);
        };
    }

    public String quoteIdent(String ident) {
        String clean = requireIdent(ident);
        return this == MYSQL ? "`" + clean + "`" : "\"" + clean + "\"";
    }

    public String quoteTable(String tableName) {
        if (tableName == null || !SAFE_TABLE.matcher(tableName.trim()).matches()) {
            throw new BusinessException("非法表名: " + tableName);
        }
        String trimmed = tableName.trim();
        if (trimmed.contains(".")) {
            String[] parts = trimmed.split("\\.");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) sb.append(".");
                sb.append(quoteIdent(parts[i]));
            }
            return sb.toString();
        }
        return quoteIdent(trimmed);
    }

    public static String requireIdent(String ident) {
        if (ident == null || !SAFE_IDENT.matcher(ident.trim()).matches()) {
            throw new BusinessException("非法标识符: " + ident);
        }
        return ident.trim();
    }

    public String castToVarchar(String colExpr) {
        return switch (this) {
            case MYSQL -> "CAST(" + colExpr + " AS CHAR)";
            case ORACLE, DAMENG -> "CAST(" + colExpr + " AS VARCHAR2(4000))";
            case POSTGRESQL, DUCKDB -> "CAST(" + colExpr + " AS VARCHAR)";
        };
    }

    public String castToDouble(String colExpr) {
        return switch (this) {
            case MYSQL -> "CAST(" + colExpr + " AS DECIMAL(30,6))";
            case ORACLE, DAMENG -> "CAST(" + colExpr + " AS NUMBER)";
            case POSTGRESQL, DUCKDB -> "CAST(" + colExpr + " AS DOUBLE PRECISION)";
        };
    }

    public String charLength(String colExpr) {
        return switch (this) {
            case ORACLE, DAMENG, DUCKDB -> "LENGTH(" + castToVarchar(colExpr) + ")";
            case POSTGRESQL, MYSQL -> "CHAR_LENGTH(" + castToVarchar(colExpr) + ")";
        };
    }

    public String regexMatch(String colExpr, String pattern) {
        String lit = sqlString(pattern);
        String strCol = castToVarchar(colExpr);
        return switch (this) {
            case POSTGRESQL -> "(" + strCol + " ~ " + lit + ")";
            case DUCKDB -> "regexp_matches(" + strCol + ", " + lit + ")";
            case MYSQL -> "(" + strCol + " REGEXP " + lit + ")";
            case ORACLE, DAMENG -> "REGEXP_LIKE(" + strCol + ", " + lit + ")";
        };
    }

    public String stddevPop(String colExpr) {
        return "STDDEV_POP(" + castToDouble(colExpr) + ")";
    }

    /**
     * 构造分位数查询 SQL（返回单列 q_val）
     */
    public String buildQuantileQuery(String tableExpr, String colExpr, double quantile, String whereClause) {
        String where = (whereClause != null && !whereClause.isBlank()) ? " WHERE " + whereClause : "";
        String numExpr = castToDouble(colExpr);
        String notNullCond = where.isEmpty() ? " WHERE " + colExpr + " IS NOT NULL" : where + " AND " + colExpr + " IS NOT NULL";
        return switch (this) {
            case POSTGRESQL, ORACLE, DAMENG, DUCKDB ->
                    "SELECT PERCENTILE_CONT(" + quantile + ") WITHIN GROUP (ORDER BY " + numExpr + ") AS q_val FROM " + tableExpr + notNullCond;
            case MYSQL ->
                    "SELECT MIN(v) AS q_val FROM (" +
                    "  SELECT " + numExpr + " AS v, PERCENT_RANK() OVER (ORDER BY " + numExpr + ") AS pr " +
                    "  FROM " + tableExpr + notNullCond +
                    ") t WHERE pr >= " + quantile;
        };
    }

    public String applyLimit(String baseSelectSql, int limit) {
        int safe = Math.max(1, Math.min(limit, 5000));
        return switch (this) {
            case ORACLE -> baseSelectSql + " FETCH FIRST " + safe + " ROWS ONLY";
            case POSTGRESQL, MYSQL, DAMENG, DUCKDB -> baseSelectSql + " LIMIT " + safe;
        };
    }

    public String currentTimestampExpr() {
        return switch (this) {
            case ORACLE -> "SYSTIMESTAMP";
            case POSTGRESQL, MYSQL, DAMENG, DUCKDB -> "CURRENT_TIMESTAMP";
        };
    }

    public String timeWindowCondition(String timeCol, int windowHours) {
        String col = quoteIdent(timeCol);
        int h = Math.max(1, windowHours);
        return switch (this) {
            case POSTGRESQL, DUCKDB -> col + " >= CURRENT_TIMESTAMP - INTERVAL '" + h + " hours'";
            case MYSQL -> col + " >= DATE_SUB(NOW(), INTERVAL " + h + " HOUR)";
            case ORACLE -> col + " >= SYSTIMESTAMP - NUMTODSINTERVAL(" + h + ", 'HOUR')";
            case DAMENG -> col + " >= DATEADD(HOUR, -" + h + ", CURRENT_TIMESTAMP)";
        };
    }

    public static String sqlString(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "''") + "'";
    }
}
