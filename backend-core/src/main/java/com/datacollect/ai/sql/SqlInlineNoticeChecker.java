package com.datacollect.ai.sql;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 零额外轮次的 SQL 执行内联静态自检：
 * 不阻断执行，仅在发现高风险统计口径/空间单位/除零隐患时向 notices 追加清晰提醒。
 */
public final class SqlInlineNoticeChecker {

    private static final Pattern DIVISION_OP = Pattern.compile("(?<![/*])/(?![/*])");
    private static final Pattern SAFE_DIV_GUARD = Pattern.compile("\\b(?:NULLIF|CASE)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern POSTGIS_MEASURE_FN = Pattern.compile(
            "\\bST_(?:Area|Distance|DWithin|Length|Perimeter)\\s*\\(",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern POSTGIS_GEOGRAPHY_OR_TRANSFORM = Pattern.compile(
            "::\\s*geography\\b|\\bgeography\\s*\\(|\\bST_Transform\\s*\\(",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern IDENT_TOKEN = Pattern.compile("\\b([a-zA-Z_][a-zA-Z0-9_]*)\\b");
    private static final Set<String> SQL_STOP_WORDS = Set.of(
            "and", "or", "not", "is", "null", "true", "false", "in", "like", "ilike", "between", "where"
    );

    private SqlInlineNoticeChecker() {}

    public static List<String> collectNotices(
            String validatedSql,
            String dialect,
            Map<String, String> defaultFiltersByTable
    ) {
        if (validatedSql == null || validatedSql.isBlank()) {
            return List.of();
        }
        String stripped = stripQuotedAndComments(validatedSql);
        String lower = stripped.toLowerCase(Locale.ROOT);
        List<String> notices = new ArrayList<>();

        // 1. 除法缺少 NULLIF / CASE 防除零提醒
        if (DIVISION_OP.matcher(stripped).find() && !SAFE_DIV_GUARD.matcher(stripped).find()) {
            notices.add("自检提醒：SQL 包含除法运算但未检测到 NULLIF / CASE 保护，若分母可能为 0 建议改用 NULLIF(分母, 0)。");
        }

        // 2. PostGIS 面积/距离函数未显式转 geography 或 ST_Transform 提醒
        if ("postgis".equalsIgnoreCase(dialect)
                && POSTGIS_MEASURE_FN.matcher(stripped).find()
                && !POSTGIS_GEOGRAPHY_OR_TRANSFORM.matcher(stripped).find()) {
            notices.add("自检提醒：检测到 PostGIS 面积/距离计算函数但未见 ::geography 或 ST_Transform；若空间列为 SRID=4326（经纬度），请确认结果单位避免把“度”误作“米”。");
        }

        // 3. 语义层表级默认口径过滤条件未体现提醒
        if (defaultFiltersByTable != null && !defaultFiltersByTable.isEmpty()) {
            int whereIdx = lower.indexOf("where");
            String whereTail = whereIdx >= 0 ? lower.substring(whereIdx) : "";
            for (Map.Entry<String, String> e : defaultFiltersByTable.entrySet()) {
                String table = e.getKey();
                String filter = e.getValue();
                if (filter == null || filter.isBlank()) continue;
                List<String> keyCols = extractFilterIdentifiers(filter);
                boolean mentioned = !whereTail.isEmpty() && !keyCols.isEmpty()
                        && keyCols.stream().anyMatch(whereTail::contains);
                if (!mentioned) {
                    notices.add("口径提醒：表 " + table + " 在资产目录配置了默认有效数据过滤（" + filter + "），本次查询未在 WHERE 中体现，请核对统计口径。");
                }
            }
        }

        return notices;
    }

    private static List<String> extractFilterIdentifiers(String filter) {
        String stripped = stripQuotedAndComments(filter);
        Matcher m = IDENT_TOKEN.matcher(stripped);
        List<String> ids = new ArrayList<>();
        while (m.find()) {
            String tok = m.group(1).toLowerCase(Locale.ROOT);
            if (!SQL_STOP_WORDS.contains(tok) && tok.length() >= 2) {
                ids.add(tok);
            }
        }
        return ids;
    }

    private static String stripQuotedAndComments(String sql) {
        String noBlock = sql.replaceAll("/\\*[\\s\\S]*?\\*/", " ");
        String noLine = noBlock.replaceAll("--[^\\r\\n]*", " ");
        StringBuilder sb = new StringBuilder(noLine.length());
        boolean inSingle = false;
        for (int i = 0; i < noLine.length(); i++) {
            char c = noLine.charAt(i);
            if (c == '\'') {
                if (inSingle && i + 1 < noLine.length() && noLine.charAt(i + 1) == '\'') {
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
}
