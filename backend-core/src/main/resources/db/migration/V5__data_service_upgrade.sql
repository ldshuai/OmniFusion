-- V5__data_service_upgrade.sql
-- 数据服务与门户模块升级（支持 API 模板/版本/网关鉴权/限流缓存/脱敏/订阅审批/异步导出/定时推送/元数据血缘/告警）

-- ==================== 1. 既有核心表平滑扩展 ====================
ALTER TABLE data_resource
    ADD COLUMN IF NOT EXISTS display_name     VARCHAR(128),
    ADD COLUMN IF NOT EXISTS description      TEXT DEFAULT '',
    ADD COLUMN IF NOT EXISTS domain_category  VARCHAR(64),
    ADD COLUMN IF NOT EXISTS owner_id         BIGINT,
    ADD COLUMN IF NOT EXISTS sensitivity      VARCHAR(16) DEFAULT 'L1',
    ADD COLUMN IF NOT EXISTS row_count_est    BIGINT DEFAULT 0,
    ADD COLUMN IF NOT EXISTS column_count     INT DEFAULT 0,
    ADD COLUMN IF NOT EXISTS last_synced_at   TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS updated_at       TIMESTAMPTZ DEFAULT NOW();

ALTER TABLE data_service_api
    ADD COLUMN IF NOT EXISTS api_mode         VARCHAR(16) NOT NULL DEFAULT 'WIZARD',
    ADD COLUMN IF NOT EXISTS sql_template     TEXT,
    ADD COLUMN IF NOT EXISTS order_by_json    JSONB DEFAULT '[]',
    ADD COLUMN IF NOT EXISTS masking_json     JSONB DEFAULT '[]',
    ADD COLUMN IF NOT EXISTS auth_mode        VARCHAR(16) NOT NULL DEFAULT 'NONE',
    ADD COLUMN IF NOT EXISTS status           VARCHAR(16) NOT NULL DEFAULT 'PUBLISHED',
    ADD COLUMN IF NOT EXISTS current_version  INT NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS cache_ttl_sec    INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS timeout_sec      INT NOT NULL DEFAULT 30,
    ADD COLUMN IF NOT EXISTS max_page_size    INT NOT NULL DEFAULT 1000,
    ADD COLUMN IF NOT EXISTS qps_limit        INT NOT NULL DEFAULT 50,
    ADD COLUMN IF NOT EXISTS description      TEXT DEFAULT '',
    ADD COLUMN IF NOT EXISTS updated_at       TIMESTAMPTZ DEFAULT NOW();

ALTER TABLE data_product
    ADD COLUMN IF NOT EXISTS product_code     VARCHAR(64),
    ADD COLUMN IF NOT EXISTS access_policy    VARCHAR(16) NOT NULL DEFAULT 'PUBLIC',
    ADD COLUMN IF NOT EXISTS status           VARCHAR(16) NOT NULL DEFAULT 'PUBLISHED',
    ADD COLUMN IF NOT EXISTS owner_id         BIGINT,
    ADD COLUMN IF NOT EXISTS sla_desc         VARCHAR(255) DEFAULT 'T+1 更新 / 99.5% 可用性',
    ADD COLUMN IF NOT EXISTS view_count       BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS subscribe_count  BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS updated_at       TIMESTAMPTZ DEFAULT NOW();

CREATE UNIQUE INDEX IF NOT EXISTS uk_data_product_code ON data_product (product_code) WHERE product_code IS NOT NULL;

ALTER TABLE data_service_call_log
    ADD COLUMN IF NOT EXISTS app_id            BIGINT,
    ADD COLUMN IF NOT EXISTS client_ip         VARCHAR(64),
    ADD COLUMN IF NOT EXISTS http_method       VARCHAR(16) DEFAULT 'GET',
    ADD COLUMN IF NOT EXISTS req_params_digest VARCHAR(512),
    ADD COLUMN IF NOT EXISTS row_count         INT DEFAULT 0,
    ADD COLUMN IF NOT EXISTS cache_hit         BOOLEAN DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS error_code        VARCHAR(32),
    ADD COLUMN IF NOT EXISTS error_message     TEXT;

CREATE INDEX IF NOT EXISTS idx_ds_call_log_time     ON data_service_call_log (called_at DESC);
CREATE INDEX IF NOT EXISTS idx_ds_call_log_svc_time ON data_service_call_log (service_id, called_at DESC);
CREATE INDEX IF NOT EXISTS idx_ds_call_log_app_time ON data_service_call_log (app_id, called_at DESC);
CREATE INDEX IF NOT EXISTS idx_ds_call_log_status   ON data_service_call_log (status_code, called_at DESC);

