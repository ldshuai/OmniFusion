package com.datacollect.ontology;

import java.util.List;
import java.util.Map;

/**
 * 本体对象数据变更事件（实时监控与自动化触发的核心事件总线载荷）。
 */
public record OntologyObjectChangedEvent(
        Long ontologyId,
        Long objectTypeId,
        Long instanceId,
        String pkValue,
        String changeType, // CREATED, UPDATED, DELETED
        Map<String, Object> beforeProps,
        Map<String, Object> afterProps,
        List<String> tags,
        String changeSource // MAPPING, ACTION, MANUAL, OSDK, MCP
) {}
