package com.datacollect.common;

public record Result<T>(int code, String message, T data, long timestamp) {
    public static <T> Result<T> ok(T data) {
        return new Result<>(0, "ok", data, System.currentTimeMillis());
    }

    public static Result<Void> ok() {
        return new Result<>(0, "ok", null, System.currentTimeMillis());
    }

    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null, System.currentTimeMillis());
    }
}
