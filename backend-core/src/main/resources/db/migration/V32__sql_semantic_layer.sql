-- Step 3: Lightweight semantic layer built directly on data_resource / data_resource_column
-- Strictly stored in OmniFusion MetaDB (control plane); zero intrusion into target business databases.

ALTER TABLE data_resource
    ADD COLUMN IF NOT EXISTS schema_name    VARCHAR(128) NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS default_filter TEXT NOT NULL DEFAULT '';

UPDATE data_resource r
SET schema_name = 'public'
FROM ds_datasource ds
WHERE r.datasource_id = ds.id
  AND UPPER(ds.ds_type) IN ('POSTGRESQL', 'POSTGIS')
  AND r.schema_name = '';

CREATE INDEX IF NOT EXISTS idx_data_resource_ds_schema_tbl
    ON data_resource (datasource_id, schema_name, table_name);

ALTER TABLE data_resource_column
    ADD COLUMN IF NOT EXISTS synonyms          TEXT[] NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS value_source_type VARCHAR(16) NOT NULL DEFAULT 'NONE',
    ADD COLUMN IF NOT EXISTS enum_values       JSONB;

CREATE TABLE IF NOT EXISTS data_resource_relation (
    id                   BIGSERIAL PRIMARY KEY,
    datasource_id        BIGINT NOT NULL,
    source_resource_id   BIGINT NOT NULL REFERENCES data_resource(id) ON DELETE CASCADE,
    source_column        VARCHAR(128) NOT NULL,
    target_resource_id   BIGINT NOT NULL REFERENCES data_resource(id) ON DELETE CASCADE,
    target_column        VARCHAR(128) NOT NULL,
    target_label_column  VARCHAR(128),
    join_type            VARCHAR(16) NOT NULL DEFAULT 'LEFT',
    cardinality          VARCHAR(16) NOT NULL DEFAULT 'N:1',
    source_type          VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
    description          TEXT NOT NULL DEFAULT '',
    enabled              BOOLEAN NOT NULL DEFAULT TRUE,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (source_resource_id, source_column, target_resource_id, target_column)
);

CREATE INDEX IF NOT EXISTS idx_res_rel_ds ON data_resource_relation (datasource_id) WHERE enabled;
CREATE INDEX IF NOT EXISTS idx_res_rel_src ON data_resource_relation (source_resource_id) WHERE enabled;
CREATE INDEX IF NOT EXISTS idx_res_rel_tgt ON data_resource_relation (target_resource_id) WHERE enabled;

CREATE TABLE IF NOT EXISTS data_semantic_metric (
    id                    BIGSERIAL PRIMARY KEY,
    datasource_id         BIGINT,
    metric_name           VARCHAR(128) NOT NULL,
    aliases               TEXT[] NOT NULL DEFAULT '{}',
    domain_category       VARCHAR(64) NOT NULL DEFAULT '',
    formula_sql           TEXT NOT NULL,
    filter_condition      TEXT NOT NULL DEFAULT '',
    related_resource_ids  BIGINT[] NOT NULL DEFAULT '{}',
    unit                  VARCHAR(32) NOT NULL DEFAULT '',
    description           TEXT NOT NULL DEFAULT '',
    enabled               BOOLEAN NOT NULL DEFAULT TRUE,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_sem_metric_res
    ON data_semantic_metric USING GIN (related_resource_ids) WHERE enabled;
