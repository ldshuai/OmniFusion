-- V25: 统一会话关联 DeerFlow 项目归属（project_id）
ALTER TABLE ai_conversation
    ADD COLUMN IF NOT EXISTS project_id TEXT;

CREATE INDEX IF NOT EXISTS idx_ai_conv_owner_project
    ON ai_conversation (owner_id, project_id, archived, pinned DESC, updated_at DESC)
    WHERE deleted_at IS NULL;
