package com.datacollect.flink.sql;

import org.apache.flink.table.functions.ScalarFunction;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.regex.Pattern;

public final class BatchFunctions {
    private BatchFunctions() {}

    public static class RegexCount extends ScalarFunction {
        public Long eval(String text, String pattern) {
            return text == null ? null : Pattern.compile(pattern).matcher(text).results().count();
        }
    }

    public static class SplitPart extends ScalarFunction {
        public String eval(String text, String delimiter, Integer index) {
            if (text == null) return null;
            String[] parts = text.split(Pattern.quote(delimiter), -1);
            int i = index < 0 ? parts.length + index : index - 1;
            return i < 0 || i >= parts.length ? "" : parts[i];
        }
    }

    public static class DateDiff extends ScalarFunction {
        public Long eval(String unit, LocalDateTime start, LocalDateTime end) {
            if (start == null || end == null) return null;
            // DATE_DIFF counts calendar boundaries, not complete elapsed intervals.
            ChronoUnit size = ChronoUnit.valueOf(unit.toUpperCase(Locale.ROOT) + "S");
            return size.between(start.truncatedTo(size), end.truncatedTo(size));
        }
    }

    public static class Epoch extends ScalarFunction {
        public Double eval(LocalDateTime value) {
            return value == null ? null : value.toEpochSecond(ZoneOffset.UTC) + value.getNano() / 1e9;
        }
    }

    public static class RadixEncode extends ScalarFunction {
        public String eval(String value, Integer radix) {
            if (value == null) return null;
            return Long.toString(new java.math.BigDecimal(value.trim()).toBigInteger().longValueExact(), radix)
                    .toUpperCase(Locale.ROOT);
        }
    }

    public static class RadixDecode extends ScalarFunction {
        public Long eval(String value, Integer radix) {
            return value == null ? null : Long.parseLong(value.trim(), radix);
        }
    }
}
