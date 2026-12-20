-- P01 迁移核对脚本（只读对账，严禁修改业务数据）
-- 用于在克隆库执行 V16/V17/V21/V22 升级后、放行 V18 清理前逐项核对计数、地理范围与零孤儿引用。

-- 1. 核心工作空间对象与轨迹计数对账
SELECT 'workspace' AS entity,
       (SELECT COUNT(*) FROM ont_ontology) AS legacy_count,
       (SELECT COUNT(*) FROM ws_workspace) AS new_count
UNION ALL
SELECT 'object_type',
       (SELECT COUNT(*) FROM ont_object_type),
       (SELECT COUNT(*) FROM ws_object_type)
UNION ALL
SELECT 'object_instance',
       (SELECT COUNT(*) FROM ont_object_instance),
       (SELECT COUNT(*) FROM ws_object_instance)
UNION ALL
SELECT 'object_track',
       (SELECT COUNT(*) FROM ont_object_track),
       (SELECT COUNT(*) FROM ws_object_track)
UNION ALL
SELECT 'tag_tree',
       (SELECT COUNT(*) FROM ont_tag_tree),
       (SELECT COUNT(*) FROM ws_tag_tree);

-- 2. 轨迹时间范围与地理包络对账
SELECT 'legacy_track' AS src, MIN(recorded_at) AS min_ts, MAX(recorded_at) AS max_ts,
       MIN(lng) AS min_lon, MAX(lng) AS max_lon, MIN(lat) AS min_lat, MAX(lat) AS max_lat
FROM ont_object_track
UNION ALL
SELECT 'ws_track', MIN(recorded_at), MAX(recorded_at),
       MIN(lng), MAX(lng), MIN(lat), MAX(lat)
FROM ws_object_track;

-- 3. 悬空引用检查（任何一项 > 0 必须阻止发布 V18）
SELECT 'automate_rule_missing_ws' AS check_name, COUNT(*) AS orphan_count
FROM automate_rule WHERE workspace_id IS NULL
UNION ALL
SELECT 'bi_dataset_legacy_kind', COUNT(*)
FROM bi_dataset WHERE UPPER(source_kind) = 'ONTOLOGY'
UNION ALL
SELECT 'gis_drawing_missing_ws', COUNT(*) FROM gis_drawing WHERE workspace_id IS NULL
UNION ALL
SELECT 'gis_watch_group_missing_ws', COUNT(*) FROM gis_watch_group WHERE workspace_id IS NULL
UNION ALL
SELECT 'gis_alert_model_missing_ws', COUNT(*) FROM gis_alert_model WHERE workspace_id IS NULL
UNION ALL
SELECT 'gis_alert_event_missing_ws', COUNT(*) FROM gis_alert_event WHERE workspace_id IS NULL
UNION ALL
SELECT 'gis_scenario_missing_ws', COUNT(*) FROM gis_scenario WHERE workspace_id IS NULL;

-- Only numeric style keys reference object types. Ordinary style names are metadata.
SELECT 'gis_scenario_missing_type', COUNT(*) FROM gis_scenario s
CROSS JOIN LATERAL jsonb_object_keys(CASE WHEN jsonb_typeof(s.entity_styles_json)='object'
 THEN s.entity_styles_json ELSE '{}'::jsonb END) k(key)
WHERE k.key ~ '^[0-9]+$' AND NOT EXISTS
(SELECT 1 FROM ws_object_type t WHERE t.id::text=k.key AND t.workspace_id=s.workspace_id)
UNION ALL
SELECT 'gis_alert_event_missing_target', COUNT(*) FROM gis_alert_event e
CROSS JOIN LATERAL jsonb_array_elements_text(CASE WHEN jsonb_typeof(e.target_ids_json)='array'
 THEN e.target_ids_json ELSE '[]'::jsonb END) a(val)
WHERE NOT EXISTS (SELECT 1 FROM ws_object_instance o WHERE o.id::text=a.val AND o.workspace_id=e.workspace_id);
