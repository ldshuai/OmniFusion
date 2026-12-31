-- Only new admissions get work. A historical ai_run without a task must never be sent again.
CREATE TABLE ai_run_dispatch (
    run_id uuid PRIMARY KEY REFERENCES ai_run(id) ON DELETE CASCADE,
    conversation_id uuid NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    owner_id bigint NOT NULL,
    origin text NOT NULL,
    admission_key text NOT NULL UNIQUE,
    request_digest text NOT NULL,
    snapshot jsonb NOT NULL,
    state text NOT NULL DEFAULT 'ready'
        CHECK (state IN ('ready','sending','attached','verifying','settled','cancelled')),
    interaction_state text NOT NULL DEFAULT 'unknown'
        CHECK (interaction_state IN ('unknown','pending','clear')),
    upstream_run_id text,
    lease_owner uuid,
    generation bigint NOT NULL DEFAULT 0,
    lease_until timestamptz,
    attempt int NOT NULL DEFAULT 0,
    next_at timestamptz NOT NULL DEFAULT now(),
    last_error text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_ai_dispatch_due ON ai_run_dispatch(next_at, lease_until)
    WHERE state NOT IN ('settled','cancelled') OR interaction_state <> 'clear';
CREATE INDEX ix_ai_dispatch_conversation ON ai_run_dispatch(conversation_id, state, interaction_state);

-- Serialize a not-yet-sent stop with the ready -> sending transition using ai_run first.
CREATE FUNCTION ai_dispatch_close_ready() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE ai_run_dispatch SET state='cancelled', interaction_state='clear', snapshot='{}',
        generation=generation+1, lease_until=NULL, lease_owner=NULL, updated_at=now()
    WHERE run_id=NEW.id AND state='ready';
    RETURN NEW;
END;
$$;
CREATE TRIGGER ai_dispatch_close_ready AFTER UPDATE OF state ON ai_run
    FOR EACH ROW WHEN (OLD.state='running' AND NEW.state='cancelled')
    EXECUTE FUNCTION ai_dispatch_close_ready();
