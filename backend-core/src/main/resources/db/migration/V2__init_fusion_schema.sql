CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- ==================== 2.1 动态本体建模 (独立数据空间) ====================
CREATE TABLE IF NOT EXISTS ont_ontology (
    id          BIGSERIAL PRIMARY KEY,
    code        VARCHAR(64) UNIQUE NOT NULL,
    name        VARCHAR(128) NOT NULL,
    description TEXT,
    layout_json JSONB DEFAULT '{}',
    version     INT DEFAULT 1,
    created_by  BIGINT,
    created_at  TIMESTAMPTZ DEFAULT NOW(),
    updated_at  TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS ont_group (
    id          BIGSERIAL PRIMARY KEY,
    ontology_id BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    name        VARCHAR(64) NOT NULL,
    sort_order  INT DEFAULT 0
);

CREATE TABLE IF NOT EXISTS ont_shared_property (
    id           BIGSERIAL PRIMARY KEY,
    ontology_id  BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    api_name     VARCHAR(64) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    data_type    VARCHAR(32) NOT NULL,
    description  TEXT,
    UNIQUE (ontology_id, api_name)
);

CREATE TABLE IF NOT EXISTS ont_object_type (
    id              BIGSERIAL PRIMARY KEY,
    ontology_id     BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    group_id        BIGINT REFERENCES ont_group(id) ON DELETE SET NULL,
    api_name        VARCHAR(64) NOT NULL,
    display_name    VARCHAR(128) NOT NULL,
    category        VARCHAR(32) NOT NULL DEFAULT 'ENTITY',
    icon            VARCHAR(64) DEFAULT 'cube',
    color           VARCHAR(32) DEFAULT '#0F4C81',
    pk_property     VARCHAR(64) NOT NULL,
    title_property  VARCHAR(64) NOT NULL,
    time_property   VARCHAR(64),
    properties_json JSONB NOT NULL DEFAULT '[]',
    cond_icons_json JSONB NOT NULL DEFAULT '[]',
    created_at      TIMESTAMPTZ DEFAULT NOW(),
    updated_at      TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (ontology_id, api_name)
);

CREATE TABLE IF NOT EXISTS ont_object_mirror (
    id              BIGSERIAL PRIMARY KEY,
    ontology_id     BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    object_type_id  BIGINT NOT NULL REFERENCES ont_object_type(id) ON DELETE CASCADE,
    target_group_id BIGINT NOT NULL REFERENCES ont_group(id) ON DELETE CASCADE,
    alias_name      VARCHAR(128)
);

CREATE TABLE IF NOT EXISTS ont_link_type (
    id              BIGSERIAL PRIMARY KEY,
    ontology_id     BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    api_name        VARCHAR(64) NOT NULL,
    display_name    VARCHAR(128) NOT NULL,
    source_type_id  BIGINT NOT NULL REFERENCES ont_object_type(id) ON DELETE CASCADE,
    target_type_id  BIGINT NOT NULL REFERENCES ont_object_type(id) ON DELETE CASCADE,
    direction       VARCHAR(16) NOT NULL DEFAULT 'DIRECTED',
    pk_property     VARCHAR(64) DEFAULT 'link_id',
    properties_json JSONB NOT NULL DEFAULT '[]',
    created_at      TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (ontology_id, api_name)
);

-- ==================== 独立数据空间：对象与关系实例 ====================
CREATE TABLE IF NOT EXISTS ont_object_instance (
    id             BIGSERIAL PRIMARY KEY,
    ontology_id    BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    object_type_id BIGINT NOT NULL REFERENCES ont_object_type(id) ON DELETE CASCADE,
    pk_value       VARCHAR(255) NOT NULL,
    title          VARCHAR(255),
    props_json     JSONB NOT NULL DEFAULT '{}',
    tags_json      JSONB NOT NULL DEFAULT '[]',
    event_time     TIMESTAMPTZ,
    file_id        BIGINT,
    search_text    TEXT DEFAULT '',
    created_at     TIMESTAMPTZ DEFAULT NOW(),
    updated_at     TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (ontology_id, object_type_id, pk_value)
);
CREATE INDEX IF NOT EXISTS idx_ont_obj_space ON ont_object_instance(ontology_id, object_type_id);
CREATE INDEX IF NOT EXISTS idx_ont_obj_props_gin ON ont_object_instance USING GIN (props_json);
CREATE INDEX IF NOT EXISTS idx_ont_obj_search_trgm ON ont_object_instance USING GIN (search_text gin_trgm_ops);

CREATE TABLE IF NOT EXISTS ont_link_instance (
    id            BIGSERIAL PRIMARY KEY,
    ontology_id   BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    link_type_id  BIGINT NOT NULL REFERENCES ont_link_type(id) ON DELETE CASCADE,
    pk_value      VARCHAR(255) NOT NULL,
    source_obj_id BIGINT NOT NULL REFERENCES ont_object_instance(id) ON DELETE CASCADE,
    target_obj_id BIGINT NOT NULL REFERENCES ont_object_instance(id) ON DELETE CASCADE,
    props_json    JSONB NOT NULL DEFAULT '{}',
    created_at    TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (ontology_id, link_type_id, pk_value)
);
CREATE INDEX IF NOT EXISTS idx_ont_link_src ON ont_link_instance(ontology_id, source_obj_id);
CREATE INDEX IF NOT EXISTS idx_ont_link_tgt ON ont_link_instance(ontology_id, target_obj_id);

-- ==================== 2.2 动态本体映射 ====================
CREATE TABLE IF NOT EXISTS ont_mapping_task (
    id             BIGSERIAL PRIMARY KEY,
    ontology_id    BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    name           VARCHAR(128) NOT NULL,
    target_kind    VARCHAR(16),
    target_id      BIGINT,
    datasource_id  BIGINT NOT NULL REFERENCES ds_datasource(id),
    source_table   VARCHAR(128) NOT NULL,
    filter_expr    TEXT,
    tag_rules_json JSONB DEFAULT '[]',
    mapping_json   JSONB NOT NULL,
    import_policy  VARCHAR(24) DEFAULT 'MERGE_NON_NULL',
    schedule_type  VARCHAR(16) DEFAULT 'MANUAL',
    schedule_expr  VARCHAR(128),
    enabled        BOOLEAN DEFAULT FALSE,
    created_by     BIGINT,
    created_at     TIMESTAMPTZ DEFAULT NOW(),
    updated_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS ont_sync_log (
    id            BIGSERIAL PRIMARY KEY,
    mapping_id    BIGINT REFERENCES ont_mapping_task(id) ON DELETE SET NULL,
    ontology_id   BIGINT NOT NULL,
    target_kind   VARCHAR(16) NOT NULL DEFAULT 'OBJECT',
    target_id     BIGINT,
    change_source VARCHAR(24) NOT NULL DEFAULT 'MAPPING',
    status        VARCHAR(16) NOT NULL,
    read_rows     BIGINT DEFAULT 0,
    created_rows  BIGINT DEFAULT 0,
    updated_rows  BIGINT DEFAULT 0,
    skipped_rows  BIGINT DEFAULT 0,
    error_message TEXT,
    started_at    TIMESTAMPTZ DEFAULT NOW(),
    finished_at   TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_ont_sync_target ON ont_sync_log(ontology_id, target_kind, target_id, started_at DESC);

-- ==================== 2.3 状态模型、动作类型与 Python 本体函数 ====================
CREATE TABLE IF NOT EXISTS ont_state_model (
    id               BIGSERIAL PRIMARY KEY,
    ontology_id      BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    object_type_id   BIGINT NOT NULL REFERENCES ont_object_type(id) ON DELETE CASCADE,
    name             VARCHAR(128) NOT NULL,
    state_property   VARCHAR(64) NOT NULL,
    states_json      JSONB NOT NULL,
    transitions_json JSONB NOT NULL
);

CREATE TABLE IF NOT EXISTS ont_action_type (
    id          BIGSERIAL PRIMARY KEY,
    ontology_id BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    code        VARCHAR(64) NOT NULL,
    name        VARCHAR(128) NOT NULL,
    description TEXT,
    params_json JSONB NOT NULL DEFAULT '[]',
    rules_json  JSONB NOT NULL DEFAULT '[]',
    mcp_enabled BOOLEAN DEFAULT TRUE,
    created_at  TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (ontology_id, code)
);

CREATE TABLE IF NOT EXISTS ont_function (
    id          BIGSERIAL PRIMARY KEY,
    ontology_id BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    code        VARCHAR(64) NOT NULL,
    name        VARCHAR(128) NOT NULL,
    description TEXT,
    code_body   TEXT NOT NULL,
    params_json JSONB NOT NULL DEFAULT '[]',
    return_type VARCHAR(64) DEFAULT 'Any',
    published   BOOLEAN DEFAULT FALSE,
    mcp_enabled BOOLEAN DEFAULT TRUE,
    created_by  BIGINT,
    created_at  TIMESTAMPTZ DEFAULT NOW(),
    updated_at  TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (ontology_id, code)
);

-- ==================== 2.5 MCP 工具调用审计日志 ====================
CREATE TABLE IF NOT EXISTS mcp_call_log (
    id             BIGSERIAL PRIMARY KEY,
    ontology_code  VARCHAR(64),
    tool_name      VARCHAR(128) NOT NULL,
    tool_kind      VARCHAR(32) NOT NULL,
    args_summary   TEXT,
    status         VARCHAR(16) NOT NULL,
    result_summary TEXT,
    latency_ms     INT DEFAULT 0,
    called_at      TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 2.6 对象数据实时监控与自动化 ====================
CREATE TABLE IF NOT EXISTS automate_rule (
    id             BIGSERIAL PRIMARY KEY,
    ontology_id    BIGINT NOT NULL REFERENCES ont_ontology(id) ON DELETE CASCADE,
    name           VARCHAR(128) NOT NULL,
    object_type_id BIGINT REFERENCES ont_object_type(id) ON DELETE CASCADE,
    monitor_mode   VARCHAR(16) NOT NULL DEFAULT 'REALTIME',
    trigger_type   VARCHAR(32) NOT NULL,
    trigger_cfg    JSONB NOT NULL DEFAULT '{}',
    filter_json    JSONB DEFAULT '{}',
    listen_fields  JSONB DEFAULT '[]',
    action_type_id BIGINT REFERENCES ont_action_type(id),
    function_id    BIGINT REFERENCES ont_function(id),
    action_params  JSONB DEFAULT '{}',
    depends_on_id  BIGINT REFERENCES automate_rule(id),
    schedule_expr  VARCHAR(128),
    enabled        BOOLEAN DEFAULT TRUE,
    created_by     BIGINT,
    created_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS automate_run_log (
    id            BIGSERIAL PRIMARY KEY,
    rule_id       BIGINT NOT NULL REFERENCES automate_rule(id) ON DELETE CASCADE,
    trigger_event VARCHAR(32),
    object_pk     VARCHAR(255),
    before_json   JSONB,
    after_json    JSONB,
    status        VARCHAR(16) NOT NULL,
    result_text   TEXT,
    executed_at   TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 2.9 数据可视化 BI ====================
CREATE TABLE IF NOT EXISTS bi_folder (
    id        BIGSERIAL PRIMARY KEY,
    name      VARCHAR(128) NOT NULL,
    parent_id BIGINT REFERENCES bi_folder(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS bi_dataset (
    id             BIGSERIAL PRIMARY KEY,
    folder_id      BIGINT REFERENCES bi_folder(id) ON DELETE SET NULL,
    name           VARCHAR(128) NOT NULL,
    source_kind    VARCHAR(16) NOT NULL DEFAULT 'DATASOURCE',
    datasource_id  BIGINT REFERENCES ds_datasource(id),
    table_name     VARCHAR(128),
    sql_text       TEXT,
    ontology_id    BIGINT,
    object_type_id BIGINT,
    fields_json    JSONB DEFAULT '[]',
    created_by     BIGINT,
    created_at     TIMESTAMPTZ DEFAULT NOW(),
    updated_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS bi_dashboard (
    id           BIGSERIAL PRIMARY KEY,
    name         VARCHAR(128) NOT NULL,
    description  TEXT,
    layout_json  JSONB NOT NULL DEFAULT '[]',
    filters_json JSONB NOT NULL DEFAULT '[]',
    created_by   BIGINT,
    created_at   TIMESTAMPTZ DEFAULT NOW(),
    updated_at   TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 二期增量 RBAC 权限种子 ====================
INSERT INTO sys_permission (module, action, code) VALUES
('ONTOLOGY', 'CREATE', 'ontology:create'), ('ONTOLOGY', 'READ', 'ontology:read'),
('ONTOLOGY', 'UPDATE', 'ontology:update'), ('ONTOLOGY', 'DELETE', 'ontology:delete'),
('ONTOLOGY', 'EXECUTE', 'ontology:execute'),
('MCP', 'READ', 'mcp:read'), ('MCP', 'EXECUTE', 'mcp:execute'),
('AUTOMATE', 'CREATE', 'automate:create'), ('AUTOMATE', 'READ', 'automate:read'), ('AUTOMATE', 'EXECUTE', 'automate:execute'),
('GRAPH', 'READ', 'graph:read'), ('GRAPH', 'EXECUTE', 'graph:execute'),
('BI', 'CREATE', 'bi:create'), ('BI', 'READ', 'bi:read'), ('BI', 'DELETE', 'bi:delete')
ON CONFLICT (code) DO NOTHING;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r CROSS JOIN sys_permission p
WHERE r.code = 'ADMIN' AND p.module IN ('ONTOLOGY', 'MCP', 'AUTOMATE', 'GRAPH', 'BI')
ON CONFLICT DO NOTHING;
