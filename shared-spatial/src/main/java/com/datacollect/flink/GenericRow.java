package com.datacollect.flink;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通用 Flink 行记录载体，支持任意字段组合与 WKB 字节数组列。
 */
public class GenericRow implements Serializable {
    private static final long serialVersionUID = 1L;
    private LinkedHashMap<String, Object> fields;

    public GenericRow() {
        this.fields = new LinkedHashMap<>();
    }

    public GenericRow(Map<String, Object> initial) {
        this.fields = new LinkedHashMap<>(initial);
    }

    public LinkedHashMap<String, Object> getFields() {
        return fields;
    }

    public void setFields(LinkedHashMap<String, Object> fields) {
        this.fields = fields;
    }

    public GenericRow put(String key, Object value) {
        this.fields.put(key, value);
        return this;
    }

    public Object get(String key) {
        return this.fields.get(key);
    }
}
