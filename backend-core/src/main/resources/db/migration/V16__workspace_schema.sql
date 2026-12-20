-- V16: 独立工作空间、空间对象、轨迹、标签树及旧键对照表
-- 按 P01 / 数据库设计附录追加，不修改 V1-V15 任何历史脚本。

CREATE TABLE IF NOT EXISTS ws_workspace (
    id          BIGSERIAL PRIMARY KEY,
    code        VARCHAR(64) UNIQUE NOT NULL,
    name        VARCHAR(128) NOT NULL,
    description TEXT,
    version     INT NOT NULL DEFAULT 1,
    created_by  BIGINT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS ws_object_type (
    id              BIGSERIAL PRIMARY KEY,
    workspace_id    BIGINT NOT NULL REFERENCES ws_workspace(id) ON DELETE CASCADE,
    api_name        VARCHAR(64) NOT NULL,
    display_name    VARCHAR(128) NOT NULL,
    category        VARCHAR(32) NOT NULL DEFAULT 'ENTITY',
    icon            VARCHAR(64) DEFAULT 'cube',
    color           VARCHAR(32) DEFAULT '#0F4C81',
    pk_property     VARCHAR(64) NOT NULL,
    title_property  VARCHAR(64) NOT NULL,
    time_property   VARCHAR(64),
    properties_json JSONB NOT NULL DEFAULT '[]',
    geo_config_json JSONB NOT NULL DEFAULT '{}',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (workspace_id, api_name)
);

CREATE TABLE IF NOT EXISTS ws_object_instance (
    id             BIGSERIAL PRIMARY KEY,
    workspace_id   BIGINT NOT NULL REFERENCES ws_workspace(id) ON DELETE CASCADE,
    object_type_id BIGINT NOT NULL REFERENCES ws_object_type(id) ON DELETE CASCADE,
    pk_value       VARCHAR(255) NOT NULL,
    title          VARCHAR(255),
    props_json     JSONB NOT NULL DEFAULT '{}',
    tags_json      JSONB NOT NULL DEFAULT '[]',
    event_time     TIMESTAMPTZ,
    file_id        BIGINT,
    geom           GEOMETRY(PointZ, 4326),
    search_text    TEXT DEFAULT '',
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (workspace_id, object_type_id, pk_value)
);
CREATE INDEX IF NOT EXISTS idx_ws_obj_space ON ws_object_instance(workspace_id, object_type_id);
CREATE INDEX IF NOT EXISTS idx_ws_obj_props_gin ON ws_object_instance USING GIN (props_json);
CREATE INDEX IF NOT EXISTS idx_ws_obj_geom ON ws_object_instance USING GIST (geom);

CREATE TABLE IF NOT EXISTS ws_object_track (
    id             BIGSERIAL PRIMARY KEY,
    workspace_id   BIGINT NOT NULL REFERENCES ws_workspace(id) ON DELETE CASCADE,
    instance_id    BIGINT NOT NULL REFERENCES ws_object_instance(id) ON DELETE CASCADE,
    object_type_id BIGINT NOT NULL REFERENCES ws_object_type(id) ON DELETE CASCADE,
    pk_value       VARCHAR(255) NOT NULL,
    lng            DOUBLE PRECISION NOT NULL,
    lat            DOUBLE PRECISION NOT NULL,
    altitude       DOUBLE PRECISION DEFAULT 0,
    speed          DOUBLE PRECISION DEFAULT 0,
    heading        DOUBLE PRECISION DEFAULT 0,
    geom           GEOMETRY(PointZ, 4326),
    extra_json     JSONB DEFAULT '{}',
    recorded_at    TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ws_track_inst_time ON ws_object_track(instance_id, recorded_at ASC);
CREATE INDEX IF NOT EXISTS idx_ws_track_ws_time ON ws_object_track(workspace_id, recorded_at ASC);
CREATE INDEX IF NOT EXISTS idx_ws_track_geom ON ws_object_track USING GIST (geom);

CREATE TABLE IF NOT EXISTS ws_tag_tree (
    id           BIGSERIAL PRIMARY KEY,
    workspace_id BIGINT REFERENCES ws_workspace(id) ON DELETE CASCADE,
    parent_id    BIGINT REFERENCES ws_tag_tree(id) ON DELETE CASCADE,
    name         VARCHAR(64) NOT NULL,
    full_path    VARCHAR(255) NOT NULL,
    color        VARCHAR(32) DEFAULT '#0F4C81',
    sort_order   INT DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_ws_tag_tree_ws ON ws_tag_tree(workspace_id, parent_id);

-- 旧键与新键对照表（设置唯一约束，确保幂等迁移与对账可溯源）
CREATE TABLE IF NOT EXISTS ws_legacy_key_map (
    id          BIGSERIAL PRIMARY KEY,
    entity_kind VARCHAR(32) NOT NULL,
    old_id      BIGINT NOT NULL,
    new_id      BIGINT NOT NULL,
    migrated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (entity_kind, old_id),
    UNIQUE (entity_kind, new_id)
);

-- 为现有保留表追加 workspace_id / ws_object_type_id 过渡列（保留原列至 V18 核验后再退役）
ALTER TABLE automate_rule
    ADD COLUMN IF NOT EXISTS workspace_id BIGINT REFERENCES ws_workspace(id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS ws_object_type_id BIGINT REFERENCES ws_object_type(id) ON DELETE SET NULL;

ALTER TABLE bi_dataset
    ADD COLUMN IF NOT EXISTS workspace_id BIGINT REFERENCES ws_workspace(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS ws_object_type_id BIGINT REFERENCES ws_object_type(id) ON DELETE SET NULL;

ALTER TABLE gis_drawing
    ADD COLUMN IF NOT EXISTS workspace_id BIGINT REFERENCES ws_workspace(id) ON DELETE CASCADE;

ALTER TABLE gis_watch_group
    ADD COLUMN IF NOT EXISTS workspace_id BIGINT REFERENCES ws_workspace(id) ON DELETE CASCADE;

ALTER TABLE gis_alert_model
    ADD COLUMN IF NOT EXISTS workspace_id BIGINT REFERENCES ws_workspace(id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS ws_object_type_id BIGINT REFERENCES ws_object_type(id) ON DELETE SET NULL;

ALTER TABLE gis_alert_event
    ADD COLUMN IF NOT EXISTS workspace_id BIGINT REFERENCES ws_workspace(id) ON DELETE CASCADE;

ALTER TABLE gis_scenario
    ADD COLUMN IF NOT EXISTS workspace_id BIGINT REFERENCES ws_workspace(id) ON DELETE CASCADE;
