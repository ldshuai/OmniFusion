package com.datacollect.ai.sql;

import com.datacollect.common.BusinessException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.ExplainStatement;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.*;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 只读 SQL 安全守卫：
 * 1. 基于 JSqlParser AST 仅放行单条 SELECT / WITH / EXPLAIN（禁用 ANALYZE）；
 * 2. 拦截行锁子句（FOR UPDATE / FOR SHARE 等）与危险/耗尽资源函数；
 * 3. 双层敏感列脱敏（显式表+列规则 + 通用列名关键词规则）。
 */
@Component
public class ReadOnlySqlGuard {

    public static final String REDACTED_VALUE = "[REDACTED]";
    private static final int MAX_SQL_LENGTH = 32_768;

    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
            "pg_read_file",
            "pg_read_binary_file",
            "pg_ls_dir",
            "pg_ls_logdir",
            "pg_ls_waldir",
            "pg_ls_tmpdir",
            "pg_stat_file",
            "lo_import",
            "lo_export",
            "lo_from_bytea",
            "lo_put",
            "lo_unlink",
            "pg_terminate_backend",
            "pg_cancel_backend",
            "pg_reload_conf",
            "pg_rotate_logfile",
            "pg_switch_wal",
            "set_config",
            "pg_sleep",
            "pg_sleep_for",
            "pg_sleep_until",
            "pg_advisory_lock",
            "pg_advisory_lock_shared",
            "pg_advisory_xact_lock",
            "pg_advisory_xact_lock_shared",
            "pg_try_advisory_lock",
            "pg_try_advisory_lock_shared",
            "pg_try_advisory_xact_lock",
            "pg_try_advisory_xact_lock_shared",
            "pg_advisory_unlock",
            "pg_advisory_unlock_all",
            "dblink",
            "dblink_exec",
            "dblink_connect",
            "dblink_connect_u",
            "dblink_open",
            "dblink_send_query",
            "query_to_xml",
            "copy"
    );

    private static final Set<String> FORBIDDEN_FUNCTION_PREFIXES = Set.of(
            "dblink_",
            "pg_advisory_",
            "lo_"
    );

    private static final Set<String> MYSQL_FORBIDDEN_FUNCTIONS = Set.of(
            "load_file",
            "sleep",
            "benchmark",
            "get_lock",
            "release_lock",
            "release_all_locks",
            "is_free_lock",
            "is_used_lock",
            "master_pos_wait",
            "source_pos_wait",
            "sys_exec",
            "sys_eval"
    );

    private static final Set<String> ORACLE_DAMENG_FORBIDDEN_FUNCTIONS = Set.of(
            "sf_set_system_para_value",
            "sp_set_para_value",
            "sp_set_para_double_value",
            "sp_set_para_string_value",
            "sp_create_system_packages"
    );

    private static final Set<String> ORACLE_DAMENG_FORBIDDEN_PREFIXES = Set.of(
            "dbms_lock.",
            "utl_file.",
            "utl_http.",
            "utl_tcp.",
            "utl_inaddr.",
            "dbms_pipe.",
            "dbms_scheduler.",
            "dbms_sql.",
            "dbms_xmlgen.",
            "sf_set_system_",
            "sp_set_para_"
    );

    private static final java.util.regex.Pattern MYSQL_FORBIDDEN_CLAUSES = java.util.regex.Pattern.compile(
            "\\bINTO\\s+(?:OUTFILE|DUMPFILE)\\b|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE
    );

    /**
     * 显式表+列脱敏清单（覆盖 JSONB 等无法仅靠列名关键词识别的敏感列）。
     */
    private static final Map<String, Set<String>> EXPLICIT_SENSITIVE_COLUMNS = Map.of(
            "ds_datasource", Set.of("password_enc", "extra_props"),
            "sys_user", Set.of("password_hash", "password", "salt"),
            "sys_app", Set.of("app_secret", "secret_key")
    );

    /**
     * 通用敏感列名片段（不区分大小写，忽略下划线/中划线）。
     */
    private static final List<String> SENSITIVE_COLUMN_KEYWORDS = List.of(
            "password", "passwd", "pwd",
            "secret", "token", "apikey", "accesskey", "privatekey",
            "credential", "sm4key", "encryptedconfig", "authheader"
    );

    public record ColumnIdentity(String tableName, String columnName, String columnLabel) {}

    /**
     * 校验 SQL 必须为单条只读查询语句，返回规范化后的 SQL（去除首尾空白和末尾单个分号）。
     */
    public String validateReadOnlySql(String rawSql) {
        return validateReadOnlySql(rawSql, "generic");
    }

    /**
     * 按目标数据源方言校验单条只读 SQL（叠加方言专属危险函数与导出/锁子句拦截）。
     */
    public String validateReadOnlySql(String rawSql, String dialect) {
        if (rawSql == null || rawSql.isBlank()) {
            throw new BusinessException(400, "SQL 语句不能为空");
        }
        String trimmed = rawSql.trim();
        if (trimmed.length() > MAX_SQL_LENGTH) {
            throw new BusinessException(400, "SQL 长度超出限制（最大 " + MAX_SQL_LENGTH + " 字符）");
        }
        String normalized = stripSingleTrailingSemicolon(trimmed);
        if (normalized.isEmpty()) {
            throw new BusinessException(400, "SQL 语句不能为空");
        }

        String normDialect = normalizeDialect(dialect);
        if ("mysql".equals(normDialect) || "generic".equals(normDialect)) {
            if (MYSQL_FORBIDDEN_CLAUSES.matcher(stripQuotedLiterals(normalized)).find()) {
                throw new BusinessException(403, "安全策略禁止使用 INTO OUTFILE / INTO DUMPFILE / LOCK IN SHARE MODE");
            }
        }

        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(normalized);
        } catch (Exception e) {
            throw new BusinessException(400, "只读 SQL 语法解析失败，仅支持标准单条 SELECT / WITH / EXPLAIN 查询: " + safeCause(e));
        }

        if (statements == null || statements.size() != 1) {
            throw new BusinessException(403, "安全策略仅允许单条只读 SQL，禁止多语句执行");
        }

        Statement stmt = statements.get(0);
        if (stmt instanceof Select select) {
            inspectSelect(select, normDialect);
            return normalized;
        }
        if (stmt instanceof ExplainStatement explain) {
            if (explain.getOption(ExplainStatement.OptionType.ANALYZE) != null) {
                throw new BusinessException(403, "禁止执行 EXPLAIN ANALYZE（可能触发真实副作用或高耗时），请使用普通 EXPLAIN");
            }
            Select innerSelect = explain.getStatement();
            if (innerSelect == null) {
                throw new BusinessException(403, "EXPLAIN 仅允许作用于 SELECT / WITH 只读查询");
            }
            inspectSelect(innerSelect, normDialect);
            return normalized;
        }

        throw new BusinessException(403, "安全策略仅允许只读 SELECT / WITH / EXPLAIN 查询，已拦截: " + stmt.getClass().getSimpleName());
    }

    /**
     * 从已校验的只读 SQL AST 中提取引用的物理表名集合（小写、去除引号与 schema 前缀），
     * 用于在 ResultSetMetaData.getTableName() 为空（如表达式/CTE/子查询）时做脱敏防绕过兜底。
     */
    public Set<String> extractReferencedTables(String validatedSql) {
        if (validatedSql == null || validatedSql.isBlank()) {
            return Set.of();
        }
        try {
            Statement stmt = CCJSqlParserUtil.parse(validatedSql);
            Set<String> rawNames = TablesNamesFinder.findTables(stmt.toString());
            Set<String> out = new LinkedHashSet<>();
            for (String name : rawNames) {
                if (name == null || name.isBlank()) continue;
                String clean = name.replace("\"", "").replace("`", "").trim();
                int dot = clean.lastIndexOf('.');
                String simple = dot >= 0 ? clean.substring(dot + 1) : clean;
                if (!simple.isBlank()) {
                    out.add(simple.toLowerCase(Locale.ROOT));
                }
            }
            return out;
        } catch (Exception e) {
            return Set.of();
        }
    }

    /**
     * 判断目标列是否属于敏感列（显式表列清单优先，其次列名关键词匹配）。
     */
    public boolean isSensitiveColumn(String tableName, String columnName, String columnLabel) {
        String normTable = normalizeIdent(tableName);
        String normCol = normalizeIdent(columnName);
        String normLabel = normalizeIdent(columnLabel);

        if (!normTable.isEmpty()) {
            Set<String> cols = EXPLICIT_SENSITIVE_COLUMNS.get(normTable);
            if (cols != null && (cols.contains(normCol) || cols.contains(normLabel))) {
                return true;
            }
        }
        return matchesSensitiveKeyword(columnName) || matchesSensitiveKeyword(columnLabel);
    }

    /**
     * 对单行结果执行双层脱敏，并将命中的敏感列名称记录到 redactedColumnsOut。
     */
    public Map<String, Object> redactRow(
            List<ColumnIdentity> columns,
            Map<String, Object> row,
            Set<String> redactedColumnsOut
    ) {
        Map<String, Object> sanitized = new LinkedHashMap<>(row.size());
        Map<String, ColumnIdentity> byLabel = new HashMap<>(columns.size());
        for (ColumnIdentity col : columns) {
            byLabel.put(col.columnLabel(), col);
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            String key = entry.getKey();
            ColumnIdentity meta = byLabel.get(key);
            String table = meta == null ? "" : meta.tableName();
            String colName = meta == null ? key : meta.columnName();
            if (isSensitiveColumn(table, colName, key)) {
                sanitized.put(key, REDACTED_VALUE);
                if (redactedColumnsOut != null) {
                    redactedColumnsOut.add(key);
                }
            } else {
                sanitized.put(key, entry.getValue());
            }
        }
        return sanitized;
    }

    private void inspectSelect(Select select, String dialect) {
        if (select == null) return;
        if (select.getWithItemsList() != null) {
            for (WithItem withItem : select.getWithItemsList()) {
                if (withItem != null && withItem.getSelect() != null) {
                    inspectSelect(withItem.getSelect(), dialect);
                }
            }
        }
        if (select instanceof PlainSelect plain) {
            inspectPlainSelect(plain, dialect);
        } else if (select instanceof SetOperationList setOp) {
            if (setOp.getSelects() != null) {
                for (Select sub : setOp.getSelects()) {
                    inspectSelect(sub, dialect);
                }
            }
        } else if (select instanceof ParenthesedSelect paren) {
            inspectSelect(paren.getSelect(), dialect);
        } else if (select instanceof Values) {
            // VALUES (...) 只读字面量表，检查内部表达式
            Values values = (Values) select;
            if (values.getExpressions() != null) {
                inspectExpression(values.getExpressions(), dialect);
            }
        } else {
            throw new BusinessException(403, "不支持的 SELECT 语法节点: " + select.getClass().getSimpleName());
        }
    }

    private void inspectPlainSelect(PlainSelect plain, String dialect) {
        if (plain.getIntoTables() != null && !plain.getIntoTables().isEmpty()) {
            throw new BusinessException(403, "禁止执行 SELECT INTO 写入操作");
        }
        if (plain.getForClause() != null || plain.getForMode() != null) {
            throw new BusinessException(403, "只读分析禁止使用 FOR UPDATE / FOR SHARE 行锁子句");
        }

        if (plain.getSelectItems() != null) {
            for (SelectItem<?> item : plain.getSelectItems()) {
                if (item != null && item.getExpression() != null) {
                    inspectExpression(item.getExpression(), dialect);
                }
            }
        }
        inspectFromItem(plain.getFromItem(), dialect);
        if (plain.getJoins() != null) {
            for (Join join : plain.getJoins()) {
                if (join == null) continue;
                inspectFromItem(join.getFromItem(), dialect);
                if (join.getOnExpressions() != null) {
                    for (Expression on : join.getOnExpressions()) {
                        inspectExpression(on, dialect);
                    }
                }
            }
        }
        inspectExpression(plain.getWhere(), dialect);
        inspectExpression(plain.getHaving(), dialect);
        inspectExpression(plain.getQualify(), dialect);
        if (plain.getGroupBy() != null && plain.getGroupBy().getGroupByExpressionList() != null) {
            inspectExpression(plain.getGroupBy().getGroupByExpressionList(), dialect);
        }
        if (plain.getOrderByElements() != null) {
            for (OrderByElement orderBy : plain.getOrderByElements()) {
                if (orderBy != null) {
                    inspectExpression(orderBy.getExpression(), dialect);
                }
            }
        }
    }

    private void inspectFromItem(FromItem fromItem, String dialect) {
        if (fromItem == null) return;
        if (fromItem instanceof ParenthesedSelect sub) {
            inspectSelect(sub.getSelect(), dialect);
        } else if (fromItem instanceof LateralSubSelect lateral) {
            inspectSelect(lateral.getSelect(), dialect);
        } else if (fromItem instanceof TableFunction tf) {
            if (tf.getFunction() != null) {
                checkFunctionName(tf.getFunction(), dialect);
                if (tf.getFunction().getParameters() != null) {
                    inspectExpression(tf.getFunction().getParameters(), dialect);
                }
            }
        } else if (fromItem instanceof ParenthesedFromItem paren) {
            inspectFromItem(paren.getFromItem(), dialect);
            if (paren.getJoins() != null) {
                for (Join j : paren.getJoins()) {
                    if (j != null) inspectFromItem(j.getFromItem(), dialect);
                }
            }
        }
    }

    private void inspectExpression(Expression expr, String dialect) {
        if (expr == null) return;
        expr.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Function function, S context) {
                checkFunctionName(function, dialect);
                return super.visit(function, context);
            }

            @Override
            public <S> Void visit(ParenthesedSelect selectBody, S context) {
                inspectSelect(selectBody.getSelect(), dialect);
                return null;
            }
        });
    }

    private void checkFunctionName(Function function, String dialect) {
        if (function == null || function.getName() == null) return;
        String rawName = function.getName().trim().toLowerCase(Locale.ROOT)
                .replace("\"", "")
                .replace("`", "")
                .replaceAll("\\s+", "");
        int dot = rawName.lastIndexOf('.');
        String simple = dot >= 0 ? rawName.substring(dot + 1) : rawName;

        if (FORBIDDEN_FUNCTIONS.contains(simple)) {
            throw new BusinessException(403, "只读 SQL 安全策略禁止调用函数: " + simple);
        }
        for (String prefix : FORBIDDEN_FUNCTION_PREFIXES) {
            if (simple.startsWith(prefix)) {
                throw new BusinessException(403, "只读 SQL 安全策略禁止调用函数: " + simple);
            }
        }

        if ("mysql".equals(dialect) || "generic".equals(dialect)) {
            if (MYSQL_FORBIDDEN_FUNCTIONS.contains(simple)) {
                throw new BusinessException(403, "MySQL 只读安全策略禁止调用函数: " + simple);
            }
        }

        if ("oracle".equals(dialect) || "dameng".equals(dialect) || "generic".equals(dialect)) {
            if (ORACLE_DAMENG_FORBIDDEN_FUNCTIONS.contains(simple)) {
                throw new BusinessException(403, "Oracle/达梦只读安全策略禁止调用函数: " + simple);
            }
            for (String prefix : ORACLE_DAMENG_FORBIDDEN_PREFIXES) {
                if (rawName.startsWith(prefix) || rawName.contains("." + prefix)) {
                    throw new BusinessException(403, "Oracle/达梦只读安全策略禁止调用系统包函数: " + rawName);
                }
            }
        }
    }

    private static String normalizeDialect(String dialect) {
        if (dialect == null || dialect.isBlank()) return "generic";
        String lower = dialect.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("mysql") || lower.contains("mariadb")) return "mysql";
        if (lower.contains("oracle")) return "oracle";
        if (lower.contains("dameng") || lower.equals("dm") || lower.equals("dm8")) return "dameng";
        if (lower.contains("trino") || lower.contains("iceberg")) return "trino";
        if (lower.contains("post")) return "postgis";
        return lower;
    }

    /**
     * 去除单引号字符串字面量内容，避免对子句做词法拦截时误伤普通文本常量。
     */
    private static String stripQuotedLiterals(String sql) {
        StringBuilder sb = new StringBuilder(sql.length());
        boolean inSingle = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                if (inSingle && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    i++;
                } else {
                    inSingle = !inSingle;
                }
                sb.append(' ');
            } else {
                sb.append(inSingle ? ' ' : c);
            }
        }
        return sb.toString();
    }

    private static boolean matchesSensitiveKeyword(String name) {
        if (name == null || name.isBlank()) return false;
        String norm = name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").trim();
        for (String kw : SENSITIVE_COLUMN_KEYWORDS) {
            if (norm.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeIdent(String raw) {
        if (raw == null) return "";
        return raw.replace("\"", "").trim().toLowerCase(Locale.ROOT);
    }

    private static String stripSingleTrailingSemicolon(String sql) {
        if (sql.endsWith(";")) {
            return sql.substring(0, sql.length() - 1).trim();
        }
        return sql;
    }

    private static String safeCause(Exception e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) return e.getClass().getSimpleName();
        String singleLine = msg.replace('\n', ' ').replace('\r', ' ').trim();
        return singleLine.length() > 240 ? singleLine.substring(0, 240) + "..." : singleLine;
    }
}
