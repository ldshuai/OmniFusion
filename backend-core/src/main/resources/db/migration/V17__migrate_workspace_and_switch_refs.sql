-- V17: 幂等迁移保留数据至 ws_* 表，记录对照关系，切换业务引用列与 JSON 内嵌 ID。
-- 本脚本不删除任何旧 ont_* 表；退役删除须经备份、对账与回归核验后在 V18 独立发布。

-- 1. 迁移工作空间
DO $$
DECLARE
    rec RECORD;
    v_new_id BIGINT;
BEGIN
    IF to_regclass('public.ont_ontology') IS NOT NULL THEN
        FOR rec IN SELECT * FROM ont_ontology ORDER BY id LOOP
            SELECT new_id INTO v_new_id FROM ws_legacy_key_map
            WHERE entity_kind = 'WORKSPACE' AND old_id = rec.id;
            IF v_new_id IS NULL THEN
                INSERT INTO ws_workspace (code, name, description, version, created_by, created_at, updated_at)
                VALUES (rec.code, rec.name, rec.description, COALESCE(rec.version, 1), rec.created_by,
                        COALESCE(rec.created_at, NOW()), COALESCE(rec.updated_at, NOW()))
                ON CONFLICT (code) DO UPDATE SET name = EXCLUDED.name
                RETURNING id INTO v_new_id;

                INSERT INTO ws_legacy_key_map (entity_kind, old_id, new_id)
                VALUES ('WORKSPACE', rec.id, v_new_id)
                ON CONFLICT DO NOTHING;
            END IF;
        END LOOP;
    END IF;
END $$;

-- 2. 迁移对象类型
DO $$
DECLARE
    rec RECORD;
    v_ws_id BIGINT;
    v_new_id BIGINT;
BEGIN
    IF to_regclass('public.ont_object_type') IS NOT NULL THEN
        FOR rec IN SELECT * FROM ont_object_type ORDER BY id LOOP
            SELECT new_id INTO v_ws_id FROM ws_legacy_key_map
            WHERE entity_kind = 'WORKSPACE' AND old_id = rec.ontology_id;
            IF v_ws_id IS NULL THEN CONTINUE; END IF;

            SELECT new_id INTO v_new_id FROM ws_legacy_key_map
            WHERE entity_kind = 'OBJECT_TYPE' AND old_id = rec.id;
            IF v_new_id IS NULL THEN
                INSERT INTO ws_object_type (
                    workspace_id, api_name, display_name, category, icon, color,
                    pk_property, title_property, time_property, properties_json, geo_config_json,
                    created_at, updated_at
                ) VALUES (
                    v_ws_id, rec.api_name, rec.display_name, COALESCE(rec.category, 'ENTITY'),
                    COALESCE(rec.icon, 'cube'), COALESCE(rec.color, '#0F4C81'),
                    rec.pk_property, rec.title_property, rec.time_property,
                    COALESCE(rec.properties_json, '[]'::jsonb), COALESCE(rec.geo_config_json, '{}'::jsonb),
                    COALESCE(rec.created_at, NOW()), COALESCE(rec.updated_at, NOW())
                )
                ON CONFLICT (workspace_id, api_name) DO UPDATE SET display_name = EXCLUDED.display_name
                RETURNING id INTO v_new_id;

                INSERT INTO ws_legacy_key_map (entity_kind, old_id, new_id)
                VALUES ('OBJECT_TYPE', rec.id, v_new_id)
                ON CONFLICT DO NOTHING;
            END IF;
        END LOOP;
    END IF;
END $$;

-- 3. 迁移空间对象实例
DO $$
DECLARE
    rec RECORD;
    v_ws_id BIGINT;
    v_ot_id BIGINT;
    v_new_id BIGINT;
