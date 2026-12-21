-- 仅移除两个已下线模块的专属表。若出现新的外部依赖，迁移应失败。
DROP TABLE IF EXISTS automate_run_log;
DROP TABLE IF EXISTS automate_rule;
DROP TABLE IF EXISTS bi_dashboard;
DROP TABLE IF EXISTS bi_dataset;
DROP TABLE IF EXISTS bi_folder;