-- ==================== 2. 数据资产字段业务字典与分级 ====================
CREATE TABLE IF NOT EXISTS data_resource_column (
    id                BIGSERIAL PRIMARY KEY,
    resource_id       BIGINT NOT NULL REFERENCES data_resource(id) ON DELETE CASCADE,
    column_name       VARCHAR(128) NOT NULL,
    data_type         VARCHAR(64),
    is_primary_key    BOOLEAN DEFAULT FALSE,
    nullable          BOOLEAN DEFAULT TRUE,
    cn_name           VARCHAR(128),
    description       TEXT DEFAULT '',
    sensitivity       VARCHAR(16) DEFAULT 'L1',
    default_mask_rule VARCHAR(32) DEFAULT 'NONE',
    ordinal_position  INT DEFAULT 0,
    updated_at        TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (resource_id, column_name)
);

-- ==================== 3. API 版本不可变快照 ====================
CREATE TABLE IF NOT EXISTS data_service_api_version (
    id               BIGSERIAL PRIMARY KEY,
    service_id       BIGINT NOT NULL REFERENCES data_service_api(id) ON DELETE CASCADE,
    version_no       INT NOT NULL,
    snapshot_json    JSONB NOT NULL,
    change_note      TEXT DEFAULT '',
    published_by     BIGINT,
    published_at     TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (service_id, version_no)
);

