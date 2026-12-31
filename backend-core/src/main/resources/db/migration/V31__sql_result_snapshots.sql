-- Step 1: Lightweight SQL query result snapshots bound to ai_run / ai_message
-- Enables interactive ECharts / table visualization in chat & history across subagent boundaries
-- without polluting formal MinIO delivery artifacts (ai_sql_artifact).
CREATE TABLE IF NOT EXISTS ai_sql_result_snapshot (
    snapshot_id       UUID PRIMARY KEY,
    owner_id          BIGINT NOT NULL,
    conversation_id   UUID NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    run_id            UUID NOT NULL REFERENCES ai_run(id) ON DELETE CASCADE,
    message_id        UUID REFERENCES ai_message(id) ON DELETE CASCADE,
    datasource_id     BIGINT NOT NULL,
    datasource_name   VARCHAR(128) NOT NULL DEFAULT '',
    dialect           VARCHAR(32) NOT NULL DEFAULT '',
    executed_sql      TEXT NOT NULL,
    columns_json      JSONB NOT NULL DEFAULT '[]',
    rows_json         JSONB NOT NULL DEFAULT '[]',
    chart_hint_json   JSONB NOT NULL DEFAULT '{}',
    row_count         INT NOT NULL DEFAULT 0,
    truncated         BOOLEAN NOT NULL DEFAULT FALSE,
    exploratory       BOOLEAN NOT NULL DEFAULT FALSE,
    elapsed_ms        BIGINT NOT NULL DEFAULT 0,
    redacted_columns  JSONB NOT NULL DEFAULT '[]',
    notices_json      JSONB NOT NULL DEFAULT '[]',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ai_sql_snap_run
    ON ai_sql_result_snapshot (run_id, created_at ASC);

CREATE INDEX IF NOT EXISTS idx_ai_sql_snap_msg
    ON ai_sql_result_snapshot (message_id, created_at ASC);

CREATE INDEX IF NOT EXISTS idx_ai_sql_snap_conv
    ON ai_sql_result_snapshot (conversation_id, created_at DESC);
