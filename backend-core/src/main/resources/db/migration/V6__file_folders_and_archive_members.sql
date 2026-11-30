CREATE TABLE ds_file_folder (
    path text PRIMARY KEY
);

ALTER TABLE ds_file_resource ADD COLUMN archive_root text;

CREATE UNIQUE INDEX ds_file_archive_member_path
    ON ds_file_resource (archive_root, folder_path, name)
    WHERE archive_root IS NOT NULL;

ALTER TABLE ds_file_resource ALTER COLUMN folder_path TYPE text;