BEGIN
    IF to_regclass('public.ont_object_instance') IS NOT NULL THEN
        FOR rec IN SELECT * FROM ont_object_instance ORDER BY id LOOP
            SELECT new_id INTO v_ws_id FROM ws_legacy_key_map
            WHERE entity_kind = 'WORKSPACE' AND old_id = rec.ontology_id;
            SELECT new_id INTO v_ot_id FROM ws_legacy_key_map
            WHERE entity_kind = 'OBJECT_TYPE' AND old_id = rec.object_type_id;
            IF v_ws_id IS NULL OR v_ot_id IS NULL THEN CONTINUE; END IF;

            SELECT new_id INTO v_new_id FROM ws_legacy_key_map
            WHERE entity_kind = 'OBJECT_INSTANCE' AND old_id = rec.id;
            IF v_new_id IS NULL THEN
                INSERT INTO ws_object_instance (
                    workspace_id, object_type_id, pk_value, title, props_json, tags_json,
                    event_time, file_id, geom, search_text, created_at, updated_at
                ) VALUES (
                    v_ws_id, v_ot_id, rec.pk_value, rec.title,
                    COALESCE(rec.props_json, '{}'::jsonb), COALESCE(rec.tags_json, '[]'::jsonb),
                    rec.event_time, rec.file_id, rec.geom, COALESCE(rec.search_text, ''),
                    COALESCE(rec.created_at, NOW()), COALESCE(rec.updated_at, NOW())
                )
                ON CONFLICT (workspace_id, object_type_id, pk_value) DO UPDATE SET title = EXCLUDED.title
                RETURNING id INTO v_new_id;

                INSERT INTO ws_legacy_key_map (entity_kind, old_id, new_id)
                VALUES ('OBJECT_INSTANCE', rec.id, v_new_id)
                ON CONFLICT DO NOTHING;
            END IF;
        END LOOP;
    END IF;
END $$;

-- 4. 迁移轨迹点
DO $$
DECLARE
    rec RECORD;
    v_ws_id BIGINT;
    v_inst_id BIGINT;
    v_ot_id BIGINT;
BEGIN
    IF to_regclass('public.ont_object_track') IS NOT NULL THEN
        FOR rec IN SELECT * FROM ont_object_track ORDER BY id LOOP
            IF EXISTS (SELECT 1 FROM ws_legacy_key_map WHERE entity_kind = 'TRACK' AND old_id = rec.id) THEN
                CONTINUE;
            END IF;
            SELECT new_id INTO v_ws_id FROM ws_legacy_key_map WHERE entity_kind = 'WORKSPACE' AND old_id = rec.ontology_id;
            SELECT new_id INTO v_inst_id FROM ws_legacy_key_map WHERE entity_kind = 'OBJECT_INSTANCE' AND old_id = rec.instance_id;
            SELECT new_id INTO v_ot_id FROM ws_legacy_key_map WHERE entity_kind = 'OBJECT_TYPE' AND old_id = rec.object_type_id;
            IF v_ws_id IS NULL OR v_inst_id IS NULL OR v_ot_id IS NULL THEN CONTINUE; END IF;

            WITH ins AS (
                INSERT INTO ws_object_track (
                    workspace_id, instance_id, object_type_id, pk_value, lng, lat,
                    altitude, speed, heading, geom, extra_json, recorded_at
                ) VALUES (
                    v_ws_id, v_inst_id, v_ot_id, rec.pk_value, rec.lng, rec.lat,
                    rec.altitude, rec.speed, rec.heading, rec.geom,
                    COALESCE(rec.extra_json, '{}'::jsonb), rec.recorded_at
                ) RETURNING id
            )
            INSERT INTO ws_legacy_key_map (entity_kind, old_id, new_id)
            SELECT 'TRACK', rec.id, ins.id FROM ins
            ON CONFLICT DO NOTHING;
        END LOOP;
    END IF;
END $$;

-- 5. 迁移树形标签（按层级两次更新 parent_id）
DO $$
DECLARE
    rec RECORD;
    v_ws_id BIGINT;
    v_new_id BIGINT;
    v_parent_id BIGINT;
