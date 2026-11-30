-- ==================== V4: 数据质量管理升级（关系型数据库与数据治理专版） ====================

-- 1. 扩展 dq_rule：规则级别、严重度、最低通过率容错 mostly、说明与更新时间
ALTER TABLE dq_rule
    ADD COLUMN IF NOT EXISTS rule_level  VARCHAR(24) NOT NULL DEFAULT 'COLUMN',
    ADD COLUMN IF NOT EXISTS severity    VARCHAR(16) NOT NULL DEFAULT 'WARN',
    ADD COLUMN IF NOT EXISTS mostly      DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    ADD COLUMN IF NOT EXISTS description TEXT DEFAULT '',
    ADD COLUMN IF NOT EXISTS updated_at  TIMESTAMPTZ DEFAULT NOW();

-- 2. 扩展 dq_plan：增量过滤范围、异常采样上限、外部告警通道
ALTER TABLE dq_plan
    ADD COLUMN IF NOT EXISTS scope_json        JSONB DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS sample_limit      INT DEFAULT 200,
    ADD COLUMN IF NOT EXISTS alert_channel_ids JSONB DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS description       TEXT DEFAULT '',
    ADD COLUMN IF NOT EXISTS updated_at        TIMESTAMPTZ DEFAULT NOW();

-- 3. 扩展 dq_report：执行状态、触发来源、耗时
ALTER TABLE dq_report
    ADD COLUMN IF NOT EXISTS status       VARCHAR(16) NOT NULL DEFAULT 'SUCCESS',
    ADD COLUMN IF NOT EXISTS trigger_type VARCHAR(24) NOT NULL DEFAULT 'MANUAL',
    ADD COLUMN IF NOT EXISTS duration_ms  BIGINT DEFAULT 0;

-- 4. 扩展 dq_error_record：整改备注与复检留痕
ALTER TABLE dq_error_record
    ADD COLUMN IF NOT EXISTS fix_comment    TEXT,
    ADD COLUMN IF NOT EXISTS recheck_passed BOOLEAN,
    ADD COLUMN IF NOT EXISTS recheck_at     TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_dq_error_report_status ON dq_error_record (report_id, fix_status);
CREATE INDEX IF NOT EXISTS idx_dq_error_table_pk      ON dq_error_record (datasource_id, table_name, pk_value);
CREATE INDEX IF NOT EXISTS idx_dq_report_plan_time    ON dq_report (plan_id, executed_at DESC);

-- 5. 新增外部告警通道表（Webhook / 钉钉 / 飞书 / 邮件）
CREATE TABLE IF NOT EXISTS dq_alert_channel (
    id           BIGSERIAL PRIMARY KEY,
    name         VARCHAR(128) NOT NULL,
    channel_type VARCHAR(24) NOT NULL,
    config_json  JSONB NOT NULL,
    enabled      BOOLEAN DEFAULT TRUE,
    created_by   BIGINT,
    created_at   TIMESTAMPTZ DEFAULT NOW()
);

-- 6. 新增指标历史序列与分布快照表（供阶段二 3σ / 行数波动 / PSI 漂移检测与门户趋势使用）
CREATE TABLE IF NOT EXISTS dq_metric_history (
    id                 BIGSERIAL PRIMARY KEY,
    report_id          BIGINT NOT NULL REFERENCES dq_report(id) ON DELETE CASCADE,
    plan_id            BIGINT NOT NULL,
    datasource_id      BIGINT NOT NULL,
    table_name         VARCHAR(128) NOT NULL,
    column_name        VARCHAR(128),
    rule_id            BIGINT NOT NULL,
    metric_name        VARCHAR(64) NOT NULL,
    metric_value       DOUBLE PRECISION,
    dist_snapshot_json JSONB,
    recorded_at        TIMESTAMPTZ DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_dq_metric_lookup
    ON dq_metric_history (datasource_id, table_name, column_name, metric_name, recorded_at DESC);