-- ==================== 4. 消费者应用与密钥（SM4 加密存储） ====================
CREATE TABLE IF NOT EXISTS data_service_app (
    id                  BIGSERIAL PRIMARY KEY,
    name                VARCHAR(128) NOT NULL,
    app_key             VARCHAR(64) UNIQUE NOT NULL,
    app_secret_enc      VARCHAR(512) NOT NULL,
    owner_user_id       BIGINT NOT NULL,
    description         TEXT DEFAULT '',
    ip_whitelist_json   JSONB DEFAULT '[]',
    ip_blacklist_json   JSONB DEFAULT '[]',
    default_qps_limit   INT DEFAULT 20,
    default_daily_quota INT DEFAULT 10000,
    status              VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at          TIMESTAMPTZ DEFAULT NOW(),
    updated_at          TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 5. 门户订阅申请、审批与授权 ====================
CREATE TABLE IF NOT EXISTS data_product_subscription (
    id              BIGSERIAL PRIMARY KEY,
    product_id      BIGINT NOT NULL REFERENCES data_product(id) ON DELETE CASCADE,
    app_id          BIGINT NOT NULL REFERENCES data_service_app(id) ON DELETE CASCADE,
    applicant_id    BIGINT NOT NULL,
    apply_reason    TEXT,
    status          VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    qps_limit       INT DEFAULT 20,
    daily_quota     INT DEFAULT 10000,
    expires_at      TIMESTAMPTZ,
    reviewer_id     BIGINT,
    review_comment  TEXT,
    reviewed_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ DEFAULT NOW(),
    updated_at      TIMESTAMPTZ DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_sub_product_app ON data_product_subscription (product_id, app_id, status);

CREATE TABLE IF NOT EXISTS data_app_api_grant (
    id              BIGSERIAL PRIMARY KEY,
    app_id          BIGINT NOT NULL REFERENCES data_service_app(id) ON DELETE CASCADE,
    service_id      BIGINT NOT NULL REFERENCES data_service_api(id) ON DELETE CASCADE,
    subscription_id BIGINT REFERENCES data_product_subscription(id) ON DELETE SET NULL,
    qps_limit       INT DEFAULT 20,
    daily_quota     INT DEFAULT 10000,
    expires_at      TIMESTAMPTZ,
    enabled         BOOLEAN DEFAULT TRUE,
    created_at      TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE (app_id, service_id)
);

-- ==================== 6. 日配额持久化计数与门户收藏 ====================
CREATE TABLE IF NOT EXISTS data_service_quota_usage (
    usage_date  DATE NOT NULL,
    app_id      BIGINT NOT NULL,
    service_id  BIGINT NOT NULL,
    call_count  BIGINT NOT NULL DEFAULT 0,
    updated_at  TIMESTAMPTZ DEFAULT NOW(),
    PRIMARY KEY (usage_date, app_id, service_id)
);

CREATE TABLE IF NOT EXISTS data_product_favorite (
    user_id     BIGINT NOT NULL,
    product_id  BIGINT NOT NULL REFERENCES data_product(id) ON DELETE CASCADE,
    created_at  TIMESTAMPTZ DEFAULT NOW(),
    PRIMARY KEY (user_id, product_id)
);

-- ==================== 7. 多格式异步导出任务 ====================
CREATE TABLE IF NOT EXISTS data_export_job (
    id            BIGSERIAL PRIMARY KEY,
    product_id    BIGINT NOT NULL REFERENCES data_product(id) ON DELETE CASCADE,
    service_id    BIGINT NOT NULL,
    user_id       BIGINT NOT NULL,
    format        VARCHAR(16) NOT NULL DEFAULT 'CSV',
    params_json   JSONB DEFAULT '{}',
    status        VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    total_rows    BIGINT DEFAULT 0,
    file_size     BIGINT DEFAULT 0,
    bucket        VARCHAR(64),
    object_key    VARCHAR(512),
    file_name     VARCHAR(255),
    error_message TEXT,
    expires_at    TIMESTAMPTZ,
    created_at    TIMESTAMPTZ DEFAULT NOW(),
    finished_at   TIMESTAMPTZ
);

-- ==================== 8. Quartz 定时增量推送配置与日志 ====================
CREATE TABLE IF NOT EXISTS data_push_job (
    id                BIGSERIAL PRIMARY KEY,
    product_id        BIGINT NOT NULL REFERENCES data_product(id) ON DELETE CASCADE,
    name              VARCHAR(128) NOT NULL,
    target_type       VARCHAR(16) NOT NULL,
    target_cfg_json   JSONB NOT NULL,
    schedule_type     VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
    cron_expr         VARCHAR(128),
    sync_mode         VARCHAR(16) NOT NULL DEFAULT 'FULL',
    watermark_col     VARCHAR(128),
    watermark_val     VARCHAR(255),
    batch_size        INT DEFAULT 500,
    max_retries       INT DEFAULT 3,
    enabled           BOOLEAN DEFAULT FALSE,
    last_run_at       TIMESTAMPTZ,
    created_by        BIGINT,
    created_at        TIMESTAMPTZ DEFAULT NOW(),
    updated_at        TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS data_push_log (
    id                BIGSERIAL PRIMARY KEY,
    push_job_id       BIGINT NOT NULL REFERENCES data_push_job(id) ON DELETE CASCADE,
    trigger_type      VARCHAR(16) NOT NULL,
    status            VARCHAR(16) NOT NULL,
    record_count      INT DEFAULT 0,
    prev_watermark    VARCHAR(255),
    new_watermark     VARCHAR(255),
    http_status       INT,
    duration_ms       BIGINT DEFAULT 0,
    error_message     TEXT,
    executed_at       TIMESTAMPTZ DEFAULT NOW()
);

-- ==================== 9. 服务监控告警规则（复用 dq_alert_channel） ====================
CREATE TABLE IF NOT EXISTS data_service_alert_rule (
    id                 BIGSERIAL PRIMARY KEY,
    name               VARCHAR(128) NOT NULL,
    service_id         BIGINT,
    metric_type        VARCHAR(32) NOT NULL,
    threshold_val      DOUBLE PRECISION NOT NULL,
    window_minutes     INT NOT NULL DEFAULT 5,
    min_calls          INT NOT NULL DEFAULT 10,
    alert_channel_ids  JSONB DEFAULT '[]',
    cooldown_minutes   INT NOT NULL DEFAULT 15,
    last_fired_at      TIMESTAMPTZ,
    enabled            BOOLEAN DEFAULT TRUE,
    created_by         BIGINT,
    created_at         TIMESTAMPTZ DEFAULT NOW()
);

-- 补充细分 RBAC 权限码并授予 ADMIN / OPERATOR / AUDITOR
INSERT INTO sys_permission (module, action, code) VALUES
('SERVICE', 'UPDATE', 'service:update'),
('SERVICE', 'DELETE', 'service:delete'),
('SERVICE', 'PUBLISH', 'service:publish'),
('SERVICE', 'APPROVE', 'service:approve')
ON CONFLICT (code) DO NOTHING;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r, sys_permission p
WHERE r.code = 'ADMIN' AND p.code IN ('service:update', 'service:delete', 'service:publish', 'service:approve')
ON CONFLICT DO NOTHING;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r, sys_permission p
WHERE r.code = 'OPERATOR' AND p.code IN ('service:update', 'service:publish')
ON CONFLICT DO NOTHING;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM sys_role r, sys_permission p
WHERE r.code = 'AUDITOR' AND p.code IN ('service:approve')
ON CONFLICT DO NOTHING;
