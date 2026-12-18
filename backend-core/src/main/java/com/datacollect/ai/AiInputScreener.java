package com.datacollect.ai;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 本地请求筛查与敏感内容检测器。
 * 拒绝疑似行记录、原始日志、凭据、连接串、附件及合成敏感标记，引导用户从页面选择对象引用。
 */
@Component
public class AiInputScreener {

    public static final String SAFE_GUIDANCE =
            "输入包含疑似凭据、连接串、原始日志、数据行记录或附件，已被安全策略拦截；请在页面中选择对象引用后重试。";

    public record ScreeningResult(boolean allowed, String reasonCode, String safeMessage) {
        public static ScreeningResult ok() {
            return new ScreeningResult(true, null, null);
        }

        public static ScreeningResult reject(String reasonCode) {
            return new ScreeningResult(false, reasonCode, SAFE_GUIDANCE);
        }
    }

    private record Rule(String code, Pattern pattern) {}

    private static final List<Rule> SENSITIVE_RULES = List.of(
            new Rule("SYNTHETIC_SECRET_MARKER",
                    Pattern.compile("(?i)(?:OMNI_TEST_SECRET|SYNTHETIC_SECRET|CANARY_SECRET|SECRET_MARKER_[A-Z0-9_-]+)")),
            new Rule("PRIVATE_KEY",
                    Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")),
            new Rule("CONNECTION_STRING",
                    Pattern.compile("(?i)\\b(?:jdbc:(?:postgresql|mysql|oracle|sqlserver)|postgres(?:ql)?|mysql|mongodb(?:\\+srv)?|redis|amqp)://[^\\s'\"<>]+")),
            new Rule("CREDENTIAL_PATTERN",
                    Pattern.compile("(?i)(?:\\bBearer\\s+[A-Za-z0-9._-]{16,}|\\bsk-[A-Za-z0-9]{16,}|\\b(?:api[_-]?key|access[_-]?token|secret[_-]?key|password|passwd|db_pass)\\s*[:=]\\s*['\"]?[^\\s'\",;]{6,})")),
            new Rule("INTERNAL_TOKEN_REF",
                    Pattern.compile("(?i)\\b(?:X-AI-Service-Token|X-Internal-Token|OMNI_AI_API_KEY|OMNI_AI_SERVICE_SECRET|DC_INTERNAL_TOKEN|DC_JWT_SECRET|DC_SM4_KEY)\\b")),
            new Rule("ATTACHMENT_DATA_URI",
                    Pattern.compile("(?i)data:[a-z0-9.+-]+/[a-z0-9.+-]+;base64,[A-Za-z0-9+/=]{16,}")),
            new Rule("RAW_STACK_TRACE",
                    Pattern.compile("(?:Traceback \\(most recent call last\\):|\\n\\s+at\\s+(?:com\\.datacollect|org\\.springframework|java\\.sql)\\.)"))
    );

    private static final Pattern LOG_LINE_PATTERN = Pattern.compile(
            "^\\s*\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}.*\\b(ERROR|WARN|INFO|DEBUG|TRACE|Exception)\\b.*$"
    );

    private static final Pattern CSV_ROW_PATTERN = Pattern.compile("^[^,\\t\\n]+(,[^,\\t\\n]+){3,}$");
    private static final Pattern TSV_ROW_PATTERN = Pattern.compile("^[^\\t\\n]+(\\t[^\\t\\n]+){3,}$");

    public ScreeningResult screenRequest(String question, List<String> history, List<?> attachments) {
        if (attachments != null && !attachments.isEmpty()) {
            return ScreeningResult.reject("ATTACHMENT_FORBIDDEN");
        }
        if (question == null || question.isBlank()) {
            return ScreeningResult.reject("EMPTY_QUESTION");
        }
        ScreeningResult qRes = screenText(question);
        if (!qRes.allowed()) {
            return qRes;
        }
        if (history != null) {
            for (String turn : history) {
                ScreeningResult hRes = screenText(turn);
                if (!hRes.allowed()) {
                    return ScreeningResult.reject("HISTORY_" + hRes.reasonCode());
                }
            }
        }
        return ScreeningResult.ok();
    }

    public ScreeningResult screenText(String text) {
        if (text == null || text.isEmpty()) {
            return ScreeningResult.ok();
        }
        for (Rule rule : SENSITIVE_RULES) {
            if (rule.pattern().matcher(text).find()) {
                return ScreeningResult.reject(rule.code());
            }
        }
        String[] lines = text.split("\\R");
        if (lines.length >= 3) {
            int logLines = 0;
            int tabularLines = 0;
            for (String line : lines) {
                if (LOG_LINE_PATTERN.matcher(line).matches()) {
                    logLines++;
                }
                if (CSV_ROW_PATTERN.matcher(line).matches() || TSV_ROW_PATTERN.matcher(line).matches()) {
                    tabularLines++;
                }
            }
            if (logLines >= 2) {
                return ScreeningResult.reject("RAW_LOG_BLOCK");
            }
            if (tabularLines >= 4) {
                return ScreeningResult.reject("RAW_ROW_RECORDS");
            }
        }
        return ScreeningResult.ok();
    }

    public ScreeningResult screenStructuredValue(Object value) {
        if (value == null) {
            return ScreeningResult.ok();
        }
        if (value instanceof String str) {
            return screenText(str);
        }
        if (value instanceof Collection<?> col) {
            for (Object item : col) {
                ScreeningResult res = screenStructuredValue(item);
                if (!res.allowed()) {
                    return res;
                }
            }
            return ScreeningResult.ok();
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                ScreeningResult keyRes = screenStructuredValue(entry.getKey());
                if (!keyRes.allowed()) {
                    return keyRes;
                }
                ScreeningResult valRes = screenStructuredValue(entry.getValue());
                if (!valRes.allowed()) {
                    return valRes;
                }
            }
            return ScreeningResult.ok();
        }
        return screenText(String.valueOf(value));
    }
}
