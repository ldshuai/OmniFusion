-- V26: 记录从平台文件中心导入至项目文档架的原始目录路径，保持原目录结构展示
CREATE TABLE IF NOT EXISTS ai_project_document_origin (
    project_id     TEXT NOT NULL,
    document_id    TEXT NOT NULL,
    source_file_id BIGINT,
    folder_path    TEXT NOT NULL DEFAULT '/',
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (project_id, document_id)
);

CREATE INDEX IF NOT EXISTS idx_ai_proj_doc_origin_proj
    ON ai_project_document_origin (project_id, folder_path);
