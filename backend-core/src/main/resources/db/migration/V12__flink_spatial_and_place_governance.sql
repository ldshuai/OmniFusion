-- V12__flink_spatial_and_place_governance.sql
-- S1: 扩展真实任务执行表、新增地名统一分类规则维表、质检隔离表、填报/爬虫增量表、DWD标准表与DWS蓝绿双槽发布结构

CREATE EXTENSION IF NOT EXISTS postgis;

-- 1. ETL 流水线表与真实任务执行日志表扩展 (平台实际运行实例表为 task_instance 与 task_node_log)
ALTER TABLE etl_pipeline
    ADD COLUMN IF NOT EXISTS engine_mode VARCHAR(16) NOT NULL DEFAULT 'AUTO';

ALTER TABLE task_instance
    ADD COLUMN IF NOT EXISTS engine_used     VARCHAR(16) DEFAULT 'LOCAL',
    ADD COLUMN IF NOT EXISTS flink_job_id    VARCHAR(64),
    ADD COLUMN IF NOT EXISTS reconcile_json  JSONB NOT NULL DEFAULT '{}'::jsonb;

ALTER TABLE task_node_log
    ADD COLUMN IF NOT EXISTS quarantined_rows BIGINT NOT NULL DEFAULT 0;

CREATE UNIQUE INDEX IF NOT EXISTS uk_task_node_log_inst_node ON task_node_log (instance_id, node_id);

-- 2. 地名统一分类维表 (13 大类 + 标准细类，承载 GeoNames 679 条映射)
CREATE TABLE IF NOT EXISTS dim_place_category_v2 (
    source_scheme       VARCHAR(16)  NOT NULL,
    raw_code            VARCHAR(64)  NOT NULL,
    category_group      VARCHAR(64)  NOT NULL,
    category_code       VARCHAR(64)  NOT NULL,
    category_name       VARCHAR(64)  NOT NULL,
    default_status      VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier        SMALLINT     NOT NULL DEFAULT 6 CHECK (display_tier BETWEEN 1 AND 6),
    extra_role          VARCHAR(64),
    match_max_dist_m    DOUBLE PRECISION NOT NULL DEFAULT 500.0,
    PRIMARY KEY (source_scheme, raw_code)
);

-- 3. OSM 标签分类优先级规则维表
CREATE TABLE IF NOT EXISTS dim_osm_tag_rule_v2 (
    rule_id             SERIAL PRIMARY KEY,
    priority            INT          NOT NULL,
    tag_key_1           VARCHAR(64)  NOT NULL,
    tag_val_1           VARCHAR(64)  NOT NULL,
    tag_key_2           VARCHAR(64),
    tag_val_2           VARCHAR(64),
    category_group      VARCHAR(64)  NOT NULL,
    category_code       VARCHAR(64)  NOT NULL,
    category_name       VARCHAR(64)  NOT NULL,
    default_status      VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier        SMALLINT     NOT NULL DEFAULT 6 CHECK (display_tier BETWEEN 1 AND 6),
    match_max_dist_m    DOUBLE PRECISION NOT NULL DEFAULT 500.0
);

