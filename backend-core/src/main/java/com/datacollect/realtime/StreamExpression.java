package com.datacollect.realtime;

import com.datacollect.common.BusinessException;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Map;
import java.util.function.Function;

/** 实时计算列只读取当前记录的数值字段，不执行脚本。 */
final class StreamExpression {
    private final String text;
    private int pos;

    private StreamExpression(String text) { this.text = text; }

    interface Formula extends Function<Map<String,Object>,BigDecimal> {}

    static Formula compile(String text) {
        var parser = new StreamExpression(text);
        Formula result = parser.sum();
        if (parser.next() != 0) throw parser.invalid();
        return result;
    }

    private char next() {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
        return pos == text.length() ? 0 : text.charAt(pos);
    }

    private Formula sum() {
        Formula value = product();
        while (next() == '+' || next() == '-') {
            char op = text.charAt(pos++);
            Formula left = value, right = product();
            value = row -> op == '+' ? left.apply(row).add(right.apply(row)) : left.apply(row).subtract(right.apply(row));
        }
        return value;
    }

    private Formula product() {
        Formula value = atom();
        while (next() == '*' || next() == '/' || next() == '%') {
            char op = text.charAt(pos++);
            Formula left = value, right = atom();
            value = row -> {
                var a = left.apply(row);
                var b = right.apply(row);
                if (op == '*') return a.multiply(b);
                if (b.signum() == 0) throw new BusinessException("计算列除数不能为 0");
                return op == '/' ? a.divide(b, MathContext.DECIMAL128) : a.remainder(b);
            };
        }
        return value;
    }

    private Formula atom() {
        char ch = next();
        if (ch == '(') {
            pos++;
            Formula nested = sum();
            if (next() != ')') throw invalid();
            pos++;
            return nested;
        }
        if (ch == '-' || ch == '+') {
            pos++;
            Formula operand = atom();
            return ch == '-' ? row -> operand.apply(row).negate() : operand;
        }
        int start = pos;
        if (Character.isDigit(ch) || ch == '.') {
            while (pos < text.length() && (Character.isDigit(text.charAt(pos)) || text.charAt(pos) == '.')) pos++;
            try {
                var value = new BigDecimal(text.substring(start,pos));
                return row -> value;
            } catch (NumberFormatException e) { throw invalid(); }
        }
        if (!Character.isJavaIdentifierStart(ch)) throw invalid();
        while (pos < text.length() && (Character.isJavaIdentifierPart(text.charAt(pos)) || text.charAt(pos) == '.')) pos++;
        String path = text.substring(start,pos);
        if (path.endsWith(".") || path.contains("..")) throw invalid();
        return row -> {
            Object value = StreamTransformProcessor.resolvePath(row,path);
            if (value == null) throw new BusinessException("计算列缺少数值字段 " + path);
            try { return new BigDecimal(value.toString().trim()); }
            catch (NumberFormatException e) { throw new BusinessException("字段 " + path + " 不是数值"); }
        };
    }

    private BusinessException invalid() {
        return new BusinessException("计算列表达式第 " + (pos+1) + " 位有误，请使用数值、字段名、括号和算术运算符");
    }
}
