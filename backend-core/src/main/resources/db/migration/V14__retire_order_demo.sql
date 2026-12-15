-- V1 is immutable. Retire its sample tables and the assets created by former startup runners.
-- Use the original sample identifiers rather than installation-specific numeric IDs.
DELETE FROM data_service_call_log
WHERE service_code = 'orders_query'
   OR service_id IN (SELECT id FROM data_service_api WHERE service_code = 'orders_query');
DELETE FROM data_service_quota_usage
WHERE service_id IN (SELECT id FROM data_service_api WHERE service_code = 'orders_query');
DELETE FROM data_service_alert_rule
WHERE service_id IN (SELECT id FROM data_service_api WHERE service_code = 'orders_query');
DELETE FROM data_product
WHERE name IN ('订单开放查询 API 产品', '订单数据一键打包下载', '订单数据流推送产品')
  AND service_ids IN (SELECT jsonb_build_array(id) FROM data_service_api WHERE service_code = 'orders_query');
DELETE FROM data_service_app a
WHERE name = '门户演示消费应用' AND app_key = 'ak_demo_portal_2026'
  AND NOT EXISTS (SELECT FROM data_app_api_grant g JOIN data_service_api s ON s.id = g.service_id
                  WHERE g.app_id = a.id AND s.service_code <> 'orders_query')
  AND NOT EXISTS (SELECT FROM data_product_subscription WHERE app_id = a.id);
DELETE FROM data_service_api WHERE service_code = 'orders_query';
DELETE FROM data_resource WHERE table_name = 'demo_orders' AND name = '示例订单业务表';
DELETE FROM data_tag t WHERE dimension = 'DOMAIN' AND name = '订单交易'
  AND NOT EXISTS (SELECT FROM data_product WHERE tag_ids @> jsonb_build_array(t.id));

-- One failed import of the exported demo CSV retained the five sample rows.
WITH removed_errors AS (
    DELETE FROM form_import_error e USING form_import_job j
    WHERE e.import_job_id = j.id AND j.file_name = 'data_product_2.csv'
      AND j.status = 'FAILED' AND j.success_rows = 0
      AND e.raw_row_json->>'order_no' ~ '^ORD-2026-000[1-5]$'
    RETURNING e.import_job_id
)
DELETE FROM form_import_job j
WHERE j.id IN (SELECT import_job_id FROM removed_errors GROUP BY import_job_id HAVING count(*) = j.total_rows);

DELETE FROM task_instance WHERE task_type = 'ETL' AND task_id IN (
    SELECT id FROM etl_pipeline WHERE name = '订单清洗脱敏与地区汇总（示例）' AND dag_json::text LIKE '%demo_orders%'
);
DELETE FROM etl_pipeline WHERE name = '订单清洗脱敏与地区汇总（示例）' AND dag_json::text LIKE '%demo_orders%';

-- The result export table is created on demand, and may also hold unrelated reports.
DO $$
BEGIN
    IF to_regclass('public.dq_quality_result_export') IS NOT NULL THEN
        DELETE FROM public.dq_quality_result_export WHERE plan_name = '订单核心表综合质检方案（示例）';
    END IF;
END $$;
DELETE FROM sys_message WHERE ref_type = 'DQ_REPORT' AND ref_id IN (
    SELECT r.id FROM dq_report r JOIN dq_plan p ON p.id = r.plan_id WHERE p.name = '订单核心表综合质检方案（示例）'
);
DELETE FROM task_instance WHERE task_type = 'QUALITY' AND task_id IN (
    SELECT id FROM dq_plan WHERE name = '订单核心表综合质检方案（示例）'
);
DELETE FROM dq_report WHERE plan_id IN (SELECT id FROM dq_plan WHERE name = '订单核心表综合质检方案（示例）');
DELETE FROM dq_plan WHERE name = '订单核心表综合质检方案（示例）';
DELETE FROM dq_rule r WHERE name IN ('订单金额值域检查','订单编号正则检查','订单状态枚举检查','订单表行数波动监控')
  AND NOT EXISTS (SELECT FROM dq_plan WHERE items_json @> jsonb_build_array(jsonb_build_object('ruleId', r.id)));

DELETE FROM bi_dashboard WHERE name = '数据采集与融合运营分析大屏' AND layout_json::text LIKE '%订单%';
DELETE FROM bi_dataset WHERE (table_name = 'demo_orders' AND name = '一期演示订单表 (demo_orders)')
   OR (name = '二期本体交易订单集 (trade_kg.Order)' AND ontology_id IN (SELECT id FROM ont_ontology WHERE code = 'trade_kg'));
DELETE FROM bi_folder f WHERE name IN ('交易主题数据集','本体融合数据集')
  AND NOT EXISTS (SELECT FROM bi_dataset WHERE folder_id = f.id)
  AND NOT EXISTS (SELECT FROM bi_folder WHERE parent_id = f.id);

-- Dependent object types, links, instances, mappings, actions and functions cascade.
DELETE FROM mcp_call_log WHERE ontology_code = 'trade_kg';
DELETE FROM ont_sync_log WHERE ontology_id IN (SELECT id FROM ont_ontology WHERE code = 'trade_kg');
DELETE FROM automate_rule WHERE ontology_id IN (SELECT id FROM ont_ontology WHERE code = 'trade_kg');
DELETE FROM ont_ontology WHERE code = 'trade_kg' AND name = '商业交易与事件本体（示例）';

DROP TABLE IF EXISTS etl_demo_region_summary;
DROP TABLE IF EXISTS demo_orders;