-- 4. 质检门禁异常隔离表 (联动 1.4 表单填报认领纠偏)
CREATE TABLE IF NOT EXISTS dq_place_quarantine (
    id                  BIGSERIAL PRIMARY KEY,
    run_instance_id     BIGINT,
    source_type         VARCHAR(32)  NOT NULL,
    source_id           VARCHAR(128),
    record_locator      VARCHAR(255),
    raw_name            TEXT,
    error_codes         VARCHAR(255) NOT NULL,
    raw_payload         JSONB        NOT NULL DEFAULT '{}'::jsonb,
    remediation_status  VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_dq_place_quarantine_status ON dq_place_quarantine (remediation_status, source_type);

-- 5. 人工填报补录与纠偏审核落地表 (1.4 数据填报目标表) + 爬虫增量落地表 (1.3 爬虫目标表)
CREATE TABLE IF NOT EXISTS ods_place_manual (
    id                   BIGSERIAL PRIMARY KEY,
    source_id            VARCHAR(128) UNIQUE NOT NULL,
    origin_quarantine_id BIGINT,
    name_zh              VARCHAR(512) NOT NULL,
    primary_name         VARCHAR(512) NOT NULL,
    aliases              JSONB        NOT NULL DEFAULT '[]'::jsonb,
    category_group       VARCHAR(64)  NOT NULL,
    category_code        VARCHAR(64)  NOT NULL,
    category_name        VARCHAR(64)  NOT NULL,
    object_status        VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier         SMALLINT     NOT NULL DEFAULT 6,
    lon                  DOUBLE PRECISION NOT NULL,
    lat                  DOUBLE PRECISION NOT NULL,
    properties           JSONB        NOT NULL DEFAULT '{}'::jsonb,
    audit_status         VARCHAR(16)  NOT NULL DEFAULT 'APPROVED',
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS ods_place_spider_delta (
    id                  BIGSERIAL PRIMARY KEY,
    source_type         VARCHAR(32)  NOT NULL DEFAULT 'geonames',
    source_id           VARCHAR(128) NOT NULL,
    action_type         VARCHAR(16)  NOT NULL DEFAULT 'UPSERT',
    raw_payload         JSONB        NOT NULL,
    fetched_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    processed           BOOLEAN      NOT NULL DEFAULT FALSE
);

-- 6. DWD 统一标准地名表 (保留各来源独立身份，同行存储原生几何与保拓扑抽稀几何)
CREATE TABLE IF NOT EXISTS dwd_place_standard (
    std_id              UUID         PRIMARY KEY,
    source_type         VARCHAR(32)  NOT NULL,
    source_id           VARCHAR(128) NOT NULL,
    name_zh             VARCHAR(512),
    primary_name        VARCHAR(512) NOT NULL,
    display_name        VARCHAR(512) NOT NULL,
    aliases             JSONB        NOT NULL DEFAULT '[]'::jsonb,
    category_group      VARCHAR(64)  NOT NULL,
    category_code       VARCHAR(64)  NOT NULL,
    category_name       VARCHAR(64)  NOT NULL,
    object_status       VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier        SMALLINT     NOT NULL CHECK (display_tier BETWEEN 1 AND 6),
    geom_kind           VARCHAR(16)  NOT NULL CHECK (geom_kind IN ('point', 'line', 'area')),
    match_max_dist_m    DOUBLE PRECISION NOT NULL DEFAULT 500.0,
    country_code        VARCHAR(8),
    admin1_code         VARCHAR(32),
    admin2_code         VARCHAR(64),
    population          BIGINT,
    elevation           INT,
    raw_category        VARCHAR(128),
    record_locator      VARCHAR(255),
    extra_attributes    JSONB        NOT NULL DEFAULT '{}'::jsonb,
    geom                geometry(Geometry, 4326) NOT NULL,
    geom_simplified     geometry(Geometry, 4326) NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    UNIQUE (source_type, source_id)
);
CREATE INDEX IF NOT EXISTS idx_dwd_place_source_cat ON dwd_place_standard (source_type, category_group, object_status);
CREATE INDEX IF NOT EXISTS idx_dwd_place_geom_simp  ON dwd_place_standard USING GIST (geom_simplified);

-- 7. DWS 蓝绿双物理槽表与跨库统一发布状态指针
CREATE TABLE IF NOT EXISTS dws_place_publication_state (
    singleton_id        SMALLINT     PRIMARY KEY DEFAULT 1 CHECK (singleton_id = 1),
    publish_version     BIGINT       NOT NULL DEFAULT 0,
    active_slot         CHAR(1)      NOT NULL DEFAULT 'A' CHECK (active_slot IN ('A', 'B')),
    active_es_index     VARCHAR(128) NOT NULL DEFAULT '',
    dwd_source_count    BIGINT       NOT NULL DEFAULT 0,
    cross_link_count    BIGINT       NOT NULL DEFAULT 0,
    fused_total_count   BIGINT       NOT NULL DEFAULT 0,
    published_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
INSERT INTO dws_place_publication_state (singleton_id, publish_version, active_slot, active_es_index)
VALUES (1, 0, 'A', '') ON CONFLICT (singleton_id) DO NOTHING;

CREATE TABLE IF NOT EXISTS dws_place_cross_link_slot_a (
    link_id             UUID         PRIMARY KEY,
    osm_std_id          UUID         NOT NULL UNIQUE REFERENCES dwd_place_standard(std_id) ON DELETE CASCADE,
    geonames_std_id     UUID         NOT NULL UNIQUE REFERENCES dwd_place_standard(std_id) ON DELETE CASCADE,
    osm_source_id       VARCHAR(128) NOT NULL,
    geonames_source_id  VARCHAR(128) NOT NULL,
    category_group      VARCHAR(64)  NOT NULL,
    matched_name        VARCHAR(512) NOT NULL,
    distance_meters     DOUBLE PRECISION NOT NULL,
    match_score         DOUBLE PRECISION NOT NULL,
    linked_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE TABLE IF NOT EXISTS dws_place_cross_link_slot_b (LIKE dws_place_cross_link_slot_a INCLUDING ALL);

CREATE TABLE IF NOT EXISTS dws_place_fused_slot_a (
    id                  UUID         PRIMARY KEY,
    display_name        VARCHAR(512) NOT NULL,
    name_zh             VARCHAR(512),
    primary_name        VARCHAR(512) NOT NULL,
    aliases             JSONB        NOT NULL DEFAULT '[]'::jsonb,
    category_group      VARCHAR(64)  NOT NULL,
    category_code       VARCHAR(64)  NOT NULL,
    category_name       VARCHAR(64)  NOT NULL,
    object_status       VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier        SMALLINT     NOT NULL CHECK (display_tier BETWEEN 1 AND 6),
    source_mode         VARCHAR(16)  NOT NULL CHECK (source_mode IN ('fused', 'geonames', 'osm', 'manual')),
    is_fused            BOOLEAN      NOT NULL DEFAULT FALSE,
    geom_kind           VARCHAR(16)  NOT NULL CHECK (geom_kind IN ('point', 'line', 'area')),
    country_code        VARCHAR(8),
    admin1_code         VARCHAR(32),
    admin2_code         VARCHAR(64),
    population          BIGINT,
    elevation           INT,
    bbox_min_lon        DOUBLE PRECISION NOT NULL,
    bbox_min_lat        DOUBLE PRECISION NOT NULL,
    bbox_max_lon        DOUBLE PRECISION NOT NULL,
    bbox_max_lat        DOUBLE PRECISION NOT NULL,
    linked_sources      JSONB        NOT NULL DEFAULT '{}'::jsonb,
    geom                geometry(Geometry, 4326) NOT NULL,
    geom_simplified     geometry(Geometry, 4326) NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_dws_fused_a_geom_simp   ON dws_place_fused_slot_a USING GIST (geom_simplified);
CREATE INDEX IF NOT EXISTS idx_dws_fused_a_tier_status ON dws_place_fused_slot_a (object_status, display_tier, source_mode);

CREATE TABLE IF NOT EXISTS dws_place_fused_slot_b (LIKE dws_place_fused_slot_a INCLUDING ALL);

CREATE OR REPLACE VIEW v_dws_place_cross_link AS SELECT * FROM dws_place_cross_link_slot_a;
CREATE OR REPLACE VIEW v_dws_place_fused      AS SELECT * FROM dws_place_fused_slot_a;
