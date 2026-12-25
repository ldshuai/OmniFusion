-- Phase 3: Durable storage for read-only SQL analyst outputs published to MinIO.
CREATE TABLE IF NOT EXISTS ai_sql_artifact (
    artifact_id     UUID PRIMARY KEY,
    owner_id        BIGINT NOT NULL,
    conversation_id UUID NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    thread_id       VARCHAR(128) NOT NULL,
    run_id          UUID NOT NULL REFERENCES ai_run(id) ON DELETE CASCADE,
    relative_path   VARCHAR(512) NOT NULL,
    file_name       VARCHAR(255) NOT NULL,
    mime_type       VARCHAR(128) NOT NULL,
    bucket          VARCHAR(64) NOT NULL,
    object_key      VARCHAR(512) NOT NULL,
    size_bytes      BIGINT NOT NULL,
    sha256          VARCHAR(64) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (run_id, relative_path)
);

CREATE INDEX IF NOT EXISTS idx_ai_sql_artifact_conv_created
    ON ai_sql_artifact (conversation_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_ai_sql_artifact_run
    ON ai_sql_artifact (run_id);
