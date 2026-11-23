-- ==================== 0. 公共: RBAC & 消息中心 ====================
CREATE TABLE IF NOT EXISTS sys_user (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(64) UNIQUE NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    real_name     VARCHAR(64),
    status        SMALLINT DEFAULT 1,
    created_at    TIMESTAMPTZ DEFAULT NOW(),
    updated_at    TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS sys_role (
    id          BIGSERIAL PRIMARY KEY,
    code        VARCHAR(64) UNIQUE NOT NULL,
    name        VARCHAR(64) NOT NULL,
    description VARCHAR(255)
);

CREATE TABLE IF NOT EXISTS sys_permission (
    id       BIGSERIAL PRIMARY KEY,
    module   VARCHAR(32) NOT NULL,
    action   VARCHAR(32) NOT NULL,
    code     VARCHAR(128) UNIQUE NOT NULL
);

CREATE TABLE IF NOT EXISTS sys_user_role (
    user_id BIGINT REFERENCES sys_user(id) ON DELETE CASCADE,
    role_id BIGINT REFERENCES sys_role(id) ON DELETE CASCADE,
    PRIMARY KEY (user_id, role_id)
);

CREATE TABLE IF NOT EXISTS sys_role_permission (
    role_id       BIGINT REFERENCES sys_role(id) ON DELETE CASCADE,
    permission_id BIGINT REFERENCES sys_permission(id) ON DELETE CASCADE,
    PRIMARY KEY (role_id, permission_id)
);

CREATE TABLE IF NOT EXISTS sys_message (
    id         BIGSERIAL PRIMARY KEY,
    user_id    BIGINT NOT NULL,
    category   VARCHAR(32) NOT NULL,
    level      VARCHAR(16) DEFAULT 'INFO',
    title      VARCHAR(200) NOT NULL,
    content    TEXT,
    ref_type   VARCHAR(32),
    ref_id     BIGINT,
    is_read    BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 1.1 数据源、文件与整编任务 ====================
CREATE TABLE IF NOT EXISTS ds_datasource (
    id            BIGSERIAL PRIMARY KEY,
    name          VARCHAR(128) NOT NULL,
    ds_type       VARCHAR(32) NOT NULL,
    host          VARCHAR(255),
    port          INT,
    database_name VARCHAR(128),
    username      VARCHAR(128),
    password_enc  VARCHAR(512),
    extra_props   JSONB DEFAULT '{}',
    status        SMALLINT DEFAULT 1,
    created_by    BIGINT,
    created_at    TIMESTAMPTZ DEFAULT NOW(),
    updated_at    TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS ds_file_resource (
    id           BIGSERIAL PRIMARY KEY,
    name         VARCHAR(255) NOT NULL,
    file_type    VARCHAR(32) NOT NULL,
    mime_type    VARCHAR(128),
    size_bytes   BIGINT,
    bucket       VARCHAR(64) NOT NULL,
    object_key   VARCHAR(512) NOT NULL,
    folder_path  VARCHAR(255) DEFAULT '/',
    meta_json    JSONB DEFAULT '{}',
    created_by   BIGINT,
    created_at   TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS etl_pipeline (
    id             BIGSERIAL PRIMARY KEY,
    name           VARCHAR(128) NOT NULL,
    description    TEXT,
    dag_json       JSONB NOT NULL,
    schedule_type  VARCHAR(16) DEFAULT 'MANUAL',
    schedule_expr  VARCHAR(128),
    enabled        BOOLEAN DEFAULT FALSE,
    created_by     BIGINT,
    created_at     TIMESTAMPTZ DEFAULT NOW(),
    updated_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS task_instance (
    id             BIGSERIAL PRIMARY KEY,
    task_type      VARCHAR(32) NOT NULL,
    task_id        BIGINT NOT NULL,
    trigger_type   VARCHAR(16) NOT NULL,
    parent_inst_id BIGINT,
    status         VARCHAR(16) NOT NULL,
    input_rows     BIGINT DEFAULT 0,
    output_rows    BIGINT DEFAULT 0,
    error_message  TEXT,
    started_at     TIMESTAMPTZ,
    finished_at    TIMESTAMPTZ,
    created_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS task_node_log (
    id           BIGSERIAL PRIMARY KEY,
    instance_id  BIGINT NOT NULL REFERENCES task_instance(id) ON DELETE CASCADE,
    node_id      VARCHAR(64) NOT NULL,
    node_name    VARCHAR(128),
    operator_key VARCHAR(64),
    status       VARCHAR(16) NOT NULL,
    in_rows      BIGINT DEFAULT 0,
    out_rows     BIGINT DEFAULT 0,
    log_text     TEXT,
    error_detail TEXT,
    started_at   TIMESTAMPTZ,
    finished_at  TIMESTAMPTZ
);

-- ==================== 1.2 实时流任务 ====================
CREATE TABLE IF NOT EXISTS rt_stream_job (
    id           BIGSERIAL PRIMARY KEY,
    name         VARCHAR(128) NOT NULL,
    dag_json     JSONB NOT NULL,
    status       VARCHAR(16) DEFAULT 'STOPPED',
    metrics_json JSONB DEFAULT '{}',
    created_by   BIGINT,
    created_at   TIMESTAMPTZ DEFAULT NOW(),
    updated_at   TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 1.3 可视化爬虫任务 ====================
CREATE TABLE IF NOT EXISTS spider_flow (
    id            BIGSERIAL PRIMARY KEY,
    name          VARCHAR(128) NOT NULL,
    description   TEXT,
    flow_json     JSONB NOT NULL,
    schedule_type VARCHAR(16) DEFAULT 'MANUAL',
    schedule_expr VARCHAR(128),
    enabled       BOOLEAN DEFAULT FALSE,
    created_by    BIGINT,
    created_at    TIMESTAMPTZ DEFAULT NOW(),
    updated_at    TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 1.4 数据填报采集 ====================
CREATE TABLE IF NOT EXISTS form_template (
    id            BIGSERIAL PRIMARY KEY,
    name          VARCHAR(128) NOT NULL,
    mode          VARCHAR(16) NOT NULL,
    datasource_id BIGINT REFERENCES ds_datasource(id),
    target_table  VARCHAR(128),
    schema_json   JSONB NOT NULL,
    created_by    BIGINT,
    created_at    TIMESTAMPTZ DEFAULT NOW(),
    updated_at    TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_task (
    id           BIGSERIAL PRIMARY KEY,
    template_id  BIGINT NOT NULL REFERENCES form_template(id),
    title        VARCHAR(200) NOT NULL,
    assignee_ids JSONB NOT NULL,
    reviewer_id  BIGINT,
    deadline     TIMESTAMPTZ,
    status       VARCHAR(16) DEFAULT 'OPEN',
    created_by   BIGINT,
    created_at   TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_submission (
    id             BIGSERIAL PRIMARY KEY,
    task_id        BIGINT NOT NULL REFERENCES form_task(id),
    template_id    BIGINT NOT NULL,
    submit_mode    VARCHAR(16) NOT NULL,
    data_json      JSONB NOT NULL,
    audit_status   VARCHAR(24) DEFAULT 'PENDING_REVIEW',
    audit_comment  TEXT,
    audited_by     BIGINT,
    audited_at     TIMESTAMPTZ,
    submitted_by   BIGINT,
    submitted_at   TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_import_job (
    id            BIGSERIAL PRIMARY KEY,
    template_id   BIGINT NOT NULL,
    import_mode   VARCHAR(16) NOT NULL,
    file_name     VARCHAR(255),
    status        VARCHAR(16) NOT NULL,
    total_rows    INT DEFAULT 0,
    success_rows  INT DEFAULT 0,
    failed_rows   INT DEFAULT 0,
    duration_ms   BIGINT DEFAULT 0,
    created_by    BIGINT,
    created_at    TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS form_import_error (
    id            BIGSERIAL PRIMARY KEY,
    import_job_id BIGINT NOT NULL REFERENCES form_import_job(id) ON DELETE CASCADE,
    row_no        INT NOT NULL,
    raw_row_json  JSONB NOT NULL,
    error_reason  TEXT NOT NULL
);

-- ==================== 1.5 数据资源、服务与门户 ====================
CREATE TABLE IF NOT EXISTS data_resource (
    id             BIGSERIAL PRIMARY KEY,
    name           VARCHAR(128) NOT NULL,
    resource_type  VARCHAR(16) NOT NULL,
    datasource_id  BIGINT,
    table_name     VARCHAR(128),
    file_id        BIGINT,
    profile_json   JSONB DEFAULT '{}',
    created_by     BIGINT,
    created_at     TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS data_service_api (
    id               BIGSERIAL PRIMARY KEY,
    service_code     VARCHAR(64) UNIQUE NOT NULL,
    name             VARCHAR(128) NOT NULL,
    category         VARCHAR(64),
    resource_id      BIGINT NOT NULL REFERENCES data_resource(id),
    http_method      VARCHAR(16) DEFAULT 'GET',
    headers_json     JSONB DEFAULT '[]',
    req_params_json  JSONB NOT NULL,
    resp_fields_json JSONB NOT NULL,
    doc_file_id      BIGINT,
    enabled          BOOLEAN DEFAULT TRUE,
    created_by       BIGINT,
    created_at       TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS data_service_call_log (
    id           BIGSERIAL PRIMARY KEY,
    service_id   BIGINT NOT NULL,
    service_code VARCHAR(64) NOT NULL,
    caller_key   VARCHAR(64),
    status_code  INT,
    latency_ms   INT,
    called_at    TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS data_tag (
    id         BIGSERIAL PRIMARY KEY,
    dimension  VARCHAR(32) NOT NULL,
    name       VARCHAR(64) NOT NULL,
    parent_id  BIGINT
);

CREATE TABLE IF NOT EXISTS data_product (
    id            BIGSERIAL PRIMARY KEY,
    name          VARCHAR(128) NOT NULL,
    description   TEXT,
    delivery_type VARCHAR(16) NOT NULL,
    service_ids   JSONB NOT NULL,
    delivery_cfg  JSONB DEFAULT '{}',
    tag_ids       JSONB DEFAULT '[]',
    published     BOOLEAN DEFAULT FALSE,
    created_by    BIGINT,
    created_at    TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 1.6 数据质量管理 ====================
CREATE TABLE IF NOT EXISTS dq_model (
    id                   BIGSERIAL PRIMARY KEY,
    name                 VARCHAR(128) NOT NULL,
    output_datasource_id BIGINT REFERENCES ds_datasource(id),
    output_table         VARCHAR(128),
    description          TEXT,
    created_by           BIGINT,
    created_at           TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS dq_rule (
    id              BIGSERIAL PRIMARY KEY,
    name            VARCHAR(128) NOT NULL,
    rule_type       VARCHAR(32) NOT NULL,
    config_json     JSONB NOT NULL,
    alert_threshold DOUBLE PRECISION,
    created_by      BIGINT,
    created_at      TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS dq_plan (
    id              BIGSERIAL PRIMARY KEY,
    name            VARCHAR(128) NOT NULL,
    model_id        BIGINT REFERENCES dq_model(id),
    items_json      JSONB NOT NULL,
    score_threshold DOUBLE PRECISION DEFAULT 80.0,
    schedule_type   VARCHAR(16) DEFAULT 'MANUAL',
    schedule_expr   VARCHAR(128),
    enabled         BOOLEAN DEFAULT FALSE,
    created_by      BIGINT,
    created_at      TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS dq_report (
    id            BIGSERIAL PRIMARY KEY,
    plan_id       BIGINT NOT NULL REFERENCES dq_plan(id),
    instance_id   BIGINT,
    total_score   DOUBLE PRECISION NOT NULL,
    total_rows    BIGINT DEFAULT 0,
    error_rows    BIGINT DEFAULT 0,
    details_json  JSONB NOT NULL,
    executed_at   TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS dq_error_record (
    id             BIGSERIAL PRIMARY KEY,
    report_id      BIGINT NOT NULL REFERENCES dq_report(id) ON DELETE CASCADE,
    datasource_id  BIGINT NOT NULL,
    table_name     VARCHAR(128) NOT NULL,
    pk_column      VARCHAR(64) NOT NULL,
    pk_value       VARCHAR(255) NOT NULL,
    rule_id        BIGINT NOT NULL,
    column_name    VARCHAR(128),
    bad_value      TEXT,
    row_snapshot   JSONB,
    fix_status     VARCHAR(16) DEFAULT 'OPEN',
    fixed_value    TEXT,
    fixed_by       BIGINT,
    fixed_at       TIMESTAMPTZ
);

-- ==================== 初始种子数据: 角色、权限与演示业务表 ====================
INSERT INTO sys_role (code, name, description) VALUES
('ADMIN', '系统管理员', '拥有平台全部模块与系统管理权限'),
('OPERATOR', '数据运维工程师', '拥有采集、整编、实时流、爬虫与质量检测权限'),
('AUDITOR', '数据审核员', '拥有填报任务审核、数据门户查看与质量监控权限')
ON CONFLICT (code) DO NOTHING;

INSERT INTO sys_permission (module, action, code) VALUES
('ETL', 'CREATE', 'etl:create'), ('ETL', 'READ', 'etl:read'), ('ETL', 'UPDATE', 'etl:update'), ('ETL', 'DELETE', 'etl:delete'), ('ETL', 'EXECUTE', 'etl:execute'),
('REALTIME', 'CREATE', 'realtime:create'), ('REALTIME', 'READ', 'realtime:read'), ('REALTIME', 'EXECUTE', 'realtime:execute'),
('SPIDER', 'CREATE', 'spider:create'), ('SPIDER', 'READ', 'spider:read'), ('SPIDER', 'EXECUTE', 'spider:execute'),
('FORM', 'CREATE', 'form:create'), ('FORM', 'READ', 'form:read'), ('FORM', 'AUDIT', 'form:audit'),
('SERVICE', 'CREATE', 'service:create'), ('SERVICE', 'READ', 'service:read'),
('QUALITY', 'CREATE', 'quality:create'), ('QUALITY', 'READ', 'quality:read'), ('QUALITY', 'EXECUTE', 'quality:execute'),
('ADMIN', 'CREATE', 'admin:create'), ('ADMIN', 'READ', 'admin:read'), ('ADMIN', 'UPDATE', 'admin:update'), ('ADMIN', 'DELETE', 'admin:delete')
ON CONFLICT (code) DO NOTHING;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r CROSS JOIN sys_permission p WHERE r.code = 'ADMIN'
ON CONFLICT DO NOTHING;

-- 演示样本业务表（便于在 S1 阶段直接体验数据源查询、过滤与字段统计）
CREATE TABLE IF NOT EXISTS demo_orders (
    id          BIGSERIAL PRIMARY KEY,
    order_no    VARCHAR(64) NOT NULL,
    customer    VARCHAR(64) NOT NULL,
    phone       VARCHAR(32),
    region      VARCHAR(32) NOT NULL,
    amount      NUMERIC(12,2) NOT NULL,
    status      VARCHAR(16) NOT NULL,
    created_at  TIMESTAMPTZ DEFAULT NOW()
);

INSERT INTO demo_orders (order_no, customer, phone, region, amount, status)
SELECT 'ORD-2026-0001', '张伟', '13800138001', '华东', 1280.50, 'PAID'
WHERE NOT EXISTS (SELECT 1 FROM demo_orders WHERE order_no = 'ORD-2026-0001');
INSERT INTO demo_orders (order_no, customer, phone, region, amount, status)
SELECT 'ORD-2026-0002', '李娜', '13912345678', '华北', 3560.00, 'PAID'
WHERE NOT EXISTS (SELECT 1 FROM demo_orders WHERE order_no = 'ORD-2026-0002');
INSERT INTO demo_orders (order_no, customer, phone, region, amount, status)
SELECT 'ORD-2026-0003', '王芳', '13798765432', '华南', 890.00, 'PENDING'
WHERE NOT EXISTS (SELECT 1 FROM demo_orders WHERE order_no = 'ORD-2026-0003');
INSERT INTO demo_orders (order_no, customer, phone, region, amount, status)
SELECT 'ORD-2026-0004', '刘洋', NULL, '华东', 4200.00, 'PAID'
WHERE NOT EXISTS (SELECT 1 FROM demo_orders WHERE order_no = 'ORD-2026-0004');
INSERT INTO demo_orders (order_no, customer, phone, region, amount, status)
SELECT 'ORD-2026-0005', '陈静', '13611223344', '西南', 640.25, 'CANCELLED'
WHERE NOT EXISTS (SELECT 1 FROM demo_orders WHERE order_no = 'ORD-2026-0005');
