-- A queue belongs to one conversation. The conversation row serializes admission,
-- editing, FIFO placement and system runs. Never infer a predecessor for old rows.
ALTER TABLE ai_run ADD COLUMN answer_message_id uuid REFERENCES ai_message(id) ON DELETE SET NULL;
CREATE TABLE ai_inbox_schedule (
 conversation_id uuid PRIMARY KEY REFERENCES ai_conversation(id) ON DELETE CASCADE,
 latest_run_id uuid, next_seq bigint NOT NULL DEFAULT 1, inbox_revision bigint NOT NULL DEFAULT 1,
 state text NOT NULL DEFAULT 'ready' CHECK (state IN ('ready','waiting','held')),
 reason text, blockers jsonb NOT NULL DEFAULT '[]', can_drain boolean NOT NULL DEFAULT false,
 grant_entry uuid, grant_revision bigint, grant_until timestamptz, grant_blockers jsonb,
 wake_at timestamptz NOT NULL DEFAULT now(), move_until timestamptz
);
CREATE INDEX ix_inbox_due ON ai_inbox_schedule(wake_at);
CREATE TABLE ai_conversation_inbox (
 id uuid PRIMARY KEY, conversation_id uuid NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
 owner_id bigint NOT NULL, seq bigint NOT NULL, batch_id uuid,
 client_message_id text NOT NULL, original_digest text NOT NULL, current_digest text NOT NULL,
 payload jsonb NOT NULL, scopes jsonb NOT NULL, model_id text NOT NULL, project_id text, thread_id text NOT NULL,
 mode text NOT NULL CHECK(mode IN ('direct','follow_up')),
 admission text NOT NULL CHECK(admission IN ('queued','started')),
 on_abort text NOT NULL CHECK(on_abort IN ('keep','withdraw')),
 target_run_id uuid, wait_for_run_id uuid, dispatched_run_id uuid UNIQUE,
 status text NOT NULL CHECK(status IN ('queued','placed','done','unanswered')),
 reason text, revision bigint NOT NULL DEFAULT 1, user_message_id uuid, answer_message_id uuid,
 created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(), settled_at timestamptz,
 UNIQUE(conversation_id,seq), UNIQUE(conversation_id,client_message_id),
 CHECK(status!='done' OR answer_message_id IS NOT NULL),
 CHECK(status!='queued' OR (batch_id IS NOT NULL AND dispatched_run_id IS NULL)),
 CHECK(status!='unanswered' OR reason IS NOT NULL)
);
CREATE INDEX ix_inbox_head ON ai_conversation_inbox(conversation_id,seq) WHERE status='queued';
CREATE INDEX ix_inbox_batch ON ai_conversation_inbox(conversation_id,batch_id,seq);
CREATE TABLE ai_inbox_command (
 owner_id bigint NOT NULL, request_id uuid NOT NULL, conversation_id uuid NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
 action text NOT NULL, digest text NOT NULL, result jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(owner_id,request_id)
);
-- Include independent cancellation, GIS recovery and plan continuation. No remote
-- calls or next-turn validation on the transaction committing the old answer.
CREATE FUNCTION ai_followup_run_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='INSERT' THEN
   INSERT INTO ai_inbox_schedule(conversation_id,latest_run_id)
   VALUES(NEW.conversation_id,NEW.id)
   ON CONFLICT(conversation_id) DO UPDATE SET latest_run_id=NEW.id,
       inbox_revision=ai_inbox_schedule.inbox_revision+1,wake_at=now();
 ELSIF NEW.state<>'running' AND (OLD.state IS DISTINCT FROM NEW.state OR NEW.answer_message_id IS DISTINCT FROM OLD.answer_message_id) THEN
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
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER ai_followup_changed AFTER INSERT OR UPDATE OF state,answer_message_id ON ai_run
 FOR EACH ROW EXECUTE FUNCTION ai_followup_run_change();
