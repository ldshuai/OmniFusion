-- Phase 2 HITL: persistent tool approval records, multi-wave resume dispatch,
-- and waiting_approval state safety across run uniqueness, plans, and follow-up triggers.

CREATE TABLE IF NOT EXISTS ai_approval_request (
    request_id        TEXT PRIMARY KEY,
    run_id            UUID NOT NULL REFERENCES ai_run(id) ON DELETE CASCADE,
    conversation_id   UUID NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    owner_id          BIGINT NOT NULL,
    upstream_run_id   TEXT,
    kind              TEXT NOT NULL DEFAULT 'hitl_approval',
    status            TEXT NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending','approved','edited','rejected','cancelled','expired')),
    payload           JSONB NOT NULL,
    decision_payload  JSONB,
    resolved_by       BIGINT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at       TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS ix_ai_approval_conv_pending
    ON ai_approval_request (conversation_id, created_at DESC)
    WHERE status = 'pending';
CREATE INDEX IF NOT EXISTS ix_ai_approval_run
    ON ai_approval_request (run_id, created_at DESC);

-- Prevent concurrent runs or concurrent plan continuations while waiting for human approval.
DROP INDEX IF EXISTS idx_ai_run_single_active;
CREATE UNIQUE INDEX idx_ai_run_single_active
    ON ai_run (conversation_id)
    WHERE state IN ('running', 'waiting_approval');

DROP INDEX IF EXISTS idx_ai_plan_active_run;
CREATE UNIQUE INDEX idx_ai_plan_active_run
    ON ai_run (plan_id)
    WHERE plan_id IS NOT NULL AND state IN ('running', 'waiting_approval');

-- Support multi-wave command.resume dispatch on the same ai_run and pending_approval interaction state.
ALTER TABLE ai_run_dispatch ADD COLUMN IF NOT EXISTS wave INT NOT NULL DEFAULT 0;
ALTER TABLE ai_run_dispatch DROP CONSTRAINT IF EXISTS ai_run_dispatch_interaction_state_check;
ALTER TABLE ai_run_dispatch ADD CONSTRAINT ai_run_dispatch_interaction_state_check
    CHECK (interaction_state IN ('unknown','pending','pending_approval','clear'));

-- Keep V34 inbox trigger from prematurely settling a placed entry when a run pauses for approval.
CREATE OR REPLACE FUNCTION ai_followup_run_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='INSERT' THEN
   INSERT INTO ai_inbox_schedule(conversation_id,latest_run_id)
   VALUES(NEW.conversation_id,NEW.id)
   ON CONFLICT(conversation_id) DO UPDATE SET latest_run_id=NEW.id,
       inbox_revision=ai_inbox_schedule.inbox_revision+1,wake_at=now();
 ELSIF NEW.state NOT IN ('running', 'waiting_approval')
       AND (OLD.state IS DISTINCT FROM NEW.state OR NEW.answer_message_id IS DISTINCT FROM OLD.answer_message_id) THEN
   IF NEW.state<>'done' OR NEW.answer_message_id IS NOT NULL THEN
     UPDATE ai_conversation_inbox SET
       status=CASE WHEN NEW.state='done' AND EXISTS(SELECT FROM ai_message WHERE id=NEW.answer_message_id
            AND conversation_id=NEW.conversation_id AND (trim(body)<>'' OR artifacts<>'[]'::jsonb)) THEN 'done' ELSE 'unanswered' END,
       reason=CASE NEW.state WHEN 'cancelled' THEN 'run_cancelled' WHEN 'failed' THEN 'run_failed'
          ELSE CASE WHEN NOT EXISTS(SELECT FROM ai_message WHERE id=NEW.answer_message_id
            AND conversation_id=NEW.conversation_id AND (trim(body)<>'' OR artifacts<>'[]'::jsonb)) THEN 'no_answer' END END,
       answer_message_id=NEW.answer_message_id, revision=revision+1, updated_at=now(), settled_at=now()
       WHERE dispatched_run_id=NEW.id AND status='placed';
   END IF;
   UPDATE ai_inbox_schedule SET wake_at=now(),inbox_revision=inbox_revision+1 WHERE conversation_id=NEW.conversation_id;
 ELSIF NEW.state = 'waiting_approval' AND OLD.state IS DISTINCT FROM NEW.state THEN
   UPDATE ai_inbox_schedule SET wake_at=now(),inbox_revision=inbox_revision+1 WHERE conversation_id=NEW.conversation_id;
 END IF;
 RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS ai_dispatch_close_ready ON ai_run;
CREATE TRIGGER ai_dispatch_close_ready AFTER UPDATE OF state ON ai_run
    FOR EACH ROW WHEN (OLD.state IN ('running', 'waiting_approval') AND NEW.state='cancelled')
    EXECUTE FUNCTION ai_dispatch_close_ready();

-- Avoid busy polling while a settled dispatch is waiting on a human approval click.
DROP INDEX IF EXISTS ix_ai_dispatch_due;
CREATE INDEX ix_ai_dispatch_due ON ai_run_dispatch(next_at, lease_until)
    WHERE state NOT IN ('settled','cancelled')
       OR interaction_state NOT IN ('clear','pending_approval');
