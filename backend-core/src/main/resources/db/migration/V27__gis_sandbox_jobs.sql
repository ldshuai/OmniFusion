-- The issuing run determines the memory mode, even if the next user turn differs.
ALTER TABLE ai_run ADD COLUMN without_memory boolean NOT NULL DEFAULT false;

CREATE TABLE ai_gis_job (
    job_id uuid PRIMARY KEY,
    owner_id bigint NOT NULL,
    conversation_id uuid NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    thread_id text NOT NULL,
    stage_run_id uuid NOT NULL REFERENCES ai_run(id),
    origin_run_id uuid REFERENCES ai_run(id),
    resume_run_id uuid UNIQUE REFERENCES ai_run(id),
    execution_state text NOT NULL DEFAULT 'staged'
        CHECK (execution_state IN ('staged','queued','running','succeeded','failed','unknown')),
    delivery_state text CHECK (delivery_state IN
        ('waiting','inline','pending_resume','resuming','delivered','suppressed')),
    delivery_key text NOT NULL UNIQUE,
    request_digest text,
    inputs jsonb NOT NULL,
    ttl_seconds integer NOT NULL CHECK (ttl_seconds BETWEEN 60 AND 3600),
    download_expires_at timestamptz NOT NULL,
    wait_until timestamptz,
    snapshot_gap boolean NOT NULL DEFAULT false,
    last_sequence bigint NOT NULL DEFAULT 0,
    last_heartbeat_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    delivered_at timestamptz,
    message_id uuid REFERENCES ai_message(id) ON DELETE SET NULL,
    snapshot jsonb NOT NULL DEFAULT '{}'
);
CREATE INDEX ai_gis_conversation ON ai_gis_job(conversation_id,created_at);
CREATE INDEX ai_gis_waiting ON ai_gis_job(wait_until) WHERE delivery_state='waiting';
CREATE INDEX ai_gis_liveness ON ai_gis_job(last_heartbeat_at) WHERE execution_state IN ('queued','running');
CREATE INDEX ai_gis_origin ON ai_gis_job(origin_run_id);
CREATE UNIQUE INDEX ai_gis_one_active_owner ON ai_gis_job(owner_id) WHERE execution_state IN ('queued','running');

CREATE TABLE ai_gis_event (
    event_id uuid PRIMARY KEY,
    job_id uuid NOT NULL REFERENCES ai_gis_job ON DELETE CASCADE,
    sequence bigint NOT NULL,
    state text NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(job_id,sequence)
);
CREATE TABLE ai_gis_resume (
    job_id uuid PRIMARY KEY REFERENCES ai_gis_job ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ai_gis_pending ON ai_gis_resume(created_at);
CREATE TABLE ai_gis_artifact (
    artifact_id uuid PRIMARY KEY,
    job_id uuid NOT NULL REFERENCES ai_gis_job ON DELETE CASCADE,
    relative_path text NOT NULL,
    object_key text NOT NULL UNIQUE,
    size_bytes bigint NOT NULL,
    mime_type text NOT NULL,
    sha256 text NOT NULL,
    UNIQUE(job_id,relative_path)
);
