package com.datacollect.workspace;

import java.util.List;
import java.util.Map;

/**
 * 工作空间对象变更事件（替代已退役的 OntologyObjectChangedEvent）。
 */
public record WorkspaceObjectChangedEvent(
        Long workspaceId,
        Long objectTypeId,
        Long instanceId,
        String pkValue,
        String changeType,
        Map<String, Object> beforeProps,
        Map<String, Object> afterProps,
        List<String> tags
) {}
