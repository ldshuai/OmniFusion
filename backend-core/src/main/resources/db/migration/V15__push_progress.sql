ALTER TABLE data_push_job ALTER COLUMN watermark_val TYPE TEXT;
ALTER TABLE data_push_job ADD COLUMN watermark_keys TEXT;
ALTER TABLE data_push_log ALTER COLUMN prev_watermark TYPE TEXT;
ALTER TABLE data_push_log ALTER COLUMN new_watermark TYPE TEXT;
ALTER TABLE data_push_log ADD COLUMN failed_batch INTEGER;
