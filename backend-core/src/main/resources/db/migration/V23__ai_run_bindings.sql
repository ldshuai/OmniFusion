ALTER TABLE ai_run
    ADD COLUMN basis_message_id uuid REFERENCES ai_message(id) ON DELETE SET NULL,
    ADD COLUMN plan_id uuid REFERENCES ai_plan(id) ON DELETE SET NULL,
    ADD COLUMN page_ref text,
    ADD COLUMN tab_id text;
CREATE INDEX idx_ai_run_plan ON ai_run(plan_id) WHERE plan_id IS NOT NULL;
CREATE UNIQUE INDEX idx_ai_plan_active_run ON ai_run(plan_id) WHERE plan_id IS NOT NULL AND state='running';
ALTER TABLE ai_plan ADD COLUMN basis_message_id uuid REFERENCES ai_message(id) ON DELETE SET NULL;
