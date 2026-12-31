-- Old running rows may already have been dispatched by an older node.
ALTER TABLE ai_run ADD COLUMN upstream_dispatched boolean;

CREATE TABLE ai_control_request (
    owner_id bigint NOT NULL,
    request_id uuid NOT NULL,
    action text NOT NULL,
    target text NOT NULL,
    input_digest text NOT NULL,
    conversation_id uuid,
    run_id uuid,
    plan_id uuid,
    execution_id uuid,
    operation_id uuid,
    result jsonb NOT NULL,
    attempts integer NOT NULL DEFAULT 0,
    check_after timestamptz DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id, request_id)
);
CREATE UNIQUE INDEX ux_ai_stop_pending ON ai_control_request(execution_id)
    WHERE action='instance_stop' AND result->>'stopState' IN ('requested','unknown');
CREATE INDEX ix_ai_control_due ON ai_control_request(check_after)
    WHERE result->>'upstreamState'='pending';
CREATE INDEX ix_ai_control_run ON ai_control_request(run_id);
CREATE INDEX ix_ai_control_plan ON ai_control_request(plan_id);

-- 执行历史独立于作业及会话的生命周期，旧记录不回填当前批次。
CREATE TABLE ai_stream_execution (
    execution_id UUID PRIMARY KEY,
    job_id BIGINT NOT NULL,
    holder_id UUID NOT NULL,
    owner_id BIGINT NOT NULL,
    operation_id UUID UNIQUE,
    step_id UUID,
    state TEXT NOT NULL CHECK (state IN ('running','failed','cancelled','succeeded','unknown')),
    started_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    stop_requested_at TIMESTAMPTZ,
    dispatched_at TIMESTAMPTZ,
    ended_at TIMESTAMPTZ,
    end_reason TEXT
);
CREATE UNIQUE INDEX uq_stream_current ON ai_stream_execution(job_id) WHERE ended_at IS NULL;
CREATE INDEX idx_stream_history ON ai_stream_execution(job_id,started_at DESC);
CREATE INDEX ix_ai_control_execution ON ai_control_request(execution_id,created_at DESC)
    WHERE action='instance_stop';
CREATE INDEX ix_ai_control_stop_due ON ai_control_request(check_after)
    WHERE action='instance_stop' AND result->>'stopState' IN ('requested','unknown') AND execution_id IS NOT NULL;
