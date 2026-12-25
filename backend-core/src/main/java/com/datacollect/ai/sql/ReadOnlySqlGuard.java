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
            inspectSelect(select);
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
            inspectSelect(innerSelect);
            return normalized;
        }

        throw new BusinessException(403, "安全策略仅允许只读 SELECT / WITH / EXPLAIN 查询，已拦截: " + stmt.getClass().getSimpleName());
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

    private void inspectSelect(Select select) {
        if (select == null) return;
        if (select.getWithItemsList() != null) {
            for (WithItem withItem : select.getWithItemsList()) {
                if (withItem != null && withItem.getSelect() != null) {
                    inspectSelect(withItem.getSelect());
                }
            }
        }
        if (select instanceof PlainSelect plain) {
            inspectPlainSelect(plain);
        } else if (select instanceof SetOperationList setOp) {
            if (setOp.getSelects() != null) {
                for (Select sub : setOp.getSelects()) {
                    inspectSelect(sub);
                }
            }
        } else if (select instanceof ParenthesedSelect paren) {
            inspectSelect(paren.getSelect());
        } else if (select instanceof Values) {
            // VALUES (...) 只读字面量表，检查内部表达式
            Values values = (Values) select;
            if (values.getExpressions() != null) {
                inspectExpression(values.getExpressions());
            }
        } else {
            throw new BusinessException(403, "不支持的 SELECT 语法节点: " + select.getClass().getSimpleName());
        }
    }

    private void inspectPlainSelect(PlainSelect plain) {
        if (plain.getIntoTables() != null && !plain.getIntoTables().isEmpty()) {
            throw new BusinessException(403, "禁止执行 SELECT INTO 写入操作");
        }
        if (plain.getForClause() != null || plain.getForMode() != null) {
            throw new BusinessException(403, "只读分析禁止使用 FOR UPDATE / FOR SHARE 行锁子句");
        }

        if (plain.getSelectItems() != null) {
            for (SelectItem<?> item : plain.getSelectItems()) {
                if (item != null && item.getExpression() != null) {
                    inspectExpression(item.getExpression());
                }
            }
        }
        inspectFromItem(plain.getFromItem());
        if (plain.getJoins() != null) {
            for (Join join : plain.getJoins()) {
                if (join == null) continue;
                inspectFromItem(join.getFromItem());
                if (join.getOnExpressions() != null) {
                    for (Expression on : join.getOnExpressions()) {
                        inspectExpression(on);
                    }
                }
            }
        }
        inspectExpression(plain.getWhere());
        inspectExpression(plain.getHaving());
        inspectExpression(plain.getQualify());
        if (plain.getGroupBy() != null && plain.getGroupBy().getGroupByExpressionList() != null) {
            inspectExpression(plain.getGroupBy().getGroupByExpressionList());
        }
        if (plain.getOrderByElements() != null) {
            for (OrderByElement orderBy : plain.getOrderByElements()) {
                if (orderBy != null) {
                    inspectExpression(orderBy.getExpression());
                }
            }
        }
    }

    private void inspectFromItem(FromItem fromItem) {
        if (fromItem == null) return;
        if (fromItem instanceof ParenthesedSelect sub) {
            inspectSelect(sub.getSelect());
        } else if (fromItem instanceof LateralSubSelect lateral) {
            inspectSelect(lateral.getSelect());
        } else if (fromItem instanceof TableFunction tf) {
            if (tf.getFunction() != null) {
                checkFunctionName(tf.getFunction());
                if (tf.getFunction().getParameters() != null) {
                    inspectExpression(tf.getFunction().getParameters());
                }
            }
        } else if (fromItem instanceof ParenthesedFromItem paren) {
            inspectFromItem(paren.getFromItem());
            if (paren.getJoins() != null) {
                for (Join j : paren.getJoins()) {
                    if (j != null) inspectFromItem(j.getFromItem());
                }
            }
        }
    }

    private void inspectExpression(Expression expr) {
        if (expr == null) return;
        expr.accept(new ExpressionVisitorAdapter<Void>() {
            @Override
            public <S> Void visit(Function function, S context) {
                checkFunctionName(function);
                return super.visit(function, context);
            }

            @Override
            public <S> Void visit(ParenthesedSelect selectBody, S context) {
                inspectSelect(selectBody.getSelect());
                return null;
            }
        });
    }

    private void checkFunctionName(Function function) {
        if (function == null || function.getName() == null) return;
        String rawName = function.getName().trim().toLowerCase(Locale.ROOT);
        // 去掉 schema 前缀（如 pg_catalog.pg_read_file -> pg_read_file）
        int dot = rawName.lastIndexOf('.');
        String simple = dot >= 0 ? rawName.substring(dot + 1) : rawName;
        simple = simple.replace("\"", "").trim();

        if (FORBIDDEN_FUNCTIONS.contains(simple)) {
            throw new BusinessException(403, "只读 SQL 安全策略禁止调用函数: " + simple);
        }
        for (String prefix : FORBIDDEN_FUNCTION_PREFIXES) {
            if (simple.startsWith(prefix)) {
                throw new BusinessException(403, "只读 SQL 安全策略禁止调用函数: " + simple);
            }
        }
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
