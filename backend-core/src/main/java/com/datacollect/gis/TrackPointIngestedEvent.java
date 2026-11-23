package com.datacollect.gis;

import java.time.Instant;
import java.util.Map;

/**
 * 轨迹点实时写入事件（用于驱动 3.6 时空告警引擎与 WebSocket 实时推送）。
 */
public record TrackPointIngestedEvent(
        Long ontologyId,
        Long instanceId,
        Long objectTypeId,
        String pkValue,
        Double prevLng,
        Double prevLat,
        double lng,
        double lat,
        double altitude,
        double speed,
        double heading,
        Instant recordedAt,
        Map<String, Object> props
) {}
