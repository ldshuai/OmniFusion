package com.datacollect.scheduler;

/**
 * 任务运行实例到达终态（SUCCESS / FAILED / CANCELED）时发布的领域事件。
 */
public record TaskInstanceTerminalEvent(
        Long instanceId,
        String taskType,
        Long taskId,
        String taskName,
        String status,
        long inputRows,
        long outputRows,
        String errorMessage,
        Long ownerId
) {
    public boolean isSuccess() {
        return "SUCCESS".equalsIgnoreCase(status) || "SUCCEEDED".equalsIgnoreCase(status);
    }
}
