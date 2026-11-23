CREATE EXTENSION IF NOT EXISTS postgis;

-- ==================== 1. 扩展二期本体表支持三维空间属性 ====================
ALTER TABLE ont_object_type
    ADD COLUMN IF NOT EXISTS geo_config_json JSONB NOT NULL DEFAULT '{}';

ALTER TABLE ont_object_instance
    ADD COLUMN IF NOT EXISTS geom GEOMETRY(PointZ, 4326);

CREATE INDEX IF NOT EXISTS idx_ont_obj_geom ON ont_object_instance USING GIST (geom);

-- ==================== 2. 目标时序轨迹表 (3.3 目标时空分析) ====================
CREATE TABLE IF NOT EXISTS ont_object_track (
    id             BIGSERIAL PRIMARY KEY,
    ontology_id    BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    instance_id    BIGINT NOT NULL REFERENCES ont_object_instance(id) ON DELETE CASCADE,
    object_type_id BIGINT NOT NULL REFERENCES ont_object_type(id) ON DELETE CASCADE,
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
CREATE INDEX IF NOT EXISTS idx_track_inst_time ON ont_object_track(instance_id, recorded_at ASC);
CREATE INDEX IF NOT EXISTS idx_track_ont_time ON ont_object_track(ontology_id, recorded_at ASC);
CREATE INDEX IF NOT EXISTS idx_track_geom ON ont_object_track USING GIST (geom);

-- ==================== 3. 多层级树形标签库 (3.5 & 2.8 共享) ====================
CREATE TABLE IF NOT EXISTS ont_tag_tree (
    id          BIGSERIAL PRIMARY KEY,
    ontology_id BIGINT REFERENCES ont_ontology(id) ON DELETE CASCADE,
    parent_id   BIGINT REFERENCES ont_tag_tree(id) ON DELETE CASCADE,
    name        VARCHAR(64) NOT NULL,
    full_path   VARCHAR(255) NOT NULL,
    color       VARCHAR(32) DEFAULT '#0F4C81',
    sort_order  INT DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_tag_tree_ont ON ont_tag_tree(ontology_id, parent_id);

-- ==================== 4. 辅助分析：自定义标绘与关注目标分组 (3.7) ====================
CREATE TABLE IF NOT EXISTS gis_drawing (
    id           BIGSERIAL PRIMARY KEY,
    ontology_id  BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    name         VARCHAR(128) NOT NULL,
    drawing_kind VARCHAR(24) NOT NULL,
    shape_type   VARCHAR(24) NOT NULL,
    geojson      JSONB NOT NULL,
    geom         GEOMETRY(Geometry, 4326),
    style_json   JSONB NOT NULL DEFAULT '{"color":"#0F4C81","fillOpacity":0.22,"width":2}',
    description  TEXT,
    created_by   BIGINT,
    created_at   TIMESTAMPTZ DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_gis_drawing_geom ON gis_drawing USING GIST (geom);

CREATE TABLE IF NOT EXISTS gis_watch_group (
    id                BIGSERIAL PRIMARY KEY,
    ontology_id       BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    name              VARCHAR(128) NOT NULL,
    color             VARCHAR(32) DEFAULT '#0D9488',
    instance_ids_json JSONB NOT NULL DEFAULT '[]',
    created_by        BIGINT,
    created_at        TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 5. 告警事件模型与告警事件表 (3.6) ====================
CREATE TABLE IF NOT EXISTS gis_alert_model (
    id             BIGSERIAL PRIMARY KEY,
    ontology_id    BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    name           VARCHAR(128) NOT NULL,
    category       VARCHAR(32) NOT NULL,
    severity       VARCHAR(16) NOT NULL DEFAULT 'HIGH',
    object_type_id BIGINT REFERENCES ont_object_type(id) ON DELETE SET NULL,
    drawing_id     BIGINT REFERENCES gis_drawing(id) ON DELETE SET NULL,
    flow_json      JSONB NOT NULL DEFAULT '{}',
    filter_json    JSONB NOT NULL DEFAULT '{}',
    rule_cfg_json  JSONB NOT NULL DEFAULT '{}',
    enabled        BOOLEAN DEFAULT TRUE,
    created_by     BIGINT,
    created_at     TIMESTAMPTZ DEFAULT NOW(),
    updated_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS gis_alert_event (
    id              BIGSERIAL PRIMARY KEY,
    ontology_id     BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    model_id        BIGINT REFERENCES gis_alert_model(id) ON DELETE SET NULL,
    model_name      VARCHAR(128) NOT NULL,
    category        VARCHAR(32) NOT NULL,
    severity        VARCHAR(16) NOT NULL DEFAULT 'HIGH',
    title           VARCHAR(255) NOT NULL,
    detail          TEXT,
    target_ids_json JSONB NOT NULL DEFAULT '[]',
    target_pks_json JSONB NOT NULL DEFAULT '[]',
    lng             DOUBLE PRECISION,
    lat             DOUBLE PRECISION,
    altitude        DOUBLE PRECISION DEFAULT 0,
    status          VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_gis_alert_ont_time ON gis_alert_event(ontology_id, occurred_at DESC);

-- ==================== 6. 自定义专题情势表 (3.8) ====================
CREATE TABLE IF NOT EXISTS gis_scenario (
    id                 BIGSERIAL PRIMARY KEY,
    ontology_id        BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    name               VARCHAR(128) NOT NULL,
    description        TEXT,
    keywords           VARCHAR(255) DEFAULT '',
    time_start         TIMESTAMPTZ,
    time_end           TIMESTAMPTZ,
    camera_json        JSONB NOT NULL DEFAULT '{}',
    filter_json        JSONB NOT NULL DEFAULT '{}',
    entity_styles_json JSONB NOT NULL DEFAULT '{}',
    drawing_ids_json   JSONB NOT NULL DEFAULT '[]',
    created_by         BIGINT,
    created_at         TIMESTAMPTZ DEFAULT NOW(),
    updated_at         TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 7. 三期 RBAC 权限种子 ====================
INSERT INTO sys_permission (module, action, code) VALUES
('GIS3D', 'CREATE', 'gis3d:create'),
('GIS3D', 'READ', 'gis3d:read'),
('GIS3D', 'UPDATE', 'gis3d:update'),
('GIS3D', 'DELETE', 'gis3d:delete'),
('GIS3D', 'EXECUTE', 'gis3d:execute')
ON CONFLICT (code) DO NOTHING;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r CROSS JOIN sys_permission p
WHERE r.code = 'ADMIN' AND p.module = 'GIS3D'
ON CONFLICT DO NOTHING;
