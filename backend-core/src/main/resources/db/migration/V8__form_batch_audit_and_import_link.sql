-- V8__form_batch_audit_and_import_link.sql
-- 1. form_submission 升级为批次级审核记录（在线填报 / 表格上传 / 离线包 每次提交生成 1 条审核记录）
ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS record_count INT NOT NULL DEFAULT 1;
ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS source_file_name VARCHAR(255);
ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS precheck_error_count INT NOT NULL DEFAULT 0;
ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS precheck_errors_json JSONB DEFAULT '[]'::jsonb;
ALTER TABLE form_submission ADD COLUMN IF NOT EXISTS import_job_id BIGINT;

-- 2. form_import_job 关联所属任务、审核批次、来源方式与实时进度
ALTER TABLE form_import_job ADD COLUMN IF NOT EXISTS task_id BIGINT;
ALTER TABLE form_import_job ADD COLUMN IF NOT EXISTS submission_id BIGINT;
ALTER TABLE form_import_job ADD COLUMN IF NOT EXISTS source_mode VARCHAR(24);
ALTER TABLE form_import_job ADD COLUMN IF NOT EXISTS processed_rows INT NOT NULL DEFAULT 0;

-- 3. 历史存量数据平滑回填
UPDATE form_import_job j
SET task_id = (SELECT MIN(t.id) FROM form_task t WHERE t.template_id = j.template_id)
WHERE j.task_id IS NULL;

UPDATE form_import_job
SET processed_rows = COALESCE(total_rows, 0)
WHERE processed_rows = 0 AND status <> 'RUNNING';

UPDATE form_import_job
SET source_mode = 'EXCEL_IMPORT'
WHERE source_mode IS NULL;

UPDATE form_submission
SET record_count = 1
WHERE record_count IS NULL OR record_count < 1;

UPDATE form_submission
SET source_file_name = CASE
    WHEN submit_mode IN ('OFFLINE', 'OFFLINE_HTML') THEN '离线填报数据包.json'
    WHEN submit_mode = 'EXCEL_IMPORT' THEN '批量表格数据.xlsx'
    ELSE '在线单条填报'
END
WHERE source_file_name IS NULL;

CREATE INDEX IF NOT EXISTS idx_form_submission_task_status ON form_submission (task_id, audit_status);
CREATE INDEX IF NOT EXISTS idx_form_import_job_task_created ON form_import_job (task_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_form_import_job_submission ON form_import_job (submission_id);