BEGIN
    IF to_regclass('public.ont_tag_tree') IS NOT NULL THEN
        FOR rec IN SELECT * FROM ont_tag_tree ORDER BY id LOOP
            IF EXISTS (SELECT 1 FROM ws_legacy_key_map WHERE entity_kind = 'TAG' AND old_id = rec.id) THEN
                CONTINUE;
            END IF;
            v_ws_id := NULL;
            IF rec.ontology_id IS NOT NULL THEN
                SELECT new_id INTO v_ws_id FROM ws_legacy_key_map WHERE entity_kind = 'WORKSPACE' AND old_id = rec.ontology_id;
            END IF;
            INSERT INTO ws_tag_tree (workspace_id, parent_id, name, full_path, color, sort_order)
            VALUES (v_ws_id, NULL, rec.name, rec.full_path, COALESCE(rec.color, '#0F4C81'), COALESCE(rec.sort_order, 0))
            RETURNING id INTO v_new_id;

            INSERT INTO ws_legacy_key_map (entity_kind, old_id, new_id)
            VALUES ('TAG', rec.id, v_new_id)
            ON CONFLICT DO NOTHING;
        END LOOP;

        FOR rec IN SELECT id, parent_id FROM ont_tag_tree WHERE parent_id IS NOT NULL LOOP
            SELECT new_id INTO v_new_id FROM ws_legacy_key_map WHERE entity_kind = 'TAG' AND old_id = rec.id;
            SELECT new_id INTO v_parent_id FROM ws_legacy_key_map WHERE entity_kind = 'TAG' AND old_id = rec.parent_id;
            IF v_new_id IS NOT NULL AND v_parent_id IS NOT NULL THEN
                UPDATE ws_tag_tree SET parent_id = v_parent_id WHERE id = v_new_id;
            END IF;
        END LOOP;
    END IF;
END $$;

-- 6. 切换 automate_rule / bi_dataset / gis_* 的新关联列
UPDATE automate_rule r
SET workspace_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'WORKSPACE' AND m.old_id = r.ontology_id AND r.workspace_id IS NULL;

UPDATE automate_rule r
SET ws_object_type_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'OBJECT_TYPE' AND m.old_id = r.object_type_id AND r.ws_object_type_id IS NULL;

UPDATE bi_dataset b
SET workspace_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'WORKSPACE' AND m.old_id = b.ontology_id AND b.workspace_id IS NULL;

UPDATE bi_dataset b
SET ws_object_type_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'OBJECT_TYPE' AND m.old_id = b.object_type_id AND b.ws_object_type_id IS NULL;

UPDATE bi_dataset SET source_kind = 'WORKSPACE' WHERE UPPER(source_kind) = 'ONTOLOGY';

UPDATE gis_drawing g
SET workspace_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'WORKSPACE' AND m.old_id = g.ontology_id AND g.workspace_id IS NULL;

UPDATE gis_watch_group g
SET workspace_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'WORKSPACE' AND m.old_id = g.ontology_id AND g.workspace_id IS NULL;

-- 替换 gis_watch_group.instance_ids_json 中的旧实例 ID
UPDATE gis_watch_group g
SET instance_ids_json = COALESCE((
    SELECT jsonb_agg(m.new_id)
    FROM jsonb_array_elements_text(g.instance_ids_json) AS elem(val)
    JOIN ws_legacy_key_map m ON m.entity_kind = 'OBJECT_INSTANCE' AND m.old_id = elem.val::bigint
), '[]'::jsonb)
WHERE jsonb_typeof(g.instance_ids_json) = 'array'
  AND jsonb_array_length(g.instance_ids_json) > 0
  AND EXISTS (
      SELECT 1 FROM jsonb_array_elements_text(g.instance_ids_json) AS elem(val)
      JOIN ws_legacy_key_map m ON m.entity_kind = 'OBJECT_INSTANCE' AND m.old_id = elem.val::bigint
  );

UPDATE gis_alert_model g
SET workspace_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'WORKSPACE' AND m.old_id = g.ontology_id AND g.workspace_id IS NULL;

UPDATE gis_alert_model g
SET ws_object_type_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'OBJECT_TYPE' AND m.old_id = g.object_type_id AND g.ws_object_type_id IS NULL;

UPDATE gis_alert_event g
SET workspace_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'WORKSPACE' AND m.old_id = g.ontology_id AND g.workspace_id IS NULL;

UPDATE gis_scenario g
SET workspace_id = m.new_id
FROM ws_legacy_key_map m
WHERE m.entity_kind = 'WORKSPACE' AND m.old_id = g.ontology_id AND g.workspace_id IS NULL;
