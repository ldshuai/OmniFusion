ALTER TABLE ai_gis_artifact ADD COLUMN bucket text NOT NULL DEFAULT 'datacollect-files',
    ADD COLUMN file_name text NOT NULL DEFAULT 'result';
CREATE TABLE ai_gis_publication (
    run_id uuid NOT NULL REFERENCES ai_run ON DELETE CASCADE,
    artifact_id uuid NOT NULL REFERENCES ai_gis_artifact ON DELETE CASCADE,
    PRIMARY KEY(run_id,artifact_id)
);

-- Serialize cursor assignment per conversation. A global sequence can commit out of order.
CREATE TABLE ai_gis_cursor (
    conversation_id uuid PRIMARY KEY REFERENCES ai_conversation ON DELETE CASCADE,
    value bigint NOT NULL
);
CREATE TABLE ai_gis_notification (
    conversation_id uuid NOT NULL REFERENCES ai_conversation ON DELETE CASCADE,
    cursor_id bigint NOT NULL,
    job_id uuid NOT NULL REFERENCES ai_gis_job ON DELETE CASCADE,
    kind text NOT NULL,
    payload jsonb NOT NULL,
    PRIMARY KEY(conversation_id,cursor_id)
);
CREATE INDEX ai_gis_latest ON ai_gis_notification(conversation_id,job_id,cursor_id DESC);

CREATE FUNCTION gis_notify_job() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    seq bigint;
    action text;
BEGIN
    IF NEW.execution_state='staged' THEN RETURN NEW; END IF;
    action := CASE
        WHEN NEW.delivery_state IN ('delivered','suppressed') THEN NEW.delivery_state
        WHEN NEW.delivery_state='resuming' THEN 'resumed'
        WHEN NEW.execution_state='succeeded' THEN 'completed'
        WHEN NEW.execution_state='running' AND OLD.execution_state='queued' THEN 'started'
        WHEN NEW.execution_state='running' THEN 'progress'
        ELSE NEW.execution_state END;
    INSERT INTO ai_gis_cursor VALUES(NEW.conversation_id,1)
        ON CONFLICT(conversation_id) DO UPDATE SET value=ai_gis_cursor.value+1 RETURNING value INTO seq;
    INSERT INTO ai_gis_notification VALUES(NEW.conversation_id,seq,NEW.job_id,'gis.job.'||action,
        jsonb_strip_nulls(jsonb_build_object(
            'jobId',NEW.job_id,'execution_state',NEW.execution_state,'delivery_state',NEW.delivery_state,
            'stage',NEW.snapshot->'stage','progress',NEW.snapshot->'progress','error',NEW.snapshot->'error',
            'published',EXISTS(SELECT 1 FROM ai_gis_artifact WHERE job_id=NEW.job_id),
            'resumeRunId',NEW.resume_run_id,'messageId',NEW.message_id,'originRunId',NEW.origin_run_id)));
    RETURN NEW;
END $$;
CREATE TRIGGER gis_job_changed AFTER UPDATE OF execution_state,delivery_state,snapshot ON ai_gis_job
    FOR EACH ROW EXECUTE FUNCTION gis_notify_job();
UPDATE ai_gis_job SET execution_state=execution_state WHERE execution_state<>'staged';
