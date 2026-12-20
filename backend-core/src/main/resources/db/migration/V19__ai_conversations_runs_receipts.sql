-- V19: 统一会话、消息投影、运行、事件、附件与操作回执（P04 / 数据库设计附录）
CREATE TABLE IF NOT EXISTS ai_conversation (
    id          UUID PRIMARY KEY,
    owner_id    BIGINT NOT NULL,
    thread_id   TEXT UNIQUE NOT NULL,
    agent       TEXT NOT NULL DEFAULT 'data-governance',
    model       TEXT NOT NULL,
    title       TEXT NOT NULL DEFAULT '新会话',
    revision    BIGINT NOT NULL DEFAULT 1,
    pinned      BOOLEAN NOT NULL DEFAULT FALSE,
    archived    BOOLEAN NOT NULL DEFAULT FALSE,
    deleted_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_ai_conv_owner_list
    ON ai_conversation (owner_id, archived, pinned DESC, updated_at DESC)
    WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS ai_message (
    id              UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    ordinal         BIGINT NOT NULL,
    role            TEXT NOT NULL,
    body            TEXT NOT NULL DEFAULT '',
    artifacts       JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (conversation_id, ordinal)
);
CREATE INDEX IF NOT EXISTS idx_ai_msg_conv_ord ON ai_message (conversation_id, ordinal DESC);

CREATE TABLE IF NOT EXISTS ai_run (
    id                UUID PRIMARY KEY,
    conversation_id   UUID NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    client_message_id TEXT NOT NULL,
    request_digest    TEXT NOT NULL,
    upstream_run_id   TEXT,
    state             TEXT NOT NULL DEFAULT 'running',
    last_seq          BIGINT NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (conversation_id, client_message_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_ai_run_single_active
    ON ai_run (conversation_id)
    WHERE state = 'running';

CREATE TABLE IF NOT EXISTS ai_event (
    run_id     UUID NOT NULL REFERENCES ai_run(id) ON DELETE CASCADE,
    seq        BIGINT NOT NULL,
    kind       TEXT NOT NULL,
    payload    JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (run_id, seq)
);
CREATE INDEX IF NOT EXISTS idx_ai_event_created ON ai_event (created_at);

CREATE TABLE IF NOT EXISTS ai_attachment (
    id              UUID PRIMARY KEY,
    owner_id        BIGINT NOT NULL,
    conversation_id UUID REFERENCES ai_conversation(id) ON DELETE SET NULL,
    resource_ref    TEXT NOT NULL,
    mime            TEXT NOT NULL DEFAULT 'application/octet-stream',
    size_bytes      BIGINT NOT NULL DEFAULT 0,
    expires_at      TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_ai_attach_owner_conv ON ai_attachment (owner_id, conversation_id);

CREATE TABLE IF NOT EXISTS ai_operation (
    id               UUID PRIMARY KEY,
    owner_id         BIGINT NOT NULL,
    run_id           UUID REFERENCES ai_run(id) ON DELETE SET NULL,
    step_id          UUID,
    action_key       TEXT NOT NULL,
    tool             TEXT NOT NULL,
    target_ref       TEXT,
    input_digest     TEXT NOT NULL,
    basis_message_id UUID,
    state            TEXT NOT NULL DEFAULT 'pending',
    receipt          JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (owner_id, action_key)
);
CREATE INDEX IF NOT EXISTS idx_ai_op_state_updated ON ai_operation (state, updated_at DESC);
