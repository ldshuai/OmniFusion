-- V22: 补齐 P01/P06 迁移遗留约束、GIS JSON 嵌入式旧 ID 改写与 AI 辅助索引（严禁修改 V1-V21 历史脚本）

-- 1. 解除 automate_rule.ontology_id 的 NOT NULL 约束，确保新建规则仅依赖 workspace_id
ALTER TABLE automate_rule ALTER COLUMN ontology_id DROP NOT NULL;
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_automate_rule_ws_not_null') THEN
        ALTER TABLE automate_rule ADD CONSTRAINT chk_automate_rule_ws_not_null CHECK (workspace_id IS NOT NULL) NOT VALID;
    END IF;
END $$;

-- Only V17 legacy rows have an ontology reference. Preserve arbitrary style keys and array order.
UPDATE gis_alert_event e
SET target_ids_json = (
    SELECT jsonb_agg(COALESCE(to_jsonb(m.new_id), a.elem) ORDER BY a.ord)
    FROM jsonb_array_elements(e.target_ids_json) WITH ORDINALITY AS a(elem,ord)
    LEFT JOIN ws_legacy_key_map m ON m.entity_kind='OBJECT_INSTANCE'
        AND m.old_id::text = (a.elem #>> '{}')
)
WHERE e.ontology_id IS NOT NULL AND jsonb_typeof(e.target_ids_json)='array'
  AND e.target_ids_json <> '[]'::jsonb;

-- Refuse ambiguous legacy style mappings instead of silently overwriting a key.
DO $$
BEGIN
  IF EXISTS (
    SELECT s.id FROM gis_scenario s
    CROSS JOIN LATERAL jsonb_object_keys(CASE WHEN jsonb_typeof(s.entity_styles_json)='object'
        THEN s.entity_styles_json ELSE '{}'::jsonb END) k(key)
    LEFT JOIN ws_legacy_key_map m ON m.entity_kind='OBJECT_TYPE' AND m.old_id::text=k.key
    WHERE s.ontology_id IS NOT NULL
    GROUP BY s.id, COALESCE(m.new_id::text,k.key) HAVING count(*)>1
  ) THEN RAISE EXCEPTION 'Conflicting legacy GIS style IDs'; END IF;
END $$;
UPDATE gis_scenario s SET entity_styles_json = (
    SELECT jsonb_object_agg(COALESCE(m.new_id::text, kv.key), kv.value)
    FROM jsonb_each(s.entity_styles_json) kv
    LEFT JOIN ws_legacy_key_map m ON m.entity_kind='OBJECT_TYPE' AND m.old_id::text=kv.key
)
WHERE s.ontology_id IS NOT NULL AND jsonb_typeof(s.entity_styles_json)='object'
  AND s.entity_styles_json <> '{}'::jsonb;

-- 3. 补齐 bi_dataset 历史 source_kind='ONTOLOGY' 归口与 workspace_id 回填
UPDATE bi_dataset
SET source_kind = 'WORKSPACE'
WHERE UPPER(source_kind) = 'ONTOLOGY';

-- 4. 补齐 AI 附件过期清理索引与操作账本 step_id 查询索引
CREATE INDEX IF NOT EXISTS idx_ai_attach_expires ON ai_attachment (expires_at);
CREATE INDEX IF NOT EXISTS idx_ai_op_step_id ON ai_operation (step_id);
