-- V20: 复杂任务计划、步骤及操作关联与恢复索引（P06 / 数据库设计附录）
CREATE TABLE IF NOT EXISTS ai_plan (
    id              UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    owner_id        BIGINT NOT NULL,
    goal            TEXT NOT NULL,
    revision        BIGINT NOT NULL DEFAULT 1,
    state           TEXT NOT NULL DEFAULT 'planned',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_ai_plan_owner_state ON ai_plan (owner_id, state, updated_at DESC);

CREATE TABLE IF NOT EXISTS ai_step (
    id           UUID PRIMARY KEY,
    plan_id      UUID NOT NULL REFERENCES ai_plan(id) ON DELETE CASCADE,
    step_key     TEXT NOT NULL,
    depends_on   JSONB NOT NULL DEFAULT '[]'::jsonb,
    intent       JSONB NOT NULL DEFAULT '{}'::jsonb,
    state        TEXT NOT NULL DEFAULT 'pending',
    instance_ref TEXT,
    last_error   JSONB,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (plan_id, step_key)
);
CREATE INDEX IF NOT EXISTS idx_ai_step_state_updated ON ai_step (state, updated_at DESC);

ALTER TABLE ai_operation
    ADD CONSTRAINT fk_ai_operation_step
    FOREIGN KEY (step_id) REFERENCES ai_step(id) ON DELETE SET NULL;
